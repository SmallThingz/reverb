package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerViewport
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import kotlin.math.roundToInt

internal data class OnboardingPosition(val page: Int, val offset: Float, val moving: Boolean, val visible: Boolean)

internal class OnboardingPagerDeviceFixture(
    override val activity: ComponentActivity, widthDp: Int, heightDp: Int, rtl: Boolean,
) : NativeScreenHost {
    val host = FrameLayout(activity)
    val actions = mutableListOf<String>()
    val screen = NativeOnboardingScreen(this)
    val window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, value ->
        if (published?.items?.any { it.id == id && it.enabled } == true) {
            actions += id
            screen.action(id, value)
            invalidate()
            true
        } else false
    }
    private var open = true
    private var published: NativePage? = null
    val model get() = requireNotNull(published?.onboardingPager)
    val pager get() = views().filterIsInstance<NativeOnboardingPagerViewport>().single()
    val lastPosition: OnboardingPosition? get() {
        val model = published?.onboardingPager ?: return null
        val saved = screen.saveState().getBundle("native_onboarding_viewport") ?: return null
        return OnboardingPosition(saved.getInt("page"), saved.getFloat("offset"), model.moving, model.visible)
    }
    private var renderPosted = false
    val step get() = screen.saveState().getInt("step")
    override val isCurrentRoute get() = open

    init {
        host.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        val density = activity.resources.displayMetrics.density
        val frame = FrameLayout(activity)
        frame.addView(host, FrameLayout.LayoutParams((widthDp * density).roundToInt(), (heightDp * density).roundToInt()))
        activity.setContentView(frame)
    }

    fun start(initial: Int, offset: Float, saved: Bundle? = null) {
        screen.restoreState((saved?.let(::Bundle) ?: Bundle()).apply {
            putInt("step", initial)
            putBundle("native_onboarding_viewport", Bundle().apply {
                putInt("page", initial)
                putFloat("offset", offset)
            })
        })
        window.setStarted(true)
        screen.start()
        invalidate()
    }

    override fun invalidate() {
        if (!open || renderPosted) return
        renderPosted = true
        host.postOnAnimation {
            renderPosted = false
            if (!open) return@postOnAnimation
            val page = screen.page()
            published = page
            window.present("onboarding", page)
        }
    }

    fun views(): Sequence<View> {
        fun traverse(view: View): Sequence<View> = sequence {
            yield(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(traverse(view.getChildAt(i)))
        }
        return traverse(host)
    }

    fun pageScroll(): ScrollView = requireNotNull(pager.findViewWithTag("onboarding.page.$step"))

    fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            var reached = false
            runOnDeviceMain { reached = condition() }
            if (reached) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Timed out waiting for $description")
    }

    fun awaitMount() = await("hydrated onboarding page and window layout") {
        published?.items?.any { it.id == "next" || it.id == "finish" } == true &&
            lastPosition?.let { it.visible && !it.moving } == true &&
            host.hasWindowFocus() && host.isLaidOut && !host.isLayoutRequested
    }

    override fun viewportPosition(rows: List<String>) = window.viewportPosition("onboarding", rows)
    override fun restoreViewport(rows: List<String>, index: Int, offset: Int) =
        window.restoreViewport("onboarding", rows, index, offset) { open }
    override fun navigate(route: String) = error("Unexpected onboarding navigation to $route")
    override fun previewTheme(mode: AppThemeMode?) = Unit
    override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
    override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")

    fun close() {
        open = false
        try { screen.close() } finally { window.close() }
    }
}

internal fun withOnboardingPager(step: Int, widthDp: Int, heightDp: Int, rtl: Boolean,
                                 offset: Float = 0f, saved: Bundle? = null, block: OnboardingPagerDeviceFixture.() -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
    val prefs = getRecorderPreferences(activity)
    val touchMode = activity.window.decorView.isInTouchMode
    val wasPending = isOnboardingPending(activity)
    val shown = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
    var fixture: OnboardingPagerDeviceFixture? = null
    try {
        if (!wasPending) assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, false).commit())
        runOnDeviceMain {
            fixture = OnboardingPagerDeviceFixture(activity, widthDp, heightDp, rtl)
            requireNotNull(fixture).start(step, offset, saved)
        }
        requireNotNull(fixture).apply {
            val field = saved?.getString("field")
            if (step == 2 && field in setOf("cutoff", "frequency", "clearance", "level")) {
                await("restored Audio editor $field") {
                    host.findViewWithTag<View>("field.$field")?.isLaidOut == true && host.hasWindowFocus()
                }
            } else awaitMount()
            block()
        }
    } finally {
        try {
            runOnDeviceMain { try { fixture?.close() } finally { activity.finish() } }
        } finally {
            try { instrumentation.setInTouchMode(touchMode) } finally {
                if (!wasPending) assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, shown).commit())
            }
        }
    }
}
