package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsAutoMode;
import net.sourceforge.opencamera.cameracontroller.ElsGravity;
import net.sourceforge.opencamera.cameracontroller.ElsLoadGovernor;
import net.sourceforge.opencamera.cameracontroller.ElsMath;
import net.sourceforge.opencamera.cameracontroller.ElsMotionEstimator;
import net.sourceforge.opencamera.cameracontroller.ElsPathSmoother;
import net.sourceforge.opencamera.cameracontroller.ElsStabilizeMode;
import net.sourceforge.opencamera.cameracontroller.ElsWarmUp;
import net.sourceforge.opencamera.cameracontroller.ElsWarp;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Tests the ELS stabilizer's maths on synthetic footage: a textured scene filmed by a camera
 *  whose exact rotation is known, so the estimates can be checked against the truth.
 */
public class ElsStabilizationTest {
    private static final double FOCAL_NORM = 0.65; // about a 75 degree wide lens, like the Redmi 12C
    private static final double DEG = Math.PI / 180.0;

    /** A scene far away (so only rotation matters): a texture on the plane z = 1 in world space. */
    private static class Scene {
        static final int SIZE = 2048;
        static final double EXTENT = 1.6; // the texture covers x, y in [-EXTENT, EXTENT]
        final float[] tex = new float[SIZE * SIZE];

        Scene(long seed) {
            Random random = new Random(seed);
            for(int i = 0; i < tex.length; i++)
                tex[i] = 110.0f;
            // rectangles and discs of random greys give corners to track, like a real scene
            for(int k = 0; k < 2500; k++) {
                int x0 = random.nextInt(SIZE), y0 = random.nextInt(SIZE);
                int size = 6 + random.nextInt(40);
                float grey = 20 + random.nextInt(215);
                boolean disc = random.nextBoolean();
                for(int y = y0; y < Math.min(SIZE, y0 + size); y++) {
                    for(int x = x0; x < Math.min(SIZE, x0 + size); x++) {
                        if( disc ) {
                            double dx = x - x0 - size / 2.0, dy = y - y0 - size / 2.0;
                            if( dx * dx + dy * dy > size * size / 4.0 )
                                continue;
                        }
                        tex[y * SIZE + x] = grey;
                    }
                }
            }
            // soften a little, as a lens would
            float[] blurred = new float[tex.length];
            for(int y = 1; y < SIZE - 1; y++) {
                for(int x = 1; x < SIZE - 1; x++) {
                    float sum = 0;
                    for(int dy = -1; dy <= 1; dy++)
                        for(int dx = -1; dx <= 1; dx++)
                            sum += tex[(y + dy) * SIZE + x + dx];
                    blurred[y * SIZE + x] = sum / 9.0f;
                }
            }
            System.arraycopy(blurred, 0, tex, 0, tex.length);
        }

        /** Grey level seen along a world direction. */
        double sample(double wx, double wy, double wz) {
            if( wz <= 1.0e-6 )
                return 0.0;
            double u = (wx / wz + EXTENT) / (2.0 * EXTENT) * (SIZE - 1);
            double v = (wy / wz + EXTENT) / (2.0 * EXTENT) * (SIZE - 1);
            if( u < 0 || v < 0 || u >= SIZE - 1 || v >= SIZE - 1 )
                return 0.0;
            int iu = (int)u, iv = (int)v;
            double au = u - iu, av = v - iv;
            int i = iv * SIZE + iu;
            return (1 - au) * (1 - av) * tex[i] + au * (1 - av) * tex[i + 1] + (1 - au) * av * tex[i + SIZE] + au * av * tex[i + SIZE + 1];
        }

        /**
         * Renders what a camera with orientation q (camera to world) sees.
         * @param objectShift if >= 0, a moving object (a patch of different texture) covers part
         *                    of the frame, shifted by this many pixels.
         */
        double[] render(double[] q, int w, int h, double focalNorm, Random noise, double objectShift) {
            double[] m = ElsMath.toMatrix(q);
            double f = focalNorm * w;
            double[] img = new double[w * h];
            for(int y = 0; y < h; y++) {
                for(int x = 0; x < w; x++) {
                    double rx = (x + 0.5 - 0.5 * w) / f, ry = (y + 0.5 - 0.5 * h) / f;
                    double wx = m[0] * rx + m[1] * ry + m[2];
                    double wy = m[3] * rx + m[4] * ry + m[5];
                    double wz = m[6] * rx + m[7] * ry + m[8];
                    double value = sample(wx, wy, wz);
                    if( objectShift >= 0.0 && x > 0.55 * w && x < 0.85 * w && y > 0.3 * h && y < 0.9 * h ) {
                        // an object moving on its own, e.g. a person walking across
                        value = sample(0.3 + (x + objectShift) / f, 0.2 + y / f, 1.0);
                    }
                    if( noise != null )
                        value += noise.nextGaussian() * 2.0;
                    img[y * w + x] = value;
                }
            }
            return img;
        }
    }

    private static byte[] toBytes(double[] img) {
        byte[] out = new byte[img.length];
        for(int i = 0; i < img.length; i++)
            out[i] = (byte)Math.max(0, Math.min(255, (int)Math.round(img[i])));
        return out;
    }

    /** The frame-to-frame motion as the estimator defines it: rays of frame a to rays of frame b. */
    private static double[] trueMotion(double[] qa, double[] qb) {
        return ElsMath.normalize(ElsMath.mul(ElsMath.conj(qb), qa));
    }

    private static double angleBetween(double[] a, double[] b) {
        return ElsMath.angle(ElsMath.mul(ElsMath.conj(a), b));
    }

    @Test
    public void testMath() {
        double[] q = ElsMath.fromRotationVector(0.1, -0.2, 0.05);
        double[] v = ElsMath.toRotationVector(q);
        assertEquals(0.1, v[0], 1e-12);
        assertEquals(-0.2, v[1], 1e-12);
        assertEquals(0.05, v[2], 1e-12);
        double[] back = ElsMath.fromMatrix(ElsMath.toMatrix(q));
        assertTrue(angleBetween(q, back) < 1e-9);
        // a matrix with a negative trace exercises the other branches of fromMatrix
        double[] big = ElsMath.fromRotationVector(2.5, 1.0, -0.5);
        assertTrue(angleBetween(big, ElsMath.fromMatrix(ElsMath.toMatrix(big))) < 1e-9);
        // TRIAD recovers a rotation from two directions
        double[] a1 = {0.1, 0.2, 1.0}, a2 = {-0.3, 0.1, 1.0};
        normalize(a1);
        normalize(a2);
        double[] m = ElsMath.toMatrix(q);
        double[] r = ElsMath.triad(a1, a2, ElsMath.apply(m, a1), ElsMath.apply(m, a2));
        assertNotNull(r);
        assertTrue(angleBetween(q, r) < 1e-9);
        // solve3
        double[] a = {4, 1, 0.5, 1, 3, 0.2, 0.5, 0.2, 2};
        double[] x = ElsMath.solve3(a, new double[]{1, 2, 3});
        assertNotNull(x);
        assertEquals(1, 4 * x[0] + 1 * x[1] + 0.5 * x[2], 1e-12);
        assertEquals(2, 1 * x[0] + 3 * x[1] + 0.2 * x[2], 1e-12);
        assertEquals(3, 0.5 * x[0] + 0.2 * x[1] + 2 * x[2], 1e-12);
        // scale
        assertEquals(0.5 * ElsMath.angle(q), ElsMath.angle(ElsMath.scale(q, 0.5)), 1e-12);
    }

    private static void normalize(double[] v) {
        double n = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        v[0] /= n;
        v[1] /= n;
        v[2] /= n;
    }

    /** Runs the estimator over a sequence and returns {mean error, max error} in degrees. */
    private static double[] runEstimator(double[][] path, boolean movingObject, int[] lostCount) {
        return runEstimator(path, movingObject, lostCount, false, 1);
    }

