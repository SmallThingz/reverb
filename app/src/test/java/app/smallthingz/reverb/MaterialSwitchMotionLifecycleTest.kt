package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

/** Fixed FloatSpringSpec reference samples for FastSpatial (1400, .9f, .01f). */
class MaterialSwitchMotionLifecycleTest {
    @Test fun interruptedDetachSettlesAndSameTargetStaysSettled() {
        for ((start, end) in listOf(16.0 to 24.0, 24.0 to 16.0, 4.0 to 24.0, 24.0 to 8.0)) {
            val motion = ReverbSwitchSpring(start)
            motion.retarget(end)
            motion.advance(.016)
            assertTrue(motion.running)
            assertTrue(motion.position != start && motion.position != end)
            motion.snap(motion.target)
            motion.retarget(end)
            motion.advance(10.0)
            assertFalse(motion.running)
            assertEquals(end, motion.position, 0.0)
            assertEquals(0.0, motion.velocity, 0.0)
        }
    }

    @Test fun oppositeTargetRestartsFromSettledValueWithZeroVelocity() {
        val motion = ReverbSwitchSpring(16.0)
        motion.retarget(24.0)
        motion.advance(.016)
        motion.snap(motion.target)
        motion.retarget(16.0)
        motion.advance(0.0)
        assertEquals(24.0, motion.position, 0.0)
        motion.advance(.016)
        assertEquals(0x41b7f7d6, motion.position.toFloat().toRawBits())
    }

    @Test fun scaledSamplesMatchTheReferenceAtEveryFrame() {
        val elapsed = longArrayOf(0, 8, 16, 40, 160, 2000)
        val samples = mapOf(
            0f to IntArray(6) { 0x41c00000 },
            .5f to intArrayOf(0x41800000, 0x4188082a, 0x4196b03b, 0x41b63e0e, 0x41c00000, 0x41c00000),
            1f to intArrayOf(0x41800000, 0x418265c0, 0x4188082a, 0x419deabc, 0x41bff217, 0x41c00000),
            2f to intArrayOf(0x41800000, 0x4180a7c4, 0x418265c0, 0x418b7e74, 0x41b63e0e, 0x41c00000),
        )
        for ((scale, expected) in samples) {
            val motion = ReverbSwitchSpring(16.0)
            motion.retarget(24.0)
            var previous = 0L
            for ((index, time) in elapsed.withIndex()) {
                val ns = ReverbSwitchSpring.playNanos((time - previous) * 1_000_000, scale)
                motion.advance(ns * 1e-9)
                assertEquals("scale=$scale t=$time", expected[index], motion.position.toFloat().toRawBits())
                previous = time
            }
            assertFalse(motion.running)
        }
    }

    @Test fun reversalCarriesVelocityAndSnapRetiresTheFrame() {
        val motion = ReverbSwitchSpring(16.0)
        motion.retarget(24.0)
        motion.advance(.016)
        motion.retarget(8.0)
        motion.advance(.008)
        assertEquals(0x418a5f63, motion.position.toFloat().toRawBits())
        motion.snap(28.0)
        assertEquals(28.0, motion.position, 0.0)
        assertFalse(motion.running)
    }
}
