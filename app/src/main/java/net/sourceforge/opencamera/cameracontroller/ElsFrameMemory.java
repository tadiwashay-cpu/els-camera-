package net.sourceforge.opencamera.cameracontroller;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.util.Log;

/** ELS: how much memory stabilization may use to hold frames (its lookahead), chosen by the user
 *  in Settings > Video or automatically from the phone's RAM.
 *
 *  More memory doesn't change a recording that already has all it needs: ELS only takes what a
 *  recording needs (the mode's lookahead plus the frames on their way through the analysis). It
 *  matters for the smoother modes (Walk, Super Steady, Auto: half a second of lookahead) at
 *  1440p and 60 fps, and for stabilizing 4K at all. The most it may be is MAX_BYTES, and no more
 *  than MAX_SHARE_OF_RAM of the phone's RAM.
 *
 *  Android doesn't let an app close other apps (since Android 14, not even background ones), so
 *  when memory is short the user is asked to close them (warnIfLow).
 *
 *  The sizes are plain Java, so they can be unit tested on a PC.
 */
public class ElsFrameMemory {
    private static final String TAG = "ElsFrameMemory";
    public static final String PREF = "preference_els_frame_memory";
    public static final String PREF_AUTO = "auto";
    /** Bytes the last stabilized recording wanted. */
    public static final String LAST_NEED_PREF = "els_frame_memory_last_need";
    public static final long MB = 1024L * 1024L;
    /** The choices in Settings, MB. */
    public static final int [] OPTIONS_MB = {128, 256, 512, 1024, 1536, 2048};
    public static final long MAX_BYTES = 2048L * MB;
    static final double MAX_SHARE_OF_RAM = 0.45;
    /** Stored frames beyond the lookahead, for the frames still on their way through the
     *  analysis (see ElsRenderer). */
    public static final int TRANSIT_SLOTS = 8;
    /** The longest lookahead of any mode (Super Steady, Auto), seconds. */
    public static final double LONGEST_LOOKAHEAD_SECONDS = 0.5;
    /** Quality capture is at most this wide (CameraController2.ELS_MAX_CAPTURE_WIDTH). */
    static final int MAX_CAPTURE_WIDTH = 2560;

    /** Phones with less RAM than this (3 GB class, such as the Redmi 12C; 4 GB phones report
     *  about 3.6 GB or more) get less frame memory. On the 12C, Android closed the app while
     *  recording 1440p with 100 MB of stored frames, but not with 68 MB: the camera, the
     *  encoder and the system need the rest. */
    static final long LOW_RAM_BYTES = 3400L * 1000L * 1000L;
    /** Auto on a low RAM phone: all of 1080p's longest lookahead (68 MB), and 13 stored
     *  frames at 1440p. */
    static final long LOW_RAM_AUTO = 72L * MB;
    /** The most a low RAM phone may be given, whatever is chosen in Settings: the same as Auto.
     *  The 12C was closed by Android again while recording 1440p with 121 MB (Dec 2026). */
    static final long LOW_RAM_MAX = LOW_RAM_AUTO;

    public static boolean isLowRam(long totalRam) {
        return totalRam > 0 && totalRam < LOW_RAM_BYTES;
    }

    /** The memory used when the user leaves it on Auto. */
    public static long autoBudget(long totalRam) {
        if( isLowRam(totalRam) )
            return LOW_RAM_AUTO;
        long gb = totalRam / (1000L * 1000L * 1000L); // marketed sizes, e.g. 6 GB
        return gb >= 8 ? 320L * MB : gb >= 6 ? 224L * MB : 104L * MB;
    }

    /** The most the user may choose on a phone with this much RAM. */
    public static long maxBudget(long totalRam) {
        if( isLowRam(totalRam) )
            return LOW_RAM_MAX;
        return Math.max(autoBudget(totalRam), Math.min(MAX_BYTES, (long)(MAX_SHARE_OF_RAM * totalRam)));
    }

