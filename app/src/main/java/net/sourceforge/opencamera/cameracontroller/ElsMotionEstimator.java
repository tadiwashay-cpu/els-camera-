package net.sourceforge.opencamera.cameracontroller;

/** ELS: estimates how the camera rotated between frames, from a small grey copy of each frame
 *  (e.g. 640x360). There is no gyroscope on the target phone, so this is the "eye" of the
 *  stabilizer. Plain Java so it can be unit tested on a PC. Not thread safe: use from one thread.
 *
 *  Per frame:
 *  1. Build an image pyramid (full, half and quarter size).
 *  2. Track points from the previous frame with pyramidal Lucas-Kanade optical flow, starting
 *     from where the last frame's rotation predicts they will be (so fast pans are followed).
 *  3. Fit a 3D rotation (yaw, pitch, roll) to the tracks with RANSAC, so that points on moving
 *     people and cars, which don't agree with the rotation of the background, are ignored. Then
 *     refine it on the agreeing points (Gauss-Newton on the pixel error).
 *  4. Keep the agreeing points for the next frame and add new ones (Shi-Tomasi corners) in
 *     parts of the frame that have none, so points stay spread over the whole frame.
 */
public class ElsMotionEstimator {
    public static final int STATUS_NONE = 0; // first frame, nothing to compare with
    public static final int STATUS_GOOD = 1;
    public static final int STATUS_WEAK = 2; // few points agree: estimate used, but less trusted
    public static final int STATUS_LOST = 3; // no usable estimate: the last motion is carried on, fading out

    /** A short name for a STATUS_ value, for logs. */
    public static String statusName(int status) {
        switch( status ) {
            case STATUS_GOOD: return "good";
            case STATUS_WEAK: return "weak";
            case STATUS_LOST: return "lost";
            default: return "none";
        }
    }

    private static final int LEVELS = 3;
    private static final int WINDOW_RADIUS = 4; // 9x9 tracking window
    private static final int MAX_ITERATIONS = 10;
    private static final double MAX_TRACK_ERROR = 14.0; // mean grey level difference after tracking
    private static final int GRID_X = 16, GRID_Y = 9; // one point per cell at most
    private static final int BORDER = 8; // no new points this close to the edge
    private static final double MIN_CORNER_SCORE = 150.0; // smallest eigenvalue of the 5x5 gradient matrix
    private static final int RANSAC_ITERATIONS = 80;
    private static final int RANSAC_ITERATIONS_LIGHT = 50;
    private static final double MAX_ROTATION = Math.toRadians(10.0); // per frame; more is a bad estimate

    /** The result for one frame. */
    public static class Result {
        /** Rotation from the previous frame's camera rays to this frame's (see ElsPathSmoother.addMotion). */
        public double[] rotation = ElsMath.identity();
        public int status = STATUS_NONE;
        public int tracked; // points tracked from the previous frame
        public int inliers; // of those, points agreeing with the rotation
        public double rmsError; // pixel error of the agreeing points
        public long timeNs;
        /** Lock on a point: TARGET_NONE, TARGET_TRACKED (found in this frame), or
         *  TARGET_PREDICTED (not found, so placed where the camera's turn says a still point
         *  would be).
         */
        public int targetStatus = TARGET_NONE;
        public int targetId = -1;
        public double targetX, targetY; // in analysis pixels
        public double[] targetRay; // the target's direction in camera coordinates, unit length
    }

    public static final int TARGET_NONE = 0;
    public static final int TARGET_TRACKED = 1;
    public static final int TARGET_PREDICTED = 2;
    private static final int TARGET_RADIUS = 7; // 15x15 window: a bigger patch, so it holds on to an object
    private static final double MAX_TARGET_ERROR = 18.0;
    // Following a point from frame to frame lets small errors add up, so the point slowly
    // wanders. Each frame the result is also matched against the patch as it looked when the
    // point was chosen, which doesn't wander; if that match lands within this many pixels it's
    // used instead.
    private static final double MAX_REFERENCE_SHIFT = 1.5;
    // if the first patch hasn't matched for this many frames in a row, the point looks
    // different now (turned, lit differently): take the current look as the reference
    private static final int REFERENCE_REFRESH = 8;
    // Texture needed to trust a match, as the mean squared gradient (grey levels per pixel,
    // squared) across the patch in a direction. Camera noise alone gives about 1 to 2. In a
    // direction with less than the lower value (a plain wall, the sky, along an edge) the
    // match is fitting noise, so the point is taken to stay still in the scene there; above
    // the higher value the match is used fully.
    private static final double TEXTURE_LOW = 4.0;
    private static final double TEXTURE_HIGH = 16.0;

