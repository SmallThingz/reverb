package app.smallthingz.reverb.nativeui

import android.graphics.Rect
import android.view.View
import android.widget.TextView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.reverb.RecordingPlaybackState
import app.smallthingz.reverb.runOnDeviceMain
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLibraryPlayerTimeRowTest {
    @Test fun elapsedIsPhysicallyLeftOfDurationInEitherDirection() {
        val row = placementRecord(0)
        val playing = RecordingPlaybackState(recording = row, prepared = true, playing = true,
            wantsPlayback = true, durationMillis = 2000, positionMillis = 1000)
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            withLibraryPlacement(listOf(row), playing, width = 320, height = 480, beforeFirstFrame = {
                host.layoutDirection = direction
                present()
            }) {
                runOnDeviceMain {
                    assertEquals(direction, host.layoutDirection)
                    assertTrue(starts.isEmpty())
                    val range = page.items.single { it.kind == "library-range" }.id
                    fun bounds(suffix: String, expected: String): Rect {
                        val leaf = checkNotNull(tag(range + suffix)) as TextView
                        assertEquals(TextView::class.java, leaf.javaClass)
                        assertTrue(leaf.isAttachedToWindow && leaf.isShown)
                        assertTrue(leaf.width > 0 && leaf.height > 0)
                        assertEquals(expected, leaf.text.toString())
                        val node = leaf.createAccessibilityNodeInfo()
                        try {
                            assertEquals(expected, node.text?.toString())
                            assertNull(node.contentDescription)
                            assertNull(AccessibilityNodeInfoCompat.wrap(node).stateDescription)
                        } finally { node.recycle() }
                        val at = IntArray(2)
                        leaf.getLocationOnScreen(at)
                        return Rect(at[0], at[1], at[0] + leaf.width, at[1] + leaf.height)
                    }
                    val elapsed = bounds(".position", "0:01")
                    val duration = bounds(".duration", "0:02")
                    // Released PlayerTimes places start at physical x=0 and end at the
                    // opposite edge, centering each vertically with integer division.
                    val message = "direction=$direction elapsed=$elapsed duration=$duration"
                    assertTrue(message, elapsed.right <= duration.left)
                    assertTrue(message, abs((elapsed.top + elapsed.bottom) -
                        (duration.top + duration.bottom)) <= 1)
                }
            }
        }
    }
}
