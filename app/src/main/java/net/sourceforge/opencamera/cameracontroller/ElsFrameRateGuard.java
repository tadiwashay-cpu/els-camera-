package net.sourceforge.opencamera.cameracontroller;

/** ELS: keeps the recording at the camera's frame rate on a slow phone.
 *
 *  It compares the frames the camera delivers with the frames ELS manages to process. (The
 *  timestamps of recorded frames alone can't tell: when every frame takes too long, the gaps are
 *  all the same and look like a lower frame rate rather than dropped frames.) Comparing the two
 *  counts also isn't fooled when the camera itself slows down in low light.
 *
 *  But when ELS is too slow to take the camera's frames, the camera slows down too (it has
 *  nowhere to put new frames), and the two counts agree at, say, 27 fps. So when the camera's
 *  frame rate is fixed (steady frame rate, see setExpectedFps), the processed frames are also
 *  compared with that rate.
 *
 *  If, over about a second, fewer than 90% of the camera's frames (or 93% of the fixed rate) are
 *  processed for SLOW_SECONDS, the work is stepped down:
 *  - LEVEL_LIGHTER: the de-sharpen filter's extra texture reads are skipped, and only every other
 *    frame is analysed for stabilization.
 *  - LEVEL_LIGHTEST: as above, and the capture size is too big for this phone: later recordings
 *    capture at the recording size (as the Performance capture setting does).
 *  It doesn't step back up during a recording, so it doesn't flip between dropping and not, with
 *  one exception: a phone is slow for the first seconds of a recording (shaders and memory being
 *  set up, the processors speeding up), which isn't what it can do once running. So a step down
 *  in the first STARTUP_SECONDS is taken back, once, if the processing then keeps up well for
 *  RECOVER_SECONDS. Whether the lower level was really needed (neededLowerLevel, which is what
 *  later recordings should start at) is only known after a step down past the startup, or once
 *  DECIDE_SECONDS have passed without going back.
 *
 *  Plain Java so it can be unit tested on a PC. Call from one thread.
 */
public class ElsFrameRateGuard {
    public static final int LEVEL_NORMAL = 0;
    public static final int LEVEL_LIGHTER = 1;
    public static final int LEVEL_LIGHTEST = 2;

    static final double KEEP_UP_SHARE = 0.9;
    /** Of the fixed frame rate: 28 of 30 fps. Over a window of about a second, a steady 30 fps
     *  counts 30 or 31 frames, well clear of it. */
    static final double KEEP_UP_EXPECTED = 0.93;
    static final double SLOW_SECONDS = 1.5;
    private static final double WINDOW_SECONDS = 1.0;
    private static final double SETTLE_SECONDS = 1.0; // ignore the start of the recording
    static final double STARTUP_SECONDS = 8.0;
    /** Share of the frames (and of the fixed rate) processed for the processing to count as
     *  keeping up well after a step down in the startup. */
    static final double RECOVER_SHARE = 0.95;
    /** As RECOVER_SHARE, of the fixed frame rate (a camera fixed at 30 may give 29.6). */
    static final double RECOVER_SHARE_EXPECTED = 0.94;
    static final double RECOVER_SECONDS = 3.0;
    /** In Redmi 12C logs at night the start was slow for about 12 s. */
    static final double DECIDE_SECONDS = 30.0;

    private int level = LEVEL_NORMAL;
    private double startTime = -1.0;
    private double windowStart = -1.0;
    private long windowCamera, windowProcessed;
    private double slowFor = 0.0;
    private double expectedFps = 0.0;
    private int startLevel = LEVEL_NORMAL;
    private double lastTime = -1.0;
    private double keptUpFor = 0.0;
    private boolean recovered = false;
    private boolean steppedAfterStartup = false;

    /** The frame rate the camera is fixed at (steady frame rate), or 0 if it may vary (e.g. it
     *  slows down in low light). */
    public void setExpectedFps(double fps) {
        expectedFps = fps > 0.0 ? fps : 0.0;
    }

    /**
     * @param cameraFrames    Frames the camera has delivered so far.
     * @param processedFrames Frames processed (stored or recorded) so far.
     * @param nowSeconds      The time now, in seconds (any origin).
     * @return The level to work at now.
     */
    public int update(long cameraFrames, long processedFrames, double nowSeconds) {
        lastTime = nowSeconds;
        if( startTime < 0.0 ) {
            startTime = nowSeconds;
            windowStart = nowSeconds;
            windowCamera = cameraFrames;
            windowProcessed = processedFrames;
            return level;
        }
        if( cameraFrames < windowCamera || processedFrames < windowProcessed ) {
            // a counter was restarted (stabilization switched on): start a new window
            windowStart = nowSeconds;
            windowCamera = cameraFrames;
            windowProcessed = processedFrames;
            return level;
        }
        double span = nowSeconds - windowStart;
        if( span < WINDOW_SECONDS )
            return level;
        long camera = cameraFrames - windowCamera;
        long processed = processedFrames - windowProcessed;
        windowStart = nowSeconds;
        windowCamera = cameraFrames;
        windowProcessed = processedFrames;
        if( nowSeconds - startTime < SETTLE_SECONDS + WINDOW_SECONDS || camera <= 0 )
            return level;
        double elapsed = nowSeconds - startTime;
        boolean slow = processed < KEEP_UP_SHARE * camera
                || (expectedFps > 0.0 && processed < KEEP_UP_EXPECTED * expectedFps * span);
        if( slow ) {
            keptUpFor = 0.0;
            slowFor += span;
            if( slowFor >= SLOW_SECONDS && level < LEVEL_LIGHTEST ) {
                level++;
                slowFor = 0.0; // give the new level time to show its effect
                if( elapsed >= STARTUP_SECONDS )
                    steppedAfterStartup = true;
            }
        }
        else {
            slowFor = 0.0;
            boolean well = processed >= RECOVER_SHARE * camera
                    && (expectedFps <= 0.0 || processed >= RECOVER_SHARE_EXPECTED * expectedFps * span);
            keptUpFor = well ? keptUpFor + span : 0.0;
            if( level > startLevel && !recovered && !steppedAfterStartup && elapsed >= STARTUP_SECONDS
                    && elapsed < DECIDE_SECONDS && keptUpFor >= RECOVER_SECONDS ) {
                // only the startup was slow
                level = startLevel;
                recovered = true;
                keptUpFor = 0.0;
            }
        }
        return level;
    }

    /** True if the current level is below the one the recording started at, and that is known to
     *  be needed: later recordings should start at it. */
    public boolean neededLowerLevel() {
        if( level <= startLevel )
            return false;
        return steppedAfterStartup || (startTime >= 0.0 && lastTime - startTime >= DECIDE_SECONDS);
    }

    public int getLevel() {
        return level;
    }

    /** Starts the recording with the lighter work, which the start (the slowest part) can
     *  usually keep up with, going to the level it should work at (normal, or what startAt
     *  set) once the startup is over and the phone keeps up well (see the class notes). Without
     *  this, the start drops frames until the guard steps down. */
    public void beginLighter() {
        level = Math.max(level, LEVEL_LIGHTER);
    }

    /** Starts at a level already found to be needed (in an earlier recording on this phone), so
     *  the start of the recording isn't slow while the guard finds it again. */
    public void startAt(int level) {
        level = Math.min(level, LEVEL_LIGHTEST);
        this.level = Math.max(this.level, level);
        this.startLevel = Math.max(this.startLevel, level);
    }
}
