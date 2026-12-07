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

    private static final int STEP = 4; // sample every 4th pixel in each direction
    private final int[] histogram = new int[256];
    private int steps = 0;
    private double lastChange = Double.NEGATIVE_INFINITY;
    private double moreSince = -1.0, lessSince = -1.0;
    private double lastClipped = 0.0, lastMedian = 0.0;

    /** Measures a frame's grey copy taken at time nowSeconds (any origin), and returns the lean to
     *  use now, in thirds of a stop darker (0 to MAX_STEPS). */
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
        boolean contrasty = median >= MIN_MEDIAN && median <= MAX_MEDIAN;
        boolean more = steps < MAX_STEPS && contrasty && clipped >= CLIPPED_MORE;
        boolean less = steps > 0 && (!contrasty || clippedBrighter < CLIPPED_LESS);
        moreSince = more ? (moreSince < 0.0 ? nowSeconds : moreSince) : -1.0;
        lessSince = less ? (lessSince < 0.0 ? nowSeconds : lessSince) : -1.0;
        if( nowSeconds - lastChange >= HOLD_SECONDS ) {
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