    /**
     * @param light Whether the estimator does less work (ElsLoadGovernor.LEVEL_LIGHT).
     * @param every Analyse every this many frames (2 at ElsLoadGovernor.LEVEL_MINIMUM).
     */
    private static double[] runEstimator(double[][] path, boolean movingObject, int[] lostCount, boolean light, int every) {
        int w = 640, h = 360;
        Scene scene = new Scene(1);
        Random noise = new Random(2);
        ElsMotionEstimator estimator = new ElsMotionEstimator(w, h, FOCAL_NORM);
        estimator.setLight(light);
        double sum = 0.0, max = 0.0;
        long time = 0;
        int n = 0;
        for(int k = 0; k < path.length; k += every) {
            double[] img = scene.render(path[k], w, h, FOCAL_NORM, noise, movingObject ? 9.0 * k : -1.0);
            ElsMotionEstimator.Result result = estimator.estimate(toBytes(img));
            if( k == 0 ) {
                assertEquals(ElsMotionEstimator.STATUS_NONE, result.status);
                continue;
            }
            if( result.status == ElsMotionEstimator.STATUS_LOST ) {
                lostCount[0]++;
                continue;
            }
            double err = angleBetween(result.rotation, trueMotion(path[k - every], path[k])) / DEG;
            sum += err;
            max = Math.max(max, err);
            n++;
            if( k > 3 )
                time += result.timeNs;
        }
        System.out.println("estimator: mean error " + (sum / n) + " deg, max " + max + " deg, lost " + lostCount[0]
                + ", mean time " + (time / 1.0e6 / Math.max(1, n - 3)) + " ms");
        return new double[]{sum / n, max};
    }

    @Test
    public void testEstimatorHandShake() {
        // random hand shake in yaw, pitch and roll
        Random random = new Random(3);
        double[][] path = new double[40][];
        double[] q = ElsMath.identity();
        for(int k = 0; k < path.length; k++) {
            double[] step = ElsMath.fromRotationVector(random.nextGaussian() * 0.6 * DEG, random.nextGaussian() * 0.6 * DEG, random.nextGaussian() * 0.3 * DEG);
            q = ElsMath.normalize(ElsMath.mul(q, step));
            path[k] = q;
        }
        int[] lost = {0};
        double[] err = runEstimator(path, false, lost);
        assertEquals(0, lost[0]);
        assertTrue("mean error " + err[0], err[0] < 0.02);
        assertTrue("max error " + err[1], err[1] < 0.08);
    }

    /**
     * Lock on a point: the estimator follows a tapped point from frame to frame. Runs a gentle
     * shake and checks the reported position against the truth, for a point on the moving
     * object (it moves 9 pixels a frame on its own) or for a still point in the background.
     * @return the largest error in analysis pixels.
     */
    private static double runTargetTracking(boolean onObject, double x0, double y0) {
        int w = 640, h = 360;
        double f = FOCAL_NORM * w;
        Scene scene = new Scene(1);
        Random noise = new Random(2);
        Random random = new Random(4);
        ElsMotionEstimator estimator = new ElsMotionEstimator(w, h, FOCAL_NORM);
        double[] q = ElsMath.identity();
        double[] world = null; // the background point's direction in the world
        double max = 0.0;
        int frames = 16;
        for(int k = 0; k < frames; k++) {
            double[] step = ElsMath.fromRotationVector(random.nextGaussian() * 0.3 * DEG, random.nextGaussian() * 0.3 * DEG, random.nextGaussian() * 0.1 * DEG);
            q = ElsMath.normalize(ElsMath.mul(q, step));
            double[] m = ElsMath.toMatrix(q); // camera to world
            double tx, ty;
            if( onObject ) {
                // the object is drawn in picture coordinates, its texture moving left
                tx = x0 - 9.0 * k;
                ty = y0;
            }
            else {
                if( world == null ) {
                    double rx = (x0 + 0.5 - 0.5 * w) / f, ry = (y0 + 0.5 - 0.5 * h) / f;
                    world = new double[]{m[0] * rx + m[1] * ry + m[2], m[3] * rx + m[4] * ry + m[5], m[6] * rx + m[7] * ry + m[8]};
                }
                double cx = m[0] * world[0] + m[3] * world[1] + m[6] * world[2];
                double cy = m[1] * world[0] + m[4] * world[1] + m[7] * world[2];
                double cz = m[2] * world[0] + m[5] * world[1] + m[8] * world[2];
                tx = 0.5 * w - 0.5 + f * cx / cz;
                ty = 0.5 * h - 0.5 + f * cy / cz;
            }
            if( k == 0 )
                estimator.setTarget(7, tx, ty);
            double[] img = scene.render(q, w, h, FOCAL_NORM, noise, 9.0 * k);
            ElsMotionEstimator.Result result = estimator.estimate(toBytes(img));
            assertEquals(ElsMotionEstimator.TARGET_TRACKED, result.targetStatus);
            assertEquals(7, result.targetId);
            double err = Math.hypot(result.targetX - tx, result.targetY - ty);
            max = Math.max(max, err);
            // the ray points at the reported position
            double[] ray = result.targetRay;
            assertEquals(1.0, Math.sqrt(ray[0] * ray[0] + ray[1] * ray[1] + ray[2] * ray[2]), 1.0e-9);
        }
        estimator.clearTarget();
        ElsMotionEstimator.Result result = estimator.estimate(toBytes(scene.render(q, w, h, FOCAL_NORM, noise, 9.0 * frames)));
        assertEquals(ElsMotionEstimator.TARGET_NONE, result.targetStatus);
        System.out.println("target tracking " + (onObject ? "on the moving object" : "on the background")
                + " from (" + x0 + ", " + y0 + "): max error " + max + " px");
        return max;
    }

    @Test
    public void testTargetTracking() {
        assertTrue(runTargetTracking(true, 512.0, 180.0) < 0.3);
        // background points, some on detail and some on plain areas (no detail to follow: the
        // point must then stay put in the scene rather than wander), away from the moving object
        double[][] points = {{60, 60}, {105, 80}, {150, 100}, {195, 120}, {240, 140}, {285, 160},
                {330, 60}, {160, 180}, {80, 300}, {250, 320}, {500, 40}, {600, 300}};
        for(double[] p : points)
            assertTrue(runTargetTracking(false, p[0], p[1]) < 0.3);
    }

    @Test
    public void testEstimatorIgnoresMovingObject() {
        // a gentle shake while an object crossing a fifth of the frame moves fast on its own
        Random random = new Random(4);
        double[][] path = new double[30][];
        double[] q = ElsMath.identity();
        for(int k = 0; k < path.length; k++) {
            double[] step = ElsMath.fromRotationVector(random.nextGaussian() * 0.3 * DEG, random.nextGaussian() * 0.3 * DEG, random.nextGaussian() * 0.1 * DEG);
            q = ElsMath.normalize(ElsMath.mul(q, step));
            path[k] = q;
        }
        int[] lost = {0};
        double[] err = runEstimator(path, true, lost);
        assertEquals(0, lost[0]);
        assertTrue("mean error " + err[0], err[0] < 0.03);
        assertTrue("max error " + err[1], err[1] < 0.1);
    }

    @Test
    public void testEstimatorFastPan() {
        // a fast pan: 2.5 degrees per frame (75 degrees a second at 30 fps), with shake on top,
        // then a sudden stop
        Random random = new Random(5);
        double[][] path = new double[40][];
        double[] q = ElsMath.identity();
        for(int k = 0; k < path.length; k++) {
            double yaw = k < 30 ? 2.5 * DEG : 0.0;
            double[] step = ElsMath.fromRotationVector(random.nextGaussian() * 0.2 * DEG, yaw + random.nextGaussian() * 0.2 * DEG, 0.0);
            q = ElsMath.normalize(ElsMath.mul(q, step));
            path[k] = q;
        }
        int[] lost = {0};
        double[] err = runEstimator(path, false, lost);
        assertEquals(0, lost[0]);
        assertTrue("mean error " + err[0], err[0] < 0.03);
        assertTrue("max error " + err[1], err[1] < 0.1);
    }

