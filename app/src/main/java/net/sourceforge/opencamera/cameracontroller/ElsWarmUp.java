package net.sourceforge.opencamera.cameracontroller;

import android.os.Process;
import android.util.Log;

/** ELS: runs the motion analysis on made-up frames once, in the background, when video mode
 *  opens, so it is already compiled when recording starts.
 *
 *  Android first runs an app's code in an interpreter and compiles the busy parts while it runs.
 *  Without this, the first analyses of the first recording after the app starts take 0.4 to
 *  0.6 s instead of about 30 ms (seen in a Redmi 12C diagnostics log): frames pile up and get
 *  recorded before their motion is known, the start of the video is shaky and choppy, and the
 *  load governor drops to its lowest level. Once per app process; a few hundred ms of one core.
 */
public class ElsWarmUp {
    private static final String TAG = "ElsWarmUp";
    private static final int WIDTH = 640, HEIGHT = 360; // as ElsRenderer.ANALYSIS_WIDTH, 16:9
    private static final int FRAMES = 12;
    private static final long MAX_NS = 6000000000L;
    private static boolean started = false;

    /** Starts the warm-up, unless it has run already. Any thread. */
    public static synchronized void start() {
        if( started )
            return;
        started = true;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
                try {
                    long start = System.nanoTime();
                    int done = ElsWarmUp.run(FRAMES, MAX_NS);
                    Log.d(TAG, "warmed up the analysis with " + done + " frames in " + (System.nanoTime() - start) / 1000000 + " ms");
                }
                catch(Throwable e) {
                    // only a warm-up: never let it get in the way
                    Log.e(TAG, "warm-up failed: " + e);
                }
            }
        }, "ElsWarmUp");
        thread.start();
    }

    /** Analyses frames of a made-up scene drifting sideways. Returns the frames analysed. Plain
     *  Java (also run by the unit tests). */
    public static int run(int frames, long maxNs) {
        long start = System.nanoTime();
        ElsMotionEstimator estimator = new ElsMotionEstimator(WIDTH, HEIGHT, 0.65);
        ElsToneAdapter tone = new ElsToneAdapter();
        ElsLocalTone localTone = new ElsLocalTone();
        byte[] luma = new byte[WIDTH * HEIGHT];
        int done = 0;
        for(int i = 0; i < frames && System.nanoTime() - start < maxNs; i++) {
            scene(luma, 1.5 * i);
            // the lighter analysis (load governor) runs other code: warm up both
            estimator.setLight(i >= frames / 2);
            tone.measure(luma, WIDTH, HEIGHT);
            localTone.measure(luma, WIDTH, HEIGHT);
            estimator.estimate(luma);
            done++;
        }
        return done;
    }

    /** A textured scene (smooth waves plus blocks, so there are corners to follow), shifted
     *  right by `shift` pixels. */
    private static void scene(byte[] luma, double shift) {
        for(int y = 0; y < HEIGHT; y++) {
            for(int x = 0; x < WIDTH; x++) {
                double sx = x - shift;
                int bx = (int)Math.floor(sx / 24.0), by = y / 24;
                int hash = (bx * 73856093) ^ (by * 19349663);
                double block = ((hash >>> 8) & 63) - 32;
                double v = 120.0 + 50.0 * Math.sin(sx * 0.05 + y * 0.03) * Math.cos(y * 0.04 - sx * 0.02) + block;
                luma[y * WIDTH + x] = (byte)Math.max(0, Math.min(255, (int)v));
            }
        }
    }
}
