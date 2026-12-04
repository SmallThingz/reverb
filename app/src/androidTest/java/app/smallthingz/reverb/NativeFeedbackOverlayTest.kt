package app.smallthingz.reverb

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

@RunWith(AndroidJUnit4::class)
class NativeFeedbackOverlayTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun testCardStaysInViewportAndClearsWithoutMovingContent() = runOnDeviceMain {
        val context = instrumentation.targetContext
        val host = FrameLayout(context)
        val viewport = ScrollView(context)
        val content = FrameLayout(context).apply { minimumHeight = 6000 }
        viewport.addView(content)
        host.addView(viewport)
        val overlay = NativeFeedbackOverlay(host)
        overlay.bind(null, "library", false)
        assertEquals(1, host.childCount)
        val event = FeedbackEvent(1L, "Saved recording", FeedbackTone.SUCCESS)
        overlay.bind(event, "library", false)
        fun layout() {
            fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            host.measure(exact(600), exact(1200))
            host.layout(0, 0, 600, 1200)
        }
        layout()
        val card = host.getChildAt(1) as FrameLayout
        val label = card.getChildAt(0) as TextView
        assertEquals(event.message, label.text.toString())
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, label.accessibilityLiveRegion)
        assertFalse(label.isClickable)
        assertTrue(label.height > 1 && card.top >= 0 && card.bottom < host.height)
        fun cardBounds() = android.graphics.Rect().also {
            label.getDrawingRect(it)
            host.offsetDescendantRectToMyCoords(label, it)
        }
        val position = cardBounds()
        viewport.scrollTo(0, 3000)
        assertEquals(3000, viewport.scrollY)
        assertEquals(position, cardBounds())
        overlay.bind(event, "library", false)
        assertSame(card, host.getChildAt(1))
        overlay.bind(event.copy(id = 2, message = "Delete failed", tone = FeedbackTone.ERROR), "library", true)
        assertEquals(2, host.childCount)
        val replacement = (host.getChildAt(1) as FrameLayout).getChildAt(0) as TextView
        assertEquals("Delete failed", replacement.text.toString())
        overlay.bind(null, "library", true)
        assertEquals(1, host.childCount)
        assertSame(viewport, host.getChildAt(0))
        assertEquals(3000, viewport.scrollY)
    }
}
