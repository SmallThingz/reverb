package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeLibraryRevealPlacementTest {
    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(descendants(root.getChildAt(index)))
    }

    @Test fun infoRevealsLeadingViewportAndRenameKeepsTheMountedOutlineVisible() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val records = List(12) { index ->
            RecordingEntity("/test/$index", "Track $index", "audio/wav", 1, 2000, 8000, "PCM",
                RecordingStorageType.FILE, "/test", "revision-$index", createdAtMillis = 1, lastSeenAtMillis = 1)
        }
        val target = records[2]
        lateinit var screen: NativeLibraryScreen
        lateinit var window: NativeReverbWindow
        var publish = true
        var presented: NativePage? = null
        lateinit var host: FrameLayout
        var opened: NativeReverbWindow? = null
        var startedScreen: NativeLibraryScreen? = null

        fun awaitLayout(predicate: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                var ready = false
                runOnDeviceMain { ready = predicate() }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            fail("Expected Library controls did not reach their measured viewport placement")
        }
        fun screenY(view: View) = IntArray(2).also { view.getLocationOnScreen(it) }[1]
        fun openMenuAction(label: String) {
            fun row() = descendants(checkNotNull(window.libraryViewport)).filterIsInstance<Button>()
                .singleOrNull { it.text.toString().lineSequence().first() == target.displayName }
            awaitLayout { row() != null }
            runOnDeviceMain {
                val viewport = checkNotNull(window.libraryViewport)
                val anchor = checkNotNull(row())
                viewport.scrollBy(0, screenY(anchor) - screenY(viewport) - viewport.height / 2)
            }
            instrumentation.waitForIdleSync()
            var pageWindowId = -1
            runOnDeviceMain {
                val anchor = checkNotNull(row())
                val node = anchor.createAccessibilityNodeInfo()
                try {
                    pageWindowId = node.windowId
                    assertTrue(pageWindowId >= 0)
                } finally {
                    node.recycle()
                }
                assertTrue(anchor.performLongClick())
            }
            val automation = instrumentation.uiAutomation
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                val root = automation.rootInActiveWindow
                if (root != null) {
                    try {
                        if (root.packageName == activity.packageName && root.windowId != pageWindowId) {
                            val matches = root.findAccessibilityNodeInfosByText(label)
                            try {
                                val action = matches.singleOrNull {
                                    it.windowId == root.windowId && it.className == Button::class.java.name &&
                                        it.text?.toString() == label && it.isVisibleToUser && it.isEnabled && it.isClickable
                                }
                                if (action != null) {
                                    assertTrue(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                                    return
                                }
                            } finally {
                                matches.forEach { it.recycle() }
                            }
                        }
                    } finally {
                        root.recycle()
                    }
                }
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            fail("Mounted Library menu did not expose $label")
        }
        try {
            runOnDeviceMain {
                host = FrameLayout(activity)
                val outer = FrameLayout(activity)
                outer.addView(host, FrameLayout.LayoutParams(-1, (200 * activity.resources.displayMetrics.density).roundToInt()))
                activity.setContentView(outer)
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, value ->
                    val page = presented
                    val menu = page?.anchoredMenu
                    val admitted = when {
                        !publish || page == null || page.sheet != null -> false
                        menu == null -> page.items.any { it.id == id && it.enabled }
                        else -> (id == menu.dismissId || menu.actions.any { it.id == id && it.enabled }) &&
                            window.consumeAnchoredMenuAction(id)
                    }
                    if (admitted) {
                        if (menu != null) presented = null
                        screen.action(id, value)
                    }
                    admitted
                }
                opened = window
                screen = NativeLibraryScreen(object : NativeScreenHost {
                    override val activity = activity
                    override fun invalidate() {
                        host.post {
                            if (publish) {
                                val page = screen.page()
                                window.present("library", page)
                                presented = page
                            }
                        }
                    }
                    override fun navigate(route: String) = error(route)
                    override fun previewTheme(mode: AppThemeMode?) = Unit
                    override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
                    override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
                }, knownRecordings = { records }, refreshRecordings = { records },
                    rowIo = Dispatchers.Main.immediate, describeLocation = { _, row -> row.id })
                startedScreen = screen
                window.setStarted(true)
                screen.start()
            }
            awaitLayout { window.libraryViewport?.height?.let { it > 0 } == true }
            openMenuAction(activity.getString(R.string.recording_info))
            awaitLayout {
                val viewport = checkNotNull(window.libraryViewport)
                val heading = descendants(viewport).filterIsInstance<TextView>()
                    .firstOrNull { it.text.toString() == target.displayName } ?: return@awaitLayout false
                viewport.scrollY > 0 && screenY(heading) == screenY(viewport)
            }
            runOnDeviceMain {
                assertTrue(screen.back())
                checkNotNull(window.libraryViewport).scrollTo(0, 0)
            }
            openMenuAction(activity.getString(R.string.rename_recording))
            awaitLayout {
                val viewport = checkNotNull(window.libraryViewport)
                val editor = descendants(viewport).filterIsInstance<EditText>().singleOrNull() ?: return@awaitLayout false
                val top = screenY(editor) - screenY(viewport)
                viewport.scrollY > 0 && editor.height > 0 && top >= 0 && top + editor.height <= viewport.height
            }
        } finally {
            runOnDeviceMain {
                publish = false
                try { startedScreen?.close() } finally { try { opened?.close() } finally { activity.finish() } }
            }
        }
    }
}
