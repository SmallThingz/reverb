package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class PersistentAudioChunkStoreLiveIdsTest {
    @Test
    fun sparseWordsAndUnsignedWrapPreserveIndependentMembership() {
        val ids = LiveChunkIds()
        val keys = listOf(UInt.MAX_VALUE - 1u, UInt.MAX_VALUE, 0u, 1u, 63u, 64u,
            0x7fffffffu, 0x80000000u)
        repeat(2) {
            keys.forEach { id ->
                assertFalse(id in ids)
                assertTrue(ids.add(id))
                assertFalse(ids.add(id))
            }
            keys.forEachIndexed { index, id ->
                assertTrue(ids.remove(id))
                assertFalse(ids.remove(id))
                keys.forEachIndexed { otherIndex, other ->
                    assertEquals(otherIndex > index, other in ids)
                }
            }
        }
    }
}
