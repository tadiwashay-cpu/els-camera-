package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsLocalTone;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Tests ELS Phase 9's local brightness on synthetic grey frames. */
public class ElsLocalToneTest {
    private static final int W = 640, H = 360;

    private interface Scene {
        int at(int x, int y);
    }

    private static byte[] frame(Scene scene) {
        byte[] luma = new byte[W * H];
        for(int y = 0; y < H; y++)
            for(int x = 0; x < W; x++)
                luma[y * W + x] = (byte)Math.max(0, Math.min(255, scene.at(x, y)));
        return luma;
    }

    /** Ground in shadow (bottom half) under a bright sky (top half). Row 0 is the bottom. */
    private static final Scene SHADOWED_GROUND = (x, y) -> y < H / 2 ? 30 : 200;

    @Test
    public void evenSceneIsLeftAlone() {
        ElsLocalTone local = new ElsLocalTone();
        local.measure(frame((x, y) -> 110), W, H);
        assertEquals(1.0f, local.gainAt(0.5f, 0.5f, 110 / 255.0f), 0.03f);
        assertEquals(1.0f, local.gainAt(0.1f, 0.9f, 110 / 255.0f), 0.03f);
    }

    @Test
    public void shadowIsLiftedAndSkyHeld() {
        ElsLocalTone local = new ElsLocalTone();
        local.measure(frame(SHADOWED_GROUND), W, H);
        float ground = local.gainAt(0.5f, 0.2f, 30 / 255.0f);
        float sky = local.gainAt(0.5f, 0.8f, 200 / 255.0f);
        assertTrue("ground gain " + ground, ground > 1.3f);
        assertTrue("ground gain " + ground, ground <= 1.8f + 0.01f);
        assertTrue("sky gain " + sky, sky <= 1.0f && sky > 0.85f);
        // the sky isn't blown out by the lift
        assertTrue(200 * sky <= 200.5f);
    }

    @Test
    public void noHaloAtTheEdge() {
        // just below the horizon (same cell rows as the sky), a dark pixel is still lifted and a
        // bright pixel next to it is not: each looks up its own brightness level
        ElsLocalTone local = new ElsLocalTone();
        local.measure(frame(SHADOWED_GROUND), W, H);
        float y = 0.5f; // the horizon
        float dark = local.gainAt(0.5f, y, 30 / 255.0f);
        float bright = local.gainAt(0.5f, y, 200 / 255.0f);
        assertTrue("dark " + dark, dark > 1.3f);
        assertTrue("bright " + bright, bright <= 1.0f);
    }

    @Test
    public void nearlyBlackIsNotLifted() {
        // a night scene: black areas next to a lit window. Lifting the black would mostly show noise
        ElsLocalTone local = new ElsLocalTone();
        local.measure(frame((x, y) -> x < W / 2 ? 3 : 120), W, H);
        float black = local.gainAt(0.2f, 0.5f, 3 / 255.0f);
        assertTrue("black " + black, black < 1.05f);
    }

    @Test
    public void changesAreEased() {
        ElsLocalTone local = new ElsLocalTone();
        byte[] even = frame((x, y) -> 30); // all in shade: nothing to lift relative to the rest
        byte[] shadowed = frame(SHADOWED_GROUND);
        local.measure(even, W, H);
        float before = local.gainAt(0.5f, 0.2f, 30 / 255.0f);
        local.measure(shadowed, W, H);
        float once = local.gainAt(0.5f, 0.2f, 30 / 255.0f);
        for(int i = 0; i < 40; i++)
            local.measure(shadowed, W, H);
        float settled = local.gainAt(0.5f, 0.2f, 30 / 255.0f);
        assertTrue("one frame moves only part way: " + before + " " + once + " " + settled,
                once - before < 0.3f * (settled - before));
        assertTrue(settled > once);
    }

    @Test
    public void gridLayout() {
        ElsLocalTone local = new ElsLocalTone();
        assertNull(local.getGrid());
        local.measure(frame(SHADOWED_GROUND), W, H);
        assertEquals(ElsLocalTone.GRID_WIDTH * ElsLocalTone.GRID_HEIGHT, local.getGrid().length);
        assertEquals(128, ElsLocalTone.GRID_WIDTH);
        assertEquals(9, ElsLocalTone.GRID_HEIGHT);
    }

    @Test
    public void fastEnough() {
        ElsLocalTone local = new ElsLocalTone();
        byte[] f = frame(SHADOWED_GROUND);
        for(int i = 0; i < 20; i++)
            local.measure(f, W, H);
        long start = System.nanoTime();
        int n = 50;
        for(int i = 0; i < n; i++)
            local.measure(f, W, H);
        double ms = (System.nanoTime() - start) / 1.0e6 / n;
        // a PC is several times faster than the phone's small cores; the phone has about 30 ms
        assertTrue("measure took " + ms + " ms", ms < 3.0);
    }
}
