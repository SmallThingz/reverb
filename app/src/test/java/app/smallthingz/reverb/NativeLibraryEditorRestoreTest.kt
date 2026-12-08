package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowState

import app.smallthingz.nativecomponents.reverb.editorKeysById
import app.smallthingz.nativecomponents.reverb.editorModelsByRestoreKey
import app.smallthingz.nativecomponents.reverb.NativeLibraryEditors
import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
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

    @Test fun restoreLookupUsesFinalEditPerIdThenLatestModelForTheSharedKey() {
        val old = NativeItem("a", "Old", kind = "edit", editorRestoreKey = "old")
        val a = old.copy(label = "Current A", editorRestoreKey = "k")
        val b = a.copy(id = "b", label = "Current B")
        val tail = a.copy(kind = "text", editorRestoreKey = "not-an-edit")
        for ((items, winner) in listOf(listOf(old, b, a, tail) to a, listOf(old, a, b, tail) to b)) {
            val keys = editorKeysById(items)
            assertEquals(mapOf("a" to "verified/k", "b" to "verified/k"), keys)
            val models = editorModelsByRestoreKey(items)
            assertEquals(setOf("verified/k"), models.keys)
            assertSame(winner, models["verified/k"])
            assertFalse(models.containsKey("verified/old"))
        }
    }

    @Test fun fallbackAndVerifiedKeysStayDistinctEvenForEmptyVerifiedText() {
        val fallback = NativeItem("k", "Fallback", kind = "edit")
        val verified = fallback.copy(id = "v", editorRestoreKey = "k")
        val empty = fallback.copy(id = "e", editorRestoreKey = "")
        val note = NativeItem("note", "Not editable", kind = "text", editorRestoreKey = "unused")
        val items = listOf(fallback, verified, empty, note)
        assertEquals(mapOf("k" to "field/k", "v" to "verified/k", "e" to "verified/"), editorKeysById(items))
        val models = editorModelsByRestoreKey(items)
        assertEquals(3, models.size)
        assertSame(fallback, models["field/k"])
        assertSame(verified, models["verified/k"])
        assertSame(empty, models["verified/"])
        for (noEdits in listOf(emptyList(), listOf(note))) {
            assertTrue(editorKeysById(noEdits).isEmpty())
            assertTrue(editorModelsByRestoreKey(noEdits).isEmpty())
        }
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

    @Test fun continuousWindowsPinExpandedRowsAndRejectRequestsFromReplacedCatalogs() {
        NativeLibraryWindowState().use { window ->
            val slots = List(1000) { NativeLibrarySlot("row.$it", "library-recording") }
            window.replace(slots)
            val revision = window.revision
            assertTrue(window.request(revision, 700, 720))
            assertEquals(listOf(12, 44) + (700 until 720).toList(), window.project(listOf("row.44", "row.12", "row.702"), 3).drop(8))
            window.replace(slots.toList())
            assertEquals(revision, window.revision)
            assertEquals(700, window.first)
            window.replace(slots.drop(1))
            assertEquals(699, window.first)
            assertFalse(window.request(revision, 0, 20))
        }
    }
}
