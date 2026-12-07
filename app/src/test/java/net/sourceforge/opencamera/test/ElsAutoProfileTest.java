package net.sourceforge.opencamera.test;

import net.sourceforge.opencamera.cameracontroller.ElsAutoProfile;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** Tests the automatic day, dusk and night video picture profile. */
public class ElsAutoProfileTest {
    private static long ns(double seconds) {
        return (long)(seconds * 1.0e9);
    }

    @Test
    public void picksByLight() {
        // sunny street: 1/1000 s at ISO 100
        assertEquals(ElsAutoProfile.DAY, ElsAutoProfile.decide(ns(1.0 / 1000), 100, -1));
        // bright room: 1/50 s at ISO 400
        assertEquals(ElsAutoProfile.DUSK, ElsAutoProfile.decide(ns(1.0 / 50), 400, -1));
        // street at night, held at 30 fps: 1/30 s at ISO 3200
        assertEquals(ElsAutoProfile.NIGHT, ElsAutoProfile.decide(ns(1.0 / 30), 3200, -1));
    }

    @Test
    public void unknownKeepsTheChoice() {
        assertEquals(ElsAutoProfile.DAY, ElsAutoProfile.decide(0, 0, ElsAutoProfile.DAY));
        assertEquals(ElsAutoProfile.NIGHT, ElsAutoProfile.decide(0, 100, -1));
    }

    @Test
    public void doesNotFlipAtTheEdge() {
        // just past the daylight edge (2.2 against 2.0): stays daylight
        assertEquals(ElsAutoProfile.DAY, ElsAutoProfile.decide(ns(0.011), 200, ElsAutoProfile.DAY));
        // clearly past it (4.0): dusk
        assertEquals(ElsAutoProfile.DUSK, ElsAutoProfile.decide(ns(0.02), 200, ElsAutoProfile.DAY));
        // just under the night edge from night (18 against 20): stays night
        assertEquals(ElsAutoProfile.NIGHT, ElsAutoProfile.decide(ns(1.0 / 30), 540, ElsAutoProfile.NIGHT));
        // a lot brighter from night: straight to daylight
        assertEquals(ElsAutoProfile.DAY, ElsAutoProfile.decide(ns(1.0 / 500), 100, ElsAutoProfile.NIGHT));
    }
}
