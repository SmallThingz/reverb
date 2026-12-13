package app.smallthingz.reverb

import android.os.Handler
import android.os.Looper
import java.nio.ByteBuffer

private var probes = 0
fun counted(): Boolean { probes++; return true }

class CaptureAudioInput {
    var count = 4
    var duringRead: () -> Unit = {}
    fun read(buffer: ByteBuffer, size: Int, mode: Int): Int {
        duringRead()
        return count
    }
    fun lastReadStartedAtNanos(at: Long) = at
}

private class Trial {
    val writer = Handler(Looper.writer)
    var packets = 0
    var failures = 0
    var beforeReserve: () -> Unit = {}
    val io = CaptureIoCoordinator(writer, { _, _, _ -> packets++ },
        { _, _ -> failures++ }, { throw it }, { throw it })
    fun start(epoch: Long = 1): CaptureIoCoordinator.Input {
        val input = io.install(CaptureAudioInput(), epoch, epoch,
            CaptureIoCoordinator.Storage(CapturePcmBudget(2, 4, 8, 2)),
            { ring ->
                beforeReserve()
                ring.reserve(CaptureReadIdentity(epoch, epoch, 0, 0, 48000, 1, 2, 2, 0), 4)
            }, { true }, { false })
        io.resumeInput()
        return input
    }
}

fun main() {
    with(Trial()) {
        var controlRan = false
        io.post(pauseInput = true, rejected = { error("rejected") }) { controlRan = true }
        val input = start()
        check(input.handler.queue.isEmpty())
        writer.drain()
        check(controlRan && input.handler.queue.size == 1)
        input.handler.step()
        writer.drain()
        check(packets == 1)
    }
    val baseline = !System.getenv("BASELINE").isNullOrEmpty()
    with(Trial()) {
        val input = start()
        input.handler.step()
        // Drain the preceding packet before the next reservation. A second
        // writer-owned post could preempt the 20 ms retry.
        beforeReserve = { writer.drain() }
        input.record.count = 0
        input.handler.step()
        writer.drain()
        check(input.handler.queue.size == 1 && input.handler.delay == if (baseline) 0L else 20L)
        println("empty race: next delay=" + input.handler.delay)
    }
    if (!baseline) with(Trial()) {
        val input = start()
        beforeReserve = { io.resumeInput() }
        input.record.count = 0
        input.handler.step()
        writer.drain()
        check(input.handler.queue.size == 1 && input.handler.delay == 20L)
        println("kick during admission: one retry at " + input.handler.delay + " ms")
    }
    for (race in listOf(false, true)) with(Trial()) {
        probes = 0
        val input = start()
        val reader = input.handler
        if (race) beforeReserve = { writer.drain() }
        repeat(10000) {
            reader.step()
            if (!race) writer.drain()
            check(reader.queue.size == 1)
        }
        writer.drain()
        check(packets == 10000 && input.processedFrames == 20000L && failures == 0)
        check(probes == if (baseline) 10001 else 1)
        println("fast drain before reserve=$race packets=$packets canScheduleRead=$probes readerPosts=${reader.posts} writerPosts=${writer.posts}")
    }
    with(Trial()) {
        val input = start()
        input.handler.step()
        beforeReserve = { writer.drain() }
        input.record.count = -1
        input.handler.step()
        writer.drain()
        check(failures == 1 && packets == 1)
        check(input.handler.queue.size == if (baseline) 1 else 0)
        println("terminal race: redundant pending reads=${input.handler.queue.size}")
    }
    with(Trial()) {
        val input = start()
        input.record.count = 0
        repeat(249) {
            input.handler.step()
            writer.drain()
            check(input.handler.delay == 20L && input.handler.queue.size == 1)
        }
        input.handler.step()
        writer.drain()
        check(failures == 1 && input.handler.queue.isEmpty())
    }
    for (defer in listOf(false, true)) with(Trial()) {
        val input = start()
        var cleared = false
        input.handler.step()
        io.post(pauseInput = true, deferPauseUntilPrefixDrained = defer,
            rejected = { error("rejected") }) {
            check(packets == if (defer) 2 else 1)
            cleared = true
        }
        input.handler.step()
        writer.drain()
        check(cleared && input.handler.queue.size == 1)
        input.handler.step()
        writer.drain()
        check(failures == 0 && input.handler.queue.size == 1)
    }
    with(Trial()) {
        val input = start()
        repeat(3) { input.handler.step() }
        writer.drain()
        check(packets == 2 && failures == 1 && input.handler.queue.isEmpty())
        check(input.storage.ring.status().terminal == CapturePcmRing.Terminal.EXHAUSTED)
    }
    with(Trial()) {
        val first = start()
        first.record.duringRead = { io.stopInput(false) }
        first.handler.step()
        writer.drain()
        check(io.detach(first.record))
        val second = start(2)
        first.read.run()
        second.handler.step()
        writer.drain()
        check(first.processedFrames == 0L && second.processedFrames == 2L && packets == 1)
        second.handler.reject = true
        second.handler.step()
        writer.drain()
        check(failures == 1 && packets == 2)
    }
    println("reader ownership checks passed")
}
