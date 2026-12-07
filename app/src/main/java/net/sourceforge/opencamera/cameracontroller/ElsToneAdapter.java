package net.sourceforge.opencamera.cameracontroller;

/** ELS Phase 9: adaptive brightness for video, adjusted like the eye adapts.
 *
 *  Each analysed frame's grey copy gives a histogram. From it come two targets:
 *  - a black point: lifts a milky, grey floor back to black (at most a little);
 *  - a gamma: brings a dark frame's middle grey part way up towards normal brightness (and an
 *    overly bright one slightly down). Only part way, so night still looks like night, and the
 *    lift is limited when the frame is very dark, where lifting would mostly show noise.
 *  - Phase 10, a white point for dark scenes: when nothing in the frame is near white (a dim
 *    room at night), the picture is stretched so its brightest part (top 0.5%) comes up to
 *    WHITE_TARGET, at most (1 + MAX_LIFT) times. Done before the gamma, which is then chosen
 *    for the stretched middle.
 *  The values in use ease towards the targets over time: quickly when the scene gets brighter
 *  (so highlights don't stay blown out) and slowly when it gets darker, like the eye.
 *
 *  Pure Java, so it can be tested without a phone. measure() is called on the analysis thread
 *  and update() on the GL thread.
 */
public class ElsToneAdapter {
    /** Middle grey to aim for (gamma-encoded, 0-1). */
    static final float TARGET_MEDIAN = 0.45f;
    /** How much of the way to the target to go: 1 would make every scene equally bright. */
    static final float STRENGTH = 0.85f;
    static final float MIN_GAMMA = 0.55f; // the most a dark frame is lifted
    static final float MIN_GAMMA_VERY_DARK = 0.68f; // ... when it is nearly black: mostly noise
    /** The limit moves from MIN_GAMMA_VERY_DARK to MIN_GAMMA as the middle goes between these. */
    static final float VERY_DARK = 0.03f, DARK = 0.10f;
    static final float MAX_GAMMA = 1.08f; // the most a bright frame is darkened
    static final float MAX_BLACK = 0.06f;
    /** Phase 10: stretch a frame whose brightest 0.5% is below this up to it... */
    static final float WHITE_TARGET = 0.85f;
    /** ... by at most 1 + this (a gain on the gamma-encoded values). */
    static final float MAX_LIFT = 1.0f;
    /** Seconds to settle: towards a darker picture (the scene got brighter), and towards a
     *  brighter picture (the scene got darker). */
    static final float TAU_DARKEN = 0.3f;
    static final float TAU_BRIGHTEN = 1.5f;

    private static final int BINS = 256;
    private static final int STEP = 4; // sample every 4th pixel in each direction

    private volatile float targetBlack = 0.0f;
    private volatile float targetGamma = 1.0f;
    private volatile float targetLift = 0.0f;
    private volatile boolean hasTarget = false;

    private float black = 0.0f;
    private float gamma = 1.0f;
    private float lift = 0.0f;
    private long lastTimestampNs = 0;
    private boolean started = false;

    private final int[] histogram = new int[BINS];

    /** Measures a frame's grey copy (one byte a pixel, row by row) and sets new targets. */
    public void measure(byte[] luma, int width, int height) {
        if( luma == null || width <= 0 || height <= 0 || luma.length < width * height )
            return;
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
            return;
        float p01 = percentile(count, 0.01f);
        float p50 = percentile(count, 0.50f);
        float p995 = percentile(count, 0.995f);
        float[] t = targetsFor(p01, p50, p995);
        targetBlack = t[0];
        targetGamma = t[1];
        targetLift = t[2];
        hasTarget = true;
    }

    private float percentile(int count, float fraction) {
        int want = Math.max(1, Math.round(count * fraction));
        int sum = 0;
        for(int i = 0; i < BINS; i++) {
            sum += histogram[i];
            if( sum >= want )
                return (i + 0.5f) / 255.0f;
        }
        return 1.0f;
    }

    /** The black point, gamma and lift for a frame whose darkest 1% is at or below p01, whose
     *  middle is p50 and whose brightest 0.5% is at or above p995 (all 0-1). Returns
     *  {black, gamma, lift}. */
    static float[] targetsFor(float p01, float p50, float p995) {
        float black = Math.max(0.0f, Math.min(MAX_BLACK, p01 - 0.02f));
        // the white point: only when nothing is near white
        float white = Math.max(0.001f, (p995 - black) / (1.0f - black));
        float lift = Math.max(0.0f, Math.min(MAX_LIFT, WHITE_TARGET / white - 1.0f));
        // the middle after the black point is stretched away, and the lift
        float median = (p50 - black) / (1.0f - black) * (1.0f + lift);
        median = Math.max(0.005f, Math.min(0.995f, median));
        float full = (float)(Math.log(TARGET_MEDIAN) / Math.log(median));
        float gamma = 1.0f + STRENGTH * (full - 1.0f);
        float t = Math.max(0.0f, Math.min(1.0f, (median - VERY_DARK) / (DARK - VERY_DARK)));
        float min_gamma = MIN_GAMMA_VERY_DARK + (MIN_GAMMA - MIN_GAMMA_VERY_DARK) * t;
        gamma = Math.max(min_gamma, Math.min(MAX_GAMMA, gamma));
        return new float[]{black, gamma, lift};
    }

    /** Eases the values in use towards the targets, for a frame at timestampNs. GL thread. */
    public void update(long timestampNs) {
        if( !hasTarget )
            return;
        float tb = targetBlack, tg = targetGamma, tl = targetLift;
        if( !started ) {
            // start where the first frame wants to be, rather than fading in
            black = tb;
            gamma = tg;
            lift = tl;
            started = true;
            lastTimestampNs = timestampNs;
            return;
        }
        float dt = (timestampNs - lastTimestampNs) / 1.0e9f;
        lastTimestampNs = timestampNs;
        if( !(dt > 0.0f) )
            return;
        dt = Math.min(dt, 0.5f);
        // a higher gamma (or black point) darkens the picture
        float tau_g = tg > gamma ? TAU_DARKEN : TAU_BRIGHTEN;
        float tau_b = tb > black ? TAU_DARKEN : TAU_BRIGHTEN;
        gamma += (tg - gamma) * (1.0f - (float)Math.exp(-dt / tau_g));
        black += (tb - black) * (1.0f - (float)Math.exp(-dt / tau_b));
        // more lift brightens
        float tau_l = tl < lift ? TAU_DARKEN : TAU_BRIGHTEN;
        lift += (tl - lift) * (1.0f - (float)Math.exp(-dt / tau_l));
    }

    /** The black point in use (0 is none). */
    public float getBlack() {
        return started ? black : 0.0f;
    }

    /** The gamma in use (1 is no change, below 1 brightens). */
    public float getGamma() {
        return started ? gamma : 1.0f;
    }

    /** Phase 10: the white point lift in use (0 is none; the picture is multiplied by 1 + this
     *  after the black point). */
    public float getLift() {
        return started ? lift : 0.0f;
    }

    /** What the values in use do to a grey level v (0-1), as the shader; for the tests. */
    public float output(float v) {
        float b = getBlack();
        float c = Math.max(0.0f, Math.min(1.0f, (v - b) / (1.0f - b) * (1.0f + getLift())));
        return (float)Math.pow(c, getGamma());
    }

    public void reset() {
        hasTarget = false;
        started = false;
        black = 0.0f;
        gamma = 1.0f;
        lift = 0.0f;
        targetLift = 0.0f;
        targetBlack = 0.0f;
        targetGamma = 1.0f;
    }
}
