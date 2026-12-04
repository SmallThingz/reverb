package app.smallthingz.reverb;

import org.junit.Test;
import static org.junit.Assert.*;

public class ReverbSwitchSpringTest {
    @Test public void animationMirrorsEverySampleAndCarriesVelocityAcrossReversal() {
        ReverbSwitchSpring spring = new ReverbSwitchSpring(4);
        spring.retarget(24);
        spring.advance(.032);
        assertTrue(spring.position > 4 && spring.position < 24);
        int ltr = ReverbSwitchSpring.thumbLeft(28, spring.position, false);
        assertEquals(28 - ltr, ReverbSwitchSpring.thumbLeft(28, spring.position, true));
        double position = spring.position, velocity = spring.velocity;
        spring.retarget(4);
        assertEquals(position, spring.position, 0);
        assertEquals(velocity, spring.velocity, 0);
        spring.advance(.001);
        assertTrue(spring.position > position);
        spring.advance(.08);
        assertTrue(spring.velocity < 0);
        spring.advance(1);
        assertFalse(spring.running);
        assertEquals(4, spring.position, 0);
    }

    @Test public void durationScaleAppliesToEachFrameAndZeroSettles() {
        assertEquals(8_000_000., ReverbSwitchSpring.playNanos(16_000_000, 2), 0);
        assertEquals(32_000_000., ReverbSwitchSpring.playNanos(16_000_000, .5f), 0);
        ReverbSwitchSpring spring = new ReverbSwitchSpring(24);
        spring.retarget(4);
        spring.advance(ReverbSwitchSpring.playNanos(16_000_000, 0) * 1e-9);
        assertFalse(spring.running);
        assertEquals(4, spring.position, 0);
    }
}
