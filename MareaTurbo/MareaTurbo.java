import dev.robocode.tankroyale.botapi.*;
import dev.robocode.tankroyale.botapi.events.*;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.HashMap;

/**
 * MareaTurbo (Tank Royale) - bot para 1v1 e melee com aprendizado online:
 *  - MIRA: k-vizinhos mais proximos (kNN) sobre 6 caracteristicas do movimento do inimigo,
 *    com estimativa de densidade (kernel) dos GuessFactors. Aprende com ondas virtuais a cada turno.
 *  - MOVIMENTO 1v1: Wave Surfing de DUAS ondas, com 3 opcoes (esquerda, direita, frear),
 *    perigo aprendido por segmento + global, com "flattener" automatico se o inimigo acerta muito.
 *  - MOVIMENTO MELEE: risco minimo (inimigos, paredes, cantos e linhas de tiro repelem o tanque),
 *    alvo escolhido por distancia e energia.
 *  - Deteccao de tiro por queda de energia, descontando dano que eu causei, ganho por acerto e colisoes.
 *  - Radar travado com varredura extra, potencia de tiro adaptativa e golpe final calculado.
 * Convencao Tank Royale: 0 = leste, 90 = norte, giro para a esquerda = positivo.
 * Estatisticas sao static: persistem entre os rounds.
 */
public class MareaTurbo extends Bot {

    // ---------------- mira (kNN) ----------------
    static final int NF = 6, CAP = 3500, GGRID = 61;
    static final double[] FW = {3.0, 2.2, 1.2, 1.0, 1.5, 1.0};
    static class Gun { float[][] f = new float[CAP][NF]; float[] g = new float[CAP]; int n = 0, head = 0; }
    static HashMap<Integer, Gun> guns = new HashMap<Integer, Gun>();
    static Gun gunFor(int id) { Gun g = guns.get(id); if (g == null) { g = new Gun(); guns.put(id, g); } return g; }

    // ---------------- surf ----------------
    static final int SBINS = 47, SMID = 23, SEGS = 9;
    static class Surf { double[][] seg = new double[SEGS][SBINS]; double[] segTot = new double[SEGS]; double[] all = new double[SBINS]; double allTot = 0; int shots = 0, hits = 0; }
    static HashMap<Integer, Surf> surfs = new HashMap<Integer, Surf>();
    static Surf surfFor(int id) { Surf x = surfs.get(id); if (x == null) { x = new Surf(); surfs.put(id, x); } return x; }
    Gun curGun = gunFor(-1);
    Surf curSurf = surfFor(-1);

    static class GunWave {
        double fx, fy, speed, directAngle, maxEscape;
        long fireTime;
        int dir;
        float[] f;
    }

    static class EnemyWave {
        Point2D.Double fire;
        long fireTime;
        double velocity, distanceTraveled, directAngle;
        int direction, seg;
        boolean passed;
    }

    static class St { // estado simulado do meu tanque
        double x, y, h, v;
        int elapsed;
        St(double x, double y, double h, double v, int e) { this.x = x; this.y = y; this.h = h; this.v = v; this.elapsed = e; }
    }

    ArrayList<GunWave> gunWaves = new ArrayList<GunWave>();
    ArrayList<EnemyWave> enemyWaves = new ArrayList<EnemyWave>();
    ArrayList<Integer> surfDirections = new ArrayList<Integer>();
    ArrayList<Double> surfAbsBearings = new ArrayList<Double>();

    Rectangle2D.Double field;
    Point2D.Double myLocation, enemyLocation;
    double enemyEnergy = 100, prevEnemyVel = 0, prevEnemySpeedForWall = 0;
    boolean haveEnemy = false;
    int lateralDirection = 1, enemyLatDir = 1, moveDir = 1;
    int targetId = -1;
    long lastScan = 0, lastEnemyShot = 0, lastEnemyLatChange = 0, lastFlip = 0;
    double[] distTmp = new double[CAP];

    public static void main(String[] args) {
        new MareaTurbo().start();
    }

    MareaTurbo() {
        super(BotInfo.fromFile("MareaTurbo.json"));
    }

    // =====================================================================
    @Override
    public void run() {
        gunWaves.clear();
        enemyWaves.clear();
        surfDirections.clear();
        surfAbsBearings.clear();
        enemyLocation = null;
        myLocation = null;
        haveEnemy = false;
        prevEnemyVel = 0;
        targetId = -1;
        foes.clear();
        mshots.clear();
        mWaves.clear();
        meleeDest = null;
        meleeTarget = -1;
        inMelee = getEnemyCount() > 1;

        setAdjustGunForBodyTurn(true);
        setAdjustRadarForBodyTurn(true);
        setAdjustRadarForGunTurn(true);
        field = new Rectangle2D.Double(18, 18, getArenaWidth() - 36, getArenaHeight() - 36);

        lastScan = getTurnNumber();
        lastEnemyShot = getTurnNumber();
        lastEnemyLatChange = getTurnNumber();
        lastFlip = getTurnNumber();
        setTurnRadarLeft(Double.POSITIVE_INFINITY);
        while (isRunning()) {
            if (getEnemyCount() <= 1 && getTurnNumber() - lastScan > 2) {
                setTurnRadarLeft(Double.POSITIVE_INFINITY);
            }
            go();
        }
    }

