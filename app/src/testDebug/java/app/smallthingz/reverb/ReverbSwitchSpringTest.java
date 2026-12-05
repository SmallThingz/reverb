package app.smallthingz.reverb;

import app.smallthingz.nativecomponents.reverb.SwitchMarkInspection;
import org.junit.Test;
import static org.junit.Assert.*;

public class ReverbSwitchSpringTest {
    @Test public void animationMirrorsEverySampleAndCarriesVelocityAcrossReversal() {
        SwitchMotionProbe spring = new SwitchMotionProbe(4);
        spring.retarget(24);
        spring.advance(.032);
        assertTrue(spring.position() > 4 && spring.position() < 24);
        int ltr = SwitchMarkInspection.left(28, spring.position(), false);
        assertEquals(28 - ltr, SwitchMarkInspection.left(28, spring.position(), true));
        double position = spring.position(), velocity = spring.velocity();
        spring.retarget(4);
        assertEquals(position, spring.position(), 0);
        assertEquals(velocity, spring.velocity(), 0);
        spring.advance(.001);
        assertTrue(spring.position() > position);
        spring.advance(.08);
        assertTrue(spring.velocity() < 0);
        spring.advance(1);
        assertFalse(spring.running());
        assertEquals(4, spring.position(), 0);
    }

    @Test public void durationScaleAppliesToEachFrameAndZeroSettles() {
        SwitchMotionProbe spring = new SwitchMotionProbe(24);
        spring.retarget(4);
        spring.tick(16_000_000L, 2f);
        assertEquals(8_000_000L, spring.playedNs());
        spring.tick(16_000_000L, .5f);
        assertEquals(40_000_000L, spring.playedNs());
        spring.tick(16_000_000L, 0f);
        assertFalse(spring.running());
        assertEquals(4, spring.position(), 0);
    }
}
