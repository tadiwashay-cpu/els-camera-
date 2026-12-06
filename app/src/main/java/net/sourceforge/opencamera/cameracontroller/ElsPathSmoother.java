package net.sourceforge.opencamera.cameracontroller;

/** ELS: builds the camera path from frame-to-frame rotations and the steady "virtual" path the
 *  recording should follow. Plain Java so it can be unit tested on a PC.
 *
 *  Smoothing is a Gaussian average over the frames on both sides of each frame, so it needs the
 *  next few frames before a frame can be drawn (lookahead): ElsRenderer holds that many frames
 *  back. Because the window is symmetric, a steady pan passes through with no lag and needs no
 *  correction; only the jitter on top of it is removed.
 *
 *  If the correction would show the edge of the frame, it is scaled down. The scaling starts a
 *  few frames early (the lookahead shows what's coming), and returns slowly, so it never jumps.
 *
 *  It also gives the camera's rotation rate at each frame, for the rolling-shutter correction
 *  (see ElsWarp), and can lock the horizon: given the direction of gravity from the
 *  accelerometer, it adds a roll so the picture's horizon stays level, as far as the margin
 *  allows. Gravity is averaged in world coordinates over a couple of seconds: the vision path
 *  gives the quick changes and the accelerometer stops the slow drift, and the hand's own
 *  accelerations (which make the accelerometer point off true down) average out.
 *
 *  Frame indices start at 0 and must be added in order. Not thread safe.
 */
public class ElsPathSmoother {
    private static final int CAPACITY = 128; // frames of path kept (power of 2)
    /** Smoothing (frames) a strong mode eases back to near the edge of the margin: about what
     *  Standard uses at 30 fps, which removes tremor but follows the camera closely.
     */
    private static final double BASE_SIGMA_FRAMES = 2.25;

    private final ElsWarp warp;
    private final int lookahead;
    private final double[] sigma; // per axis: pitch, yaw, roll (frames)
    // light smoothing a strong mode falls back to near the edge of the margin (null: none)
    private final double[] baseSigma = new double[3];
    private boolean hasBase;
    private double baseFrames = BASE_SIGMA_FRAMES;
    // a change of smoothing (Auto mode) in progress: eased in, as a sudden change would jolt
    // the picture
    private double[] sigmaTarget;
    private double sigmaEase;
    private final double rampDown;
    private final double rampUp;

    // camera orientation (camera to world) of each frame, in a ring of CAPACITY
    private final double[][] orientation = new double[CAPACITY][];
    private int lastKnown = -1;

    private double fraction = 1.0; // how much of the correction is used, after ramping
    private double modeFraction = 1.0; // how much of a strong mode's smoothing is used (the rest is light smoothing)
    private double placedRoll = 0.0; // roll the horizon lock added to the frame being drawn
    private double lastAngle = 0.0;
    private double[] lastRate = {0.0, 0.0, 0.0};

    // horizon lock
    private boolean horizonLock = false;
    private double maxRoll = 0.0; // radians
    // estimated direction of gravity in world coordinates, or null: two averaging stages, as
    // two remove the sway of walking (about 2 Hz) far better than one
    private double[] gravityStage1;
    private double[] gravityWorld;
    private int gravitySamples = 0;
    // which way is down in the picture, chosen at the first estimate (so portrait clips work):
    // index into DOWN_X/DOWN_Y, or -1
    private int downAxis = -1;
    private static final double[] DOWN_X = {0.0, 1.0, 0.0, -1.0};
    private static final double[] DOWN_Y = {1.0, 0.0, -1.0, 0.0};
    private static final double MIN_HORIZONTAL = 0.2; // gravity across the picture below this: looking up or down, no horizon
    private double lastRoll = 0.0;

    // lock on a point (fixation): the target's direction in world coordinates for each frame it
    // was seen in, and which target it was (a new tap starts a new one)
    private final double[][] targetDir = new double[CAPACITY][];
    private final int[] targetIdAt = new int[CAPACITY];
    private int targetId = -1; // the current target, -1 for none
    private double targetSigma = 3.0; // frames
    private double[] targetView; // where the target is held in the steady picture (a ray), or null until placed