    // =====================================================================
    @Override
    public void onScannedBot(ScannedBotEvent e) {
        if (getEnemyCount() > 1) return;      // em melee, tudo e feito no onTick
        long now = getTurnNumber();
        int id = e.getScannedBotId();
        if (targetId == -1 || now - lastScan > 20) targetId = id;
        if (id != targetId) return;
        curGun = gunFor(id);
        curSurf = surfFor(id);
        lastScan = now;

        myLocation = new Point2D.Double(getX(), getY());
        Point2D.Double enemyNow = new Point2D.Double(e.getX(), e.getY());
        double absBearing = absoluteBearing(myLocation, enemyNow);
        double dist = myLocation.distance(enemyNow);
        double myHeading = Math.toRadians(getDirection());

        // radar travado, com varredura extra para cobrir a largura do inimigo
        double radarErr = norm(absBearing - Math.toRadians(getRadarDirection()));
        double extra = Math.atan2(18, Math.max(dist, 40)) + 0.02;
        setTurnRadarLeft(Math.toDegrees(radarErr + (radarErr >= 0 ? extra : -extra)));

        // historico para as ondas inimigas
        double myLat = getSpeed() * Math.sin(absBearing - myHeading);
        if (myLat != 0) lateralDirection = myLat >= 0 ? 1 : -1;
        surfDirections.add(0, lateralDirection);
        surfAbsBearings.add(0, absBearing + Math.PI);
        while (surfDirections.size() > 6) {
            surfDirections.remove(surfDirections.size() - 1);
            surfAbsBearings.remove(surfAbsBearings.size() - 1);
        }

        // eventos deste turno (para descontar dano e ganhos na deteccao do tiro)
        double dmgDealt = 0, gain = 0, ram = 0;
        for (BotEvent ev : getEvents()) {
            if (ev instanceof BulletHitBotEvent) {
                BulletHitBotEvent b = (BulletHitBotEvent) ev;
                if (b.getVictimId() == id) dmgDealt += b.getDamage();
            } else if (ev instanceof HitByBulletEvent) {
                gain += 3 * ((HitByBulletEvent) ev).getBullet().getPower();
            } else if (ev instanceof HitBotEvent) {
                ram += 0.6;
            }
        }

        if (!haveEnemy) {
            enemyEnergy = e.getEnergy();
            haveEnemy = true;
        }
        double fireCost = enemyEnergy - e.getEnergy() - dmgDealt + gain - ram;

        // dano de parede do inimigo nao e tiro
        double wallDmg = Math.max(Math.abs(prevEnemySpeedForWall) * 0.5 - 1, 0);
        boolean enemyAtWall = enemyNow.x < 22 || enemyNow.y < 22
                || enemyNow.x > getArenaWidth() - 22 || enemyNow.y > getArenaHeight() - 22;
        boolean looksLikeWall = enemyAtWall && wallDmg > 0.09 && Math.abs(fireCost - wallDmg) < 0.06;

        if (fireCost > 0.09 && fireCost < 3.01 && !looksLikeWall
                && surfDirections.size() > 2 && enemyLocation != null) {
            EnemyWave ew = new EnemyWave();
            ew.fireTime = now - 1;
            ew.velocity = 20 - 3 * fireCost;
            ew.distanceTraveled = ew.velocity;
            ew.direction = surfDirections.get(2);
            ew.directAngle = surfAbsBearings.get(2);
            ew.fire = (Point2D.Double) enemyLocation.clone();
            ew.seg = surfSegment(ew.fire.distance(myLocation), Math.abs(getSpeed()));
            enemyWaves.add(ew);
            curSurf.shots++;
            lastEnemyShot = now;
            // imprevisibilidade enquanto ainda nao ha dados
            double flipProb = curSurf.allTot < 3 ? 0.30 : 0.08;
            if (Math.random() < flipProb) moveDir = -moveDir;
        }
        enemyEnergy = e.getEnergy();
        prevEnemySpeedForWall = e.getSpeed();
        enemyLocation = enemyNow;

        doGun(e, absBearing, dist);
        doMove(absBearing, dist);
    }

