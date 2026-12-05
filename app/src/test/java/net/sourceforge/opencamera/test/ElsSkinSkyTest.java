package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsSkinSky;

import org.junit.Test;

import static org.junit.Assert.assertTrue;

/** Tests ELS Phase 9's skin and sky masks on typical colours. */
public class ElsSkinSkyTest {
    private static float skin(int r, int g, int b) {
        return ElsSkinSky.skin(r / 255.0f, g / 255.0f, b / 255.0f);
    }

    private static float sky(int r, int g, int b) {
        return ElsSkinSky.sky(r / 255.0f, g / 255.0f, b / 255.0f);
    }

    @Test
    public void skinTonesLightToDark() {
        int[][] tones = {
                {240, 200, 180}, // pale
                {224, 172, 140}, // light
                {198, 134, 98}, // medium
                {170, 110, 80}, // tan
                {110, 70, 50}, // dark
                {70, 45, 35}, // very dark
                {130, 80, 55}, // dark skin in warm light
        };
        for(int[] t : tones) {
            float s = skin(t[0], t[1], t[2]);
            assertTrue("skin " + t[0] + "," + t[1] + "," + t[2] + ": " + s, s > 0.6f);
            assertTrue("not sky", sky(t[0], t[1], t[2]) == 0.0f);
        }
    }

    @Test
    public void notSkin() {
        int[][] others = {
                {128, 128, 128}, // grey wall
                {80, 130, 50}, // grass
                {200, 40, 40}, // red shirt
                {110, 160, 230}, // sky
                {20, 15, 12}, // nearly black
                {250, 245, 240}, // nearly white
        };
        for(int[] o : others) {
            float s = skin(o[0], o[1], o[2]);
            assertTrue("not skin " + o[0] + "," + o[1] + "," + o[2] + ": " + s, s < 0.1f);
        }
        // sand is close to skin; it should at most be caught a little
        assertTrue(skin(210, 185, 140) < 0.5f);
    }

    @Test
    public void skies() {
        int[][] skies = {
                {110, 160, 230}, // blue sky
                {170, 200, 235}, // pale sky
                {60, 110, 200}, // deep sky
        };
        for(int[] s : skies) {
            float v = sky(s[0], s[1], s[2]);
            assertTrue("sky " + s[0] + "," + s[1] + "," + s[2] + ": " + v, v > 0.6f);
        }
        assertTrue(sky(128, 128, 128) == 0.0f); // grey cloud
        assertTrue(sky(80, 130, 50) == 0.0f); // grass
        assertTrue(sky(20, 30, 60) == 0.0f); // dark blue at night: too dark to be sky
    }
}
