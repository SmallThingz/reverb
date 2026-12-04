package app.smallthingz.reverb

import android.content.Intent
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeFieldValidationWindowTest {
    @Test fun settingsValidationRebindsTheMountedEditorWithoutEditingItsDraft() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val baseline = SettingsSnapshot(format = ExportFormat.WAV, codec = ExportCodec.PCM_16,
            channelMode = ChannelMode.MONO, source = AudioSourceMode.MIC, route = InputRouteMode.AUTO,
            sampleRate = 48_000, retentionMode = RetentionMode.TIME, oneShotRetentionTime = 5)
        val draft = SettingsUiDraft.normalized(baseline).copy(oneShotTimeText = "draft")
        val validation = validateNativeSettingsSave(baseline, draft)
        val message = activity.getString(requireNotNull(validation.errors.oneShotTime))
        val changes = mutableListOf<String>()
        val label = activity.getString(R.string.buffer_one_shot)
        fun page(error: String?) = NativeFormEntries("Settings").apply {
            edit("time.one", label, draft.oneShotTimeText, validationError = error) {}
            text("estimate.one", "Size estimate")
            error?.let { text("validation", it) }
        }.page()
        lateinit var host: FrameLayout
        var window: NativeReverbWindow? = null
        try {
            runOnDeviceMain {
                host = FrameLayout(activity)
                activity.setContentView(host)
                val renderer = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, value ->
                    if (id == "time.one") changes += value
                    true
                }
                window = renderer
                renderer.setStarted(true)
                renderer.present("settings", page(message))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val editor = checkNotNull(host.findViewWithTag<EditText>("time.one"))
                editor.setSelection(1, 4)
                val editable = editor.editableText
                fun checkNode(expected: String?) {
                    val node = editor.createAccessibilityNodeInfo()
                    try {
                        assertEquals(label, node.hintText?.toString())
                        assertEquals(expected, node.error?.toString())
                        assertEquals(expected != null, node.isContentInvalid)
                    } finally {
                        node.recycle()
                    }
                    assertNull(editor.error)
                    assertSame(editable, editor.editableText)
                    assertEquals("draft", editable.toString())
                    assertEquals(1, editor.selectionStart)
                    assertEquals(4, editor.selectionEnd)
                    assertTrue(changes.isEmpty())
                }
                checkNode(message)
                val parent = host.parent as android.view.ViewGroup
                val index = parent.indexOfChild(host)
                parent.removeView(host)
                assertFalse(editor.isAttachedToWindow)
                checkNode(null)
                parent.addView(host, index)
                assertTrue(editor.isAttachedToWindow)
                checkNode(message)
                checkNotNull(window).present("settings", page(null))
                assertSame(editor, host.findViewWithTag<EditText>("time.one"))
                checkNode(null)
                editable.append("!")
                assertEquals(listOf("draft!"), changes)
                checkNotNull(window).present("settings", page(message))
                checkNotNull(window).present("settings", NativePage("Settings", emptyList()))
                assertNull(editor.parent)
                host.addView(editor)
                val retired = editor.createAccessibilityNodeInfo()
                try {
                    assertNull(retired.error)
                    assertFalse(retired.isContentInvalid)
                } finally {
                    retired.recycle()
                    host.removeView(editor)
                }
            }
        } finally {
            runOnDeviceMain {
                try { window?.close() } finally { activity.finish() }
            }
        }
    }
}