    // =====================================================================
    //                              MIRA (kNN)
    // =====================================================================
    void doGun(ScannedBotEvent e, double absBearing, double dist) {
        long now = getTurnNumber();
        double enemyV = e.getSpeed();
        double enemyHead = Math.toRadians(e.getDirection());
        double latVel = enemyV * Math.sin(enemyHead - absBearing);
        int oldDir = enemyLatDir;
        if (Math.abs(latVel) > 0.1) enemyLatDir = latVel >= 0 ? 1 : -1;
        if (enemyLatDir != oldDir) lastEnemyLatChange = now;
        double advVel = enemyV * Math.cos(enemyHead - absBearing);
        double acc = Math.max(-2, Math.min(1, Math.abs(enemyV) - Math.abs(prevEnemyVel)));
        prevEnemyVel = enemyV;

        float[] f = new float[NF];
        f[0] = (float) (Math.min(dist, 1000) / 1000.0);
        f[1] = (float) (Math.min(Math.abs(latVel), 8) / 8.0);
        f[2] = (float) ((advVel + 8) / 16.0);
        f[3] = (float) ((acc + 2) / 3.0);
        f[4] = (float) wallAhead(enemyLocation, enemyHead + (enemyV < 0 ? Math.PI : 0));
        f[5] = (float) (Math.min(now - lastEnemyLatChange, 60) / 60.0);

        // aprender com as ondas que ja alcancaram o inimigo
        Iterator<GunWave> it = gunWaves.iterator();
        while (it.hasNext()) {
            GunWave w = it.next();
            double radius = (now - w.fireTime) * w.speed;
            if (radius >= Math.hypot(enemyLocation.x - w.fx, enemyLocation.y - w.fy)) {
                double angle = Math.atan2(enemyLocation.y - w.fy, enemyLocation.x - w.fx);
                double off = norm(angle - w.directAngle);
                double gf = Math.max(-1, Math.min(1, off / w.maxEscape * w.dir));
                addSample(w.f, (float) gf);
                it.remove();
            }
        }

        double power = choosePower(dist);
        if (power < 0.1) return;
        double bulletSpeed = 20 - 3 * power;
        double maxEscape = Math.asin(8.0 / bulletSpeed);
        double sigma = Math.max(0.03, Math.min(0.25, Math.atan2(18, dist) / maxEscape * 0.9));

        double gf = bestGF(f, sigma);
        double aim = absBearing + enemyLatDir * gf * maxEscape;
        double gunErr = norm(aim - Math.toRadians(getGunDirection()));
        setTurnGunLeft(Math.toDegrees(gunErr));

        if (getGunHeat() <= 0 && getEnergy() > 0.15 && Math.abs(gunErr) < Math.atan2(15, dist)) {
            setFire(power);
        }

        GunWave w = new GunWave();
        w.fx = getX();
        w.fy = getY();
        w.fireTime = now;
        w.speed = bulletSpeed;
        w.directAngle = absBearing;
        w.maxEscape = maxEscape;
        w.dir = enemyLatDir;
        w.f = f;
        gunWaves.add(w);
        if (gunWaves.size() > 90) gunWaves.remove(0);
    }

    void addSample(float[] f, float gf) {
        Gun g = curGun;
        System.arraycopy(f, 0, g.f[g.head], 0, NF);
        g.g[g.head] = gf;
        g.head = (g.head + 1) % CAP;
        if (g.n < CAP) g.n++;
    }

    double bestGF(float[] q, double sigma) {
        int n = curGun.n;
        if (n < 8) return 0;
        int k = Math.max(6, Math.min(40, n / 12));
        int[] bi = new int[k];
        double[] bd = new double[k];
        int cnt = 0;
        for (int i = 0; i < n; i++) {
            double d2 = 0;
            float[] s = curGun.f[i];
            for (int j = 0; j < NF; j++) {
                double d = (s[j] - q[j]) * FW[j];
                d2 += d * d;
            }
            if (cnt < k) {
                int p = cnt++;
                while (p > 0 && bd[p - 1] > d2) { bd[p] = bd[p - 1]; bi[p] = bi[p - 1]; p--; }
                bd[p] = d2; bi[p] = i;
            } else if (d2 < bd[k - 1]) {
                int p = k - 1;
                while (p > 0 && bd[p - 1] > d2) { bd[p] = bd[p - 1]; bi[p] = bi[p - 1]; p--; }
                bd[p] = d2; bi[p] = i;
            }
        }
        double bestScore = -1, bestG = 0;
        for (int g = 0; g < GGRID; g++) {
            double gv = -1.0 + 2.0 * g / (GGRID - 1);
            double sc = 0;
            for (int m = 0; m < cnt; m++) {
                double z = (gv - curGun.g[bi[m]]) / sigma;
                sc += Math.exp(-0.5 * z * z) / (0.03 + bd[m]);
            }
            // pequeno vies para o centro em caso de empate
            sc *= 1.0 - 0.0005 * Math.abs(gv);
            if (sc > bestScore) { bestScore = sc; bestG = gv; }
        }
        return bestG;
    }

