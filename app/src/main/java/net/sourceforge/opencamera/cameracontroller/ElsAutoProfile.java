package net.sourceforge.opencamera.cameracontroller;

/** ELS: the "Auto: day, dusk, night" video picture profile. Picks the camera's brightness curve
 *  from how much light there is, measured as the camera's exposure time times its ISO (more
 *  means darker):
 *  - daylight: REC709, the broadcast curve (the cleanest, most natural look in good light);
 *  - in between (dusk, indoors): sRGB, whose shadows are brighter than REC709's;
 *  - night: the camera's own curve (Default), which lifts the shadows most.
 *
 *  Switching the curve makes the picture jump in brightness, so it is only chosen when recording
 *  starts and while the camera screen is open, not during a recording; on the screen it changes
 *  at most every MIN_SECONDS_BETWEEN, and only once the light is clearly past a threshold
 *  (HYSTERESIS), so it doesn't flip at the edge.
 *
 *  Plain Java so it can be unit tested on a PC.
 */
public class ElsAutoProfile {
    public static final String PREF_VALUE = "els_auto";
    public static final int DAY = 0, DUSK = 1, NIGHT = 2;
    /** Exposure seconds x ISO: up to this is daylight (e.g. 1/100 s at ISO 200, or outdoors in
     *  shade); from NIGHT_FROM is night (e.g. 1/30 s at ISO 600, a street at night). */
    static final double DAY_UP_TO = 2.0, NIGHT_FROM = 20.0;
    /** How far past a threshold the light must be to leave the current choice. */
    static final double HYSTERESIS = 1.4;
    public static final double MIN_SECONDS_BETWEEN = 3.0;

    /** The choice for an exposure of exposureNs at iso, given the current choice (DAY, DUSK,
     *  NIGHT, or -1 for none yet). Returns current if the exposure isn't known. */
    public static int decide(long exposureNs, int iso, int current) {
        if( exposureNs <= 0 || iso <= 0 )
            return current >= 0 ? current : NIGHT;
        double light = exposureNs / 1.0e9 * iso;
        int plain = light <= DAY_UP_TO ? DAY : light >= NIGHT_FROM ? NIGHT : DUSK;
        if( current < 0 || plain == current )
            return plain;
        // only leave the current choice when clearly past its edge
        double low = current == DAY ? 0.0 : current == DUSK ? DAY_UP_TO : NIGHT_FROM;
        double high = current == DAY ? DAY_UP_TO : current == DUSK ? NIGHT_FROM : Double.MAX_VALUE;
        if( light > high * HYSTERESIS || light < low / HYSTERESIS )
            return plain;
        return current;
    }

    public static String name(int choice) {
        return choice == DAY ? "REC709 (daylight)" : choice == DUSK ? "sRGB (dusk)" : "Default (night)";
    }

    private static volatile int chosen = -1;

    /** The current choice (NIGHT before anything is measured: the camera's own curve). */
    public static int getChosen() {
        return chosen >= 0 ? chosen : NIGHT;
    }

    public static void setChosen(int choice) {
        chosen = choice;
    }
}
