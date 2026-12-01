package app.smallthingz.reverb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class HistoricalPositiveReadSequenceTest {
    @Test fun contiguousPositiveReadsPreserveEveryFrame() = assertSequence(0)

    @Test fun positiveReadsAfterInjectedUpstreamGapPreserveTheJump() = assertSequence(352)

    private fun assertSequence(missingFrames: Int) {
        val frames = 352
        val identity = CaptureReadIdentity(1, 2, 3, 0, 44_100, 1, 2, 2, 0)
        val ring = CapturePcmRing(CapturePcmBudget.forFormat(44_100, 1, 2))
        for (first in listOf(0, frames + missingFrames)) {
            val pcm = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames) { pcm.putShort((first + it).toShort()) }
            pcm.flip()
            val lease = requireNotNull(ring.reserve(identity, pcm.remaining()))
            assertTrue(ring.complete(lease, pcm, frames * 2, 4, null, 5))
        }
        val actual = mutableListOf<Int>()
        repeat(2) {
            val packet = requireNotNull(ring.poll())
            val bytes = ByteArray(packet.byteCount)
            ring.transferToWriter(packet, bytes)
            ring.completePacket(packet)
            val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            while (pcm.hasRemaining()) actual += pcm.short.toInt()
        }
        assertEquals((0 until 2 * frames).map { if (it < frames) it else it + missingFrames }, actual)
        assertNull(ring.status().terminal)
        assertTrue(ring.isDrained())
    }
}
