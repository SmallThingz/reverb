package app.smallthingz.reverb

import android.app.Application
import kotlin.math.abs
import kotlin.math.log2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class ShuttlePhysicalRateOracleTest {
    @Test fun equalPhysicalMotionOnShortAndLongTimelinesCommandsTheSamePitch() {
        val shortDuration = 12f
        val longDuration = 1_200f
        val rawVertical = -1.5f
        val intervals = listOf(8L, 16L, 17L, 24L, 33L, 49L)
        for (speed in listOf(.5f, 1f, 2f)) for (direction in listOf(-1, 1)) {
            val signedSpeed = speed * direction
            val pulls = listOf(shortDuration, longDuration).map { solveVisualPull(signedSpeed, it, rawVertical) }
            assertTrue("Same physical speed should require different pulls", abs(pulls[0] - pulls[1]) > .05f)
            val pitches = listOf(shortDuration, longDuration).zip(pulls).map { (duration, pull) ->
                NativeFineSeekRateFixture(duration).use { f ->
                    // Start below the puck so both DOWN and the full upward drag fit inside the field.
                    f.press(pull, anchorY = 108f)
                    f.move(pull, rawVertical)
                    assertEquals("begin before vertical drag", releasedFineSeekDisplayDelta(pull, 0f, duration, 1f),
                        f.beginRates.single(), .0003f)
                    var time = 1_000_000_000L
                    f.frame(time)
                    val vertical = releasedFineSeekConstrainedY(pull, rawVertical)
                    var distance = 0.0
                    for ((index, millis) in intervals.withIndex()) {
                        val dt = millis / 1000f
                        val before = f.displaySeconds
                        time += millis * 1_000_000L
                        f.frame(time)
                        distance += releasedFineSeekDisplayDelta(pull, vertical, duration, dt)
                        assertEquals(index + 1, f.shuttleRates.size)
                        assertEquals("command for ${duration}s", signedSpeed, f.shuttleRates.last(), .0003f)
                        assertEquals("display delta in $millis ms", signedSpeed * dt,
                            (f.displaySeconds - before).toFloat(), .00001f)
                        assertEquals("committed plus pending", distance, f.displaySeconds, .00002)
                    }
                    assertEquals(3, f.commits.size)
                    assertEquals(0f, f.pending.last(), 0f)
                    val command = f.shuttleRates.last()
                    assertEquals("source seconds per wall second for ${duration}s",
                        f.displaySeconds / (intervals.sum() / 1000.0), command.toDouble(), .0003)
                    assertPitch(command, signedSpeed)
                }
            }
            assertEquals("pitch for matched physical rate $signedSpeed", pitches[0], pitches[1], .00004f)
        }
    }

    @Test fun suddenlyChangingPullPublishesTheNewPhysicalSpeedInTheSameFrame() {
        val duration = 300f
        // Horizontal visual pull, raw vertical drag, and elapsed display milliseconds.
        val frames = listOf(
            Triple(.22f, -.7f, 16L),
            Triple(.77f, -.7f, 8L),
            Triple(0f, 0f, 33L),
            Triple(-.52f, -.3f, 20L),
            Triple(-.11f, .48f, 48L),
        )
        NativeFineSeekRateFixture(duration).use { f ->
            f.press(0f)
            var time = 1_000_000_000L
            for ((index, vector) in frames.withIndex()) {
                val (pull, rawVertical, millis) = vector
                f.move(pull, rawVertical)
                if (index == 0) {
                    assertEquals(releasedFineSeekDisplayDelta(pull, 0f, duration, 1f), f.beginRates.single(), .0003f)
                    f.frame(time)
                }
                val dt = millis / 1000f
                val before = f.displaySeconds
                time += millis * 1_000_000L
                f.frame(time)
                val vertical = releasedFineSeekConstrainedY(pull, rawVertical)
                val expectedMotion = releasedFineSeekDisplayDelta(pull, vertical, duration, dt)
                assertEquals(index + 1, f.shuttleRates.size)
                val command = f.shuttleRates.last()
                assertEquals("instantaneous physical rate at pull $pull", expectedMotion / dt, command, .0002f)
                assertEquals("display moved at the published rate", (f.displaySeconds - before) / dt,
                    command.toDouble(), .0002)
                assertPitch(command, expectedMotion / dt)
            }
            val commands = f.shuttleRates
            assertTrue(commands[0] > 0f)
            assertTrue(commands[1] > commands[0] * 4f)
            assertEquals(0f, commands[2], 0f)
            assertTrue(commands[3] < commands[4] && commands[4] < 0f)
            assertEquals(2, f.commits.size)
            assertEquals(0f, f.pending.last(), 0f)
        }
    }

    private fun solveVisualPull(speed: Float, duration: Float, rawVertical: Float): Float {
        fun rate(x: Float) = releasedFineSeekDisplayDelta(x, releasedFineSeekConstrainedY(x, rawVertical),
            duration, .02f) / .02f
        var lower = 0f
        var upper = .62f // End of the increasing branch before horizontal gain saturates.
        check(rate(upper) >= abs(speed)) { "Unreachable physical rate $speed on a ${duration}s recording" }
        repeat(25) {
            val candidate = (lower + upper) * .5f
            if (rate(candidate) < abs(speed)) lower = candidate else upper = candidate
        }
        val pull = (lower + upper) * .5f
        return if (speed < 0f) -pull else pull
    }

    private fun assertPitch(command: Float, expectedRate: Float): Float {
        val speed = abs(expectedRate)
        val expected = if (speed <= 1f) 1f else minOf(3f, 1f + .06f * log2(speed))
        return shuttleAudibleSpeed(command).also { assertEquals("audible pitch", expected, it, .00004f) }
    }
}
