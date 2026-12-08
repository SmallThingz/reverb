package app.smallthingz.reverb.nativeui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.text.InputType
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewTreeObserver
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.reverb.*
import kotlinx.coroutines.Dispatchers
import org.smallthingz.ui.NativeReaderPalette
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeRenameFieldMetricsTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(descendants(root.getChildAt(index)))
    }

    private fun await(description: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            var reached = false
            runOnDeviceMain { reached = ready() }
            if (reached) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Timed out waiting for $description")
    }

    @Suppress("DEPRECATION")
    private fun withRename(dpi: Int = 160, scale: Float = 1f, support: Boolean = false,
                           restoreFocus: Boolean = false, viewportDp: Pair<Int, Int>? = null,
                           initiallyDark: Boolean? = null,
                           afterOpen: ((FrameLayout, NativeReverbWindow, NativeLibraryScreen, List<String>) -> Unit)? = null,
                           check: (EditText, TextView?) -> Unit = { _, _ -> }) {
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val resources = activity.resources
        val saved = Configuration(resources.configuration)
        val metrics = DisplayMetrics().apply { setTo(resources.displayMetrics) }
        val recording = RecordingEntity("/test/rename.wav", "Rename fixture.wav", "audio/wav", 1, 2000, 8000,
            "PCM", RecordingStorageType.FILE, "/test", "rename-metrics", createdAtMillis = 1, lastSeenAtMillis = 1)
        lateinit var host: FrameLayout
        var renderer: NativeReverbWindow? = null
        var screen: NativeLibraryScreen? = null
        val editorSubmissions = mutableListOf<String>()
        fun views() = descendants(host)
        fun field() = views().filterIsInstance<EditText>().singleOrNull { (it.tag as? String)?.endsWith(".name-edit") == true }
        fun errorView() = views().filterIsInstance<TextView>().singleOrNull {
            it.tag == (field()?.tag as? String)?.removeSuffix(".name-edit")?.plus(".name-error") &&
                it.isShown && it.text.toString() == activity.getString(R.string.rename_recording_invalid)
        }
        try {
            runOnDeviceMain {
                resources.updateConfiguration(Configuration(saved).apply { densityDpi = dpi; fontScale = scale }, null)
                host = FrameLayout(activity)
                if (viewportDp == null) activity.setContentView(host) else {
                    val density = resources.displayMetrics.density
                    val frame = FrameLayout(activity)
                    frame.addView(host, FrameLayout.LayoutParams((viewportDp.first * density).roundToInt(),
                        (viewportDp.second * density).roundToInt()))
                    activity.setContentView(frame)
                }
                val window = NativeReverbWindow(activity, host, NativeBlobBinding(activity),
                    onRenameEditorSubmit = { mount, raw ->
                        editorSubmissions += raw
                        screen?.submitRenameFromEditor(mount, raw) == true
                    }) { id, value ->
                    requireNotNull(screen).action(id, value)
                    true
                }
                renderer = window
                val route = NativeLibraryScreen(object : NativeScreenHost {
                    override val activity = activity
                    override fun invalidate() {
                        host.post { screen?.let { window.present("library", it.page()) } }
                    }
                    override fun navigate(route: String) = error(route)
                    override fun previewTheme(mode: AppThemeMode?) = Unit
                    override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
                    override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
                }, knownRecordings = { listOf(recording) }, refreshRecordings = { listOf(recording) },
                    rowIo = Dispatchers.Main.immediate, describeLocation = { _, row -> row.id })
                screen = route
                initiallyDark?.let(window::setDark)
                window.setStarted(true)
                route.start()
            }
            fun row() = views().filterIsInstance<Button>().singleOrNull {
                it.text.toString().lineSequence().first() == recording.displayName
            }
            await("mounted recording") { row()?.isShown == true && host.hasWindowFocus() }
            val ime = WindowInsetsCompat.Type.ime()
            await("recording list with IME hidden before opening Rename") {
                ViewCompat.getRootWindowInsets(host)?.isVisible(ime) == false
            }
            runOnDeviceMain {
                viewportDp?.let { (w, h) ->
                    val density = host.resources.displayMetrics.density
                    assertEquals((w * density).roundToInt(), host.width)
                    assertEquals((h * density).roundToInt(), host.height)
                }
                assertTrue(requireNotNull(row()).performLongClick())
            }
            val label = activity.getString(R.string.rename_recording)
            val deadline = SystemClock.uptimeMillis() + 5000
            var clicked = false
            do {
                val root = instrumentation.uiAutomation.rootInActiveWindow
                if (root != null) {
                    try {
                        val matches = root.findAccessibilityNodeInfosByText(label)
                        try {
                            clicked = matches.singleOrNull { it.text?.toString() == label && it.isClickable &&
                                it.isEnabled && it.isVisibleToUser }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                        } finally { matches.forEach { it.recycle() } }
                    } finally { root.recycle() }
                }
                if (!clicked) SystemClock.sleep(16)
            } while (!clicked && SystemClock.uptimeMillis() < deadline)
            assertTrue("Mounted recording menu exposed Rename", clicked)
            await("first Rename open at $viewportDp: editor focus, window focus and visible software keyboard") {
                val editor = field()
                val insets = ViewCompat.getRootWindowInsets(host)
                editor != null && editor.height > 0 && editor.hasWindowFocus() && host.findFocus() === editor &&
                    insets != null && insets.isVisible(ime) && insets.getInsets(ime).bottom > 0
            }
            afterOpen?.invoke(host, requireNotNull(renderer), requireNotNull(screen), editorSubmissions)
            if (restoreFocus) {
                lateinit var previous: EditText
                runOnDeviceMain {
                    previous = requireNotNull(field())
                    assertTrue(previous.isFocused)
                    previous.setSelection(1, 3)
                    val window = requireNotNull(renderer)
                    window.setStarted(false)
                    window.setStarted(true)
                    window.present("library", requireNotNull(screen).page())
                }
                await("remounted rename editor with restored selection and focus") {
                    val current = field()
                    current != null && current !== previous && current.isFocused &&
                        current.selectionStart == 1 && current.selectionEnd == 3
                }
            }
            if (support) {
                lateinit var focused: EditText
                runOnDeviceMain {
                    focused = requireNotNull(field())
                    assertTrue(focused.isFocused)
                    focused.editableText.clear()
                    assertTrue(focused.isFocused && focused.isShown && focused.isAttachedToWindow && focused.hasWindowFocus())
                    val connection = requireNotNull(focused.onCreateInputConnection(EditorInfo()))
                    assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
                }
                await("laid-out rename validation message") { errorView()?.height?.let { it > 0 } == true }
                runOnDeviceMain {
                    assertEquals(listOf(""), editorSubmissions)
                    assertSame(focused, field())
                    assertTrue(focused.isFocused)
                    assertEquals(0, focused.selectionStart)
                    assertEquals(0, focused.selectionEnd)
                }
            }
            runOnDeviceMain {
                val editor = requireNotNull(field())
                assertEquals(dpi / 160f, editor.resources.displayMetrics.density, .0001f)
                assertEquals(scale, editor.resources.configuration.fontScale, .0001f)
                check(editor, if (support) requireNotNull(errorView()) else null)
            }
        } finally {
            runOnDeviceMain {
                val route = screen
                screen = null
                try { route?.close() } finally {
                    try { renderer?.close() } finally {
                        try { resources.updateConfiguration(saved, metrics) } finally { activity.finish() }
                    }
                }
            }
        }
    }

    @Test fun darkToLightRetainsFocusedRenameSelectionAndActiveImeWithoutRearmingFirstOpen() =
        withRename(initiallyDark = true, afterOpen = { host, window, route, saves ->
            lateinit var editor: EditText
            lateinit var connection: android.view.inputmethod.InputConnection
            lateinit var cancel: Button
            lateinit var key: String
            val focusChanges = mutableListOf<Pair<View?, View?>>()
            val listener = ViewTreeObserver.OnGlobalFocusChangeListener { old, new -> focusChanges += old to new }
            fun assertPalette(dark: Boolean) {
                val theme = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
                val expected = ContextThemeWrapper(host.context, theme)
                val palette = NativeReaderPalette.resolve(expected, dark)
                assertEquals(palette.onSurface, editor.currentTextColor)
                assertEquals(palette.onSurfaceVariant, editor.currentHintTextColor)
                assertEquals((palette.primary and 0x00ffffff) or (102 shl 24), editor.highlightColor)
                // Sample both pixels of the 2dp focused outline at the fixture's 160dpi.
                val image = Bitmap.createBitmap(editor.width, editor.height, Bitmap.Config.ARGB_8888)
                try {
                    editor.background.draw(Canvas(image))
                    for (y in 0..1) assertEquals(palette.primary, image.getPixel(image.width / 2, y))
                } finally { image.recycle() }
            }

            try {
                runOnDeviceMain {
                    editor = host.findFocus() as EditText
                    val item = route.page().items.single { it.id == editor.tag }
                    key = requireNotNull(item.editorRestoreKey)
                    editor.setSelection(1, 4)
                    val buffer = editor.editableText
                    val before = buffer.toString()
                    val attrs = EditorInfo()
                    assertTrue(editor.isFocused && editor.isShown && editor.isAttachedToWindow && editor.hasWindowFocus())
                    connection = requireNotNull(editor.onCreateInputConnection(attrs))
                    assertEquals(EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_FORCE_ASCII or
                        EditorInfo.IME_FLAG_NO_FULLSCREEN, attrs.imeOptions)
                    assertNull(route.page().libraryRenameFocus)
                    host.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
                    assertPalette(true)
                    window.setDark(false)
                    assertSame(editor, host.findFocus())
                    assertSame(editor, host.findViewWithTag<EditText>(item.id))
                    assertSame(buffer, editor.editableText)
                    assertEquals(before, buffer.toString())
                    assertEquals(1, editor.selectionStart)
                    assertEquals(4, editor.selectionEnd)
                    assertEquals(key, route.page().items.single { it.id == item.id }.editorRestoreKey)
                    assertPalette(false)
                }
                instrumentation.waitForIdleSync()
                runOnDeviceMain {
                    assertTrue(focusChanges.isEmpty())
                    assertSame(editor, host.findFocus())
                    assertTrue(ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == true)
                    assertEquals(1, editor.selectionStart)
                    assertEquals(4, editor.selectionEnd)
                    val expected = editor.text.toString().replaceRange(1, 4, "/")
                    assertTrue(connection.commitText("/", 1))
                    assertEquals(expected, editor.text.toString())
                    assertTrue(connection.performEditorAction(EditorInfo.IME_ACTION_DONE))
                }
                await("same rename session accepted IME Done and published validation") {
                    val item = route.page().items.single { it.id == editor.tag }
                    item.editorRestoreKey == key && item.validationError == host.context.getString(R.string.rename_recording_illegal_chars) &&
                        saves == listOf(item.value)
                }
                runOnDeviceMain {
                    cancel = descendants(host).filterIsInstance<Button>().single { it.text.toString() ==
                        host.context.getString(R.string.common_cancel) }
                    cancel.isFocusableInTouchMode = true
                    assertTrue(cancel.requestFocus())
                    assertNull(route.page().libraryRenameFocus)
                    androidx.core.view.WindowCompat.getInsetsController((host.context as ComponentActivity).window,
                        cancel).hide(WindowInsetsCompat.Type.ime())
                }
                await("keyboard hidden after focus moved away") {
                    ViewCompat.getRootWindowInsets(cancel)?.isVisible(WindowInsetsCompat.Type.ime()) == false
                }
                runOnDeviceMain {
                    window.setDark(true)
                    window.present("library", route.page())
                }
                instrumentation.waitForIdleSync()
                runOnDeviceMain {
                    assertSame(cancel, host.findFocus())
                    assertEquals(listOf(editor to cancel), focusChanges)
                    assertFalse(requireNotNull(ViewCompat.getRootWindowInsets(cancel)).isVisible(WindowInsetsCompat.Type.ime()))
                    assertSame(editor, host.findViewWithTag<EditText>(editor.tag))
                    assertEquals(1, saves.size)
                }
            } finally {
                runOnDeviceMain { host.viewTreeObserver.removeOnGlobalFocusChangeListener(listener) }
            }
        })

    @Test fun defaultBodyLineFitsReleased56dpContainer() {
        val samples = mutableListOf<Pair<Int, Int>>()
        val expected = mutableListOf<Pair<Int, Int>>()
        for (scale in listOf(1f, 1.8f)) withRename(dpi = 420, scale = scale) { editor, _ ->
            val metrics = editor.resources.displayMetrics
            val body = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 24f, metrics).roundToInt()
            expected += body to maxOf(147, body + 84)
            samples += editor.lineHeight to editor.height
        }
        assertEquals(63 to 147, expected.first())
        assertTrue("Larger body line at enlarged font scale", expected.last().first > 63)
        assertEquals("Measured body line and outline heights at both scales", expected, samples)
    }

    @Test fun floatPaddingSumRoundsOnceUnlikePerEdgeConstraints() {
        // 163 dpi is the representable Android density nearest 1.02. Both yield 33px
        // for the combined 32dp inset and 16px for each separately rounded edge.
        withRename(dpi = 163) { editor, _ ->
            assertEquals(24, editor.lineHeight)
            assertEquals(16, editor.compoundPaddingTop)
            assertEquals(16, editor.compoundPaddingBottom)
            assertEquals(57, editor.height)
            // Remove the ordinary 56dp minimum, which would also round up to 57px.
            editor.minimumHeight = 0
            assertEquals(57, measureHeight(editor, 1000))
        }
    }

    private fun top(view: View) = IntArray(2).also { view.getLocationOnScreen(it) }[1]

    @Test fun supportingTextIsOutsideBorderHeightAndIncludedInTotal() = withRename(support = true, initiallyDark = false) { editor, message ->
        val support = requireNotNull(message)
        val errorInk = 0xffb3261e.toInt() // released light error role
        assertTrue(support.isShown && editor.isFocused)
        assertEquals(errorInk, support.currentTextColor)
        val outline = Bitmap.createBitmap(editor.width, editor.height, Bitmap.Config.ARGB_8888)
        try {
            editor.background.draw(Canvas(outline))
            for (y in 0..1) assertEquals(errorInk, outline.getPixel(outline.width / 2, y))
        } finally { outline.recycle() }
        // Inline rename: field and support share the outer inset; the support does not
        // repeat the editor's horizontal padding or the modal field's supporting-box inset.
        assertEquals(56, editor.height)
        assertEquals(16, editor.compoundPaddingLeft)
        assertEquals(16, editor.compoundPaddingRight)
        val group = editor.parent as ViewGroup
        assertSame(group, support.parent)
        assertEquals(editor.left, support.left)
        assertEquals(editor.right, support.right)
        assertEquals(group.width, support.width)
        assertEquals(listOf(0, 0, 0, 0), listOf(support.paddingLeft, support.paddingTop,
            support.paddingRight, support.paddingBottom))
        assertFalse(support.includeFontPadding)
        val expectedSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, support.resources.displayMetrics)
        assertEquals(expectedSize, support.textSize, .01f)
        val layout = requireNotNull(support.layout)
        assertTrue(support.text.isNotEmpty() && layout.lineCount > 0)
        assertEquals(support.width, layout.width)
        assertEquals(support.text.length, layout.getLineVisibleEnd(layout.lineCount - 1))
        for (i in 0 until layout.lineCount) assertEquals(0, layout.getEllipsisCount(i))
        assertEquals(layout.height, support.measuredHeight)
        assertEquals(support.measuredHeight, support.height)
        assertEquals(top(editor) + editor.height, top(support))
        assertEquals(editor.height + layout.height, group.height)
    }

    private fun measureHeight(view: View, maximum: Int): Int {
        view.measure(View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maximum, View.MeasureSpec.AT_MOST))
        return view.measuredHeight
    }

    @Test fun sourceMinAndMaxHeightStillConstrainOversizedContent() {
        withRename { editor, _ ->
            editor.minimumHeight = 90
            assertEquals(90, measureHeight(editor, 1000))
        }
        withRename(support = true) { editor, message ->
            val support = requireNotNull(message)
            // Measure the field and its support under one constraint. A Library-wide
            // scrolling/content layer is not a field and would pass AT_MOST trivially.
            val total = top(support) + support.height - top(editor)
            val group = generateSequence(editor.parent) { it.parent }.filterIsInstance<ViewGroup>().firstOrNull {
                top(it) == top(editor) && it.height == total && descendants(it).any { child -> child === support }
            }
            assertNotNull("The mounted rename field needs a measurement boundary including its support", group)
            assertEquals(28, measureHeight(requireNotNull(group), 28))
        }
    }

    @Test fun asciiIsOnlyKeyboardHintAndRetainsSourceAutocorrect() = withRename(restoreFocus = true) { editor, _ ->
        val info = EditorInfo()
        requireNotNull(editor.onCreateInputConnection(info))
        assertEquals(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT, info.inputType)
        assertTrue(info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
        editor.editableText.append("é猫")
        assertTrue(editor.text.toString().endsWith("é猫"))
    }

    @Test fun doneContractDoesNotInheritNativeNextPreviousOrExtractUiFlags() {
        val cases = listOf(240 to 416, 360 to 560)
        val failures = cases.mapNotNull { viewport ->
            try {
                withRename(support = true, viewportDp = viewport) { editor, _ ->
                    val info = EditorInfo()
                    requireNotNull(editor.onCreateInputConnection(info))
                    assertEquals(EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_FORCE_ASCII or
                        EditorInfo.IME_FLAG_NO_FULLSCREEN, info.imeOptions)
                }
                null
            } catch (failure: AssertionError) {
                AssertionError("Rename viewport $viewport", failure)
            }
        }
        org.junit.runners.model.MultipleFailureException.assertEmpty(failures)
    }
}
