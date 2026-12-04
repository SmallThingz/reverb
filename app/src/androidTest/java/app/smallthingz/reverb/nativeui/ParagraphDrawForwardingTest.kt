package app.smallthingz.reverb.nativeui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.reverb.NativeBlobBinding
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.NativePage
import app.smallthingz.reverb.NativeReverbWindow
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ParagraphDrawForwardingTest {
    @Test fun measuredMultilineParagraphPaintsIntoTheClippedDestination() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var host: FrameLayout
            lateinit var window: NativeReverbWindow
            scenario.onActivity { activity ->
                host = FrameLayout(activity)
                activity.setContentView(host)
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, _ ->
                    error("Drawing an Incidents label dispatched $id")
                }
            }
            try {
                scenario.onActivity {
                    window.setStarted(true)
                    // The empty Incidents state supplies a title and detail to a single text item.
                    window.present("incidents", NativePage("", listOf(
                        NativeItem("empty", "First line", "Second line", kind = "text")
                    )))
                }
                fun mounted() = host.descendants.filterIsInstance<TextView>().singleOrNull {
                    it.text.toString() == "First line\nSecond line"
                }
                val deadline = SystemClock.uptimeMillis() + 5_000
                var ready = false
                while (!ready && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { ready = mounted()?.layout != null }
                    if (!ready) SystemClock.sleep(16)
                }
                scenario.onActivity {
                    val label = requireNotNull(mounted()) { "Expected the measured two-line Incidents label" }
                    assertEquals(TextView::class.java, label.javaClass)
                    assertTrue(label.isAttachedToWindow && label.isLaidOut)
                    assertEquals(2, label.lineCount)
                    val layout = requireNotNull(label.layout)
                    val end = minOf(layout.getLineRight(0), layout.getLineRight(1))
                    val start = maxOf(layout.getLineLeft(0), layout.getLineLeft(1))
                    val clip = label.compoundPaddingLeft + ((start + end) / 2).toInt()
                    assertTrue(clip in 1 until label.width)
                    verifyInk(label, clip, label.currentTextColor)
                    label.setTextColor(Color.RED)
                    verifyInk(label, clip, Color.RED)
                }
            } finally {
                scenario.onActivity { window.close() }
            }
        }
    }

    private fun verifyInk(label: TextView, clip: Int, ink: Int) {
        val width = label.width
        val height = label.height
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            fun draw(right: Int): IntArray {
                bitmap.eraseColor(Color.TRANSPARENT)
                val canvas = Canvas(bitmap)
                canvas.clipRect(0, 0, right, height)
                label.draw(canvas)
                return IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
            }

            val full = draw(width)
            val clipped = draw(clip)
            val layout = requireNotNull(label.layout)
            val originY = label.baseline - layout.getLineBaseline(0)
            for (line in 0..1) {
                val top = (originY + layout.getLineTop(line)).coerceAtLeast(0)
                val bottom = (originY + layout.getLineBottom(line)).coerceAtMost(height)
                assertTrue("Line $line must paint its foreground inside the clip", (top until bottom).any { y ->
                    (0 until clip).any { x -> clipped[y * width + x] == ink }
                })
                assertTrue("The clip must cut through line $line", (top until bottom).any { y ->
                    (clip until width).any { x -> Color.alpha(full[y * width + x]) > 0 }
                })
            }
            for (y in 0 until height) full.fill(Color.TRANSPARENT, y * width + clip, (y + 1) * width)
            assertArrayEquals("Each visible pixel survives and every excluded pixel stays clear", full, clipped)
        } finally {
            bitmap.recycle()
        }
    }
}
