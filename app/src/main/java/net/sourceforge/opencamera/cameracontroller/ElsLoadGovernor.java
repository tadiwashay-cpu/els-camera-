package net.sourceforge.opencamera.cameracontroller;

/** ELS: decides how much work the stabilization may do, so a long recording holds its frame
 *  rate and the phone doesn't overheat. Plain Java so it can be unit tested on a PC.
 *
 *  As the brief asks, the analysis is cut back before any recorded frame is dropped:
 *  - LEVEL_FULL: everything.
 *  - LEVEL_LIGHT: the analysis follows about half as many points (it still has plenty for a
 *    good estimate) and tries fewer rotations.
 *  - LEVEL_MINIMUM: as LEVEL_LIGHT, and only every other frame is analysed (the motion in
 *    between is spread evenly over the two frames).
 *
 *  Two things raise the level: Android's thermal status (the phone saying it is warm), and the
 *  analysis taking most of the time between frames (it then falls behind, and frames get
 *  recorded before their lookahead is known). The level drops back only after things have been
 *  calm for a while, so it doesn't flip back and forth.
 */
public class ElsLoadGovernor {
    public static final int LEVEL_FULL = 0;
    public static final int LEVEL_LIGHT = 1;
    public static final int LEVEL_MINIMUM = 2;

    // PowerManager.THERMAL_STATUS_ values (API 29), copied so this stays plain Java
    public static final int THERMAL_NONE = 0;
    public static final int THERMAL_LIGHT = 1;
    public static final int THERMAL_MODERATE = 2;
    public static final int THERMAL_SEVERE = 3;

    static final double BUSY = 0.8; // analysis time as a share of the frame time: too busy
    static final double CALM = 0.45; // ... comfortably fast
    private static final double BUSY_SECONDS = 1.0; // busy this long: step up
    private static final double CALM_SECONDS = 8.0; // calm this long: step down
    private static final int LATE_FRAMES_BUSY = 3; // frames recorded early within a second: step up

    private int level = LEVEL_FULL;
    private int thermal = THERMAL_NONE;
    private double busyFor = 0.0, calmFor = 0.0; // seconds
    private long lastLate = 0;
    private double lateWindow = 0.0; // seconds since the late count was last reset
    private int lateInWindow = 0;

    /** Android's thermal status (PowerManager.THERMAL_STATUS_*). Any thread. */
    public synchronized void setThermalStatus(int status) {
        thermal = status;
    }

    public synchronized int getThermalStatus() {
        return thermal;
    }

    public synchronized int getLevel() {
        return level;
    }

    /**
     * Call once per recorded frame.
     * @param analysisMs    Smoothed time to analyse a frame, ms (negative if not known yet).
     * @param frameMs       Time between frames, ms.
     * @param lateFrames    Frames recorded before their lookahead was ready, in total so far.
     * @return The level to work at now.
     */
    public synchronized int update(double analysisMs, double frameMs, long lateFrames) {
        double dt = frameMs / 1000.0;
        // the floor the phone's temperature sets
        int floor = thermal >= THERMAL_SEVERE ? LEVEL_MINIMUM : thermal >= THERMAL_MODERATE ? LEVEL_LIGHT : LEVEL_FULL;

        // frames recorded before their lookahead was ready: the analysis is behind
        lateWindow += dt;
        lateInWindow += (int)Math.max(0, lateFrames - lastLate);
        lastLate = lateFrames;
        boolean lateBurst = lateInWindow >= LATE_FRAMES_BUSY;
        if( lateWindow >= 1.0 ) {
            lateWindow = 0.0;
            lateInWindow = 0;
        }

        // at LEVEL_MINIMUM only every other frame is analysed, so the time per frame halves.
        // Calm is judged by the share the level below would have, so stepping down doesn't
        // make it busy again at once
        double perFrame = analysisMs < 0.0 ? 0.0 : analysisMs / frameMs;
        double share = level == LEVEL_MINIMUM ? perFrame / 2.0 : perFrame;
        if( share > BUSY || lateBurst ) {
            busyFor += dt;
            calmFor = 0.0;
        }
        else if( perFrame < CALM ) {
            calmFor += dt;
            busyFor = 0.0;
        }
        else {
            busyFor = 0.0;
            calmFor = 0.0;
        }

        if( (busyFor >= BUSY_SECONDS || lateBurst) && level < LEVEL_MINIMUM ) {
            level++;
            busyFor = 0.0;
            lateInWindow = 0;
        }
        else if( calmFor >= CALM_SECONDS && level > floor ) {
            level--;
            calmFor = 0.0;
        }
        if( level < floor ) {
            level = floor;
            calmFor = 0.0;
        }
        return level;
    }
}
