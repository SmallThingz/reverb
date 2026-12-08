package app.smallthingz.reverb.nativeui

import android.app.Application
import android.os.Bundle
import android.view.KeyEvent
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

    private fun CatalogWindowFixture.checkRenameSlot(editor: EditText, support: TextView? = null) {
        val layers = viewport.getChildAt(0) as android.view.ViewGroup
        val group = editor.parent as android.view.ViewGroup
        assertSame(layers.getChildAt(1), group.parent)
        val scene = bounds(layers)
        val width = viewport.width - viewport.paddingLeft - viewport.paddingRight
        assertEquals(width, scene.width())
        val density = editor.resources.displayMetrics.density
        val gutter = Math.round(16f * density)
        assertTrue(width > 4 * gutter)
        val catalog = app.smallthingz.reverb.NativeReverbWindow::class.java.getDeclaredField("catalog").let {
            it.isAccessible = true
            it.get(window) as app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost
        }
        val slot = (editor.tag as String).removeSuffix(".name-edit") + ".open"
        val start = requireNotNull(catalog.measuredTop(slot))
        assertTrue(start >= 0)
        val field = bounds(editor)
        assertEquals(scene.top + start + Math.round(6f * density), field.top)
        assertEquals(scene.left + 2 * gutter, field.left)
        assertEquals(scene.right - 2 * gutter, field.right)
        support?.let {
            assertSame(group, it.parent)
            assertTrue(it.isShown && it.height > 0)
            val error = bounds(it)
            assertEquals(field.left, error.left)
            assertEquals(field.right, error.right)
            assertEquals(field.bottom, error.top)
        }
    }

    private fun CatalogWindowFixture.focusEditorForSubmit(editor: EditText) {
        assertTrue(editor.isAttachedToWindow && editor.isShown && editor.hasWindowFocus())
        assertTrue(editor.requestFocus())
        assertSame(editor, board.findFocus())
        assertTrue(editor.isFocused)
    }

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
        f.focusEditorForSubmit(editor)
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
            val prefix = id.removeSuffix(".name-edit")
            fun checkEditorNode(raw: String, error: String?) {
                assertSame(editor, f.field())
                val node = editor.createAccessibilityNodeInfo()
                try {
                    assertTrue(node.isEditable)
                    assertEquals(raw, node.text?.toString())
                    assertEquals(error != null, node.isContentInvalid)
                    assertEquals(error, node.error?.toString())
                } finally { node.recycle() }
            }
            checkEditorNode(editor.text.toString(), null)
            replace(invalid)
            assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
            f.settle()
            val message = f.activity.getString(R.string.rename_recording_illegal_chars)
            assertTrue(calls.isEmpty())
            assertEquals(message, f.item().validationError)
            assertEquals(message, f.library.page().items.single { it.id == id.removeSuffix(".name-edit") + ".name-error" }.label)
            val support = requireNotNull(f.board.findViewWithTag<TextView>(id.removeSuffix(".name-edit") + ".name-error"))
            assertTrue(support.isShown)
            f.checkRenameSlot(editor, support)
            assertEquals(message, support.text.toString())
            checkEditorNode(invalid, message)
            assertEquals(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE, support.accessibilityLiveRegion)
            val supportNode = support.createAccessibilityNodeInfo()
            try {
                assertEquals(message, supportNode.text.toString())
                assertEquals(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE, supportNode.liveRegion)
            } finally { supportNode.recycle() }
            assertEquals(invalid, editor.text.toString())
            assertEquals(invalid.length, editor.selectionStart)
            assertEquals(invalid.length, editor.selectionEnd)
            assertSame(editor, f.field())
            assertEquals(row.id, f.library.screen.saveState().getString("id"))
            replace("line\n😀")
            assertNull(editor.transformationMethod)
            replace("x".repeat(5001) + "/")
            replace("corrected")
            f.settle()
            checkEditorNode("corrected", null)
            assertNull(f.item().validationError)
            assertSame(support, f.board.findViewWithTag<TextView>("$prefix.name-error"))
            assertEquals(android.view.View.GONE, support.visibility)
            assertTrue(support.text.isEmpty())
            assertFalse(f.library.page().items.any { it.id == "$prefix.name-error" })
            assertTrue(calls.isEmpty())
            allowCorrection = true
            assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
            f.settle()
            assertEquals(listOf(row to "corrected"), calls)
        } finally { connection.closeConnection() }
    }

    @Test fun refusedRenameKeepsPhysicalDraftThroughVerificationButNotANewEntry() =
        CatalogWindowFixture(count = 1).use { f ->
            val row = f.library.catalog.single()
            val result = kotlinx.coroutines.CompletableDeferred<RecordingEntity?>()
            val proof = kotlinx.coroutines.CompletableDeferred<List<RecordingEntity>>()
            val submitted = mutableListOf<Pair<RecordingEntity, String>>()
            f.library.renameRecording = { _, record, name ->
                submitted += record to name
                result.await() // only this inert callback; never a repository call
            }
            f.library.menu(row, "rename")
            f.settle()
            val editor = f.field()
            val raw = "locally edited name"
            editor.setText(raw)
            f.settle()
            val buffer = editor.editableText
            val fieldId = f.item().id
            val supportId = fieldId.removeSuffix(".name-edit") + ".name-error"
            val support = requireNotNull(f.board.findViewWithTag<TextView>(supportId))
            val savedKey = requireNotNull(f.item().editorRestoreKey)
            val saved = Bundle(f.library.screen.saveState())
            assertEquals(raw, saved.getString("draft"))
            assertEquals(android.view.View.GONE, support.visibility)
            fun retained() {
                assertSame(editor, f.field())
                assertTrue(editor.isAttachedToWindow)
                assertSame(buffer, editor.editableText)
                assertEquals(raw, buffer.toString())
                assertEquals(raw, f.item().value)
                assertSame(support, f.board.findViewWithTag<TextView>(supportId))
            }
            val scans = f.library.scans
            try {
                val done = f.library.page().items.single { it.id.endsWith(".save") && it.enabled }
                f.library.tap(done.id)
                f.settle()
                retained()
                assertEquals(listOf(row to raw), submitted)
                assertFalse(editor.isEnabled)
                f.library.scanGate = proof
                assertTrue(result.complete(null))
                f.settle()
                assertTrue(f.library.scans > scans && !proof.isCompleted)
                assertFalse(f.library.page().editorsReady)
                assertNull(f.item().editorRestoreKey)
                retained()
                val reason = f.activity.getString(R.string.rename_recording_rejected)
                assertEquals(reason, f.item().validationError)
                assertEquals(android.view.View.VISIBLE, support.visibility)
                assertEquals(reason, support.text.toString())

                // Establish a selection only now, after submit-disable and visible refusal.
                // Focus acquisition/loss or another enabled-state transition has its own stock policy.
                editor.setSelection(11, 3)
                assertEquals(11 to 3, editor.selectionStart to editor.selectionEnd)
                val wasEnabled = editor.isEnabled
                var focusTransfers = 0
                val tree = editor.viewTreeObserver
                val focus = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { old, next ->
                    if (old === editor || next === editor) focusTransfers++
                }
                tree.addOnGlobalFocusChangeListener(focus)
                try {
                    assertTrue(proof.complete(listOf(row.copy())))
                    f.settle()
                } finally { if (tree.isAlive) tree.removeOnGlobalFocusChangeListener(focus) }
                assertTrue(f.library.page().editorsReady)
                assertEquals(savedKey, f.item().editorRestoreKey)
                retained()
                if (focusTransfers == 0 && wasEnabled == editor.isEnabled) {
                    assertEquals(11 to 3, editor.selectionStart to editor.selectionEnd)
                }
                assertEquals(reason, support.text.toString())

                // Validation may differ on restore: this tests physical ownership, not a sameScene fast path.
                // Re-enter through verified saved state, with no intervening Window.present.
                // Equal restore keys are not authority to reuse a prior physical editing session.
                f.library.scanGate = null
                assertTrue(f.library.screen.back())
                f.library.screen.restoreState(saved)
                f.library.idle()
                assertEquals(savedKey, f.item().editorRestoreKey)
                f.settle()
                assertEquals(fieldId, f.item().id)
                assertNotSame(editor, f.field())
                assertFalse(editor.isAttachedToWindow)
                assertNotSame(buffer, f.field().editableText)
                assertFalse(support.isAttachedToWindow)
                assertEquals(raw, f.field().text.toString())
                assertEquals(listOf(row to raw), submitted)
            } finally {
                result.complete(null)
                proof.complete(listOf(row))
                f.library.scanGate = null
            }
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

    @Test fun sameSessionPublicationPreservesCompositionOnlyWhileRawTextAgrees() =
        CatalogWindowFixture(count = 1).use { f ->
            f.library.menu(f.library.catalog.single(), "rename")
            f.settle()
            val editor = f.field()
            val id = f.item().id
            val owner = requireNotNull(f.item().editorRestoreKey)
            val before = f.item().value
            val draft = "abcdefghij"
            assertNotEquals(before, draft)
            val connection = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
            try {
                // The field already has the new text when its newly changed page is published.
                assertTrue(connection.setSelection(0, editor.length()))
                assertTrue(connection.commitText(draft, 1))
                assertEquals(draft, f.item().value)
                val buffer = editor.editableText
                assertTrue(connection.setComposingRegion(1, 3))
                editor.setSelection(8, 2)
                fun verify(start: Int, end: Int, composingStart: Int, composingEnd: Int) {
                    assertSame(editor, f.field())
                    assertEquals(id, f.item().id)
                    assertEquals(owner, f.item().editorRestoreKey)
                    assertEquals(start, editor.selectionStart)
                    assertEquals(end, editor.selectionEnd)
                    val text = editor.editableText
                    assertEquals(composingStart, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(text))
                    assertEquals(composingEnd, android.view.inputmethod.BaseInputConnection.getComposingSpanEnd(text))
                }
                verify(8, 2, 1, 3)
                f.actions.clear()
                f.render()
                assertSame(buffer, editor.editableText)
                assertEquals(draft, buffer.toString())
                verify(8, 2, 1, 3)

                // Change the actual screen draft, not the widget. The same mounted editor
                // must reconcile the conflict on present, without publishing another edit.
                f.library.screen.action(id, "WXYZ")
                assertEquals("WXYZ", f.item().value)
                assertEquals(draft, editor.text.toString())
                f.render()
                assertEquals("WXYZ", editor.text.toString())
                verify(4, 2, -1, -1) // clamp high anchor only; do not sort or collapse
                assertFalse(id in f.actions)
            } finally { connection.closeConnection() }
        }

    // Android 13 and 15 framework key/editor-action linkage; no keyboard service or valid rename.
    @Config(sdk = [33, 35])
    @Test fun focusedPhysicalEnterSubmitsOnFirstDownOnlyAndSoftDoneIsIndependent() =
        CatalogWindowFixture(count = 1).use { f ->
            f.library.renameRecording = { _, _, _ -> error("Invalid draft reached rename writer") }
            f.library.menu(f.library.catalog.single(), "rename")
            f.settle()
            val editor = f.field()
            val id = f.item().id
            val mount = requireNotNull(f.library.page().renameLiveMount)
            f.library.screen.action(id, invalid)
            f.render()
            assertEquals(invalid, editor.text.toString())
            f.focusEditorForSubmit(editor)
            val connection = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
            try {
                f.actions.clear()
                fun submissions(): Int {
                    assertTrue(f.renameSubmissions.all { (owner, raw) -> owner === mount && raw == invalid })
                    assertFalse(f.actions.any { it.endsWith(".save") })
                    return f.renameSubmissions.size
                }
                assertEquals(0, submissions())
                fun stroke(code: Int, meta: Int, eligible: Boolean, cancelled: Boolean = false) {
                    val before = submissions()
                    val t = android.os.SystemClock.uptimeMillis()
                    fun key(action: Int, repeat: Int, flags: Int) {
                        assertSame(editor, f.board.findFocus())
                        f.board.dispatchKeyEvent(KeyEvent(t, t, action, code, repeat, meta,
                            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags,
                            android.view.InputDevice.SOURCE_KEYBOARD))
                    }
                    val flags = if (cancelled) KeyEvent.FLAG_CANCELED else 0
                    val expected = before + if (eligible) 1 else 0
                    key(KeyEvent.ACTION_DOWN, 0, flags)
                    assertEquals("initial DOWN: code=$code meta=$meta", expected, submissions())
                    key(KeyEvent.ACTION_DOWN, 1, flags)
                    assertEquals("repeated DOWN", expected, submissions())
                    key(KeyEvent.ACTION_UP, 0, flags)
                    assertEquals("UP must not submit", expected, submissions())
                    assertSame(editor, f.field())
                    assertEquals(invalid, editor.text.toString())
                }
                stroke(KeyEvent.KEYCODE_ENTER, 0, true)
                stroke(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.META_SHIFT_ON, true)
                stroke(KeyEvent.KEYCODE_ENTER, KeyEvent.META_CTRL_ON, true)
                stroke(KeyEvent.KEYCODE_ENTER, KeyEvent.META_ALT_ON, false)
                stroke(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.META_META_ON, false)
                stroke(KeyEvent.KEYCODE_ENTER, 0, false, cancelled = true)
                val beforeDone = submissions()
                assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
                assertEquals(beforeDone + 1, submissions())
                assertEquals(invalid, f.item().value)
                assertNotNull(f.item().validationError)

                val beforeBlur = submissions()
                f.library.owner.windowFocusChanged(false)
                try {
                    assertSame(editor, f.field())
                    assertTrue(editor.isAttachedToWindow && editor.isShown && editor.isEnabled)
                    assertFalse(editor.hasWindowFocus())
                    connection.performEditorAction(EditorInfo.IME_ACTION_DONE)
                    assertEquals(beforeBlur, submissions())
                } finally { f.library.owner.windowFocusChanged(true) }
                assertTrue(editor.hasWindowFocus())

                // A disabled publication, not a real outstanding write. Focus may move on
                // disable; target the captured real editor directly to challenge stale delivery.
                val page = f.library.page()
                f.window.present("library", page.copy(items = page.items.map {
                    if (it.id == id) it.copy(enabled = false) else it
                }))
                assertSame(editor, f.field())
                assertFalse(editor.isEnabled)
                val blocked = submissions()
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    editor.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER))
                }
                connection.performEditorAction(EditorInfo.IME_ACTION_DONE)
                assertEquals(blocked, submissions())
            } finally { connection.closeConnection() }
        }

    @Test fun blankDoneRejectsButtonButCurrentEditorCanReportLocalValidation() =
        CatalogWindowFixture(count = 1).use { f ->
            val row = f.library.catalog.single()
            var writes = 0
            f.library.renameRecording = { _, _, _ -> writes++; error("Invalid name reached writer") }
            f.library.menu(row, "rename")
            f.settle()
            val editor = f.field()
            val prefix = f.item().id.removeSuffix(".name-edit")
            val save = "$prefix.save"
            fun done() = requireNotNull(f.board.findViewWithTag<android.widget.Button>(save))
            fun checkFooterInk(canSave: Boolean) {
                val cancel = requireNotNull(f.board.findViewWithTag<android.widget.Button>("$prefix.cancel"))
                val confirm = done()
                assertTrue(cancel.isShown && cancel.isEnabled && confirm.isShown)
                assertEquals(canSave, confirm.isEnabled)
                // This fixture runs on SDK 35 and leaves the Window in the Activity's night mode.
                val config = f.activity.resources.configuration
                val dark = (config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                val primary = f.activity.getColor(if (dark) android.R.color.system_primary_dark
                    else android.R.color.system_primary_light)
                val onSurface = f.activity.getColor(if (dark) android.R.color.system_on_surface_dark
                    else android.R.color.system_on_surface_light)
                assertEquals(primary, cancel.currentTextColor)
                assertEquals(if (canSave) primary else (onSurface and 0x00ffffff) or (97 shl 24),
                    confirm.currentTextColor)
            }
            checkFooterInk(true)
            fun blank(raw: String) {
                editor.setText(raw)
                f.settle()
                assertSame(editor, f.field())
                assertEquals(raw, f.item().value)
                assertTrue(editor.isEnabled)
                assertFalse(f.library.page().items.single { it.id == save }.enabled)
                assertTrue(done().isShown)
                assertFalse(done().isEnabled)
                checkFooterInk(false)
                done().performClick()
                f.library.screen.action(save, "") // Even a delayed button dispatch is not a submit.
                f.settle()
                assertNull(f.item().validationError)
                assertTrue(f.renameSubmissions.isEmpty())
                assertEquals(0, writes)
            }
            blank("")
            val spaces = "   "
            blank(spaces)
            f.focusEditorForSubmit(editor)
            val connection = requireNotNull(editor.onCreateInputConnection(EditorInfo()))
            try {
                assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
            } finally { connection.closeConnection() }
            f.settle()
            val (mount, submitted) = f.renameSubmissions.single()
            assertEquals(spaces, submitted)
            assertEquals(spaces, f.item().value)
            assertEquals(f.activity.getString(R.string.rename_recording_invalid), f.item().validationError)
            assertSame(editor, f.field())
            assertEquals(0, writes)

            editor.setText("bad/name")
            f.settle()
            assertNull(f.item().validationError)
            assertFalse(f.library.screen.submitRenameFromEditor(mount, spaces))
            assertTrue(f.library.page().items.single { it.id == save }.enabled)
            assertTrue(done().isEnabled)
            checkFooterInk(true)
            assertTrue(done().performClick())
            f.settle()
            assertEquals(f.activity.getString(R.string.rename_recording_illegal_chars), f.item().validationError)
            assertEquals(1, f.renameSubmissions.size) // Visible Done did not use the IME port.

            f.library.tap("$prefix.cancel")
            f.library.menu(row, "rename")
            f.settle()
            f.field().setText(spaces)
            f.settle()
            assertFalse(f.library.screen.submitRenameFromEditor(mount, spaces))
            assertNull(f.item().validationError)
            assertEquals(0, writes)
        }

    @Test fun inlineRenameReplacesOnlyTheSelectedFaceAndOrdersItsActions() =
        CatalogWindowFixture(count = 2).use { f ->
            val target = f.library.catalog.minBy { f.slots.indexOf(f.library.row(it).id) }
            val open = f.library.row(target).id
            val neighbor = f.library.row(f.library.catalog.single { it !== target }).id
            val prefix = open.removeSuffix(".open")
            assertEquals("$prefix.open", open)
            val slots = f.slots.toList()
            assertTrue(open in slots && neighbor in slots)
            fun button(id: String) = requireNotNull(f.board.findViewWithTag<android.widget.Button>(id)).also {
                assertTrue(it.isAttachedToWindow && it.isShown && it.width > 0 && it.height > 0)
            }
            button(open)
            button(neighbor)

            f.library.menu(target, "rename")
            f.settle()
            val ids = f.library.page().items.map { it.id }
            assertEquals(slots, f.slots)
            assertTrue(neighbor in ids && open !in ids && "$prefix.name" !in ids)
            assertNull(f.board.findViewWithTag<android.view.View>(open))
            assertNull(f.board.findViewWithTag<android.view.View>("$prefix.name"))
            button(neighbor)
            val editor = f.field()
            assertEquals("$prefix.name-edit", editor.tag)
            f.checkRenameSlot(editor)
            assertTrue(editor.isAttachedToWindow && editor.isShown)
            val support = requireNotNull(f.board.findViewWithTag<TextView>("$prefix.name-error"))
            assertTrue(support.isAttachedToWindow)
            assertSame(editor.parent, support.parent)
            assertEquals(android.view.View.GONE, support.visibility)

            val cancel = "$prefix.cancel"
            val done = "$prefix.save"
            assertTrue(ids.indexOf(cancel) >= 0 && ids.indexOf(cancel) < ids.indexOf(done))
            val first = button(cancel)
            val second = button(done)
            // Read the resource origin of the installed drawable in this Robolectric fixture,
            // not the role/tag that the binder used to select it.
            fun checkStartArt(button: android.widget.Button, resource: Int) {
                val relative = button.compoundDrawablesRelative
                val art = requireNotNull(relative[0])
                assertNull(relative[1])
                assertNull(relative[2])
                assertNull(relative[3])
                val density = button.resources.displayMetrics.density
                val size = Math.round(19f * density)
                assertEquals(android.graphics.Rect(0, 0, size, size), art.bounds)
                assertEquals(Math.round(7f * density), button.compoundDrawablePadding)
                assertEquals(resource, org.robolectric.Shadows.shadowOf(art).createdFromResId)
            }
            checkStartArt(first, R.drawable.reverb_icon_close)
            checkStartArt(second, R.drawable.reverb_icon_check)
            val a = f.bounds(first)
            val b = f.bounds(second)
            val field = f.bounds(editor)
            val rtl = f.board.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            val gap = Math.round(6f * editor.resources.displayMetrics.density)
            val cap = field.width()
            fun probe(v: android.widget.Button, width: Int, mode: Int): Pair<Int, Int> {
                val w = v.width
                val h = v.height
                try {
                    v.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, mode), android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED))
                    return v.measuredWidth to v.measuredHeight
                } finally {
                    v.measure(android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY))
                }
            }
            val ca = probe(first, cap, android.view.View.MeasureSpec.AT_MOST).first
            val cb = probe(second, cap, android.view.View.MeasureSpec.AT_MOST).first
            val stack = ca + cb > cap
            val wa = if (stack) maxOf(ca, cb) else ca
            val wb = if (stack) wa else cb
            val ha = probe(first, wa, android.view.View.MeasureSpec.EXACTLY).second
            val hb = probe(second, wb, android.view.View.MeasureSpec.EXACTLY).second
            assertEquals(wa, a.width())
            assertEquals(wb, b.width())
            assertEquals(if (stack) ha else maxOf(ha, hb), a.height())
            assertEquals(if (stack) hb else maxOf(ha, hb), b.height())
            assertEquals(field.bottom + gap, a.top)
            assertEquals(if (stack) a.bottom else a.top, b.top)
            if (rtl) assertEquals(field.left, b.left) else assertEquals(field.right, b.right)
            if (stack) assertEquals(a.left, b.left)
            else if (rtl) assertEquals(b.right, a.left) else assertEquals(a.right, b.left)
            val catalog = app.smallthingz.reverb.NativeReverbWindow::class.java.getDeclaredField("catalog").let {
                it.isAccessible = true
                it.get(f.window) as app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost
            }
            assertEquals(slots.indexOf(open) + 1, slots.indexOf(neighbor))
            val next = requireNotNull(catalog.measuredTop(neighbor))
            assertTrue(next >= 0)
            assertEquals(b.bottom + gap, f.bounds(f.viewport.getChildAt(0)).top + next)
        }
}
