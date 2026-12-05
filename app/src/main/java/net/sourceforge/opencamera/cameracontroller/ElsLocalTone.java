package net.sourceforge.opencamera.cameracontroller;

/** ELS Phase 9: local brightness, so a shadowed face or ground is lifted without blowing out a
 *  bright sky in the same frame.
 *
 *  From each analysed frame's grey copy, a small brightness grid is built: the frame is split
 *  into 16x9 cells, and each cell's pixels are sorted into 8 brightness levels. Each grid entry
 *  holds the average brightness of the pixels in that cell and level. Because a pixel only looks
 *  up the entry for its own brightness, a dark tree against a bright sky isn't averaged with the
 *  sky, which is what would make a halo around it.
 *
 *  Each entry gets a gain that moves its brightness part of the way towards the frame's middle
 *  grey (its log-average, which unlike the median isn't pulled onto the shadow itself in a half
 *  dark frame): a lot for shadows, a little for highlights. Nearly black areas are lifted less, as
 *  lifting them would mostly show noise. The gains ease over time so the picture doesn't flicker.
 *
 *  The shader reads the gain for each pixel from a 128x9 texture: the 8 levels side by side,
 *  each 16x9. Pure Java, so it can be tested without a phone. measure() is called on the
 *  analysis thread; getGrid() from any thread.
 */
public class ElsLocalTone {
    public static final int CELLS_X = 16;
    public static final int CELLS_Y = 9;
    public static final int LEVELS = 8;
    public static final int GRID_WIDTH = CELLS_X * LEVELS;
    public static final int GRID_HEIGHT = CELLS_Y;
    /** Gains are stored as gain / GAIN_SCALE in a byte. */
    public static final float GAIN_SCALE = 2.0f;

    /** How far towards middle grey: shadows and highlights (0 none, 1 all the way). */
    static final float SHADOW_STRENGTH = 0.45f;
    static final float HIGHLIGHT_STRENGTH = 0.1f;
    static final float MIN_GAIN = 0.8f;
    static final float MAX_GAIN = 1.8f;
    /** Below this local brightness the lift is faded out (mostly noise down there). */
    static final float NOISE_FLOOR = 0.02f;
    static final float NOISE_FULL = 0.07f;
    /** A level with few pixels leans towards its own brightness: worth this many pixels. */
    private static final float PRIOR_WEIGHT = 4.0f;
    /** Share of the way to a new frame's gains each time (about 0.3 s at 15-30 analyses a second). */
    static final float EASING = 0.15f;

    private static final int STEP = 2; // sample every other pixel in each direction

    private final float[] sum = new float[CELLS_X * CELLS_Y * LEVELS];
    private final float[] count = new float[CELLS_X * CELLS_Y * LEVELS];
    private final float[] blurred = new float[CELLS_X * CELLS_Y * LEVELS];
    private final float[] gains = new float[CELLS_X * CELLS_Y * LEVELS];
    private final int[] histogram = new int[256];
    private boolean started = false;
    private volatile byte[] grid = null;

    private static int index(int cx, int cy, int z) {
        return (cy * CELLS_X + cx) * LEVELS + z;
    }

    /** Measures a frame's grey copy (one byte a pixel, row by row, row 0 at texture y 0). */
    public void measure(byte[] luma, int width, int height) {
        if( luma == null || width < CELLS_X || height < CELLS_Y || luma.length < width * height )
            return;
        java.util.Arrays.fill(sum, 0.0f);
        java.util.Arrays.fill(count, 0.0f);
        java.util.Arrays.fill(histogram, 0);
        int samples = 0;
        for(int y = STEP / 2; y < height; y += STEP) {
            int row = y * width;
            int cy = y * CELLS_Y / height;
            for(int x = STEP / 2; x < width; x += STEP) {
                int v = luma[row + x] & 0xFF;
                histogram[v]++;
                samples++;
                int cx = x * CELLS_X / width;
                // spread between the two nearest levels, so a pixel near a level boundary
                // counts in both and the grid has no steps
                float zf = v * (LEVELS - 1) / 255.0f;
                int z0 = Math.min((int)zf, LEVELS - 2);
                float t = zf - z0;
                int i = index(cx, cy, z0);
                float b = v / 255.0f;
                sum[i] += (1.0f - t) * b;
                count[i] += 1.0f - t;
                sum[i + 1] += t * b;
                count[i + 1] += t;
            }
        }
        if( samples == 0 )
            return;
        float median = logAverage(samples);

        // smooth the grid across neighbouring cells, so gains change gently across the frame
        blur();

        float[] target = new float[gains.length];
        for(int cy = 0; cy < CELLS_Y; cy++) {
            for(int cx = 0; cx < CELLS_X; cx++) {
                for(int z = 0; z < LEVELS; z++) {
                    int i = index(cx, cy, z);
                    float level = z / (float)(LEVELS - 1);
                    float local = (blurred[i] + PRIOR_WEIGHT * level) / (count[i] + PRIOR_WEIGHT);
                    target[i] = gainFor(local, median);
                }
            }
        }
        for(int i = 0; i < gains.length; i++)
            gains[i] = started ? gains[i] + (target[i] - gains[i]) * EASING : target[i];
        started = true;

        byte[] out = new byte[GRID_WIDTH * GRID_HEIGHT];
        for(int cy = 0; cy < CELLS_Y; cy++) {
            for(int z = 0; z < LEVELS; z++) {
                for(int cx = 0; cx < CELLS_X; cx++) {
                    float g = gains[index(cx, cy, z)] / GAIN_SCALE;
                    out[cy * GRID_WIDTH + z * CELLS_X + cx] = (byte)Math.round(Math.max(0.0f, Math.min(1.0f, g)) * 255.0f);
                }
            }
        }
        grid = out;
    }

