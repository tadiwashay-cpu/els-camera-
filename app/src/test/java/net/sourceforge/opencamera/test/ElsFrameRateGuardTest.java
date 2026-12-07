package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsFrameRateGuard;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Tests the frame rate guard that lightens ELS's work on a slow phone. */
public class ElsFrameRateGuardTest {
    /** Runs for the given seconds, at cameraFps from the camera of which keptFps are processed.
     *  Returns the level at the end. */
    private static int run(ElsFrameRateGuard guard, double[] time, long[] counts, double seconds, double cameraFps, double keptFps) {
        int level = guard.getLevel();
        double dt = 1.0 / cameraFps;
        double kept = counts[1];
        for(double t = 0; t < seconds; t += dt) {
            time[0] += dt;
            counts[0]++;
            kept += keptFps / cameraFps;
            counts[1] = (long)kept;
            level = guard.update(counts[0], counts[1], time[0]);
        }
        return level;
    }

    @Test
    public void keepingUpStaysNormal() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        assertEquals(ElsFrameRateGuard.LEVEL_NORMAL, run(guard, new double[1], new long[2], 20, 30, 30));
    }

    @Test
    public void cameraSlowingInLowLightIsNotDropping() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        double[] time = new double[1];
        long[] counts = new long[2];
        run(guard, time, counts, 5, 30, 30);
        // the camera itself drops to 15 fps in the dark, and every frame is still processed
        assertEquals(ElsFrameRateGuard.LEVEL_NORMAL, run(guard, time, counts, 10, 15, 15));
    }

    @Test
    public void fallingBehindStepsDown() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        double[] time = new double[1];
        long[] counts = new long[2];
        // the screenshot: about 11 of 30 frames a second
        int level = run(guard, time, counts, 5, 30, 11);
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, level);
        // still behind after lightening: the capture size is too big for the phone
        level = run(guard, time, counts, 3, 30, 20);
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTEST, level);
    }

    @Test
    public void lighterIsEnoughStaysThere() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        double[] time = new double[1];
        long[] counts = new long[2];
        run(guard, time, counts, 8, 30, 30);
        // slow (past the startup) until the guard lightens the work (which takes effect at once
        // on the phone)
        run(guard, time, counts, 3.2, 30, 20);
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, guard.getLevel());
        assertTrue(guard.neededLowerLevel());
        // lighter work keeps up: no further step, and no stepping back
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 20, 30, 30));
    }

    @Test
    public void slowStartupIsTakenBack() {
        // the Redmi 12C logs at 1080p: about 3 slow seconds at the start of every recording
        // (shaders, memory, the processors speeding up), then 30 fps with time to spare
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        guard.setExpectedFps(30);
        double[] time = new double[1];
        long[] counts = new long[2];
        run(guard, time, counts, 4.2, 30, 18);
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, guard.getLevel());
        assertFalse(guard.neededLowerLevel()); // not known yet
        assertEquals(ElsFrameRateGuard.LEVEL_NORMAL, run(guard, time, counts, 20, 30, 30));
        assertFalse(guard.neededLowerLevel());
    }

    @Test
    public void slowAgainAfterTakingBackIsLearned() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        double[] time = new double[1];
        long[] counts = new long[2];
        run(guard, time, counts, 4.2, 30, 18);
        assertEquals(ElsFrameRateGuard.LEVEL_NORMAL, run(guard, time, counts, 6, 30, 30));
        // the normal work is too much once running: down again, and this time for good
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 3, 30, 22));
        assertTrue(guard.neededLowerLevel());
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 20, 30, 30));
    }

    @Test
    public void slowStartupThatNeverKeepsUpWellIsDecided() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        double[] time = new double[1];
        long[] counts = new long[2];
        run(guard, time, counts, 4.2, 30, 18);
        // just keeping up (94%), never well: stays lighter, and after a while that is known
        run(guard, time, counts, 4, 30, 28.2);
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, guard.getLevel());
        assertFalse(guard.neededLowerLevel());
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 25, 30, 28.2));
        assertTrue(guard.neededLowerLevel());
        // too late to go back now
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 10, 30, 30));
    }

    @Test
    public void beginsLighterAndStepsUpOnceRunning() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        guard.setExpectedFps(30);
        guard.beginLighter();
        double[] time = new double[1];
        long[] counts = new long[2];
        // the slow start, kept up with at the lighter level
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 4, 30, 28));
        // once running (the 12C at night: about 29.6 fps from a camera fixed at 30)
        assertEquals(ElsFrameRateGuard.LEVEL_NORMAL, run(guard, time, counts, 20, 29.6, 29.6));
        assertFalse(guard.neededLowerLevel());
    }

    @Test
    public void beginsLighterAndStaysIfNeverRunningWell() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        guard.beginLighter();
        double[] time = new double[1];
        long[] counts = new long[2];
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 20, 30, 28.2));
        assertFalse(guard.neededLowerLevel());
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 15, 30, 28.2));
        assertTrue(guard.neededLowerLevel());
    }

    @Test
    public void beginLighterDoesNothingWhenAlreadyLighter() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        guard.startAt(ElsFrameRateGuard.LEVEL_LIGHTER);
        guard.beginLighter();
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, new double[1], new long[2], 20, 30, 30));
        assertFalse(guard.neededLowerLevel());
    }

    @Test
    public void slowStartupGoesBackOnlyToTheStartLevel() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        guard.startAt(ElsFrameRateGuard.LEVEL_LIGHTER);
        double[] time = new double[1];
        long[] counts = new long[2];
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTEST, run(guard, time, counts, 4.2, 30, 18));
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, time, counts, 20, 30, 30));
        assertFalse(guard.neededLowerLevel());
    }

    @Test
    public void startsLighterWhenAlreadyKnown() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        guard.startAt(ElsFrameRateGuard.LEVEL_LIGHTER);
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, guard.getLevel());
        // keeps up from the first frame: stays there, never back to normal
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, new double[1], new long[2], 10, 30, 30));
    }

    @Test
    public void briefHiccupIsIgnored() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        double[] time = new double[1];
        long[] counts = new long[2];
        run(guard, time, counts, 5, 30, 30);
        run(guard, time, counts, 1, 30, 15); // one slow second
        assertEquals(ElsFrameRateGuard.LEVEL_NORMAL, run(guard, time, counts, 5, 30, 30));
    }

    @Test
    public void steadyRateKeptUpStaysNormal() {
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        guard.setExpectedFps(30);
        assertEquals(ElsFrameRateGuard.LEVEL_NORMAL, run(guard, new double[1], new long[2], 20, 30, 30));
    }

    @Test
    public void cameraHeldBackBySlowProcessingStepsDown() {
        // the Redmi 12C log at 1440p: the camera fixed at 30 fps, but only about 27 frames a
        // second both arrive and get processed, as the camera has nowhere to put the rest
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        guard.setExpectedFps(30);
        assertEquals(ElsFrameRateGuard.LEVEL_LIGHTER, run(guard, new double[1], new long[2], 5, 27, 27));
    }

    @Test
    public void varyingRateIsNotJudgedByTheFixedOne() {
        // without a fixed rate (low light may slow the camera), 27 of 27 is keeping up
        ElsFrameRateGuard guard = new ElsFrameRateGuard();
        assertEquals(ElsFrameRateGuard.LEVEL_NORMAL, run(guard, new double[1], new long[2], 20, 27, 27));
    }
}
