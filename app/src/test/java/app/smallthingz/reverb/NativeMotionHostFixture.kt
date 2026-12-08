package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.animation.ValueAnimator
import android.graphics.Picture
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import org.robolectric.Robolectric

/** Feed actual Android events to the production host. Advance the platform animator without sleeping. */
internal class NativeMotionHostFixture(beforeWindowFocus: ((View) -> Unit)? = null) : AutoCloseable {
    private val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    val activity = owner.get()
    val motion = NativeScreenMotion(
        activity, R.drawable.reverb_icon_arrow_back, R.drawable.reverb_icon_warning, R.string.back,
    ) { reverbButtonPresentation }
    val routes = NativeRouteStack(false, null)
    val touch = NativeMotionEvents(motion::dispatchTouchEvent)
    var navigationCount = 0
        private set

    init {
        motion.admitsHomeOrigin = { routes.current == "home" }
        motion.admitsHome = { _, _ -> routes.current == "home" }
        motion.preview = { Picture() }
        motion.navigate = ::open
        activity.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (motion.closingToHome) return
                check(routes.current != "home") { "Repeated Back escaped a committing route close" }
                if (!commitBack()) back()
            }
        })
        activity.setContentView(motion)
        owner.visible()
        beforeWindowFocus?.invoke(activity.window.decorView)
        owner.windowFocusChanged(true)
        val exact = View.MeasureSpec.EXACTLY
        motion.measure(View.MeasureSpec.makeMeasureSpec(500, exact), View.MeasureSpec.makeMeasureSpec(1000, exact))
        motion.layout(0, 0, 500, 1000)
    }

    private fun state(name: String) = NativeScreenMotion::class.java.getDeclaredField(name).let {
        it.isAccessible = true
        it.get(motion)
    }
    val pose get() = state("pose") as Float
    val animator get() = state("animator") as ValueAnimator?
    fun open(route: String) {
        val old = routes.current
        if (routes.navigate(route)) {
            navigationCount++
            motion.changed(old, route)
            motion.presented()
        }
    }
    fun hardwareBack() = activity.onBackPressedDispatcher.onBackPressed()
    fun commitBack(onSettled: () -> Unit = {}): Boolean {
        if (routes.snapshot().dropLast(1).lastOrNull() != "home") return false
        val route = routes.current
        return motion.commitBack(route) {
            check(routes.current == route && routes.back()) { "Stale or duplicate terminal Back for $route" }
            onSettled()
        }
    }
    fun back() {
        val old = routes.current
        if (routes.back()) {
            motion.changed(old, routes.current)
            motion.presented()
        }
    }
    fun startBack(raw: Float = 0f) = motion.startBack(routes.current, BackEventCompat.EDGE_LEFT, raw)
    fun frame(fraction: Float) { checkNotNull(animator).setCurrentFraction(fraction) }
    fun settle() { animator?.end() }
    override fun close() {
        motion.retire()
        owner.pause().stop().destroy()
    }
}

internal data class Contact(val id: Int, val x: Float, val y: Float)
internal class NativeMotionEvents(private val send: (MotionEvent) -> Boolean) {
    private var time = 1000L
    private var down = time
    fun one(action: Int, x: Float, y: Float) = event(action, Contact(7, x, y))
    fun event(action: Int, vararg contacts: Contact, flags: Int = 0, mouse: Boolean = false, buttons: Int = 0): Boolean {
        time += 16
        if (action == MotionEvent.ACTION_DOWN) down = time
        val props = contacts.map { c -> MotionEvent.PointerProperties().apply {
            id = c.id
            toolType = if (mouse) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
        } }.toTypedArray()
        val coords = contacts.map { c -> MotionEvent.PointerCoords().apply {
            x = c.x; y = c.y; pressure = 1f; size = 1f
        } }.toTypedArray()
        val input = MotionEvent.obtain(down, time, action, props.size, props, coords, 0, buttons, 1f, 1f, 0, 0,
            if (mouse) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN, flags)
        return try { send(input) } finally { input.recycle() }
    }
}
