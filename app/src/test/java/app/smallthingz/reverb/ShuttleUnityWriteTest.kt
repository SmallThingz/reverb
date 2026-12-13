package app.smallthingz.reverb

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ShuttleUnityWriteTest {
    @Test fun partialWritesReuseOnlyCompletedBuffersAndKeepTransferredTailIndependent() {
        for (reverse in listOf(false, true)) for (channels in 1..2) {
            val frame = 2 * channels
            val source = ByteArray(4_800 * frame) { (it * 37 + 9).toByte() }
            val original = source.copyOf()
            val run = ShuttleUnityPcm(48_000, channels)
            val tail = ShuttleUnityTail(48_000, channels)
            val sink = ByteArrayOutputStream()
            var priorBody: ByteArray? = null
            var priorPacket: ByteArray? = null
            repeat(6) { i ->
                val first = (if (reverse) 5 - i else i) * 768L
                val block = ShuttleUnityBlock(first, first + 768, 0, 4_800, reverse, false)
                val packet = run.render(block, false) { start, end ->
                    val from = Math.round(start * 48_000).toInt() * frame
                    original.copyOfRange(from, Math.round(end * 48_000).toInt() * frame)
                }
                if (i > 0) assertSame(priorPacket, packet)
                run.writePacket(tail, packet, i.toLong()) { body ->
                    if (i > 1) assertSame(priorBody, body)
                    for (offset in body.indices step 7) sink.write(body, offset, minOf(body.size - offset, 7))
                    priorBody = body
                }
                priorPacket = packet
            }
            val handoff = tail.takePending()
            val held = handoff.copyOf()
            sink.write(handoff)
            val expected = ByteArray(4_608 * frame) { i ->
                if (reverse) source[(4_607 - i / frame) * frame + i % frame] else source[i]
            }
            assertArrayEquals(expected, sink.toByteArray())
            val seed = ByteArray(96 * frame) { (it * 31).toByte() }
            val saved = seed.copyOf()
            tail.seedOverlap(seed, 7)
            repeat(4) { tail.append(ByteArray(768 * frame), 8L + it) }
            assertArrayEquals(saved, seed)
            assertArrayEquals(held, handoff)
        }
    }

    @Test fun thrownWriteNeverRecyclesUnacknowledgedOutput() {
        val pcm = ShuttleUnityPcm(48_000, 1)
        val tail = ShuttleUnityTail(48_000, 1)
        val block = ShuttleUnityBlock(0, 768, 0, 768, false, false)
        fun render() = pcm.render(block, false) { _, _ -> ByteArray(1_536) { it.toByte() } }
        repeat(2) { pcm.writePacket(tail, render(), 0) {} }
        val packet = render()
        var failed: ByteArray? = null
        assertThrows(IOException::class.java) {
            pcm.writePacket(tail, packet, 1) { failed = it; throw IOException("write") }
        }
        val after = render()
        assertNotSame(packet, after)
        pcm.writePacket(tail, after, 2) { assertNotSame(failed, it) }
    }
}
