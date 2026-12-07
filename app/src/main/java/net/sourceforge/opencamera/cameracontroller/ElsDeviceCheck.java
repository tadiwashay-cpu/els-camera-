package net.sourceforge.opencamera.cameracontroller;

/** ELS: checks what this phone's hardware can run, before a feature is turned on, and limits
 *  phones far below what ELS needs:
 *  - no OpenGL ES 3 (ELS's GPU work needs it): no ELS at all, plain recording;
 *  - under MIN_STABILIZE_RAM of RAM (2 GB class or less: the frames ELS stabilization holds
 *    would get the app closed), or a LEGACY camera (no reliable frame timing or per-frame
 *    control): ELS colour looks only, no stabilization;
 *  - otherwise everything. The 3 GB class (the Redmi 12C) is the smallest phone ELS
 *    stabilization was tested on; there, ElsFrameMemory limits the stored frames and the frame
 *    rate guard learns which sizes are too slow.
 *  Plain Java so it can be tested on a PC; the Android side is in check().
 */
public class ElsDeviceCheck {
    public static final int FULL = 0;
    public static final int COLOUR_ONLY = 1;
    public static final int NONE = 2;

    /** OpenGL ES 3.0, as ConfigurationInfo.reqGlEsVersion. */
    static final int GLES_3 = 0x30000;
    /** Phones with less RAM than this (2 GB class: about 1.8-1.9 GB reported) don't stabilize. */
    static final long MIN_STABILIZE_RAM = 2500L * 1000L * 1000L;
    /** CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY. */
    static final int HARDWARE_LEVEL_LEGACY = 2;

    private ElsDeviceCheck() {
    }

    /** What ELS can run with ramBytes of RAM (0 if unknown), OpenGL ES glEsVersion (0 if
     *  unknown) and camera hardware level (-1 if unknown). */
    public static int tier(long ramBytes, int glEsVersion, int hardwareLevel) {
        if( glEsVersion > 0 && glEsVersion < GLES_3 )
            return NONE;
        if( ramBytes > 0 && ramBytes < MIN_STABILIZE_RAM )
            return COLOUR_ONLY;
        if( hardwareLevel == HARDWARE_LEVEL_LEGACY )
            return COLOUR_ONLY;
        return FULL;
    }

    /** Why, in a few words, for the user and the log; null for FULL. */
    public static String reason(long ramBytes, int glEsVersion, int hardwareLevel) {
        if( glEsVersion > 0 && glEsVersion < GLES_3 )
            return "this phone's graphics (OpenGL ES " + (glEsVersion >> 16) + "." + (glEsVersion & 0xffff) + ") can't run ELS: it needs OpenGL ES 3";
        if( ramBytes > 0 && ramBytes < MIN_STABILIZE_RAM )
            return String.format(java.util.Locale.US, "this phone has %.1f GB of memory: ELS stabilization needs 3 GB", ramBytes / 1.0e9);
        if( hardwareLevel == HARDWARE_LEVEL_LEGACY )
            return "this phone's camera is a basic (legacy) one: ELS stabilization needs more control of it";
        return null;
    }

    /** The phone's RAM and OpenGL ES version. */
    public static long ram(android.content.Context context) {
        return ElsFrameMemory.totalRam(context);
    }

    public static int glEsVersion(android.content.Context context) {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)context.getSystemService(android.content.Context.ACTIVITY_SERVICE);
            if( am != null && am.getDeviceConfigurationInfo() != null )
                return am.getDeviceConfigurationInfo().reqGlEsVersion;
        }
        catch(RuntimeException ignored) {
        }
        return 0;
    }
}
