package app.smallthingz.reverb

import java.util.Random
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class ShuttleOwnedGrainTest {
    @Test fun ownedPublicationMatchesDetachedOracleAcrossShortAndChangingGrains() {
        val rng = Random(44100L)
        for (rate in listOf(44_100, 48_000, 96_000)) for (channels in 1..2) {
            val frameBytes = channels * 2
            val nominal = (rate * .008).roundToInt()
            val edge = (rate * .002).roundToInt()
            var pending = ByteArray(0)
            val sizes = (1..12).toList() + listOf(127, 128, 129, 1_152, 1_153, 2_304, 2_304, 2_305) +
                List(160) { rng.nextInt(2_305) + 1 }
            for (frames in sizes) {
                val pcm = ByteArray(frames * frameBytes).also(rng::nextBytes)
                val overlap = shuttleOverlapFrames(frames, nominal)
                val entrance = if (frames <= 2) frames / 2 else minOf(overlap, edge)
                val isolated = pcm.copyOf()
                val expected = windowShuttlePcm16(pcm, entrance, channels)
                assertTrue(ShuttlePcmNative.prepareGrain(isolated, ByteArray(0), channels, rate, true).isEmpty())
                assertArrayEquals(expected, isolated)
                if (frames <= 2) continue
                val old = crossfadeShuttlePcm16(pending, pcm, overlap, channels, entrance)
                val next = ShuttlePcmNative.prepareGrain(pcm, pending, channels, rate, false)
                val count = pcm.size - next.size
                assertEquals(old.output.size, count)
                assertArrayEquals(old.output, pcm.copyOf(count))
                assertArrayEquals(old.tail, next)
                assertNotSame(next, pcm)
                if (pending.size == next.size) assertSame(pending, next)
                pcm.fill(0)
                assertArrayEquals(old.tail, next)
                pending = next
            }
        }
    }

    @Test fun invalidOrAliasedOwnershipFailsBeforeEditingEitherPacket() {
        val data = ByteArray(192) { (it * 13).toByte() }
        val original = data.copyOf()
        for (held in listOf(data, ByteArray(3), ByteArray(4))) {
            assertThrows(IllegalStateException::class.java) {
                ShuttlePcmNative.prepareGrain(data, held, 2, 48_000, isolated = held.size == 4)
            }
            assertArrayEquals(original, data)
        }
    }
}
