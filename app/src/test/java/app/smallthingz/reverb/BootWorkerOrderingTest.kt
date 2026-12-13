package app.smallthingz.reverb

import java.util.ArrayDeque
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class BootWorkerOrderingTest {
    @Test fun pendingThrowableEscapesWithoutAnyMorePlatformEffectsButFinishes() {
        val error = AssertionError("not a recoverable platform exception")
        val fixture = Fixture()
        fixture.at = { if (it == "discover") throw error }
        fixture.boot()
        assertSame(error, assertThrows(AssertionError::class.java) { fixture.drain() })
        assertEquals(listOf("read", "discover", "finish"), fixture.trace)
    }

    @Test fun failedDiscoveryReopensBeforeReportingAndDoesNotBlockHelper() {
        val fixture = Fixture()
        val first = IllegalStateException("first")
        val second = IllegalStateException("second")
        var tries = 0
        fixture.at = {
            if (it == "discover") when (++tries) {
                1 -> throw first
                2 -> throw second
            }
            if (it == "report") fixture.controller.discoverExistingNotice()
        }
        fixture.boot()
        fixture.drain()
        assertEquals(listOf("read", "discover", "discover", "report", "resume", "finish", "discover"), fixture.trace)
        assertSame(second, fixture.reported.single())
    }

    @Test fun readFailureRemainsPrimaryThroughNoticeCleanupAndFinish() {
        val primary = IllegalArgumentException()
        val cleanup = IllegalStateException()
        val fixture = Fixture()
        fixture.at = {
            if (it == "read") throw primary
            if (it == "cancel") throw cleanup
        }
        fixture.boot()
        fixture.drain()
        assertEquals(listOf("read", "cancel", "retire", "report", "finish"), fixture.trace)
        assertSame(primary, fixture.reported.single())
        assertSame(cleanup, primary.suppressed.single())
    }

    @Test fun offeringFailureReportsBeforeCheckingRevokedResumeAdmission() {
        val primary = IllegalStateException()
        val fixture = Fixture()
        fixture.at = {
            if (it == "post") throw primary
            if (it == "report") fixture.controller.dismiss()
        }
        fixture.boot()
        fixture.drain()
        assertEquals(listOf("read", "discover", "delivery", "post", "report", "finish", "cancel", "retire"), fixture.trace)
        assertSame(primary, fixture.reported.single())
    }

    private class Fixture {
        private val jobs = ArrayDeque<() -> Unit>()
        val trace = mutableListOf<String>()
        val reported = mutableListOf<Exception>()
        var at: (String) -> Unit = {}
        private fun mark(name: String) { trace += name; at(name) }
        val controller = BootResumeNoticeController(
            enqueue = jobs::addLast,
            readEnabled = { mark("read"); true },
            deliveryAvailable = { mark("delivery"); true },
            post = { mark("post"); true },
            cancel = { mark("cancel") },
            report = { reported += it; mark("report") },
            discover = { mark("discover"); BootResumeNotices() },
            cancelAutomatic = { mark("retire") },
            resume = { _, _ -> mark("resume"); null },
        )
        fun boot() = controller.onBoot { mark("finish") }
        fun drain() { while (jobs.isNotEmpty()) jobs.removeFirst().invoke() }
    }
}