    private final int width, height;
    private final double focal; // in analysis pixels
    private final double cx, cy;
    private final int[] levelWidth = new int[LEVELS];
    private final int[] levelHeight = new int[LEVELS];

    private float[][] prev = new float[LEVELS][];
    private float[][] cur = new float[LEVELS][];
    private final float[][] prevGx = new float[LEVELS][];
    private final float[][] prevGy = new float[LEVELS][];
    private boolean havePrev = false;

    // points in the previous frame, in level 0 pixels
    private int count = 0;
    private final int maxPoints = GRID_X * GRID_Y;
    private double[] px = new double[maxPoints];
    private double[] py = new double[maxPoints];
    // tracked positions in the current frame
    private final double[] qx = new double[maxPoints];
    private final double[] qy = new double[maxPoints];
    private final boolean[] ok = new boolean[maxPoints];
    private final boolean[] inlier = new boolean[maxPoints];

    private double[] prediction = ElsMath.identity();
    private double[] lastGood = ElsMath.identity(); // last trusted motion
    private int lostRun = 0; // frames in a row without a usable estimate
    private long randomState = 0x2545F4914F6CDD1DL;

    // scratch windows for tracking
    private final int win = 2 * WINDOW_RADIUS + 1;
    private final double[] tpl = new double[win * win];
    private final double[] tgx = new double[win * win];
    private final double[] tgy = new double[win * win];
    private final double[] cand = new double[win * win];
    // lock on a point
    private final double[] targetTpl, targetGx, targetGy, targetCand;
    private final double[] refTpl, refGx, refGy; // the target's look when chosen (full resolution)
    private boolean needReference;
    private int referenceMisses;
    private int targetId = -1;
    private double targetX, targetY; // in the previous frame
    private volatile double[] targetRequest; // {id, x, y} from another thread, or null
    private volatile boolean light = false; // less work: see setLight()

