package app.smallthingz.reverb

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeProgressPresetsTest {
    @Test fun mountedPresetsHonorFrameOwnershipAndLinearAccessibilityLeases() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val host = object : NativeScreenHost {
            override val activity = activity
            override fun invalidate() {}
            override fun navigate(route: String) = error(route)
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }
        val job = PendingSave("mounted-preset", "Mounted pending save", 0L, 20000L, SavePhase.SAVING)
        lateinit var screen: NativeLibraryScreen
        lateinit var window: NativeReverbWindow
        fun views(root: View): Sequence<View> = sequence {
            yield(root)
            if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(views(root.getChildAt(i)))
        }
        fun present() {
            instrumentation.waitForIdleSync()
            runOnDeviceMain { window.present("library", screen.page()) }
            instrumentation.waitForIdleSync()
        }
        fun read(sample: Float?, phase: SavePhase = SavePhase.SAVING) {
            runOnDeviceMain { DurableSaveJobs.publish(job.copy(progress = sample, phase = phase)) }
            present()
        }
        fun verify(status: String): TextView {
            lateinit var found: TextView
            runOnDeviceMain {
                found = views(requireNotNull(window.libraryViewport)).filterIsInstance<TextView>()
                    .single { it.text.toString() == job.displayName + "\n" + status }
                val node = found.createAccessibilityNodeInfo()
                assertTrue(found.isAttachedToWindow && node.isVisibleToUser)
                assertEquals(found.text.toString(), node.text.toString())
                assertFalse(node.isClickable)
                assertFalse(found.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            }
            return found
        }
        try {
            runOnDeviceMain {
                val frame = FrameLayout(activity)
                activity.setContentView(frame)
                screen = NativeLibraryScreen(host, knownRecordings = { emptyList() }, refreshRecordings = { emptyList() })
                window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { _, _ -> error("Readout dispatched") }
                screen.start()
                window.setStarted(true)
            }
            val saving = activity.getString(R.string.save_job_materializing)
            fun percent(n: Int) = activity.getString(R.string.save_job_progress, saving, n)
            read(null)
            verify(saving)
            read(.37f)
            verify(percent(37))
            read(.21f)
            verify(percent(37))
            read(.9f, SavePhase.FAILED)
            verify(activity.getString(R.string.save_job_failed))
            read(.12f)
            val retained = verify(percent(12))
            runOnDeviceMain { DurableSaveJobs.remove(job.id) }
            present()
            runOnDeviceMain {
                assertFalse(retained.isShown)
                assertFalse(views(requireNotNull(window.libraryViewport)).filterIsInstance<TextView>()
                    .any { it.text.toString().contains(job.displayName) })
            }
        } finally {
            runOnDeviceMain {
                DurableSaveJobs.remove(job.id)
                try { screen.close() } finally { try { window.close() } finally { activity.finish() } }
            }
        }
    }
}
