package net.sourceforge.opencamera.cameracontroller;

/** ELS Phase 3: an approximation of a colour look (ElsRenderer's output shader) as a 4x5 colour
 *  matrix, so the camera screen can show the look before recording (as an
 *  android.graphics.ColorMatrixColorFilter on the preview).
 *
 *  A matrix can only do the linear part: white balance (warmth, tint), saturation with an
 *  average vibrance, and contrast with the tone curve's slope at middle grey. What depends on the
 *  picture itself (adaptive light, local tone, skin and sky, highlight roll-off, sharpening, noise
 *  reduction) isn't shown: the recording looks like this, and a little better.
 *
 *  Plain Java so it can be unit tested on a PC.
 */
public class ElsLookPreview {
    /** Rec. 709 luma, as the shader. */
    private static final float WR = 0.2126f, WG = 0.7152f, WB = 0.0722f;
    /** Vibrance lifts dull colours more than strong ones (by 1 - 2 x chroma, at least 0): this
     *  is its share for a typical scene's colours. */
    static final float TYPICAL_VIBRANCE_SHARE = 0.6f;
    /** The tone curve's S-curve (c * c * (3 - 2c)) is 1.5 times as steep at middle grey. */
    private static final float S_CURVE_SLOPE = 1.5f;

    /**
     * @return The 4x5 colour matrix (row by row, offsets in 0-255, as android.graphics.ColorMatrix),
     *         or null if the look doesn't visibly change colours.
     */
    public static float[] matrix(float sat, float vib, float contrast, float warm, float tint, float tone) {
        float amount = sat + vib * TYPICAL_VIBRANCE_SHARE;
        float k = contrast * (1.0f + (S_CURVE_SLOPE - 1.0f) * tone);
        if( Math.abs(amount - 1.0f) < 0.005f && Math.abs(k - 1.0f) < 0.005f && Math.abs(warm) < 0.001f && Math.abs(tint) < 0.001f )
            return null;
        // saturation: c' = luma + amount * (c - luma)
        float[][] s = new float[3][3];
        float[] w = {WR, WG, WB};
        for(int i = 0; i < 3; i++) {
            for(int j = 0; j < 3; j++)
                s[i][j] = (1.0f - amount) * w[j] + (i == j ? amount : 0.0f);
        }
        // white balance first (an offset), then saturation, then contrast about middle grey
        float[] wb = {warm, -tint, -warm};
        float[] m = new float[20];
        for(int i = 0; i < 3; i++) {
            float offset = 0.0f;
            for(int j = 0; j < 3; j++) {
                m[i * 5 + j] = k * s[i][j];
                offset += s[i][j] * wb[j];
            }
            m[i * 5 + 4] = 255.0f * (k * offset + 0.5f * (1.0f - k));
        }
        m[18] = 1.0f; // alpha unchanged
        return m;
    }

    /** Applies matrix (from matrix()) to an RGB colour in 0-1, clamped; for the tests. */
    public static float[] apply(float[] m, float r, float g, float b) {
        float[] in = {r, g, b};
        float[] out = new float[3];
        for(int i = 0; i < 3; i++) {
            float v = m[i * 5 + 4] / 255.0f;
            for(int j = 0; j < 3; j++)
                v += m[i * 5 + j] * in[j];
            out[i] = Math.max(0.0f, Math.min(1.0f, v));
        }
        return out;
    }
}
