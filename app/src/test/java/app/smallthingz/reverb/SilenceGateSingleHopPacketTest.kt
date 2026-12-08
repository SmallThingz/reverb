package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SilencePoint

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceGateSingleHopPacketTest {
    private class Sink : SilenceGateOutput {
        val events = mutableListOf<String>()
        val pcm = ByteArrayOutputStream()

        override fun audio(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long) {
            events += "audio $sourceFrame $count"
            pcm.write(bytes, offset, count)
        }

        override fun audioRun(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long, hopFrames: Int) {
            events += "run $sourceFrame $count"
            pcm.write(bytes, offset, count)
        }

        override fun gap() { events += "gap" }
    }

    private val rate = 48_000
    private val config = SilenceGateConfig(true, listOf(SilencePoint(20, -40), SilencePoint(20_000, -40)))
    private val hop = SilenceSpectrum(rate, 1, PcmSampleFormat.PCM_8).hop
    private fun tone(size: Int) = ByteArray(size) { if (it % 32 < 16) 48 else 208.toByte() }

    @Test fun carriedWindowOneFrameShortOfTwoHopsNeedsNoRunScratch() {
        val sink = Sink()
        val gate = SilenceGateStream(rate, 1, PcmSampleFormat.PCM_8, config, sink)
        val input = tone(3 * hop - 1)
        gate.accept(input, 0, hop)
        gate.accept(input, hop, input.size - hop, coalesceKeptHops = true)
        assertEquals(listOf("audio 0 $hop"), sink.events)
        val scratch = gate.javaClass.getDeclaredField("keptRunScratch").apply { isAccessible = true }
        assertNull(scratch.get(gate))

        val expected = input.copyOf()
        input.fill(128.toByte())
        gate.flush()
        val silence = ByteArray(hop) { 128.toByte() }
        repeat(20) { gate.accept(silence, 0, hop, coalesceKeptHops = true) }
        val skippedBeforeTail = gate.skippedFrames
        gate.finish()
        gate.finish()
        assertArrayEquals(expected, sink.pcm.toByteArray().copyOfRange(0, expected.size))
        assertEquals(1, sink.events.count { it == "gap" })
        assertEquals(skippedBeforeTail + hop, gate.skippedFrames)
        assertEquals(expected.size.toLong() + 20 * hop, gate.retainedFrames + gate.skippedFrames)
        assertTrue(gate.skippedFrames > 0)
    }

    @Test fun oneMoreFrameStillEmitsBothHopsInOneRun() {
        val sink = Sink()
        val gate = SilenceGateStream(rate, 1, PcmSampleFormat.PCM_8, config, sink)
        val input = tone(3 * hop)
        gate.accept(input, 0, hop)
        gate.accept(input, hop, 2 * hop, coalesceKeptHops = true)
        assertEquals(listOf("run 0 ${2 * hop}"), sink.events)
        gate.finish()
        assertArrayEquals(input, sink.pcm.toByteArray())
    }
}