    double wallAhead(Point2D.Double p, double angle) {
        double W = getArenaWidth(), H = getArenaHeight();
        double c = Math.cos(angle), s = Math.sin(angle);
        double t = 1e9;
        if (c > 1e-9) t = Math.min(t, (W - p.x) / c); else if (c < -1e-9) t = Math.min(t, -p.x / c);
        if (s > 1e-9) t = Math.min(t, (H - p.y) / s); else if (s < -1e-9) t = Math.min(t, -p.y / s);
        return Math.max(0, Math.min(1, t / 600.0));
    }

    double choosePower(double dist) {
        double p;
        if (dist < 140) p = 3.0;
        else if (dist < 300) p = 2.5;
        else if (dist < 500) p = 1.9;
        else if (dist < 700) p = 1.5;
        else p = 1.1;
        double me = getEnergy();
        if (me < 30) p = Math.min(p, 1.4);
        if (me < 12) p = Math.min(p, 0.8);
        // golpe final: potencia minima que mata
        double need = enemyEnergy <= 4 ? enemyEnergy / 4 : (enemyEnergy + 2) / 6;
        p = Math.min(p, Math.max(0.1, need + 0.05));
        p = Math.min(p, me - 0.05);
        return Math.min(3.0, p);
    }

    // =====================================================================
    //                           WAVE SURFING
    // =====================================================================
    int surfSegment(double dist, double mySpeed) {
        int d = dist < 250 ? 0 : (dist < 450 ? 1 : 2);
        int v = mySpeed < 2.5 ? 0 : (mySpeed < 5.5 ? 1 : 2);
        return d * 3 + v;
    }

    double desiredDistance() {
        // inimigo que nao atira ha muito tempo: aproxima para acertar mais
        return (getTurnNumber() - lastEnemyShot > 90) ? 260 : 440;
    }

    void doMove(double absBearing, double dist) {
        updateWaves();
        EnemyWave w1 = null, w2 = null;
        double c1 = Double.MAX_VALUE, c2 = Double.MAX_VALUE;
        for (EnemyWave ew : enemyWaves) {
            double d = myLocation.distance(ew.fire) - ew.distanceTraveled;
            if (d <= ew.velocity) continue;
            double tt = d / ew.velocity;
            if (tt < c1) { w2 = w1; c2 = c1; w1 = ew; c1 = tt; }
            else if (tt < c2) { w2 = ew; c2 = tt; }
        }

        if (w1 == null) {
            long now = getTurnNumber();
            if (now - lastFlip > 25 && Math.random() < 0.012) {
                moveDir = -moveDir;
                lastFlip = now;
            }
            double goAngle = orbitAngle(enemyLocation, myLocation, moveDir);
            setBackAsFront(goAngle);
            return;
        }

        St start = new St(getX(), getY(), Math.toRadians(getDirection()), getSpeed(), 0);
        int[] opts = {-1, 1, 0};
        double bestScore = Double.MAX_VALUE;
        int bestDir = moveDir;
        for (int d1 : opts) {
            St s1 = simulate(start, w1, d1);
            double score = danger(w1, s1);
            if (w2 != null) {
                double b2 = Double.MAX_VALUE;
                for (int d2 : opts) {
                    St s2 = simulate(s1, w2, d2);
                    b2 = Math.min(b2, danger(w2, s2));
                }
                score += 0.6 * b2;
            }
            if (d1 != moveDir) score += 1e-7;
            if (d1 == 0) score += 2e-7;
            if (score < bestScore) { bestScore = score; bestDir = d1; }
        }

        if (bestDir == 0) {
            setForward(0);
            setTurnLeft(0);
        } else {
            moveDir = bestDir;
            double goAngle = orbitAngle(w1.fire, myLocation, bestDir);
            setBackAsFront(goAngle);
        }
    }

    void updateWaves() {
        long now = getTurnNumber();
        double visitW = (curSurf.shots >= 20 && curSurf.hits > 0.15 * curSurf.shots) ? 0.25 : 0.03;
        Iterator<EnemyWave> it = enemyWaves.iterator();
        while (it.hasNext()) {
            EnemyWave ew = it.next();
            ew.distanceTraveled = (now - ew.fireTime) * ew.velocity;
            double d = myLocation.distance(ew.fire);
            if (!ew.passed && ew.distanceTraveled >= d) {
                ew.passed = true;
                logStat(ew, myLocation, visitW);
            }
            if (ew.distanceTraveled > d + 60) it.remove();
        }
    }

    int factorIndex(EnemyWave ew, Point2D.Double target) {
        double maxEsc = Math.asin(8.0 / ew.velocity);
        double off = norm(absoluteBearing(ew.fire, target) - ew.directAngle);
        double factor = off / maxEsc * ew.direction;
        int idx = (int) Math.round(factor * SMID + SMID);
        return Math.max(0, Math.min(SBINS - 1, idx));
    }

