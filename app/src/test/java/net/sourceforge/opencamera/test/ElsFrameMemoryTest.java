package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsFrameMemory;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Tests the ELS memory choices (Settings > Video > ELS memory). */
public class ElsFrameMemoryTest {
    private static final long MB = ElsFrameMemory.MB;
    private static final long REDMI_12C = 2900000000L; // as the 12C reports its RAM
    private static final long PHONE_8GB = 7700000000L;

    private static final long PHONE_4GB = 3700000000L;

    @Test
    public void autoFollowsTheRam() {
        // 3 GB class (the 12C): less, as Android closed the app with 100 MB of frames at 1440p
        assertEquals(72 * MB, ElsFrameMemory.budget("auto", REDMI_12C));
        assertEquals(104 * MB, ElsFrameMemory.budget("auto", PHONE_4GB));
        assertEquals(320 * MB, ElsFrameMemory.budget("auto", 8200000000L));
        assertEquals(72 * MB, ElsFrameMemory.budget("rubbish", REDMI_12C));
        // the longest lookahead at 1080p still fits in the 12C's Auto (no Quality capture there)
        assertTrue(ElsFrameMemory.need(1920, 1080, 30, ElsFrameMemory.LONGEST_LOOKAHEAD_SECONDS, true) <= 72 * MB);
    }

    @Test
    public void choiceIsCappedByTheRam() {
        // on the 12C at most 72 MB (as Auto), whatever is chosen
        assertEquals(72 * MB, ElsFrameMemory.budget("1024", REDMI_12C));
        assertEquals(72 * MB, ElsFrameMemory.maxBudget(REDMI_12C));
        // a 4 GB phone: 1 GB is allowed (under 45% of its RAM), 2 GB isn't
        assertEquals(1024 * MB, ElsFrameMemory.budget("1024", PHONE_4GB));
        long capped = ElsFrameMemory.budget("2048", PHONE_4GB);
        assertTrue(capped < 2048 * MB && capped >= 1024 * MB);
        // never above 2 GB
        assertEquals(2048 * MB, ElsFrameMemory.budget("2048", 12000000000L));
        assertEquals(2048 * MB, ElsFrameMemory.maxBudget(64000000000L));
        assertTrue(ElsFrameMemory.maxBudget(PHONE_8GB) >= 2048 * MB);
    }

    @Test
    public void needsGrowWithSizeAndFrameRate() {
        long p1440 = ElsFrameMemory.bestNeed(1440, 30);
        long p1440_60 = ElsFrameMemory.bestNeed(1440, 60);
        long k4 = ElsFrameMemory.bestNeed(2160, 30);
        long k4_60 = ElsFrameMemory.bestNeed(2160, 60);
        assertTrue(p1440 < p1440_60 && p1440_60 < k4_60 && p1440 < k4 && k4 < k4_60);
        // what the Settings labels say: 128 MB for 1440p at 30 fps, 512 MB for everything
        assertTrue(p1440 <= 128 * MB);
        assertTrue(p1440_60 <= 256 * MB);
        assertTrue(k4 > 256 * MB && k4_60 <= 512 * MB);
        // 1080p captures at 1440p for the crop (Quality capture): the same need
        assertEquals(p1440, ElsFrameMemory.bestNeed(1080, 30));
    }

    @Test
    public void frameBytes() {
        // luma plus half-size colour: 1.5 bytes a pixel; RGBA: 4
        assertEquals(1920L * 1080L * 3 / 2, ElsFrameMemory.frameBytes(1920, 1080, true));
        assertEquals(1920L * 1080L * 4, ElsFrameMemory.frameBytes(1920, 1080, false));
    }
}
