package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class ShuttleGrainWindowTest {
    @Test fun offsetWindowMatchesDetachedInputWithoutLeakingNeighborsOrSharingOutput() {
        ShuttlePcmNative.openRun().use {
            for (channels in 1..2) for (frames in listOf(1, 2, 3, 127, 128, 129, 2_306, 6_913)) {
                val stride = channels * 2
                val first = 317
                val end = first + frames
                val pcm = ByteArray((end + 401) * stride + 1) { (it * 17 + (it shr 3)).toByte() }
                val original = pcm.copyOf()
                val detached = pcm.copyOfRange(first * stride, end * stride)
                for (rate in listOf(1f, -1f, .75f, 2f, -2f, 8f, -4_096f, Float.NaN)) {
                    var calls = 0
                    val expected = transformShuttlePcm16(detached, rate, channels)
                    val actual = renderShuttlePcm16(pcm, 0.0, first / 96_000.0, end / 96_000.0, 96_000,
                        channels, signedRate = rate, onSourceSlice = { start, stop ->
                            assertEquals(first, start)
                            assertEquals(end, stop)
                            calls++
                        })
                    assertEquals(1, calls)
                    assertArrayEquals(expected, actual)
                    actual.fill(42)
                    assertArrayEquals(original, pcm)
                }
            }
        }
    }

    @Test fun failedAdmissionLeavesSourceIntactAndScratchReusable() {
        val window = ByteArray(16_000) { it.toByte() }
        val original = window.copyOf()
        fun render() = renderShuttlePcm16(window, .1, .11, .134, 96_000, 2, signedRate = -2f)
        ShuttlePcmNative.openRun().use {
            val expected = render()
            var checks = 0
            val revoked = IllegalStateException("cancelled")
            val error = assertThrows(IllegalStateException::class.java) {
                withPcmConversionAdmission({ if (++checks == 5) throw revoked }) { render() }
            }
            assertSame(revoked, error)
            assertArrayEquals(original, window)
            assertArrayEquals(expected, render())
        }
    }
}