    /**
     * @param warp        The warp geometry, for the margin limit.
     * @param lookahead   Frames of lookahead (on each side of a frame) used for smoothing.
     * @param sigma       Smoothing strength: the Gaussian's width in frames.
     * @param rampDown    Per frame, how quickly the correction may fade as the edge comes near.
     * @param rampUp      Per frame, how quickly it comes back after.
     */
    public ElsPathSmoother(ElsWarp warp, int lookahead, double sigma, double rampDown, double rampUp) {
        this(warp, lookahead, new double[]{sigma, sigma, sigma}, rampDown, rampUp);
    }

    /** As the other constructor, with a smoothing strength (frames) for each axis of rotation:
     *  pitch, yaw and roll (see ElsStabilizeMode).
     */
    public ElsPathSmoother(ElsWarp warp, int lookahead, double[] sigma, double rampDown, double rampUp) {
        this.warp = warp;
        this.lookahead = Math.max(0, Math.min(lookahead, CAPACITY / 4));
        this.sigma = new double[3];
        for(int i = 0; i < 3; i++)
            this.sigma[i] = Math.max(0.5, sigma[i]);
        setBaseSigma(BASE_SIGMA_FRAMES);
        this.rampDown = rampDown;
        this.rampUp = rampUp;
        java.util.Arrays.fill(targetIdAt, -1);
    }

    public int getLookahead() {
        return lookahead;
    }

    /** The light smoothing (frames) that a stronger mode eases back to near the edge of the
     *  margin; the default suits 30 fps.
     */
    public void setBaseSigma(double frames) {
        baseFrames = frames;
        updateBase();
    }

    private void updateBase() {
        boolean stronger = false;
        for(int i = 0; i < 3; i++) {
            baseSigma[i] = Math.min(sigma[i], Math.max(0.5, baseFrames));
            stronger |= sigma[i] > baseSigma[i] * 1.01;
        }
        hasBase = stronger;
    }

    /**
     * Changes the smoothing strength while running (Auto mode), easing to it.
     * @param frames     The new strength per axis (pitch, yaw, roll), in frames.
     * @param easeFrames Roughly how many frames the change takes.
     */
    public void setSigma(double[] frames, double easeFrames) {
        sigmaTarget = new double[3];
        for(int i = 0; i < 3; i++)
            sigmaTarget[i] = Math.max(0.5, frames[i]);
        sigmaEase = easeFrames <= 1.0 ? 1.0 : 1.0 / easeFrames;
    }

    /** The smoothing strength in use now, per axis (frames). */
    public double[] getSigma() {
        return sigma.clone();
    }

    /** One frame's step of a change of smoothing (see setSigma()). Eased on a log scale, so
     *  going from light to strong smoothing takes as long as going back.
     */
    private void easeSigma() {
        if( sigmaTarget == null )
            return;
        boolean done = true;
        for(int i = 0; i < 3; i++) {
            double log = Math.log(sigma[i]), target = Math.log(sigmaTarget[i]);
            double next = log + (target - log) * sigmaEase;
            if( Math.abs(target - next) < 0.005 )
                next = target;
            else
                done = false;
            sigma[i] = Math.exp(next);
        }
        if( done )
            sigmaTarget = null;
        updateBase();
    }

    /**
     * @param on      Whether to level the horizon (needs addGravity()).
     * @param maxRoll The most roll it may add, in radians. Larger tilts are levelled only this
     *                far (softly), so the stabilization keeps most of the margin.
     */
    public void setHorizonLock(boolean on, double maxRoll) {
        this.horizonLock = on && maxRoll > 0.0;
        this.maxRoll = maxRoll;
    }

