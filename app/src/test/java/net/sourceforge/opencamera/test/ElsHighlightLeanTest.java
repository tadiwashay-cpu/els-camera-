package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsHighlightLean;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** Tests leaning the exposure darker to keep highlights in contrasty scenes. */
public class ElsHighlightLeanTest {
    private static final int W = 320, H = 180;

    /** A scene with its top `skyRows` rows at `sky` and the rest at `ground` (linear light, 1 is
     *  the brightest the camera records without the lean), as the camera's grey copy would show it
     *  leaned `steps` thirds of a stop darker. */
    private static byte[] frame(int skyRows, double sky, double ground, int steps) {
        byte[] luma = new byte[W * H];
        double exposure = Math.pow(2.0, -steps / 3.0);
        for(int y = 0; y < H; y++) {
            double linear = (y < skyRows ? sky : ground) * exposure;
            int v = (int)Math.round(255.0 * Math.pow(Math.min(1.0, linear), 1.0 / 2.2));
            for(int x = 0; x < W; x++)
                luma[y * W + x] = (byte)v;
        }
        return luma;
    }

    /** Runs a scene at 30 fps for the given seconds, with the camera following the lean at once.
     *  Returns the lean at the end. */
    private static int run(ElsHighlightLean lean, double[] time, double seconds, int skyRows, double sky, double ground) {
        int steps = lean.getSteps();
        for(double t = 0; t < seconds; t += 1.0 / 30.0) {
            time[0] += 1.0 / 30.0;
            steps = lean.update(frame(skyRows, sky, ground, steps), W, H, time[0]);
        }
        return steps;
    }

    @Test
    public void contrastySceneLeansDarker() {
        // a white sky over a street: the sky stays clipped even two thirds of a stop darker
        ElsHighlightLean lean = new ElsHighlightLean();
        double[] time = new double[1];
        assertEquals(0, run(lean, time, 0.8, 30, 3.0, 0.12));
        assertEquals(1, run(lean, time, 0.5, 30, 3.0, 0.12));
        // the camera's exposure settles before the next step
        assertEquals(1, run(lean, time, 1.5, 30, 3.0, 0.12));
        assertEquals(2, run(lean, time, 2.0, 30, 3.0, 0.12));
        // never more than that
        assertEquals(ElsHighlightLean.MAX_STEPS, run(lean, time, 10, 30, 3.0, 0.12));
    }

    @Test
    public void stopsOnceTheHighlightsAreKept() {
        // a sky just over the top: a third of a stop keeps it, and that is where it stays
        ElsHighlightLean lean = new ElsHighlightLean();
        double[] time = new double[1];
        assertEquals(1, run(lean, time, 20, 30, 1.15, 0.12));
    }

    @Test
    public void goesBackWhenTheHighlightsLeave() {
        ElsHighlightLean lean = new ElsHighlightLean();
        double[] time = new double[1];
        assertEquals(2, run(lean, time, 5, 30, 3.0, 0.12));
        // turned away from the sky
        assertEquals(1, run(lean, time, 3, 0, 0.12, 0.12));
        assertEquals(0, run(lean, time, 3, 0, 0.12, 0.12));
    }

    @Test
    public void brightSceneIsLeftToTheCamera() {
        // bright all over (snow): a darker picture isn't wanted
        ElsHighlightLean lean = new ElsHighlightLean();
        assertEquals(0, run(lean, new double[1], 10, 30, 3.0, 0.5));
    }

    @Test
    public void darkSceneIsNotLeaned() {
        // night with street lamps: leaning darker would only add noise when lifted
        ElsHighlightLean lean = new ElsHighlightLean();
        assertEquals(0, run(lean, new double[1], 10, 8, 3.0, 0.005));
    }

    @Test
    public void smallHighlightsAreLeft() {
        // a few clipped specks (under 2% of the picture): not worth a darker picture
        ElsHighlightLean lean = new ElsHighlightLean();
        assertEquals(0, run(lean, new double[1], 10, 2, 3.0, 0.12));
    }

    @Test
    public void briefHighlightIsIgnored() {
        ElsHighlightLean lean = new ElsHighlightLean();
        double[] time = new double[1];
        run(lean, time, 2, 0, 0.12, 0.12);
        run(lean, time, 0.6, 30, 3.0, 0.12); // a flash of sky as the camera pans past
        assertEquals(0, run(lean, time, 5, 0, 0.12, 0.12));
    }

    @Test
    public void darkSceneIsLiftedAtNight() {
        ElsHighlightLean lean = new ElsHighlightLean();
        lean.setNightLift(true);
        double[] time = new double[1];
        // a dim street (no sky): waits half a second, then a whole stop brighter at once
        assertEquals(0, run(lean, time, 0.4, 0, 0.0, 0.01));
        assertEquals(-ElsHighlightLean.NIGHT_STEPS, run(lean, time, 0.3, 0, 0.0, 0.01));
        // and stays there while the scene stays dark
        assertEquals(-ElsHighlightLean.NIGHT_STEPS, run(lean, time, 10, 0, 0.0, 0.01));
        // lights on: back to the camera's own exposure
        assertEquals(0, run(lean, time, 1.0, 0, 0.0, 0.1));
    }

    @Test
    public void noNightLiftUnlessAsked() {
        ElsHighlightLean lean = new ElsHighlightLean();
        double[] time = new double[1];
        assertEquals(0, run(lean, time, 10, 0, 0.0, 0.01));
    }

    @Test
    public void streetLampsDontStopTheLiftButBigLightsDo() {
        // a couple of lamps (under 2% of the picture): lifted all the same
        ElsHighlightLean lean = new ElsHighlightLean();
        lean.setNightLift(true);
        double[] time = new double[1];
        assertEquals(-ElsHighlightLean.NIGHT_STEPS, run(lean, time, 1.0, 3, 3.0, 0.01));
        // a big lit shop window (a tenth of the picture): not lifted
        ElsHighlightLean lit = new ElsHighlightLean();
        lit.setNightLift(true);
        double[] t2 = new double[1];
        assertEquals(0, run(lit, t2, 5, 20, 0.6, 0.01));
    }

    @Test
    public void brightDayLeansDarkerWhenTheUserBrightenedTheExposure() {
        // a sunny wall, bright all over and clipping (the 12C's day clip with +2 left on)
        ElsHighlightLean own = new ElsHighlightLean();
        double[] time = new double[1];
        assertEquals(0, run(own, time, 5, 60, 3.0, 0.5));
        ElsHighlightLean brightened = new ElsHighlightLean();
        brightened.setUserBrightened(true);
        double[] t2 = new double[1];
        assertEquals(ElsHighlightLean.MAX_STEPS, run(brightened, t2, 5, 60, 3.0, 0.5));
    }
}
