package app.smallthingz.reverb

import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class ShuttleNativePhaseTest {
    @Test fun comparesRoundedPrefixPerChannelWithoutPublishingAnArrayOrChangingInput() {
        ShuttlePcmNative.openRun().use {
            for (channels in 1..2) for (reverse in listOf(false, true)) {
                val frameBytes = channels * 2
                val input = ByteArray(1_400 * frameBytes) { (it * 73 + it / 3).toByte() }
                val original = input.copyOf()
                val step = 1220.0 / 1151.0
                val raw = ShuttlePcmNative.filter(input, 13, 1_221, channels, reverse, 1_152, 384, step)
                val tail = ByteArray(384 * frameBytes + 1)
                raw.forEachIndexed { i, f ->
                    val x = f.roundToInt().coerceIn(-32768, 32767)
                    tail[2 * i] = x.toByte()
                    tail[2 * i + 1] = (x shr 8).toByte()
                }
                val saved = tail.copyOf()
                fun accepts() = ShuttlePcmNative.coherent(input, 13, 1_221, channels, reverse, 1_152, 384, step, tail)
                assertTrue(accepts())
                assertArrayEquals(saved, tail)
                for (i in frameBytes - 1 until tail.size step frameBytes) tail[i] = tail[i].toInt().inv().toByte()
                assertFalse(accepts())
                assertArrayEquals(original, input)
            }
        }
    }

    @Test fun everyFenceCancelsAndReleasesScratchEvenDuringNestedVerification() {
        ShuttlePcmNative.openRun().use {
            val pcm = ByteArray(1_152 * 2) { (it * 17).toByte() }
            fun accepts() = ShuttlePcmNative.coherent(pcm, 0, 1_152, 1, false, 1_152, 384, 1.0, pcm)
            assertTrue(accepts())
            var count = 0
            assertTrue(withPcmConversionAdmission({ count++ }) { accepts() })
            // Outer pair, Kotlin pair, JNI pair and both sets of three 128-frame checkpoints.
            assertEquals(12, count)
            for (stop in 1..count) {
                var seen = 0
                val revoked = IllegalStateException("revoked $stop")
                val thrown = assertThrows(IllegalStateException::class.java) {
                    withPcmConversionAdmission({ if (++seen == stop) throw revoked }) { accepts() }
                }
                assertSame(revoked, thrown)
                assertTrue(accepts())
            }
            count = 0
            assertTrue(withPcmConversionAdmission({ if (++count == 8) assertTrue(accepts()) }) { accepts() })
        }
    }
}