    @Test
    public void testEstimatorFlatSceneIsLost() {
        // a blank wall: nothing to track, must report lost and no motion rather than guess
        ElsMotionEstimator estimator = new ElsMotionEstimator(640, 360, FOCAL_NORM);
        byte[] blank = new byte[640 * 360];
        java.util.Arrays.fill(blank, (byte)100);
        estimator.estimate(blank);
        ElsMotionEstimator.Result result = estimator.estimate(blank);
        assertEquals(ElsMotionEstimator.STATUS_LOST, result.status);
        assertTrue(ElsMath.angle(result.rotation) < 1e-12);
    }

    @Test
    public void testLostFrameDuringPanKeepsMoving() {
        // a steady pan with one unusable frame (e.g. motion blur) in the middle: the estimate for
        // it must carry the pan on, not say the camera stopped (which would add a jolt)
        int w = 640, h = 360;
        Scene scene = new Scene(10);
        ElsMotionEstimator estimator = new ElsMotionEstimator(w, h, FOCAL_NORM);
        double[] step = ElsMath.fromRotationVector(0, 1.0 * DEG, 0);
        double[] q = ElsMath.identity();
        byte[] blank = new byte[w * h];
        java.util.Arrays.fill(blank, (byte)100);
        for(int k = 0; k < 12; k++) {
            q = ElsMath.normalize(ElsMath.mul(q, step));
            byte[] frame = k == 8 ? blank : toBytes(scene.render(q, w, h, FOCAL_NORM, null, -1.0));
            ElsMotionEstimator.Result result = estimator.estimate(frame);
            if( k == 8 ) {
                assertEquals(ElsMotionEstimator.STATUS_LOST, result.status);
                double err = angleBetween(result.rotation, ElsMath.conj(step)) / DEG;
                assertTrue("lost frame should continue the pan, error " + err + " deg", err < 0.05);
            }
        }
    }

    /** A synthetic camera path: a steady pan plus hand tremor. Returns the orientations. */
    private static double[][] panWithTremor(int frames, double panPerFrame, double tremorAmplitude) {
        double[][] path = new double[frames][];
        for(int k = 0; k < frames; k++) {
            double t = k / 30.0;
            double yaw = panPerFrame * k + tremorAmplitude * (Math.sin(2 * Math.PI * 7.0 * t) + 0.6 * Math.sin(2 * Math.PI * 4.3 * t + 1.0));
            double pitch = tremorAmplitude * (Math.sin(2 * Math.PI * 5.1 * t + 0.4) + 0.5 * Math.sin(2 * Math.PI * 9.0 * t));
            double roll = 0.3 * tremorAmplitude * Math.sin(2 * Math.PI * 6.0 * t + 2.0);
            // camera to world: yaw about y, then pitch about x, then roll about z
            double[] q = ElsMath.mul(ElsMath.fromRotationVector(0, yaw, 0), ElsMath.mul(ElsMath.fromRotationVector(pitch, 0, 0), ElsMath.fromRotationVector(0, 0, roll)));
            path[k] = ElsMath.normalize(q);
        }
        return path;
    }

    /** Feeds a path to a smoother and returns the virtual (stabilized) orientations. */
    private static double[][] smooth(double[][] path, ElsWarp warp, int lookahead, boolean[] alwaysFits) {
        ElsPathSmoother smoother = new ElsPathSmoother(warp, lookahead, lookahead / 2.0, 0.12, 0.04);
        double[][] virtual = new double[path.length][];
        int next = 0;
        for(int k = 0; k < path.length; k++) {
            smoother.addMotion(k - 1, k, k == 0 ? ElsMath.identity() : trueMotion(path[k - 1], path[k]));
            // like ElsRenderer: draw a frame once lookahead frames after it are known
            while( next <= k - lookahead ) {
                double[] c = smoother.correction(next);
                if( !warp.fits(c) )
                    alwaysFits[0] = false;
                // steady camera to world = real camera to world * (steady rays to real rays)
                virtual[next] = ElsMath.mul(path[next], c);
                next++;
            }
        }
        return virtual;
    }

    /** Angle between consecutive frames' steps: how much the motion jerks (second difference). */
    private static double jitter(double[][] path, int from, int to) {
        double sum = 0.0;
        int n = 0;
        for(int k = from + 1; k < to - 1; k++) {
            if( path[k - 1] == null || path[k + 1] == null )
                continue;
            double[] step1 = ElsMath.mul(ElsMath.conj(path[k - 1]), path[k]);
            double[] step2 = ElsMath.mul(ElsMath.conj(path[k]), path[k + 1]);
            double a = angleBetween(step1, step2);
            sum += a * a;
            n++;
        }
        return Math.sqrt(sum / n);
    }

    @Test
    public void testSmootherRemovesTremorWithoutLag() {
        ElsWarp warp = new ElsWarp(2560, 1440, FOCAL_NORM, 1.2);
        int lookahead = 4;
        double pan = 0.5 * DEG;
        double[][] path = panWithTremor(150, pan, 0.25 * DEG);
        boolean[] fits = {true};
        double[][] virtual = smooth(path, warp, lookahead, fits);
        assertTrue("crop left the frame", fits[0]);
        double before = jitter(path, 10, 140);
        double after = jitter(virtual, 10, 140);
        System.out.println("tremor jitter: before " + before / DEG + " deg, after " + after / DEG + " deg (" + (100 * (1 - after / before)) + "% removed)");
        assertTrue("jitter not reduced enough: " + after / before, after < 0.25 * before);
        // no lag: during the pan the steady camera points where the pan points, on average
        double meanYawError = 0.0;
        int n = 0;
        for(int k = 10; k < 140; k++) {
            if( virtual[k] == null )
                continue;
            // the steady camera relative to the ideal pan line
            double[] rel = ElsMath.mul(ElsMath.conj(ElsMath.fromRotationVector(0, pan * k, 0)), virtual[k]);
            meanYawError += ElsMath.toRotationVector(rel)[1];
            n++;
        }
        meanYawError /= n;
        System.out.println("mean yaw offset from pan line: " + meanYawError / DEG + " deg");
        assertTrue("steady path lags the pan: " + meanYawError / DEG, Math.abs(meanYawError) < 0.05 * DEG);
    }

    @Test
    public void testSmootherStaysInsideFrame() {
        // violent shake (several degrees): the correction must be limited, never showing the edge
        ElsWarp warp = new ElsWarp(2560, 1440, FOCAL_NORM, 1.2);
        Random random = new Random(6);
        double[][] path = new double[200][];
        double[] q = ElsMath.identity();
        for(int k = 0; k < path.length; k++) {
            double s = (k > 50 && k < 80) ? 4.0 * DEG : 0.5 * DEG;
            q = ElsMath.normalize(ElsMath.mul(q, ElsMath.fromRotationVector(random.nextGaussian() * s, random.nextGaussian() * s, random.nextGaussian() * s * 0.5)));
            path[k] = q;
        }
        boolean[] fits = {true};
        smooth(path, warp, 4, fits);
        assertTrue("crop left the frame", fits[0]);
    }

