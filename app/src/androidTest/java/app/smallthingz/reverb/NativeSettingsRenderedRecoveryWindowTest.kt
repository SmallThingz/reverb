package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import android.app.Dialog
import android.content.*
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Physical native controls; the private preference namespace and journal are deleted after the owner joins. */
@RunWith(AndroidJUnit4::class)
class NativeSettingsRenderedRecoveryWindowTest {
    private class Gate(val error: String?) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class Disk(base: Context) : ContextWrapper(base) {
        val key = "recovery-window-" + UUID.randomUUID()
        val root = File(base.cacheDir, key).apply { check(mkdir()) }
        val pending = AtomicReference<Gate?>()
        val gates = CopyOnWriteArrayList<Gate>()
        val services = CopyOnWriteArrayList<String>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = baseContext.getSharedPreferences(key, mode)
        override fun getNoBackupFilesDir(): File {
            if (Looper.myLooper() != Looper.getMainLooper()) pending.getAndSet(null)?.let {
                it.entered.countDown()
                check(it.release.await(20, TimeUnit.SECONDS)) { "Blocked recovery read was never released" }
                it.error?.let { message -> throw IOException(message) }
            }
            return root
        }
        override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int) = false
        override fun startService(intent: Intent): ComponentName {
            services += requireNotNull(intent.action)
            return requireNotNull(intent.component)
        }
        fun arm(message: String? = null) = Gate(message).also { check(pending.compareAndSet(null, it)); gates += it }
    }

    private class Window(override val activity: ComponentActivity, val saved: List<Any>) : NativeScreenHost {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val disk = Disk(activity)
        val root = FrameLayout(activity)
        var active = true
        var leaves = 0
        val screen = NativeSettingsScreen(this)
        lateinit var owner: NativeSettingsOwner
        lateinit var renderer: NativeReverbWindow
        private var pendingFrame = false
        private var closed = false
        private val frame = Runnable {
            pendingFrame = false
            if (!closed && active) {
                renderer.present("settings", screen.page())
                renderer.showFeedback(AppFeedbackCenter.events.value.firstOrNull())
            }
        }
        override val isCurrentRoute get() = active
        override fun invalidate() {
            if (!pendingFrame && !closed) { pendingFrame = true; root.postOnAnimation(frame) }
        }
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun navigate(route: String) = error("Unexpected route $route")
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")

        fun initialize() {
            activity.setContentView(root)
            check(getRecorderPreferences(disk).edit().putBoolean(PrefKey.AUDIO_MEMORY_ENABLED, true)
                .putInt(PrefKey.THEME_MODE, AppThemeMode.LIGHT.storageCode.toInt()).commit())
            owner = NativeSettingsOwner(disk, root, activity.lifecycle, scope, true, saved,
                isPanelActive = { active }, onThemePreview = {}, releaseInputFocus = root::clearFocus,
                launchDirectory = { error("Unexpected picker") }, onBack = { leaves++ })
            val move = NativeSettingsOwner::class.java.getDeclaredField("moveAvailability").run {
                isAccessible = true; get(owner)
            }
            val scan: suspend (String, () -> Boolean) -> Boolean = { _, _ -> false }
            move.javaClass.getDeclaredField("scan").apply { isAccessible = true }.set(move, scan)
            NativeSettingsScreen::class.java.getDeclaredField("owner").apply { isAccessible = true }.set(screen, owner)
            renderer = NativeReverbWindow(activity, root, NativeBlobBinding(activity)) { id, value ->
                screen.action(id, value)
                true
            }
            activity.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { screen.back() }
            })
            renderer.setStarted(true)
            scope.launch { AppFeedbackCenter.events.collect { invalidate() } }
        }

        fun start() { screen.start(); owner.start(::invalidate) }
        fun reopen() {
            active = false; screen.stop(); owner.setActive(false)
            active = true; owner.setActive(true); screen.start()
        }
        fun descendants(v: View = root): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(descendants(v.getChildAt(i)))
        }
        fun named(text: String): TextView? = descendants().filterIsInstance<TextView>().firstOrNull {
            it.text.toString() == text || it.contentDescription?.toString() == text
        }
        fun label(res: Int) = named(activity.getString(res))
        fun clickLabel(res: Int) = requireNotNull(label(res)).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
        fun await(condition: String, predicate: () -> Boolean) {
            val limit = SystemClock.uptimeMillis() + 12_000
            do {
                var ready = false
                runOnDeviceMain { ready = predicate() }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < limit)
            fail("Timed out waiting for $condition")
        }
        fun open() {
            runOnDeviceMain { start() }
            await("hydrated, mounted theme choice") { owner.state.interactionReady && (label(R.string.native_theme_dark)?.height ?: 0) > 0 }
        }
        fun close() {
            disk.gates.forEach { it.release.countDown() }
            runOnDeviceMain {
                closed = true
                root.removeCallbacks(frame)
                try { screen.close() } finally {
                    try { if (::renderer.isInitialized) renderer.close() } finally { scope.cancel(); activity.finish() }
                }
            }
            runBlocking { withTimeout(12_000) { scope.coroutineContext[Job]!!.join() } }
            AppFeedbackCenter.events.value.filter { it.message.contains(disk.key) }.forEach { AppFeedbackCenter.acknowledge(it.id) }
            activity.deleteSharedPreferences(disk.key)
            check(disk.root.deleteRecursively())
        }
    }

    private fun exercise(saved: List<Any> = emptyList(), body: Window.() -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var window: Window
        runOnDeviceMain { window = Window(activity, saved) }
        try { runOnDeviceMain { window.initialize() }; window.body() } finally { window.close() }
    }

    @Test fun loadingBackAcceptsPointerAndRestoresAccessibleActionAfterActualWindowBlur() = exercise {
        val read = disk.arm()
        runOnDeviceMain { start() }
        await("enabled clean loading Back") { read.entered.count == 0L && label(R.string.back)?.isEnabled == true }
        var dialog: Dialog? = null
        try {
            runOnDeviceMain { dialog = Dialog(activity).apply { setContentView(TextView(activity)); show() } }
            await("covered loading toolbar") { !root.hasWindowFocus() && label(R.string.back)?.isEnabled == false }
            runOnDeviceMain {
                assertFalse(clickLabel(R.string.back))
                assertEquals(0, leaves)
                dialog?.dismiss()
            }
            await("restored loading Back") { root.hasWindowFocus() && label(R.string.back)?.isEnabled == true }
            runOnDeviceMain {
                val back = requireNotNull(label(R.string.back))
                val pos = IntArray(2)
                back.getLocationOnScreen(pos)
                val origin = IntArray(2)
                root.getLocationOnScreen(origin)
                val time = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val e = MotionEvent.obtain(time, time + action, action, pos[0]-origin[0]+back.width/2f,
                        pos[1]-origin[1]+back.height/2f, 0)
                    try { assertTrue(root.dispatchTouchEvent(e)) } finally { e.recycle() }
                }
            }
            await("pointer Back delivery") { leaves == 1 }
        } finally { runOnDeviceMain { dialog?.dismiss() } }
    }

    @Test fun failedReadExposesErrorAndAccessibleBackDuringRealRetry() = exercise {
        val failure = disk.arm("controlled hydration ${disk.key}")
        runOnDeviceMain { start() }
        await("first read") { failure.entered.count == 0L }
        val retry = disk.arm()
        failure.release.countDown()
        await("rendered hydration error") {
            retry.entered.count == 0L && descendants().filterIsInstance<TextView>().any {
                it.text.contains(disk.key) && it.createAccessibilityNodeInfo().isVisibleToUser && it.isShown
            }
        }
        runOnDeviceMain {
            assertFalse(clickLabel(R.string.done))
            assertTrue(clickLabel(R.string.back))
            assertEquals(1, leaves)
        }
    }

    @Test fun retainedFocusCannotReachOrMutateAFieldDuringFreshHydration() = exercise {
        open()
        lateinit var old: EditText
        lateinit var oldChoice: TextView
        runOnDeviceMain {
            old = descendants().filterIsInstance<EditText>().first()
            oldChoice = requireNotNull(label(R.string.native_theme_dark))
            assertTrue(old.requestFocus())
        }
        val gate = disk.arm()
        runOnDeviceMain { reopen() }
        await("editor retired for hydration") { gate.entered.count == 0L && !old.isAttachedToWindow &&
            descendants().none { it is EditText } }
        runOnDeviceMain {
            val before = owner.snapshot
            val text = old.text.toString()
            val replacement = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "321") }
            assertNotSame(old, root.focusSearch(View.FOCUS_FORWARD))
            assertFalse(old.requestFocus())
            assertNotSame(old, root.findFocus())
            assertFalse(old.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, replacement))
            assertEquals(text, old.text.toString())
            assertFalse(oldChoice.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(before, owner.snapshot)
        }
        gate.release.countDown()
        await("new accessible editor") { descendants().filterIsInstance<EditText>().any { it.isEnabled && it.width > 0 } }
        runOnDeviceMain { assertTrue(descendants().filterIsInstance<EditText>().first().requestFocus()) }
    }

    @Test fun accessibleDoneDisplaysFailedSaveThenRetriesOnce() = exercise {
        open()
        runOnDeviceMain { assertTrue(clickLabel(R.string.native_theme_dark)) }
        await("dirty Done") { label(R.string.done)?.isEnabled == true }
        val failure = disk.arm("controlled save ${disk.key}")
        runOnDeviceMain { assertTrue(clickLabel(R.string.done)) }
        await("save disables repeated input") { failure.entered.count == 0L && label(R.string.done)?.isEnabled == false }
        runOnDeviceMain { assertFalse(clickLabel(R.string.done)) }
        failure.release.countDown()
        await("visible error with recoverable draft") {
            label(R.string.done)?.isEnabled == true && descendants().filterIsInstance<TextView>().any {
                it.text.contains(disk.key) && it.createAccessibilityNodeInfo().isVisibleToUser
            }
        }
        runOnDeviceMain {
            val selected = requireNotNull(label(R.string.native_theme_dark)).createAccessibilityNodeInfo()
            assertTrue(selected.isChecked)
            assertEquals(0, leaves)
            assertTrue(disk.services.isEmpty())
            assertTrue(clickLabel(R.string.done))
        }
        await("single committed settings reload") { leaves == 1 && !owner.state.persisting }
        assertEquals(listOf(ReverbService.ACTION_APPLY_SETTINGS), disk.services.toList())
    }

    @Test fun pendingRestoredDraftKeepsBackDisabledThenRequiresTwoBackPresses() {
        val saved = SettingsUiDraft.normalized(SettingsSnapshot(themeMode = AppThemeMode.DARK)).save(null)
        exercise(saved) {
            val read = disk.arm()
            runOnDeviceMain { start() }
            await("restored loading toolbar") { read.entered.count == 0L && label(R.string.back)?.isEnabled == false }
            runOnDeviceMain {
                assertFalse(clickLabel(R.string.back))
                activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(saved, owner.saveDraft())
                assertEquals(0, leaves)
            }
            read.release.countDown()
            await("restored dirty theme") { label(R.string.native_theme_dark)?.createAccessibilityNodeInfo()?.isChecked == true &&
                label(R.string.undo)?.isEnabled == true }
            runOnDeviceMain { activity.onBackPressedDispatcher.onBackPressed() }
            await("discard confirmation") { label(R.string.settings_back_discard_hint)?.isShown == true }
            runOnDeviceMain {
                assertEquals(0, leaves)
                activity.onBackPressedDispatcher.onBackPressed()
                assertEquals(1, leaves)
                assertEquals(AppThemeMode.LIGHT, getConfiguredThemeMode(disk))
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun compactSettingsTitleExportsFullNameAtNormalAndLargeFont() = exercise {
        open()
        val original = Configuration(activity.resources.configuration)
        try {
            for (scale in listOf(1f, 2f)) {
                runOnDeviceMain {
                    activity.resources.updateConfiguration(Configuration(original).apply { fontScale = scale }, null)
                    root.layoutParams = root.layoutParams.apply { width = (199 * activity.resources.displayMetrics.density).toInt() }
                    root.requestLayout()
                    invalidate()
                }
                await("compact title at $scale") { label(R.string.settings_title)?.let { it.width > 0 &&
                    root.width == root.layoutParams.width && it.resources.configuration.fontScale == scale } == true }
                runOnDeviceMain {
                    val node = requireNotNull(label(R.string.settings_title)).createAccessibilityNodeInfo()
                    assertEquals(activity.getString(R.string.settings_title), node.text.toString())
                    assertTrue(node.isVisibleToUser)
                }
            }
        } finally { runOnDeviceMain { activity.resources.updateConfiguration(original, null) } }
    }
}
