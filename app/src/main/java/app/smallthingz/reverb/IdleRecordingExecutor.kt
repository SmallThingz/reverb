package app.smallthingz.reverb

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Keep the unbounded queue FIFO across idle worker expiry; never bypass it with a first task. */
internal fun idleRecordingExecutor(factory: ThreadFactory): ExecutorService = IdleRecordingExecutor(factory)

private class IdleRecordingExecutor(factory: ThreadFactory) :
    ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(), factory) {
    private class Submission(val task: Runnable) : Runnable {
        var accepted = false
        override fun run() { if (synchronized(this) { accepted }) task.run() }
    }

    @Synchronized override fun execute(command: Runnable) {
        val submission = Submission(command)
        synchronized(submission) {
            try {
                super.execute(submission)
                submission.accepted = true
            } catch (failure: Throwable) {
                // Thread.start can fail after the queue offer. An exact submission
                // already taken by a replacement worker still must not run.
                remove(submission)
                throw failure
            }
        }
    }

    // Drain only after any in-flight submission has accepted or rolled back.
    @Synchronized override fun shutdownNow(): MutableList<Runnable> =
        super.shutdownNow().mapTo(ArrayList()) { (it as Submission).task }
}
