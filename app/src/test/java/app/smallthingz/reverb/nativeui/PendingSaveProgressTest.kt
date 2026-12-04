package app.smallthingz.reverb.nativeui

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import app.smallthingz.reverb.AppThemeMode
import app.smallthingz.reverb.DurableSaveJobs
import app.smallthingz.reverb.NativeLibraryScreen
import app.smallthingz.reverb.NativeScreenHost
import app.smallthingz.reverb.PendingSave
import app.smallthingz.reverb.R
import app.smallthingz.reverb.grantDeclaredReceiverPermission
import app.smallthingz.reverb.SavePhase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PendingSaveProgressTest {
    private val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val activity = owner.get()
    private val host = object : NativeScreenHost {
        override val activity get() = this@PendingSaveProgressTest.activity
        override fun invalidate() {}
        override fun navigate(route: String) = error(route)
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
    }
    private val screen = NativeLibraryScreen(host, knownRecordings = { emptyList() }, refreshRecordings = { emptyList() })
    private val main = shadowOf(Looper.getMainLooper())
    private val job = PendingSave("progress-test", "Clip", 1000L, 5000L, SavePhase.SAVING)
    private val rowId = "save-job:" + job.id
    private val saving get() = activity.getString(R.string.save_job_materializing)
    private fun percent(n: Int) = activity.getString(R.string.save_job_progress, saving, n)

    @Before fun openLibrary() {
        owner.visible().windowFocusChanged(true)
        grantDeclaredReceiverPermission(activity)
        screen.start()
        main.idle()
    }

    @After fun closeLibrary() {
        screen.close()
        DurableSaveJobs.remove(job.id)
        owner.pause().stop().destroy()
    }

    private fun present(sample: Float?, phase: SavePhase = SavePhase.SAVING): String {
        DurableSaveJobs.publish(job.copy(phase = phase, progress = sample))
        main.idle()
        var page = screen.page()
        val window = requireNotNull(page.libraryWindow)
        val index = window.slots.indexOfFirst { it.id == rowId }
        assertTrue("Missing pending job slot $rowId in ${window.slots}", index >= 0)
        if (index !in window.first until window.endExclusive) {
            window.request(window.revision, index, index + 1)
            main.idle()
            page = screen.page()
        }
        val row = page.items.single { it.id == rowId }
        assertEquals(job.displayName, row.label)
        return row.value
    }

    @Test fun staleUnknownAndInvalidSamplesDoNotRegressAcceptedProgress() {
        assertEquals(saving, present(null))
        assertEquals(percent(70), present(.7f))
        for (sample in listOf(null, Float.NaN, Float.POSITIVE_INFINITY, -.2f, .1f)) {
            assertEquals(percent(70), present(sample))
        }
    }

    @Test fun pendingWorkCannotClaimCompletionEvenWithTerminalOrOversizedSample() {
        assertEquals(percent(70), present(.7f))
        for (sample in listOf(.99f, 1f, 3f)) {
            assertEquals(percent(99), present(sample))
        }
    }

    @Test fun failureClearsFillAndRetryCanBeginAgain() {
        assertEquals(percent(90), present(.9f))
        assertEquals(activity.getString(R.string.save_job_failed), present(.95f, SavePhase.FAILED))
        assertEquals(percent(5), present(.05f))
        DurableSaveJobs.remove(job.id)
        main.idle()
        val removed = screen.page()
        assertFalse(requireNotNull(removed.libraryWindow).slots.any { it.id == rowId })
        assertFalse(removed.items.any { it.id == rowId })
        assertEquals(percent(1), present(.01f))
    }
}
