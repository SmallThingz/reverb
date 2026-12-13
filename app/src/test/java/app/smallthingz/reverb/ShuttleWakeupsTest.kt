package app.smallthingz.reverb

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ShuttleWakeupsTest {
    private fun <T> worker(run: () -> T): Pair<Thread, FutureTask<T>> {
        val task = FutureTask { run() }
        return Thread(task).apply { isDaemon = true; start() } to task
    }

    @Test fun aChangeDuringFinalDrainIsNotLostBeforeParking() {
        val slot = ShuttleCommands()
        val first = ShuttleCommand(0.0, 0f, 0.0, 1.0, null) { 0L }
        val second = ShuttleCommand(0.5, 1f, 0.1, 0.9, first) { 1L }
        slot.set(first)
        val (thread, task) = worker {
            val revision = slot.wakeups.revision
            slot.set(second)
            slot.wakeups.awaitChange(revision)
            assertSame(second, slot.get())
            assertEquals(1L, second.transportEpoch)
            val reset = slot.wakeups.revision
            slot.wakeups.signal()
            slot.wakeups.awaitChange(reset)
            val terminal = slot.wakeups.revision
            slot.set(null)
            slot.wakeups.awaitChange(terminal)
            assertNull(slot.get())
        }
        try { task.get(5, TimeUnit.SECONDS) } finally { thread.interrupt() }
    }

    @Test fun settledWorkerDoesNotPollAndWakesOnPublicationOrIndependentRetirement() {
        for (event in 0..2) {
            val slot = ShuttleCommands()
            val command = ShuttleCommand(0.0, 0f, 0.0, 1.0, null) { 0L }
            slot.set(command)
            val ready = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val (thread, task) = worker {
                val revision = slot.wakeups.revision
                ready.countDown()
                slot.wakeups.awaitChange(revision)
                returned.countDown()
                slot.get()
            }
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                assertFalse(returned.await(80, TimeUnit.MILLISECONDS))
                when (event) {
                    0 -> slot.set(ShuttleCommand(0.25, 1f, 0.0, 1.0, command) { 1L })
                    1 -> slot.wakeups.signal()
                    else -> slot.set(null)
                }
                assertSame(slot.get(), task.get(5, TimeUnit.SECONDS))
            } finally { thread.interrupt() }
        }
    }

    @Test fun interruptionAndTerminalPublicationCannotStrandTheWorker() {
        val slot = ShuttleCommands()
        val ready = CountDownLatch(1)
        val (thread, task) = worker {
            val seen = slot.wakeups.revision
            ready.countDown()
            try { slot.wakeups.awaitChange(seen); false } catch (_: InterruptedException) { true }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        thread.interrupt()
        assertTrue(task.get(5, TimeUnit.SECONDS))
    }
}
