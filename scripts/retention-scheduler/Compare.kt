package app.smallthingz.reverb

import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

private fun differential() {
    val before = oracle.RetentionMaintenanceSchedulerState()
    val after = RetentionMaintenanceSchedulerState()
    val random = Random(1357)
    var last = 0L
    var observation = 0L
    var generation = 0L
    repeat(250000) { step ->
        val id = when (random.nextInt(8)) {
            0 -> Long.MIN_VALUE
            1 -> Long.MAX_VALUE
            2 -> last - 1
            else -> last
        }
        val flag = random.nextBoolean()
        val seen = if (flag) observation else before.observationGeneration()
        val stale = if (flag) generation else before.currentGeneration() ?: -1
        fun claim(a: Long?, b: Long?) {
            check(a == b) { "pass mismatch at $step: $a vs $b" }
            if (a != null) last = a
        }
        when (random.nextInt(22)) {
            0 -> { before.rearmAfterConfiguration(); after.rearmAfterConfiguration() }
            1 -> { before.clear(); after.clear() }
            2 -> check(before.failObservation(seen ?: -1) == after.failObservation(seen ?: -1))
            3 -> check(before.clearGeneration(stale) == after.clearGeneration(stale))
            4 -> check(before.cancelPass(id) == after.cancelPass(id))
            5 -> check(before.failPass(id).name == after.failPass(id).name)
            6,7 -> claim(before.claimActiveRetry(), after.claimActiveRetry())
            8 -> check(before.completePass(id, flag) == after.completePass(id, flag))
            9,10,11,12 -> {
                var calls = 0
                val reenter = random.nextBoolean()
                val wait = random.nextBoolean()
                val a = before.settlePass(id, flag) {
                    calls++
                    if (reenter) before.rearmAfterConfiguration()
                    wait
                }
                val b = after.settlePass(id, flag) {
                    calls--
                    if (reenter) after.rearmAfterConfiguration()
                    wait
                }
                check(a.name == b.name && calls == 0) { "step=$step expected=$a actual=$b callback delta=$calls" }
            }
            13 -> observation = before.observationGeneration() ?: observation
            14 -> generation = before.currentGeneration() ?: generation
            15,16 -> claim(before.claimObservedNeed(flag), after.claimObservedNeed(flag))
            else -> claim(before.claimObservedNeed(flag, seen), after.claimObservedNeed(flag, seen))
        }
        check(before.isActive() == after.isActive() && before.ownsPass(id) == after.ownsPass(id) &&
            before.ownsPass(last) == after.ownsPass(last) && before.currentGeneration() == after.currentGeneration() &&
            before.observationGeneration() == after.observationGeneration()) { "ownership mismatch at $step" }
    }
}

private fun rearmBeforeClaim() {
    // A wake belongs only to the worker it crosses, not to its successor.
    val state = RetentionMaintenanceSchedulerState()
    val first = checkNotNull(state.claimObservedNeed(true))
    check(state.completePass(first, true))
    state.rearmAfterConfiguration()
    val second = checkNotNull(state.claimActiveRetry())
    check(state.settlePass(second, true) { true } == RetentionPassCompletion.WAIT_FOR_LEASE)
}

private fun race() {
    val state = RetentionMaintenanceSchedulerState()
    val won = AtomicInteger()
    val done = AtomicInteger()
    val start = CountDownLatch(1)
    val threads = List(8) {
        thread {
            start.await()
            repeat(1000) { if (state.claimObservedNeed(true) != null) won.incrementAndGet() }
            done.incrementAndGet()
        }
    }
    start.countDown()
    threads.forEach { it.join() }
    check(done.get() == 8 && won.get() == 1 && state.ownsPass(1))
    check(state.settlePass(1, true) { error("racing observer must prohibit parking") } == RetentionPassCompletion.RETRY)
    val id = checkNotNull(state.claimActiveRetry())
    var replacement = 0L
    admitRetentionPassOnMain(state, id, { it.run(); true }, { true }, {
        state.clear()
        replacement = checkNotNull(state.claimObservedNeed(true))
        true
    }, { error("obsolete pass submitted") }, { error("new pass revoked") })
    check(state.ownsPass(replacement))
    // The callback must observe retired state even if it reenters and then throws.
    val failure = runCatching {
        state.settlePass(replacement, true) {
            replacement = checkNotNull(state.claimActiveRetry())
            error("signal")
        }
    }.exceptionOrNull()
    check(failure?.message == "signal" && state.ownsPass(replacement))
}

private fun measure() {
    val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
    val thread = Thread.currentThread().id
    val count = 100000
    fun allocations() = bean?.getThreadAllocatedBytes(thread) ?: -1L
    val samples = Array(2) { LongArray(9) }
    val bytes = Array(2) { LongArray(9) }
    repeat(13) { round ->
        for (k in 0..1) {
            val kind = k xor (round and 1)
            val old = oracle.RetentionMaintenanceSchedulerState()
            val new = RetentionMaintenanceSchedulerState()
            val allocated = allocations()
            val time = System.nanoTime()
            if (kind == 0) repeat(count) {
                val ticket = checkNotNull(old.claimObservedNeed(true))
                check(old.ownsPass(ticket) && old.completePass(ticket, false))
            } else repeat(count) {
                val ticket = checkNotNull(new.claimObservedNeed(true))
                check(new.ownsPass(ticket) && new.completePass(ticket, false))
            }
            val elapsed = System.nanoTime() - time
            if (round >= 4) {
                samples[kind][round - 4] = elapsed
                bytes[kind][round - 4] = allocations() - allocated
            }
        }
    }
    println("Linux JVM median per claim/owns/complete (Kotlin, Rust JNI) ns: " +
        samples.map { it.sorted()[4].toDouble() / count })
    if (bean != null && bean.isThreadAllocatedMemoryEnabled) println("JVM bytes/cycle: " +
        bytes.map { it.sorted()[4].toDouble() / count })
}

fun main() {
    differential()
    rearmBeforeClaim()
    race()
    println("PASS 250000 transitions, eight-way ownership race, reentrant promotion and settlement")
    measure()
}
