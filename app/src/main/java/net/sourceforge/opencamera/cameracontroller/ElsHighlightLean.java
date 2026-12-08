package net.sourceforge.opencamera.cameracontroller;

/** ELS Phase 9: protects highlights by leaning the camera's exposure a little darker in
 *  contrasty scenes.
 *
 *  A clipped highlight (a white sky, a window) can't be brought back after the camera has taken
 *  the picture, but a slightly dark middle can: the adaptive light (ElsToneAdapter) lifts it
 *  again. So when enough of the picture is clipped while its middle isn't bright, the exposure is
 *  leaned a third of a stop darker, and at most MAX_STEPS thirds.
 *
 *  It doesn't lean in a scene that is bright all over (snow, a white wall: that is the camera's
 *  own exposure to judge) or a dark one (at night, a darker picture is a noisier one once lifted,
 *  and street lamps are small). It goes back a step once one step brighter would clip hardly
 *  anything. Between the two thresholds nothing changes, and every change waits for the camera's
 *  exposure to settle after the last one, so it doesn't flicker.
 *
 *  Phase 10 night lift (setNightLift): in a dark scene (the middle of the picture, as it would be
 *  without the lean, below DARK_MEDIAN) the exposure is leaned brighter instead, by NIGHT_STEPS
 *  thirds at once, as long as that wouldn't clip much more of the picture. The camera then uses
 *  more sensor gain (and a longer shutter where the frame rate allows), which is cleaner than
 *  brightening the picture afterwards. It goes back once the scene is bright enough
 *  (NIGHT_ENOUGH_MEDIAN) or the lift clips too much. Negative steps are brighter.
 *
 *  Measured from the grey copy (one byte a pixel, gamma encoded). Plain Java so it can be unit
 *  tested on a PC. Call from one thread.
 */
public class ElsHighlightLean {
    /** The most it leans, in thirds of a stop. */
    public static final int MAX_STEPS = 2;
    /** Grey levels at or above this count as clipped. */
    static final int CLIP_LEVEL = 250;
    /** Lean one step more when at least this share of the picture is clipped. */
    static final double CLIPPED_MORE = 0.02;
    /** Lean one step less when one step brighter would clip less than this. */
    static final double CLIPPED_LESS = 0.004;
    /** Only lean while the middle of the picture (as it would be without leaning) is between
     *  these (0-1): not a dark scene, nor one bright all over. */
    static final double MIN_MEDIAN = 0.15, MAX_MEDIAN = 0.6;
    /** A reason to change must last this long... */
    static final double PERSIST_SECONDS = 1.0;
    /** ... and the last change must be this long ago (the camera's exposure settles meanwhile). */
    static final double HOLD_SECONDS = 2.5;
    /** A third of a stop more light makes a gamma-encoded grey level about this much brighter:
     *  (2^(1/3))^(1/2.2). */
    static final double STEP_GAIN = Math.pow(2.0, 1.0 / 3.0 / 2.2);

    /** The night lift, in thirds of a stop brighter. */
    public static final int NIGHT_STEPS = 3;
    /** Lift a scene whose middle (as without the lean) is darker than this... */
    static final double DARK_MEDIAN = 0.15;
    /** ... and stop lifting once it is at least this bright. */
    static final double NIGHT_ENOUGH_MEDIAN = 0.25;
    /** Lift only if that would clip less than this share (street lamps are allowed to)... */
    static final double NIGHT_CLIP_LIMIT = 0.03;
    /** ... and drop it if it clips this much. */
    static final double NIGHT_CLIP_DROP = 0.05;
    /** Night lift reasons need to last only this long (dark scenes don't flicker in and out). */
    static final double NIGHT_PERSIST_SECONDS = 0.5;

    private static final int STEP = 4; // sample every 4th pixel in each direction
    private final int[] histogram = new int[256];
    private int steps = 0;
    private double lastChange = Double.NEGATIVE_INFINITY;
    private double moreSince = -1.0, lessSince = -1.0;
    private double lastClipped = 0.0, lastMedian = 0.0;
    private boolean nightLift = false;
    private boolean protectHighlights = true;
    private boolean userBrightened = false;
    private double liftSince = -1.0, dropSince = -1.0;

    /** Whether to lean darker for highlights (on by default). */
    public void setProtectHighlights(boolean on) {
        protectHighlights = on;
    }

    /** The user has set the exposure brighter themselves (e.g. for night, then forgot it in
     *  daylight): then a scene bright all over that clips is leaned darker too. */
    public void setUserBrightened(boolean on) {
        userBrightened = on;
    }

