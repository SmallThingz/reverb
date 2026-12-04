package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class NativeLibraryEditorRestoreTest {
    private fun revision(id: String = "/recordings/same.wav", identity: String = "inode:17",
                         bytes: Long = 4096, duration: Long = 8000) =
        NativeLibraryEditors.verifiedRevision(id, 1, identity, bytes, duration)
    private fun key(revision: String?, session: String = "session", field: String = "seek",
                    verified: Boolean = true, preparing: Boolean = false) =
        NativeLibraryEditors.forPage(revision, session, verified, preparing).key(field)

    @Test fun focusWaitsForCatalogAndRangeAndRestoresOnlyTheSelectedField() {
        val fields = listOf("rename", "start", "end", "seek")
        val revision = revision()
        for (field in fields) {
            assertNull(key(revision, field = field, verified = false))
            assertNull(key(revision, field = field, preparing = true))
        }
        val keys = fields.map { key(revision, field = it) }
        assertTrue(keys.all { it != null })
        assertEquals(4, keys.toSet().size)
        assertEquals(keys, fields.map { key(revision(), field = it) })
        assertFalse(NativeLibraryEditors.forPage(revision, "session", true, true).ready)
    }

    @Test fun aReusedPathOrRetiredEditorCannotInheritADraft() {
        val original = key(revision())
        assertNotNull(original)
        assertNotEquals(original, key(revision(identity = "inode:18")))
        assertNotEquals(original, key(revision(bytes = 4097)))
        assertNotEquals(original, key(revision(duration = 8001)))
        assertNotEquals(original, key(revision(id = "/other/same.wav")))
        assertNotEquals(original, key(revision(), session = "reopened"))
        assertNull(key(revision(identity = "")))
    }

    @Test fun emptyFirstPaintPreservesRequestedPageUntilStorageReconciliation() {
        val position = NativeLibraryPagePosition()
        position.restore(2)
        position.catalog(lastPage = 0, authoritative = false)
        assertEquals(2, position.saved)
        position.catalog(lastPage = 7, authoritative = true)
        assertEquals(2, position.current)
        position.catalog(lastPage = 1, authoritative = true)
        assertEquals(1, position.saved)
        position.restore(4)
        position.catalog(lastPage = 6, authoritative = true, migrated = 3)
        assertEquals(3, position.saved)
    }
}
