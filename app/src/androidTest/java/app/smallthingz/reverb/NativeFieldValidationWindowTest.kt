package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries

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
        fun page(error: String?) = NativeFormEntries("Settings", NativePage).apply {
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

    @Test fun validationCallbackMayStopFirstBindAndRepublishOnTheReopenedField() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        val inst = InstrumentationRegistry.getInstrumentation()
        // Same instrumentation entry as the companion selector; no new launcher dependency.
        val activity = inst.startActivitySync(Intent(inst.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        try {
            lateinit var host: FrameLayout
            lateinit var window: NativeReverbWindow
            lateinit var retired: EditText
            val id = "time.one"
            fun page(error: String?) = NativeFormEntries("Settings", NativePage).apply {
                edit(id, "Interval", "draft", validationError = error) {}
            }.page()
            fun field() = requireNotNull(host.findViewWithTag<EditText>(id))
            fun duringValidation(action: (EditText) -> Unit) = object : android.view.View.AccessibilityDelegate() {
                // Unshrunk instrumentation only: never retire while JNI is still installing fields.
                // This stack discriminator tests neither R8 names nor OS/service delivery.
                override fun sendAccessibilityEvent(v: android.view.View, eventType: Int) {
                    if (eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                        Thread.currentThread().stackTrace.any {
                            it.className == "app.smallthingz.nativecomponents.reverb.ValidatedEditText" && it.methodName == "bind"
                        }) action(v as EditText)
                    // This selector observes the local callback, not delivery to a service.
                }
            }
            fun reattachInHost(v: EditText) {
                (v.parent as? android.view.ViewGroup)?.removeView(v)
                host.addView(v)
                try {
                    assertTrue(v.isAttachedToWindow)
                    assertNull(v.accessibilityDelegate)
                    assertNull(v.createAccessibilityNodeInfo().let { n -> try { n.error } finally { n.recycle() } })
                } finally { host.removeView(v) }
            }
            runOnDeviceMain {
                val a = activity
                host = FrameLayout(a)
                a.setContentView(host)
                window = NativeReverbWindow(a, host, NativeBlobBinding(a)) { _, _ -> error("Unexpected edit") }
                window.setStarted(true)
                window.present("settings", page(null))
            }
            try {
                inst.waitForIdleSync()
                runOnDeviceMain {
                    val layer = field().parent as android.view.ViewGroup
                    window.present("settings", NativePage("Settings", emptyList()))
                    assertTrue(layer.isAttachedToWindow)
                    val mountedLayers = layer.parent as android.view.ViewGroup
                    val viewport = mountedLayers.parent as android.view.ViewGroup
                    assertSame(host, viewport.parent)
                    assertTrue(layer is app.smallthingz.nativecomponents.reverb.RecordingSummaryPlane)
                    var stops = 0
                    val foreign = duringValidation { v ->
                        assertEquals(0, stops++)
                        assertTrue(v.isAttachedToWindow)
                        assertEquals(id, v.tag)
                        assertSame(layer, v.parent)
                        retired = v
                        window.setStarted(false)
                    }
                    layer.setOnHierarchyChangeListener(object : android.view.ViewGroup.OnHierarchyChangeListener {
                        override fun onChildViewAdded(parent: android.view.View, child: android.view.View) {
                            if (child is EditText) child.accessibilityDelegate = foreign
                        }
                        override fun onChildViewRemoved(parent: android.view.View, child: android.view.View) {}
                    })
                    try { window.present("settings", page("first")) }
                    finally { layer.setOnHierarchyChangeListener(null) }
                    assertEquals(1, stops)
                    assertFalse(retired.isAttachedToWindow)
                    assertSame(foreign, retired.accessibilityDelegate)
                    retired.accessibilityDelegate = null
                    reattachInHost(retired) // orphan attach listener would reinstall validation here
                    window.setStarted(true)
                    window.present("settings", page("reopened"))
                }
                inst.waitForIdleSync()
                runOnDeviceMain {
                    val next = field()
                    assertNotSame(retired, next)
                    var events = 0
                    val foreign = duringValidation { v ->
                        assertSame(next, v)
                        if (++events == 1) window.present("settings", page("newer"))
                    }
                    next.accessibilityDelegate = foreign
                    window.present("settings", page("outer"))
                    assertEquals(2, events)
                    assertSame(next, field())
                    assertSame(foreign, next.accessibilityDelegate)
                    next.accessibilityDelegate = null
                    val parent = host.parent as android.view.ViewGroup
                    val at = parent.indexOfChild(host)
                    parent.removeView(host)
                    parent.addView(host, at)
                    val n = next.createAccessibilityNodeInfo()
                    try { assertEquals("newer", n.error?.toString()) } finally { n.recycle() }
                    window.present("settings", NativePage("Settings", emptyList()))
                    reattachInHost(next)
                }
            } finally { runOnDeviceMain { window.close() } }
        } finally { runOnDeviceMain { activity.finish() } }
    }
}
