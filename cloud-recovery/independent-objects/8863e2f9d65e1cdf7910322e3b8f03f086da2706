package app.smallthingz.reverb

import android.view.View
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLibraryDetailBackWindowTest {
    @Test fun mountedPlayerCollapsesAndTrimControlsFollowThePhysicalBackEdge() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var root: FrameLayout
            lateinit var renderer: NativeReverbWindow
            lateinit var detail: NativeLibraryRange
            val row = "session-row"
            val recording = RecordingEntity("fixture", "Recording", "audio/wav", 0L, 10000L, 20000L,
                "PCM", RecordingStorageType.FILE, "directory")
            val controls = listOf(NativeItem("$row.name", "Recording", kind = "heading"),
                NativeItem("$row.range", "Timeline", kind = "library-range"), NativeItem("$row.play", "Play"),
                NativeItem("$row.save", "Save"), NativeItem("$row.cancel", "Cancel"))
            val page = NativePage("Library", controls, libraryWindow = NativeLibraryWindow(1L,
                listOf(NativeLibrarySlot("$row.open", "library-recording")), 0, 1,
                controls.associate { it.id to 0 }, { _, _, _ -> }),
                detailTarget = LibraryDetailTarget(row, LibraryDetailMode.PLAYBACK))
            scenario.onActivity { activity ->
                root = FrameLayout(activity)
                activity.setContentView(root)
                detail = NativeLibraryRange(activity, recording, "$row.range", activity.lifecycleScope, {}, {})
                renderer = NativeReverbWindow(activity, root, NativeBlobBinding(activity)) { _, _ -> true }
                renderer.setStarted(true)
                renderer.present("library", page)
            }
            try {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val target = NativeLibraryDetailBackTarget(row, detail)
                    val range = detail.view
                    assertSame(root.findViewWithTag<View>(detail.id), range)
                    val heading = requireNotNull(root.findViewWithTag<View>("$row.name"))
                    val save = requireNotNull(root.findViewWithTag<View>("$row.save"))
                    renderer.libraryDetailBackFrame(target, true, .5f, BackEventCompat.EDGE_RIGHT)
                    assertEquals(.5f, range.alpha, .001f)
                    assertEquals(.98f, range.scaleY, .001f)
                    assertEquals(1f, heading.alpha, 0f)
                    assertNotNull(save.clipBounds)
                    renderer.libraryDetailBackFrame(target, false, 0f, BackEventCompat.EDGE_NONE)
                    assertEquals(1f, range.scaleY, 0f)
                    assertNull(save.clipBounds)

                    val trimming = object : NativeLibraryDetail by detail { override val trimming = true }
                    val trim = NativeLibraryDetailBackTarget(row, trimming)
                    val dx = .08f * range.width * .5f
                    for ((edge, sign) in listOf(BackEventCompat.EDGE_LEFT to 1, BackEventCompat.EDGE_RIGHT to -1)) {
                        renderer.libraryDetailBackFrame(trim, true, .5f, edge)
                        renderer.libraryDetailBackFrame(target, false, 0f, edge)
                        assertEquals(sign * dx, range.translationX, .01f)
                        assertEquals(sign * 2 * dx, save.translationX, .01f)
                        assertEquals(.5f, save.alpha, .001f)
                    }
                    renderer.present("library", page.copy(detailTarget = null))
                    assertEquals(0f, range.translationX, 0f)
                    assertEquals(1f, save.alpha, 0f)
                }
            } finally { scenario.onActivity { renderer.close(); detail.close() } }
        }
    }
}
