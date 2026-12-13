package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import java.lang.reflect.Modifier
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [JournalHostIoShadow::class])
class BootReceiverTransportTest {
    private val app = RuntimeEnvironment.getApplication()
    @Suppress("DEPRECATION")
    private val receiver = shadowOf(app).getReceiversForIntent(Intent(Intent.ACTION_BOOT_COMPLETED))
        .filterIsInstance<BootCompletedReceiver>().single()
    private val field = BootResumeNotification::class.java.getDeclaredField("controller").apply { isAccessible = true }
    private val original = field.get(BootResumeNotification)
    private val trace = mutableListOf<String>()
    private val jobs = ArrayDeque<() -> Unit>()
    private val pending get() = shadowOf(shadowOf(receiver).originalPendingResult).future

    @After fun restore() {
        field.set(BootResumeNotification, original)
    }

    private fun install(submit: (() -> Unit) -> Unit = jobs::addLast, read: () -> Boolean = { false }) {
        field.set(BootResumeNotification, BootResumeNoticeController(
            enqueue = submit,
            readEnabled = { trace += "read"; read() },
            deliveryAvailable = { false }, post = { false },
            cancel = { trace += "cancel" },
            report = { trace += "report" },
            cancelAutomatic = { trace += "retire" },
        ))
    }

    private fun deliver() {
        app.sendBroadcast(Intent(Intent.ACTION_BOOT_COMPLETED))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun actualFrameworkDispatchDefersUntilWorkerReturns() {
        assertTrue(Modifier.isNative(receiver.javaClass.getDeclaredMethod("deliver", Context::class.java, Intent::class.java).modifiers))
        install()
        deliver()
        assertTrue(shadowOf(receiver).wentAsync())
        assertFalse(pending.isDone)
        jobs.removeFirst()()
        assertTrue(pending.isDone)
        assertEquals(listOf("read", "cancel", "retire"), trace)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun similarActionDoesNotAcquireAsyncOwnership() {
        install()
        receiver.onReceive(app, Intent())
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED.dropLast(1) + "X"))
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED + "_OTHER"))
        assertFalse(shadowOf(receiver).wentAsync())
        assertTrue(jobs.isEmpty())
    }

    @Test fun fatalWorkerStillCompletesAndPropagatesTheSameThrowable() {
        val fatal = AssertionError("worker")
        install { throw fatal }
        deliver()
        assertSame(fatal, assertThrows(AssertionError::class.java) { jobs.removeFirst()() })
        assertTrue(pending.isDone)
        assertEquals(listOf("read"), trace)
    }

    @Test fun fatalDispatchCompletesBeforeRethrowingTheOriginal() {
        val fatal = AssertionError("submit")
        install(submit = { throw fatal })
        assertSame(fatal, assertThrows(AssertionError::class.java) { deliver() })
        assertTrue(pending.isDone)
        assertTrue(ShadowLog.getLogsForTag("BootCompletedReceiver").isEmpty())
    }

    // Force PendingResult.finish() to throw through the actual Android shadow:
    // simulate an external owner finishing a ticket during executor handoff.
    private fun failBoth(error: Throwable) {
        install(submit = {
            shadowOf(receiver).originalPendingResult.finish()
            throw error
        })
        deliver()
    }

    @Test fun throwingFinishCannotReplaceFatalDispatch() {
        val fatal = AssertionError("submit")
        assertSame(fatal, assertThrows(AssertionError::class.java) { failBoth(fatal) })
        assertTrue(pending.isDone)
        assertEquals("Broadcast already finished", fatal.suppressed.single().message)
        assertTrue(ShadowLog.getLogsForTag("BootCompletedReceiver").isEmpty())
    }

    @Test fun recoverableDispatchStillPropagatesThrowingFinish() {
        val cleanup = assertThrows(IllegalStateException::class.java) {
            failBoth(RejectedExecutionException("submit"))
        }
        assertTrue(pending.isDone)
        assertEquals("Broadcast already finished", cleanup.message)
        assertTrue(ShadowLog.getLogsForTag("BootCompletedReceiver").isEmpty())
    }

    @Test fun recoverableWorkerFailureReportsAndCompletes() {
        install { throw IllegalStateException("read") }
        deliver()
        assertFalse(pending.isDone)
        jobs.removeFirst()()
        assertTrue(pending.isDone)
        assertEquals(listOf("read", "cancel", "retire", "report"), trace)
    }

    @Test fun rejectingExecutorThatAlsoRetainedWorkCannotFinishTwice() {
        check(ServiceStateOsShadow.fixtureRoot == null)
        JournalHostIoShadow.reset()
        ServiceStateOsShadow.fixtureRoot = app.noBackupFilesDir.toPath()
        val previous = android.os.Process.myPid()
        try {
            org.robolectric.shadows.ShadowProcess.setPid(4242)
            val start = android.os.Process.getStartElapsedRealtime()
            org.robolectric.shadows.ShadowSystemClock.advanceBy(
                (start - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            verifyRejection()
        } finally {
            org.robolectric.shadows.ShadowProcess.setPid(previous)
            ServiceStateOsShadow.fixtureRoot = null
            JournalHostIoShadow.finishFixture()?.let { throw it }
        }
    }

    private fun verifyRejection() {
        val error = RejectedExecutionException("rejected")
        install(submit = { jobs.addLast(it); throw error })
        deliver()
        assertTrue(pending.isDone)
        val log = ShadowLog.getLogsForTag("BootCompletedReceiver").single()
        assertSame(error, log.throwable)
        val scope = RecordingIncidentStore::class.java.getDeclaredField("historyMutationScope").apply {
            isAccessible = true
        }.get(RecordingIncidentStore) as CoroutineScope
        runBlocking {
            withTimeout(8_000L) {
                checkNotNull(scope.coroutineContext[Job]).children.toList().forEach { it.join() }
            }
        }
        val incidents = RecordingIncidentStore.readIncidents(app)
        assertEquals(ShadowLog.getLogsForTag("RecordingIncidentStore").joinToString { it.throwable?.stackTraceToString().orEmpty() }, 1, incidents.size)
        val incident = incidents.single()
        assertEquals(RecordingIncidentKind.UNEXPECTED_ERROR, incident.kind)
        assertTrue(incident.description.orEmpty().contains("Schedule recording resume notification"))
        jobs.removeFirst()() // ShadowBroadcastPendingResult rejects a second finish.
        assertTrue(pending.isDone)
    }

    @Test fun realSerializedControllerRunsOffReceiverAndNeverStartsColdMic() {
        field.set(BootResumeNotification, null)
        val worker = BootResumeNotification::class.java.getDeclaredField("worker").apply { isAccessible = true }
            .get(BootResumeNotification) as ThreadPoolExecutor
        val barrier = java.util.concurrent.CountDownLatch(1)
        worker.execute { barrier.await(5, TimeUnit.SECONDS) }
        try {
            deliver()
            assertTrue(shadowOf(receiver).wentAsync())
            assertFalse(pending.isDone)
        } finally { barrier.countDown() }
        pending.get(5, TimeUnit.SECONDS)
        assertNull(shadowOf(app).nextStartedService)
    }
}
