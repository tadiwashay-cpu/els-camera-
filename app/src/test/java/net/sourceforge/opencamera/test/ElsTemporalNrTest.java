package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsMath;
import net.sourceforge.opencamera.cameracontroller.ElsPathSmoother;
import net.sourceforge.opencamera.cameracontroller.ElsTemporalNr;
import net.sourceforge.opencamera.cameracontroller.ElsWarp;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Tests ELS Phase 9's temporal noise reduction: the blend, and lining up the next frame. */
public class ElsTemporalNrTest {
    @Test
    public void stillSceneIsAveraged() {
        assertEquals(0.5f, ElsTemporalNr.weight(0.30f, 0.30f, 0.30f, 0.31f, 0.29f, 0.30f), 0.01f);
    }

    @Test
    public void movementIsNotBlended() {
        // something moved: very different colour
        assertEquals(0.0f, ElsTemporalNr.weight(0.30f, 0.30f, 0.30f, 0.60f, 0.55f, 0.50f), 1e-6f);
        // in between: partly
        float w = ElsTemporalNr.weight(0.30f, 0.30f, 0.30f, 0.36f, 0.36f, 0.36f);
        assertTrue("w " + w, w > 0.05f && w < 0.45f);
    }

    @Test
    public void noiseIsReduced() {
        // a flat grey with camera noise in two frames
        Random random = new Random(1);
        double sigma = 0.012, sum = 0, sum2 = 0;
        int n = 20000;
        for(int i = 0; i < n; i++) {
            float a = (float)(0.3 + sigma * random.nextGaussian());
            float b = (float)(0.3 + sigma * random.nextGaussian());
            float w = ElsTemporalNr.weight(a, a, a, b, b, b);
            double v = a + (b - a) * w;
            sum += v;
            sum2 += v * v;
        }
        double mean = sum / n;
        double sd = Math.sqrt(sum2 / n - mean * mean);
        assertEquals(0.3, mean, 0.001);
        // about 1/sqrt(2) of the noise is left
        assertTrue("noise left " + sd / sigma, sd / sigma < 0.75);
    }

    private static ElsPathSmoother smoother() {
        return new ElsPathSmoother(new ElsWarp(1920, 1080, 0.65, 1.2), 10, 5.0, 0.05, 0.05);
    }

    private static void assertSameRotation(double[] expected, double[] actual) {
        double[] d = ElsMath.mul(ElsMath.conj(expected), actual);
        assertTrue("rotations differ by " + ElsMath.angle(d), ElsMath.angle(d) < 1.0e-9);
    }

    @Test
    public void nextFrameIsLinedUpByTheMotion() {
        ElsPathSmoother smoother = smoother();
        double[] m1 = ElsMath.fromRotationVector(0.010, -0.004, 0.002);
        double[] m2 = ElsMath.fromRotationVector(-0.003, 0.008, 0.001);
        smoother.addMotion(-1, 0, ElsMath.identity());
        smoother.addMotion(0, 1, m1);
        smoother.addMotion(1, 2, m2);
        assertSameRotation(m1, smoother.relative(0, 1));
        assertSameRotation(m2, smoother.relative(1, 2));
        assertSameRotation(ElsMath.mul(m2, m1), smoother.relative(0, 2));
        assertSameRotation(ElsMath.conj(m1), smoother.relative(1, 0));
    }

    @Test
    public void unknownFrameGivesNothing() {
        ElsPathSmoother smoother = smoother();
        assertNull(smoother.relative(0, 1));
        smoother.addMotion(-1, 0, ElsMath.identity());
        smoother.addMotion(0, 1, ElsMath.fromRotationVector(0.01, 0, 0));
        assertNull("frame 2 isn't analysed yet", smoother.relative(1, 2));
    }
}
