package app.smallthingz.reverb

import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

object Looper { fun myLooper() = this }
object Log { fun w(tag: String, message: String, error: RuntimeException) {} }

class Queue {
    val looper = Looper
    val pending = ArrayDeque<Runnable>()
    val identities = IdentityHashMap<Runnable, Unit>()
    var rejected = false
    var throwing = false
    var posted = 0
    @Synchronized fun post(task: Runnable): Boolean {
        if (throwing) throw RejectedExecutionException()
        if (rejected) return false
        identities[task] = Unit
        pending.addLast(task)
        posted++
        return true
    }
    fun execute(task: Runnable) { if (!post(task)) throw RejectedExecutionException() }
    fun postDelayed(task: Runnable, delay: Long) {
        check(delay == 50L)
        check(post(task))
    }
    fun drain() { while (pending.isNotEmpty()) pending.removeFirst().run() }
}

abstract class Fixture {
    val mainHandler = Queue()
    val audioHandler = Queue()
    val durabilitySyncExecutor = Queue()
    val durabilitySyncInFlight = AtomicBoolean(false)
    var lastDurabilitySyncRequestNanos = 0L
    val STATE_LISTENING = 1
    val TAG = "fixture"
    var state = STATE_LISTENING
    var audioRecord: Any? = this
    var serviceDestroying = false
    var syncs = 0
    var retries = 0
    var inspections = 0
    var duringInspect: () -> Unit = {}
    var failSync = false
    fun syncDirtyAudioPayloads() { syncs++; if (failSync) error("sync") }
    fun enqueueRetentionMaintenancePass() { retries++ }
    fun scheduleRetentionMaintenanceIfNeeded() { inspections++; duringInspect() }
    abstract val hint: () -> Unit
    abstract fun retry()
    abstract fun requestDurabilitySyncIfDue(nowNanos: Long)
}

fun main() {
    for (service in listOf(Before(), After())) with(service) {
        // Simulated 24 hours of accepted 1 s syncs and 1 minute of blocked 50 ms retries.
        repeat(86400) { i ->
            val tick = (i + 1) * 1000000000L
            requestDurabilitySyncIfDue(tick)
            requestDurabilitySyncIfDue(tick + 1000000000L) // still in flight
            durabilitySyncExecutor.drain()
            requestDurabilitySyncIfDue(tick + 999999999L) // too early
        }
        check(syncs == 86400 && durabilitySyncExecutor.pending.isEmpty())
        repeat(1200) { retry(); mainHandler.drain() }
        check(retries == 1200)
        println("${javaClass.simpleName}: sync/retry distinct tasks " +
            "${durabilitySyncExecutor.identities.size}/${mainHandler.identities.size}")
        durabilitySyncExecutor.rejected = true
        requestDurabilitySyncIfDue(86401000000000L)
        check(!durabilitySyncInFlight.get())
        durabilitySyncExecutor.rejected = false
        failSync = true
        requestDurabilitySyncIfDue(86402000000000L)
        check(runCatching { durabilitySyncExecutor.drain() }.exceptionOrNull()?.message == "sync")
        check(!durabilitySyncInFlight.get())
    }
    for (service in listOf(Before(), After())) with(service) {
        val start = CountDownLatch(1)
        val count = AtomicInteger()
        val threads = List(8) { thread {
            start.await()
            repeat(128) { hint(); count.incrementAndGet() }
        } }
        start.countDown()
        threads.forEach { it.join() }
        check(count.get() == 1024)
        println("${javaClass.simpleName}: main posts before dispatch ${mainHandler.posted}")
        check(mainHandler.posted == if (service is Before) 1024 else 1)
        mainHandler.drain()
        check(inspections == mainHandler.posted)
    }
    with(After()) {
        mainHandler.rejected = true
        hint()
        mainHandler.rejected = false
        mainHandler.throwing = true
        check(runCatching { hint() }.exceptionOrNull() is RejectedExecutionException)
        mainHandler.throwing = false
        duringInspect = { duringInspect = {}; hint(); hint() }
        hint()
        mainHandler.drain()
        check(inspections == 2)
        repeat(256) { hint(); mainHandler.drain() }
        check(inspections == 258)
    }
    println("PASS no retry/sync skipped, failures and reentrant wake preserved")
}
