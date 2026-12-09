package net.sourceforge.opencamera.cameracontroller;

import android.content.SharedPreferences;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;
import android.view.Surface;

import net.sourceforge.opencamera.MyDebug;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ELS GPU stage. Sits between the camera and the video recorder:
 *
 *   camera --> (input surface) --> GPU shader --> recorder surface
 *
 * The shader (1) removes sharpening halos and crunchy edges that budget phones add, and
 * (2) applies gentle colour correction (warmth, tint, saturation, vibrance, contrast, tone curve).
 *
 * Stage 1 only does this for the RECORDED video; the live preview is not processed.
 *
 * Stabilization (startStabilization()), when on:
 *
 *   camera frame --> copy into a ring of stored frames (GPU)
 *                --> small grey copy (e.g. 640x360) --> analysis thread: ElsMotionEstimator
 *                                                       finds the camera's rotation
 *   ElsPathSmoother turns the rotations into a steady path, using the next few frames
 *   (lookahead), then the stored frame is drawn through a mesh warp (ElsWarp) with the colour
 *   look applied in the same pass, into the recorder.
 *
 * So the recording runs a few frames (about 0.15 s) behind the camera, with each frame keeping
 * its own timestamp; the last few frames of a clip are not recorded.
 *
 * The camera can write a larger frame than the recorder takes (setInputSize()), e.g. 2560x1440
 * into a 1920x1080 recording: the extra pixels are the margin the stabilization warp will use,
 * and until then the frame is scaled down whole.
 * This class is also where the stabilization warp will be added in a later stage.
 *
 * All OpenGL work happens on one private thread. The constructor blocks until the GPU
 * side is ready, and throws a RuntimeException if anything fails, so the caller can fall
 * back to recording normally.
 */
