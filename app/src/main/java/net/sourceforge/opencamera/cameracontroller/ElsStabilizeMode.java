package net.sourceforge.opencamera.cameracontroller;

/** ELS: the stabilization modes, as settings for ElsPathSmoother and ElsRenderer. Plain Java so
 *  it can be unit tested on a PC.
 *
 *  Smoothing is set separately for each axis of the camera's rotation: pitch (tilting up and
 *  down), yaw (turning left and right) and roll (around the view direction). The smoothing
 *  window is symmetric (frames before and after), so steady movements pass through without lag
 *  in every mode; what differs is how slow a wobble has to be before it's kept as intended.
 */
public class ElsStabilizeMode {
    public static final int STANDARD = 0;
    public static final int WALK = 1;
    public static final int PAN = 2;
    public static final int SUPER_STEADY = 3;
    public static final int LOCK = 4;
    /** Picks Standard, Walk, Pan or Super Steady as it goes, from the measured motion (see
     *  ElsAutoMode). Starts with Standard's smoothing. */
    public static final int AUTO = 5;
    public static final int COUNT = 6;

    public static final String PREF = "preference_els_stabilize_mode";
    public static final String PREF_DEFAULT = "standard";
    private static final String[] PREF_VALUES = {"standard", "walk", "pan", "super_steady", "lock", "auto"};
    private static final String[] NAMES = {"Standard", "Walk", "Pan", "Super Steady", "Lock on point", "Auto"};

    public final int id;
    /** How far ahead (and back) the smoothing looks, in seconds. Longer needs more stored frames. */
    public final double lookaheadSeconds;
    /** Smoothing strength (Gaussian width) in seconds for pitch, yaw and roll. */
    public final double[] sigmaSeconds;
    /** Crop when the camera writes larger frames than the recording (Quality capture). */
    public final double cropZoom;
    /** Crop when the camera writes only the recording size (Performance capture). */
    public final double cropZoomSameSize;
    /** For LOCK: smoothing of the target's movement, in seconds. */
    public final double targetSigmaSeconds;

    private ElsStabilizeMode(int id, double lookaheadSeconds, double pitch, double yaw, double roll,
                             double cropZoom, double cropZoomSameSize, double targetSigmaSeconds) {
        this.id = id;
        this.lookaheadSeconds = lookaheadSeconds;
        this.sigmaSeconds = new double[]{pitch, yaw, roll};
        this.cropZoom = cropZoom;
        this.cropZoomSameSize = cropZoomSameSize;
        this.targetSigmaSeconds = targetSigmaSeconds;
    }

    /** The settings for a mode (one of the constants above; anything else gives STANDARD). */
    public static ElsStabilizeMode get(int id) {
        switch( id ) {
            case WALK:
                // footsteps bob the camera up and down and rock it (about 2 Hz): smooth pitch and
                // roll strongly; turning (yaw) less, so turns while walking stay crisp
                return new ElsStabilizeMode(WALK, 0.4, 0.17, 0.11, 0.17, 1.2, 1.1, 0.0);
            case PAN:
                // a slow sweep: make the turn itself even (yaw) and keep the horizon still (roll)
                return new ElsStabilizeMode(PAN, 0.4, 0.12, 0.2, 0.2, 1.2, 1.1, 0.0);
            case SUPER_STEADY:
                // as smooth as the margin allows, with a bigger crop for more margin (1.33x of
                // 2560 is still 1925 pixels wide, more than 1080p)
                return new ElsStabilizeMode(SUPER_STEADY, 0.5, 0.2, 0.2, 0.2, 1.33, 1.2, 0.0);
            case LOCK:
                // keep a chosen point (tap the screen while recording) where it is in the picture,
                // following it smoothly if it moves; like Super Steady until a point is chosen
                return new ElsStabilizeMode(LOCK, 0.4, 0.17, 0.17, 0.17, 1.25, 1.15, 0.1);
            case AUTO:
                // the longest lookahead any of its modes needs, and a crop between Standard's
                // and Super Steady's; the smoothing follows the mode chosen
                return new ElsStabilizeMode(AUTO, 0.5, 0.075, 0.075, 0.075, 1.25, 1.15, 0.0);
            default:
                // hand tremor only: natural movement is kept
                return new ElsStabilizeMode(STANDARD, 0.15, 0.075, 0.075, 0.075, 1.2, 1.1, 0.0);
        }
    }

    public static int fromPref(String value) {
        for(int i = 0; i < PREF_VALUES.length; i++) {
            if( PREF_VALUES[i].equals(value) )
                return i;
        }
        return STANDARD;
    }

    public static String toPref(int id) {
        return PREF_VALUES[id >= 0 && id < COUNT ? id : STANDARD];
    }

    public static String name(int id) {
        return NAMES[id >= 0 && id < COUNT ? id : STANDARD];
    }

    public String name() {
        return name(id);
    }
}