    /**
     * @param width     Analysis frame width; at least 64.
     * @param height    Analysis frame height; at least 64.
     * @param focalNorm Focal length divided by the image width.
     */
    public ElsMotionEstimator(int width, int height, double focalNorm) {
        int tw = 2 * TARGET_RADIUS + 1;
        targetTpl = new double[tw * tw];
        targetGx = new double[tw * tw];
        targetGy = new double[tw * tw];
        targetCand = new double[tw * tw];
        refTpl = new double[tw * tw];
        refGx = new double[tw * tw];
        refGy = new double[tw * tw];
        if( width < 64 || height < 64 )
            throw new IllegalArgumentException("analysis frame too small");
        this.width = width;
        this.height = height;
        this.focal = focalNorm * width;
        // positions are pixel indices (pixel centres), so the image centre is at (width - 1) / 2
        this.cx = 0.5 * (width - 1);
        this.cy = 0.5 * (height - 1);
        int w = width, h = height;
        for(int l = 0; l < LEVELS; l++) {
            levelWidth[l] = w;
            levelHeight[l] = h;
            prev[l] = new float[w * h];
            cur[l] = new float[w * h];
            prevGx[l] = new float[w * h];
            prevGy[l] = new float[w * h];
            w /= 2;
            h /= 2;
        }
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    /** Forgets the previous frame, e.g. after a gap in the frames. */
    /** Less work per frame (ElsLoadGovernor.LEVEL_LIGHT): new points only in half of the grid
     *  cells (a checkerboard, so they stay spread over the frame), about half the points in all,
     *  and fewer rotations tried. Any thread.
     */
    public void setLight(boolean light) {
        this.light = light;
    }

    public void reset() {
        havePrev = false;
        count = 0;
        prediction = ElsMath.identity();
        lastGood = ElsMath.identity();
        lostRun = 0;
    }

    /**
     * Lock on a point: from the next frame, follow the point at (x, y) (analysis pixels, from the
     * top left) and report it in each Result. Any thread.
     * @param id Reported with the target, so a new request can be told from an old one.
     */
    public void setTarget(int id, double x, double y) {
        targetRequest = new double[]{id, x, y};
    }

    /** Stops following a point. Any thread. */
    public void clearTarget() {
        targetRequest = new double[]{-1, 0, 0};
    }

    /**
     * @param luma width x height grey values, row by row from the top of the image.
     */
    public Result estimate(byte[] luma) {
        long start = System.nanoTime();
        Result result = new Result();
        buildPyramid(luma);
        if( havePrev && count >= 3 ) {
            track(prediction);
            Fit fit = fitRotation();
            if( (fit == null || fit.inliers < 0.5 * countOk()) && ElsMath.angle(prediction) > Math.toRadians(0.3) ) {
                // the prediction may have been wrong (e.g. a pan stopped suddenly): try without it
                boolean[] okSaved = ok.clone();
                double[] qxSaved = qx.clone(), qySaved = qy.clone();
                track(ElsMath.identity());
                Fit retry = fitRotation();
                if( retry != null && (fit == null || retry.inliers > fit.inliers) ) {
                    fit = retry;
                }
                else {
                    System.arraycopy(okSaved, 0, ok, 0, count);
                    System.arraycopy(qxSaved, 0, qx, 0, count);
                    System.arraycopy(qySaved, 0, qy, 0, count);
                    if( fit != null )
                        markInliers(fit.rotation, fit.threshold);
                }
            }
            result.tracked = countOk();
            if( fit != null ) {
                result.inliers = fit.inliers;
                result.rmsError = fit.rms;
                double ratio = fit.inliers / (double)Math.max(1, result.tracked);
                if( fit.inliers >= 25 && ratio >= 0.5 )
                    result.status = STATUS_GOOD;
                else if( fit.inliers >= 10 && ratio >= 0.3 )
                    result.status = STATUS_WEAK;
                else
                    result.status = STATUS_LOST;
            }
            else {
                result.status = STATUS_LOST;
            }
            if( result.status != STATUS_LOST ) {
                result.rotation = fit.rotation;
                prediction = fit.rotation;
                lastGood = fit.rotation;
                lostRun = 0;
                keepInliers();
            }
            else {
                result.rotation = guessWhenLost();
                prediction = result.rotation;
                keepTracked();
            }
        }
        else {
            result.status = havePrev ? STATUS_LOST : STATUS_NONE;
            if( havePrev )
                result.rotation = guessWhenLost();
            count = 0;
        }
        updateTarget(result);
        // the current frame becomes the previous one
        float[][] t = prev;
        prev = cur;
        cur = t;
        computeGradients();
        addNewPoints();
        havePrev = true;
        result.timeNs = System.nanoTime() - start;
        return result;
    }

    /** The motion to assume for a frame we couldn't analyse (blur, a blank wall, a sudden
     *  change). Saying "no motion" would make a pan look like it stopped and restarted, and the
     *  smoother would then add a jolt. So carry the last good motion on, halving each frame,
     *  which fades to "no motion" if tracking stays lost.
     */
    private double[] guessWhenLost() {
        lostRun++;
        double factor = Math.pow(0.5, lostRun - 1);
        if( factor < 0.05 )
            return ElsMath.identity();
        return ElsMath.scale(lastGood, factor);
    }

    private int countOk() {
        int n = 0;
        for(int i = 0; i < count; i++) {
            if( ok[i] )
                n++;
        }
        return n;
    }

    /** Lock on a point: follows the target from the previous frame into this one (prev and cur
     *  are still those frames), or takes up a newly requested target in this frame.
     */
    private void updateTarget(Result result) {
        double[] request = targetRequest;
        if( request != null ) {
            targetRequest = null;
            targetId = (int)request[0];
            targetX = Math.max(0.0, Math.min(width - 1.0, request[1]));
            targetY = Math.max(0.0, Math.min(height - 1.0, request[2]));
            needReference = true;
            referenceMisses = 0;
            if( targetId >= 0 )
                reportTarget(result, TARGET_TRACKED);
            return;
        }
        if( targetId < 0 )
            return;
        // where a still point would have moved to with the camera's turn: the starting guess,
        // and the answer if the patch can't be found
        double[] guess = new double[2];
        double[] rotation = result.rotation != null ? result.rotation : ElsMath.identity();
        if( !project(ElsMath.toMatrix(rotation), targetX, targetY, guess) ) {
            guess[0] = targetX;
            guess[1] = targetY;
        }
        int status = TARGET_PREDICTED;
        boolean inside = targetX >= 0.0 && targetY >= 0.0 && targetX <= width - 1 && targetY <= height - 1;
        if( havePrev && inside ) {
            if( needReference ) {
                // the frame the point was chosen in is now prev, with its gradients
                window(prev[0], width, height, targetX, targetY, TARGET_RADIUS, refTpl);
                window(prevGx[0], width, height, targetX, targetY, TARGET_RADIUS, refGx);
                window(prevGy[0], width, height, targetX, targetY, TARGET_RADIUS, refGy);
                needReference = false;
            }
            double[] out = new double[2];
            double error = trackPoint(targetX, targetY, guess[0], guess[1], TARGET_RADIUS, targetTpl, targetGx, targetGy, targetCand, out);
            if( error >= 0.0 && error <= MAX_TARGET_ERROR ) {
                // targetGx and targetGy hold the full resolution gradients of the patch
                gateByTexture(targetGx, targetGy, guess, out);
                guess = out;
                status = TARGET_TRACKED;
                double[] fixed = new double[2];
                double refError = matchReference(out[0], out[1], fixed);
                if( refError >= 0.0 && refError <= MAX_TARGET_ERROR
                        && Math.hypot(fixed[0] - out[0], fixed[1] - out[1]) <= MAX_REFERENCE_SHIFT ) {
                    gateByTexture(refGx, refGy, out, fixed);
                    guess = fixed;
                    referenceMisses = 0;
                }
                else if( ++referenceMisses >= REFERENCE_REFRESH ) {
                    // can't take the current look yet (cur's gradients come after the swap)
                    needReference = true;
                    referenceMisses = 0;
                }
            }
        }
        targetX = guess[0];
        targetY = guess[1];
        reportTarget(result, status);
    }

    /** Keeps a match only in the directions in which the patch has enough texture to show
     *  where it went: in the others, the point stays at base. Changes match in place.
     */
    private static void gateByTexture(double[] gx, double[] gy, double[] base, double[] match) {
        int n = gx.length;
        double a = 0.0, b = 0.0, c = 0.0;
        for(int k = 0; k < n; k++) {
            a += gx[k] * gx[k];
            b += gx[k] * gy[k];
            c += gy[k] * gy[k];
        }
        a /= n;
        b /= n;
        c /= n;
        // eigenvectors of the 2x2 structure tensor [a b; b c]
        double mean = 0.5 * (a + c), root = Math.sqrt(0.25 * (a - c) * (a - c) + b * b);
        double e1 = mean + root, e2 = mean - root;
        double v1x, v1y;
        if( Math.abs(b) > 1.0e-12 ) {
            v1x = e1 - c;
            v1y = b;
            double len = Math.hypot(v1x, v1y);
            v1x /= len;
            v1y /= len;
        }
        else if( a >= c ) {
            v1x = 1.0;
            v1y = 0.0;
        }
        else {
            v1x = 0.0;
            v1y = 1.0;
        }
        double v2x = -v1y, v2y = v1x;
        double dx = match[0] - base[0], dy = match[1] - base[1];
        double d1 = (dx * v1x + dy * v1y) * textureWeight(e1);
        double d2 = (dx * v2x + dy * v2y) * textureWeight(e2);
        match[0] = base[0] + d1 * v1x + d2 * v2x;
        match[1] = base[1] + d1 * v1y + d2 * v2y;
    }

    private static double textureWeight(double meanSquaredGradient) {
        double t = (meanSquaredGradient - TEXTURE_LOW) / (TEXTURE_HIGH - TEXTURE_LOW);
        return t <= 0.0 ? 0.0 : (t >= 1.0 ? 1.0 : t * t * (3.0 - 2.0 * t));
    }

    /** Lucas-Kanade at full resolution between the target's first look (refTpl) and the
     *  current frame, starting from (x, y). Returns the mean absolute difference at the
     *  answer, or -1 if it failed.
     */
    private double matchReference(double x, double y, double[] out) {
        int r = TARGET_RADIUS;
        int n = (2 * r + 1) * (2 * r + 1);
        double a = 0.0, b = 0.0, c = 0.0;
        for(int k = 0; k < n; k++) {
            a += refGx[k] * refGx[k];
            b += refGx[k] * refGy[k];
            c += refGy[k] * refGy[k];
        }
        double det = a * c - b * b;
        if( det < 1.0e-6 )
            return -1.0;
        double vx = 0.0, vy = 0.0;
        for(int it = 0; it < MAX_ITERATIONS; it++) {
            double nx = x + vx, ny = y + vy;
            if( nx < 0.0 || ny < 0.0 || nx > width - 1 || ny > height - 1 )
                return -1.0;
            window(cur[0], width, height, nx, ny, r, targetCand);
            double bx = 0.0, by = 0.0;
            for(int k = 0; k < n; k++) {
                double diff = refTpl[k] - targetCand[k];
                bx += diff * refGx[k];
                by += diff * refGy[k];
            }
            double dx = (c * bx - b * by) / det;
            double dy = (a * by - b * bx) / det;
            vx += dx;
            vy += dy;
            if( vx * vx + vy * vy > 4.0 * MAX_REFERENCE_SHIFT * MAX_REFERENCE_SHIFT )
                return -1.0; // heading off: it isn't nearby
            if( dx * dx + dy * dy < 1.0e-4 )
                break;
        }
        window(cur[0], width, height, x + vx, y + vy, r, targetCand);
        double sum = 0.0;
        for(int k = 0; k < n; k++)
            sum += Math.abs(refTpl[k] - targetCand[k]);
        out[0] = x + vx;
        out[1] = y + vy;
        return sum / n;
    }

    private void reportTarget(Result result, int status) {
        result.targetStatus = status;
        result.targetId = targetId;
        result.targetX = targetX;
        result.targetY = targetY;
        result.targetRay = ray(targetX, targetY);
    }

    private void buildPyramid(byte[] luma) {
        float[] l0 = cur[0];
        int n = width * height;
        for(int i = 0; i < n; i++)
            l0[i] = luma[i] & 0xff;
        for(int l = 1; l < LEVELS; l++) {
            float[] src = cur[l - 1];
            float[] dst = cur[l];
            int sw = levelWidth[l - 1];
            int w = levelWidth[l], h = levelHeight[l];
            for(int y = 0; y < h; y++) {
                int s = 2 * y * sw;
                int d = y * w;
                for(int x = 0; x < w; x++) {
                    int a = s + 2 * x;
                    dst[d + x] = 0.25f * (src[a] + src[a + 1] + src[a + sw] + src[a + sw + 1]);
                }
            }
        }
    }

    /** Central-difference gradients of the (new) previous frame, at every level. */
    private void computeGradients() {
        for(int l = 0; l < LEVELS; l++) {
            float[] img = prev[l];
            float[] gx = prevGx[l];
            float[] gy = prevGy[l];
            int w = levelWidth[l], h = levelHeight[l];
            for(int y = 0; y < h; y++) {
                int ym = Math.max(0, y - 1) * w;
                int yp = Math.min(h - 1, y + 1) * w;
                int row = y * w;
                for(int x = 0; x < w; x++) {
                    int xm = Math.max(0, x - 1);
                    int xp = Math.min(w - 1, x + 1);
                    gx[row + x] = 0.5f * (img[row + xp] - img[row + xm]);
                    gy[row + x] = 0.5f * (img[yp + x] - img[ym + x]);
                }
            }
        }
    }

    /** Copies the (2r+1)^2 window centred on (x, y) out of img with bilinear interpolation. */
    private static void window(float[] img, int w, int h, double x, double y, int r, double[] out) {
        double fx0 = Math.floor(x), fy0 = Math.floor(y);
        int ix = (int)fx0, iy = (int)fy0;
        double ax = x - fx0, ay = y - fy0;
        double w00 = (1.0 - ax) * (1.0 - ay), w10 = ax * (1.0 - ay), w01 = (1.0 - ax) * ay, w11 = ax * ay;
        int k = 0;
        if( ix - r >= 0 && iy - r >= 0 && ix + r + 1 < w && iy + r + 1 < h ) {
            for(int dy = -r; dy <= r; dy++) {
                int base = (iy + dy) * w + ix - r;
                for(int dx = -r; dx <= r; dx++, base++) {
                    out[k++] = w00 * img[base] + w10 * img[base + 1] + w01 * img[base + w] + w11 * img[base + w + 1];
                }
            }
        }
        else {
            for(int dy = -r; dy <= r; dy++) {
                int y0 = clamp(iy + dy, h), y1 = clamp(iy + dy + 1, h);
                for(int dx = -r; dx <= r; dx++) {
                    int x0 = clamp(ix + dx, w), x1 = clamp(ix + dx + 1, w);
                    out[k++] = w00 * img[y0 * w + x0] + w10 * img[y0 * w + x1] + w01 * img[y1 * w + x0] + w11 * img[y1 * w + x1];
                }
            }
        }
    }

    private static int clamp(int v, int size) {
        return v < 0 ? 0 : (v >= size ? size - 1 : v);
    }

    /** Projects a camera ray to analysis pixels; returns false if behind the camera. */
    private boolean project(double[] m, double x, double y, double[] out) {
        double rx = (x - cx) / focal, ry = (y - cy) / focal;
        double X = m[0] * rx + m[1] * ry + m[2];
        double Y = m[3] * rx + m[4] * ry + m[5];
        double Z = m[6] * rx + m[7] * ry + m[8];
        if( Z < 1.0e-6 )
            return false;
        out[0] = cx + focal * X / Z;
        out[1] = cy + focal * Y / Z;
        return true;
    }

    /** Tracks every point from prev to cur, starting from the positions the predicted rotation gives. */
    private void track(double[] predicted) {
        double[] m = ElsMath.toMatrix(predicted);
        double[] guess = new double[2];
        double[] out = new double[2];
        for(int i = 0; i < count; i++) {
            ok[i] = false;
            if( !project(m, px[i], py[i], guess) )
                continue;
            double error = trackPoint(px[i], py[i], guess[0], guess[1], WINDOW_RADIUS, tpl, tgx, tgy, cand, out);
            if( error < 0.0 || error > MAX_TRACK_ERROR )
                continue;
            double nx = out[0], ny = out[1];
            if( nx < 1.0 || ny < 1.0 || nx > width - 2 || ny > height - 2 )
                continue;
            qx[i] = nx;
            qy[i] = ny;
            ok[i] = true;
        }
    }

    /**
     * Pyramidal Lucas-Kanade: finds where the patch round (x, y) in prev is in cur, starting the
     * search at (guessX, guessY).
     * @param r   Window radius; the work arrays must hold (2r+1)^2 values.
     * @param out Receives the position in cur.
     * @return The mean grey level difference between the patches where it ended up, or -1 if
     *         tracking failed (no texture, or it ran off the frame).
     */
    private double trackPoint(double x0, double y0, double guessX, double guessY, int r,
                              double[] tpl, double[] tgx, double[] tgy, double[] cand, double[] out) {
        int n = (2 * r + 1) * (2 * r + 1);
        double scale = 1.0 / (1 << (LEVELS - 1));
        double gx = (guessX - x0) * scale; // displacement carried between levels
        double gy = (guessY - y0) * scale;
        double error = -1.0;
        for(int l = LEVELS - 1; l >= 0; l--) {
            double s = 1.0 / (1 << l);
            int w = levelWidth[l], h = levelHeight[l];
            double x = x0 * s, y = y0 * s;
            window(prev[l], w, h, x, y, r, tpl);
            window(prevGx[l], w, h, x, y, r, tgx);
            window(prevGy[l], w, h, x, y, r, tgy);
            double a = 0.0, b = 0.0, c = 0.0;
            for(int k = 0; k < n; k++) {
                a += tgx[k] * tgx[k];
                b += tgx[k] * tgy[k];
                c += tgy[k] * tgy[k];
            }
            double det = a * c - b * b;
            double minEig = 0.5 * (a + c) - Math.sqrt(0.25 * (a - c) * (a - c) + b * b);
            if( det < 1.0e-6 || minEig < 1.0e-3 * n )
                return -1.0;
            double vx = 0.0, vy = 0.0;
            for(int it = 0; it < MAX_ITERATIONS; it++) {
                double nx = x + gx + vx, ny = y + gy + vy;
                if( nx < -r || ny < -r || nx > w + r || ny > h + r )
                    return -1.0;
                window(cur[l], w, h, nx, ny, r, cand);
                double bx = 0.0, by = 0.0;
                for(int k = 0; k < n; k++) {
                    double diff = tpl[k] - cand[k];
                    bx += diff * tgx[k];
                    by += diff * tgy[k];
                }
                double dx = (c * bx - b * by) / det;
                double dy = (a * by - b * bx) / det;
                vx += dx;
                vy += dy;
                if( dx * dx + dy * dy < 1.0e-4 )
                    break;
            }
            if( l > 0 ) {
                gx = 2.0 * (gx + vx);
                gy = 2.0 * (gy + vy);
            }
            else {
                gx += vx;
                gy += vy;
                // how well the patches match where we ended up
                window(cur[0], w, h, x + gx, y + gy, r, cand);
                double sum = 0.0;
                for(int k = 0; k < n; k++)
                    sum += Math.abs(tpl[k] - cand[k]);
                error = sum / n;
            }
        }
        out[0] = x0 + gx;
        out[1] = y0 + gy;
        return error;
    }

    private static class Fit {
        double[] rotation;
        int inliers;
        double rms;
        double threshold;
    }

    private long nextRandom() {
        // xorshift64*
        randomState ^= randomState >>> 12;
        randomState ^= randomState << 25;
        randomState ^= randomState >>> 27;
        return randomState * 2685821657736338717L;
    }

    private double[] ray(double x, double y) {
        double rx = (x - cx) / focal, ry = (y - cy) / focal;
        double n = Math.sqrt(rx * rx + ry * ry + 1.0);
        return new double[]{rx / n, ry / n, 1.0 / n};
    }

    /** RANSAC over 2-point rotations, then Gauss-Newton refinement on the inliers. Marks inlier[]. */
    private Fit fitRotation() {
        int[] idx = new int[count];
        int n = 0;
        for(int i = 0; i < count; i++) {
            if( ok[i] )
                idx[n++] = i;
        }
        if( n < 3 )
            return null;
        double[][] a = new double[n][];
        double[][] b = new double[n][];
        double[] flow = new double[n];
        for(int k = 0; k < n; k++) {
            int i = idx[k];
            a[k] = ray(px[i], py[i]);
            b[k] = ray(qx[i], qy[i]);
            flow[k] = Math.hypot(qx[i] - px[i], qy[i] - py[i]);
        }
        // fast motion smears and skews the frame (rolling shutter), so allow more error then
        double[] sorted = flow.clone();
        java.util.Arrays.sort(sorted);
        double threshold = 1.5 + 0.08 * sorted[n / 2];
        double minSeparation = 0.15 * width;

        double[] best = null;
        int bestCount = -1;
        double[] p = new double[2];
        int iterations = light ? RANSAC_ITERATIONS_LIGHT : RANSAC_ITERATIONS;
        for(int it = 0; it < iterations; it++) {
            int i = (int)((nextRandom() >>> 1) % n);
            int j = (int)((nextRandom() >>> 1) % n);
            if( i == j )
                continue;
            int pi = idx[i], pj = idx[j];
            if( Math.hypot(px[pi] - px[pj], py[pi] - py[pj]) < minSeparation )
                continue;
            double[] r = ElsMath.triad(a[i], a[j], b[i], b[j]);
            if( r == null )
                continue;
            int c = countInliers(ElsMath.toMatrix(r), idx, n, threshold, p);
            if( c > bestCount ) {
                bestCount = c;
                best = r;
                if( c > 0.9 * n )
                    break;
            }
        }
        if( best == null )
            return null;
        double[] r = best;
        for(int round = 0; round < 2; round++) {
            r = refine(r, idx, n, threshold);
            if( r == null )
                return null;
        }
        if( ElsMath.angle(r) > MAX_ROTATION )
            return null;
        Fit fit = new Fit();
        fit.rotation = r;
        fit.threshold = threshold;
        markInliers(r, threshold);
        double sum = 0.0;
        int c = 0;
        double[] m = ElsMath.toMatrix(r);
        for(int k = 0; k < n; k++) {
            int i = idx[k];
            if( inlier[i] && project(m, px[i], py[i], p) ) {
                sum += (p[0] - qx[i]) * (p[0] - qx[i]) + (p[1] - qy[i]) * (p[1] - qy[i]);
                c++;
            }
        }
        fit.inliers = c;
        fit.rms = c > 0 ? Math.sqrt(sum / c) : 0.0;
        return fit;
    }

    private int countInliers(double[] m, int[] idx, int n, double threshold, double[] p) {
        double t2 = threshold * threshold;
        int c = 0;
        for(int k = 0; k < n; k++) {
            int i = idx[k];
            if( !project(m, px[i], py[i], p) )
                continue;
            double ex = p[0] - qx[i], ey = p[1] - qy[i];
            if( ex * ex + ey * ey < t2 )
                c++;
        }
        return c;
    }

    private void markInliers(double[] rotation, double threshold) {
        double[] m = ElsMath.toMatrix(rotation);
        double[] p = new double[2];
        double t2 = threshold * threshold;
        for(int i = 0; i < count; i++) {
            inlier[i] = false;
            if( !ok[i] || !project(m, px[i], py[i], p) )
                continue;
            double ex = p[0] - qx[i], ey = p[1] - qy[i];
            inlier[i] = ex * ex + ey * ey < t2;
        }
    }

    /** Gauss-Newton on the pixel error of the points within threshold of rotation r, with
     *  Huber weights. Returns null if it fails.
     */
    private double[] refine(double[] r, int[] idx, int n, double threshold) {
        double t2 = threshold * threshold;
        double[] p = new double[2];
        // pick the inliers of the starting rotation
        boolean[] use = new boolean[n];
        int used = 0;
        double[] m0 = ElsMath.toMatrix(r);
        for(int k = 0; k < n; k++) {
            int i = idx[k];
            if( project(m0, px[i], py[i], p) ) {
                double ex = p[0] - qx[i], ey = p[1] - qy[i];
                if( ex * ex + ey * ey < t2 ) {
                    use[k] = true;
                    used++;
                }
            }
        }
        if( used < 3 )
            return null;
        double[] ju = new double[3], jv = new double[3];
        for(int iter = 0; iter < 4; iter++) {
            double[] m = ElsMath.toMatrix(r);
            double[] h = new double[9];
            double[] g = new double[3];
            for(int k = 0; k < n; k++) {
                if( !use[k] )
                    continue;
                int i = idx[k];
                double rx = (px[i] - cx) / focal, ry = (py[i] - cy) / focal;
                double X = m[0] * rx + m[1] * ry + m[2];
                double Y = m[3] * rx + m[4] * ry + m[5];
                double Z = m[6] * rx + m[7] * ry + m[8];
                if( Z < 1.0e-6 )
                    continue;
                double u = cx + focal * X / Z, v = cy + focal * Y / Z;
                double eu = u - qx[i], ev = v - qy[i];
                double e = Math.sqrt(eu * eu + ev * ev);
                double weight = e < 1.0 ? 1.0 : 1.0 / e; // Huber with k = 1 pixel
                // derivatives of X, Y, Z with respect to omega, for X' = exp(omega) X ~ X + omega x X:
                // dX = (0, Z, -Y), dY = (-Z, 0, X), dZ = (Y, -X, 0). Written out, as this runs for
                // every point and allocating here would keep the garbage collector busy.
                double f = focal / (Z * Z);
                ju[0] = f * (-X * Y);
                ju[1] = f * (Z * Z + X * X);
                ju[2] = f * (-Y * Z);
                jv[0] = f * (-Z * Z - Y * Y);
                jv[1] = f * (X * Y);
                jv[2] = f * (X * Z);
                for(int row = 0; row < 3; row++) {
                    for(int col = 0; col < 3; col++)
                        h[row * 3 + col] += weight * (ju[row] * ju[col] + jv[row] * jv[col]);
                    g[row] += weight * (ju[row] * eu + jv[row] * ev);
                }
            }
            double[] step = ElsMath.solve3(h, g);
            if( step == null )
                return null;
            double[] d = ElsMath.fromRotationVector(-step[0], -step[1], -step[2]);
            r = ElsMath.normalize(ElsMath.mul(d, r));
            if( step[0] * step[0] + step[1] * step[1] + step[2] * step[2] < 1.0e-14 )
                break;
        }
        return r;
    }

    private void keepInliers() {
        int n = 0;
        for(int i = 0; i < count; i++) {
            if( ok[i] && inlier[i] ) {
                px[n] = qx[i];
                py[n] = qy[i];
                n++;
            }
        }
        count = n;
    }

    private void keepTracked() {
        int n = 0;
        for(int i = 0; i < count; i++) {
            if( ok[i] ) {
                px[n] = qx[i];
                py[n] = qy[i];
                n++;
            }
        }
        count = n;
    }

    /** Adds the best corner in each grid cell that has no point yet. Works on prev (the frame
     *  just analysed), whose gradients are ready.
     */
    private void addNewPoints() {
        boolean[] occupied = new boolean[GRID_X * GRID_Y];
        for(int i = 0; i < count; i++) {
            int gx = (int)(px[i] * GRID_X / width);
            int gy = (int)(py[i] * GRID_Y / height);
            if( gx >= 0 && gx < GRID_X && gy >= 0 && gy < GRID_Y )
                occupied[gy * GRID_X + gx] = true;
        }
        float[] gxImg = prevGx[0];
        float[] gyImg = prevGy[0];
        boolean half = light;
        int limit = half ? maxPoints / 2 : maxPoints;
        for(int cell = 0; cell < GRID_X * GRID_Y && count < limit; cell++) {
            if( occupied[cell] )
                continue;
            int cxCell = cell % GRID_X, cyCell = cell / GRID_X;
            if( half && ((cxCell + cyCell) & 1) != 0 )
                continue;
            int x0 = Math.max(BORDER, cxCell * width / GRID_X);
            int x1 = Math.min(width - BORDER, (cxCell + 1) * width / GRID_X);
            int y0 = Math.max(BORDER, cyCell * height / GRID_Y);
            int y1 = Math.min(height - BORDER, (cyCell + 1) * height / GRID_Y);
            double bestScore = MIN_CORNER_SCORE;
            int bestX = -1, bestY = -1;
            for(int y = y0; y < y1; y += 2) {
                for(int x = x0; x < x1; x += 2) {
                    double a = 0.0, b = 0.0, c = 0.0;
                    for(int dy = -2; dy <= 2; dy++) {
                        int base = (y + dy) * width + x - 2;
                        for(int dx = 0; dx < 5; dx++) {
                            double gxv = gxImg[base + dx], gyv = gyImg[base + dx];
                            a += gxv * gxv;
                            b += gxv * gyv;
                            c += gyv * gyv;
                        }
                    }
                    double score = 0.5 * (a + c) - Math.sqrt(0.25 * (a - c) * (a - c) + b * b);
                    if( score > bestScore ) {
                        bestScore = score;
                        bestX = x;
                        bestY = y;
                    }
                }
            }
            if( bestX >= 0 ) {
                px[count] = bestX;
                py[count] = bestY;
                count++;
            }
        }
    }
}
