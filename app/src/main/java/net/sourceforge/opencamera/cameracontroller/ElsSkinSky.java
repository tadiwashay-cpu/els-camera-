package net.sourceforge.opencamera.cameracontroller;

import java.util.Locale;

/** ELS Phase 9: skin and sky protection, without a neural network.
 *
 *  Soft masks from colour alone:
 *  - Skin: every skin tone, light or dark, has nearly the same hue (between red and yellow); what
 *    differs is brightness. So skin is a hue close to that direction, moderately colourful for its
 *    brightness, and not too dark or too bright. Skin is kept out of saturation, contrast and
 *    tone-curve boosts, and warmed very slightly.
 *  - Sky: a blue hue, fairly bright. It gets a little more colour and is deepened slightly.
 *  The frame's position isn't used, as which way is up depends on how the phone is held.
 *
 *  Kept gentle, so wood or a blue shirt taken for skin or sky doesn't look wrong. The same
 *  maths runs in the shader (see SHADER) and here, where it can be tested.
 */
public class ElsSkinSky {
    /** Skin hue in the (Cb, Cr) plane, about 124 degrees. */
    static final float SKIN_DIR_CB = -0.559f, SKIN_DIR_CR = 0.829f;
    static final float SKIN_HUE_LO = 0.90f, SKIN_HUE_HI = 0.975f;
    /** Sky hue, about -36 degrees. */
    static final float SKY_DIR_CB = 0.809f, SKY_DIR_CR = -0.588f;
    static final float SKY_HUE_LO = 0.90f, SKY_HUE_HI = 0.97f;

    /** How much of a saturation, contrast or tone-curve change skin keeps. */
    public static final float SKIN_KEEP_SAT = 0.3f;
    public static final float SKIN_KEEP_CONTRAST = 0.4f;
    public static final float SKIN_KEEP_TONE = 0.4f;
    public static final float SKIN_WARM_R = 0.008f, SKIN_WARM_B = 0.006f;
    public static final float SKY_SAT = 0.10f;
    public static final float SKY_DEEPEN = 0.03f;

    private static float smoothstep(float a, float b, float x) {
        float t = Math.max(0.0f, Math.min(1.0f, (x - a) / (b - a)));
        return t * t * (3.0f - 2.0f * t);
    }

    private static float luma(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    /** Skin mask (0-1) for a colour (0-1, gamma-encoded). */
    public static float skin(float r, float g, float b) {
        float y = luma(r, g, b);
        float cb = (b - y) * 0.564f, cr = (r - y) * 0.713f;
        float len = (float)Math.sqrt(cb * cb + cr * cr);
        float hue = (cb * SKIN_DIR_CB + cr * SKIN_DIR_CR) / Math.max(len, 1e-4f);
        float rel = len / Math.max(y, 0.02f);
        return smoothstep(SKIN_HUE_LO, SKIN_HUE_HI, hue)
                * smoothstep(0.06f, 0.12f, rel) * (1.0f - smoothstep(0.45f, 0.6f, rel))
                * smoothstep(0.05f, 0.15f, y) * (1.0f - smoothstep(0.9f, 0.98f, y));
    }

    /** Sky mask (0-1) for a colour (0-1, gamma-encoded). */
    public static float sky(float r, float g, float b) {
        float y = luma(r, g, b);
        float cb = (b - y) * 0.564f, cr = (r - y) * 0.713f;
        float len = (float)Math.sqrt(cb * cb + cr * cr);
        float hue = (cb * SKY_DIR_CB + cr * SKY_DIR_CR) / Math.max(len, 1e-4f);
        float rel = len / Math.max(y, 0.02f);
        return smoothstep(SKY_HUE_LO, SKY_HUE_HI, hue) * smoothstep(0.08f, 0.15f, rel) * smoothstep(0.3f, 0.45f, y);
    }

    private static String f(float v) {
        return String.format(Locale.US, "%.4f", v);
    }

    /** Shader code: from c (after white balance and brightness) makes float skin and sky,
     *  scaled by the uniform uSkinSky. */
    public static final String SHADER =
            "    // Phase 9 skin and sky: soft masks from colour (see ElsSkinSky)\n" +
            "    float skin = 0.0;\n" +
            "    float sky = 0.0;\n" +
            "    if (uSkinSky > 0.0) {\n" +
            "        float my = dot(c, vec3(0.2126, 0.7152, 0.0722));\n" +
            "        vec2 cbcr = vec2((c.b - my) * 0.564, (c.r - my) * 0.713);\n" +
            "        float len = length(cbcr);\n" +
            "        vec2 dir = cbcr / max(len, 0.0001);\n" +
            "        float rel = len / max(my, 0.02);\n" +
            "        skin = smoothstep(" + f(SKIN_HUE_LO) + ", " + f(SKIN_HUE_HI) + ", dot(dir, vec2(" + f(SKIN_DIR_CB) + ", " + f(SKIN_DIR_CR) + ")))\n" +
            "             * smoothstep(0.06, 0.12, rel) * (1.0 - smoothstep(0.45, 0.6, rel))\n" +
            "             * smoothstep(0.05, 0.15, my) * (1.0 - smoothstep(0.9, 0.98, my)) * uSkinSky;\n" +
            "        sky = smoothstep(" + f(SKY_HUE_LO) + ", " + f(SKY_HUE_HI) + ", dot(dir, vec2(" + f(SKY_DIR_CB) + ", " + f(SKY_DIR_CR) + ")))\n" +
            "             * smoothstep(0.08, 0.15, rel) * smoothstep(0.3, 0.45, my) * uSkinSky;\n" +
            "    }\n";
}