    void logStat(EnemyWave ew, Point2D.Double target, double weight) {
        int idx = factorIndex(ew, target);
        double[] seg = curSurf.seg[ew.seg];
        for (int i = 0; i < SBINS; i++) {
            double k = weight * Math.exp(-0.5 * (i - idx) * (i - idx) / 2.5);
            seg[i] = seg[i] * 0.998 + k;
            curSurf.all[i] = curSurf.all[i] * 0.998 + k;
        }
        curSurf.segTot[ew.seg] = curSurf.segTot[ew.seg] * 0.998 + weight;
        curSurf.allTot = curSurf.allTot * 0.998 + weight;
    }

    double danger(EnemyWave ew, St s) {
        int idx = factorIndex(ew, new Point2D.Double(s.x, s.y));
        double num = curSurf.seg[ew.seg][idx] + 0.4 * curSurf.all[idx];
        double den = curSurf.segTot[ew.seg] + 0.4 * curSurf.allTot + 1.0;
        return num / den;
    }

    double orbitAngle(Point2D.Double src, Point2D.Double p, int dir) {
        double dist = src.distance(p);
        double eps = Math.max(-1, Math.min(1, (dist - desiredDistance()) / 250.0)) * 0.45;
        double base = absoluteBearing(src, p) + dir * (Math.PI / 2 + 0 ) + dir * eps;
        return wallSmoothing(p, base, dir);
    }

    St simulate(St st, EnemyWave ew, int dir) {
        Point2D.Double p = new Point2D.Double(st.x, st.y);
        double v = st.v, h = st.h;
        int counter = 0;
        boolean hit = false;
        do {
            if (dir == 0) {
                v = v > 0 ? Math.max(0, v - 2) : Math.min(0, v + 2);
            } else {
                double goAngle = orbitAngle(ew.fire, p, dir);
                double ang = goAngle - h;
                double moveDirection = 1;
                if (Math.cos(ang) < 0) { ang += Math.PI; moveDirection = -1; }
                ang = norm(ang);
                double maxTurn = Math.toRadians(10.0 - 0.75 * Math.abs(v));
                h = norm(h + Math.max(-maxTurn, Math.min(maxTurn, ang)));
                v += (v * moveDirection < 0 ? 2 * moveDirection : moveDirection);
                v = Math.max(-8, Math.min(8, v));
            }
            p = project(p, h, v);
            counter++;
            double traveled = ew.distanceTraveled + (st.elapsed + counter) * ew.velocity;
            if (p.distance(ew.fire) < traveled + ew.velocity) hit = true;
        } while (!hit && counter < 300);
        return new St(p.x, p.y, h, v, st.elapsed + counter);
    }

    // =====================================================================
    //                            EVENTOS
    // =====================================================================
    @Override
    public void onHitByBullet(HitByBulletEvent e) {
        curSurf.hits++;
        if (enemyWaves.isEmpty()) return;
        Point2D.Double me = new Point2D.Double(getX(), getY());
        double bulletVel = 20 - 3 * e.getBullet().getPower();
        EnemyWave found = null;
        double bestErr = 1e9;
        for (EnemyWave ew : enemyWaves) {
            double err = Math.abs(ew.distanceTraveled - me.distance(ew.fire));
            if (err < 60 && Math.abs(bulletVel - ew.velocity) < 0.001 && err < bestErr) {
                found = ew;
                bestErr = err;
            }
        }
        if (found != null) {
            logStat(found, me, 1.0);
            enemyWaves.remove(found);
        }
    }

    // =====================================================================
    //                            UTILITARIOS
    // =====================================================================
    static Point2D.Double project(Point2D.Double src, double angle, double len) {
        return new Point2D.Double(src.x + Math.cos(angle) * len, src.y + Math.sin(angle) * len);
    }

    static double absoluteBearing(Point2D.Double src, Point2D.Double tgt) {
        return Math.atan2(tgt.y - src.y, tgt.x - src.x);
    }

    static double norm(double a) {
        return Math.atan2(Math.sin(a), Math.cos(a));
    }

    double wallSmoothing(Point2D.Double start, double angle, int orientation) {
        int guard = 0;
        while (!field.contains(project(start, angle, 160)) && guard++ < 100) {
            angle += orientation * 0.05;
        }
        return angle;
    }

    void setBackAsFront(double goAngle) {
        double angle = norm(goAngle - Math.toRadians(getDirection()));
        if (Math.abs(angle) > Math.PI / 2) {
            setTurnLeft(Math.toDegrees(norm(angle + Math.PI)));
            setBack(100);
        } else {
            setTurnLeft(Math.toDegrees(angle));
            setForward(100);
        }
    }

    // =====================================================================
    //                              MELEE
    // =====================================================================
    static class Foe {
        int id;
        double x, y, energy, speed, head, prevSpeed;
        long lastSeen = -999, lastLatChange;
        int latDir = 1;
        boolean alive = true;
    }

