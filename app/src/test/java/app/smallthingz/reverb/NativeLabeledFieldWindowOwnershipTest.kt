package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.MountedValidatedEditors
import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.smallthingz.nativecomponents.reverb.snapshotMountedEditor
import app.smallthingz.nativecomponents.reverb.restoreMountedEditorSelection
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.ValidatedEditText
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Actual host window/View lifecycle; no IME, device rendering or TalkBack claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeLabeledFieldWindowOwnershipTest {
    @Test fun physicalSnapshotFreezesTextAndRestoresOnlyValidDirectedEndpoints() {
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val activity = owner.get()
            val field = EditText(activity)
            val root = FrameLayout(activity).apply { isFocusableInTouchMode = true; addView(field) }
            activity.setContentView(root)
            field.setText("draft")
            assertTrue(field.requestFocus())
            val live = field.editableText
            field.setSelection(4, 1)
            var reads = 0
            val saved = snapshotMountedEditor(field) {
                assertSame(field, it)
                reads++
                true // pending request; short-circuits the insets fallback
            }
            assertEquals(1, reads)
            assertEquals(setOf("text", "start", "end", "focused", "ime"), saved.keySet())
            assertEquals("draft", saved.getString("text"))
            assertEquals(4, saved.getInt("start"))
            assertEquals(1, saved.getInt("end"))
            assertTrue(saved.getBoolean("focused"))
            assertTrue(saved.getBoolean("ime"))

            live.replace(0, live.length, "other")
            assertSame(live, field.editableText)
            assertEquals("other", live.toString())
            assertEquals("draft", saved.getString("text"))
            // The caller verifies text/session. Exercise just the physical setter on the captured buffer.
            live.replace(0, live.length, "draft")
            field.setSelection(2)
            restoreMountedEditorSelection(field, live, saved)
            assertEquals(4, field.selectionStart)
            assertEquals(1, field.selectionEnd)

            fun endpoints(start: Int?, end: Int?) = Bundle().apply {
                if (start != null) putInt("start", start)
                if (end != null) putInt("end", end)
            }
            restoreMountedEditorSelection(field, live, endpoints(0, 0))
            assertEquals(0, field.selectionStart)
            assertEquals(0, field.selectionEnd)
            for (bad in listOf(endpoints(null, 3), endpoints(3, null),
                    endpoints(-1, 3), endpoints(3, -1),
                    endpoints(6, 3), endpoints(3, 6))) {
                field.setSelection(2, 4)
                restoreMountedEditorSelection(field, live, bad)
                assertEquals(2, field.selectionStart)
                assertEquals(4, field.selectionEnd)
            }
            assertTrue(root.requestFocus())
            assertFalse(field.isFocused)
            val unfocused = snapshotMountedEditor(field) { error("Queried IME ownership without focus") }
            assertFalse(unfocused.getBoolean("focused"))
            assertFalse(unfocused.getBoolean("ime"))
        } finally { owner.pause().stop().destroy() }
    }

    @Test fun foreignDelegateSurvivesValidationReleaseAndWindowChanges() {
        val activityOwner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val activity = activityOwner.get()
            val root = FrameLayout(activity)
            activity.setContentView(root)
            val field = EditText(activity)
            val foreign = android.view.View.AccessibilityDelegate()
            field.accessibilityDelegate = foreign
            ValidatedEditText.bind(field, "Field", null, null)
            root.addView(field)
            assertSame(foreign, field.accessibilityDelegate)
            root.removeView(field)
            assertSame(foreign, field.accessibilityDelegate)
            field.accessibilityDelegate = null
            root.addView(field)
            assertNotNull(field.accessibilityDelegate)
            field.accessibilityDelegate = foreign
            ValidatedEditText.release(field)
            assertSame(foreign, field.accessibilityDelegate)
        } finally {
            activityOwner.pause().stop().destroy()
        }
    }

    @Test fun reparentedFieldSurvivesOldLayerRetirementUntilEmptyPublication() {
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val activity = owner.get()
            val a = FrameLayout(activity)
            val b = FrameLayout(activity)
            activity.setContentView(FrameLayout(activity).apply { addView(a); addView(b) })
            val field = EditText(activity).apply { tag = "name" }
            a.addView(field)
            assertTrue(field.isAttachedToWindow)
            fun items(label: String) = NativeFormEntries("Settings", NativePage).apply {
                edit("name", label, "draft", validationError = label) {}
                text("name.support", label)
            }.page().items
            var layer = a
            var publication = items("First error")
            var pass = 1L
            val plane = MountedValidatedEditors<NativeItem>(
                MountedValidatedEditors.Admission { l, rows, epoch, handle, covered ->
                    l === layer && rows === publication && epoch == pass && handle == 7L && !covered
                }, { it.trimBoundaryProgress })
            fun bind() = assertTrue(plane.reconcile(layer, publication, pass, 7L, false))
            fun owned() = mutableListOf<EditText>().also { plane.appendTo(it) }
            fun errorText(): String? {
                val n = field.createAccessibilityNodeInfo()
                return try { n.error?.toString() } finally { n.recycle() }
            }
            bind()
            assertSame(field, owned().single())
            assertEquals("First error", errorText())

            a.removeView(field)
            b.addView(field)
            layer = b
            publication = items("Second error")
            pass++
            bind()
            plane.retire(a)
            assertSame(b, field.parent)
            assertSame(field, owned().single())
            assertEquals("Second error", errorText())

            publication = NativePage("Settings", emptyList()).items
            pass++
            bind()
            assertTrue(owned().isEmpty())
            assertNull(field.accessibilityDelegate)
            b.removeView(field)
            b.addView(field)
            assertTrue(field.isAttachedToWindow)
            assertNull(field.accessibilityDelegate)
            assertNull(errorText())
        } finally { owner.pause().stop().destroy() }
    }

    @Test fun retainedFieldReacquiresValidationAcrossRealWindowDetachAndResetsWithoutEditing() {
        val owner = Robolectric.buildActivity(Activity::class.java)
        var primary: Throwable? = null
        try {
            owner.setup().visible()
            val activity = owner.get()
            val root = FrameLayout(activity)
            activity.setContentView(root)
            val editor = EditText(activity).apply {
                hint = "Native hint"
                setText("draft")
                setSelection(1, 4)
            }
            val editable = editor.editableText
            var edits = 0
            editor.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { edits++ }
                override fun afterTextChanged(s: Editable?) = Unit
            })
            fun present(error: String?): NativePage {
                val entries = NativeFormEntries("Settings", NativePage)
                entries.edit("name", "Recording name", "draft", validationError = error) {}
                entries.text("name.support", error ?: "Choose a name")
                val page = entries.page()
                val item = page.items.single { it.kind == "edit" }
                ValidatedEditText.bind(editor, item.label, item.validationError, null)
                return page
            }
            present("Name unavailable")
            fun node(expectedHint: String, expectedError: String?) {
                val info = editor.createAccessibilityNodeInfo()
                try {
                    assertEquals(expectedHint, info.hintText?.toString())
                    assertEquals(expectedError, info.error?.toString())
                    assertEquals(expectedError != null, info.isContentInvalid)
                } finally { info.recycle() }
            }
            fun draftRetained() {
                assertSame(editable, editor.editableText)
                assertEquals("draft", editable.toString())
                assertEquals(1, editor.selectionStart)
                assertEquals(4, editor.selectionEnd)
                assertEquals(0, edits)
                assertNull(editor.error)
            }
            root.addView(editor)
            assertTrue(editor.isAttachedToWindow)
            node("Recording name", "Name unavailable")
            draftRetained()
            root.removeView(editor)
            assertFalse(editor.isAttachedToWindow)
            node("Native hint", null)
            draftRetained()
            root.addView(editor)
            assertTrue(editor.isAttachedToWindow)
            node("Recording name", "Name unavailable")
            draftRetained()
            val cleared = present(null)
            node("Recording name", null)
            assertEquals("Choose a name", cleared.items.single { it.id == "name.support" }.label)
            root.removeView(editor)
            node("Native hint", null)
            root.addView(editor)
            node("Recording name", null)
            draftRetained()
            ValidatedEditText.release(editor)
            node("Native hint", null)
            root.removeView(editor)
            root.addView(editor)
            node("Native hint", null)
            draftRetained()
            editable.append("!")
            assertEquals("draft!", editor.text.toString())
            assertEquals("The application listener remains installed exactly once", 1, edits)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            var cleanupFailure: Throwable? = null
            for (cleanup in listOf<() -> Unit>(
                { owner.pause(); Unit }, { owner.stop(); Unit }, { owner.destroy(); Unit },
            )) {
                try { cleanup() } catch (failure: Throwable) {
                    val previous = primary ?: cleanupFailure
                    if (previous == null) cleanupFailure = failure
                    else if (previous !== failure) previous.addSuppressed(failure)
                }
            }
            if (primary == null) cleanupFailure?.let { throw it }
        }
    }
}