public class ElsRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "ElsRenderer";

    public static final int MODE_OFF = 0;
    public static final int MODE_NATURAL = 1;
    public static final int MODE_VIVID = 2;
    public static final int MODE_SOFT = 3;
    public static final int MODE_DESHARPEN = 4;
    /** Only de-sharpens when the camera is still sharpening; resolved by CameraController2 to
     *  MODE_OFF or MODE_DESHARPEN before a renderer is made. */
    public static final int MODE_AUTO = 5;
    /** Warm, bright and crisp, after what reviewers describe of the iPhone 13's look: warm with a
     *  slight orange-green lean, rich but not loud colour, lifted shadows, soft highlights, and
     *  sharpening only on texture (ElsSharpen). */
    public static final int MODE_SIGNATURE = 6;

    public static final String PREF_MODE = "preference_els_mode";
    public static final String PREF_MODE_DEFAULT = "auto";
    // user adjustments applied on top of the chosen preset, each stored as a step from "-3" to "3"
    public static final String PREF_WARMTH = "preference_els_warmth";
    public static final String PREF_TINT = "preference_els_tint";
    public static final String PREF_SATURATION = "preference_els_saturation";
    public static final String PREF_TONE = "preference_els_tone";
    // Quality: camera writes a larger frame (e.g. 2560x1440) that is scaled to the recording size;
    // Performance: camera writes the recording size
    public static final String PREF_CAPTURE = "preference_els_capture";
    public static final String CAPTURE_QUALITY = "quality";
    public static final String CAPTURE_PERFORMANCE = "performance";
    public static final String PREF_CAPTURE_DEFAULT = CAPTURE_QUALITY;
    public static final String PREF_HUD = "preference_els_hud";
    /** Phase 9: brightness adjusted to the scene, like the eye (needs stabilization on). */
    public static final String PREF_ADAPTIVE_LIGHT = "preference_els_adaptive_light";
    public static final boolean PREF_ADAPTIVE_LIGHT_DEFAULT = true;
    /** Phase 9: highlights fade to white instead of clipping to flat colour. */
    public static final String PREF_HIGHLIGHTS = "preference_els_highlights";
    public static final boolean PREF_HIGHLIGHTS_DEFAULT = true;
    public static final String PREF_LOCAL_TONE = "preference_els_local_tone";
    public static final boolean PREF_LOCAL_TONE_DEFAULT = true;
    public static final String PREF_SKIN_SKY = "preference_els_skin_sky";
    public static final boolean PREF_SKIN_SKY_DEFAULT = true;
    /** Keep video at its full frame rate in low light (rather than letting it drop to 15 fps). */
    public static final String PREF_STEADY_FPS = "preference_els_steady_fps";
    public static final boolean PREF_STEADY_FPS_DEFAULT = true;
    public static final String PREF_NOISE_REDUCTION = "preference_els_noise_reduction";
    public static final boolean PREF_NOISE_REDUCTION_DEFAULT = true;
    /** Show the colour look on the camera screen in video mode (ElsLookPreview). */
    public static final String PREF_LOOK_PREVIEW = "preference_els_look_preview";
    public static final boolean PREF_LOOK_PREVIEW_DEFAULT = true;
    /** Lean the exposure a little darker in contrasty scenes, to keep highlights (ElsHighlightLean). */
    public static final String PREF_HIGHLIGHT_EXPOSURE = "preference_els_highlight_exposure";
    public static final boolean PREF_HIGHLIGHT_EXPOSURE_DEFAULT = true;
    /** Phase 10: lean the exposure brighter in dark scenes (ElsHighlightLean's night lift). */
    public static final String PREF_NIGHT_LIFT = "preference_els_night_lift";
    public static final boolean PREF_NIGHT_LIFT_DEFAULT = true;
    /** Learned: recordings this many pixels or more are made at 24 fps rather than 30, because
     *  this phone couldn't keep up with ELS at 30 there (only sizes above 1080p). */
    public static final String PREF_24FPS_PIXELS = "els_24fps_pixels";
    /** Learned: capture sizes this many pixels or more were too slow for this phone at the
     *  recording's frame rate (see CameraController2). */
    public static final String PREF_SLOW_CAPTURE_PIXELS = "els_slow_capture_pixels";
    /** Learned: the frame rate this phone managed with ELS at the size in PREF_24FPS_PIXELS. */
    public static final String PREF_SLOW_SIZE_FPS = "els_slow_size_fps";
    /** Recording sizes up to this many pixels (1080p) are never capped at 24 fps. */
    public static final long MAX_PIXELS_AT_30 = 1920L * 1088L;

    /** Whether recordings of this many pixels proved too slow for this phone with ELS at 30 fps
     *  (learned, see PREF_24FPS_PIXELS and PREF_SLOW_CAPTURE_PIXELS). Never for 1080p or less. */
    public static boolean isSlowSize(android.content.SharedPreferences sp, long pixels) {
        if( pixels <= MAX_PIXELS_AT_30 )
            return false;
        // learned from a recording at this size, or from a capture this big being too slow even
        // for a smaller recording (then a recording this big, captured at its own size, is too)
        long limit = Math.min(sp.getLong(PREF_24FPS_PIXELS, Long.MAX_VALUE), sp.getLong(PREF_SLOW_CAPTURE_PIXELS, Long.MAX_VALUE));
        return pixels >= limit;
    }
    public static final String PREF_STABILIZE = "preference_els_stabilize";
    public static final boolean PREF_STABILIZE_DEFAULT = true;
    public static final String PREF_ROLLING_SHUTTER = "preference_els_rolling_shutter";
    public static final boolean PREF_ROLLING_SHUTTER_DEFAULT = true;
    public static final String PREF_HORIZON = "preference_els_horizon";
    public static final boolean PREF_HORIZON_DEFAULT = true;
    // the crops (the margin for corrections) are per mode: see ElsStabilizeMode

    /** Whether frames of this size fit in the memory for stabilization (they don't for 4K). */
    public static boolean canStabilizeSize(int width, int height) {
        return (1L + EXTRA_SLOTS) * 4L * width * height <= frameMemoryBudget;
    }

    /** Sets the memory for stored frames: the user's choice in Settings > Video, or from the
     *  phone's RAM (see ElsFrameMemory). Call before stabilization starts (any thread). */
    public static void configureFrameMemory(android.content.Context context) {
        try {
            long budget = ElsFrameMemory.budget(context);
            if( budget != frameMemoryBudget )
                Log.d(TAG, "frame memory budget " + (budget >> 20) + " MB");
            frameMemoryBudget = budget;
        }
        catch(RuntimeException e) {
            Log.e(TAG, "failed to set the frame memory: " + e);
        }
    }

    // not defined in EGL14: EGL_RECORDABLE_ANDROID tells EGL the surface feeds a video encoder
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    // indices into a parameter array
    private static final int P_DERING = 0, P_SOFTEN = 1, P_SAT = 2, P_VIB = 3, P_CONTRAST = 4, P_WARM = 5, P_TINT = 6, P_TONE = 7, P_SHARPEN = 8;
    private static final int N_PARAMS = 9;

    /** Preset values, indexed by mode. Order: dering, soften, saturation, vibrance, contrast,
     *  warmth (+ is warmer), tint (+ is more magenta, - more green), tone (+ is a gentle S-curve,
     *  - flattens and lifts shadows), texture sharpening (ElsSharpen). These are starting values to
     *  be tuned by eye on the real phone.
     */
    private static final float[][] PRESETS = {
            {0.0f, 0.00f, 1.00f, 0.00f, 1.00f, 0.000f,  0.000f,  0.00f, 0.0f}, // off (pass-through)
            {0.7f, 0.15f, 1.05f, 0.20f, 1.00f, 0.008f,  0.000f,  0.15f, 0.0f}, // natural
            {0.7f, 0.10f, 1.12f, 0.30f, 1.04f, 0.012f,  0.000f,  0.30f, 0.0f}, // vivid
            {0.8f, 0.35f, 1.00f, 0.10f, 1.00f, 0.000f,  0.000f, -0.15f, 0.0f}, // soft
            {1.0f, 0.30f, 1.00f, 0.00f, 1.00f, 0.000f,  0.000f,  0.00f, 0.0f}, // de-sharpen only
            {1.0f, 0.30f, 1.00f, 0.00f, 1.00f, 0.000f,  0.000f,  0.00f, 0.0f}, // (auto: resolved before use)
            // signature: the camera's halos taken out, then only texture sharpened again; warm
            // with a touch of green (orange-green, not orange-magenta); rich but gentle colour;
            // a light S-curve on top of the local tone that lifts shadows
            {0.8f, 0.00f, 1.08f, 0.25f, 1.02f, 0.012f, -0.003f,  0.08f, 0.7f},
    };

    // how far one adjustment step moves each parameter
    private static final float STEP_WARM = 0.006f;
    private static final float STEP_TINT = 0.006f;
    private static final float STEP_SAT = 0.05f;
    private static final float STEP_TONE = 0.10f;
    private static final int MAX_STEPS = 3;

    private static final String VERTEX_SHADER =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTex = (uTexMatrix * aTexCoord).xy;\n" +
            "}\n";

    /** For the stabilization warp: also the next stored frame's coordinates, lined up with this
     *  frame by the camera's rotation, for the temporal noise reduction. */
    private static final String WARP_VERTEX_SHADER =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "attribute vec4 aTexCoord2;\n" +
            "varying vec2 vTex;\n" +
            "varying vec2 vTex2;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTex = (uTexMatrix * aTexCoord).xy;\n" +
            "    vTex2 = (uTexMatrix * aTexCoord2).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "uniform vec2 uTexel;\n" +
            "uniform float uDering;\n" +
            "uniform float uSoften;\n" +
            "uniform float uSat;\n" +
            "uniform float uVib;\n" +
            "uniform float uContrast;\n" +
            "uniform float uWarm;\n" +
            "uniform float uTint;\n" +
            "uniform float uTone;\n" +
            "uniform float uBlack;\n" +
            "uniform float uGamma;\n" +
            "uniform float uLift;\n" +
            "uniform float uHiRoll;\n" +
            "uniform float uSkinSky;\n" +
            "uniform float uSharpen;\n" +
            ElsSharpen.FUNCTION +
            "void main() {\n" +
            "    vec3 c = texture2D(sTex, vTex).rgb;\n" +
            "    float sd = 0.0;\n" +
            "    if (uDering > 0.0 || uSoften > 0.0 || uSharpen > 0.0) {\n" +
            "        vec3 l = texture2D(sTex, vTex - vec2(uTexel.x, 0.0)).rgb;\n" +
            "        vec3 r = texture2D(sTex, vTex + vec2(uTexel.x, 0.0)).rgb;\n" +
            "        vec3 up = texture2D(sTex, vTex - vec2(0.0, uTexel.y)).rgb;\n" +
            "        vec3 dn = texture2D(sTex, vTex + vec2(0.0, uTexel.y)).rgb;\n" +
            "        // halo removal: a sharpened edge overshoots its neighbours, so pull each\n" +
            "        // pixel back into the range of the pixels around it\n" +
            "        vec3 mn = min(min(l, r), min(up, dn));\n" +
            "        vec3 mx = max(max(l, r), max(up, dn));\n" +
            "        c = mix(c, clamp(c, mn, mx), uDering);\n" +
            "        c = mix(c, (l + r + up + dn) * 0.25, uSoften);\n" +
            "        if (uSharpen > 0.0) {\n" +
            "            vec3 w = vec3(0.299, 0.587, 0.114);\n" +
            "            float yl = dot(l, w), yr = dot(r, w), yu = dot(up, w), yd = dot(dn, w);\n" +
            "            sd = uSharpen * elsSharpen(dot(c, w), (yl + yr + yu + yd) * 0.25,\n" +
            "                    min(min(yl, yr), min(yu, yd)), max(max(yl, yr), max(yu, yd)));\n" +
            "        }\n" +
            "    }\n" +
            "    // white balance: warmth moves along blue-amber, tint along green-magenta\n" +
            "    c.r += uWarm;\n" +
            "    c.b -= uWarm;\n" +
            "    c.g -= uTint;\n" +
            "    // Phase 9 adaptive brightness: black point and gamma, eased like the eye adapts\n" +
            "    c = pow(clamp((c - uBlack) / (1.0 - uBlack) * (1.0 + uLift), 0.0, 1.0), vec3(uGamma));\n" +
            ElsSkinSky.SHADER +
            ElsSharpen.APPLY +
            "    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    float chroma = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));\n" +
            "    // vibrance: lift dull colours more than colours that are already strong\n" +
            "    float amount = uSat + uVib * (1.0 - clamp(chroma * 2.0, 0.0, 1.0));\n" +
            "    // skin keeps most of its natural colour; sky gets a little more\n" +
            "    amount = mix(amount, 1.0 + (amount - 1.0) * " + ElsSkinSky.SKIN_KEEP_SAT + ", skin) + " + ElsSkinSky.SKY_SAT + " * sky;\n" +
            "    c = mix(vec3(luma), c, amount);\n" +
            "    float contrast = mix(uContrast, 1.0 + (uContrast - 1.0) * " + ElsSkinSky.SKIN_KEEP_CONTRAST + ", skin);\n" +
            "    c = clamp((c - 0.5) * contrast + 0.5, 0.0, 1.0);\n" +
            "    c *= 1.0 - " + ElsSkinSky.SKY_DEEPEN + " * sky;\n" +
            "    c.r += " + ElsSkinSky.SKIN_WARM_R + " * skin;\n" +
            "    c.b -= " + ElsSkinSky.SKIN_WARM_B + " * skin;\n" +
            "    // tone curve: blend towards a smooth S-curve (uTone > 0) or away from it (uTone < 0),\n" +
            "    // which unlike linear contrast never clips the shadows or highlights\n" +
            "    vec3 s = c * c * (3.0 - 2.0 * c);\n" +
            "    c = mix(c, s, uTone * mix(1.0, " + ElsSkinSky.SKIN_KEEP_TONE + ", skin));\n" +
            "    // Phase 9 highlight roll-off: colours fade towards white as they near clipping,\n" +
            "    // instead of turning into flat cyan or yellow patches\n" +
            "    float peak = max(c.r, max(c.g, c.b));\n" +
            "    float roll = smoothstep(0.80, 1.0, peak) * uHiRoll;\n" +
            "    c = mix(c, vec3(peak), roll * 0.6);\n" +
            "    // dither before the 8-bit output, so smooth skies and walls don't band\n" +
            "    vec2 fc = gl_FragCoord.xy;\n" +
            "    float n = fract(sin(dot(fc, vec2(12.9898, 78.233))) * 43758.5453)\n" +
            "            + fract(sin(dot(fc, vec2(39.3468, 11.1351))) * 24634.6345) - 1.0;\n" +
            "    c += n / 255.0;\n" +
            "    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);\n" +
            "}\n";

    /** Phase 9 local brightness (see ElsLocalTone): a gain from the brightness grid, looked up
     *  by position and by the pixel's own brightness. The grid is 8 levels side by side, each
     *  16x9; the lookup stays half a texel inside each level so levels don't bleed together.
     */
    private static final String LOCAL_TONE_UNIFORMS =
            "uniform sampler2D sGrid;\n" +
            "uniform float uLocal;\n";
    private static final String LOCAL_TONE =
            "    // Phase 9 local brightness: lift shadowed areas, hold bright ones\n" +
            "    if (uLocal > 0.0) {\n" +
            "        float zf = clamp(dot(c, vec3(0.299, 0.587, 0.114)), 0.0, 1.0) * 7.0;\n" +
            "        float z0 = min(floor(zf), 6.0);\n" +
            "        float gx = clamp(vTex.x * 16.0, 0.5, 15.5);\n" +
            "        float gy = clamp(vTex.y * 9.0, 0.5, 8.5) / 9.0;\n" +
            "        float g0 = texture2D(sGrid, vec2((z0 * 16.0 + gx) / 128.0, gy)).r;\n" +
            "        float g1 = texture2D(sGrid, vec2((z0 * 16.0 + 16.0 + gx) / 128.0, gy)).r;\n" +
            "        c *= mix(1.0, mix(g0, g1, zf - z0) * " + ElsLocalTone.GAIN_SCALE + ", uLocal);\n" +
            "    }\n";

    /** Phase 9 temporal noise reduction (see ElsTemporalNr): the next stored frame. */
    private static final String TNR_UNIFORMS_2D =
            "varying vec2 vTex2;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform float uTnr;\n" +
            "vec3 nextColour() {\n" +
            "    return texture2D(sNext, vTex2).rgb;\n" +
            "}\n";
    private static final String TNR_UNIFORMS_YCC =
            "varying vec2 vTex2;\n" +
            "uniform sampler2D sNext;\n" +
            "uniform sampler2D sNextChroma;\n" +
            "uniform float uTnr;\n" +
            "vec3 nextColour() {\n" +
            "    float ny = texture2D(sNext, vTex2).r;\n" +
            "    vec2 ncc = texture2D(sNextChroma, vTex2).rg - 0.5;\n" +
            "    return vec3(ny + 1.402 * ncc.y, ny - 0.344136 * ncc.x - 0.714136 * ncc.y, ny + 1.772 * ncc.x);\n" +
            "}\n";

    /** The colour look for stored frames (a normal 2D texture), used with the stabilization warp. */
    private static final String FRAGMENT_SHADER_2D = FRAGMENT_SHADER
            .replace("#extension GL_OES_EGL_image_external : require\n", "")
            .replace("samplerExternalOES", "sampler2D")
            .replace("uniform float uHiRoll;\n", "uniform float uHiRoll;\n" + LOCAL_TONE_UNIFORMS + TNR_UNIFORMS_2D)
            .replace("    // white balance", ElsTemporalNr.SHADER + LOCAL_TONE + "    // white balance");

    /** The colour look for compactly stored frames (OpenGL ES 3): luma in sTex at full size,
     *  CbCr in sChroma at half size (full range BT.601). Halo removal and softening work on the
     *  luma, which is where sharpening halos are; then the same look as FRAGMENT_SHADER.
     */
    private static final String FRAGMENT_SHADER_YCC =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform sampler2D sTex;\n" +
            "uniform sampler2D sChroma;\n" +
            "uniform vec2 uTexel;\n" +
            "uniform float uDering;\n" +
            "uniform float uSoften;\n" +
            "uniform float uSat;\n" +
            "uniform float uVib;\n" +
            "uniform float uContrast;\n" +
            "uniform float uWarm;\n" +
            "uniform float uTint;\n" +
            "uniform float uTone;\n" +
            "uniform float uBlack;\n" +
            "uniform float uGamma;\n" +
            "uniform float uLift;\n" +
            "uniform float uHiRoll;\n" +
            "uniform float uSkinSky;\n" +
            "uniform float uSharpen;\n" +
            ElsSharpen.FUNCTION +
            LOCAL_TONE_UNIFORMS +
            TNR_UNIFORMS_YCC +
            "void main() {\n" +
            "    float y = texture2D(sTex, vTex).r;\n" +
            "    float sd = 0.0;\n" +
            "    if (uDering > 0.0 || uSoften > 0.0 || uSharpen > 0.0) {\n" +
            "        float l = texture2D(sTex, vTex - vec2(uTexel.x, 0.0)).r;\n" +
            "        float r = texture2D(sTex, vTex + vec2(uTexel.x, 0.0)).r;\n" +
            "        float up = texture2D(sTex, vTex - vec2(0.0, uTexel.y)).r;\n" +
            "        float dn = texture2D(sTex, vTex + vec2(0.0, uTexel.y)).r;\n" +
            "        float mn = min(min(l, r), min(up, dn));\n" +
            "        float mx = max(max(l, r), max(up, dn));\n" +
            "        y = mix(y, clamp(y, mn, mx), uDering);\n" +
            "        y = mix(y, (l + r + up + dn) * 0.25, uSoften);\n" +
            "        if (uSharpen > 0.0)\n" +
            "            sd = uSharpen * elsSharpen(y, (l + r + up + dn) * 0.25, mn, mx);\n" +
            "    }\n" +
            "    vec2 cc = texture2D(sChroma, vTex).rg - 0.5;\n" +
            "    vec3 c = vec3(y + 1.402 * cc.y, y - 0.344136 * cc.x - 0.714136 * cc.y, y + 1.772 * cc.x);\n" +
            ElsTemporalNr.SHADER +
            LOCAL_TONE +
            FRAGMENT_SHADER.substring(FRAGMENT_SHADER.indexOf("    // white balance"));

    /** Stores a camera frame's luma (OpenGL ES 3 compact storage, an R8 target). */
    private static final String COPY_LUMA_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "void main() {\n" +
            "    gl_FragColor = vec4(dot(texture2D(sTex, vTex).rgb, vec3(0.299, 0.587, 0.114)), 0.0, 0.0, 1.0);\n" +
            "}\n";

    /** Stores a camera frame's CbCr at half size (an RG8 target). Each output pixel's centre
     *  falls between four camera pixels, so the bilinear tap averages them.
     */
    private static final String COPY_CHROMA_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "void main() {\n" +
            "    vec3 c = texture2D(sTex, vTex).rgb;\n" +
            "    float y = dot(c, vec3(0.299, 0.587, 0.114));\n" +
            "    gl_FragColor = vec4((c.b - y) * 0.564334 + 0.5, (c.r - y) * 0.713267 + 0.5, 0.0, 1.0);\n" +
            "}\n";

    /** Copies a camera frame into a stored frame, unchanged. Needs high precision: medium
     *  precision texture coordinates are off by over half a pixel across a 2560 pixel frame.
     */
    private static final String COPY_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "void main() {\n" +
            "    gl_FragColor = vec4(texture2D(sTex, vTex).rgb, 1.0);\n" +
            "}\n";

    /** Makes the small grey copy for motion analysis. Each output pixel holds four neighbouring
     *  grey values (in r, g, b, a), so reading it back is a quarter of the size. Each grey value
     *  averages four bilinear taps, i.e. about a 4x4 block of camera pixels, so the small copy
     *  doesn't alias.
     */
    private static final String ANALYSIS_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "uniform mat4 uFrameMatrix;\n" + // stored-frame coordinates to camera texture coordinates
            "uniform vec2 uSize;\n" + // analysis size in grey pixels
            "uniform vec2 uTap;\n" + // a quarter of a grey pixel, in texture units
            "float grey(vec2 p) {\n" +
            "    vec3 c = texture2D(sTex, (uFrameMatrix * vec4(p + vec2(-uTap.x, -uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2( uTap.x, -uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2(-uTap.x,  uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2( uTap.x,  uTap.y), 0.0, 1.0)).xy).rgb;\n" +
            "    return dot(c, vec3(0.299, 0.587, 0.114)) * 0.25;\n" +
            "}\n" +
            "void main() {\n" +
            "    float x = floor(gl_FragCoord.x) * 4.0;\n" +
            "    float y = gl_FragCoord.y / uSize.y;\n" +
            "    gl_FragColor = vec4(grey(vec2((x + 0.5) / uSize.x, y)), grey(vec2((x + 1.5) / uSize.x, y)),\n" +
            "                        grey(vec2((x + 2.5) / uSize.x, y)), grey(vec2((x + 3.5) / uSize.x, y)));\n" +
            "}\n";

    private static final float[] IDENTITY_MATRIX = {
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f};

    // stabilization settings
    private static final int ANALYSIS_WIDTH = 640; // must be a multiple of 4
    // GPU memory for stored frames: 7 RGBA frames at 2560x1440 (OpenGL ES 2), or 18 compact ones
    // (OpenGL ES 3: luma plus half-size colour, 1.5 bytes a pixel), enough for a 0.5 s lookahead
    private static final long FRAME_MEMORY_BUDGET = 104L * 1024L * 1024L; // phones under 6 GB
    private static volatile long frameMemoryBudget = FRAME_MEMORY_BUDGET;
    /** Stored frames beyond the lookahead: the frame arriving, the frame whose grey copy is on its
     *  way back from the GPU, and the frame being analysed.
     */
    private static final int EXTRA_SLOTS = 3; // the fewest stored frames beyond the lookahead
    /** Stored frames wanted beyond the lookahead, for the frames still on their way through the
     *  analysis: the one just stored, one waiting for its grey copy to be read back, one or two
     *  being analysed, one more when only every other frame is analysed, and a couple for the
     *  analysis thread being held up for a moment. With too few, frames get recorded before their
     *  motion is known ("late"): at 1440p on a Redmi 12C, 3 left half the frames late. */
    private static final int TRANSIT_SLOTS = ElsFrameMemory.TRANSIT_SLOTS;
    /** When memory is short, the lookahead is shortened to keep at least this many. */
    private static final int MIN_TRANSIT_SLOTS = 5;
    /** One frame analysed at a time: a frame waiting behind another would only arrive later, and
     *  the newest frame is the one worth analysing.
     */
    private static final int MAX_PENDING_ANALYSES = 1;
    private static final int READBACK_BUFFERS = 3; // OpenGL ES 3 pixel buffers for the grey copies

    private static final float[] POSITIONS = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
    private static final float[] TEXCOORDS = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};
    /** What SurfaceTexture.getTransformMatrix() returns for a buffer with no transform: only the
     *  vertical flip between buffer rows and GL texture coordinates. Camera2 tags preview-type
     *  outputs with a rotation for the sensor orientation, but the video encoder ignores that tag
     *  (the recorder's orientation hint rotates the video on playback instead). To record what the
     *  encoder would have got from the camera, we ignore it too and use this matrix.
     */
    private static final float[] ENCODER_TEX_MATRIX = {
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f};

    private final Surface outputSurface;
    private final float[] params;

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean released = false;

    // GL-thread state
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    // frame rate guard: lightens the work if the phone can't keep up with the camera
    private final ElsFrameRateGuard rateGuard = new ElsFrameRateGuard();
    private long cameraFrames = 0; // GL thread
    private volatile int guardLevel = ElsFrameRateGuard.LEVEL_NORMAL;
    /** Whether guardLevel is known to be needed, not just the slow start (see
     *  ElsFrameRateGuard.neededLowerLevel). */
    private volatile boolean guardNeeded = false;

    // Phase 9: light
    private final ElsToneAdapter tone = new ElsToneAdapter();
    private volatile boolean adaptiveLight = false;
    private volatile boolean highlightRollOff = false;
    private volatile float toneGamma = 1.0f;
    private volatile float toneLift = 0.0f;
    private int wpBlackLoc, wpGammaLoc, wpLiftLoc, wpHiRollLoc;
    private final ElsLocalTone localTone = new ElsLocalTone();
    private volatile boolean localToneOn = false;
    private int gridTexture = 0;
    private byte[] uploadedGrid = null; // GL thread
    private int wpGridLoc, wpLocalLoc;
    private volatile boolean skinSky = false;
    // temporal noise reduction
    private volatile boolean noiseReduction = false;
    private float[] meshTexCoords2;
    private java.nio.FloatBuffer meshTexCoordBuffer2;
    private int wpTexCoord2Loc = -1, wpNextLoc, wpNextChromaLoc, wpTnrLoc;
    private volatile boolean tnrActive = false; // for the diagnostics
    private int uSkinSkyLoc, wpSkinSkyLoc;

    private int program = 0;
    private int oesTexture = 0;
    private int aPositionLoc, aTexCoordLoc;
    private int uTexMatrixLoc, uTexLoc, uTexelLoc, uDeringLoc, uSoftenLoc, uSharpenLoc, uSatLoc, uVibLoc, uContrastLoc, uWarmLoc, uTintLoc, uToneLoc, uBlackLoc, uGammaLoc, uLiftLoc, uHiRollLoc;
    private FloatBuffer positionBuffer;
    private FloatBuffer texCoordBuffer;
    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;
    private int width, height; // output (recorder) size
    private volatile int inputWidth, inputHeight; // size the camera writes; same as the output unless setInputSize() is called
    private final ElsFrameMeter meter = new ElsFrameMeter();
    private final float[] texMatrix = new float[16];
    private boolean texMatrixLogged = false;
    private long lastTimestamp = Long.MIN_VALUE;
    private boolean clockChecked = false;
    private long timestampOffset = 0;
    private long frameCount = 0;
    private long lastLogTime = 0;

    // ---- stabilization (GL-thread state unless noted) ----
    private boolean stabilize = false;
    private ElsWarp warp;
    private ElsPathSmoother smoother;
    private int copyProgram = 0, analysisProgram = 0, warpProgram = 0;
    private int chromaProgram = 0; // compact storage only
    private int chromaPositionLoc, chromaTexCoordLoc, chromaTexMatrixLoc, chromaTexLoc;
    private int wpChromaLoc = -1;
    private boolean compact = false; // frames stored as luma + half-size CbCr (OpenGL ES 3)
    private int[] ringChromaTextures, ringChromaFramebuffers; // compact storage only
    private ElsStabilizeMode stabilizeMode = ElsStabilizeMode.get(ElsStabilizeMode.STANDARD);
    private double targetSigmaFrames = 3.0;
    private volatile double cropZoomUsed = 0.0;
    // Auto mode (GL thread), or null
    private ElsAutoMode autoMode;
    private int autoApplied = ElsStabilizeMode.STANDARD;
    private volatile int autoChosen = -1; // for the HUD, -1 if not Auto
    private double sigmaCapFrames = 2.0, frameRateUsed = 30.0;
    // keeping the work within what the phone can sustain
    private final ElsLoadGovernor governor = new ElsLoadGovernor();
    private volatile int loadLevel = ElsLoadGovernor.LEVEL_FULL;
    private boolean analyseEveryOther = false; // GL thread
    // lock on a point
    private int nextTargetId = 0; // GL thread
    private volatile int activeTargetId = -1;
    private volatile int targetStatus = ElsMotionEstimator.TARGET_NONE;
    private volatile float targetU = Float.NaN, targetV = Float.NaN;
    private int copyPositionLoc, copyTexCoordLoc, copyTexMatrixLoc, copyTexLoc;
    private int anPositionLoc, anTexCoordLoc, anTexMatrixLoc, anTexLoc, anFrameMatrixLoc, anSizeLoc, anTapLoc;
    private int wpPositionLoc, wpTexCoordLoc, wpTexMatrixLoc, wpTexLoc, wpTexelLoc, wpDeringLoc, wpSoftenLoc, wpSharpenLoc, wpSatLoc, wpVibLoc,
            wpContrastLoc, wpWarmLoc, wpTintLoc, wpToneLoc;
    private int[] ringTextures, ringFramebuffers;
    private int[] ringFrame; // frame index stored in each slot, or -1 if free
    private long[] ringTimestamp;
    private int analysisWidth, analysisHeight;
    private int analysisTexture = 0, analysisFramebuffer = 0;
    private ByteBuffer analysisPixels; // OpenGL ES 2 only
    /** With OpenGL ES 3 the grey copies come back through pixel buffers: the GPU fills one while
     *  the GL thread carries on, and a fence says when it's done. Reading the pixels straight
     *  back (OpenGL ES 2) makes the GL thread wait for the GPU to finish everything queued.
     */
    private boolean gles3 = false;
    private int[] readbackBuffers; // null unless OpenGL ES 3
    private long[] readbackFences; // 0 once signalled
    private int[] readbackFrame; // frame index in each buffer, or -1 if free
    private int lastPostedIndex = -1; // last frame sent for analysis
    private FloatBuffer meshPositionBuffer, meshTexCoordBuffer;
    private ShortBuffer meshIndexBuffer;
    private float[] meshTexCoords;
    private int meshIndexCount;
    private int nextFrameIndex = 0; // index the next camera frame gets
    private int nextOutputIndex = 0; // index of the next frame to record
    private long glBusyNs = 0; // GL work since the last recorded frame
    // analysis thread
    private HandlerThread analysisThread;
    private Handler analysisHandler;
    private ElsMotionEstimator estimator; // only used on the analysis thread
    private int lastAnalysedIndex = -1; // only used on the analysis thread
    private final AtomicInteger pendingAnalyses = new AtomicInteger(0);
    /** Analysis results on their way to the GL thread, which picks them up when a posted message
     *  says one is ready, or when it needs them before going on (it never waits for them).
     */
    private final java.util.concurrent.LinkedBlockingQueue<Motion> motions = new java.util.concurrent.LinkedBlockingQueue<>();
    private boolean outputStopped = false; // after flush(): the recorder is stopping, draw nothing more

    private static class Motion {
        final int from, to;
        final ElsMotionEstimator.Result result;

        Motion(int from, int to, ElsMotionEstimator.Result result) {
            this.from = from;
            this.to = to;
            this.result = result;
        }
    }
    private final ArrayBlockingQueue<byte[]> lumaPool = new ArrayBlockingQueue<>(MAX_PENDING_ANALYSES + 1);
    // status for the HUD (written on the GL or analysis thread, read on the UI thread)
    private volatile boolean stabilizing = false;
    private volatile int trackingStatus = ElsMotionEstimator.STATUS_NONE;
    private volatile int trackingPoints = 0;
    private volatile float analysisMs = -1.0f;
    private volatile float correctionFraction = 1.0f;
    private volatile int lookaheadFrames = 0;
    private volatile long lateFrames = 0; // recorded before their lookahead was complete
    private volatile float readoutMs = -1.0f; // readout time used, -1 if no rolling-shutter correction, 0 if guessed
    private volatile float horizonDeg = Float.NaN; // roll added by the horizon lock, NaN if off
    // rolling shutter and horizon lock
    /** The readout time to assume when the camera doesn't report it, as a fraction of the
     *  frame interval: on the low side (correcting too little is better than too much).
     */
    private static final double DEFAULT_READOUT_FRACTION = 0.5;
    private static final double GRAVITY_AVERAGING_SECONDS = 1.5; // per stage, see ElsPathSmoother
    private volatile long readoutSkewNs = 0; // from the camera, 0 if not known
    private boolean rollingShutter = false;
    private ElsGravity gravity; // null if no horizon lock
    private final double[] gravityCamera = new double[3];
    private long nominalIntervalNs = 33333333L;
    private long lastOutputTimestamp = 0;

    /** Converts the value stored in the preference to a mode. */
    /** The colour looks (Signature, Natural, Vivid, Soft) and the light and colour engine
     *  (adaptive light, soft highlights, local tone, skin and sky, noise reduction, exposure lean,
     *  night lift, look preview). Off for now (Dec 2026): the user wants to test plain video with
     *  only the de-sharpen, at 1440p. The code stays; set true to bring them back. */
    public static final boolean COLOUR_LOOKS = false;

    public static int modeFromPref(String value) {
        if( !COLOUR_LOOKS && ("natural".equals(value) || "vivid".equals(value) || "soft".equals(value) || "signature".equals(value)) )
            return MODE_DESHARPEN; // a look chosen before: keep its de-sharpening only
        if( "natural".equals(value) )
            return MODE_NATURAL;
        else if( "vivid".equals(value) )
            return MODE_VIVID;
        else if( "soft".equals(value) )
            return MODE_SOFT;
        else if( "desharpen".equals(value) )
            return MODE_DESHARPEN;
        else if( "auto".equals(value) )
            return MODE_AUTO;
        else if( "signature".equals(value) )
            return MODE_SIGNATURE;
        return MODE_OFF;
    }

    /** Returns the shader parameters for mode (which must not be MODE_AUTO), with the user's
     *  warmth, tint, saturation and tone adjustments added to the colour looks. MODE_OFF and
     *  MODE_DESHARPEN (and so AUTO) promise no colour change, so they ignore the adjustments.
     */
    public static float[] readParams(SharedPreferences prefs, int mode) {
        if( mode < 0 || mode >= PRESETS.length )
            mode = MODE_OFF;
        float[] params = PRESETS[mode].clone();
        if( mode != MODE_OFF && mode != MODE_DESHARPEN && mode != MODE_AUTO ) {
            params[P_WARM] += STEP_WARM * readStep(prefs, PREF_WARMTH);
            params[P_TINT] += STEP_TINT * readStep(prefs, PREF_TINT);
            params[P_SAT] = Math.max(0.0f, params[P_SAT] + STEP_SAT * readStep(prefs, PREF_SATURATION));
            params[P_TONE] += STEP_TONE * readStep(prefs, PREF_TONE);
        }
        return params;
    }

    /** The colour matrix that previews the chosen look on the camera screen (see ElsLookPreview),
     *  or null if the look doesn't change colours. */
    public static float[] lookPreviewMatrix(SharedPreferences prefs) {
        int mode = modeFromPref(prefs.getString(PREF_MODE, PREF_MODE_DEFAULT));
        // Auto resolves to de-sharpen or off: neither changes colours
        if( mode == MODE_AUTO || mode == MODE_OFF || mode == MODE_DESHARPEN )
            return null;
        float[] p = readParams(prefs, mode);
        return ElsLookPreview.matrix(p[P_SAT], p[P_VIB], p[P_CONTRAST], p[P_WARM], p[P_TINT], p[P_TONE]);
    }

    private static int readStep(SharedPreferences prefs, String key) {
        try {
            int step = Integer.parseInt(prefs.getString(key, "0"));
            return Math.max(-MAX_STEPS, Math.min(MAX_STEPS, step));
        }
        catch(NumberFormatException e) {
            Log.e(TAG, "bad value for " + key);
            return 0;
        }
    }

    public static String modeName(int mode) {
        switch( mode ) {
            case MODE_NATURAL:
                return "Natural";
            case MODE_VIVID:
                return "Vivid";
            case MODE_SOFT:
                return "Soft";
            case MODE_DESHARPEN:
                return "De-sharpen only";
            case MODE_AUTO:
                return "Auto";
            case MODE_SIGNATURE:
                return "Signature";
            default:
                return "Off";
        }
    }

    /**
     * @param outputSurface The recorder's input surface. Processed frames are drawn into it.
     * @param params        Shader parameters, from readParams().
     * @throws RuntimeException if the GPU side could not be set up.
     */
    public ElsRenderer(Surface outputSurface, float[] params) {
        this.outputSurface = outputSurface;
        if( params == null || params.length != N_PARAMS )
            throw new IllegalArgumentException("expected " + N_PARAMS + " parameters");
        this.params = params.clone();

        thread = new HandlerThread("ElsRenderer", Process.THREAD_PRIORITY_DISPLAY);
        thread.start();
        handler = new Handler(thread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] error = new Throwable[1];
        handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initGl();
                }
                catch(Throwable t) {
                    error[0] = t;
                }
                latch.countDown();
            }
        });
        boolean finished = false;
        try {
            finished = latch.await(5, TimeUnit.SECONDS);
        }
        catch(InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if( !finished || error[0] != null ) {
            release();
            throw new RuntimeException("ElsRenderer setup failed", error[0]);
        }
    }

    /** The surface the camera should write to. */
    public Surface getInputSurface() {
        return inputSurface;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getInputWidth() {
        return inputWidth;
    }

    public int getInputHeight() {
        return inputHeight;
    }

    /** Frame rate, dropped frames and time per frame of what has been recorded so far. */
    public ElsFrameMeter getMeter() {
        return meter;
    }

    /** Sets the size of the frames the camera should write. Must be called before the camera
     *  session using getInputSurface() is created, as the camera picks its stream size from it.
     *  The frame is scaled to the output size, so the aspect ratios should match.
     * @throws RuntimeException if the GL thread didn't respond.
     */
    public void setInputSize(final int newWidth, final int newHeight) {
        final CountDownLatch latch = new CountDownLatch(1);
        // if we give up waiting, the change must not happen later, after the camera has been set up
        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        boolean posted = handler.post(new Runnable() {
            @Override
            public void run() {
                if( !cancelled.get() && surfaceTexture != null ) {
                    surfaceTexture.setDefaultBufferSize(newWidth, newHeight);
                    inputWidth = newWidth;
                    inputHeight = newHeight;
                }
                latch.countDown();
            }
        });
        boolean finished = false;
        if( posted ) {
            try {
                finished = latch.await(3, TimeUnit.SECONDS);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if( !finished )
            cancelled.set(true);
        if( !finished || inputWidth != newWidth || inputHeight != newHeight )
            throw new RuntimeException("failed to set input size " + newWidth + " x " + newHeight);
    }

    /**
     * Turns on stabilization. Call after setInputSize() (if used) and before the camera session
     * using getInputSurface() starts. If it fails, frames are processed without stabilization.
     * @param focalNorm  The lens focal length divided by the image width.
     * @param cropZoom   How much smaller the recorded view is than the camera frame (the margin
     *                   for corrections), e.g. 1.2.
     * @param frameRate  Expected frames per second, to size the lookahead.
     * @param rollingShutter Whether to correct the rolling shutter's wobble (see
     *                   setReadoutSkew()).
     * @param gravity    For the horizon lock: an accelerometer reader already started, or null
     *                   for no horizon lock. The renderer stops it when stabilization ends (or
     *                   fails to start).
     * @param mode       How strongly to smooth, and how far ahead to look (ElsStabilizeMode);
     *                   the crop for it is cropZoom.
     * @return Whether stabilization is on.
     */
    public boolean startStabilization(final double focalNorm, final double cropZoom, final int frameRate,
                                      final boolean rollingShutter, final ElsGravity gravity, final ElsStabilizeMode mode) {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] started = new boolean[1];
        // if we give up waiting, it must not start later: the caller has been told it's off
        final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
        boolean posted = handler.post(new Runnable() {
            @Override
            public void run() {
                if( cancelled.get() ) {
                    latch.countDown();
                    return;
                }
                try {
                    initStabilizationGl(focalNorm, cropZoom, frameRate, rollingShutter, gravity, mode);
                    started[0] = true;
                }
                catch(Throwable t) {
                    Log.e(TAG, "failed to start stabilization: " + t);
                    try {
                        teardownStabilizationGl();
                    }
                    catch(Throwable t2) {
                        Log.e(TAG, "failed to clean up stabilization: " + t2);
                    }
                }
                latch.countDown();
            }
        });
        boolean finished = false;
        if( posted ) {
            try {
                finished = latch.await(3, TimeUnit.SECONDS);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if( !finished )
            cancelled.set(true);
        if( !(finished && started[0]) && gravity != null )
            gravity.stop();
        return finished && started[0];
    }

    /** The sensor's readout time (first row to last), from the camera's capture results
     *  (SENSOR_ROLLING_SHUTTER_SKEW), for the rolling-shutter correction. Any thread.
     */
    public void setReadoutSkew(long nanoseconds) {
        readoutSkewNs = nanoseconds;
    }

    /**
     * Records the frames still held back for the lookahead (with the lookahead that is known),
     * and stops recording any more. Call just before the recorder is stopped, or the last
     * fraction of a second of video is lost. Blocks for up to half a second.
     */
    public void flush() {
        if( released )
            return;
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    flushGl();
                }
                catch(RuntimeException e) {
                    Log.e(TAG, "flush failed: " + e);
                }
                latch.countDown();
            }
        });
        if( posted ) {
            try {
                latch.await(500, TimeUnit.MILLISECONDS);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Lock on a point: keeps the scene point at (u, v) where it is in the recording, following
     * it if it moves. Any thread; while stabilizing.
     * @param u From 0 (left) to 1 (right) across the camera's frame, as the camera writes it (not
     *          rotated for the display or mirrored).
     * @param v From 0 (top) to 1 (bottom).
     */
    public void lockTarget(final double u, final double v) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if( released || !stabilize || estimator == null )
                    return;
                int id = nextTargetId++;
                activeTargetId = id;
                targetStatus = ElsMotionEstimator.TARGET_TRACKED;
                targetU = (float)u;
                targetV = (float)v;
                estimator.setTarget(id, u * analysisWidth - 0.5, v * analysisHeight - 0.5);
                Log.d(TAG, "lock on point " + id + " at " + u + ", " + v);
            }
        });
    }

    /** Stops locking on a point. Any thread. */
    public void clearTarget() {
        // on the GL thread, so it stays in order with lockTarget()
        handler.post(new Runnable() {
            @Override
            public void run() {
                activeTargetId = -1;
                targetStatus = ElsMotionEstimator.TARGET_NONE;
                targetU = Float.NaN;
                targetV = Float.NaN;
                if( released || !stabilize || estimator == null )
                    return;
                estimator.clearTarget();
                smoother.clearTarget();
            }
        });
    }

    /** One of ElsMotionEstimator's TARGET_ values for the locked point (TARGET_NONE if none). */
    public int getTargetStatus() {
        return targetStatus;
    }

    /** Where the locked point was last seen in the camera's frame (see lockTarget()), or NaN. */
    public float getTargetU() {
        return targetU;
    }

    public float getTargetV() {
        return targetV;
    }

    /** On the GL thread, after each frame taken from the camera. */
    private void checkFrameRate(long processedFrames) {
        long now = System.nanoTime();
        int level = rateGuard.update(cameraFrames, processedFrames, now / 1.0e9);
        boolean needed = rateGuard.neededLowerLevel();
        if( level != guardLevel || needed != guardNeeded ) {
            if( level != guardLevel ) {
                Log.d(TAG, "frame rate guard: level " + guardLevel + " -> " + level + " (camera frames " + cameraFrames + ", processed " + processedFrames + ")");
                net.sourceforge.opencamera.ElsDiagnostics.event("frame rate guard: level " + guardLevel + " -> " + level
                        + (level < guardLevel ? " (the start is over)" : ""));
            }
            if( needed && !guardNeeded )
                net.sourceforge.opencamera.ElsDiagnostics.event("frame rate guard: level " + level + " is needed");
            guardLevel = level;
            guardNeeded = needed;
            Runnable listener = guardListener;
            if( listener != null )
                listener.run();
        }
        diagnostics(now);
    }

    // diagnostics: one line a second while recording, and a summary at the end (GL thread)
    private long diagLastNs = 0, diagLastCamera = 0, diagSamples = 0;
    private double diagFpsSum = 0, diagFirstFps = 0, diagCameraFpsSum = 0, diagFirstCameraFps = 0;
    private float diagMinFps = Float.MAX_VALUE, diagMinCameraFps = Float.MAX_VALUE, diagMaxGpuMs = 0, diagMaxAnalysisMs = 0;
    private int diagMaxLoad = 0;

    private void diagnostics(long now) {
        if( diagLastNs == 0 ) {
            diagLastNs = now;
            diagLastCamera = cameraFrames;
            return;
        }
        double dt = (now - diagLastNs) / 1.0e9;
        if( dt < 1.0 )
            return;
        float camera_fps = (float)((cameraFrames - diagLastCamera) / dt);
        diagLastNs = now;
        diagLastCamera = cameraFrames;
        float fps = meter.getFps();
        float gpu = meter.getProcessMs();
        float analysis = stabilizing ? getAnalysisMs() : -1.0f;
        diagSamples++;
        if( diagSamples == 1 ) {
            diagFirstFps = fps;
            diagFirstCameraFps = camera_fps;
        }
        diagFpsSum += fps;
        diagCameraFpsSum += camera_fps;
        diagMinFps = Math.min(diagMinFps, fps);
        diagMinCameraFps = Math.min(diagMinCameraFps, camera_fps);
        diagMaxGpuMs = Math.max(diagMaxGpuMs, gpu);
        diagMaxAnalysisMs = Math.max(diagMaxAnalysisMs, analysis);
        diagMaxLoad = Math.max(diagMaxLoad, loadLevel);
        float swap = diagSwapMaxNs / 1.0e6f;
        diagSwapMaxNs = 0;
        diagSwapMaxMs = Math.max(diagSwapMaxMs, swap);
        net.sourceforge.opencamera.ElsDiagnostics.sample(String.format(java.util.Locale.US,
                "%.1f, %.1f, %d, %d, %.1f, %.1f, %s, %.2f, %d, %d, %d, %.2f, %s, %.1f",
                fps, camera_fps, meter.getDroppedFrames(), lateFrames, gpu, analysis,
                stabilizing ? ElsMotionEstimator.statusName(getTrackingStatus()) : "-",
                stabilizing ? getCorrectionFraction() : 1.0f, loadLevel, guardLevel, getThermalStatus(), toneGamma, tnrActive ? "yes" : "no", swap));
        if( !diagTooBigReported && diagSamples >= 8 && recordingSizeTooBig() ) {
            // save it now: big recordings on low-memory phones may not reach the end
            diagTooBigReported = true;
            Runnable listener = guardListener;
            if( listener != null )
                listener.run();
        }
    }

    private long diagSwapMaxNs = 0; // the longest wait for the encoder in this second
    private float diagSwapMaxMs = 0;

    /** Hands the frame to the video encoder. This waits if the encoder is still busy with
     *  earlier frames, so how long it takes shows whether the encoder keeps up. */
    private void swapToEncoder(long presentationNs) {
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, presentationNs);
        long t0 = System.nanoTime();
        EGL14.eglSwapBuffers(display, eglSurface);
        diagSwapMaxNs = Math.max(diagSwapMaxNs, System.nanoTime() - t0);
    }

    /** True if, even with the lightest work, this recording stayed well below its frame rate,
     *  and the capture was already no bigger than the recording: the phone can't do ELS at
     *  this recording size, and a smaller one would be smooth. */
    public boolean recordingSizeTooBig() {
        // the first second (starting up) doesn't count
        if( diagSamples < 6 || guardLevel < ElsFrameRateGuard.LEVEL_LIGHTEST || !guardNeeded )
            return false;
        if( inputWidth * (long)inputHeight > width * (long)height )
            return false; // captureTooSlow() handles this
        double target = 1.0e9 / nominalIntervalNs;
        if( (diagCameraFpsSum - diagFirstCameraFps) / (diagSamples - 1) < 0.85 * target )
            return false; // the camera itself was slow (low light, Android short of memory): not ELS
        return getSteadyFps() < 0.85 * target;
    }

    /** The average output frame rate after the first second (0 if not measured). */
    public float getSteadyFps() {
        return diagSamples < 2 ? 0.0f : (float)((diagFpsSum - diagFirstFps) / (diagSamples - 1));
    }

    /** True if this recording was long enough to tell and, after the first second, nearly kept
     *  its frame rate. */
    public boolean recordingKeptUp() {
        if( diagSamples < 10 )
            return false;
        float steady = getSteadyFps();
        float camera = (float)((diagCameraFpsSum - diagFirstCameraFps) / (diagSamples - 1));
        // its frame rate, or whatever the camera gave it (a slow camera isn't ELS being slow)
        return steady >= 0.88 * (1.0e9 / nominalIntervalNs) || steady >= 0.95f * camera;
    }

    /** The video sharpness slider on the camera screen: 0 (softest) to SHARPNESS_MAX (the
     *  phone's own strongest sharpening). */
    public static final String PREF_SHARPNESS = "preference_els_sharpness";
    public static final int SHARPNESS_MAX = 10;
    /** Natural: no sharpening and no softening, like the photos. */
    public static final int SHARPNESS_DEFAULT = 2;

    public static int sharpnessFromPrefs(android.content.SharedPreferences sp) {
        try {
            return Math.max(0, Math.min(SHARPNESS_MAX, sp.getInt(PREF_SHARPNESS, SHARPNESS_DEFAULT)));
        }
        catch(ClassCastException e) {
            return SHARPNESS_DEFAULT;
        }
    }

    /** Short description of a sharpness level, for the slider and the log. */
    public static String sharpnessName(int level) {
        if( level <= 0 )
            return "none";
        if( level == 1 )
            return "soft";
        if( level == SHARPNESS_NATURAL )
            return "natural";
        if( level >= SHARPNESS_MAX )
            return "phone's maximum";
        return "+" + (level - SHARPNESS_NATURAL);
    }
    private static final int SHARPNESS_NATURAL = SHARPNESS_DEFAULT;

    /** Sets params (from MODE_DESHARPEN) for a sharpness level below SHARPNESS_MAX (the camera's
     *  own sharpening is asked to be off for those). 0-2: the camera's halos taken out, then
     *  softened less and less; 3-9: ELS's texture-only sharpening (ElsSharpen), stronger at each
     *  step. cameraOff: whether the camera is known (or expected) to obey "no sharpening"; if it
     *  still sharpens, a little more softening makes up for it.
     */
    public static void applySharpness(float[] params, int level, boolean cameraOff) {
        if( params == null || params.length != N_PARAMS )
            return;
        level = Math.max(0, Math.min(SHARPNESS_MAX - 1, level));
        params[P_DERING] = 1.0f;
        float extra = cameraOff ? 0.0f : 0.15f;
        if( level <= SHARPNESS_NATURAL ) {
            params[P_SOFTEN] = 0.15f * (SHARPNESS_NATURAL - level) + extra;
            params[P_SHARPEN] = 0.0f;
        }
        else {
            params[P_SOFTEN] = extra * 0.5f;
            params[P_SHARPEN] = 0.15f * (level - SHARPNESS_NATURAL);
        }
    }

    /** The recording's frame rate (from the camera's settings). */
    public double getTargetFps() {
        return 1.0e9 / nominalIntervalNs;
    }

    private boolean diagTooBigReported = false;

    /** The average output frame rate of this recording so far (0 if not measured). */
    public float getAverageFps() {
        return diagSamples == 0 ? 0.0f : (float)(diagFpsSum / diagSamples);
    }

    /** The summary of this recording, for the diagnostics log. */
    private String diagnosticsSummary() {
        if( diagSamples == 0 )
            return "ELS recording summary: under a second, no measurements";
        return String.format(java.util.Locale.US,
                "ELS recording summary: %d s, %dx%d -> %dx%d, out fps avg %.1f min %.1f, camera fps min %.1f, dropped %d, late %d, "
                        + "GPU ms max %.1f, analysis ms max %.1f, encoder wait ms max %.1f, load level max %d, guard level %d, stabilizing %b",
                diagSamples, inputWidth, inputHeight, width, height, diagFpsSum / diagSamples, diagMinFps, diagMinCameraFps,
                meter.getDroppedFrames(), lateFrames, diagMaxGpuMs, diagMaxAnalysisMs, diagSwapMaxMs, diagMaxLoad, guardLevel, stabilizing);
    }

    /** Whether the de-sharpen filter's extra texture reads are skipped to keep up. */
    private boolean lightenFilter() {
        return guardLevel >= ElsFrameRateGuard.LEVEL_LIGHTER;
    }

    /** Starts the recording with the lighter work (see ElsFrameRateGuard.startAt). Call before
     *  recording starts. */
    public void startLighter() {
        handler.post(new Runnable() {
            @Override
            public void run() {
                rateGuard.startAt(ElsFrameRateGuard.LEVEL_LIGHTER);
                guardLevel = rateGuard.getLevel();
            }
        });
        guardLevel = Math.max(guardLevel, ElsFrameRateGuard.LEVEL_LIGHTER);
    }

    private volatile Runnable guardListener;

    /** Called (on the GL thread) when the frame rate guard changes level, so what it found can be
     *  saved at once: if the app is then killed, later recordings still start lighter. */
    public void setGuardListener(Runnable listener) {
        guardListener = listener;
    }

    /** The frame rate the camera is fixed at, or 0 if it may vary. Call before recording starts. */
    public void setExpectedFps(final double fps) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                rateGuard.setExpectedFps(fps);
            }
        });
    }

    // Phase 9 highlight protection (with stabilization only: it measures the analysis's grey copy)
    private final ElsHighlightLean highlightLean = new ElsHighlightLean(); // analysis thread
    private volatile boolean highlightLeanOn = false;
    private volatile int exposureLean = 0;
    private volatile Runnable exposureLeanListener;
    private double lastLightLog = Double.NEGATIVE_INFINITY; // analysis thread

    /** Phase 9 highlight protection: when on, listener is called (on the analysis thread) when
     *  the exposure lean (getExposureLean) changes. Call before recording starts. */
    public void setHighlightLean(boolean on, Runnable listener) {
        setHighlightLean(on, false, listener);
    }

    /** As setHighlightLean(on, listener), with the Phase 10 night lift (leaning brighter in dark
     *  scenes) if night. */
    public void setHighlightLean(boolean highlights, boolean night, Runnable listener) {
        setHighlightLean(highlights, night, false, listener);
    }

    /** As above; userBrightened if the user's own exposure compensation is above 0 (then scenes
     *  bright all over that clip are leaned darker too). */
    public void setHighlightLean(boolean highlights, boolean night, boolean userBrightened, Runnable listener) {
        highlightLean.setUserBrightened(userBrightened);
        exposureLeanListener = listener;
        highlightLean.setProtectHighlights(highlights);
        highlightLean.setNightLift(night);
        highlightLeanOn = highlights || night;
    }

    /** How much darker the camera's exposure should be, in thirds of a stop
     *  (-ElsHighlightLean.NIGHT_STEPS, brighter, to ElsHighlightLean.MAX_STEPS). */
    public int getExposureLean() {
        return exposureLean;
    }

    /** Phase 9 temporal noise reduction (with stabilization only). Call before recording starts. */
    public void setNoiseReduction(boolean on) {
        noiseReduction = on;
    }

    /** Whether the lighter work was needed in this recording (not just for its slow start). */
    public boolean neededLighter() {
        return guardNeeded && guardLevel >= ElsFrameRateGuard.LEVEL_LIGHTER;
    }

    /** True if this recording couldn't keep up even with lighter work, while capturing bigger
     *  than the recording: later recordings should capture at the recording size. */
    public boolean captureTooSlow() {
        return guardNeeded && guardLevel >= ElsFrameRateGuard.LEVEL_LIGHTEST && inputWidth * inputHeight > width * height;
    }

    /** Phase 9 light options. Call before recording starts. */
    public void setLightOptions(boolean adaptive, boolean highlights, boolean local, boolean skin_sky) {
        this.adaptiveLight = adaptive;
        this.highlightRollOff = highlights;
        this.localToneOn = local;
        this.skinSky = skin_sky;
    }

    /** The adaptive brightness gamma in use (1 is no change), for the logs. */
    public float getToneGamma() {
        return toneGamma;
    }

    /** Android's thermal status (PowerManager.THERMAL_STATUS_*), so the work can be cut back
     *  when the phone is warm. Any thread. */
    public void setThermalStatus(int status) {
        governor.setThermalStatus(status);
    }

    /** How much the analysis is cut back: one of ElsLoadGovernor's LEVEL_ values. */
    public int getLoadLevel() {
        return loadLevel;
    }

    public int getThermalStatus() {
        return governor.getThermalStatus();
    }

    /** In Auto mode, the mode it has chosen (one of ElsStabilizeMode's constants), else -1. */
    public int getAutoMode() {
        return autoChosen;
    }

    /** The stabilization mode, one of ElsStabilizeMode's constants. */
    public int getStabilizeMode() {
        return stabilizeMode.id;
    }

    /** The crop zoom stabilization uses, or 0 if it's off. */
    public double getCropZoom() {
        return stabilizing ? cropZoomUsed : 0.0;
    }

    /** Whether frames are being stabilized. */
    public boolean isStabilizing() {
        return stabilizing;
    }

    /** One of ElsMotionEstimator's STATUS_ values, for the last analysed frame. */
    public int getTrackingStatus() {
        return trackingStatus;
    }

    /** Points tracked in the last analysed frame that agreed with the camera's rotation. */
    public int getTrackingPoints() {
        return trackingPoints;
    }

    /** Smoothed time to analyse a frame in ms, or -1 if not known. */
    public float getAnalysisMs() {
        return analysisMs;
    }

    /** How much of the wanted correction the last frame used (less than 1 when the edge of the
     *  frame limits it).
     */
    public float getCorrectionFraction() {
        return correctionFraction;
    }

    private volatile long memoryWanted = 0, memoryUsed = 0;

    /** Bytes this recording's stabilization wanted for stored frames (all of its lookahead). */
    public long getFrameMemoryWanted() {
        return memoryWanted;
    }

    /** Bytes it got (less than wanted if memory was short: a shorter lookahead). */
    public long getFrameMemoryUsed() {
        return memoryUsed;
    }

    public int getStoredFrames() {
        int[] ring = ringFrame;
        return ring != null ? ring.length : 0;
    }

    public int getLookaheadFrames() {
        return lookaheadFrames;
    }

    /** Frames recorded before the analysis of the frames after them was ready (so they were
     *  smoothed with less lookahead), since stabilization started. Should stay near 0.
     */
    public long getLateFrames() {
        return lateFrames;
    }

    /** The sensor readout time the rolling-shutter correction uses, in ms: -1 if it's off, 0 if
     *  the camera doesn't report it (a typical value is assumed).
     */
    public float getReadoutMs() {
        return readoutMs;
    }

    /** The roll the horizon lock added to the last frame, in degrees, or NaN if it's off. */
    public float getHorizonDeg() {
        return horizonDeg;
    }

    /** Stops processing and frees everything. Safe to call more than once. */
    public void release() {
        if( released )
            return;
        released = true;
        net.sourceforge.opencamera.ElsDiagnostics.event(diagnosticsSummary());
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = handler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    teardownGl();
                }
                catch(Throwable t) {
                    Log.e(TAG, "teardown failed: " + t);
                }
                latch.countDown();
            }
        });
        if( posted ) {
            try {
                latch.await(3, TimeUnit.SECONDS);
            }
            catch(InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        thread.quitSafely();
        HandlerThread analysis = analysisThread;
        if( analysis != null )
            analysis.quitSafely();
    }

    // ---- everything below runs on the GL thread ----

    private void initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if( display == EGL14.EGL_NO_DISPLAY )
            throw new RuntimeException("no EGL display");
        int[] version = new int[2];
        if( !EGL14.eglInitialize(display, version, 0, version, 1) )
            throw new RuntimeException("eglInitialize failed");

        // OpenGL ES 3 if we can get it (for reading frames back without stalling), else 2; the
        // shaders are the same for both
        EGLConfig config = null;
        context = EGL14.EGL_NO_CONTEXT;
        for(int glVersion = 3; glVersion >= 2 && context == EGL14.EGL_NO_CONTEXT; glVersion--) {
            int[] configAttribs = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, glVersion == 3 ? EGLExt.EGL_OPENGL_ES3_BIT_KHR : EGL14.EGL_OPENGL_ES2_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            if( !EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0 )
                continue;
            int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, glVersion, EGL14.EGL_NONE};
            EGLContext candidate = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
            if( candidate != null && candidate != EGL14.EGL_NO_CONTEXT ) {
                context = candidate;
                config = configs[0];
                gles3 = glVersion == 3;
            }
        }
        if( context == EGL14.EGL_NO_CONTEXT )
            throw new RuntimeException("eglCreateContext failed");

        int[] surfaceAttribs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(display, config, outputSurface, surfaceAttribs, 0);
        if( eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE )
            throw new RuntimeException("eglCreateWindowSurface failed");
        if( !EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context) )
            throw new RuntimeException("eglMakeCurrent failed");

        // the recorder surface already knows the video size
        int[] size = new int[1];
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, size, 0);
        width = size[0];
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, size, 0);
        height = size[0];
        if( width <= 0 || height <= 0 || width > 8192 || height > 8192 )
            throw new RuntimeException("unexpected recorder surface size: " + width + " x " + height);
        Log.d(TAG, "output size: " + width + " x " + height);

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uTexLoc = GLES20.glGetUniformLocation(program, "sTex");
        uTexelLoc = GLES20.glGetUniformLocation(program, "uTexel");
        uDeringLoc = GLES20.glGetUniformLocation(program, "uDering");
        uSoftenLoc = GLES20.glGetUniformLocation(program, "uSoften");
        uSharpenLoc = GLES20.glGetUniformLocation(program, "uSharpen");
        uSatLoc = GLES20.glGetUniformLocation(program, "uSat");
        uVibLoc = GLES20.glGetUniformLocation(program, "uVib");
        uContrastLoc = GLES20.glGetUniformLocation(program, "uContrast");
        uWarmLoc = GLES20.glGetUniformLocation(program, "uWarm");
        uTintLoc = GLES20.glGetUniformLocation(program, "uTint");
        uToneLoc = GLES20.glGetUniformLocation(program, "uTone");
        uBlackLoc = GLES20.glGetUniformLocation(program, "uBlack");
        uGammaLoc = GLES20.glGetUniformLocation(program, "uGamma");
        uLiftLoc = GLES20.glGetUniformLocation(program, "uLift");
        uHiRollLoc = GLES20.glGetUniformLocation(program, "uHiRoll");
        uSkinSkyLoc = GLES20.glGetUniformLocation(program, "uSkinSky");

        positionBuffer = toFloatBuffer(POSITIONS);
        texCoordBuffer = toFloatBuffer(TEXCOORDS);

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        oesTexture = textures[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        surfaceTexture = new SurfaceTexture(oesTexture);
        surfaceTexture.setDefaultBufferSize(width, height);
        inputWidth = width;
        inputHeight = height;
        inputSurface = new Surface(surfaceTexture);
        surfaceTexture.setOnFrameAvailableListener(this, handler);

        GLES20.glViewport(0, 0, width, height);
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        // called on the GL thread, as we passed our handler to setOnFrameAvailableListener.
        // Called once for every frame the camera delivers, even if we're too slow to take each one
        cameraFrames++;
        drawFrame();
    }

    private void drawFrame() {
        if( released || surfaceTexture == null )
            return;
        if( stabilize ) {
            stabilizedFrame();
            return;
        }
        try {
            long start = System.nanoTime();
            surfaceTexture.updateTexImage();
            long timestamp = surfaceTexture.getTimestamp();
            if( timestamp == lastTimestamp ) {
                return; // no new frame
            }
            lastTimestamp = timestamp;
            if( MyDebug.LOG && !texMatrixLogged ) {
                // log what the camera tagged the frames with, to help debug orientation or a crop
                // (which ENCODER_TEX_MATRIX doesn't apply) on new phones
                texMatrixLogged = true;
                surfaceTexture.getTransformMatrix(texMatrix);
                Log.d(TAG, "camera transform matrix (ignored): " + java.util.Arrays.toString(texMatrix));
            }

            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
            GLES20.glUniform1i(uTexLoc, 0);
            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, ENCODER_TEX_MATRIX, 0);
            // neighbour taps one camera pixel apart, so de-sharpening works at the scale the camera sharpened
            GLES20.glUniform2f(uTexelLoc, 1.0f / inputWidth, 1.0f / inputHeight);
            GLES20.glUniform1f(uDeringLoc, lightenFilter() ? 0.0f : params[P_DERING]);
            GLES20.glUniform1f(uSoftenLoc, lightenFilter() ? 0.0f : params[P_SOFTEN]);
            GLES20.glUniform1f(uSharpenLoc, lightenFilter() ? 0.0f : params[P_SHARPEN]);
            GLES20.glUniform1f(uSatLoc, params[P_SAT]);
            GLES20.glUniform1f(uVibLoc, params[P_VIB]);
            GLES20.glUniform1f(uContrastLoc, params[P_CONTRAST]);
            GLES20.glUniform1f(uWarmLoc, params[P_WARM]);
            GLES20.glUniform1f(uTintLoc, params[P_TINT]);
            GLES20.glUniform1f(uToneLoc, params[P_TONE]);
            // no stabilization, so no grey copy to measure: brightness as the camera gave it
            GLES20.glUniform1f(uBlackLoc, 0.0f);
            GLES20.glUniform1f(uGammaLoc, 1.0f);
            GLES20.glUniform1f(uLiftLoc, 0.0f);
            GLES20.glUniform1f(uHiRollLoc, highlightRollOff ? 1.0f : 0.0f);
            GLES20.glUniform1f(uSkinSkyLoc, skinSky ? 1.0f : 0.0f);

            GLES20.glEnableVertexAttribArray(aPositionLoc);
            GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 8, positionBuffer);
            GLES20.glEnableVertexAttribArray(aTexCoordLoc);
            GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 8, texCoordBuffer);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPositionLoc);
            GLES20.glDisableVertexAttribArray(aTexCoordLoc);

            checkClock(timestamp);
            swapToEncoder(timestamp + timestampOffset);

            long now = System.nanoTime();
            meter.onFrame(timestamp, now - start);
            frameCount++;
            checkFrameRate(frameCount);
            if( now - lastLogTime > 2000000000L ) {
                lastLogTime = now;
                Log.d(TAG, "frames: " + frameCount + ", fps: " + meter.getFps() + ", dropped: " + meter.getDroppedFrames()
                        + ", ms per frame: " + meter.getProcessMs() + ", " + inputWidth + "x" + inputHeight + " -> " + width + "x" + height);
            }
        }
        catch(RuntimeException e) {
            Log.e(TAG, "failed to draw frame: " + e);
        }
    }

    /** The recorder expects timestamps on the same clock as the audio (monotonic). Some phones
     *  stamp camera frames on a different clock; if the first frame is far from "now", remember
     *  the gap and correct every frame by it.
     */
    private void checkClock(long timestamp) {
        if( !clockChecked ) {
            clockChecked = true;
            long gap = System.nanoTime() - timestamp;
            if( Math.abs(gap) > 1000000000L ) {
                timestampOffset = gap;
                Log.d(TAG, "camera clock differs from monotonic clock, offset: " + timestampOffset);
            }
        }
    }

    // ---- stabilization, on the GL thread unless noted ----

    private void initStabilizationGl(double focalNorm, double cropZoom, int frameRate, boolean rollingShutter, ElsGravity gravity,
                                     ElsStabilizeMode mode) {
        // owned from now on, so teardownStabilizationGl() stops it even if this fails
        this.gravity = gravity;
        int inW = inputWidth, inH = inputHeight;
        if( inW < ANALYSIS_WIDTH )
            throw new RuntimeException("input too small for stabilization: " + inW + " x " + inH);
        if( Double.isNaN(focalNorm) || focalNorm < 0.3 || focalNorm > 3.0 ) {
            Log.e(TAG, "unlikely focal length " + focalNorm + ", using a typical one");
            focalNorm = 0.65;
        }
        if( frameRate <= 0 || frameRate > 240 )
            frameRate = 30;

        if( mode == null )
            mode = ElsStabilizeMode.get(ElsStabilizeMode.STANDARD);
        stabilizeMode = mode;

        // stored frames: enough for the mode's lookahead plus the frames still on their way
        // through the analysis, within the memory budget. With OpenGL ES 3 they're stored as luma
        // plus half-size colour, 1.5 bytes a pixel instead of 4, so longer lookaheads fit
        compact = gles3;
        int chromaW = (inW + 1) / 2, chromaH = (inH + 1) / 2;
        long frameBytes = ElsFrameMemory.frameBytes(inW, inH, compact);
        int wantLookahead = Math.max(2, (int)Math.round(frameRate * mode.lookaheadSeconds));
        int slots = (int)Math.min(wantLookahead + TRANSIT_SLOTS, frameMemoryBudget / frameBytes);
        if( slots < 1 + EXTRA_SLOTS || !canStabilizeSize(inW, inH) )
            throw new RuntimeException("frames too large to store: " + inW + " x " + inH);
        int transit = Math.max(EXTRA_SLOTS, Math.max(slots - wantLookahead, Math.min(MIN_TRANSIT_SLOTS, slots - 2)));
        int lookahead = slots - transit;
        memoryWanted = (wantLookahead + TRANSIT_SLOTS) * frameBytes;
        memoryUsed = slots * frameBytes;

        warp = new ElsWarp(inW, inH, focalNorm, cropZoom);
        if( !warp.fits(ElsMath.identity()) )
            throw new RuntimeException("no margin for stabilization, crop zoom " + cropZoom);
        cropZoomUsed = warp.getCropZoom();
        // ramps are per frame; scale them so they take the same time at any frame rate
        double perFrame = 30.0 / frameRate;
        // the mode's smoothing in frames; a Gaussian much wider than the lookahead would be cut
        // off, so a lookahead shortened by memory weakens it
        double[] sigma = new double[3];
        for(int i = 0; i < 3; i++)
            sigma[i] = Math.min(lookahead / 2.0, frameRate * mode.sigmaSeconds[i]);
        smoother = new ElsPathSmoother(warp, lookahead, sigma, 0.12 * perFrame, 0.04 * perFrame);
        sigmaCapFrames = lookahead / 2.0;
        frameRateUsed = frameRate;
        autoMode = mode.id == ElsStabilizeMode.AUTO ? new ElsAutoMode(frameRate) : null;
        autoApplied = ElsStabilizeMode.STANDARD;
        autoChosen = autoMode != null ? ElsStabilizeMode.STANDARD : -1;
        loadLevel = ElsLoadGovernor.LEVEL_FULL;
        analyseEveryOther = false;
        smoother.setBaseSigma(Math.min(lookahead / 2.0, frameRate * ElsStabilizeMode.get(ElsStabilizeMode.STANDARD).sigmaSeconds[0]));
        targetSigmaFrames = Math.max(1.0, frameRate * (mode.targetSigmaSeconds > 0.0 ? mode.targetSigmaSeconds : 0.1));
        activeTargetId = -1;
        targetStatus = ElsMotionEstimator.TARGET_NONE;
        targetU = Float.NaN;
        targetV = Float.NaN;
        // the horizon lock may use half the margin a roll alone could, leaving the rest for the
        // shake (about 3 degrees with the 1.2x crop)
        smoother.setHorizonLock(gravity != null, 0.5 * warp.maxRoll());
        this.rollingShutter = rollingShutter;
        nominalIntervalNs = 1000000000L / frameRate;
        lastOutputTimestamp = 0;
        readoutMs = rollingShutter ? 0.0f : -1.0f;
        horizonDeg = gravity != null ? 0.0f : Float.NaN;

        copyProgram = buildProgram(VERTEX_SHADER, compact ? COPY_LUMA_FRAGMENT_SHADER : COPY_FRAGMENT_SHADER);
        copyPositionLoc = GLES20.glGetAttribLocation(copyProgram, "aPosition");
        copyTexCoordLoc = GLES20.glGetAttribLocation(copyProgram, "aTexCoord");
        copyTexMatrixLoc = GLES20.glGetUniformLocation(copyProgram, "uTexMatrix");
        copyTexLoc = GLES20.glGetUniformLocation(copyProgram, "sTex");
        if( compact ) {
            chromaProgram = buildProgram(VERTEX_SHADER, COPY_CHROMA_FRAGMENT_SHADER);
            chromaPositionLoc = GLES20.glGetAttribLocation(chromaProgram, "aPosition");
            chromaTexCoordLoc = GLES20.glGetAttribLocation(chromaProgram, "aTexCoord");
            chromaTexMatrixLoc = GLES20.glGetUniformLocation(chromaProgram, "uTexMatrix");
            chromaTexLoc = GLES20.glGetUniformLocation(chromaProgram, "sTex");
        }

        analysisProgram = buildProgram(VERTEX_SHADER, ANALYSIS_FRAGMENT_SHADER);
        anPositionLoc = GLES20.glGetAttribLocation(analysisProgram, "aPosition");
        anTexCoordLoc = GLES20.glGetAttribLocation(analysisProgram, "aTexCoord");
        anTexMatrixLoc = GLES20.glGetUniformLocation(analysisProgram, "uTexMatrix");
        anTexLoc = GLES20.glGetUniformLocation(analysisProgram, "sTex");
        anFrameMatrixLoc = GLES20.glGetUniformLocation(analysisProgram, "uFrameMatrix");
        anSizeLoc = GLES20.glGetUniformLocation(analysisProgram, "uSize");
        anTapLoc = GLES20.glGetUniformLocation(analysisProgram, "uTap");

        warpProgram = buildProgram(WARP_VERTEX_SHADER, compact ? FRAGMENT_SHADER_YCC : FRAGMENT_SHADER_2D);
        wpTexCoord2Loc = GLES20.glGetAttribLocation(warpProgram, "aTexCoord2");
        wpNextLoc = GLES20.glGetUniformLocation(warpProgram, "sNext");
        wpNextChromaLoc = compact ? GLES20.glGetUniformLocation(warpProgram, "sNextChroma") : -1;
        wpTnrLoc = GLES20.glGetUniformLocation(warpProgram, "uTnr");
        wpChromaLoc = compact ? GLES20.glGetUniformLocation(warpProgram, "sChroma") : -1;
        wpPositionLoc = GLES20.glGetAttribLocation(warpProgram, "aPosition");
        wpTexCoordLoc = GLES20.glGetAttribLocation(warpProgram, "aTexCoord");
        wpTexMatrixLoc = GLES20.glGetUniformLocation(warpProgram, "uTexMatrix");
        wpTexLoc = GLES20.glGetUniformLocation(warpProgram, "sTex");
        wpTexelLoc = GLES20.glGetUniformLocation(warpProgram, "uTexel");
        wpDeringLoc = GLES20.glGetUniformLocation(warpProgram, "uDering");
        wpSoftenLoc = GLES20.glGetUniformLocation(warpProgram, "uSoften");
        wpSharpenLoc = GLES20.glGetUniformLocation(warpProgram, "uSharpen");
        wpSatLoc = GLES20.glGetUniformLocation(warpProgram, "uSat");
        wpVibLoc = GLES20.glGetUniformLocation(warpProgram, "uVib");
        wpContrastLoc = GLES20.glGetUniformLocation(warpProgram, "uContrast");
        wpWarmLoc = GLES20.glGetUniformLocation(warpProgram, "uWarm");
        wpTintLoc = GLES20.glGetUniformLocation(warpProgram, "uTint");
        wpToneLoc = GLES20.glGetUniformLocation(warpProgram, "uTone");
        wpBlackLoc = GLES20.glGetUniformLocation(warpProgram, "uBlack");
        wpGammaLoc = GLES20.glGetUniformLocation(warpProgram, "uGamma");
        wpLiftLoc = GLES20.glGetUniformLocation(warpProgram, "uLift");
        wpHiRollLoc = GLES20.glGetUniformLocation(warpProgram, "uHiRoll");
        wpSkinSkyLoc = GLES20.glGetUniformLocation(warpProgram, "uSkinSky");
        wpGridLoc = GLES20.glGetUniformLocation(warpProgram, "sGrid");
        wpLocalLoc = GLES20.glGetUniformLocation(warpProgram, "uLocal");
        {
            // the local brightness grid, filled once the first frame is analysed
            int[] grid_id = new int[1];
            GLES20.glGenTextures(1, grid_id, 0);
            gridTexture = grid_id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, gridTexture);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            byte[] neutral = new byte[ElsLocalTone.GRID_WIDTH * ElsLocalTone.GRID_HEIGHT];
            java.util.Arrays.fill(neutral, (byte)Math.round(255.0f / ElsLocalTone.GAIN_SCALE));
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, ElsLocalTone.GRID_WIDTH, ElsLocalTone.GRID_HEIGHT, 0,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(neutral));
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            uploadedGrid = null;
        }

        // the stored frames
        ringTextures = new int[slots];
        ringFramebuffers = new int[slots];
        ringFrame = new int[slots];
        ringTimestamp = new long[slots];
        GLES20.glGenTextures(slots, ringTextures, 0);
        GLES20.glGenFramebuffers(slots, ringFramebuffers, 0);
        if( compact ) {
            ringChromaTextures = new int[slots];
            ringChromaFramebuffers = new int[slots];
            GLES20.glGenTextures(slots, ringChromaTextures, 0);
            GLES20.glGenFramebuffers(slots, ringChromaFramebuffers, 0);
        }
        for(int i = 0; i < slots; i++) {
            ringFrame[i] = -1;
            if( compact ) {
                makeRenderTarget(ringTextures[i], ringFramebuffers[i], inW, inH, GLES20.GL_LINEAR, GLES30.GL_R8, GLES30.GL_RED);
                makeRenderTarget(ringChromaTextures[i], ringChromaFramebuffers[i], chromaW, chromaH, GLES20.GL_LINEAR, GLES30.GL_RG8, GLES30.GL_RG);
            }
            else {
                makeRenderTarget(ringTextures[i], ringFramebuffers[i], inW, inH, GLES20.GL_LINEAR);
            }
        }

        // the small grey copy: four grey pixels per RGBA pixel
        // the same number of pixels (640x360) whatever the shape, so 4:3 costs no more than 16:9
        analysisWidth = Math.min(ANALYSIS_WIDTH, (int)Math.round(Math.sqrt(ANALYSIS_WIDTH * 360.0 * inW / inH)) & ~3);
        analysisHeight = Math.max(64, (int)Math.round(analysisWidth * (double)inH / inW) & ~1);
        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        analysisTexture = ids[0];
        GLES20.glGenFramebuffers(1, ids, 0);
        analysisFramebuffer = ids[0];
        makeRenderTarget(analysisTexture, analysisFramebuffer, analysisWidth / 4, analysisHeight, GLES20.GL_NEAREST);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if( gles3 ) {
            readbackBuffers = new int[READBACK_BUFFERS];
            readbackFences = new long[READBACK_BUFFERS];
            readbackFrame = new int[READBACK_BUFFERS];
            GLES30.glGenBuffers(READBACK_BUFFERS, readbackBuffers, 0);
            for(int i = 0; i < READBACK_BUFFERS; i++) {
                readbackFrame[i] = -1;
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, readbackBuffers[i]);
                GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, analysisWidth * analysisHeight, null, GLES30.GL_STREAM_READ);
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        }
        else {
            analysisPixels = ByteBuffer.allocateDirect(analysisWidth * analysisHeight).order(ByteOrder.nativeOrder());
        }
        lastPostedIndex = -1;
        lateFrames = 0;
        lumaPool.clear();
        for(int i = 0; i < MAX_PENDING_ANALYSES + 1; i++)
            lumaPool.offer(new byte[analysisWidth * analysisHeight]);

        meshPositionBuffer = toFloatBuffer(ElsWarp.meshPositions());
        meshTexCoords = new float[(ElsWarp.GRID + 1) * (ElsWarp.GRID + 1) * 2];
        meshTexCoordBuffer = toFloatBuffer(meshTexCoords);
        meshTexCoords2 = new float[meshTexCoords.length];
        meshTexCoordBuffer2 = toFloatBuffer(meshTexCoords2);
        short[] indices = ElsWarp.meshIndices();
        meshIndexCount = indices.length;
        meshIndexBuffer = ByteBuffer.allocateDirect(indices.length * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
        meshIndexBuffer.put(indices);
        meshIndexBuffer.position(0);

        int error = GLES20.glGetError();
        if( error != GLES20.GL_NO_ERROR )
            throw new RuntimeException("GL error setting up stabilization: " + error);
        warmUpGl(inW, inH, chromaW, chromaH);
        // the start of a recording is its slowest part: begin with the lighter work
        rateGuard.beginLighter();
        guardLevel = rateGuard.getLevel();

        estimator = new ElsMotionEstimator(analysisWidth, analysisHeight, focalNorm);
        lastAnalysedIndex = -1;
        pendingAnalyses.set(0);
        motions.clear();
        outputStopped = false;
        // display priority, like the GL thread: if the analysis falls behind, frames are recorded
        // with less lookahead, and a busy high-priority thread is kept on the fast cores
        analysisThread = new HandlerThread("ElsAnalysis", Process.THREAD_PRIORITY_DISPLAY);
        analysisThread.start();
        analysisHandler = new Handler(analysisThread.getLooper());

        nextFrameIndex = 0;
        nextOutputIndex = 0;
        stabilize = true;
        stabilizing = true;
        lookaheadFrames = lookahead;
        Log.d(TAG, "stabilization on: " + mode.name() + ", " + slots + (compact ? " compact" : " RGBA") + " stored frames, lookahead " + lookahead
                + " (wanted " + wantLookahead + "), sigma " + sigma[0] + "/" + sigma[1] + "/" + sigma[2]
                + ", analysis " + analysisWidth + " x " + analysisHeight
                + (gles3 ? ", async readback" : ", sync readback")
                + ", focal " + focalNorm + ", crop " + cropZoom + ", rolling shutter " + rollingShutter
                + ", horizon lock " + (gravity != null ? "up to " + Math.toDegrees(0.5 * warp.maxRoll()) + " deg" : "off"));
    }

    /** Uses each stored frame and each shader once before recording starts. Drivers allocate a
     *  texture's memory, and finish a shader for the kind of target it draws to, the first time
     *  they are used, so otherwise that happens while the first frames of the recording arrive:
     *  in Redmi 12C logs the first second took up to 94 ms a frame instead of about 15. Only a
     *  warm-up: a GL error here is logged, never fatal. GL thread. */
    private void warmUpGl(int inW, int inH, int chromaW, int chromaH) {
        long start = System.nanoTime();
        GLES20.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        for(int i = 0; i < ringFramebuffers.length; i++) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringFramebuffers[i]);
            GLES20.glViewport(0, 0, inW, inH);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if( compact ) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringChromaFramebuffers[i]);
                GLES20.glViewport(0, 0, chromaW, chromaH);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            }
        }
        // the copies from the camera, into a stored frame (overwritten by the first real frame)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringFramebuffers[0]);
        GLES20.glViewport(0, 0, inW, inH);
        GLES20.glUseProgram(copyProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glUniform1i(copyTexLoc, 0);
        GLES20.glUniformMatrix4fv(copyTexMatrixLoc, 1, false, ENCODER_TEX_MATRIX, 0);
        drawQuad(copyPositionLoc, copyTexCoordLoc);
        if( compact ) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringChromaFramebuffers[0]);
            GLES20.glViewport(0, 0, chromaW, chromaH);
            GLES20.glUseProgram(chromaProgram);
            GLES20.glUniform1i(chromaTexLoc, 0);
            GLES20.glUniformMatrix4fv(chromaTexMatrixLoc, 1, false, ENCODER_TEX_MATRIX, 0);
            drawQuad(chromaPositionLoc, chromaTexCoordLoc);
        }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        // the grey copy, and the output shader (into the small grey target: the real one is the
        // encoder's surface, which must only get real frames)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, analysisFramebuffer);
        GLES20.glViewport(0, 0, analysisWidth / 4, analysisHeight);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ringTextures[0]);
        GLES20.glUseProgram(analysisProgram);
        GLES20.glUniform1i(anTexLoc, 0);
        GLES20.glUniformMatrix4fv(anTexMatrixLoc, 1, false, IDENTITY_MATRIX, 0);
        GLES20.glUniformMatrix4fv(anFrameMatrixLoc, 1, false, ENCODER_TEX_MATRIX, 0);
        GLES20.glUniform2f(anSizeLoc, analysisWidth, analysisHeight);
        GLES20.glUniform2f(anTapLoc, 0.25f / analysisWidth, 0.25f / analysisHeight);
        drawQuad(anPositionLoc, anTexCoordLoc);
        GLES20.glUseProgram(warpProgram);
        GLES20.glUniform1i(wpTexLoc, 0);
        if( compact ) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ringChromaTextures[0]);
            GLES20.glUniform1i(wpChromaLoc, 1);
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, gridTexture);
        GLES20.glUniform1i(wpGridLoc, 2);
        int next = ringTextures.length > 1 ? 1 : 0;
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ringTextures[next]);
        GLES20.glUniform1i(wpNextLoc, 3);
        if( compact ) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE4);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ringChromaTextures[next]);
            GLES20.glUniform1i(wpNextChromaLoc, 4);
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glUniformMatrix4fv(wpTexMatrixLoc, 1, false, IDENTITY_MATRIX, 0);
        GLES20.glUniform2f(wpTexelLoc, 1.0f / inW, 1.0f / inH);
        GLES20.glUniform1f(wpTnrLoc, 1.0f);
        GLES20.glUniform1f(wpLocalLoc, 1.0f);
        GLES20.glUniform1f(wpGammaLoc, 1.0f);
        GLES20.glUniform1f(wpLiftLoc, 0.0f);
        drawQuad(wpPositionLoc, wpTexCoordLoc);
        GLES20.glUseProgram(0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glFinish();
        int error = GLES20.glGetError();
        // the textures are cleared again by the first real frames: nothing here is recorded
        Log.d(TAG, "GPU warm-up took " + (System.nanoTime() - start) / 1000000 + " ms" + (error != GLES20.GL_NO_ERROR ? ", GL error " + error : ""));
        while( error != GLES20.GL_NO_ERROR )
            error = GLES20.glGetError();
    }

    /** Allocates texture (width x height RGBA) and attaches it to framebuffer. */
    private static void makeRenderTarget(int texture, int framebuffer, int width, int height, int filter) {
        makeRenderTarget(texture, framebuffer, width, height, filter, GLES20.GL_RGBA, GLES20.GL_RGBA);
    }

    /** As above with a texture format, e.g. GL_R8 and GL_RED (OpenGL ES 3). */
    private static void makeRenderTarget(int texture, int framebuffer, int width, int height, int filter, int internalFormat, int format) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, internalFormat, width, height, 0, format, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texture, 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        if( status != GLES20.GL_FRAMEBUFFER_COMPLETE )
            throw new RuntimeException("framebuffer incomplete: " + status + " for " + width + " x " + height);
        int error = GLES20.glGetError();
        if( error != GLES20.GL_NO_ERROR ) // e.g. out of memory
            throw new RuntimeException("GL error " + error + " allocating " + width + " x " + height);
    }

    private int freeSlot() {
        for(int i = 0; i < ringFrame.length; i++) {
            if( ringFrame[i] < 0 )
                return i;
        }
        return -1;
    }

    private int slotOf(int frameIndex) {
        for(int i = 0; i < ringFrame.length; i++) {
            if( ringFrame[i] == frameIndex )
                return i;
        }
        return -1;
    }

    private void drawQuad(int positionLoc, int texCoordLoc) {
        GLES20.glEnableVertexAttribArray(positionLoc);
        GLES20.glVertexAttribPointer(positionLoc, 2, GLES20.GL_FLOAT, false, 8, positionBuffer);
        // the analysis shader doesn't use the texture coordinates, so the compiler may drop them
        if( texCoordLoc >= 0 ) {
            GLES20.glEnableVertexAttribArray(texCoordLoc);
            GLES20.glVertexAttribPointer(texCoordLoc, 2, GLES20.GL_FLOAT, false, 8, texCoordBuffer);
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(positionLoc);
        if( texCoordLoc >= 0 )
            GLES20.glDisableVertexAttribArray(texCoordLoc);
    }

    /** A camera frame arrived: store it, send a small grey copy for analysis, and record any
     *  frames whose lookahead is now complete.
     */
    private void stabilizedFrame() {
        try {
            surfaceTexture.updateTexImage();
            long timestamp = surfaceTexture.getTimestamp();
            if( timestamp == lastTimestamp )
                return; // no new frame
            lastTimestamp = timestamp;
            if( outputStopped )
                return; // the recorder is stopping
            checkClock(timestamp);
            // grey copies the GPU has finished go to the analysis (frees their buffers too)
            pumpReadbacks();
            int slot = freeSlot();
            if( slot < 0 ) {
                // the analysis is behind. Never wait for it here: while this thread waits, camera
                // frames are lost. Record the oldest frame now with the motion we know so far.
                drainMotions();
                tryOutput();
                slot = freeSlot();
                if( slot < 0 ) {
                    lateFrames++;
                    outputFrame(nextOutputIndex);
                    slot = freeSlot();
                }
                if( slot < 0 ) {
                    Log.e(TAG, "no free slot for a frame");
                    return;
                }
            }
            long start = System.nanoTime();
            int index = nextFrameIndex++;

            // store the frame, oriented like the recording (top of the image at t = 1)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringFramebuffers[slot]);
            GLES20.glViewport(0, 0, inputWidth, inputHeight);
            GLES20.glUseProgram(copyProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
            GLES20.glUniform1i(copyTexLoc, 0);
            GLES20.glUniformMatrix4fv(copyTexMatrixLoc, 1, false, ENCODER_TEX_MATRIX, 0);
            drawQuad(copyPositionLoc, copyTexCoordLoc);
            if( compact ) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringChromaFramebuffers[slot]);
                GLES20.glViewport(0, 0, (inputWidth + 1) / 2, (inputHeight + 1) / 2);
                GLES20.glUseProgram(chromaProgram);
                GLES20.glUniform1i(chromaTexLoc, 0);
                GLES20.glUniformMatrix4fv(chromaTexMatrixLoc, 1, false, ENCODER_TEX_MATRIX, 0);
                drawQuad(chromaPositionLoc, chromaTexCoordLoc);
            }
            ringFrame[slot] = index;
            ringTimestamp[slot] = timestamp;

            // the small grey copy, unless there's nowhere to put it (or the phone needs the
            // analysis cut back to every other frame)
            boolean everyOther = analyseEveryOther || guardLevel >= ElsFrameRateGuard.LEVEL_LIGHTER;
            boolean analyseThis = !everyOther || (index & 1) == 0;
            if( analyseThis && (gles3 ? hasReadbackBuffer() : pendingAnalyses.get() < MAX_PENDING_ANALYSES) ) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, analysisFramebuffer);
                GLES20.glViewport(0, 0, analysisWidth / 4, analysisHeight);
                GLES20.glUseProgram(analysisProgram);
                GLES20.glUniform1i(anTexLoc, 0);
                GLES20.glUniformMatrix4fv(anTexMatrixLoc, 1, false, IDENTITY_MATRIX, 0);
                GLES20.glUniformMatrix4fv(anFrameMatrixLoc, 1, false, ENCODER_TEX_MATRIX, 0);
                GLES20.glUniform2f(anSizeLoc, analysisWidth, analysisHeight);
                GLES20.glUniform2f(anTapLoc, 0.25f / analysisWidth, 0.25f / analysisHeight);
                drawQuad(anPositionLoc, anTexCoordLoc);
                if( gles3 ) {
                    startReadback(index);
                }
                else {
                    final byte[] luma = lumaPool.poll();
                    if( luma != null ) {
                        analysisPixels.position(0);
                        GLES20.glReadPixels(0, 0, analysisWidth / 4, analysisHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, analysisPixels);
                        // GL rows run bottom to top; the estimator wants the top row first
                        for(int row = 0; row < analysisHeight; row++) {
                            analysisPixels.position(row * analysisWidth);
                            analysisPixels.get(luma, (analysisHeight - 1 - row) * analysisWidth, analysisWidth);
                        }
                        postAnalysis(index, luma);
                    }
                }
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            glBusyNs += System.nanoTime() - start;
            checkFrameRate(nextFrameIndex);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "failed to process frame: " + e);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }
        tryOutput();
    }

    /** Sends a grey copy to the analysis thread. */
    private void postAnalysis(final int frameIndex, final byte[] luma) {
        pendingAnalyses.incrementAndGet();
        lastPostedIndex = frameIndex;
        boolean posted = analysisHandler.post(new Runnable() {
            @Override
            public void run() {
                analyse(frameIndex, luma);
            }
        });
        if( !posted ) {
            pendingAnalyses.decrementAndGet();
            lumaPool.offer(luma);
        }
    }

    /** OpenGL ES 3: whether a pixel buffer is free for a new grey copy, freeing a finished copy
     *  that's waiting for the analysis if need be (the new frame is the better one to analyse).
     */
    private boolean hasReadbackBuffer() {
        int oldestDone = -1;
        for(int i = 0; i < READBACK_BUFFERS; i++) {
            if( readbackFrame[i] < 0 )
                return true;
            if( readbackFences[i] == 0 && (oldestDone < 0 || readbackFrame[i] < readbackFrame[oldestDone]) )
                oldestDone = i;
        }
        if( oldestDone < 0 )
            return false; // all still being filled by the GPU
        readbackFrame[oldestDone] = -1;
        return true;
    }

    /** OpenGL ES 3: starts copying the analysis framebuffer (bound) into a free pixel buffer. */
    private void startReadback(int frameIndex) {
        int b = -1;
        for(int i = 0; i < READBACK_BUFFERS && b < 0; i++) {
            if( readbackFrame[i] < 0 )
                b = i;
        }
        if( b < 0 )
            return;
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, readbackBuffers[b]);
        GLES30.glReadPixels(0, 0, analysisWidth / 4, analysisHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0);
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        long fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if( fence == 0 ) {
            Log.e(TAG, "glFenceSync failed");
            return;
        }
        readbackFences[b] = fence;
        readbackFrame[b] = frameIndex;
        GLES20.glFlush(); // so the fence gets signalled without waiting for the next swap
    }

    /** OpenGL ES 3: checks (without waiting) which grey copies the GPU has finished, and if the
     *  analysis thread is free, sends it the newest. Older finished copies are dropped: the
     *  newest frame is the one worth analysing.
     */
    private void pumpReadbacks() {
        if( readbackBuffers == null )
            return;
        int newest = -1;
        for(int i = 0; i < READBACK_BUFFERS; i++) {
            if( readbackFrame[i] < 0 )
                continue;
            if( readbackFences[i] != 0 ) {
                int result = GLES30.glClientWaitSync(readbackFences[i], 0, 0);
                if( result == GLES30.GL_TIMEOUT_EXPIRED )
                    continue; // still being filled
                GLES30.glDeleteSync(readbackFences[i]);
                readbackFences[i] = 0;
                if( result == GLES30.GL_WAIT_FAILED ) {
                    Log.e(TAG, "glClientWaitSync failed");
                    readbackFrame[i] = -1;
                    continue;
                }
            }
            if( readbackFrame[i] <= lastPostedIndex ) {
                readbackFrame[i] = -1; // older than a frame already analysed
                continue;
            }
            if( newest < 0 || readbackFrame[i] > readbackFrame[newest] ) {
                if( newest >= 0 )
                    readbackFrame[newest] = -1;
                newest = i;
            }
            else {
                readbackFrame[i] = -1;
            }
        }
        if( newest < 0 || pendingAnalyses.get() >= MAX_PENDING_ANALYSES )
            return; // keep the newest until the analysis thread is free
        byte[] luma = lumaPool.poll();
        if( luma == null )
            return;
        int frameIndex = readbackFrame[newest];
        readbackFrame[newest] = -1;
        int size = analysisWidth * analysisHeight;
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, readbackBuffers[newest]);
        java.nio.Buffer mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, size, GLES30.GL_MAP_READ_BIT);
        boolean ok = mapped instanceof ByteBuffer;
        if( ok ) {
            ByteBuffer pixels = (ByteBuffer)mapped;
            // GL rows run bottom to top; the estimator wants the top row first
            for(int row = 0; row < analysisHeight; row++) {
                pixels.position(row * analysisWidth);
                pixels.get(luma, (analysisHeight - 1 - row) * analysisWidth, analysisWidth);
            }
        }
        if( mapped != null && !GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER) )
            ok = false; // contents were lost (rare)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        if( ok ) {
            postAnalysis(frameIndex, luma);
        }
        else {
            Log.e(TAG, "failed to read the grey copy back");
            lumaPool.offer(luma);
        }
    }

    /** On the analysis thread: estimates the motion for a frame and hands it to the GL thread. */
    private void analyse(final int frameIndex, byte[] luma) {
        ElsMotionEstimator.Result result;
        final int from = lastAnalysedIndex;
        try {
            if( adaptiveLight )
                tone.measure(luma, analysisWidth, analysisHeight);
            if( localToneOn )
                localTone.measure(luma, analysisWidth, analysisHeight);
            if( highlightLeanOn ) {
                double now = System.nanoTime() / 1.0e9;
                int lean = highlightLean.update(luma, analysisWidth, analysisHeight, now);
                if( now - lastLightLog >= 5.0 ) {
                    // what the lean sees, so a log shows why it did or didn't change
                    lastLightLog = now;
                    net.sourceforge.opencamera.ElsDiagnostics.event(String.format(java.util.Locale.US,
                            "light: middle %.2f (as without the lean), clipped %.1f%%, lean %d/3, white point lift %.2f",
                            highlightLean.getLastMedian(), 100.0 * highlightLean.getLastClipped(), lean, toneLift));
                }
                if( lean != exposureLean ) {
                    net.sourceforge.opencamera.ElsDiagnostics.event(String.format(java.util.Locale.US,
                            "exposure lean: %d/3 stop darker, negative is brighter (clipped %.1f%%, middle %.2f)",
                            lean, 100.0 * highlightLean.getLastClipped(), highlightLean.getLastMedian()));
                    exposureLean = lean;
                    Runnable listener = exposureLeanListener;
                    if( listener != null )
                        listener.run();
                }
            }
            result = estimator.estimate(luma);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "motion analysis failed: " + e);
            estimator.reset();
            result = new ElsMotionEstimator.Result();
            result.status = ElsMotionEstimator.STATUS_LOST;
        }
        finally {
            lumaPool.offer(luma);
        }
        lastAnalysedIndex = frameIndex;
        float ms = result.timeNs / 1.0e6f;
        float previous = analysisMs;
        analysisMs = previous < 0.0f ? ms : 0.9f * previous + 0.1f * ms;
        // queue the result before it stops counting as pending, so a GL thread waiting for it
        // always finds it
        motions.offer(new Motion(from, frameIndex, result));
        pendingAnalyses.decrementAndGet();
        handler.post(new Runnable() {
            @Override
            public void run() {
                onMotionsReady();
            }
        });
    }

    private void onMotionsReady() {
        if( released || !stabilize )
            return;
        drainMotions();
        tryOutput();
        if( !outputStopped )
            pumpReadbacks(); // the analysis thread is free: give it the newest grey copy
    }

    private void drainMotions() {
        Motion motion;
        while( (motion = motions.poll()) != null )
            applyMotion(motion);
    }

    private void applyMotion(Motion motion) {
        smoother.addMotion(motion.from, motion.to, motion.result.rotation);
        ElsMotionEstimator.Result result = motion.result;
        if( autoMode != null && motion.from >= 0 && motion.to > motion.from ) {
            autoMode.addMotion(result.rotation, motion.to - motion.from);
            int chosen = autoMode.getMode();
            if( chosen != autoApplied ) {
                // ease into the new mode's smoothing over about 0.7 s, so it doesn't jolt
                ElsStabilizeMode m = ElsStabilizeMode.get(chosen);
                double[] sigma = new double[3];
                for(int i = 0; i < 3; i++)
                    sigma[i] = Math.min(sigmaCapFrames, frameRateUsed * m.sigmaSeconds[i]);
                smoother.setSigma(sigma, 0.7 * frameRateUsed);
                autoApplied = chosen;
                autoChosen = chosen;
                Log.d(TAG, "auto mode: " + m.name() + " (pan " + autoMode.getPanRate() + ", bounce " + autoMode.getBounceRate()
                        + ", movement " + autoMode.getMovement() + " deg/s)");
            }
        }
        int target = activeTargetId;
        if( target >= 0 && result.targetId == target && result.targetStatus != ElsMotionEstimator.TARGET_NONE && result.targetRay != null ) {
            smoother.addTarget(motion.to, target, result.targetRay, targetSigmaFrames);
            targetStatus = result.targetStatus;
            targetU = (float)((result.targetX + 0.5) / analysisWidth);
            targetV = (float)((result.targetY + 0.5) / analysisHeight);
        }
        trackingStatus = motion.result.status;
        trackingPoints = motion.result.inliers;
    }

    /** Records every stored frame now, in order, then stops recording more (see flush()). */
    private void flushGl() {
        if( !stabilize || outputStopped )
            return;
        drainMotions();
        while( nextOutputIndex < nextFrameIndex ) {
            outputFrame(nextOutputIndex);
        }
        outputStopped = true;
        Log.d(TAG, "flushed, recorded " + frameCount + " frames");
    }

    /** Records every stored frame whose lookahead is complete, in order. */
    private void tryOutput() {
        while( !released && stabilize && !outputStopped ) {
            int slot = slotOf(nextOutputIndex);
            if( slot < 0 ) {
                if( nextOutputIndex < nextFrameIndex ) {
                    nextOutputIndex++; // a frame that failed to store
                    continue;
                }
                break;
            }
            if( smoother.getLastKnown() < nextOutputIndex + smoother.getLookahead() )
                break;
            outputFrame(nextOutputIndex);
        }
    }

    /** Draws stored frame `index` into the recorder, stabilized, and frees its slot. */
    private void outputFrame(int index) {
        int slot = slotOf(index);
        if( slot < 0 ) {
            nextOutputIndex = index + 1;
            return;
        }
        long start = System.nanoTime();
        long timestamp = ringTimestamp[slot];
        try {
            // time since the previous frame, for the rolling shutter (the rate of rotation is per
            // frame) and the gravity averaging
            long interval = lastOutputTimestamp > 0 ? timestamp - lastOutputTimestamp : nominalIntervalNs;
            if( interval < nominalIntervalNs / 2 || interval > 4 * nominalIntervalNs )
                interval = nominalIntervalNs;
            lastOutputTimestamp = timestamp;
            if( rollingShutter ) {
                long skew = readoutSkewNs;
                boolean known = skew > 0 && skew < 2 * interval;
                warp.setReadoutFraction(known ? skew / (double)interval : DEFAULT_READOUT_FRACTION);
                readoutMs = known ? skew / 1.0e6f : 0.0f;
            }
            if( gravity != null && gravity.get(timestamp, gravityCamera) )
                smoother.addGravity(index, gravityCamera, interval / (GRAVITY_AVERAGING_SECONDS * 1.0e9));
            double[] correction = smoother.correction(index);
            correctionFraction = (float)smoother.getFraction();
            if( gravity != null )
                horizonDeg = (float)Math.toDegrees(smoother.getLastRoll());
            warp.meshTexCoords(correction, rollingShutter ? smoother.getLastRate() : null, meshTexCoords);
            meshTexCoordBuffer.position(0);
            meshTexCoordBuffer.put(meshTexCoords);
            meshTexCoordBuffer.position(0);
            // temporal noise reduction: the next stored frame, lined up with this one. Skipped
            // when the GPU can't keep up (frame rate guard), when the phone is hot, when the next
            // frame's motion isn't known yet, or tracking is lost. (Not tied to the load level:
            // that's about the analysis on the CPU, and a slow phone sits at its lowest level)
            int next_slot = -1;
            if( noiseReduction && !lightenFilter() && getThermalStatus() < ElsLoadGovernor.THERMAL_SEVERE
                    && trackingStatus != ElsMotionEstimator.STATUS_LOST ) {
                double[] relative = smoother.relative(index, index + 1);
                next_slot = relative != null ? slotOf(index + 1) : -1;
                if( next_slot >= 0 ) {
                    warp.meshTexCoords(ElsMath.mul(relative, correction), rollingShutter ? smoother.getLastRate() : null, meshTexCoords2);
                    meshTexCoordBuffer2.position(0);
                    meshTexCoordBuffer2.put(meshTexCoords2);
                    meshTexCoordBuffer2.position(0);
                }
            }
            tnrActive = next_slot >= 0;

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, width, height);
            GLES20.glUseProgram(warpProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ringTextures[slot]);
            GLES20.glUniform1i(wpTexLoc, 0);
            if( compact ) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ringChromaTextures[slot]);
                GLES20.glUniform1i(wpChromaLoc, 1);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            }
            GLES20.glUniformMatrix4fv(wpTexMatrixLoc, 1, false, IDENTITY_MATRIX, 0);
            GLES20.glUniform2f(wpTexelLoc, 1.0f / inputWidth, 1.0f / inputHeight);
            GLES20.glUniform1f(wpDeringLoc, lightenFilter() ? 0.0f : params[P_DERING]);
            GLES20.glUniform1f(wpSoftenLoc, lightenFilter() ? 0.0f : params[P_SOFTEN]);
            GLES20.glUniform1f(wpSharpenLoc, lightenFilter() ? 0.0f : params[P_SHARPEN]);
            GLES20.glUniform1f(wpSatLoc, params[P_SAT]);
            GLES20.glUniform1f(wpVibLoc, params[P_VIB]);
            GLES20.glUniform1f(wpContrastLoc, params[P_CONTRAST]);
            GLES20.glUniform1f(wpWarmLoc, params[P_WARM]);
            GLES20.glUniform1f(wpTintLoc, params[P_TINT]);
            GLES20.glUniform1f(wpToneLoc, params[P_TONE]);
            float black = 0.0f, gamma = 1.0f, lift = 0.0f;
            if( adaptiveLight ) {
                tone.update(timestamp);
                black = tone.getBlack();
                gamma = tone.getGamma();
                lift = tone.getLift();
                toneGamma = gamma;
                toneLift = lift;
            }
            GLES20.glUniform1f(wpBlackLoc, black);
            GLES20.glUniform1f(wpGammaLoc, gamma);
            GLES20.glUniform1f(wpLiftLoc, lift);
            GLES20.glUniform1f(wpHiRollLoc, highlightRollOff ? 1.0f : 0.0f);
            GLES20.glUniform1f(wpSkinSkyLoc, skinSky ? 1.0f : 0.0f);
            byte[] grid = localToneOn ? localTone.getGrid() : null;
            // skipped too when the phone can't keep up (two extra texture reads a pixel)
            boolean use_grid = grid != null && gridTexture != 0 && !lightenFilter();
            if( use_grid ) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE2);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, gridTexture);
                if( grid != uploadedGrid ) {
                    GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
                    GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, ElsLocalTone.GRID_WIDTH, ElsLocalTone.GRID_HEIGHT,
                            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, java.nio.ByteBuffer.wrap(grid));
                    uploadedGrid = grid;
                }
                GLES20.glUniform1i(wpGridLoc, 2);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            }
            GLES20.glUniform1f(wpLocalLoc, use_grid ? 1.0f : 0.0f);
            if( next_slot >= 0 ) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE3);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ringTextures[next_slot]);
                GLES20.glUniform1i(wpNextLoc, 3);
                if( compact ) {
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE4);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ringChromaTextures[next_slot]);
                    GLES20.glUniform1i(wpNextChromaLoc, 4);
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            }
            GLES20.glUniform1f(wpTnrLoc, next_slot >= 0 ? 1.0f : 0.0f);
            GLES20.glEnableVertexAttribArray(wpPositionLoc);
            GLES20.glVertexAttribPointer(wpPositionLoc, 2, GLES20.GL_FLOAT, false, 8, meshPositionBuffer);
            GLES20.glEnableVertexAttribArray(wpTexCoordLoc);
            if( wpTexCoord2Loc >= 0 ) {
                GLES20.glEnableVertexAttribArray(wpTexCoord2Loc);
                GLES20.glVertexAttribPointer(wpTexCoord2Loc, 2, GLES20.GL_FLOAT, false, 8, next_slot >= 0 ? meshTexCoordBuffer2 : meshTexCoordBuffer);
            }
            GLES20.glVertexAttribPointer(wpTexCoordLoc, 2, GLES20.GL_FLOAT, false, 8, meshTexCoordBuffer);
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, meshIndexCount, GLES20.GL_UNSIGNED_SHORT, meshIndexBuffer);
            GLES20.glDisableVertexAttribArray(wpPositionLoc);
            GLES20.glDisableVertexAttribArray(wpTexCoordLoc);
            if( wpTexCoord2Loc >= 0 )
                GLES20.glDisableVertexAttribArray(wpTexCoord2Loc);

            swapToEncoder(timestamp + timestampOffset);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "failed to record frame: " + e);
            net.sourceforge.opencamera.ElsDiagnostics.error("ELS failed to record a frame", e);
        }
        ringFrame[slot] = -1;
        nextOutputIndex = index + 1;

        // how much work the analysis may do from now on
        int level = governor.update(analysisMs, nominalIntervalNs / 1.0e6, lateFrames);
        if( level != loadLevel ) {
            Log.d(TAG, "load level " + loadLevel + " -> " + level + " (analysis " + analysisMs + " ms, thermal " + governor.getThermalStatus() + ")");
            loadLevel = level;
            if( estimator != null )
                estimator.setLight(level >= ElsLoadGovernor.LEVEL_LIGHT);
            analyseEveryOther = level >= ElsLoadGovernor.LEVEL_MINIMUM;
        }

        long now = System.nanoTime();
        meter.onFrame(timestamp, glBusyNs + (now - start));
        glBusyNs = 0;
        frameCount++;
        if( now - lastLogTime > 2000000000L ) {
            lastLogTime = now;
            Log.d(TAG, "frames: " + frameCount + ", fps: " + meter.getFps() + ", dropped: " + meter.getDroppedFrames()
                    + ", ms per frame: " + meter.getProcessMs() + ", analysis ms: " + analysisMs + ", tracking: " + trackingStatus
                    + " (" + trackingPoints + " points), correction used: " + correctionFraction
                    + ", " + inputWidth + "x" + inputHeight + " -> " + width + "x" + height);
        }
    }

    /** Frees the stabilization's GL objects. The GL context must be current. */
    private void teardownStabilizationGl() {
        stabilize = false;
        stabilizing = false;
        activeTargetId = -1;
        targetStatus = ElsMotionEstimator.TARGET_NONE;
        if( copyProgram != 0 ) {
            GLES20.glDeleteProgram(copyProgram);
            copyProgram = 0;
        }
        if( analysisProgram != 0 ) {
            GLES20.glDeleteProgram(analysisProgram);
            analysisProgram = 0;
        }
        if( warpProgram != 0 ) {
            GLES20.glDeleteProgram(warpProgram);
            warpProgram = 0;
        }
        if( chromaProgram != 0 ) {
            GLES20.glDeleteProgram(chromaProgram);
            chromaProgram = 0;
        }
        if( ringChromaFramebuffers != null ) {
            GLES20.glDeleteFramebuffers(ringChromaFramebuffers.length, ringChromaFramebuffers, 0);
            ringChromaFramebuffers = null;
        }
        if( ringChromaTextures != null ) {
            GLES20.glDeleteTextures(ringChromaTextures.length, ringChromaTextures, 0);
            ringChromaTextures = null;
        }
        if( ringFramebuffers != null ) {
            GLES20.glDeleteFramebuffers(ringFramebuffers.length, ringFramebuffers, 0);
            ringFramebuffers = null;
        }
        if( ringTextures != null ) {
            GLES20.glDeleteTextures(ringTextures.length, ringTextures, 0);
            ringTextures = null;
        }
        if( analysisFramebuffer != 0 ) {
            GLES20.glDeleteFramebuffers(1, new int[]{analysisFramebuffer}, 0);
            analysisFramebuffer = 0;
        }
        if( analysisTexture != 0 ) {
            GLES20.glDeleteTextures(1, new int[]{analysisTexture}, 0);
            analysisTexture = 0;
        }
        if( gridTexture != 0 ) {
            GLES20.glDeleteTextures(1, new int[]{gridTexture}, 0);
            gridTexture = 0;
            uploadedGrid = null;
        }
        if( readbackBuffers != null ) {
            for(int i = 0; i < READBACK_BUFFERS; i++) {
                if( readbackFences[i] != 0 )
                    GLES30.glDeleteSync(readbackFences[i]);
            }
            GLES30.glDeleteBuffers(READBACK_BUFFERS, readbackBuffers, 0);
            readbackBuffers = null;
            readbackFences = null;
            readbackFrame = null;
        }
        if( gravity != null ) {
            gravity.stop();
            gravity = null;
        }
        if( analysisThread != null ) {
            analysisThread.quitSafely();
            // keep the reference, release() quits it again harmlessly
        }
    }

    private void teardownGl() {
        if( surfaceTexture != null ) {
            surfaceTexture.setOnFrameAvailableListener(null);
        }
        if( inputSurface != null ) {
            inputSurface.release();
            inputSurface = null;
        }
        if( surfaceTexture != null ) {
            surfaceTexture.release();
            surfaceTexture = null;
        }
        if( display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE ) {
            // GL objects can only be deleted while the context is current
            EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context);
            if( program != 0 ) {
                GLES20.glDeleteProgram(program);
                program = 0;
            }
            if( oesTexture != 0 ) {
                GLES20.glDeleteTextures(1, new int[]{oesTexture}, 0);
                oesTexture = 0;
            }
            teardownStabilizationGl();
        }
        if( display != EGL14.EGL_NO_DISPLAY ) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if( eglSurface != EGL14.EGL_NO_SURFACE ) {
                EGL14.eglDestroySurface(display, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if( context != EGL14.EGL_NO_CONTEXT ) {
                EGL14.eglDestroyContext(display, context);
                context = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglReleaseThread();
            display = EGL14.EGL_NO_DISPLAY;
        }
    }

    private static FloatBuffer toFloatBuffer(float[] values) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(values.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        buffer.put(values);
        buffer.position(0);
        return buffer;
    }

    private static int buildProgram(String vertexSource, String fragmentSource) {
        int vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        if( program == 0 )
            throw new RuntimeException("glCreateProgram failed");
        GLES20.glAttachShader(program, vertexShader);
        GLES20.glAttachShader(program, fragmentShader);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if( status[0] != GLES20.GL_TRUE ) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new RuntimeException("shader link failed: " + log);
        }
        GLES20.glDeleteShader(vertexShader);
        GLES20.glDeleteShader(fragmentShader);
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if( shader == 0 )
            throw new RuntimeException("glCreateShader failed");
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if( status[0] != GLES20.GL_TRUE ) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("shader compile failed: " + log);
        }
        return shader;
    }
}