    @Test
    public void testWarpShowsTheSteadyCameraView() {
        // render the real camera's input frame, warp it with a known correction, and compare with
        // a direct render from the steady camera: they must match
        Scene scene = new Scene(7);
        int inW = 960, inH = 540, outW = 640, outH = 360;
        double zoom = 1.2;
        double[] real = ElsMath.fromRotationVector(0.8 * DEG, -1.5 * DEG, 1.2 * DEG);
        double[] steady = ElsMath.identity();
        double[] input = scene.render(real, inW, inH, FOCAL_NORM, null, -1.0);
        ElsWarp warp = new ElsWarp(inW, inH, FOCAL_NORM, zoom);
        double[] correction = ElsMath.mul(ElsMath.conj(real), steady); // virtual rays to real rays
        assertTrue(warp.fits(correction));
        // the steady camera with the output's narrower view: same focal length in input pixels,
        // so in output pixels it is scaled by outW / cropWidth = outW * zoom / inW
        double outFocalNorm = FOCAL_NORM * zoom;
        double[] expected = scene.render(steady, outW, outH, outFocalNorm, null, -1.0);
        double[] m = ElsMath.toMatrix(correction);
        double[] p = new double[2];
        double sum = 0.0;
        int n = 0;
        for(int y = 0; y < outH; y++) {
            for(int x = 0; x < outW; x++) {
                double u = (x + 0.5) / outW;
                double v = 1.0 - (y + 0.5) / outH; // GL's v is up
                assertTrue(warp.mapToInput(m, u, v, p));
                double value = bilinear(input, inW, inH, p[0] - 0.5, p[1] - 0.5);
                sum += Math.abs(value - expected[y * outW + x]);
                n++;
            }
        }
        double mean = sum / n;
        System.out.println("warp vs steady camera: mean difference " + mean + " grey levels");
        assertTrue("warp doesn't match the steady view: " + mean, mean < 4.0);

        // and with no correction, the output is just the centred crop: different from the
        // steady view, so the check above means something
        double[] identity = ElsMath.toMatrix(ElsMath.identity());
        sum = 0.0;
        for(int y = 0; y < outH; y++) {
            for(int x = 0; x < outW; x++) {
                warp.mapToInput(identity, (x + 0.5) / outW, 1.0 - (y + 0.5) / outH, p);
                sum += Math.abs(bilinear(input, inW, inH, p[0] - 0.5, p[1] - 0.5) - expected[y * outW + x]);
            }
        }
        System.out.println("uncorrected vs steady camera: mean difference " + sum / n);
        assertTrue(sum / n > 4.0 * mean);
    }

    private static double bilinear(double[] img, int w, int h, double x, double y) {
        x = Math.max(0, Math.min(w - 1.001, x));
        y = Math.max(0, Math.min(h - 1.001, y));
        int ix = (int)x, iy = (int)y;
        double ax = x - ix, ay = y - iy;
        int i = iy * w + ix;
        return (1 - ax) * (1 - ay) * img[i] + ax * (1 - ay) * img[i + 1] + (1 - ax) * ay * img[i + w] + ax * ay * img[i + w + 1];
    }

    @Test
    public void testMeshMatchesExactWarp() {
        // the GPU draws the warp as a 16x16 mesh and interpolates linearly inside each cell;
        // check that is close enough to the exact mapping, for a large correction
        int inW = 2560, inH = 1440;
        ElsWarp warp = new ElsWarp(inW, inH, FOCAL_NORM, 1.2);
        double[] q = ElsMath.fromRotationVector(1.5 * DEG, 3.0 * DEG, 2.0 * DEG);
        assertTrue(warp.fits(q));
        int g = ElsWarp.GRID;
        float[] tc = new float[(g + 1) * (g + 1) * 2];
        warp.meshTexCoords(q, tc);
        double[] m = ElsMath.toMatrix(q);
        double[] p = new double[2];
        double maxError = 0.0;
        for(int iy = 0; iy <= 200; iy++) {
            for(int ix = 0; ix <= 200; ix++) {
                double u = ix / 200.0, v = iy / 200.0;
                int col = Math.min(g - 1, (int)(u * g)), row = Math.min(g - 1, (int)(v * g));
                double fu = u * g - col, fv = v * g - row;
                // the two triangles of a cell: (a, b, c) and (b, d, c), split along b-c
                int a = row * (g + 1) + col, b = a + 1, c = a + g + 1, d = c + 1;
                double s, t;
                if( fu + fv <= 1.0 ) {
                    s = tc[2 * a] + fu * (tc[2 * b] - tc[2 * a]) + fv * (tc[2 * c] - tc[2 * a]);
                    t = tc[2 * a + 1] + fu * (tc[2 * b + 1] - tc[2 * a + 1]) + fv * (tc[2 * c + 1] - tc[2 * a + 1]);
                }
                else {
                    s = tc[2 * d] + (1 - fu) * (tc[2 * c] - tc[2 * d]) + (1 - fv) * (tc[2 * b] - tc[2 * d]);
                    t = tc[2 * d + 1] + (1 - fu) * (tc[2 * c + 1] - tc[2 * d + 1]) + (1 - fv) * (tc[2 * b + 1] - tc[2 * d + 1]);
                }
                warp.mapToInput(m, u, v, p);
                double ex = s * inW - p[0];
                double ey = (1.0 - t) * inH - p[1];
                maxError = Math.max(maxError, Math.hypot(ex, ey));
            }
        }
        System.out.println("mesh vs exact warp: max error " + maxError + " input pixels");
        assertTrue("mesh error too large: " + maxError, maxError < 0.25);
    }

    @Test
    public void testEndToEnd() {
        // shaky footage through estimator + smoother: the result must be much steadier than the
        // input, measured against the true camera path
        int w = 640, h = 360;
        Scene scene = new Scene(8);
        Random noise = new Random(9);
        double[][] path = panWithTremor(75, 0.3 * DEG, 0.3 * DEG);
        ElsMotionEstimator estimator = new ElsMotionEstimator(w, h, FOCAL_NORM);
        ElsWarp warp = new ElsWarp(2560, 1440, FOCAL_NORM, 1.2);
        int lookahead = 4;
        ElsPathSmoother smoother = new ElsPathSmoother(warp, lookahead, lookahead / 2.0, 0.12, 0.04);
        double[][] virtual = new double[path.length][];
        int next = 0;
        for(int k = 0; k < path.length; k++) {
            ElsMotionEstimator.Result result = estimator.estimate(toBytes(scene.render(path[k], w, h, FOCAL_NORM, noise, -1.0)));
            smoother.addMotion(k - 1, k, result.rotation);
            while( next <= k - lookahead ) {
                virtual[next] = ElsMath.mul(path[next], smoother.correction(next));
                next++;
            }
        }
        double before = jitter(path, 8, 70);
        double after = jitter(virtual, 8, 70);
        System.out.println("end to end jitter: before " + before / DEG + " deg, after " + after / DEG + " deg");
        assertTrue("not steady enough: " + after / before, after < 0.3 * before);
    }

    // ---- Phase 6: rolling shutter and horizon lock ----

    /** Camera to world at time t (in frames): a fast pan with tremor in all three axes. */
    private static double[] shakyPan(double t) {
        double s = t / 30.0;
        double yaw = 1.5 * DEG * t + 0.6 * DEG * Math.sin(2 * Math.PI * 4.0 * s);
        double pitch = 0.5 * DEG * Math.sin(2 * Math.PI * 3.1 * s + 0.4);
        double roll = 0.4 * DEG * Math.sin(2 * Math.PI * 2.3 * s + 1.0);
        return ElsMath.normalize(ElsMath.mul(ElsMath.fromRotationVector(0, yaw, 0),
                ElsMath.mul(ElsMath.fromRotationVector(pitch, 0, 0), ElsMath.fromRotationVector(0, 0, roll))));
    }

    /** Renders a rolling-shutter frame: each row seen at its own time, the middle row at t. */
    private static double[] renderRollingShutter(Scene scene, double t, double readout, int w, int h) {
        double f = FOCAL_NORM * w;
        double[] img = new double[w * h];
        for(int y = 0; y < h; y++) {
            double[] m = ElsMath.toMatrix(shakyPan(t + ((y + 0.5) / h - 0.5) * readout));
            for(int x = 0; x < w; x++) {
                double rx = (x + 0.5 - 0.5 * w) / f, ry = (y + 0.5 - 0.5 * h) / f;
                img[y * w + x] = scene.sample(m[0] * rx + m[1] * ry + m[2], m[3] * rx + m[4] * ry + m[5], m[6] * rx + m[7] * ry + m[8]);
            }
        }
        return img;
    }