    /** The memory for a setting value ("auto" or MB). */
    public static long budget(String value, long totalRam) {
        if( value != null && !PREF_AUTO.equals(value) ) {
            try {
                long mb = Long.parseLong(value.trim());
                if( mb > 0 )
                    return Math.min(mb * MB, maxBudget(totalRam));
            }
            catch(NumberFormatException ignored) {
            }
        }
        return autoBudget(totalRam);
    }

    /** Bytes to store one frame: luma plus half-size colour (OpenGL ES 3), or RGBA. */
    public static long frameBytes(int width, int height, boolean compact) {
        if( !compact )
            return 4L * width * height;
        long cw = (width + 1) / 2, ch = (height + 1) / 2;
        return (long)width * height + 2L * cw * ch;
    }

    /** Bytes a recording wants: the lookahead plus the frames in transit. */
    public static long need(int width, int height, double fps, double lookaheadSeconds, boolean compact) {
        int lookahead = Math.max(2, (int)Math.round(fps * lookaheadSeconds));
        return (lookahead + TRANSIT_SLOTS) * frameBytes(width, height, compact);
    }

    /** Bytes for the best stabilization of a 16:9 recording `height` lines high: the longest
     *  lookahead, and for one below 1440p, a Quality capture up to 1440p (spare pixels for the
     *  crop, so it isn't scaled up). */
    public static long bestNeed(int height, int fps) {
        int capture_h = height;
        if( height < 1440 )
            capture_h = Math.min((int)Math.round(height * 1.5), MAX_CAPTURE_WIDTH * 9 / 16);
        int capture_w = (int)Math.round(capture_h * 16.0 / 9.0);
        return need(capture_w, capture_h, fps, LONGEST_LOOKAHEAD_SECONDS, true);
    }

    // ---------------------------------------------------------------- on the phone

    public static long totalRam(Context context) {
        ActivityManager.MemoryInfo info = memoryInfo(context);
        return info != null ? info.totalMem : 0;
    }

    public static ActivityManager.MemoryInfo memoryInfo(Context context) {
        try {
            ActivityManager am = (ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
            if( am == null )
                return null;
            ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(info);
            return info;
        }
        catch(RuntimeException e) {
            Log.e(TAG, "failed to read the phone's memory: " + e);
            return null;
        }
    }

    /** The memory chosen in Settings (or Auto) for this phone. */
    public static long budget(Context context) {
        ActivityManager.MemoryInfo info = memoryInfo(context);
        long total = info != null ? info.totalMem : 0;
        String value = PREF_AUTO;
        try {
            value = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF, PREF_AUTO);
        }
        catch(RuntimeException ignored) {
        }
        return budget(value, total);
    }

    private static boolean warned = false;

    /** If the phone is short of free memory for recording, asks the user (once per app run) to
     *  close the apps in the background. Main thread. */
    public static void warnIfLow(Context context) {
        if( warned )
            return;
        ActivityManager.MemoryInfo info = memoryInfo(context);
        if( info == null )
            return;
        long expected;
        try {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
            expected = prefs.getLong(LAST_NEED_PREF, 0);
        }
        catch(RuntimeException e) {
            expected = 0;
        }
        long budget = budget(context);
        if( expected <= 0 )
            expected = Math.min(budget, 128L * MB);
        expected = Math.min(expected, budget);
        // the camera, the encoder and the app itself need room too
        if( info.lowMemory || info.availMem < expected + 300L * MB ) {
            warned = true;
            long free_mb = info.availMem / MB;
            net.sourceforge.opencamera.ElsDiagnostics.event("low memory warning: " + free_mb + " MB free, ELS expects to use " + expected / MB + " MB");
            net.sourceforge.opencamera.ElsIsland.show(context, context.getString(net.sourceforge.opencamera.R.string.els_low_memory, free_mb));
        }
    }
}
