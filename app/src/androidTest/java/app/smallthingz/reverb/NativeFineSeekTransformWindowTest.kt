package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFineSeekPuck
import app.smallthingz.nativecomponents.reverb.NativeFineSeekModel
import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import app.smallthingz.nativecomponents.reverb.NativeFineSeekClock
import android.content.Intent
import android.graphics.Matrix
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeFineSeekTransformWindowTest {
    @Test fun scrolledScaledParentPreservesHomeAndLibraryRelativeInput() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var root: FrameLayout
        lateinit var parent: FrameLayout
        lateinit var puck: NativeFineSeekPuck
        var release: (() -> Unit)? = null
        var scheduled: Choreographer.FrameCallback? = null
        try {
            runOnDeviceMain {
                root = FrameLayout(activity)
                parent = FrameLayout(activity)
                puck = NativeFineSeekPuck(activity, R.string.player_play, R.string.player_pause, object : NativeFineSeekClock {
                    override fun post(frame: Choreographer.FrameCallback) { scheduled = frame }
                    override fun remove(frame: Choreographer.FrameCallback) { if (scheduled === frame) scheduled = null }
                })
                release = puck::close
                activity.setContentView(root)
                root.addView(parent, FrameLayout.LayoutParams(-1, -1))
                parent.addView(puck, FrameLayout.LayoutParams(360, 132).apply { leftMargin = 30; topMargin = 90 })
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertTrue(puck.hasWindowFocus())
                for (compact in listOf(false, true)) for (direction in listOf(-1, 1)) {
                    fun sample(transformed: Boolean): List<Float> {
                        parent.scrollTo(if (transformed) 13 else 0, if (transformed) 21 else 0)
                        parent.pivotX = 0f
                        parent.pivotY = 0f
                        parent.scaleX = if (transformed) .83f else 1f
                        parent.scaleY = if (transformed) .91f else 1f
                        parent.translationX = if (transformed) 16f else 0f
                        val rates = mutableListOf<Float>()
                        var committed = 0f
                        var ends = 0
                        puck.verticalGestureHeightPx = if (compact) 160 else null
                        puck.bind(NativeFineSeekModel(Any(), 30f, false, true, compact, begin = { rate ->
                            rates += rate
                            object : NativeFineSeekGesture {
                                override fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean {
                                    committed += deltaSeconds
                                    return true
                                }
                                override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
                                    rates += rate
                                    return true
                                }
                                override fun finish(): Boolean { ends++; return true }
                                override fun cancel() = error("Live gesture cancelled")
                            }
                        }, toggle = { error("Drag toggled playback") }), false)
                        val down = SystemClock.uptimeMillis()
                        fun touch(action: Int, x: Float, y: Float, ms: Long) {
                            val point = floatArrayOf(x, y)
                            val transform = Matrix()
                            puck.transformMatrixToGlobal(transform)
                            root.transformMatrixToLocal(transform)
                            transform.mapPoints(point)
                            val event = MotionEvent.obtain(down, down + ms, action, point[0], point[1], 0)
                            try { assertTrue(root.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                        touch(MotionEvent.ACTION_DOWN, 180f, 66f, 0)
                        touch(MotionEvent.ACTION_MOVE, 180f + direction * 75f, 59f, 16)
                        for (time in listOf(1000L, 1020L, 1040L)) {
                            val frame = requireNotNull(scheduled)
                            scheduled = null
                            frame.doFrame(time * 1_000_000L)
                        }
                        touch(MotionEvent.ACTION_UP, 180f + direction * 75f, 59f, 56)
                        assertEquals(1, ends)
                        assertEquals(3, rates.size)
                        assertTrue(committed * direction > 0)
                        // Finish the return before starting another coordinate sample.
                        for (time in listOf(1100L, 1400L)) {
                            val frame = scheduled
                            scheduled = null
                            frame?.doFrame(time * 1_000_000L)
                        }
                        return rates + committed
                    }
                    val baseline = sample(false)
                    val transformed = sample(true)
                    baseline.indices.forEach { assertEquals(baseline[it], transformed[it], .0001f) }
                }
            }
        } finally {
            runOnDeviceMain { try { release?.invoke() } finally { activity.finish() } }
        }
    }
}
