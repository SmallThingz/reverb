package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry

/** A real Settings draft, form publisher and same-window renderer, with no durable save. */
internal class NativeDropdownDeviceFixture(
    override val activity: ComponentActivity,
    geometry: NativeSettingsGeometry = NativeSettingsGeometry(),
) : NativeScreenHost {
    val surface = FrameLayout(activity)
    val content: FrameLayout
    val screen = NativeSettingsScreen(this)
    val renderer: NativeReverbWindow
    private var publishedSheet: NativeConfirmationSheet? = null
    private var active = true
    override val isCurrentRoute get() = active
    val actions = mutableListOf<Pair<String, String>>()
    var presentation: (NativePage) -> NativePage = { it }

    init {
        activity.setContentView(surface)
        content = activity.findViewById(android.R.id.content)
        renderer = NativeReverbWindow(activity, surface, NativeBlobBinding(activity), geometry, onAction = ::dispatch)
        renderer.setStarted(true)
    }

    private fun dispatch(id: String, key: String): Boolean {
        publishedSheet?.let {
            if (!it.admits(id) || !renderer.consumeConfirmationAction(id)) return false
            publishedSheet = null
        }
        actions += id to key
        screen.action(id, key)
        return true
    }

    override fun invalidate() {
        if (active) {
            val page = presentation(screen.page())
            publishedSheet = page.sheet
            renderer.present("settings", page)
        }
    }
    override fun navigate(route: String) = error("Unexpected navigation to $route")
    override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
    override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")
    override fun previewTheme(mode: AppThemeMode?) {}

    // The mounted screen owns the draft. Inspect that exact owner for revision checks and
    // provide a deterministic hardware-options update without changing device audio routing.
    val settingsOwner: NativeSettingsOwner get() = NativeSettingsScreen::class.java.getDeclaredField("owner").run {
        isAccessible = true
        get(screen) as NativeSettingsOwner
    }

    fun item(id: String) = screen.page().items.single { it.id == id }
    fun anchor(id: String): ViewGroup = requireNotNull(surface.findViewWithTag(id))
    fun popup(): FrameLayout? = (0 until content.childCount).map { content.getChildAt(it) }
        .filterIsInstance<FrameLayout>().singleOrNull { it.accessibilityPaneTitle != null }

    fun reveal(id: String) {
        await("hydrated and laid-out $id") {
            val face = surface.findViewWithTag<View>(id)
            face != null && face.isEnabled && face.height > 0 && face.hasWindowFocus()
        }
        runOnDeviceMain {
            val face = anchor(id)
            val viewport = generateSequence(face.parent) { it.parent }.filterIsInstance<ScrollView>().first()
            val location = IntArray(2)
            face.getLocationOnScreen(location)
            val y = location[1]
            viewport.getLocationOnScreen(location)
            viewport.scrollBy(0, y - location[1] - (viewport.height - face.height) / 2)
        }
    }

    fun await(condition: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        do {
            var reached = false
            runOnDeviceMain { reached = ready() }
            if (reached) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Timed out waiting for $condition")
    }

    fun close() {
        if (!active) return
        active = false
        try { screen.close() } finally { renderer.close() }
    }
}

internal fun withNativeDropdownDevice(
    geometry: NativeSettingsGeometry = NativeSettingsGeometry(),
    block: NativeDropdownDeviceFixture.() -> Unit,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
    var fixture: NativeDropdownDeviceFixture? = null
    try {
        runOnDeviceMain {
            val mounted = NativeDropdownDeviceFixture(activity, geometry)
            fixture = mounted
            mounted.screen.start()
        }
        requireNotNull(fixture).block()
    } finally {
        runOnDeviceMain {
            try { fixture?.close() } finally { activity.finish() }
        }
    }
}
