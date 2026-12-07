package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsDeviceCheck;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/** Tests what ELS turns on for a phone's hardware. */
public class ElsDeviceCheckTest {
    private static final long REDMI_12C = 2900000000L;
    private static final int GLES_32 = 0x30002, GLES_20 = 0x20000;
    private static final int FULL_LEVEL = 1, LEGACY = 2;

    @Test
    public void redmi12CGetsEverything() {
        assertEquals(ElsDeviceCheck.FULL, ElsDeviceCheck.tier(REDMI_12C, GLES_32, FULL_LEVEL));
        assertNull(ElsDeviceCheck.reason(REDMI_12C, GLES_32, FULL_LEVEL));
    }

    @Test
    public void twoGbPhoneGetsColourOnly() {
        assertEquals(ElsDeviceCheck.COLOUR_ONLY, ElsDeviceCheck.tier(1850000000L, GLES_32, FULL_LEVEL));
        assertNotNull(ElsDeviceCheck.reason(1850000000L, GLES_32, FULL_LEVEL));
    }

    @Test
    public void legacyCameraGetsColourOnly() {
        assertEquals(ElsDeviceCheck.COLOUR_ONLY, ElsDeviceCheck.tier(6000000000L, GLES_32, LEGACY));
    }

    @Test
    public void noOpenGlEs3MeansNoEls() {
        assertEquals(ElsDeviceCheck.NONE, ElsDeviceCheck.tier(6000000000L, GLES_20, FULL_LEVEL));
        assertNotNull(ElsDeviceCheck.reason(6000000000L, GLES_20, FULL_LEVEL));
    }

    @Test
    public void unknownsDontLimit() {
        assertEquals(ElsDeviceCheck.FULL, ElsDeviceCheck.tier(0, 0, -1));
    }
}
