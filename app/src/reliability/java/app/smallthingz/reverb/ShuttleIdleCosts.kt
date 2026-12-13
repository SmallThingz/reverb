package app.smallthingz.reverb

import android.os.Debug
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Compare the former timer and current notification on identical, already-drained
 * decisions. This does not run AudioTrack, read a microphone or open a recording. */
internal fun verifyShuttleIdleCosts(report: StringBuilder) {
    check(Looper.myLooper() != Looper.getMainLooper())
    for (mode in listOf("zero", "unity", "grain")) for (polling in listOf(true, false)) {
        val slot = ShuttleCommands()
        val rate = when (mode) { "zero" -> 0f; "unity" -> 1f; else -> .91f }
        val idle = ShuttleCommand(.5, rate, .1, 1.0, null) { 0L }
        val next = ShuttleCommand(.7, 1f, .2, .9, idle) { 1L }
        slot.set(idle)
        val ready = CountDownLatch(1)
        val task = FutureTask {
            val tail = ShuttleUnityTail(96_000, 2)
            val cursor = ShuttleUnityCursor(96_000, false).also { it.continueAt(.7) }
            val interval = LongArray(ShuttlePcmNative.GRAIN_WORDS)
            fun settled() {
                when (mode) {
                    "zero" -> check(tail.finish().isEmpty())
                    "unity" -> {
                        val projected = shuttleUnityTargetSeconds(.5, rate, 0, 30_000_000)
                        check(cursor.next(projected, .1, 1.0) == null)
                        check(tail.finishWhenWaiting(30_000_000, 30_000_000).isEmpty())
                    }
                    else -> {
                        val plan = ShuttlePcmNative.grainStep(.5, .1, 1.0, rate, idle.motion.pitch,
                            idle.motion.continuous, 30_000_000, 30_000_000, true,
                            .5, Double.NaN, Double.NaN, 96_000, false,
                            Double.NaN, Double.NaN, Double.NaN, interval)
                        check(plan and ShuttlePcmNative.WAIT != 0 && plan and ShuttlePcmNative.PARK != 0)
                    }
                }
            }
            repeat(32) { settled() }
            // Force the otherwise rare signal-before-wait ordering.
            val old = slot.wakeups.revision
            slot.wakeups.signal()
            slot.wakeups.awaitChange(old)
            val stamp = slot.wakeups.revision
            var idlePolls = 0
            val start = System.nanoTime()
            val cpu = Debug.threadCpuTimeNanos()
            ready.countDown()
            do {
                settled()
                if (polling) Thread.sleep(8L) else slot.wakeups.awaitChange(stamp)
                if (stamp != slot.wakeups.revision) break
                idlePolls++
            } while (true)
            val elapsedCpu = Debug.threadCpuTimeNanos() - cpu
            val elapsed = System.nanoTime() - start
            check(if (polling) idlePolls > 0 else idlePolls == 0)
            check(slot.wakeups.revision == stamp + 1 && !tail.hasPending)
            when (mode) {
                "zero" -> check(slot.get() == null)
                "unity" -> check(slot.get() === next && next.transportEpoch == 1L && next.motion.retires)
                else -> check(slot.get() === idle)
            }
            "shuttle_idle_costs mode=$mode timer=$polling idle_polls=$idlePolls wall_ns=$elapsed cpu_ns=$elapsedCpu"
        }
        val thread = Thread(task, "Reverb-QA-idle").apply { isDaemon = true; start() }
        try {
            check(ready.await(5, TimeUnit.SECONDS))
            Thread.sleep(1_000L)
            when (mode) {
                "zero" -> slot.set(null)       // cancel
                "unity" -> slot.set(next)      // contract the selection
                else -> slot.wakeups.signal()  // retire without another command
            }
            report.appendLine(task.get(5, TimeUnit.SECONDS))
        } finally {
            if (!task.isDone) task.cancel(true)
            thread.join(2_000L)
            check(!thread.isAlive)
        }
    }
    report.appendLine("PASS shuttle_idle_costs rows=6 notification_polls=0 terminal_signals=6")
}