    @Test
    public void testRollingShutterCorrection() {
        // frames from a rolling-shutter camera (readout 80% of the frame interval) in a fast,
        // shaky pan: with the correction, the warped frames must match what a steady
        // global-shutter camera sees; without it they mustn't
        Scene scene = new Scene(11);
        int inW = 480, inH = 270, outW = 320, outH = 180;
        double zoom = 1.2, readout = 0.8;
        int lookahead = 4, frames = 30;
        ElsWarp warp = new ElsWarp(inW, inH, FOCAL_NORM, zoom);
        warp.setReadoutFraction(readout);
        ElsPathSmoother smoother = new ElsPathSmoother(warp, lookahead, lookahead / 2.0, 0.12, 0.04);
        double sumOn = 0.0, sumOff = 0.0;
        int n = 0, next = 0;
        double[] p = new double[2];
        for(int k = 0; k < frames; k++) {
            smoother.addMotion(k - 1, k, k == 0 ? ElsMath.identity() : trueMotion(shakyPan(k - 1), shakyPan(k)));
            while( next <= k - lookahead ) {
                double[] c = smoother.correction(next);
                double[] rate = smoother.getLastRate();
                if( next >= 8 && next % 3 == 0 ) {
                    double[] input = renderRollingShutter(scene, next, readout, inW, inH);
                    double[] steady = ElsMath.mul(shakyPan(next), c);
                    double[] expected = scene.render(steady, outW, outH, FOCAL_NORM * zoom, null, -1.0);
                    double[] m = ElsMath.toMatrix(c);
                    for(int y = 0; y < outH; y++) {
                        for(int x = 0; x < outW; x++) {
                            double u = (x + 0.5) / outW, v = 1.0 - (y + 0.5) / outH;
                            double e = expected[y * outW + x];
                            assertTrue(warp.mapToInput(c, m, rate, u, v, p));
                            sumOn += Math.abs(bilinear(input, inW, inH, p[0] - 0.5, p[1] - 0.5) - e);
                            assertTrue(warp.mapToInput(m, u, v, p));
                            sumOff += Math.abs(bilinear(input, inW, inH, p[0] - 0.5, p[1] - 0.5) - e);
                            n++;
                        }
                    }
                }
                next++;
            }
        }
        double on = sumOn / n, off = sumOff / n;
        System.out.println("rolling shutter: corrected " + on + ", uncorrected " + off + " grey levels from the steady view");
        assertTrue("rolling-shutter correction doesn't match the steady view: " + on, on < 4.0);
        assertTrue("rolling shutter made no difference, so the test proves nothing", off > 2.5 * on);
    }

    @Test
    public void testRollingShutterStaysInsideFrame() {
        // the bent outline must still be inside the frame, even in a violent shake
        ElsWarp warp = new ElsWarp(2560, 1440, FOCAL_NORM, 1.2);
        warp.setReadoutFraction(0.8);
        ElsPathSmoother smoother = new ElsPathSmoother(warp, 4, 2.0, 0.12, 0.04);
        Random random = new Random(12);
        double[] q = ElsMath.identity(), prev = q;
        int next = 0;
        for(int k = 0; k < 200; k++) {
            double s = (k > 50 && k < 90) ? 3.0 * DEG : 0.5 * DEG;
            q = ElsMath.normalize(ElsMath.mul(q, ElsMath.fromRotationVector(random.nextGaussian() * s, random.nextGaussian() * s, random.nextGaussian() * s * 0.5)));
            smoother.addMotion(k - 1, k, k == 0 ? ElsMath.identity() : trueMotion(prev, q));
            prev = q;
            while( next <= k - 4 ) {
                double[] c = smoother.correction(next);
                double[] rate = smoother.getLastRate();
                double[] m = ElsMath.toMatrix(c);
                double[] p = new double[2];
                boolean identityFits = warp.fits(ElsMath.identity(), rate);
                for(int i = 0; i <= 16; i++) {
                    for(int j = 0; j <= 16; j += 16) {
                        // left and right edges, then top and bottom
                        for(int side = 0; side < 2; side++) {
                            double u = side == 0 ? j / 16.0 : i / 16.0, v = side == 0 ? i / 16.0 : j / 16.0;
                            assertTrue(warp.mapToInput(c, m, rate, u, v, p));
                            if( identityFits ) {
                                // 2 pixels of slack for the sides' slight bend between checked points
                                assertTrue("outside at frame " + next + ": " + p[0] + ", " + p[1],
                                        p[0] > -2 && p[0] < 2562 && p[1] > -2 && p[1] < 1442);
                            }
                        }
                    }
                }
                next++;
            }
        }
    }

