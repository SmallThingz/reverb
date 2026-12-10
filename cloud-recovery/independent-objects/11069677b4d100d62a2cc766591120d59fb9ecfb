package app.smallthingz.reverb.nativeui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import app.smallthingz.reverb.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi",
    shadows = [SettingsPublicationEnvironmentShadow::class])
class SettingsVisualAppearanceTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val recorderIntent get() = Intent(app, ReverbService::class.java)

    @Before fun registerRecorderBinding() {
        // Keep the binding valid across both Activity lifetimes in the historical-fit test.
        val binder = Robolectric.buildService(ReverbService::class.java).get().BackgroundRecorderBinder()
        shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(
            recorderIntent, ComponentName(app, ReverbService::class.java), binder)
    }

    @After fun clearRecorderBinding() {
        shadowOf(app).setComponentNameAndServiceForBindServiceForIntent(recorderIntent, null, null)
    }

    private fun withHydratedSettings(snapshot: SettingsSnapshot,
        verify: (ComponentActivity, NativeSettingsScreen, NativeSettingsOwner) -> Unit) {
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
            val values = resolveNativeSettingsRestoredDraft(SettingsUiDraft.normalized(snapshot), listOf(InputRouteMode.AUTO))
            runBlocking {
                assertEquals(SettingsDraftHydrationResult.APPLIED, owner.draft.hydrate(
                    readDurable = { SettingsDraftBaseline(values, null) }, restoreFields = { it }))
            }
            verify(activity, screen, owner)
        } finally {
            screen.close()
            scope.cancel()
            controller.pause().stop().destroy()
        }
    }

    @Test fun calibrationAndRetentionUseTheWindowRecipeWithTheirExistingEdits() {
        val initial = SilenceGateConfig(enabled = true)
        withHydratedSettings(SettingsSnapshot(silenceGate = encodeSilenceGate(initial))) { activity, screen, owner ->
            val edits = mutableListOf<SilenceGateConfig>()
            owner.start { edits += decodeSilenceGate(owner.snapshot.silenceGate) }
            val items = screen.page().items
            val silence = items.indexOfFirst { it.id == "silence" }
            assertTrue(silence >= 0)
            assertEquals(listOf("curve.graph", "calibration.press", "clearance.fit"),
                items.drop(silence + 1).take(3).map { it.id })
            val discarded = setOf(activity.getString(R.string.silence_calibration_heading),
                activity.getString(R.string.silence_calibration_hint))
            assertFalse(items.any { it.label in discarded || it.value in discarded })
            val fit = items.single { it.id == "clearance.fit" }
            assertEquals("settings-clearance", fit.kind)
            assertTrue(fit.enabled)
            assertFalse(items.any { it.id == "clearance" })
            edits.clear()
            screen.action("clearance.fit", "8.0")
            assertEquals(listOf(initial.copy(clearanceDb = 8f)), edits)
            assertFalse(owner.calibration.running)
            // A numeric draft from a previous installation survives only beside its canonical config.
            val saved = screen.saveState().apply {
                putBundle("rawEditors", android.os.Bundle().apply { putString("clearance", "-") })
                putBundle("editorModels", android.os.Bundle().apply { putString("clearance", "8.0") })
            }
            screen.restoreState(saved)
            val restored = screen.page().items
            assertEquals("-", restored.single { it.id == "clearance" }.value)
            assertFalse(restored.single { it.id == "save" }.enabled)
            screen.action("clearance.fit", "8.5")
            assertEquals(8.5f, decodeSilenceGate(owner.snapshot.silenceGate).clearanceDb, 0f)
            assertFalse(screen.page().items.any { it.id == "clearance" })
            assertFalse(screen.saveState().getBundle("rawEditors")!!.containsKey("clearance"))
        }
    }

    @Test fun fitRefitsOnlyMatchingHistoricalPeaksAtTheirMeasuredBandwidth() {
        val initial = SilenceGateConfig(enabled = true)
        val snapshot = SettingsSnapshot(sampleRate = 48_000, channelMode = ChannelMode.MONO,
            source = AudioSourceMode.MIC, route = InputRouteMode.AUTO, silenceGate = encodeSilenceGate(initial))
        val peaks = List(SILENCE_GRAPH_BINS) { -95f + it % 24 }
        val input = snapshot.silenceCalibrationInput()
        for (recorded in listOf(input, input.copy(sampleRate = 44_100))) {
            val histogram = SilenceCalibrationHistogram(recorded, 16_000, peaks)
            withHydratedSettings(snapshot.copy(silenceHistogram = encodeSilenceCalibrationHistogram(histogram))) { _, screen, owner ->
                owner.start {}
                assertTrue(screen.page().items.single { it.id == "clearance.fit" }.enabled)
                screen.action("clearance.fit", "7.25")
                screen.action("clearance.fit", "8.75")
                val expectedPoints = if (recorded == input) sampledSilenceCurve(peaks, 8_000, 8.75f) else initial.points
                assertEquals(initial.copy(clearanceDb = 8.75f, points = expectedPoints),
                    decodeSilenceGate(owner.snapshot.silenceGate))
                assertFalse(owner.calibration.running)
            }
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
