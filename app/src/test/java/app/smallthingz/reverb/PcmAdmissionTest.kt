package app.smallthingz.reverb

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class PcmAdmissionTest {
    private val id = "01234567-89ab-cdef-0123-456789abcdef"
    private val proof = DurablePcmPins.ObjectProof("pcm-00000", "stat:", Long.MAX_VALUE - 1, 1, 0,
        "/tmp/音/chunks/4294967295", "legacy", "legacy")

    @Test fun canonicalUuidAndPinNamesOnly() {
        val root = File("/jobs")
        val journal = DurableSaveJournal(root)
        assertEquals(File(root, id), journal.directory(id))
        assertTrue(DurablePcmBatchReferences.isBatchName("batch-$id"))
        for (bad in listOf(id.uppercase(), id.drop(1), id + "0", id.replace('-', '.'), "0-0-0-0-1", "１" + id.drop(1))) {
            assertFalse(DurablePcmBatchReferences.isBatchName("batch-$bad"))
            assertEquals("Invalid save identity", assertThrows(IOException::class.java) { journal.directory(bad) }.message)
            assertEquals("Invalid PCM reference owner",
                assertThrows(IOException::class.java) { DurablePcmBatchReferences.file(root, bad) }.message)
        }
        for (name in listOf("pcm-", "pcm-000001", "pcm-१", "pcm-+1", "pcm-1/", "pcm-1\n"))
            assertThrows(IOException::class.java) { DurablePcmPins.pinnedFilePath(root, name) }
    }

    @Test fun exactNormalizedPathsAndUnsignedDecimalChunks() {
        val limit = "/" + "a".repeat(8192 - "/".length - "/chunks/1".length) + "/chunks/1"
        for (path in listOf("/chunks/0", proof.sourcePath, limit, "/../chunks/1", "/x/drive:/chunks/1"))
            assertEquals(path, DurablePcmPins.checkedSourcePath(path).path)
        for (path in listOf(limit + "1", "/drive:/chunks/1", "/x//chunks/1", "/x/./chunks/1",
            "/x/../chunks/1", "chunks/1", "/x\r/chunks/1", "/x/chunks/4294967296", "/x/chunks/٠", "/x/chunks/00"))
            assertThrows(IOException::class.java) { DurablePcmPins.checkedSourcePath(path) }
    }

    @Test fun signedOffsetOverflowAndBlankOrOversizeIdentitiesAreRejected() {
        val good = DurablePcmBatchReferences.encode(id, listOf(proof))
        assertEquals(proof, DurablePcmBatchReferences.decode(good, id)[proof.sourcePath])
        for (bad in listOf(proof.copy(name = "pcm-01z"), proof.copy(payloadBytes = 2), proof.copy(payloadOffset = -1),
            proof.copy(payloadBytes = 0), proof.copy(identity = "stat"), proof.copy(identity = "stat:" + "x".repeat(508)),
            proof.copy(sourceDirectoryIdentity = "\u00a0\u202f"), proof.copy(storeDirectoryIdentity = "\u3000"),
            proof.copy(storeDirectoryIdentity = "x".repeat(513)))) {
            assertEquals("Invalid PCM batch proof", assertThrows(IOException::class.java) {
                DurablePcmBatchReferences.encode(id, listOf(bad))
            }.message)
        }
    }
}