    static class MShot { double fx, fy, vel, dir; long t0; }

    static class MWave {
        double fx, fy, speed, directAngle, maxEscape;
        long fireTime;
        int dir;
        float[] f;
    }

    HashMap<Integer, Foe> foes = new HashMap<Integer, Foe>();
    ArrayList<MShot> mshots = new ArrayList<MShot>();
    HashMap<Integer, ArrayList<MWave>> mWaves = new HashMap<Integer, ArrayList<MWave>>();
    boolean inMelee = true;
    Point2D.Double meleeDest;
    long meleeDestTime;
    int meleeTarget = -1;

    @Override
    public void onTick(TickEvent t) {
        boolean melee = getEnemyCount() > 1;
        if (inMelee && !melee) {
            // entrou o duelo final: reinicia o estado do modo 1v1
            inMelee = false;
            gunWaves.clear();
            enemyWaves.clear();
            surfDirections.clear();
            surfAbsBearings.clear();
            enemyLocation = null;
            haveEnemy = false;
            prevEnemyVel = 0;
            targetId = -1;
            lastScan = getTurnNumber();
            lastEnemyShot = getTurnNumber();
            lastEnemyLatChange = getTurnNumber();
            lastFlip = getTurnNumber();
            setTurnRadarLeft(Double.POSITIVE_INFINITY);
        }
        if (melee) {
            inMelee = true;
            meleeTick(t);
        }
    }

    static void addAdj(HashMap<Integer, Double> m, int id, double v) {
        Double o = m.get(id);
        m.put(id, (o == null ? 0 : o) + v);
    }

    Point2D.Double est(Foe f, long now) {
        long age = Math.min(now - f.lastSeen, 10);
        double x = f.x + Math.cos(f.head) * f.speed * age;
        double y = f.y + Math.sin(f.head) * f.speed * age;
        x = Math.max(18, Math.min(getArenaWidth() - 18, x));
        y = Math.max(18, Math.min(getArenaHeight() - 18, y));
        return new Point2D.Double(x, y);
    }

    void meleeTick(TickEvent t) {
        long now = t.getTurnNumber();
        myLocation = new Point2D.Double(getX(), getY());
        HashMap<Integer, Double> adj = new HashMap<Integer, Double>();
        for (BotEvent ev : t.getEvents()) {
            if (ev instanceof BulletHitBotEvent) {
                BulletHitBotEvent b = (BulletHitBotEvent) ev;
                addAdj(adj, b.getVictimId(), -b.getDamage());
            } else if (ev instanceof HitByBulletEvent) {
                BulletState s = ((HitByBulletEvent) ev).getBullet();
                addAdj(adj, s.getOwnerId(), 3 * s.getPower());
            } else if (ev instanceof HitBotEvent) {
                addAdj(adj, ((HitBotEvent) ev).getVictimId(), -0.6);
            } else if (ev instanceof BotDeathEvent) {
                Foe f = foes.get(((BotDeathEvent) ev).getVictimId());
                if (f != null) f.alive = false;
            }
        }
        for (BotEvent ev : t.getEvents()) {
            if (!(ev instanceof ScannedBotEvent)) continue;
            ScannedBotEvent s = (ScannedBotEvent) ev;
            Foe f = foes.get(s.getScannedBotId());
            if (f == null) {
                f = new Foe();
                f.id = s.getScannedBotId();
                f.x = s.getX(); f.y = s.getY();
                f.energy = s.getEnergy();
                f.speed = s.getSpeed(); f.prevSpeed = f.speed;
                f.head = Math.toRadians(s.getDirection());
                f.lastLatChange = now;
                foes.put(f.id, f);
            } else {
                Double a = adj.get(f.id);
                double cost = f.energy - s.getEnergy() + (a == null ? 0 : a);
                double wallDmg = Math.max(Math.abs(f.speed) * 0.5 - 1, 0);
                boolean atWall = s.getX() < 22 || s.getY() < 22
                        || s.getX() > getArenaWidth() - 22 || s.getY() > getArenaHeight() - 22;
                boolean wallLike = atWall && wallDmg > 0.09 && Math.abs(cost - wallDmg) < 0.06;
                if (cost > 0.09 && cost < 3.01 && !wallLike && f.alive) {
                    MShot m = new MShot();
                    m.fx = f.x; m.fy = f.y;
                    m.vel = 20 - 3 * cost;
                    m.dir = Math.atan2(myLocation.y - f.y, myLocation.x - f.x);
                    long age = now - f.lastSeen;
                    m.t0 = now - 1 - Math.min(age / 2, 6);
                    mshots.add(m);
                }
                f.prevSpeed = f.speed;
                f.energy = s.getEnergy();
                f.speed = s.getSpeed();
                f.head = Math.toRadians(s.getDirection());
                f.x = s.getX(); f.y = s.getY();
            }
            double ab = Math.atan2(f.y - myLocation.y, f.x - myLocation.x);
            double lat = f.speed * Math.sin(f.head - ab);
            int nd = Math.abs(lat) > 0.1 ? (lat >= 0 ? 1 : -1) : f.latDir;
            if (nd != f.latDir) f.lastLatChange = now;
            f.latDir = nd;
            f.lastSeen = now;
            f.alive = true;
        }

        Iterator<Foe> fi = foes.values().iterator();
        while (fi.hasNext()) if (!fi.next().alive) fi.remove();
        Iterator<MShot> si = mshots.iterator();
        while (si.hasNext()) {
            MShot m = si.next();
            double tr = (now - m.t0) * m.vel;
            if (now - m.t0 > 100 || tr > Math.hypot(myLocation.x - m.fx, myLocation.y - m.fy) + 80) si.remove();
        }

        // alvo: o mais "barato" (perto e fraco), com histerese
        Foe tg = null;
        double bs = Double.MAX_VALUE;
        for (Foe f : foes.values()) {
            if (now - f.lastSeen > 80) continue;
            double d = myLocation.distance(est(f, now));
            double sc = d * (0.6 + 0.8 * f.energy / 100.0);
            if (f.id == meleeTarget) sc *= 0.7;
            if (sc < bs) { bs = sc; tg = f; }
        }
        meleeTarget = tg == null ? -1 : tg.id;

        meleeRadar(now, tg);
        meleeGun(now, tg);
        meleeMove(now, tg);
    }

