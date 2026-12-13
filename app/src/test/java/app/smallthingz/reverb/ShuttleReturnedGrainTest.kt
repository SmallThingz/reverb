package app.smallthingz.reverb

import java.io.IOException
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

class ShuttleReturnedGrainTest {
    @Test fun onlyCompletedWritesCanReturnAnExactSizedPacket() {
        val slot = ShuttleGrainSlot()
        val packet = ByteArray(256)
        val error = IOException("partial")
        assertSame(error, assertThrows(IOException::class.java) {
            slot.publish(packet, 192, true) { pcm, count ->
                assertSame(packet, pcm)
                assertEquals(192, count)
                assertNull(slot.take())
                throw error
            }
        })
        assertNull(slot.take())
        slot.publish(packet, 192, false) { _, _ -> }
        assertNull(slot.take())
        slot.publish(packet, 192, true) { _, _ -> }
        slot.clear()
        assertNull(slot.take())
        slot.publish(packet, 192, true) { _, _ -> }
        assertSame(packet, slot.take())
        assertNull(slot.take())
    }

    @Test fun filterAndPassthroughOverwriteAllReturnedBytesWithoutMutatingAnOwnedNeighbor() {
        ShuttlePcmNative.openRun().use {
            val random = Random(35)
            for (channels in 1..2) for (rate in listOf(.5f, 1f, -1f, 2f, -8f, 4096f)) {
                val pcm = ByteArray(8192 * channels * 2).also(random::nextBytes)
                val original = pcm.copyOf()
                fun render(returned: ByteArray?, tail: ByteArray? = null) = renderShuttlePcm16(
                    pcm, 0.0, .01, .01 + shuttleSourceGrainSeconds(rate), 96_000, channels,
                    previousTail = tail, signedRate = rate, returned = returned,
                )
                val expected = render(null)
                val slot = ShuttleGrainSlot()
                var held = ByteArray(0)
                var previous: ByteArray? = null
                repeat(4) { i ->
                    val packet = render(slot.take())
                    if (i > 0) assertSame(previous, packet)
                    assertArrayEquals(expected, packet)
                    held = ShuttlePcmNative.prepareGrain(packet, held, channels, 96_000, false)
                    slot.publish(packet, packet.size - held.size, true) { _, _ -> }
                    previous = packet
                }
                assertNotSame(expected, render(null))
                assertNotSame(held, render(held, held))
                val sameSizeTail = expected.copyOf()
                assertNotSame(sameSizeTail, render(sameSizeTail, sameSizeTail))
                val wrong = ByteArray(expected.size - 2)
                assertNotSame(wrong, render(wrong))
                assertArrayEquals(original, pcm)
            }
        }
    }
}