    /** Runs the horizon lock on a camera held with a constant roll (plus tremor), and returns
     *  the roll left in the steady picture (radians): RMS over the last 100 frames.
     */
    private static double horizonResidual(double holdRoll, ElsWarp warp, double[] appliedRoll) {
        int lookahead = 4;
        ElsPathSmoother smoother = new ElsPathSmoother(warp, lookahead, lookahead / 2.0, 0.12, 0.04);
        smoother.setHorizonLock(true, 0.5 * warp.maxRoll());
        Random random = new Random(13);
        double[][] path = panWithTremor(240, 0.0, 0.2 * DEG);
        double[] hold = ElsMath.fromRotationVector(0, 0, holdRoll);
        double[] down = {0.0, 1.0, 0.0}; // true gravity in world coordinates
        int next = 0;
        double sum = 0.0;
        int n = 0;
        for(int k = 0; k < path.length; k++) {
            path[k] = ElsMath.normalize(ElsMath.mul(hold, path[k]));
            smoother.addMotion(k - 1, k, k == 0 ? ElsMath.identity() : trueMotion(path[k - 1], path[k]));
            while( next <= k - lookahead ) {
                // the accelerometer: gravity in camera coordinates, plus sensor noise and the
                // sway of walking (about 1.5 m/s^2 side to side at 2 Hz)
                double sway = 0.15 * Math.sin(2 * Math.PI * 2.0 * next / 30.0);
                double[] g = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(path[next])), new double[]{sway, 1.0, 0.0});
                for(int i = 0; i < 3; i++)
                    g[i] += 0.02 * random.nextGaussian();
                smoother.addGravity(next, g, 1.0 / 45.0); // 1.5 s per stage, as ElsRenderer
                double[] c = smoother.correction(next);
                assertTrue(warp.fits(c));
                double[] steady = ElsMath.mul(path[next], c);
                double[] gs = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(steady)), down);
                // roll of the picture: angle of gravity from the nearest picture axis
                double a = Math.atan2(gs[0], gs[1]);
                double residual = Math.IEEEremainder(a, Math.PI / 2.0);
                if( next >= path.length - 100 - lookahead ) {
                    sum += residual * residual;
                    n++;
                }
                appliedRoll[0] = smoother.getLastRoll();
                next++;
            }
        }
        return Math.sqrt(sum / n);
    }

    @Test
    public void testHorizonLock() {
        ElsWarp warp = new ElsWarp(2560, 1440, FOCAL_NORM, 1.2);
        double maxRoll = 0.5 * warp.maxRoll();
        System.out.println("horizon lock: up to " + maxRoll / DEG + " deg");
        assertTrue(maxRoll > 2.0 * DEG && maxRoll < 5.0 * DEG);
        double[] applied = new double[1];
        // a small tilt is levelled completely, either way, and in portrait too
        for(double tilt : new double[]{2.0 * DEG, -1.5 * DEG, 90.0 * DEG + 1.5 * DEG}) {
            double residual = horizonResidual(tilt, warp, applied);
            System.out.println("held at " + tilt / DEG + " deg: picture tilted " + residual / DEG + " deg");
            // the test's sensor noise is about 10x a real accelerometer's, so this is pessimistic
            assertTrue("horizon not level: " + residual / DEG, residual < 0.25 * DEG);
        }
        // a large tilt is levelled as far as allowed, and no further
        double residual = horizonResidual(10.0 * DEG, warp, applied);
        System.out.println("held at 10 deg: picture tilted " + residual / DEG + " deg, roll added " + applied[0] / DEG);
        assertTrue(Math.abs(applied[0]) <= maxRoll * 1.01 && Math.abs(applied[0]) > 0.9 * maxRoll);
        assertTrue(residual < 10.0 * DEG - 0.9 * maxRoll);
    }

    /** Where gravity (pointing down, in device coordinates) points in the camera's frames. */
    private static double[] gravityInFrame(int sensorOrientation, boolean front, double gx, double gy, double gz) {
        double[] a = ElsGravity.cameraAxes(sensorOrientation, front);
        return new double[]{gx * a[0] + gy * a[1] + gz * a[2], gx * a[3] + gy * a[4] + gz * a[5], gx * a[6] + gy * a[7] + gz * a[8]};
    }

    @Test
    public void testGravityAxes() {
        double e = 1.0e-9;
        // back camera, usual mounting (90): landscape with the phone's top to the left is the
        // frame's own upright orientation, so down is the frame's down (+y)
        double[] g = gravityInFrame(90, false, -1, 0, 0);
        assertEquals(0.0, g[0], e);
        assertEquals(1.0, g[1], e);
        // held upright (portrait): the frame is on its side, down is the frame's +x
        g = gravityInFrame(90, false, 0, -1, 0);
        assertEquals(1.0, g[0], e);
        assertEquals(0.0, g[1], e);
        // pointing at the ground, phone flat with the screen up: down is straight ahead
        g = gravityInFrame(90, false, 0, 0, -1);
        assertEquals(1.0, g[2], e);
        // a camera mounted the other way up (270): the same landscape hold is upside down
        g = gravityInFrame(270, false, -1, 0, 0);
        assertEquals(-1.0, g[1], e);
        // front camera (270): portrait upright makes down the frame's -x; screen up looks at the sky
        g = gravityInFrame(270, true, 0, -1, 0);
        assertEquals(-1.0, g[0], e);
        g = gravityInFrame(270, true, 0, 0, -1);
        assertEquals(-1.0, g[2], e);
        // always a right-handed set (x cross y = z), as the camera rays are
        for(int o = 0; o < 360; o += 90) {
            for(boolean front : new boolean[]{false, true}) {
                double[] a = ElsGravity.cameraAxes(o, front);
                assertEquals(a[6], a[1] * a[5] - a[2] * a[4], e);
                assertEquals(a[7], a[2] * a[3] - a[0] * a[5], e);
                assertEquals(a[8], a[0] * a[4] - a[1] * a[3], e);
            }
        }
    }

    // ---- Phase 7: modes and lock on a point ----

    /** A smoother set up for a mode at 30 fps, as ElsRenderer does. */
    private static ElsPathSmoother smootherFor(ElsStabilizeMode mode, ElsWarp warp) {
        int lookahead = (int)Math.round(30 * mode.lookaheadSeconds);
        double[] sigma = new double[3];
        for(int i = 0; i < 3; i++)
            sigma[i] = Math.min(lookahead, 30 * mode.sigmaSeconds[i]);
        return new ElsPathSmoother(warp, lookahead, sigma, 0.12, 0.04);
    }

    /** Walking: a turn (yaw) plus footsteps bobbing the camera up and down (pitch, 2 Hz) plus
     *  tremor. Camera to world for each frame.
     */
    private static double[][] walkPath(int frames) {
        double[][] path = new double[frames][];
        for(int k = 0; k < frames; k++) {
            double t = k / 30.0;
            double yaw = 0.3 * DEG * k + 0.15 * DEG * Math.sin(2 * Math.PI * 7.0 * t);
            double pitch = 1.0 * DEG * Math.sin(2 * Math.PI * 2.0 * t) + 0.15 * DEG * Math.sin(2 * Math.PI * 5.1 * t);
            path[k] = ElsMath.normalize(ElsMath.mul(ElsMath.fromRotationVector(0, yaw, 0), ElsMath.fromRotationVector(pitch, 0, 0)));
        }
        return path;
    }

    private static final Random TRACK_NOISE = new Random(22);

    /** Runs a path through a smoother; returns the steady orientations (null before output). */
    private static double[][] runSmoother(ElsPathSmoother smoother, ElsWarp warp, double[][] path, boolean[] fits, double[][] targets) {
        double[][] steady = new double[path.length][];
        int lookahead = smoother.getLookahead();
        int next = 0;
        for(int k = 0; k < path.length; k++) {
            smoother.addMotion(k - 1, k, k == 0 ? ElsMath.identity() : trueMotion(path[k - 1], path[k]));
            if( targets != null && targets[k] != null ) { // a world direction: where the camera sees it
                double[] ray = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(path[k])), targets[k]);
                // tracking isn't exact: about a third of a pixel of noise at 640 wide
                for(int i = 0; i < 2; i++)
                    ray[i] += TRACK_NOISE.nextGaussian() * 0.0008;
                smoother.addTarget(k, 1, ray, 3.0);
            }
            while( next <= k - lookahead ) {
                double[] c = smoother.correction(next);
                if( fits != null && !warp.fits(c) )
                    fits[0] = false;
                steady[next] = ElsMath.mul(path[next], c);
                next++;
            }
        }
        return steady;
    }

    /** RMS pitch of the steady camera's view direction over frames [from, to). */
    private static double rmsPitch(double[][] steady, int from, int to) {
        double sum = 0.0;
        int n = 0;
        for(int k = from; k < to; k++) {
            if( steady[k] == null )
                continue;
            double[] f = ElsMath.apply(ElsMath.toMatrix(steady[k]), new double[]{0, 0, 1});
            double pitch = Math.atan2(-f[1], Math.hypot(f[0], f[2]));
            sum += pitch * pitch;
            n++;
        }
        return Math.sqrt(sum / n);
    }

    @Test
    public void testWalkModeRemovesFootsteps() {
        ElsWarp warp = new ElsWarp(2560, 1440, FOCAL_NORM, 1.2);
        double[][] path = walkPath(240);
        boolean[] fits = {true};
        double[][] standard = runSmoother(smootherFor(ElsStabilizeMode.get(ElsStabilizeMode.STANDARD), warp), warp, path, fits, null);
        double[][] walk = runSmoother(smootherFor(ElsStabilizeMode.get(ElsStabilizeMode.WALK), warp), warp, path, fits, null);
        assertTrue("crop left the frame", fits[0]);
        double before = rmsPitch(path, 30, 200), afterStandard = rmsPitch(standard, 30, 200), afterWalk = rmsPitch(walk, 30, 200);
        System.out.println("footstep bob: " + before / DEG + " deg, Standard " + afterStandard / DEG + ", Walk " + afterWalk / DEG);
        assertTrue("Walk doesn't remove the bob: " + afterWalk / before, afterWalk < 0.2 * before);
        assertTrue("Walk should beat Standard on footsteps", afterWalk < 0.5 * afterStandard);
        // and the turn is kept, without lag
        double meanYawError = 0.0;
        int n = 0;
        for(int k = 30; k < 200; k++) {
            double[] f = ElsMath.apply(ElsMath.toMatrix(walk[k]), new double[]{0, 0, 1});
            meanYawError += Math.atan2(f[0], f[2]) - 0.3 * DEG * k;
            n++;
        }
        System.out.println("Walk: mean yaw offset from the turn " + meanYawError / n / DEG + " deg");
        assertTrue(Math.abs(meanYawError / n) < 0.05 * DEG);
    }

    @Test
    public void testSuperSteadyStaysInsideFrame() {
        ElsStabilizeMode mode = ElsStabilizeMode.get(ElsStabilizeMode.SUPER_STEADY);
        ElsWarp warp = new ElsWarp(2560, 1440, FOCAL_NORM, mode.cropZoom);
        assertTrue("Super Steady's crop must still be at least 1080p wide", 2560 / mode.cropZoom >= 1920);
        Random random = new Random(21);
        double[][] path = new double[240][];
        double[] q = ElsMath.identity();
        for(int k = 0; k < path.length; k++) {
            double s = (k > 60 && k < 120) ? 3.0 * DEG : 0.6 * DEG;
            q = ElsMath.normalize(ElsMath.mul(q, ElsMath.fromRotationVector(random.nextGaussian() * s, random.nextGaussian() * s, random.nextGaussian() * s * 0.5)));
            path[k] = q;
        }
        boolean[] fits = {true};
        double[][] steady = runSmoother(smootherFor(mode, warp), warp, path, fits, null);
        assertTrue("crop left the frame", fits[0]);
        // this shake is violent enough for the margin to limit any mode, so compare with Standard
        double[][] standard = runSmoother(smootherFor(ElsStabilizeMode.get(ElsStabilizeMode.STANDARD), warp), warp, path, null, null);
        double before = jitter(path, 10, 220), after = jitter(steady, 10, 220), afterStandard = jitter(standard, 10, 220);
        System.out.println("Super Steady: jitter " + before / DEG + " -> " + after / DEG + " deg (Standard " + afterStandard / DEG + ")");
        assertTrue(after < 0.25 * before);
        assertTrue(after < afterStandard);
    }

    /** Angle between where the target is held in the steady picture and where it should be. */
    private static double targetDrift(double[][] steady, double[][] targets, int from, int to) {
        double[] first = null;
        double worst = 0.0;
        for(int k = from; k < to; k++) {
            double[] v = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(steady[k])), targets[k]);
            normalize(v);
            if( first == null ) {
                first = v;
                continue;
            }
            double dot = Math.max(-1.0, Math.min(1.0, v[0] * first[0] + v[1] * first[1] + v[2] * first[2]));
            worst = Math.max(worst, Math.acos(dot));
        }
        return worst;
    }

    @Test
    public void testLockHoldsAPoint() {
        ElsStabilizeMode mode = ElsStabilizeMode.get(ElsStabilizeMode.LOCK);
        ElsWarp warp = new ElsWarp(2560, 1440, FOCAL_NORM, mode.cropZoom);
        // the camera drifts slowly to the side while shaking; the target stays put in the world
        double[][] path = panWithTremor(200, 0.03 * DEG, 0.25 * DEG);
        double[][] targets = new double[path.length][];
        double[] fixed = {Math.sin(4 * DEG), 0.02, Math.cos(4 * DEG)};
        for(int k = 20; k < path.length; k++)
            targets[k] = fixed;
        boolean[] fits = {true};
        double[][] steady = runSmoother(smootherFor(mode, warp), warp, path, fits, targets);
        assertTrue("crop left the frame", fits[0]);
        double drift = targetDrift(steady, targets, 40, 185);
        System.out.println("lock, still target: held within " + drift / DEG + " deg");
        assertTrue("the target wandered: " + drift / DEG, drift < 0.1 * DEG);
        // without the lock the camera's drift moves it (so the check above means something)
        double[][] plain = runSmoother(smootherFor(ElsStabilizeMode.get(ElsStabilizeMode.STANDARD), warp), warp, path, null, null);
        assertTrue(targetDrift(plain, targets, 40, 185) > 2.0 * DEG);

        // a moving target (someone walking past): the camera follows it smoothly
        for(int k = 20; k < path.length; k++) {
            double a = 4 * DEG + 0.04 * DEG * (k - 20);
            targets[k] = new double[]{Math.sin(a), 0.02, Math.cos(a)};
        }
        steady = runSmoother(smootherFor(mode, warp), warp, path, fits, targets);
        drift = targetDrift(steady, targets, 40, 185);
        System.out.println("lock, moving target: held within " + drift / DEG + " deg");
        assertTrue("the moving target wandered: " + drift / DEG, drift < 0.15 * DEG);
    }

    // ---- Phase 8: Auto mode ----

    /** Hand tremor while holding the phone (degrees): two wobbles at 6 to 9 Hz, plus noise. */
    private static double[] tremor(int k, Random noise) {
        double t = k / 30.0;
        double a = 0.15 * Math.sin(2 * Math.PI * 6.3 * t) + 0.1 * Math.sin(2 * Math.PI * 8.7 * t + 1.0);
        double b = 0.12 * Math.sin(2 * Math.PI * 7.1 * t + 2.0) + 0.1 * Math.sin(2 * Math.PI * 9.3 * t);
        return new double[]{a + 0.03 * noise.nextGaussian(), b + 0.03 * noise.nextGaussian(), 0.3 * a};
    }

    /** A camera path (camera to world per frame) from yaw, pitch and roll in degrees. */
    private static double[] orientation(double yawDeg, double pitchDeg, double rollDeg) {
        return ElsMath.normalize(ElsMath.mul(ElsMath.mul(ElsMath.fromRotationVector(0, yawDeg * DEG, 0),
                ElsMath.fromRotationVector(pitchDeg * DEG, 0, 0)), ElsMath.fromRotationVector(0, 0, rollDeg * DEG)));
    }

    /** The Auto mode's choice at each frame of a path. */
    private static int[] autoModes(double[][] path) {
        ElsAutoMode auto = new ElsAutoMode(30.0);
        int[] modes = new int[path.length];
        for(int k = 1; k < path.length; k++) {
            auto.addMotion(trueMotion(path[k - 1], path[k]), 1);
            modes[k] = auto.getMode();
        }
        System.out.println("  measures at the end: pan " + auto.getPanRate() + ", bounce " + auto.getBounceRate()
                + ", movement " + auto.getMovement() + " deg/s");
        return modes;
    }

    /** The mode chosen over most of frames [from, to). */
    private static int dominantMode(int[] modes, int from, int to) {
        int[] counts = new int[ElsStabilizeMode.COUNT];
        for(int k = from; k < to; k++)
            counts[modes[k]]++;
        int best = 0;
        for(int i = 1; i < counts.length; i++)
            if( counts[i] > counts[best] )
                best = i;
        return best;
    }

    private static int modeChanges(int[] modes, int from, int to) {
        int n = 0;
        for(int k = from + 1; k < to; k++)
            if( modes[k] != modes[k - 1] )
                n++;
        return n;
    }

    @Test
    public void testAutoModeChoices() {
        int frames = 240; // 8 s
        Random noise = new Random(11);
        // standing still, holding the phone: tremor and a slow drift
        double[][] still = new double[frames][];
        for(int k = 0; k < frames; k++) {
            double[] tr = tremor(k, noise);
            still[k] = orientation(0.3 * Math.sin(k / 30.0 * 0.4) + tr[1], 0.2 * Math.sin(k / 30.0 * 0.3) + tr[0], tr[2]);
        }
        System.out.println("auto, standing still:");
        int[] modes = autoModes(still);
        assertEquals(ElsStabilizeMode.SUPER_STEADY, dominantMode(modes, 90, frames));
        assertEquals(ElsStabilizeMode.SUPER_STEADY, modes[frames - 1]);

        // walking: footsteps bob the camera (2 Hz) while turning gently, with tremor
        double[][] walk = new double[frames][];
        for(int k = 0; k < frames; k++) {
            double t = k / 30.0;
            double[] tr = tremor(k, noise);
            walk[k] = orientation(3.0 * t + tr[1], 0.8 * Math.sin(2 * Math.PI * 1.9 * t) + tr[0],
                    0.5 * Math.sin(2 * Math.PI * 0.95 * t) + tr[2]);
        }
        System.out.println("auto, walking:");
        modes = autoModes(walk);
        assertEquals(ElsStabilizeMode.WALK, dominantMode(modes, 90, frames));
        assertEquals(ElsStabilizeMode.WALK, modes[frames - 1]);

        // a slow pan (15 deg/s) with tremor
        double[][] pan = new double[frames][];
        for(int k = 0; k < frames; k++) {
            double[] tr = tremor(k, noise);
            pan[k] = orientation(15.0 * k / 30.0 + tr[1], tr[0], tr[2]);
        }
        System.out.println("auto, panning:");
        modes = autoModes(pan);
        assertEquals(ElsStabilizeMode.PAN, dominantMode(modes, 90, frames));
        assertEquals(ElsStabilizeMode.PAN, modes[frames - 1]);

        // moving the camera about to follow things, no steady turn and no footsteps
        double[][] handheld = new double[frames][];
        for(int k = 0; k < frames; k++) {
            double t = k / 30.0;
            double[] tr = tremor(k, noise);
            handheld[k] = orientation(2.0 * Math.sin(2 * Math.PI * 0.9 * t) + 1.0 * Math.sin(2 * Math.PI * 1.3 * t + 1.0) + tr[1],
                    1.5 * Math.sin(2 * Math.PI * 0.7 * t + 2.0) + tr[0], tr[2]);
        }
        System.out.println("auto, moving about:");
        modes = autoModes(handheld);
        assertEquals(ElsStabilizeMode.STANDARD, dominantMode(modes, 90, frames));
    }

    @Test
    public void testAutoModeSwitchesWithoutFlicker() {
        // 5 s standing still, then a 6 s pan, then 5 s still again
        int frames = 480;
        Random noise = new Random(12);
        double[][] path = new double[frames][];
        double yaw = 0.0;
        for(int k = 0; k < frames; k++) {
            boolean panning = k >= 150 && k < 330;
            if( panning )
                yaw += 20.0 / 30.0;
            double[] tr = tremor(k, noise);
            path[k] = orientation(yaw + tr[1], tr[0], tr[2]);
        }
        int[] modes = autoModes(path);
        int panFrom = -1, stillFrom = -1;
        for(int k = 150; k < frames && panFrom < 0; k++)
            if( modes[k] == ElsStabilizeMode.PAN )
                panFrom = k;
        for(int k = 330; k < frames && stillFrom < 0; k++)
            if( modes[k] == ElsStabilizeMode.SUPER_STEADY )
                stillFrom = k;
        System.out.println("auto: pan chosen " + (panFrom - 150) / 30.0 + " s after it started, still again "
                + (stillFrom - 330) / 30.0 + " s after it stopped; " + modeChanges(modes, 90, frames) + " changes");
        assertTrue("pan not chosen in time: " + panFrom, panFrom > 150 && panFrom < 150 + 45);
        assertTrue("still not chosen in time: " + stillFrom, stillFrom > 330 && stillFrom < 330 + 90);
        // still -> pan -> (maybe Standard on the way) -> still: no back and forth
        assertTrue(modeChanges(modes, 90, frames) <= 3);
    }

    @Test
    public void testSmoothingChangeHasNoJolt() {
        // a path with tremor and a slow turn; halfway the smoothing changes from Standard to
        // Super Steady strength. The picture must not jump when it does.
        double focal = FOCAL_NORM;
        ElsWarp warp = new ElsWarp(2560, 1440, focal, 1.33);
        int frames = 300, lookahead = 15;
        Random noise = new Random(13);
        double[][] path = new double[frames][];
        for(int k = 0; k < frames; k++) {
            double[] tr = tremor(k, noise);
            path[k] = orientation(2.0 * k / 30.0 + tr[1], tr[0], tr[2]);
        }
        double[] maxJump = new double[2];
        for(int run = 0; run < 2; run++) {
            ElsPathSmoother smoother = new ElsPathSmoother(warp, lookahead, 2.25, 0.12, 0.04);
            double[] previous = null;
            for(int k = 0; k < frames; k++) {
                smoother.addMotion(k - 1, k, k == 0 ? ElsMath.identity() : trueMotion(path[k - 1], path[k]));
                int m = k - lookahead;
                if( m < 0 )
                    continue;
                if( run == 1 && m == 150 )
                    smoother.setSigma(new double[]{6.0, 6.0, 6.0}, 20.0);
                // the steady camera's orientation: the real one turned by the correction
                double[] steady = ElsMath.mul(path[m], smoother.correction(m));
                if( previous != null && m > 40 ) {
                    // frame-to-frame change of the steady view, less the turn (2 deg/s)
                    double step = ElsMath.angle(ElsMath.mul(ElsMath.conj(previous), steady));
                    maxJump[run] = Math.max(maxJump[run], Math.abs(step - 2.0 / 30.0 * DEG));
                }
                previous = steady;
            }
        }
        System.out.println("smoothing change: largest frame-to-frame wobble " + maxJump[0] / DEG + " deg without a change, "
                + maxJump[1] / DEG + " deg with one");
        assertTrue("jolt when the smoothing changed: " + maxJump[1] / DEG, maxJump[1] < Math.max(1.5 * maxJump[0], 0.01 * DEG));
    }

    // ---- Phase 8: load governor ----

    @Test
    public void testEstimatorLighterWork() {
        // the cut-back analysis is still accurate: fewer points, and every other frame
        Random random = new Random(4);
        double[][] path = new double[40][];
        double[] q = ElsMath.identity();
        for(int k = 0; k < path.length; k++) {
            double[] step = ElsMath.fromRotationVector(random.nextGaussian() * 0.3 * DEG, random.nextGaussian() * 0.3 * DEG, random.nextGaussian() * 0.1 * DEG);
            q = ElsMath.normalize(ElsMath.mul(q, step));
            path[k] = q;
        }
        int[] lost = {0};
        System.out.print("light: ");
        double[] light = runEstimator(path, true, lost, true, 1);
        assertEquals(0, lost[0]);
        assertTrue("light mean error " + light[0], light[0] < 0.03);
        System.out.print("light, every other frame: ");
        double[] minimum = runEstimator(path, true, lost, true, 2);
        assertEquals(0, lost[0]);
        assertTrue("every other frame mean error " + minimum[0], minimum[0] < 0.03);
    }

    @Test
    public void testLoadGovernor() {
        double frameMs = 1000.0 / 30.0;
        // calm: stays at full
        ElsLoadGovernor governor = new ElsLoadGovernor();
        for(int k = 0; k < 300; k++)
            assertEquals(ElsLoadGovernor.LEVEL_FULL, governor.update(12.0, frameMs, 0));

        // the phone gets warm, then hot, then cools down
        governor.setThermalStatus(ElsLoadGovernor.THERMAL_MODERATE);
        assertEquals(ElsLoadGovernor.LEVEL_LIGHT, governor.update(12.0, frameMs, 0));
        governor.setThermalStatus(ElsLoadGovernor.THERMAL_SEVERE);
        assertEquals(ElsLoadGovernor.LEVEL_MINIMUM, governor.update(12.0, frameMs, 0));
        governor.setThermalStatus(ElsLoadGovernor.THERMAL_NONE);
        int k = 0;
        while( governor.update(12.0, frameMs, 0) != ElsLoadGovernor.LEVEL_FULL && k < 3000 )
            k++;
        System.out.println("governor: back to full " + k / 30.0 + " s after cooling");
        assertTrue(k > 30 * 8 && k < 30 * 20); // eases back, one level at a time

        // the analysis takes most of the frame time: steps up within a couple of seconds
        governor = new ElsLoadGovernor();
        int first = -1, second = -1;
        for(k = 0; k < 150; k++) {
            int level = governor.update(30.0, frameMs, 0);
            if( level >= 1 && first < 0 )
                first = k;
            if( level >= 2 && second < 0 )
                second = k;
        }
        System.out.println("governor: slow analysis, light after " + first / 30.0 + " s, minimum after " + second / 30.0 + " s");
        assertTrue(first > 0 && first <= 35);
        assertTrue(second > first && second <= 70);
        // still 30 ms per analysed frame, but at minimum that's only every other frame: it must
        // not step down (which would be busy again) and back up, over and over
        int changes = 0, previous = governor.getLevel();
        for(k = 0; k < 900; k++) {
            int level = governor.update(30.0, frameMs, 0);
            if( level != previous )
                changes++;
            previous = level;
        }
        assertEquals(0, changes);
        assertEquals(ElsLoadGovernor.LEVEL_MINIMUM, previous);

        // frames recorded early (late analysis): steps up at once
        governor = new ElsLoadGovernor();
        long late = 0;
        int level = ElsLoadGovernor.LEVEL_FULL;
        for(k = 0; k < 10 && level == ElsLoadGovernor.LEVEL_FULL; k++) {
            late++;
            level = governor.update(15.0, frameMs, late);
        }
        assertEquals(ElsLoadGovernor.LEVEL_LIGHT, level);
    }

    /** The warm-up before recording analyses all its made-up frames without failing. */
    @Test
    public void warmUpRuns() {
        assertEquals(12, ElsWarmUp.run(12, 60000000000L));
    }
}
