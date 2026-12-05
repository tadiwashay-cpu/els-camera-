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
        double[] q = ElsMath.fromRotationVector(full[0], full[1], full[2]);

        // how much of the correction fits, now and over the frames we can already see coming
        double target = warp.fitFraction(q);
        int future = Math.min(lookahead, limit - m);
        for(int j = 1; j <= future && target > 0.0; j++) {
            double ahead = j * rampDown;
            if( ahead >= target )
                break; // later frames can't lower the target any more
            double[] f = fullCorrection(m + j, limit, oldest);
            double fit = warp.fitFraction(ElsMath.fromRotationVector(f[0], f[1], f[2]));
            target = Math.min(target, fit + ahead);
        }
        fraction = Math.min(Math.min(1.0, target), fraction + rampUp);
        lastAngle = fraction * Math.sqrt(full[0] * full[0] + full[1] * full[1] + full[2] * full[2]);
        return fraction >= 1.0 ? q : ElsMath.scale(q, fraction);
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
