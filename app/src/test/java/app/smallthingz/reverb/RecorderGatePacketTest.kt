package app.smallthingz.reverb

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class RecorderGatePacketTest {
    private class Sink : SilenceGateOutput {
        val bytes = ByteArrayOutputStream()
        val events = mutableListOf<Pair<Long, Int>>()
        override fun gap() { events.add(-1L to 0) }
        override fun audio(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long) {
            events.add(sourceFrame to count)
            this.bytes.write(bytes, offset, count)
        }
        override fun audioRun(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long, hopFrames: Int) {
            events.add(sourceFrame to -hopFrames)
            audio(bytes, offset, count, sourceFrame)
        }
    }

    @Test fun packetAndPerSpectrumDeliveryAgreeAcrossReusedBuffersPartialCarriesAndSnapshots() {
        val random = kotlin.random.Random(883)
        for (rate in listOf(7350, 11025, 44100, 48000, 96000)) for (channels in 1..2) {
            val frame = channels * 2
            val config = SilenceGateConfig(enabled = true)
            val a = Sink()
            val b = Sink()
            // An observer must see each analysis. The recorder needs only the resulting spans.
            val observed = SilenceGateStream(rate, channels, PcmSampleFormat.PCM_16, config, a) { _, _ -> }
            val packet = SilenceGateStream(rate, channels, PcmSampleFormat.PCM_16, config, b)
            val bytes = ByteArray(frame * rate + 19)
            for (i in 0..7) {
                val count = (if (i % 2 == 0) rate else random.nextInt(rate / 5, rate)) * frame
                if (i % 3 == 1) bytes.fill(0) else random.nextBytes(bytes)
                observed.accept(bytes, 7, count, true)
                packet.accept(bytes, 7, count, true)
                bytes.fill(0x7f)
                if (i == 3) { observed.flush(); packet.flush() }
                assertEquals(observed.retainedFrames, packet.retainedFrames)
                assertEquals(observed.skippedFrames, packet.skippedFrames)
                assertEquals(observed.suppressingSilence, packet.suppressingSilence)
            }
            observed.finish()
            packet.finish()
            assertEquals(a.events, b.events)
            assertArrayEquals(a.bytes.toByteArray(), b.bytes.toByteArray())
        }
    }

    @Test fun sourceRoundingIsIndependentBeforeAndAfterEveryOverflowBoundary() {
        val random = kotlin.random.Random(617)
        for (rate in listOf(7350, 11025, 44100, 48000, 96000)) {
            val hop = SilenceSpectrum(rate, 1, PcmSampleFormat.PCM_16).hop
            val clock = KeptHopTimestamps(12345, 0, rate, hop)
            repeat(1000) {
                val source = random.nextLong(100_000_000L)
                val first = random.nextInt(rate)
                val offset = random.nextInt(3 * hop)
                clock.beginRun(source, hop)
                fun at(frame: Int) = 12345L + (source + frame - frame % hop) * 1000L / rate +
                    (frame % hop) * 1000L / rate
                assertEquals(at(first), clock(first))
                val value = if (offset < hop - first % hop) at(first) + offset * 1000L / rate else at(first + offset)
                assertEquals(value, clock.atOverflowFrame(first, offset))
            }
            assertEquals(Long.MAX_VALUE, KeptHopTimestamps(Long.MAX_VALUE, Long.MAX_VALUE, rate, hop).atFrame(999))
        }
    }
}
