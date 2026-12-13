package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RecorderRoutingTest {
    private val requested = ReverbService.RecorderConfigurationSnapshot(
        ExportFormat.FLAC, ExportCodec.PCM_16, PcmSampleFormat.PCM_FLOAT, 96_000,
        AudioSourceMode.MIC, ChannelMode.STEREO, InputRouteMode.BUILTIN_MIC, 4,
    )

    private fun <T> ordered(first: T, available: List<T>) = listOf(first) + available.filter { it != first }

    @Test fun comparesExactPlatformProbeOrderIncludingUnavailablePreferencesAndEveryCutoff() {
        for (routes in listOf(InputRouteMode.entries, listOf(InputRouteMode.AUTO))) {
            for (sources in listOf(listOf(AudioSourceMode.CAMCORDER, AudioSourceMode.MIC, AudioSourceMode.DEFAULT),
                listOf(AudioSourceMode.DEFAULT, AudioSourceMode.CAMCORDER))) {
                val expected = buildList {
                    for (r in ordered(requested.routeMode, routes))
                        for (s in ordered(requested.sourceMode, sources))
                            for (c in ordered(requested.channelMode, ChannelMode.entries))
                                for (f in ordered(requested.sampleFormat, PcmSampleFormat.entries))
                                    add(requested.copy(routeMode = r, sourceMode = s, channelMode = c, sampleFormat = f))
                }
                for (cutoff in 0..expected.size) {
                    var calls = 0
                    val selected = resolveCaptureInput(requested, routes, sources) { r, s, c, f ->
                        assertEquals(expected[calls], requested.copy(routeMode = r, sourceMode = s,
                            channelMode = c, sampleFormat = f))
                        if (calls++ == cutoff) 44_100 else 0
                    }
                    assertEquals(minOf(cutoff + 1, expected.size), calls)
                    assertEquals(expected.getOrNull(cutoff)?.copy(sampleRate = 44_100)
                        ?: requested.copy(sampleRate = 48_000, sampleFormat = PcmSampleFormat.PCM_16), selected)
                }
            }
        }
    }

    @Test fun probeExceptionDoesNotTryTheNextInput() {
        var calls = 0
        val failure = IllegalStateException("probe")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            resolveCaptureInput(requested, InputRouteMode.entries, listOf(AudioSourceMode.MIC)) { _, _, _, _ ->
                if (++calls == 3) throw failure
                0
            }
        })
        assertEquals(3, calls)
    }

    @Test fun stopAndRestartRetireOnAnyMismatchedIdentity() {
        val gen = 1L shl 32
        repeat(256) { bits ->
            val live = bits and 1 == 0
            val owned = bits and 2 == 0
            val attached = bits and 4 == 0
            val release = if (bits and 8 == 0) gen else 0L
            val continuity = if (bits and 16 == 0) gen else 0L
            val slot = bits and 32 == 0
            val listening = bits and 64 == 0
            val enabled = bits and 128 == 0
            assertEquals(bits == 0, CapturePolicy.exactStop(live, owned, attached, release, gen,
                continuity, gen, slot, listening, enabled))
            assertEquals(bits and (2 or 32).inv() == 0, CapturePolicy.recoveryCurrent(!live, attached,
                release, gen, continuity, gen, listening, enabled))
        }
    }

    @Test fun supersededTapIsNotReinterpretedAndStaleConfigurationNeverOpensTheMic() {
        assertEquals(0, CapturePolicy.routeTap(1, 2, false))
        assertEquals(0, CapturePolicy.routeTap(1, 2, true))
        assertEquals(CapturePolicy.TOGGLE, CapturePolicy.routeTap(3, 2, false))
        assertEquals(CapturePolicy.EXACT_STOP, CapturePolicy.routeTap(3, 2, true))
        repeat(16) { bits ->
            val writable = bits and 1 != 0
            val current = bits and 2 != 0
            val closed = bits and 4 != 0
            val listening = bits and 8 != 0
            val result = CapturePolicy.openInput(writable, 42L, if (current) 42L else 43L, closed, listening)
            assertEquals(!writable, result == CapturePolicy.PAUSE_INPUT)
            assertEquals(writable && !closed && current, result == CapturePolicy.OPEN_INPUT)
            assertEquals(writable && !closed && !current && listening, result == CapturePolicy.RETRY_INPUT)
        }
    }
}