    /** Blurs sum and count with a [1 2 1] filter across cells (not across levels), into blurred
     *  (sums) and count (counts, in place). */
    private void blur() {
        float[] tmpSum = new float[sum.length];
        float[] tmpCount = new float[count.length];
        // across x
        for(int cy = 0; cy < CELLS_Y; cy++) {
            for(int cx = 0; cx < CELLS_X; cx++) {
                int l = Math.max(cx - 1, 0), r = Math.min(cx + 1, CELLS_X - 1);
                for(int z = 0; z < LEVELS; z++) {
                    int i = index(cx, cy, z);
                    tmpSum[i] = 0.25f * sum[index(l, cy, z)] + 0.5f * sum[i] + 0.25f * sum[index(r, cy, z)];
                    tmpCount[i] = 0.25f * count[index(l, cy, z)] + 0.5f * count[i] + 0.25f * count[index(r, cy, z)];
                }
            }
        }
        // across y
        for(int cy = 0; cy < CELLS_Y; cy++) {
            int u = Math.max(cy - 1, 0), d = Math.min(cy + 1, CELLS_Y - 1);
            for(int cx = 0; cx < CELLS_X; cx++) {
                for(int z = 0; z < LEVELS; z++) {
                    int i = index(cx, cy, z);
                    blurred[i] = 0.25f * tmpSum[index(cx, u, z)] + 0.5f * tmpSum[i] + 0.25f * tmpSum[index(cx, d, z)];
                    count[i] = 0.25f * tmpCount[index(cx, u, z)] + 0.5f * tmpCount[i] + 0.25f * tmpCount[index(cx, d, z)];
                }
            }
        }
    }

    /** The frame's middle grey: the average in log terms, ignoring the very darkest values. */
    private float logAverage(int samples) {
        double s = 0.0;
        for(int i = 0; i < 256; i++) {
            if( histogram[i] != 0 )
                s += histogram[i] * Math.log(Math.max(i, 5) / 255.0);
        }
        return (float)Math.exp(s / samples);
    }

    /** The gain for an area whose average brightness is local, in a frame whose middle is median
     *  (both 0-1, gamma-encoded). */
    static float gainFor(float local, float median) {
        local = Math.max(local, 1.0f / 255.0f);
        median = Math.max(0.05f, Math.min(0.6f, median));
        float strength = local < median ? SHADOW_STRENGTH : HIGHLIGHT_STRENGTH;
        float gain = (float)Math.pow(median / local, strength);
        gain = Math.max(MIN_GAIN, Math.min(MAX_GAIN, gain));
        if( gain > 1.0f ) {
            float t = (local - NOISE_FLOOR) / (NOISE_FULL - NOISE_FLOOR);
            t = Math.max(0.0f, Math.min(1.0f, t));
            t = t * t * (3.0f - 2.0f * t);
            gain = 1.0f + (gain - 1.0f) * t;
        }
        return gain;
    }

    /** The grid for the shader (GRID_WIDTH x GRID_HEIGHT bytes, row by row), or null before the
     *  first measure(). A new array each time, so it can be handed to another thread. */
    public byte[] getGrid() {
        return grid;
    }

    /** The gain the shader would apply to a pixel of brightness luma at texture position (x, y),
     *  with the same lookups as the shader (bilinear within a level, then between levels). */
    public float gainAt(float x, float y, float luma) {
        byte[] g = grid;
        if( g == null )
            return 1.0f;
        float zf = Math.max(0.0f, Math.min(1.0f, luma)) * (LEVELS - 1);
        int z0 = Math.min((int)zf, LEVELS - 2);
        float t = zf - z0;
        float gx = Math.max(0.5f, Math.min(CELLS_X - 0.5f, x * CELLS_X));
        float gy = Math.max(0.5f, Math.min(CELLS_Y - 0.5f, y * CELLS_Y));
        float a = bilinear(g, z0 * CELLS_X + gx, gy);
        float b = bilinear(g, (z0 + 1) * CELLS_X + gx, gy);
        return (a + (b - a) * t) * GAIN_SCALE;
    }

    /** Bilinear lookup at texel coordinates (x, y), where texel i's centre is at i + 0.5. */
    private static float bilinear(byte[] g, float x, float y) {
        float fx = x - 0.5f, fy = y - 0.5f;
        int x0 = (int)Math.floor(fx), y0 = (int)Math.floor(fy);
        float tx = fx - x0, ty = fy - y0;
        int x1 = Math.min(x0 + 1, GRID_WIDTH - 1), y1 = Math.min(y0 + 1, GRID_HEIGHT - 1);
        x0 = Math.max(x0, 0);
        y0 = Math.max(y0, 0);
        float v00 = (g[y0 * GRID_WIDTH + x0] & 0xFF) / 255.0f, v10 = (g[y0 * GRID_WIDTH + x1] & 0xFF) / 255.0f;
        float v01 = (g[y1 * GRID_WIDTH + x0] & 0xFF) / 255.0f, v11 = (g[y1 * GRID_WIDTH + x1] & 0xFF) / 255.0f;
        float top = v00 + (v10 - v00) * tx, bottom = v01 + (v11 - v01) * tx;
        return top + (bottom - top) * ty;
    }

    public void reset() {
        started = false;
        grid = null;
    }
}
