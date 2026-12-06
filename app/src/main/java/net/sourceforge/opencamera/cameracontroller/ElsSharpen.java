package net.sourceforge.opencamera.cameracontroller;

import java.util.Locale;

/** ELS: sharpening that only touches texture (the Signature look).
 *
 *  Phone cameras sharpen everything the same: flat areas get crunchy noise, skin looks rough,
 *  and strong edges get bright and dark halos. This sharpens only where there is real texture
 *  (foliage, fabric, hair, text), and:
 *  - not flat areas, where the only detail is noise (the local range under FLAT_LOW);
 *  - less on strong edges, which are already crisp (from EDGE_LOW), and never far past the
 *    pixels around them (OVERSHOOT), so there are no halos;
 *  - less on skin and none on sky (the masks from ElsSkinSky), applied in the shader.
 *  It works on brightness only, so it adds no colour fringes.
 *
 *  The shader reuses the four neighbours the halo removal already reads, so it costs no extra
 *  texture reads. detail() is the same maths in Java, for the unit tests.
 */
public class ElsSharpen {
    /** Local range (max - min of the four neighbours) below which an area counts as flat. */
    public static final float FLAT_LOW = 0.03f;
    /** ... and above which it gets the full sharpening. */
    public static final float FLAT_HIGH = 0.08f;
    /** Strong edges: from EDGE_LOW the sharpening eases off, by EDGE_EASE at EDGE_HIGH. */
    public static final float EDGE_LOW = 0.25f;
    public static final float EDGE_HIGH = 0.5f;
    public static final float EDGE_EASE = 0.6f;
    /** How far past the neighbours' range sharpening may push a pixel, as a share of the range. */
    public static final float OVERSHOOT = 0.1f;
    /** Skin gets this share of the sharpening, sky none. */
    public static final float SKIN_KEEP = 0.3f;
    public static final float SKY_KEEP = 0.0f;

    private static String f(float v) {
        return String.format(Locale.US, "%.4f", v);
    }

    /** GLSL: the brightness change for pixel y, with its four neighbours' mean, min and max. */
    public static final String FUNCTION =
            "float elsSharpen(float y, float avg, float mn, float mx) {\n" +
            "    float range = mx - mn;\n" +
            "    float w = smoothstep(" + f(FLAT_LOW) + ", " + f(FLAT_HIGH) + ", range)\n" +
            "            * (1.0 - " + f(EDGE_EASE) + " * smoothstep(" + f(EDGE_LOW) + ", " + f(EDGE_HIGH) + ", range));\n" +
            "    float s = clamp(y + (y - avg) * w, min(y, mn - " + f(OVERSHOOT) + " * range), max(y, mx + " + f(OVERSHOOT) + " * range));\n" +
            "    return s - y;\n" +
            "}\n";

    /** GLSL, after the skin and sky masks: adds the sharpening (sd, scaled by uSharpen). */
    public static final String APPLY =
            "    // texture-only sharpening (Signature look), less on skin, none on sky\n" +
            "    c += sd * mix(1.0, " + f(SKIN_KEEP) + ", skin) * mix(1.0, " + f(SKY_KEEP) + ", sky);\n";

    private static float smoothstep(float e0, float e1, float x) {
        float t = Math.max(0.0f, Math.min(1.0f, (x - e0) / (e1 - e0)));
        return t * t * (3.0f - 2.0f * t);
    }

    /** As the shader's elsSharpen(): the brightness change for pixel y with neighbours l, r, u, d. */
    public static float detail(float y, float l, float r, float u, float d) {
        float avg = 0.25f * (l + r + u + d);
        float mn = Math.min(Math.min(l, r), Math.min(u, d));
        float mx = Math.max(Math.max(l, r), Math.max(u, d));
        float range = mx - mn;
        float w = smoothstep(FLAT_LOW, FLAT_HIGH, range) * (1.0f - EDGE_EASE * smoothstep(EDGE_LOW, EDGE_HIGH, range));
        float s = y + (y - avg) * w;
        // never pulled back towards the neighbours: that's the halo removal's job, done before
        s = Math.max(Math.min(y, mn - OVERSHOOT * range), Math.min(Math.max(y, mx + OVERSHOOT * range), s));
        return s - y;
    }
}
