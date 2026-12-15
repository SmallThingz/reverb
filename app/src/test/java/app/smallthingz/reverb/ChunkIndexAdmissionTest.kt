package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.OpenStore
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class ChunkIndexAdmissionTest {
    private class Owner(private val a: Long?, private val b: Long?) : ChunkStoreOpen, ChunkRecovery {
        val seen = mutableListOf<String>()
        val failure = IOException("injected ownership boundary")
        var failAt = -1
        var directory = 0
        var truncateB = false
        var generation: Long? = null
        var next: Int? = null

        private fun effect(name: String) {
            seen += name
            if (seen.lastIndex == failAt) throw failure
        }

        override fun phase(operation: Int, slot: Int): Int {
            val op = OpenStore.entries[operation]
            effect(if (op == OpenStore.DISCARD_TEMP) "temp$slot" else op.name)
            return if (op == OpenStore.PRESERVED_STATE) directory else 1
        }

        override fun slot(slot: Int, supersede: Long): ByteArray? {
            effect("slot$slot:$supersede")
            val generation = (if (slot == 0) a else b) ?: return null
            val wire = ByteBuffer.allocate(28).order(LITTLE_ENDIAN)
            wire.putInt(0x52564958).putInt(2).putLong(generation).putInt(generation.toInt()).putInt(0)
            wire.putInt(CRC32().apply { update(wire.array(), 0, 24) }.value.toInt())
            val bytes = if (slot == 1 && truncateB) wire.array().copyOf(27) else wire.array()
            return CaptureWriter.readIndex(ChunkIndexInput(ByteArrayInputStream(bytes), "slot$slot"), 28, supersede)
        }

        override fun inventory(): ChunkRecovery {
            effect("inventory")
            return this
        }

        override fun evidence(ids: IntArray, buffer: ByteArray, count: Int) = error("empty projected row")
        override fun partition(indexed: Boolean): IntArray {
            effect("partition:$indexed")
            return intArrayOf()
        }
        override fun preserve(ids: IntArray, count: Int, gaps: Int) {
            effect("preserve")
            assertEquals(0, gaps)
        }
        override fun retired(buffer: ByteArray): Int {
            effect("retired")
            return 0
        }
        override fun publish(ids: IntArray, generation: Long, next: Int) {
            effect("publish")
            assertNull(this.generation)
            this.generation = generation
            this.next = next
        }
    }

    @Test fun aAndBSelectionReadsBothSlotsAndNeverConvertsOldSlotIoIntoCorruption() {
        for (candidate in listOf(null, 19L, 20L, 21L)) {
            val owner = Owner(20, candidate)
            assertTrue(CaptureWriter.openStore(owner))
            val generation = maxOf(20L, candidate ?: 0L)
            assertEquals(generation, owner.generation)
            assertEquals(generation.toInt(), owner.next)
            assertTrue(owner.seen.indexOf("slot0:-1") < owner.seen.indexOf("slot1:20"))
        }
        val missing = Owner(null, null)
        assertTrue(CaptureWriter.openStore(missing))
        assertEquals(0L, missing.generation)
        assertTrue("partition:false" in missing.seen)
        val broken = Owner(20, 19).apply { truncateB = true }
        assertEquals("Unexpected EOF reading slot1",
            assertThrows(IOException::class.java) { CaptureWriter.openStore(broken) }.message)
        assertEquals("slot1:20", broken.seen.last())
        assertNull(broken.generation)
    }

    @Test fun bothPreservedBarriersBeforePinsAndLoadedOnlyAfterReconciliation() {
        val ordered = listOf("DIRECTORIES", "PRESERVED_STATE", "FORCE_PRESERVED", "FORCE_CHUNKS", "PRESERVED_COMPLETE",
            "RETRY_PRESERVATION", "temp0", "temp1", "slot0:-1", "slot1:5", "RECOVER_PINS", "inventory",
            "partition:true", "preserve", "retired", "publish", "LOADED", "CHECKPOINT")
        val complete = Owner(5, 6)
        assertTrue(CaptureWriter.openStore(complete))
        assertEquals(ordered, complete.seen)
        for (at in ordered.indices) {
            val owner = Owner(5, 6).apply { failAt = at }
            assertSame(owner.failure, assertThrows(IOException::class.java) { CaptureWriter.openStore(owner) })
            assertEquals(ordered.take(at + 1), owner.seen)
        }

        val absent = Owner(5, 6).apply { directory = 1 }
        val alreadySettled = Owner(5, 6).apply { directory = 3 }
        val inaccessible = Owner(5, 6).apply { directory = 2 }
        for (owner in listOf(absent, alreadySettled)) {
            assertTrue(CaptureWriter.openStore(owner))
            assertFalse("FORCE_CHUNKS" in owner.seen)
        }
        assertTrue("PRESERVED_COMPLETE" in absent.seen)
        assertFalse("PRESERVED_COMPLETE" in alreadySettled.seen)
        assertFalse(CaptureWriter.openStore(inaccessible))
        assertEquals(ordered.take(2) + "PRESERVED_UNAVAILABLE", inaccessible.seen)
    }
}