    void meleeRadar(long now, Foe tg) {
        Foe pick = null;
        double bestSc = -1;
        for (Foe f : foes.values()) {
            double sc = (now - f.lastSeen) * (tg != null && f.id == tg.id ? 2.5 : 1.0);
            if (sc > bestSc) { bestSc = sc; pick = f; }
        }
        if (pick == null || foes.size() < getEnemyCount()) {
            setTurnRadarLeft(Double.POSITIVE_INFINITY);   // ainda ha inimigos nao vistos: varredura completa
            return;
        }
        Point2D.Double p = est(pick, now);
        double ang = Math.atan2(p.y - myLocation.y, p.x - myLocation.x);
        double err = norm(ang - Math.toRadians(getRadarDirection()));
        double extra = Math.atan2(24, Math.max(myLocation.distance(p), 50)) + 0.03;
        setTurnRadarLeft(Math.toDegrees(err + (err >= 0 ? extra : -extra)));
    }

    double meleePower(double dist, Foe tg) {
        double p = dist < 140 ? 3.0 : (dist < 300 ? 2.2 : (dist < 480 ? 1.6 : 1.1));
        double me = getEnergy();
        if (me < 25) p = Math.min(p, 1.1);
        if (me < 10) p = Math.min(p, 0.6);
        double need = tg.energy <= 4 ? tg.energy / 4 : (tg.energy + 2) / 6;
        p = Math.min(p, Math.max(0.1, need + 0.05));
        p = Math.min(p, me - 0.05);
        return Math.min(3.0, p);
    }

    void meleeGun(long now, Foe tg) {
        if (tg == null) return;
        long age = now - tg.lastSeen;
        Point2D.Double ep = est(tg, now);
        double absB = Math.atan2(ep.y - myLocation.y, ep.x - myLocation.x);
        double dist = myLocation.distance(ep);
        curGun = gunFor(tg.id);

        double latVel = tg.speed * Math.sin(tg.head - absB);
        double advVel = tg.speed * Math.cos(tg.head - absB);
        double acc = Math.max(-2, Math.min(1, Math.abs(tg.speed) - Math.abs(tg.prevSpeed)));
        float[] f = new float[NF];
        f[0] = (float) (Math.min(dist, 1000) / 1000.0);
        f[1] = (float) (Math.min(Math.abs(latVel), 8) / 8.0);
        f[2] = (float) ((advVel + 8) / 16.0);
        f[3] = (float) ((acc + 2) / 3.0);
        f[4] = (float) wallAhead(ep, tg.head + (tg.speed < 0 ? Math.PI : 0));
        f[5] = (float) (Math.min(now - tg.lastLatChange, 60) / 60.0);

        ArrayList<MWave> ws = mWaves.get(tg.id);
        if (ws == null) { ws = new ArrayList<MWave>(); mWaves.put(tg.id, ws); }
        Iterator<MWave> it = ws.iterator();
        while (it.hasNext()) {
            MWave w = it.next();
            if (now - w.fireTime > 90) { it.remove(); continue; }
            if (age > 3) continue;
            double radius = (now - w.fireTime) * w.speed;
            if (radius >= Math.hypot(ep.x - w.fx, ep.y - w.fy)) {
                double angle = Math.atan2(ep.y - w.fy, ep.x - w.fx);
                double off = norm(angle - w.directAngle);
                double gf = Math.max(-1, Math.min(1, off / w.maxEscape * w.dir));
                addSample(w.f, (float) gf);
                it.remove();
            }
        }

        double power = meleePower(dist, tg);
        if (power < 0.1) return;
        double bulletSpeed = 20 - 3 * power;
        double maxEscape = Math.asin(8.0 / bulletSpeed);
        double sigma = Math.max(0.03, Math.min(0.25, Math.atan2(18, dist) / maxEscape * 0.9));
        double gf = bestGF(f, sigma);
        double aim = absB + tg.latDir * gf * maxEscape;
        double gunErr = norm(aim - Math.toRadians(getGunDirection()));
        setTurnGunLeft(Math.toDegrees(gunErr));

        if (age <= 2 && dist < 650 && getGunHeat() <= 0 && getEnergy() > 0.15
                && Math.abs(gunErr) < Math.atan2(15, dist)) {
            setFire(power);
        }
        if (age <= 2) {
            MWave w = new MWave();
            w.fx = getX(); w.fy = getY();
            w.fireTime = now;
            w.speed = bulletSpeed;
            w.directAngle = absB;
            w.maxEscape = maxEscape;
            w.dir = tg.latDir;
            w.f = f;
            ws.add(w);
            if (ws.size() > 60) ws.remove(0);
        }
    }

