package app.smallthingz.reverb

import android.app.Application
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import app.smallthingz.reverb.hostclockisolated.ClockProbe

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    instrumentedPackages = ["app.smallthingz.reverb.hostclockisolated",
        "app.smallthingz.reverb.HostTestDeadline"])
@LooperMode(LooperMode.Mode.PAUSED)
class HostTestDeadlineTest {
    @Test fun workerDeadlineExpiresWhileAndroidTimeRemainsFrozen() {
        val androidStart = ClockProbe.nanoTime()
        val deadline = HostTestDeadline(10)
        // Independently bounded even if the deadline regresses to the frozen shadow clock.
        for (attempt in 0 until 100) {
            if (!deadline.hasTimeLeft()) break
            Thread.sleep(2)
        }
        assertEquals("The instrumented probe must retain paused Android time", androidStart, ClockProbe.nanoTime())
        assertFalse("A missing host-worker result must time out", deadline.hasTimeLeft())
    }

    @Test fun advancingAndroidTimeDoesNotExpireAHostWorkerDeadline() {
        val androidStart = ClockProbe.nanoTime()
        val deadline = HostTestDeadline(60_000)
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        assertTrue(ClockProbe.nanoTime() - androidStart >= Duration.ofHours(1).toNanos())
        assertTrue("Virtual-time advancement cannot time out a host worker", deadline.hasTimeLeft())
    }
}