    /** Phase 10: also lean brighter in dark scenes. */
    public void setNightLift(boolean on) {
        nightLift = on;
    }

    /** Measures a frame's grey copy taken at time nowSeconds (any origin), and returns the lean to
     *  use now, in thirds of a stop darker (-NIGHT_STEPS, brighter, to MAX_STEPS). */
    public int update(byte[] luma, int width, int height, double nowSeconds) {
        if( luma == null || width <= 0 || height <= 0 || luma.length < width * height )
            return steps;
        java.util.Arrays.fill(histogram, 0);
        int count = 0;
        for(int y = STEP / 2; y < height; y += STEP) {
            int row = y * width;
            for(int x = STEP / 2; x < width; x += STEP) {
                histogram[luma[row + x] & 0xFF]++;
                count++;
            }
        }
        if( count == 0 )
            return steps;
        double clipped = shareFrom(CLIP_LEVEL, count);
        // what would clip one step brighter
        double clippedBrighter = shareFrom((int)Math.floor(CLIP_LEVEL / STEP_GAIN), count);
        // the middle as it would be without the lean
        double median = Math.min(1.0, median(count) * Math.pow(STEP_GAIN, steps));
        lastClipped = clipped;
        lastMedian = median;
        boolean contrasty = median >= MIN_MEDIAN && (median <= MAX_MEDIAN || userBrightened);
        boolean more = protectHighlights && steps >= 0 && steps < MAX_STEPS && contrasty && clipped >= CLIPPED_MORE;
        boolean less = steps > 0 && (!protectHighlights || !contrasty || clippedBrighter < CLIPPED_LESS);
        // night lift: straight to NIGHT_STEPS brighter, and straight back
        // (what would clip NIGHT_STEPS brighter: only where it is lifted from)
        double clippedLifted = steps > -NIGHT_STEPS ? shareFrom((int)Math.floor(CLIP_LEVEL / Math.pow(STEP_GAIN, NIGHT_STEPS + steps)), count) : clipped;
        boolean lift = nightLift && steps <= 0 && steps > -NIGHT_STEPS && median < DARK_MEDIAN && clippedLifted < NIGHT_CLIP_LIMIT;
        boolean drop = steps < 0 && (!nightLift || median >= NIGHT_ENOUGH_MEDIAN || clipped >= NIGHT_CLIP_DROP);
        moreSince = more ? (moreSince < 0.0 ? nowSeconds : moreSince) : -1.0;
        lessSince = less ? (lessSince < 0.0 ? nowSeconds : lessSince) : -1.0;
        liftSince = lift ? (liftSince < 0.0 ? nowSeconds : liftSince) : -1.0;
        dropSince = drop ? (dropSince < 0.0 ? nowSeconds : dropSince) : -1.0;
        if( drop && nowSeconds - dropSince >= NIGHT_PERSIST_SECONDS ) {
            // back to the camera's own exposure (no hold: a clipping lift should go at once)
            steps = 0;
            changed(nowSeconds);
        }
        else if( lift && nowSeconds - liftSince >= NIGHT_PERSIST_SECONDS && nowSeconds - lastChange >= HOLD_SECONDS ) {
            steps = -NIGHT_STEPS;
            changed(nowSeconds);
        }
        else if( nowSeconds - lastChange >= HOLD_SECONDS ) {
            if( more && nowSeconds - moreSince >= PERSIST_SECONDS ) {
                steps++;
                changed(nowSeconds);
            }
            else if( less && nowSeconds - lessSince >= PERSIST_SECONDS ) {
                steps--;
                changed(nowSeconds);
            }
        }
        return steps;
    }

    private void changed(double nowSeconds) {
        lastChange = nowSeconds;
        moreSince = -1.0;
        lessSince = -1.0;
        liftSince = -1.0;
        dropSince = -1.0;
    }

    private double shareFrom(int level, int count) {
        int sum = 0;
        for(int i = Math.max(0, level); i < 256; i++)
            sum += histogram[i];
        return sum / (double)count;
    }

    private double median(int count) {
        int want = Math.max(1, (count + 1) / 2);
        int sum = 0;
        for(int i = 0; i < 256; i++) {
            sum += histogram[i];
            if( sum >= want )
                return (i + 0.5) / 255.0;
        }
        return 1.0;
    }

    public int getSteps() {
        return steps;
    }

    /** The share of the last frame that was clipped (0-1), for the diagnostics. */
    public double getLastClipped() {
        return lastClipped;
    }

    /** The middle of the last frame as it would be without the lean (0-1). */
    public double getLastMedian() {
        return lastMedian;
    }
}
