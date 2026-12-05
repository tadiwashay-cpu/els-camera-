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

    private final ElsWarp warp;
    private final int lookahead;
    private final double sigma;
    private final double rampDown;
    private final double rampUp;

    // camera orientation (camera to world) of each frame, in a ring of CAPACITY
    private final double[][] orientation = new double[CAPACITY][];
    private int lastKnown = -1;

    private double fraction = 1.0; // how much of the correction is used, after ramping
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

    /**
     * @param warp        The warp geometry, for the margin limit.
     * @param lookahead   Frames of lookahead (on each side of a frame) used for smoothing.
     * @param sigma       Smoothing strength: the Gaussian's width in frames.
     * @param rampDown    Per frame, how quickly the correction may fade as the edge comes near.
     * @param rampUp      Per frame, how quickly it comes back after.
     */
    public ElsPathSmoother(ElsWarp warp, int lookahead, double sigma, double rampDown, double rampUp) {
        this.warp = warp;
        this.lookahead = Math.max(0, Math.min(lookahead, CAPACITY / 4));
        this.sigma = Math.max(0.5, sigma);
        this.rampDown = rampDown;
        this.rampUp = rampUp;
    }

    public int getLookahead() {
        return lookahead;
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
    private double[] fullCorrection(int m, int limit, int oldest) {
        int future = Math.max(0, Math.min(lookahead, limit - m));
        int past = Math.max(0, Math.min(lookahead, m - oldest));
        int radius = Math.min(future, past); // symmetric, so a steady pan has no lag
        double[] qm = orientationAt(m, oldest);
        double[] qmInverse = ElsMath.conj(qm);
        double sx = 0.0, sy = 0.0, sz = 0.0, sw = 0.0;
        for(int k = -radius; k <= radius; k++) {
            if( k == 0 ) {
                sw += 1.0;
                continue;
            }
            double w = Math.exp(-0.5 * k * k / (sigma * sigma));
            double[] d = ElsMath.toRotationVector(ElsMath.mul(qmInverse, orientationAt(m + k, oldest)));
            sx += w * d[0];
            sy += w * d[1];
            sz += w * d[2];
            sw += w;
        }
        return new double[]{sx / sw, sy / sw, sz / sw};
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
        double[] full = fullCorrection(m, limit, oldest);
        double[] plain = ElsMath.fromRotationVector(full[0], full[1], full[2]);
        double[] q = withHorizon(m, oldest, plain);
        double[] rate = rate(m, oldest);

        // how much of the correction fits, now and over the frames we can already see coming
        double target = warp.fitFraction(q, rate);
        int future = Math.min(lookahead, limit - m);
        for(int j = 1; j <= future && target > 0.0; j++) {
            double ahead = j * rampDown;
            if( ahead >= target )
                break; // later frames can't lower the target any more
            double[] f = fullCorrection(m + j, limit, oldest);
            double[] qj = withHorizon(m + j, oldest, ElsMath.fromRotationVector(f[0], f[1], f[2]));
            double fit = warp.fitFraction(qj, rate(m + j, oldest));
            target = Math.min(target, fit + ahead);
        }
        fraction = Math.min(Math.min(1.0, target), fraction + rampUp);
        double[] result = fraction >= 1.0 ? q : ElsMath.scale(q, fraction);
        lastAngle = ElsMath.angle(result);
        lastRoll = fraction * ElsMath.toRotationVector(ElsMath.mul(ElsMath.conj(plain), q))[2];
        lastRate = rate;
        return result;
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
