package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.robolectric.shadows.ShadowDialog
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

/** Current onboarding and Home owners mounted in the production native window.
 * One Robolectric sandbox owns the real process Finish coordinator through its terminal success;
 * this fixture never resets or replaces that coordinator or any production admission state.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-w199dp-h421dp-mdpi", application = Application::class,
    shadows = [JournalHostIoShadow::class, SettingsPublicationEnvironmentShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeOnboardingRenderedRecoveryTest {
    @get:Rule val frames: TestRule = OnboardingRecoveryFrameClock()

    @Test fun compactOwnerReadAndFinishRecoveryRendersHomeAndRetiresOnboarding() = runBlocking {
        // Inert construction: setup failures are covered by the same finally as test failures.
        val f = Fixture()
        var primary: Throwable? = null
        try {
            f.initialize()
            val failedRead = f.storage.armRead(IOException("onboarding controlled read"))
            f.start()
            f.await("initial durable read entered") { failedRead.entered.count == 0L }
            val initialSpinner = f.assertLoading("initial", failedRead)
            val retriedRead = f.storage.armRead()
            failedRead.release()
            f.awaitError("onboarding controlled read")
            f.await("hydration retries the durable read") { retriedRead.entered.count == 0L }
            val retrySpinner = f.assertLoading("retry", retriedRead)
            assertSame(initialSpinner, retrySpinner)
            assertFalse(f.shown())
            retriedRead.release()
            f.awaitPage(0)
            assertFalse(initialSpinner.isAttachedToWindow)
            assertFalse(retrySpinner.isAttachedToWindow)
            assertTrue(f.loadingIndicators().isEmpty())
            assertNull(f.content.findViewWithTag<View>("onboarding.loading"))
            assertTrue(requireNotNull(f.content.findViewWithTag<View>("onboarding.pager")).isAttachedToWindow)
            f.click(R.string.onboarding_continue)
            f.awaitPage(1)
            val row = f.control(R.string.onboarding_one_shot_title)
            assertTrue(row.createAccessibilityNodeInfo().isChecked)
            assertTrue(f.control(R.string.onboarding_looping_title).createAccessibilityNodeInfo().isChecked)
            f.click(R.string.onboarding_one_shot_title)
            f.await("only the draft changes") { !f.control(R.string.onboarding_one_shot_title).createAccessibilityNodeInfo().isChecked }
            assertTrue(withContext(Dispatchers.IO) { getConfiguredBufferAvailability(f.storage).oneShotEnabled })
            f.click(R.string.onboarding_continue)
            f.awaitPage(2)
            f.click(R.string.onboarding_back)
            f.awaitPage(1)
            assertFalse(f.control(R.string.onboarding_one_shot_title).createAccessibilityNodeInfo().isChecked)
            f.click(R.string.onboarding_continue)
            f.awaitPage(2)

            val oldFinish = f.control(R.string.onboarding_get_started)
            val failedCommit = f.storage.armFinish(IOException("onboarding controlled commit"))
            f.click(R.string.onboarding_get_started)
            f.await("real commit pending") {
                failedCommit.entered.count == 0L && !f.control(R.string.onboarding_get_started).isEnabled
            }
            assertEquals(OnboardingFinishState.RUNNING, processOnboardingFinish.state.value)
            assertFalse(f.control(R.string.onboarding_back).isEnabled)
            assertFalse(oldFinish.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertFalse(f.control(R.string.onboarding_back).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(2, f.screen.saveState().getInt("step"))
            assertEquals(1, f.storage.finishAttempts.get())
            assertFalse(f.shown())
            failedCommit.release()
            f.awaitError("onboarding controlled commit")
            f.awaitPage(2)
            assertSame(oldFinish, f.control(R.string.onboarding_get_started))
            assertEquals(OnboardingFinishState.IDLE, processOnboardingFinish.state.value)
            assertFalse(f.shown())
            assertTrue(withContext(Dispatchers.IO) { getConfiguredBufferAvailability(f.storage).oneShotEnabled })
            assertEquals(0, f.storage.successfulFinishes.get())
            val successfulCommit = f.storage.armFinish()
            f.click(R.string.onboarding_get_started)
            f.await("retry entered real commit") { successfulCommit.entered.count == 0L }
            assertEquals(2, f.storage.finishAttempts.get())
            successfulCommit.release()
            f.await("Home mounted") { f.homeMounted() }
            assertEquals(OnboardingFinishState.SUCCEEDED, processOnboardingFinish.state.value)
            assertTrue(f.shown())
            assertFalse(withContext(Dispatchers.IO) { getConfiguredBufferAvailability(f.storage).oneShotEnabled })
            assertEquals(1, f.storage.successfulFinishes.get())
            assertEquals(1, f.storage.serviceActions.count { it == ReverbService.ACTION_APPLY_SETTINGS })
            assertFalse(oldFinish.isAttachedToWindow)
            val before = f.storage.preferences.all.toMap()
            oldFinish.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
            row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
            repeat(4) { f.frame() }
            assertEquals(2, f.storage.finishAttempts.get())
            assertEquals(1, f.storage.successfulFinishes.get())
            assertEquals(before, f.storage.preferences.all)
            assertTrue(f.homeMounted())
            assertNull(shadowOf(f.activity).nextStartedActivityForResult)
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            try { withContext(NonCancellable) { f.close() } }
            catch (cleanup: Throwable) {
                val first = primary
                if (first == null) throw cleanup else first.addSuppressed(cleanup)
            }
        }
    }

    @Test fun backFallsThroughWhileContinueFromSettledPageZeroIsPending() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.initialize()
            fixture.start()
            fixture.awaitPage(0)
            fixture.click(R.string.onboarding_continue)
            // Same main-thread turn: Next was accepted and the viewport has yet to settle.
            val pager = requireNotNull(fixture.screen.page().onboardingPager)
            assertEquals(0, pager.settledPage)
            assertEquals(1, requireNotNull(pager.targetPage))
            assertFalse(fixture.screen.back())
        } finally {
            withContext(NonCancellable) { fixture.close() }
        }
    }

    @Test fun compactFooterIsFullyVisibleBeforeAnyScrollToItsControls() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.initialize()
            fixture.start()
            var retainedBack: View? = null
            for (step in 0..2) {
                fixture.awaitPage(step)
                fixture.frame()
                val forward = if (step < 2) R.string.onboarding_continue else R.string.onboarding_get_started
                val back = fixture.control(R.string.onboarding_back)
                if (step == 0) {
                    retainedBack = back
                    assertFalse(back.isEnabled)
                    assertFalse(back.createAccessibilityNodeInfo().isEnabled)
                    assertFalse(back.performClick())
                    assertFalse(back.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertNull(fixture.screen.backSource())
                } else {
                    assertSame(retainedBack, back)
                    assertTrue(back.isEnabled)
                }
                for (label in listOf(R.string.onboarding_back, forward)) {
                    val view = fixture.control(label)
                    val visible = Rect()
                    assertTrue("Step $step footer is offscreen: ${fixture.activity.getString(label)}",
                        view.getLocalVisibleRect(visible))
                    assertEquals(Rect(0, 0, view.width, view.height), visible)
                    assertTrue(view.createAccessibilityNodeInfo().isVisibleToUser)
                }
                if (step < 2) fixture.click(forward)
            }
            fixture.click(R.string.onboarding_back)
            // The label follows the target on this same main-loop turn. Finish stays disabled.
            val returning = requireNotNull(fixture.screen.page().onboardingPager)
            assertEquals(2, returning.settledPage)
            assertEquals(1, requireNotNull(returning.targetPage))
            assertEquals(app.smallthingz.nativecomponents.reverb.OnboardingForwardPaint.EMPHASIZED, returning.forwardPaint)
            val forward = returning.footer.single { it.id == "finish" }
            assertFalse(forward.enabled)
            assertEquals(fixture.activity.getString(R.string.onboarding_continue), forward.label)
            fixture.screen.action("finish", "")
            assertEquals(0, fixture.storage.finishAttempts.get())
            fixture.awaitPage(1)
            assertTrue(fixture.control(R.string.onboarding_continue).isEnabled)
            assertEquals(0, fixture.storage.finishAttempts.get())
        } finally {
            withContext(NonCancellable) { fixture.close() }
        }
    }

    internal class IoGate(private val failure: IOException?) {
        val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)
        val held get() = entered.count == 0L && released.count != 0L
        fun cross() {
            check(Looper.myLooper() != Looper.getMainLooper()) { "Durable IO ran on Main" }
            entered.countDown()
            check(released.await(15, TimeUnit.SECONDS)) { "Unreleased fixture IO gate" }
            failure?.let { throw it }
        }
        fun release() = released.countDown()
    }

    internal class Storage(base: Context, val root: File) : ContextWrapper(base) {
        private val read = AtomicReference<IoGate?>()
        private val finish = AtomicReference<IoGate?>()
        private val gates = mutableListOf<IoGate>()
        val activeCalls = AtomicInteger()
        val finishAttempts = AtomicInteger()
        val successfulFinishes = AtomicInteger()
        val serviceActions = Collections.synchronizedList(mutableListOf<String?>())
        private val raw = base.getSharedPreferences(base.packageName, Context.MODE_PRIVATE)
        val preferences: SharedPreferences = object : SharedPreferences by raw {
            override fun edit(): SharedPreferences.Editor {
                val real = raw.edit()
                return object : SharedPreferences.Editor {
                    private var completesOnboarding = false
                    override fun putBoolean(key: String, value: Boolean) = apply {
                        if (key == PrefKey.ONBOARDING_SHOWN.name) completesOnboarding = value
                        real.putBoolean(key, value)
                    }
                    override fun putInt(key: String, value: Int) = apply { real.putInt(key, value) }
                    override fun putLong(key: String, value: Long) = apply { real.putLong(key, value) }
                    override fun putFloat(key: String, value: Float) = apply { real.putFloat(key, value) }
                    override fun putString(key: String, value: String?) = apply { real.putString(key, value) }
                    override fun putStringSet(key: String, values: MutableSet<String>?) = apply { real.putStringSet(key, values) }
                    override fun remove(key: String) = apply {
                        if (key == PrefKey.ONBOARDING_SHOWN.name) completesOnboarding = false
                        real.remove(key)
                    }
                    override fun clear() = apply { completesOnboarding = false; real.clear() }
                    override fun commit(): Boolean {
                        activeCalls.incrementAndGet()
                        try {
                            if (completesOnboarding) {
                                finishAttempts.incrementAndGet()
                                finish.getAndSet(null)?.cross()
                            }
                            return real.commit().also { if (it && completesOnboarding) successfulFinishes.incrementAndGet() }
                        } finally { activeCalls.decrementAndGet() }
                    }
                    override fun apply() { check(!completesOnboarding); real.apply() }
                }
            }
        }
        fun armRead(failure: IOException? = null) = arm(read, failure)
        fun armFinish(failure: IOException? = null) = arm(finish, failure)
        private fun arm(slot: AtomicReference<IoGate?>, failure: IOException?) = IoGate(failure).also {
            check(slot.compareAndSet(null, it)); gates += it
        }
        fun releaseAll() = gates.forEach(IoGate::release)
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == packageName) preferences else super.getSharedPreferences(name, mode)
        override fun getNoBackupFilesDir(): File {
            activeCalls.incrementAndGet()
            try { read.getAndSet(null)?.cross(); return root }
            finally { activeCalls.decrementAndGet() }
        }
        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int) = false
        override fun startService(service: Intent): ComponentName {
            serviceActions += service.action
            return checkNotNull(service.component)
        }
    }

    internal class Fixture {
        private lateinit var controller: ActivityController<OnboardingRecoveryHostActivity>
        val activity get() = controller.get()
        lateinit var storage: Storage
        lateinit var screen: NativeOnboardingScreen
        lateinit var content: FrameLayout
        private lateinit var window: NativeReverbWindow
        private lateinit var mounted: NativeScreen<NativePage>
        private lateinit var blob: NativeBlobBinding
        private var route = "onboarding"
        private var closed = false
        private var presented: NativePage? = null
        val publishedPager get() = presented?.onboardingPager
        private val render = Runnable {
            if (!closed) {
                val page = mounted.page()
                window.present(route, page)
                presented = page
            }
        }
        private lateinit var lifecycleJob: Job
        private var ownsRoot = false
        private var oldOverlay: Boolean? = null
        private var power: PowerManager? = null
        private var oldBatteryExemption = false
        private val granted = mutableListOf<String>()
        private val host = object : NativeScreenHost {
            override val activity get() = this@Fixture.activity
            override fun invalidate() {
                content.removeCallbacks(render)
                if (!closed) content.post(render)
            }
            override fun navigate(route: String) {
                check(route == "home" && this@Fixture.route == "onboarding")
                mounted.close()
                this@Fixture.route = route
                mounted = NativeHomeScreen(this, blob)
                mounted.start()
                invalidate()
            }
            override fun viewportPosition(rows: List<String>) = window.viewportPosition(route, rows)
            override fun restoreViewport(rows: List<String>, index: Int, offset: Int) =
                window.restoreViewport(route, rows, index, offset)
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permissions")
        }

        fun initialize() {
            check(ServiceStateOsShadow.fixtureRoot == null)
            check(processOnboardingFinish.state.value == OnboardingFinishState.IDLE)
            val app = RuntimeEnvironment.getApplication()
            JournalHostIoShadow.reset()
            val root = Files.createTempDirectory("onboarding-rendered-").toFile()
            try { storage = Storage(app, root) }
            catch (failure: Throwable) {
                try { check(root.deleteRecursively()) }
                catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
            ServiceStateOsShadow.fixtureRoot = storage.root.toPath()
            ownsRoot = true
            while (true) AppFeedbackCenter.events.value.firstOrNull()?.let { AppFeedbackCenter.acknowledge(it.id) } ?: break
            check(storage.preferences.edit().clear().commit())
            for (permission in listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.READ_MEDIA_AUDIO)) {
                if (app.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    granted += permission
                    shadowOf(app).grantPermissions(permission)
                }
            }
            oldOverlay = Settings.canDrawOverlays(app)
            ShadowSettings.setCanDrawOverlays(true)
            val manager = checkNotNull(app.getSystemService(PowerManager::class.java))
            oldBatteryExemption = manager.isIgnoringBatteryOptimizations(app.packageName)
            power = manager
            shadowOf(manager).setIgnoringBatteryOptimizations(app.packageName, true)
            controller = Robolectric.buildActivity(OnboardingRecoveryHostActivity::class.java)
            controller.setup().visible()
            activity.storage = storage
            lifecycleJob = checkNotNull(activity.lifecycleScope.coroutineContext[Job])
            assertEquals(2f, activity.resources.configuration.fontScale, 0f)
            content = FrameLayout(activity)
            blob = NativeBlobBinding(activity)
            screen = NativeOnboardingScreen(host)
            mounted = screen
            window = NativeReverbWindow(activity, content, blob) { id, value ->
                val sheet = mounted.page().sheet
                if (sheet != null && (!sheet.admits(id) || !window.consumeConfirmationAction(id))) false
                else {
                    mounted.action(id, value)
                    host.invalidate()
                    true
                }
            }
            WindowCompat.setDecorFitsSystemWindows(activity.window, false)
            activity.setContentView(content)
            controller.visible()
            // With a paused Choreographer the first traversal attaches the decor's ViewRootImpl.
            // ActivityController.windowFocusChanged requires that real root.
            repeat(8) { if (!content.isAttachedToWindow) platformFrame() }
            assertTrue("Content must attach before window focus", content.isAttachedToWindow)
            controller.windowFocusChanged(true)
            assertTrue(content.hasWindowFocus())
            window.setStarted(true)
        }

        fun start() { screen.start(); host.invalidate() }
        fun shown() = storage.preferences.getBoolean(PrefKey.ONBOARDING_SHOWN.name, false)
        fun controls(label: Int): List<View> = descendants(content).filter { view ->
            view.isClickable && (view as? TextView)?.text?.toString()?.substringBefore('\n') == activity.getString(label)
        }.toList()
        fun control(label: Int): View = controls(label).single()
        suspend fun click(label: Int) {
            val view = control(label)
            val rect = Rect(0, 0, view.width, view.height)
            view.requestRectangleOnScreen(rect, true)
            await("visible action: " + activity.getString(label)) {
                val node = view.createAccessibilityNodeInfo()
                try { node.isVisibleToUser && view.getLocalVisibleRect(rect) } finally { node.recycle() }
            }
            val node = view.createAccessibilityNodeInfo()
            val nodeBounds = Rect()
            try {
                node.getBoundsInScreen(nodeBounds)
                assertEquals((view as TextView).text.toString(), node.text.toString())
                if (label == R.string.onboarding_continue || label == R.string.onboarding_back ||
                    label == R.string.onboarding_get_started) {
                    val localized = activity.getString(label)
                    val displayed = view.transformationMethod?.getTransformation(view.text, view) ?: view.text
                    assertEquals(localized, view.text.toString())
                    assertEquals("Rendered footer label for ${view.tag}", localized, displayed.toString())
                }
            } finally { node.recycle() }
            assertTrue(view.isEnabled)
            val full = Rect(0, 0, view.width, view.height)
            if (rect != full) {
                val ancestors = generateSequence<View>(view) { it.parent as? View }.joinToString(" <- ") {
                    val visible = Rect()
                    it.getGlobalVisibleRect(visible)
                    "${it.javaClass.simpleName}[${it.tag}] ${it.width}x${it.height} y=${it.y} scrollY=${it.scrollY} visible=$visible"
                }
                assertEquals("action=${activity.getString(label)} page=${publishedPager?.settledPage} " +
                    "moving=${publishedPager?.moving} nodeBounds=$nodeBounds $ancestors", full, rect)
            }
            assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
        suspend fun awaitPage(step: Int) = await("interactive step $step") {
            val label = listOf(R.string.onboarding_microphone_title, R.string.onboarding_one_shot_title,
                R.string.output_compression)[step]
            route == "onboarding" && screen.saveState().getInt("step") == step &&
                runCatching { control(label).isAttachedToWindow }.getOrDefault(false) &&
                runCatching { control(if (step == 2) R.string.onboarding_get_started else R.string.onboarding_continue).isEnabled }
                    .getOrDefault(false) && ShadowDialog.getLatestDialog()?.isShowing != true
        }
        fun homeMounted() = route == "home" && descendants(content).filterIsInstance<NativeMeasuredBlob>().any {
            it.isAttachedToWindow && it.hasWindowFocus() && it.isShown && it.width > 0 && it.height > 0
        }
        fun loadingIndicators() = descendants(content).filterIsInstance<ProgressBar>().toList()

        private fun assertLoadingBackdrop(stage: String, indicator: ProgressBar) {
            val page = generateSequence(indicator.parent) { it.parent }.filterIsInstance<ViewGroup>()
                .first { it.background is ReverbMaterialBinding }
            val bounds = Rect(0, 0, indicator.width, indicator.height)
            page.offsetDescendantRectToMyCoords(indicator, bounds)
            val pixels = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(pixels)
                val inset = pixels.width / 16
                val right = pixels.width - 1 - inset
                val bottom = pixels.height - 1 - inset
                // The center also catches a rounded group surface that clips its outer corners.
                val probes = listOf(inset to inset, right to inset, inset to bottom, right to bottom,
                    pixels.width / 2 to pixels.height / 2)
                indicator.draw(canvas)
                for ((x, y) in probes) {
                    assertEquals("$stage spinner must be transparent at ($x,$y)", 0, Color.alpha(pixels.getPixel(x, y)))
                }
                pixels.eraseColor(Color.TRANSPARENT)
                canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
                page.draw(canvas)
                val mounted = probes.map { (x, y) -> pixels.getPixel(x, y) }
                pixels.eraseColor(Color.TRANSPARENT)
                page.background.draw(canvas)
                probes.forEachIndexed { i, (x, y) ->
                    val grain = pixels.getPixel(x, y)
                    assertEquals("$stage page must paint at ($x,$y)", 255, Color.alpha(grain))
                    assertEquals("$stage page grain through spinner at ($x,$y) in $bounds", grain, mounted[i])
                }
            } finally {
                pixels.recycle()
            }
        }

        suspend fun assertLoading(stage: String, read: IoGate): View {
            var layouts = 0
            var preDraws = 0
            var lastLayout = "none"
            var lastPreDraw = "none"
            fun spinnerSize() = content.findViewWithTag<View>("onboarding.loading")?.let {
                "${it.width}x${it.height} requested=${it.isLayoutRequested}"
            } ?: "absent"
            val observer = content.viewTreeObserver
            val layout = android.view.ViewTreeObserver.OnGlobalLayoutListener {
                layouts++
                lastLayout = spinnerSize()
            }
            val draw = android.view.ViewTreeObserver.OnPreDrawListener {
                preDraws++
                lastPreDraw = spinnerSize()
                true
            }
            observer.addOnGlobalLayoutListener(layout)
            observer.addOnPreDrawListener(draw)
            fun evidence() = buildString {
                append("$stage loading: route=$route readHeld=${read.held} activeIO=${storage.activeCalls.get()}")
                append(" published=${presented?.items?.map { it.id to it.label }} editorsReady=${presented?.editorsReady}")
                val nativeWidth = org.robolectric.util.ReflectionHelpers.getField<Int>(window, "lastWidth")
                val nativeHeight = org.robolectric.util.ReflectionHelpers.getField<Int>(window, "lastHeight")
                append(" lastNative=${nativeWidth}x${nativeHeight} globalLayouts=$layouts(last=$lastLayout)")
                append(" preDraws=$preDraws(last=$lastPreDraw)")
                for (view in descendants(content)) {
                    val bounds = Rect()
                    val visible = view.getGlobalVisibleRect(bounds)
                    append("\n${view.javaClass.simpleName} tag=${view.tag} attached=${view.isAttachedToWindow} shown=${view.isShown}")
                    val params = view.layoutParams
                    append(" params=${params?.width}x${params?.height}")
                    if (params is ViewGroup.MarginLayoutParams) append(" margins=${params.leftMargin},${params.topMargin}")
                    append(" measured=${view.measuredWidth}x${view.measuredHeight} layout=${view.left},${view.top},${view.right},${view.bottom}")
                    append(" laidOut=${view.isLaidOut} requested=${view.isLayoutRequested} visible=$visible bounds=$bounds")
                    val node = view.createAccessibilityNodeInfo()
                    if (view is TextView) append(" raw='${view.text}'")
                    append(" node=${node.className} text='${node.text}' state='${node.stateDescription}'")
                    append(" range=${node.rangeInfo} nodeVisible=${node.isVisibleToUser}")
                }
            }
            try {
                await("$stage loading publication and measured progress control") {
                    check(read.held && storage.activeCalls.get() > 0) { "$stage durable read is no longer blocked" }
                    presented != null && loadingIndicators().any { it.isAttachedToWindow && it.width > 0 && it.height > 0 }
                }
                val page = requireNotNull(presented)
                assertFalse(page.editorsReady)
                assertFalse(page.items.any { it.id == "next" || it.id == "finish" })
                assertEquals("", page.title)
                val progressItem = page.items.single()
                assertEquals("onboarding-progress", progressItem.kind)
                val description = activity.getString(R.string.in_progress)
                assertEquals(description, progressItem.label)
                assertNull(page.onboardingPager)
                assertNull(content.findViewWithTag<View>("onboarding.pager"))
                val indicator = loadingIndicators().single()
                assertSame(indicator, content.findViewWithTag<View>("onboarding.loading"))
                assertTrue(indicator.isIndeterminate)
                val obsoleteLabels = setOf(activity.getString(R.string.recording_details_loading),
                    activity.getString(R.string.onboarding_permissions_title))
                assertFalse(descendants(content).filterIsInstance<TextView>().any {
                    it.text.toString() in obsoleteLabels && it.isShown && it.getGlobalVisibleRect(Rect())
                })
                val size = minOf(content.width, content.height, (40 * content.resources.displayMetrics.density).roundToInt())
                val left = ((content.width - size) * .5f).roundToInt()
                val top = ((content.height - size) * .5f).roundToInt()
                assertEquals(size, indicator.measuredWidth)
                assertEquals(size, indicator.measuredHeight)
                val bounds = Rect(0, 0, indicator.width, indicator.height)
                content.offsetDescendantRectToMyCoords(indicator, bounds)
                assertEquals(Rect(left, top, left + size, top + size), bounds)
                val visible = Rect()
                assertTrue(indicator.getLocalVisibleRect(visible))
                assertEquals(Rect(0, 0, size, size), visible)
                val node = indicator.createAccessibilityNodeInfo()
                assertEquals("android.widget.ProgressBar", node.className.toString())
                assertTrue(node.isVisibleToUser)
                assertEquals("In progress", description)
                assertEquals(description, node.stateDescription?.toString())
                assertNull(node.rangeInfo)
                assertFalse(indicator.isFocusable)
                assertLoadingBackdrop(stage, indicator)
                assertTrue("$stage durable read must still be blocked", read.held && storage.activeCalls.get() > 0)
                println(evidence())
                return indicator
            } catch (failure: Throwable) {
                throw AssertionError(evidence(), failure)
            } finally {
                if (observer.isAlive) {
                    observer.removeOnGlobalLayoutListener(layout)
                    observer.removeOnPreDrawListener(draw)
                }
            }
        }
        suspend fun awaitError(marker: String) {
            await("mounted error: $marker") {
                val dialog = ShadowDialog.getLatestDialog()
                val text = dialog?.findViewById<TextView>(R.id.confirm_message)
                if (dialog?.isShowing != true || text == null || !text.isShown || !text.text.contains(marker)) {
                    return@await false
                }
                val node = text.createAccessibilityNodeInfo()
                try { node.isVisibleToUser } finally { node.recycle() }
            }
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            val text = checkNotNull(dialog.findViewById<TextView>(R.id.confirm_message))
            val events = AppFeedbackCenter.events.value.filter { it.message.contains(marker) }
            assertEquals("$marker queued error count", 1, events.size)
            val event = events.single()
            assertEquals(marker, FeedbackTone.ERROR, event.tone)
            val messageNode = text.createAccessibilityNodeInfo()
            try {
                assertEquals(marker, event.message, text.text.toString())
                assertEquals(marker, event.message, messageNode.text.toString())
                assertTrue(marker, messageNode.isVisibleToUser)
            } finally { messageNode.recycle() }

            val footer = requireNotNull(dialog.findViewById<ViewGroup>(R.id.confirm_actions)) { "$marker action footer" }
            assertEquals("$marker confirmation action count", 1, footer.childCount)
            val ok = requireNotNull(footer.getChildAt(0) as? Button) { "$marker confirmation action" }
            val label = activity.getString(android.R.string.ok)
            assertEquals(marker, label, ok.text.toString())
            val decor = checkNotNull(dialog.window).decorView
            await("$marker attached and measured OK") {
                dialog.isShowing && ok.isAttachedToWindow && ok.isShown && ok.width > 0 && ok.height > 0
            }
            assertSame(marker, decor, ok.rootView)
            // The mounted sheet enables its actions when its own window receives focus.
            if (!decor.hasWindowFocus()) {
                val root = ReflectionHelpers.callInstanceMethod<Any>(decor, "getViewRootImpl")
                Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(true)
            }
            ok.requestRectangleOnScreen(Rect(0, 0, ok.width, ok.height), true)
            await("$marker focused, enabled and visible OK") {
                dialog.isShowing && ok.hasWindowFocus() && ok.isEnabled && ok.isClickable && ok.getGlobalVisibleRect(Rect())
            }
            val matching = descendants(decor).filterIsInstance<TextView>().filter {
                it.isClickable && it.text.toString() == label
            }.toList()
            assertEquals("$marker clickable OK count in dialog", 1, matching.size)
            assertSame(marker, ok, matching.single())
            val actionNode = ok.createAccessibilityNodeInfo()
            try {
                assertEquals(marker, label, actionNode.text.toString())
                assertTrue(marker, actionNode.isVisibleToUser && actionNode.isEnabled && actionNode.isClickable)
                assertTrue(marker, AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in actionNode.actionList)
            } finally { actionNode.recycle() }
            assertTrue(marker, ok.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            await("acknowledged dialog retired: $marker") {
                !dialog.isShowing && AppFeedbackCenter.events.value.none { it.id == event.id }
            }
            if (!activity.window.decorView.hasWindowFocus()) controller.windowFocusChanged(true)
        }
        suspend fun await(message: String, ready: () -> Boolean) {
            try { withTimeout(10_000) { while (!ready()) frame() } }
            catch (timeout: TimeoutCancellationException) { throw AssertionError(message, timeout) }
        }
        var width = 199
        suspend fun frame() {
            platformFrame()
            val decor = activity.window.decorView
            decor.measure(exact(width), exact(421)); decor.layout(0, 0, width, 421)
            if (route == "onboarding" && content.width > 0 && content.height > 0) {
                val bitmap = Bitmap.createBitmap(content.width, content.height, Bitmap.Config.ARGB_8888)
                try { content.draw(Canvas(bitmap)) } finally { bitmap.recycle() }
            }
            delay(1)
        }

        suspend fun close() {
            closed = true
            if (::content.isInitialized) content.removeCallbacks(render)
            val errors = mutableListOf<Throwable>()
            fun release(action: () -> Unit) { try { action() } catch (t: Throwable) { errors += t } }
            if (::storage.isInitialized) release(storage::releaseAll)
            if (::mounted.isInitialized) release(mounted::close)
            if (::window.isInitialized) release(window::close)
            if (::controller.isInitialized) release { controller.pause().stop().destroy() }
            try {
                withTimeout(10_000) {
                    while ((::lifecycleJob.isInitialized && !lifecycleJob.isCompleted) ||
                        processOnboardingFinish.state.value == OnboardingFinishState.RUNNING ||
                        (::storage.isInitialized && storage.activeCalls.get() != 0)) {
                        platformFrame(); delay(1)
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                errors += AssertionError("Fixture owners did not retire; finish=${processOnboardingFinish.state.value}", timeout)
            } catch (t: Throwable) { errors += t }
            release {
                check(!::lifecycleJob.isInitialized || lifecycleJob.isCompleted)
                check(processOnboardingFinish.state.value != OnboardingFinishState.RUNNING)
                check(!::storage.isInitialized || storage.activeCalls.get() == 0)
                check(!ownsRoot || ServiceStateOsShadow.fixtureRoot == storage.root.toPath())
                if (ownsRoot) {
                    JournalHostIoShadow.finishFixture()?.let(errors::add)
                    while (true) AppFeedbackCenter.events.value.firstOrNull()?.let {
                        AppFeedbackCenter.acknowledge(it.id)
                    } ?: break
                    ServiceStateOsShadow.fixtureRoot = null
                    ownsRoot = false
                    release { check(storage.root.deleteRecursively()) }
                }
                // Restore shared platform observations only after all owned work is terminal.
                release { oldOverlay?.let(ShadowSettings::setCanDrawOverlays) }
                release { power?.let {
                    shadowOf(it).setIgnoringBatteryOptimizations(RuntimeEnvironment.getApplication().packageName, oldBatteryExemption)
                } }
                release { shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(*granted.toTypedArray()) }
            }
            errors.firstOrNull()?.let { first -> errors.drop(1).forEach(first::addSuppressed); throw first }
        }
    }

    companion object {
        private fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
        private fun platformFrame() {
            ShadowSystemClock.advanceBy(Duration.ofMillis(16))
            val main = shadowOf(Looper.getMainLooper())
            repeat(128) { if (main.isIdle) return; main.runOneTask() }
            check(main.isIdle) { "Main did not quiesce after a finite platform frame" }
        }
        private fun descendants(view: View): Sequence<View> = sequence {
            yield(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
        }

    }
}

internal class OnboardingRecoveryFrameClock : ExternalResource() {
    private var oldPaused = false
    private lateinit var oldDelay: Duration

    override fun before() {
        oldPaused = ShadowChoreographer.isPaused()
        oldDelay = ShadowChoreographer.getFrameDelay()
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    override fun after() {
        ShadowChoreographer.setFrameDelay(oldDelay)
        ShadowChoreographer.setPaused(oldPaused)
    }
}

/** A real Activity/window/lifecycle with a test-owned storage/service boundary; no focus override. */
class OnboardingRecoveryHostActivity : ComponentActivity() {
    var storage: Context? = null
    override fun attachBaseContext(base: Context) {
        val config = Configuration(base.resources.configuration).apply { fontScale = 2f }
        super.attachBaseContext(base.createConfigurationContext(config))
    }
    override fun getApplicationContext(): Context = storage ?: super.getApplicationContext()
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        storage?.getSharedPreferences(name, mode) ?: super.getSharedPreferences(name, mode)
    override fun getNoBackupFilesDir(): File = storage?.noBackupFilesDir ?: super.getNoBackupFilesDir()
    override fun bindService(service: Intent, connection: ServiceConnection, flags: Int) = false
    override fun startService(service: Intent): ComponentName? = storage?.startService(service)
        ?: super.startService(service)
}
