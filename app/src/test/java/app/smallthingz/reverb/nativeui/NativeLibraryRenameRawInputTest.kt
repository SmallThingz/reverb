package app.smallthingz.reverb.nativeui

import android.app.Application
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.EditText
import app.smallthingz.reverb.R
import app.smallthingz.reverb.RecordingEntity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryRenameRawInputTest {
    private val invalid = "a".repeat(255) + "/"
    private fun CatalogWindowFixture.item() = library.page().items.single { it.id.endsWith(".name-edit") }
    private fun CatalogWindowFixture.field(): EditText = requireNotNull(board.findViewWithTag(item().id))

    @Test fun inputConnectionKeepsIllegalSuffixForDoneValidation() = CatalogWindowFixture(count = 1).use { f ->
        val row = f.library.catalog.single()
        val calls = mutableListOf<Pair<RecordingEntity, String>>()
        var allowCorrection = false
        f.library.renameRecording = { _, target, name ->
            calls += target to name
            if (!allowCorrection) throw AssertionError("Invalid rename reached repository")
            null // Simulated refusal; do not invoke storage or publish a renamed recording.
        }
        f.library.menu(row, "rename")
        f.settle()
        val editor = f.field()
        val id = f.item().id
        val connection = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
        try {
            fun replace(raw: String) {
                assertTrue(connection.setSelection(0, editor.length()))
                assertTrue(connection.commitText(raw, 1))
                assertEquals(raw, editor.text.toString())
                assertEquals(raw.length, editor.selectionEnd)
                assertEquals(raw, f.item().value)
                assertEquals(raw, f.library.screen.saveState().getString("draft"))
            }
            replace(invalid)
            assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
            f.settle()
            val message = f.activity.getString(R.string.rename_recording_illegal_chars)
            assertTrue(calls.isEmpty())
            assertEquals(message, f.item().validationError)
            assertEquals(message, f.library.page().items.single { it.id == id.removeSuffix(".name-edit") + ".name-error" }.label)
            val support = requireNotNull(f.board.findViewWithTag<TextView>(id.removeSuffix(".name-edit") + ".name-error"))
            assertTrue(support.isShown)
            assertEquals(message, support.text.toString())
            assertEquals(invalid, editor.text.toString())
            assertEquals(invalid.length, editor.selectionStart)
            assertEquals(invalid.length, editor.selectionEnd)
            assertSame(editor, f.field())
            assertEquals(row.id, f.library.screen.saveState().getString("id"))
            replace("line\n😀")
            assertNull(editor.transformationMethod)
            replace("x".repeat(5001) + "/")
            replace("corrected")
            allowCorrection = true
            assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
            f.settle()
            assertEquals(listOf(row to "corrected"), calls)
        } finally { connection.closeConnection() }
    }

    @Test fun ownerActionAndVerifiedRestoreDoNotShortenOrRepublishDraft() = CatalogWindowFixture(count = 1).use { f ->
        f.library.renameRecording = { _, _, _ -> throw AssertionError("Restore attempted rename") }
        f.library.menu(f.library.catalog.single(), "rename")
        f.settle()
        val id = f.item().id
        f.library.screen.action(id, invalid)
        val state = f.library.screen.saveState()
        assertEquals(invalid, state.getString("draft"))
        val incoming = invalid + "restored"
        f.actions.clear()
        f.library.screen.restoreState(Bundle(state).apply { putString("draft", incoming) })
        f.settle()
        val editor = f.field()
        val key = f.item().editorRestoreKey
        assertNotNull(key)
        assertEquals(state.getString("editor_owner"), f.library.screen.saveState().getString("editor_owner"))
        assertEquals(incoming, f.item().value)
        assertEquals(incoming, editor.text.toString())
        assertTrue(editor.requestFocus())
        editor.setSelection(254, 256)
        f.window.setStarted(false)
        f.window.setStarted(true)
        f.settle()
        val remount = f.field()
        assertNotSame(editor, remount)
        assertFalse(editor.isAttachedToWindow)
        assertEquals(key, f.item().editorRestoreKey)
        assertEquals(incoming, remount.text.toString())
        assertEquals(incoming, f.library.screen.saveState().getString("draft"))
        assertEquals(254, remount.selectionStart)
        assertEquals(256, remount.selectionEnd)
        assertFalse(f.actions.any { it.endsWith(".name-edit") || it.endsWith(".save") })
    }
}
