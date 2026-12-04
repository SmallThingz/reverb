package app.smallthingz.reverb.nativeui

import android.app.Application
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import app.smallthingz.reverb.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi",
    shadows = [SettingsPublicationEnvironmentShadow::class])
class SettingsVisualAppearanceTest {
    @Test fun calibrationAndRetentionUseTheWindowRecipeWithTheirExistingEdits() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val root = object : FrameLayout(activity) {
            override fun hasWindowFocus() = true
        }
        activity.setContentView(root)
        // Explicit hydration below supplies the durable read while unrelated IO stays parked.
        val scope = CoroutineScope(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
        })
        val owner = NativeSettingsOwner(activity, root, activity.lifecycle, scope, true,
            isPanelActive = { true }, onThemePreview = {}, releaseInputFocus = {},
            launchDirectory = { error("Unexpected directory launch") }, onBack = {})
        val screen = settingsTestScreen(activity, owner)
        try {
            val initial = SilenceGateConfig(enabled = true)
            val values = resolveNativeSettingsRestoredDraft(SettingsUiDraft.normalized(
                SettingsSnapshot(silenceGate = encodeSilenceGate(initial))), listOf(InputRouteMode.AUTO))
            runBlocking {
                assertEquals(SettingsDraftHydrationResult.APPLIED, owner.draft.hydrate(
                    readDurable = { SettingsDraftBaseline(values, null) }, restoreFields = { it }))
            }
            val edits = mutableListOf<SilenceGateConfig>()
            owner.start { edits += decodeSilenceGate(owner.snapshot.silenceGate) }
            val items = screen.page().items
            val silence = items.indexOfFirst { it.id == "silence" }
            assertTrue(silence >= 0)
            assertEquals(listOf("curve.graph", "calibration.press", "clearance"),
                items.drop(silence + 1).take(3).map { it.id })
            val discarded = setOf(activity.getString(R.string.silence_calibration_heading),
                activity.getString(R.string.silence_calibration_hint))
            assertFalse(items.any { it.label in discarded || it.value in discarded })
            assertTrue(items.single { it.id == "clearance" }.enabled)
            edits.clear()
            screen.action("clearance", "8")
            assertEquals(listOf(initial.copy(clearanceDb = 8f)), edits)
            assertFalse(owner.calibration.running)
        } finally {
            screen.close()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    @Test fun editorAppliesDefaultAndAlternateCursorAndSelectionWithoutChangingItsBuffer() {
        val editor = EditText(RuntimeEnvironment.getApplication()).apply { setText("08"); setSelection(1) }
        val buffer = editor.text
        val accent = 0xff335577.toInt()
        ReverbSettingsAppearance.bindEditor(editor, accent)
        assertEquals(2, editor.textCursorDrawable!!.intrinsicWidth)
        assertEquals(0x66335577, editor.highlightColor)
        ReverbSettingsAppearance.bindEditor(editor, accent, 5.75f, 0x80)
        assertEquals(5, editor.textCursorDrawable!!.intrinsicWidth)
        assertEquals(0x80335577.toInt(), editor.highlightColor)
        assertSame(buffer, editor.text)
        assertEquals("08", editor.text.toString())
        assertEquals(1, editor.selectionStart)
    }
}
