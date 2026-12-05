package net.sourceforge.opencamera.cameracontroller;

/** ELS Auto mode: picks the stabilization mode (Standard, Walk, Pan or Super Steady) from the
 *  camera's measured motion. Plain Java so it can be unit tested on a PC.
 *
 *  The motion is the vision estimate of the camera's turn from frame to frame, as a rate of
 *  rotation (degrees a second) about each axis: pitch (x), yaw (y) and roll (z). Over the last
 *  1.5 seconds it measures:
 *  - the steady turn: the average rate (a pan, or a turn while walking);
 *  - bounce: what moves at about 1 to 5 Hz in pitch and roll, the rhythm of footsteps. It's
 *    found as the difference between the rate smoothed over 1/6 s (which removes hand tremor)
 *    and over 0.5 s (which removes the bounce too);
 *  - deliberate movement: the spread of the rate once smoothed over 1/6 s, so hand tremor
 *    (which is always there, about 5 to 10 Hz) doesn't count against holding still.
 *  A new mode has to be seen for a while before it's used, and a mode is kept for a while once
 *  chosen, so the smoothing doesn't flicker between modes.
 */
public class ElsAutoMode {
    private static final double WINDOW_SECONDS = 1.5;
    private static final double SHORT_SECONDS = 1.0 / 6.0; // smoothing that removes tremor (zero response at 6 Hz)
    private static final double LONG_SECONDS = 0.5; // smoothing that removes footstep bounce
    // thresholds in degrees a second; leaving a mode needs the measure to fall well below
    // where it entered (hysteresis)
    static final double BOUNCE_ON = 4.0, BOUNCE_OFF = 2.5;
    static final double PAN_ON = 5.0, PAN_OFF = 3.0;
    static final double STILL_ON = 2.0, STILL_OFF = 3.0;
    private static final double CONFIRM_SECONDS = 0.6; // a new mode must be seen this long
    private static final double HOLD_SECONDS = 1.5; // and a chosen mode is kept at least this long

    private final double frameRate;
    private final int window, shortLen, longLen;
    private final double[][] rate; // ring of per-frame rates (degrees a second)
    private int count = 0; // frames added

    private int mode = ElsStabilizeMode.STANDARD;
    private int candidate = ElsStabilizeMode.STANDARD;
    private int candidateFrames = 0;
    private int framesInMode = 0;
    private double panRate, bounceRate, movement; // last measures, for the HUD and tests

    public ElsAutoMode(double frameRate) {
        this.frameRate = frameRate > 0.0 ? frameRate : 30.0;
        window = Math.max(8, (int)Math.round(this.frameRate * WINDOW_SECONDS));
        shortLen = Math.max(1, (int)Math.round(this.frameRate * SHORT_SECONDS));
        longLen = Math.max(shortLen + 2, (int)Math.round(this.frameRate * LONG_SECONDS));
        rate = new double[window + longLen][];
    }

    /**
     * Adds the camera's motion since the last call.
     * @param motion The rotation from the earlier frame's camera rays to the later one's (as the
     *               motion estimator gives it).
     * @param frames How many frames apart the two were (at least 1); the motion is spread evenly
     *               over them.
     */
    public void addMotion(double[] motion, int frames) {
        frames = Math.max(1, frames);
        double[] v = ElsMath.toRotationVector(motion);
        double k = Math.toDegrees(1.0) * frameRate / frames;
        double[] r = {v[0] * k, v[1] * k, v[2] * k};
        for(int i = 0; i < frames; i++) {
            rate[count % rate.length] = r;
            count++;
            update();
        }
    }

    /** The mode to use now: one of ElsStabilizeMode's STANDARD, WALK, PAN or SUPER_STEADY. */
    public int getMode() {
        return mode;
    }

    /** The steady turn, degrees a second. */
    public double getPanRate() {
        return panRate;
    }

    /** Footstep-like bounce in pitch and roll, degrees a second (RMS). */
    public double getBounceRate() {
        return bounceRate;
    }

    /** Movement about the steady turn, tremor left out, degrees a second (RMS). */
    public double getMovement() {
        return movement;
    }

    private double[] at(int frame) {
        return rate[frame % rate.length];
    }

    /** Mean of axis over frames [end - len + 1, end]. */
    private double mean(int end, int len, int axis) {
        double sum = 0.0;
        for(int k = end - len + 1; k <= end; k++)
            sum += at(k)[axis];
        return sum / len;
    }

    private void update() {
        framesInMode++;
        if( count < window + longLen )
            return; // not enough motion seen yet: stay in Standard
        int last = count - 1;
        int first = last - window + 1;
        // steady turn: the average rate over the window (pitch and yaw; a roll isn't a pan)
        double mx = mean(last, window, 0), my = mean(last, window, 1), mz = mean(last, window, 2);
        panRate = Math.hypot(mx, my);
        // bounce and overall movement
        double bounce = 0.0, spread = 0.0;
        double[] m = {mx, my, mz};
        for(int k = first; k <= last; k++) {
            // both smoothings centred on the same moment
            int centre = k - longLen / 2;
            for(int axis = 0; axis < 3; axis++) {
                double smooth = mean(centre + shortLen / 2, shortLen, axis);
                spread += (smooth - m[axis]) * (smooth - m[axis]);
                if( axis != 1 ) { // pitch and roll
                    double band = smooth - mean(centre + longLen / 2, longLen, axis);
                    bounce += band * band;
                }
            }
        }
        bounceRate = Math.sqrt(bounce / window);
        movement = Math.sqrt(spread / window);

        int wanted = classify();
        if( wanted == mode ) {
            candidateFrames = 0;
            return;
        }
        if( wanted != candidate ) {
            candidate = wanted;
            candidateFrames = 0;
        }
        candidateFrames++;
        if( candidateFrames >= CONFIRM_SECONDS * frameRate && framesInMode >= HOLD_SECONDS * frameRate ) {
            mode = candidate;
            framesInMode = 0;
            candidateFrames = 0;
        }
    }

    /** The mode the measures call for, with hysteresis around the current mode. */
    private int classify() {
        boolean walking = bounceRate > (mode == ElsStabilizeMode.WALK ? BOUNCE_OFF : BOUNCE_ON);
        if( walking )
            return ElsStabilizeMode.WALK;
        boolean panning = panRate > (mode == ElsStabilizeMode.PAN ? PAN_OFF : PAN_ON);
        if( panning )
            return ElsStabilizeMode.PAN;
        double stillLimit = mode == ElsStabilizeMode.SUPER_STEADY ? STILL_OFF : STILL_ON;
        if( movement < stillLimit && panRate < stillLimit )
            return ElsStabilizeMode.SUPER_STEADY;
        return ElsStabilizeMode.STANDARD;
    }
}
