package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsToneAdapter;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Tests ELS Phase 9's adaptive brightness on synthetic grey frames. */
public class ElsToneTest {
    private static final int W = 640, H = 360;

    /** A frame whose pixels spread evenly between lo and hi (0-255). */
    private static byte[] frame(int lo, int hi) {
        byte[] luma = new byte[W * H];
        for(int i = 0; i < luma.length; i++) {
            int v = lo + (int)((long)(hi - lo) * (i % 997) / 996);
            luma[i] = (byte)v;
        }
        return luma;
    }

    private static final long FRAME_NS = 33333333L;

    @Test
    public void normalSceneIsLeftAlone() {
        ElsToneAdapter tone = new ElsToneAdapter();
        tone.measure(frame(0, 215), W, H); // middle about 0.42
        tone.update(0);
        assertEquals(1.0f, tone.getGamma(), 0.05f);
        assertEquals(0.0f, tone.getBlack(), 0.001f);
    }

    @Test
    public void darkSceneIsLiftedPartWay() {
        ElsToneAdapter tone = new ElsToneAdapter();
        tone.measure(frame(0, 80), W, H); // a night scene: middle about 0.16
        tone.update(0);
        float g = tone.getGamma();
        assertTrue("dark scene should be brightened, gamma " + g, g < 0.9f);
        assertTrue("but not past the limit, gamma " + g, g >= 0.72f - 1e-4f);
        // middle grey after the curve: brighter, but still darker than a day scene
        double mid = Math.pow(0.16, g);
        assertTrue("mid " + mid, mid > 0.2 && mid < 0.42);
    }

    @Test
    public void nearlyBlackSceneIsLiftedLess() {
        ElsToneAdapter tone = new ElsToneAdapter();
        tone.measure(frame(0, 18), W, H);
        tone.update(0);
        assertTrue(tone.getGamma() >= 0.85f - 1e-4f);
    }

    @Test
    public void greyFloorIsPulledToBlack() {
        ElsToneAdapter tone = new ElsToneAdapter();
        tone.measure(frame(40, 230), W, H); // milky: nothing darker than about 0.16
        tone.update(0);
        assertEquals(0.06f, tone.getBlack(), 0.001f); // limited to a little
    }

    @Test
    public void brightSceneIsDarkenedOnlySlightly() {
        ElsToneAdapter tone = new ElsToneAdapter();
        tone.measure(frame(120, 255), W, H);
        tone.update(0);
        assertTrue(tone.getGamma() > 1.0f && tone.getGamma() <= 1.08f + 1e-4f);
    }

    /** Frames to move most of the way (90%) from one scene's setting to another's. */
    private static int framesToSettle(ElsToneAdapter tone, byte[] from, byte[] to) {
        tone.reset();
        tone.measure(from, W, H);
        long t = 0;
        tone.update(t);
        float start = tone.getGamma();
        tone.measure(to, W, H);
        // the target for the new scene
        ElsToneAdapter probe = new ElsToneAdapter();
        probe.measure(to, W, H);
        probe.update(0);
        float end = probe.getGamma();
        for(int n = 1; n < 1000; n++) {
            t += FRAME_NS;
            tone.update(t);
            if( Math.abs(tone.getGamma() - end) <= 0.1f * Math.abs(end - start) )
                return n;
        }
        return 1000;
    }

    @Test
    public void adaptsFasterToBrightThanToDark() {
        ElsToneAdapter tone = new ElsToneAdapter();
        byte[] dark = frame(0, 80), bright = frame(0, 215);
        int to_bright_scene = framesToSettle(tone, dark, bright);
        int to_dark_scene = framesToSettle(tone, bright, dark);
        // walking out into daylight: settles in well under a second
        assertTrue("to bright " + to_bright_scene, to_bright_scene < 30);
        // walking into a dark room: takes a few seconds, like the eye
        assertTrue("to dark " + to_dark_scene, to_dark_scene > 60 && to_dark_scene < 200);
    }

    @Test
    public void noFramesMeansNoChange() {
        ElsToneAdapter tone = new ElsToneAdapter();
        tone.update(0);
        tone.update(FRAME_NS);
        assertEquals(1.0f, tone.getGamma(), 0.0f);
        assertEquals(0.0f, tone.getBlack(), 0.0f);
    }
}
