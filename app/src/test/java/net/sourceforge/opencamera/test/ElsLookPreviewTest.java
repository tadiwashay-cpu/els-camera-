package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsLookPreview;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Tests the colour matrix that previews a look on the camera screen. */
public class ElsLookPreviewTest {
    private static final float E = 0.002f;

    @Test
    public void noLookNoFilter() {
        assertNull(ElsLookPreview.matrix(1.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f));
    }

    @Test
    public void saturationKeepsGreys() {
        float[] m = ElsLookPreview.matrix(1.3f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f);
        assertNotNull(m);
        float[] grey = ElsLookPreview.apply(m, 0.4f, 0.4f, 0.4f);
        assertEquals(0.4f, grey[0], E);
        assertEquals(0.4f, grey[1], E);
        assertEquals(0.4f, grey[2], E);
        // a dull red gets redder
        float[] red = ElsLookPreview.apply(m, 0.6f, 0.4f, 0.4f);
        assertTrue(red[0] - red[1] > 0.2f + 0.05f);
    }

    @Test
    public void contrastPivotsOnMiddleGrey() {
        float[] m = ElsLookPreview.matrix(1.0f, 0.0f, 1.2f, 0.0f, 0.0f, 0.0f);
        assertEquals(0.5f, ElsLookPreview.apply(m, 0.5f, 0.5f, 0.5f)[0], E);
        assertEquals(0.5f + 0.2f * 1.2f, ElsLookPreview.apply(m, 0.7f, 0.7f, 0.7f)[0], E);
        // the tone curve's S adds to it, its flattening takes away
        float[] s = ElsLookPreview.matrix(1.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.3f);
        assertTrue(ElsLookPreview.apply(s, 0.7f, 0.7f, 0.7f)[0] > 0.7f);
        float[] flat = ElsLookPreview.matrix(1.0f, 0.0f, 1.0f, 0.0f, 0.0f, -0.3f);
        assertTrue(ElsLookPreview.apply(flat, 0.7f, 0.7f, 0.7f)[0] < 0.7f);
    }

    @Test
    public void warmthMovesAlongBlueAmber() {
        float[] m = ElsLookPreview.matrix(1.0f, 0.0f, 1.0f, 0.02f, 0.0f, 0.0f);
        float[] c = ElsLookPreview.apply(m, 0.5f, 0.5f, 0.5f);
        assertEquals(0.52f, c[0], E);
        assertEquals(0.50f, c[1], E);
        assertEquals(0.48f, c[2], E);
        // tint: + is more magenta (less green)
        float[] t = ElsLookPreview.apply(ElsLookPreview.matrix(1.0f, 0.0f, 1.0f, 0.0f, 0.02f, 0.0f), 0.5f, 0.5f, 0.5f);
        assertEquals(0.48f, t[1], E);
    }

    @Test
    public void alphaIsKept() {
        float[] m = ElsLookPreview.matrix(1.1f, 0.2f, 1.04f, 0.01f, 0.0f, 0.3f);
        assertEquals(20, m.length);
        assertEquals(1.0f, m[18], 0.0f);
        assertEquals(0.0f, m[15] + m[16] + m[17] + m[19], 0.0f);
    }
}
