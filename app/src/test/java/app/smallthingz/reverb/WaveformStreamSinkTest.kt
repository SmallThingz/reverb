package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class WaveformStreamSinkTest {
    @Test fun callbackOnlyAndCollectingStopAfterTheSameDeclinedBucket() {
        val pass = RangeWaveformPass.COARSE
        val layout = WavPcmLayout(8_000, 1, PcmSampleFormat.PCM_16, 0L, 9_600L * 2)
        val values = mutableListOf<Float>()
        for (collect in listOf(true, false)) {
            val reads = mutableListOf<Long>()
            val emitted = mutableListOf<Float>()
            val read: (Long, Int, ByteArray) -> Unit = { first, frames, scratch ->
                reads += first
                assertEquals(20, frames)
                scratch.fill(0)
                scratch[1] = (2 + 2 * (first / 100).toInt()).toByte()
            }
            val emit: (Int, Float) -> Boolean = { index, magnitude ->
                assertEquals(emitted.size, index)
                emitted += magnitude
                index < 2
            }
            if (collect) {
                val envelope = samplePcmWaveformEnvelopeProgressive(layout, pass, read, emit)
                assertEquals(3, emitted.size)
                assertTrue(emitted[0] > 0f && emitted[0] < emitted[1] && emitted[1] < emitted[2])
                assertArrayEquals(FloatArray(pass.bucketCount) { emitted.getOrElse(it) { 0f } }, envelope, 0f)
                values.addAll(emitted)
            } else {
                streamPcmWaveformEnvelopeProgressive(layout, pass, read, emit)
                assertEquals(values, emitted)
            }
            assertEquals(listOf(15L, 65L, 115L, 165L, 215L, 265L), reads)
        }
    }

    @Test fun zeroFramesNeitherProbesNorPublishesInEitherPath() {
        val layout = WavPcmLayout(8_000, 1, PcmSampleFormat.PCM_16, 0L, 0L)
        val pass = RangeWaveformPass.COARSE
        val read: (Long, Int, ByteArray) -> Unit = { _, _, _ -> error("read empty input") }
        val emit: (Int, Float) -> Boolean = { _, _ -> error("published empty input") }
        assertArrayEquals(FloatArray(pass.bucketCount), samplePcmWaveformEnvelopeProgressive(layout, pass, read, emit), 0f)
        streamPcmWaveformEnvelopeProgressive(layout, pass, read, emit)
    }
}