    /**
     * Adds an accelerometer reading taken during frame (frame), which must already be known
     * (frame <= getLastKnown()).
     * @param gravity Direction of gravity (down) in that frame's camera coordinates: x right,
     *                y down, z forward. Any length.
     * @param alpha   How much this reading counts in each averaging stage (time between
     *                readings / averaging time; about 1 s works well).
     */
    public void addGravity(int frame, double[] gravity, double alpha) {
        if( lastKnown < 0 || frame > lastKnown || frame < Math.max(0, lastKnown - CAPACITY + 1) )
            return;
        double n = Math.sqrt(gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2]);
        if( n < 1.0e-9 )
            return;
        double[] g = ElsMath.apply(ElsMath.toMatrix(orientation[frame & (CAPACITY - 1)]), new double[]{gravity[0] / n, gravity[1] / n, gravity[2] / n});
        gravitySamples++;
        if( gravityWorld == null ) {
            gravityStage1 = g;
            gravityWorld = g;
            return;
        }
        if( 1.0 / gravitySamples > alpha ) {
            // at first, a plain average of every reading so far, so it settles quickly (the
            // second stage would give the first, noisiest readings too much weight)
            gravityStage1 = blend(gravityStage1, g, 1.0 / gravitySamples);
            gravityWorld = gravityStage1;
            return;
        }
        gravityStage1 = blend(gravityStage1, g, alpha);
        gravityWorld = blend(gravityWorld, gravityStage1, alpha);
    }

    /** a moved a fraction k of the way to b, as a unit vector. */
    private static double[] blend(double[] a, double[] b, double k) {
        double x = a[0] + k * (b[0] - a[0]);
        double y = a[1] + k * (b[1] - a[1]);
        double z = a[2] + k * (b[2] - a[2]);
        double len = Math.sqrt(x * x + y * y + z * z);
        return len > 1.0e-9 ? new double[]{x / len, y / len, z / len} : a;
    }

    /**
     * Lock on a point: where the target was seen in frame (frame), which must already be known.
     * The steady camera then keeps the target where it was in the picture when it was chosen,
     * following it smoothly if it moves.
     * @param id  Which target: a new id (a new tap) starts a new one, placed where it is seen.
     * @param ray The target's direction in that frame's camera coordinates.
     * @param sigmaFrames How smoothly to follow the target (frames).
     */
    public void addTarget(int frame, int id, double[] ray, double sigmaFrames) {
        if( lastKnown < 0 || frame > lastKnown || frame < Math.max(0, lastKnown - CAPACITY + 1) )
            return;
        double n = Math.sqrt(ray[0] * ray[0] + ray[1] * ray[1] + ray[2] * ray[2]);
        if( n < 1.0e-9 )
            return;
        if( id != targetId ) {
            targetId = id;
            targetView = null;
        }
        targetSigma = Math.max(0.5, sigmaFrames);
        int i = frame & (CAPACITY - 1);
        targetDir[i] = ElsMath.apply(ElsMath.toMatrix(orientation[i]), new double[]{ray[0] / n, ray[1] / n, ray[2] / n});
        targetIdAt[i] = id;
    }

    /** Stops locking on a point. */
    public void clearTarget() {
        targetId = -1;
        targetView = null;
    }

    /** Turns the steady camera of frame m (correction q) so the target is held where it should
     *  be in the picture. Only the main call for a frame (place = true) may place a new target.
     */
    private double[] withTarget(int m, int oldest, int limit, double[] q, boolean place) {
        if( targetId < 0 )
            return q;
        // the target's smoothed direction around frame m, from the frames it was seen in
        int future = Math.max(0, Math.min(lookahead, limit - m));
        int past = Math.max(0, Math.min(lookahead, m - oldest));
        int radius = Math.min(future, past);
        double x = 0.0, y = 0.0, z = 0.0;
        for(int k = -radius; k <= radius; k++) {
            int i = (m + k) & (CAPACITY - 1);
            if( m + k > lastKnown || targetIdAt[i] != targetId || targetDir[i] == null )
                continue;
            double w = Math.exp(-0.5 * k * k / (targetSigma * targetSigma));
            x += w * targetDir[i][0];
            y += w * targetDir[i][1];
            z += w * targetDir[i][2];
        }
        double n = Math.sqrt(x * x + y * y + z * z);
        if( n < 1.0e-9 )
            return q; // not seen around this frame
        double[] b = {x / n, y / n, z / n};
        double[] qm = orientationAt(m, oldest);
        double[] steady = ElsMath.mul(qm, q); // steady camera to world
        if( targetView == null ) {
            if( !place )
                return q;
            // hold it where it is now, but inside the picture
            double[] v = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(steady)), b);
            if( v[2] < 0.1 )
                return q;
            double tx = Math.max(-0.8 * warp.viewTanX(), Math.min(0.8 * warp.viewTanX(), v[0] / v[2]));
            double ty = Math.max(-0.8 * warp.viewTanY(), Math.min(0.8 * warp.viewTanY(), v[1] / v[2]));
            double len = Math.sqrt(tx * tx + ty * ty + 1.0);
            targetView = new double[]{tx / len, ty / len, 1.0 / len};
        }
        // the smallest turn (in world coordinates) taking where the target is held to where it is
        double[] a = ElsMath.apply(ElsMath.toMatrix(steady), targetView);
        double cx = a[1] * b[2] - a[2] * b[1], cy = a[2] * b[0] - a[0] * b[2], cz = a[0] * b[1] - a[1] * b[0];
        double sin = Math.sqrt(cx * cx + cy * cy + cz * cz);
        double cos = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        if( sin < 1.0e-12 )
            return q;
        double angle = Math.atan2(sin, cos) / sin;
        double[] turn = ElsMath.fromRotationVector(cx * angle, cy * angle, cz * angle);
        // steady' = turn * steady, so the correction is Q^-1 turn Q q
        return ElsMath.normalize(ElsMath.mul(ElsMath.conj(qm), ElsMath.mul(turn, steady)));
    }

    /** The camera's rotation per frame around frame m, as the rotation vector of the
     *  frame-to-frame motion (see addMotion()), averaged over the frames either side.
     */
    private double[] rate(int m, int oldest) {
        int a = Math.max(m - 1, oldest);
        int b = Math.min(m + 1, lastKnown);
        if( b <= a )
            return new double[]{0.0, 0.0, 0.0};
        double[] motion = ElsMath.mul(ElsMath.conj(orientationAt(b, oldest)), orientationAt(a, oldest));
        double[] r = ElsMath.toRotationVector(motion);
        double steps = b - a;
        return new double[]{r[0] / steps, r[1] / steps, r[2] / steps};
    }

    /** Adds the horizon lock's roll to correction q of frame m. */
    private double[] withHorizon(int m, int oldest, double[] q) {
        if( !horizonLock || gravityWorld == null )
            return q;
        // gravity seen by the steady camera: V^-1 G, with V = Q R
        double[] real = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(orientationAt(m, oldest))), gravityWorld);
        double[] g = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(q)), real);
        double across = Math.sqrt(g[0] * g[0] + g[1] * g[1]);
        if( across < MIN_HORIZONTAL )
            return q;
        if( downAxis < 0 ) {
            double best = -2.0;
            for(int i = 0; i < 4; i++) {
                double d = (DOWN_X[i] * g[0] + DOWN_Y[i] * g[1]) / across;
                if( d > best ) {
                    best = d;
                    downAxis = i;
                }
            }
        }
        double tx = DOWN_X[downAxis], ty = DOWN_Y[downAxis];
        // the roll that turns the picture's down onto gravity: the angle from the axis to gravity
        double roll = Math.atan2(tx * g[1] - ty * g[0], tx * g[0] + ty * g[1]);
        // soft limit, and fade out as the view turns towards straight up or down
        double weight = Math.min(1.0, (across - MIN_HORIZONTAL) / 0.3);
        roll = weight * softLimit(roll, maxRoll);
        return ElsMath.mul(q, ElsMath.fromRotationVector(0.0, 0.0, roll));
    }

    /** x unchanged up to 60% of limit, then easing smoothly towards limit (never past it). */
    static double softLimit(double x, double limit) {
        double knee = 0.6 * limit;
        double ax = Math.abs(x);
        if( ax <= knee )
            return x;
        double rest = limit - knee;
        return Math.signum(x) * (knee + rest * Math.tanh((ax - knee) / rest));
    }

    /** Index of the last frame whose orientation is known, or -1. */
    public int getLastKnown() {
        return lastKnown;
    }

    /**
     * Adds the motion from frame (from) to frame (to), where from is the last frame added
     * (or -1 for the very first frame, whose motion is ignored). If frames were skipped (to >
     * from + 1), the motion is shared evenly between them.
     * @param motion Rotation taking camera rays of frame (from) to camera rays of frame (to):
     *               a static point seen along ray r in frame (from) is seen along motion * r.
     */
    public void addMotion(int from, int to, double[] motion) {
        if( to <= lastKnown )
            return;
        if( lastKnown < 0 ) {
            // first frame defines the world
            for(int k = 0; k <= to; k++)
                orientation[k & (CAPACITY - 1)] = ElsMath.identity();
            lastKnown = to;
            return;
        }
        if( from != lastKnown )
            from = lastKnown; // keep the chain intact; treat the motion as since the last known frame
        int steps = to - from;
        double[] step = steps == 1 ? motion : ElsMath.scale(motion, 1.0 / steps);
        double[] stepInverse = ElsMath.conj(step);
        double[] q = orientation[from & (CAPACITY - 1)];
        for(int k = from + 1; k <= to; k++) {
            // r_k = M r_{k-1} for camera rays, so camera-to-world Q_k = Q_{k-1} M^-1
            q = ElsMath.normalize(ElsMath.mul(q, stepInverse));
            orientation[k & (CAPACITY - 1)] = q;
        }
        lastKnown = to;
    }

    /**
     * The rotation taking camera rays of frame (from) to camera rays of frame (to): a static point
     * seen along ray r in frame (from) is seen along relative * r in frame (to). Null if either
     * frame's orientation isn't known (yet, or any more).
     */
    public double[] relative(int from, int to) {
        if( lastKnown < 0 || from > lastKnown || to > lastKnown )
            return null;
        int oldest = Math.max(0, lastKnown - CAPACITY + 1);
        if( from < oldest || to < oldest )
            return null;
        double[] qFrom = orientation[from & (CAPACITY - 1)];
        double[] qTo = orientation[to & (CAPACITY - 1)];
        return ElsMath.normalize(ElsMath.mul(ElsMath.conj(qTo), qFrom));
    }

    private double[] orientationAt(int index, int oldest) {
        if( index > lastKnown )
            index = lastKnown; // not known yet: assume the camera stayed still
        if( index < oldest )
            index = oldest;
        return orientation[index & (CAPACITY - 1)];
    }

    /** The full (unlimited) correction for frame m as a rotation vector, using frames up to
     *  limit.
     */
    private double[] fullCorrection(int m, int limit, int oldest, double[] sigma) {
        int future = Math.max(0, Math.min(lookahead, limit - m));
        int past = Math.max(0, Math.min(lookahead, m - oldest));
        int radius = Math.min(future, past); // symmetric, so a steady pan has no lag
        double[] qm = orientationAt(m, oldest);
        double[] qmInverse = ElsMath.conj(qm);
        // each axis (pitch, yaw, roll in frame m's camera coordinates) has its own weights
        double sx = 0.0, sy = 0.0, sz = 0.0, wx = 1.0, wy = 1.0, wz = 1.0; // frame m: weight 1, offset 0
        for(int k = -radius; k <= radius; k++) {
            if( k == 0 )
                continue;
            double[] d = ElsMath.toRotationVector(ElsMath.mul(qmInverse, orientationAt(m + k, oldest)));
            double ax = Math.exp(-0.5 * k * k / (sigma[0] * sigma[0]));
            double ay = Math.exp(-0.5 * k * k / (sigma[1] * sigma[1]));
            double az = Math.exp(-0.5 * k * k / (sigma[2] * sigma[2]));
            sx += ax * d[0];
            sy += ay * d[1];
            sz += az * d[2];
            wx += ax;
            wy += ay;
            wz += az;
        }
        return new double[]{sx / wx, sy / wy, sz / wz};
    }

    /**
     * The correction for frame m: the rotation taking the virtual (steady) camera's rays to the
     * real camera's rays, for ElsWarp. Call once per frame, in order, as it updates the ramping.
     */
    public double[] correction(int m) {
        if( lastKnown < 0 )
            return ElsMath.identity();
        int oldest = Math.max(0, lastKnown - CAPACITY + 1);
        if( m < oldest )
            m = oldest;
        int limit = Math.max(m, lastKnown);
        easeSigma();
        double[] rate = rate(m, oldest);
        double[] mode = steadyCorrection(m, limit, oldest, sigma, true);
        double[] base = hasBase ? steadyCorrection(m, limit, oldest, baseSigma, false) : null;
        int future = Math.min(lookahead, limit - m);

        // 1. a strong mode near the edge of the margin eases towards light (Standard) smoothing,
        // which still removes tremor; now and over the frames we can already see coming
        double[] q = mode;
        if( base != null ) {
            double target = blendFit(base, mode, rate);
            for(int j = 1; j <= future && target > 0.0; j++) {
                double ahead = j * rampDown;
                if( ahead >= target )
                    break; // later frames can't lower the target any more
                double fit = blendFit(steadyCorrection(m + j, limit, oldest, baseSigma, false),
                        steadyCorrection(m + j, limit, oldest, sigma, false), rate(m + j, oldest));
                target = Math.min(target, fit + ahead);
            }
            modeFraction = Math.min(Math.min(1.0, target), modeFraction + rampUp);
            q = slerp(base, mode, modeFraction);
        }

        // 2. if even that would show the edge, scale the correction down, in the same way
        double target = warp.fitFraction(q, rate);
        for(int j = 1; j <= future && target > 0.0; j++) {
            double ahead = j * rampDown;
            if( ahead >= target )
                break;
            double[] qj = steadyCorrection(m + j, limit, oldest, sigma, false);
            if( base != null )
                qj = slerp(steadyCorrection(m + j, limit, oldest, baseSigma, false), qj, modeFraction);
            double fit = warp.fitFraction(qj, rate(m + j, oldest));
            target = Math.min(target, fit + ahead);
        }
        fraction = Math.min(Math.min(1.0, target), fraction + rampUp);
        double[] result = fraction >= 1.0 ? q : ElsMath.scale(q, fraction);
        lastAngle = ElsMath.angle(result);
        lastRoll = fraction * placedRoll;
        lastRate = rate;
        return result;
    }

    /** The full correction for frame m with smoothing sigma, with the lock on a point and the
     *  horizon lock. main: the call for the frame being drawn (which may place a new target and
     *  records the roll added).
     */
    private double[] steadyCorrection(int m, int limit, int oldest, double[] sigma, boolean main) {
        double[] full = fullCorrection(m, limit, oldest, sigma);
        double[] q = withTarget(m, oldest, limit, ElsMath.fromRotationVector(full[0], full[1], full[2]), main);
        double[] result = withHorizon(m, oldest, q);
        if( main )
            placedRoll = ElsMath.toRotationVector(ElsMath.mul(ElsMath.conj(q), result))[2];
        return result;
    }

    /** Rotation a turned a fraction t of the way to rotation b. */
    private static double[] slerp(double[] a, double[] b, double t) {
        if( t >= 1.0 )
            return b;
        if( t <= 0.0 )
            return a;
        return ElsMath.normalize(ElsMath.mul(a, ElsMath.scale(ElsMath.mul(ElsMath.conj(a), b), t)));
    }

    /** The largest t in [0, 1] such that slerp(base, mode, t) fits; 0 if base doesn't fit. */
    private double blendFit(double[] base, double[] mode, double[] rate) {
        if( warp.fits(mode, rate) )
            return 1.0;
        if( !warp.fits(base, rate) )
            return 0.0;
        double lo = 0.0, hi = 1.0;
        for(int i = 0; i < 10; i++) {
            double mid = 0.5 * (lo + hi);
            if( warp.fits(slerp(base, mode, mid), rate) )
                lo = mid;
            else
                hi = mid;
        }
        return lo;
    }

    /** The camera's rotation rate at the last corrected frame, for ElsWarp's rolling-shutter
     *  correction: the rotation vector of the motion per frame.
     */
    public double[] getLastRate() {
        return lastRate;
    }

    /** The roll the horizon lock added to the last frame, in radians (about; 0 if off). */
    public double getLastRoll() {
        return lastRoll;
    }

    /** The fraction of the correction used for the last frame (1 = all of it). */
    public double getFraction() {
        return fraction;
    }

    /** The size of the last correction, in radians. */
    public double getLastAngle() {
        return lastAngle;
    }
}
