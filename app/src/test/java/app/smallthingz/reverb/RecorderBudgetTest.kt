package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RecorderBudgetTest {
    @Test fun probeOrderStopsAtFirstSuccessOrException() {
        val rates = listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        assertEquals(rates, standardSampleRates())
        for (requested in rates + listOf(-1, 0, 44101, 655350, 655351)) for (flac in listOf(false, true)) {
            val candidates = buildList {
                if (requested > 0 && (!flac || requested <= 655350)) add(requested)
                if (requested > 0) {
                    addAll(rates.reversed().filter { it > requested })
                    addAll(rates.filter { it < requested })
                } else addAll(rates)
            }
            for (stop in 0..candidates.size) {
                val seen = mutableListOf<Int>()
                val result = CapturePolicy.resolveRate(requested, flac, true, 2) {
                    seen.add(it)
                    seen.size > stop
                }
                assertEquals(candidates.take(stop + 1), seen)
                assertEquals(candidates.getOrNull(stop) ?: 0, result)
            }
        }
        var calls = 0
        val failure = IllegalStateException("probe")
        assertSame(failure, runCatching {
            CapturePolicy.resolveRate(44100, false, true, 1) { calls++; throw failure }
        }.exceptionOrNull())
        assertEquals(1, calls)
        assertEquals(0, CapturePolicy.resolveRate(44100, false, false, 1) { error("invalid codec") })
    }

    @Test fun largestFrameFitsRealHeaderAndOneMoreDoesNot() {
        for (pcm in PcmSampleFormat.entries) for (channels in 1..2) {
            val frames = exportFrameLimit(ExportFormat.WAV, ExportCodec.PCM_16, 48000, channels, pcm)
            val stride = pcm.bytesPerSample * channels
            val header = buildWavHeaderBytes(48000, channels, pcm, frames * stride)
            assertTrue(header.size + frames * stride <= exportFileSizeLimitBytes(ExportFormat.WAV))
            assertThrows(IllegalArgumentException::class.java) {
                buildWavHeaderBytes(48000, channels, pcm, (frames + 1) * stride)
            }
        }
    }

    @Test fun enablementPreservesInactiveFieldsAndUnalignedButUsableSizes() {
        val defaults = RetentionConfiguration(RetentionMode.TIME, 20L, 90L, 60L, 720L)
        val raw = RetentionConfiguration(RetentionMode.SIZE, 0L, 7L, 4L, 9L)
        assertEquals(raw.copy(oneShotSizeBytes = 90), raw.withEnabledBuffers(defaults, true, true, 8))
        assertEquals(raw.copy(loopingSizeBytes = 0), raw.withEnabledBuffers(defaults, true, false, 4))
        val time = raw.copy(mode = RetentionMode.TIME)
        assertEquals(time.copy(oneShotSeconds = 20), time.withEnabledBuffers(defaults, true, true, 8))
        for (config in listOf(raw, time)) assertEquals(ConfiguredBufferAvailability(false, true),
            configuredBufferAvailability(config, ChannelMode.STEREO, PcmSampleFormat.PCM_FLOAT))
        assertEquals(Long.MAX_VALUE, bytesForRetentionSeconds(Long.MAX_VALUE, 96000, 2, PcmSampleFormat.PCM_FLOAT))
        assertEquals(65, parseDurationInput(" +١:０５ "))
        assertEquals(Int.MAX_VALUE, parseDurationInput("596523:14:07"))
        assertNull(parseDurationInput("596523:14:08"))
    }
}