    boolean onShotLine(MShot m, Point2D.Double p, long now, double tol, double lookahead) {
        double ux = Math.cos(m.dir), uy = Math.sin(m.dir);
        double rx = p.x - m.fx, ry = p.y - m.fy;
        double along = rx * ux + ry * uy;
        double perp = Math.abs(rx * uy - ry * ux);
        double traveled = (now - m.t0) * m.vel;
        return along > traveled && along - traveled < lookahead && perp < tol;
    }

    double riskAt(Point2D.Double p, long now, Foe tg) {
        double W = getArenaWidth(), H = getArenaHeight();
        double r = 0;
        for (Foe f : foes.values()) {
            if (now - f.lastSeen > 120) continue;
            Point2D.Double fp = est(f, now);
            double d2 = Math.max(p.distanceSq(fp), 900);
            double w = 20 + f.energy;
            double a1 = Math.atan2(myLocation.y - fp.y, myLocation.x - fp.x);
            double a2 = Math.atan2(p.y - fp.y, p.x - fp.x);
            double cosA = Math.abs(Math.cos(a1 - a2));
            r += w * (1.0 + cosA) * 1e4 / d2;
            if (p.distance(fp) < 120) r += 200;
        }
        double dw = Math.min(Math.min(p.x, W - p.x), Math.min(p.y, H - p.y));
        if (dw < 90) r += (90 - dw) * 0.5;
        double[][] corners = {{0, 0}, {W, 0}, {0, H}, {W, H}};
        for (double[] c : corners) {
            double dc = Math.hypot(p.x - c[0], p.y - c[1]);
            if (dc < 170) r += (170 - dc) * 0.4;
        }
        if (tg != null) r += Math.abs(p.distance(est(tg, now)) - 380) * 0.02;
        for (MShot m : mshots) if (onShotLine(m, p, now, 45, 500)) r += 120;
        r += 0.01 * p.distance(myLocation);
        return r;
    }

    void meleeMove(long now, Foe tg) {
        boolean threatened = false;
        for (MShot m : mshots) if (onShotLine(m, myLocation, now, 40, 350)) threatened = true;
        boolean replan = meleeDest == null || now - meleeDestTime > 12
                || myLocation.distance(meleeDest) < 30 || threatened;
        if (replan) {
            double W = getArenaWidth(), H = getArenaHeight();
            double best = Double.MAX_VALUE;
            Point2D.Double bp = null;
            double[] radii = {90, 150, 230};
            for (double rad : radii) {
                for (int k = 0; k < 24; k++) {
                    Point2D.Double p = project(myLocation, k * Math.PI / 12, rad);
                    if (!(p.x > 40 && p.x < W - 40 && p.y > 40 && p.y < H - 40)) continue;
                    double risk = riskAt(p, now, tg);
                    if (risk < best) { best = risk; bp = p; }
                }
            }
            if (bp == null) bp = new Point2D.Double(W / 2, H / 2);
            meleeDest = bp;
            meleeDestTime = now;
        }
        driveTo(meleeDest);
    }

    void driveTo(Point2D.Double d) {
        double ang = Math.atan2(d.y - getY(), d.x - getX());
        double dist = Math.hypot(d.x - getX(), d.y - getY());
        double a = norm(ang - Math.toRadians(getDirection()));
        if (Math.abs(a) > Math.PI / 2) {
            setTurnLeft(Math.toDegrees(norm(a + Math.PI)));
            setBack(dist);
        } else {
            setTurnLeft(Math.toDegrees(a));
            setForward(dist);
        }
    }
}
