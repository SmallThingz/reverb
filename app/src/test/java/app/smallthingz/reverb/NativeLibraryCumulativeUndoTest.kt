package app.smallthingz.reverb

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryCumulativeUndoTest {
    private val a = recording("A")
    private val b = recording("B")

    private fun recording(name: String) = RecordingEntity(
        id = "/Music/$name.wav", displayName = "$name.wav", mimeType = "audio/wav",
        startedAtMillis = 1_000L, durationMillis = 2_000L, sizeBytes = 8000L, codecSummary = "PCM",
        storageType = RecordingStorageType.FILE, directoryId = "Music", fileIdentity = "identity-$name",
    )

    private enum class Scenario { UNDO, HANDOFF, REJECTION, EXPIRY_DURING_PLAN, STOP_DURING_PLAN }

    private fun exercise(scenario: Scenario) {
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val main = shadowOf(Looper.getMainLooper())
        val submissions = mutableListOf<List<RecordingEntity>>()
        val receipt = CompletableDeferred<RecordingDeletionBatchResult>()
        val secondPlan = CompletableDeferred<RecordingDeletionPlan>()
        val delayed = scenario !in setOf(Scenario.UNDO, Scenario.HANDOFF)
        val screen = NativeLibraryScreen(object : NativeScreenHost {
            override val activity = owner.get()
            override fun navigate(route: String) = Unit
            override fun invalidate() = Unit
            override fun previewTheme(mode: AppThemeMode?) = Unit
            override fun launchPicker(code: Int, intent: Intent) = Unit
            override fun requestPermissions(code: Int, names: Array<String>) = Unit
        }, knownRecordings = { listOf(a, b) }, refreshRecordings = { listOf(a, b) },
            planDeletion = { _, accepted ->
                if (delayed && accepted == listOf(b)) secondPlan.await() else RecordingDeletionPlan(accepted, emptyList())
            },
            submitDeletion = { _, accepted -> submissions += accepted.toList(); receipt })

        fun rendered(id: String) = screen.page().let { it.items + it.sheet?.actions.orEmpty() }.single { it.id == id && it.enabled }
        fun click(id: String) { screen.action(rendered(id).id, ""); main.idle() }
        fun remove(row: RecordingEntity): String {
            val item = screen.page().items.single { it.kind == "library-recording" && it.label == row.displayName }
            screen.action(item.id, "select")
            click("library.selection.delete")
            val sheet = checkNotNull(screen.page().sheet)
            assertEquals(sheet.actions.first().id, sheet.dismissId)
            val remove = sheet.actions.single { it.label == owner.get().getString(R.string.delete_recording) }
            assertEquals(remove.id, sheet.destructiveId)
            click(remove.id)
            return screen.page().items.single { it.label == owner.get().getString(R.string.undo) }.id
        }
        try {
            screen.start()
            main.idle()
            val first = remove(a)
            main.idleFor(Duration.ofMillis(3000))
            val extended = remove(b)
            if (delayed) {
                assertEquals(first, extended)
                when (scenario) {
                    Scenario.REJECTION -> {
                        secondPlan.completeExceptionally(java.io.IOException("Provider refused preflight"))
                        main.idleFor(Duration.ofMillis(1501))
                        assertEquals(listOf(listOf(a)), submissions)
                        receipt.complete(RecordingDeletionBatchResult(listOf(true), false))
                        screen.stop()
                        assertEquals(1, submissions.size)
                    }
                    Scenario.EXPIRY_DURING_PLAN, Scenario.STOP_DURING_PLAN -> {
                        if (scenario == Scenario.STOP_DURING_PLAN) screen.stop()
                        else main.idleFor(Duration.ofMillis(1501))
                        assertEquals(listOf(listOf(a)), submissions)
                        secondPlan.complete(RecordingDeletionPlan(listOf(b), emptyList()))
                        main.idle()
                        receipt.complete(RecordingDeletionBatchResult(listOf(true), false))
                        main.idle()
                        if (scenario == Scenario.EXPIRY_DURING_PLAN) {
                            val next = screen.page().items.single { it.id.endsWith(".undo") }.id
                            assertNotEquals(first, next)
                            screen.stop()
                        }
                        screen.stop()
                        main.idleFor(Duration.ofSeconds(10))
                        assertEquals(listOf(listOf(a), listOf(b)), submissions)
                    }
                    else -> error("Unexpected immediate plan")
                }
                return
            }
            assertNotEquals(first, extended)
            screen.page() // Rebind handlers exactly as the real window does.
            screen.action(first, "")
            main.idleFor(Duration.ofMillis(1501)) // A's original deadline has passed.
            assertTrue(submissions.isEmpty())
            assertEquals(extended, rendered(extended).id)
            if (scenario == Scenario.HANDOFF) {
                screen.stop()
                screen.stop()
                screen.close()
                main.idleFor(Duration.ofSeconds(10))
                assertEquals(listOf(listOf(a, b)), submissions)
                receipt.complete(RecordingDeletionBatchResult(listOf(true, true), false))
            } else {
                click(extended)
                main.idleFor(Duration.ofSeconds(10))
                assertEquals(setOf(a.displayName, b.displayName), screen.page().items
                    .filter { it.kind == "library-recording" }.map { it.label }.toSet())
                screen.stop()
                assertTrue(submissions.isEmpty())
            }
        } finally {
            screen.close()
            owner.pause().stop().destroy()
        }
    }

    @Test fun oldActionAndOldDeadlineCannotUndoOrCommitAnExtendedBatch() = exercise(Scenario.UNDO)
    @Test fun stoppingAfterExtensionTransfersBothAssetsExactlyOnce() = exercise(Scenario.HANDOFF)

    @Test fun rejectedSecondPlanLeavesTheFirstDeadlineUnchanged() = exercise(Scenario.REJECTION)
    @Test fun directTargetsReturningAfterExpiryStartANewWindow() = exercise(Scenario.EXPIRY_DURING_PLAN)
    @Test fun stopWhilePlanningTransfersEachAdmittedBatchOnce() = exercise(Scenario.STOP_DURING_PLAN)
}
