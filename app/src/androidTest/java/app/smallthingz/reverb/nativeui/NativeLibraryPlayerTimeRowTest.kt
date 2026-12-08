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
                    fun screenRect(v: View): Rect {
                        check(v.isAttachedToWindow && v.isLaidOut && v.isShown && v.width > 0 && v.height > 0)
                        val xy = IntArray(2)
                        v.getLocationOnScreen(xy)
                        return Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height)
                    }
                    // This Window retains the Activity's night mode. PlayerTimes uses
                    // onSurface for ordinary elapsed, onSurfaceVariant for ordinary duration.
                    val dark = (host.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                    val ink = when {
                        android.os.Build.VERSION.SDK_INT >= 34 -> host.context.getColor(if (dark)
                            android.R.color.system_on_surface_dark else android.R.color.system_on_surface_light)
                        android.os.Build.VERSION.SDK_INT >= 31 -> host.context.getColor(if (dark)
                            android.R.color.system_neutral2_100 else android.R.color.system_neutral2_900)
                        dark -> 0xffe6e0e9.toInt()
                        else -> 0xff1d1b20.toInt()
                    }
                    val muted = when {
                        android.os.Build.VERSION.SDK_INT >= 34 -> host.context.getColor(if (dark)
                            android.R.color.system_on_surface_variant_dark else android.R.color.system_on_surface_variant_light)
                        android.os.Build.VERSION.SDK_INT >= 31 -> host.context.getColor(if (dark)
                            android.R.color.system_neutral2_200 else android.R.color.system_neutral2_700)
                        dark -> 0xffcac4d0.toInt()
                        else -> 0xff49454f.toInt()
                    }
                    fun bounds(suffix: String, expected: String, color: Int): Rect {
                        val leaf = checkNotNull(tag(range + suffix)) as TextView
                        assertEquals(TextView::class.java, leaf.javaClass)
                        assertTrue(leaf.isAttachedToWindow && leaf.isShown)
                        assertTrue(leaf.width > 0 && leaf.height > 0)
                        assertEquals(expected, leaf.text.toString())
                        assertEquals("$suffix direction=$direction dark=$dark", color, leaf.currentTextColor)
                        val node = leaf.createAccessibilityNodeInfo()
                        try {
                            assertEquals(expected, node.text?.toString())
                            assertNull(node.contentDescription)
                            assertNull(AccessibilityNodeInfoCompat.wrap(node).stateDescription)
                        } finally { node.recycle() }
                        return screenRect(leaf)
                    }
                    val elapsed = bounds(".position", "0:01", ink)
                    val duration = bounds(".duration", "0:02", muted)
                    // Real playback detail and its mounted range, not a trim timeline,
                    // copied geometry, or a stand-in View. No call to open/seek/play.
                    val target = requireNotNull(screen.currentDetailBack())
                    assertFalse(target.detail.trimming)
                    assertSame(target.view, tag(range))
                    val wave = screenRect(target.view)
                    val full = screenRect(requireNotNull(tag(target.rowKey + ".name")))
                    // c337 recordingPlayer metrics, physical pixels (NOT scaled sp).
                    assertEquals(full.left + dp(14), wave.left)
                    assertEquals(full.right - dp(14), wave.right)
                    assertEquals(dp(128), wave.height())
                    assertEquals(wave.left, elapsed.left)
                    assertEquals(wave.right, duration.right)
                    assertEquals(wave.bottom + dp(2), minOf(elapsed.top, duration.top))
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

    @Test fun narrowPreparedPlayerUsesTheSameOuterGutterAsItsAdjacentFinishedCard() {
        val row = placementRecord(0)
        val neighbor = placementRecord(1)
        val prepared = RecordingPlaybackState(recording = row, prepared = true, playing = true,
            wantsPlayback = true, durationMillis = 2000, positionMillis = 1000)
        withLibraryPlacement(listOf(row, neighbor), prepared, width = 104, height = 800) {
            runOnDeviceMain {
                val target = requireNotNull(screen.currentDetailBack())
                assertFalse(target.detail.trimming)
                val range = page.items.single { it.kind == "library-range" }.id
                val wave = requireNotNull(tag(range))
                assertSame(target.view, wave)
                val neighborId = rowId(neighbor)
                val neighborItem = page.items.single { it.id == neighborId }
                assertNotNull(neighborItem.recordingSummary)
                val playerSlot = model.slots.indexOfFirst { it.id == target.rowKey + ".open" }
                val neighborSlot = model.slots.indexOfFirst { it.id == neighborId }
                assertTrue(playerSlot >= 0 && neighborSlot >= 0 && abs(playerSlot-neighborSlot) == 1)
                val cardButton = rowButton(neighbor)
                val card = (cardButton.parent as android.view.ViewGroup).let { plane ->
                    (0 until plane.childCount).asSequence().map(plane::getChildAt)
                        .filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>()
                        .single { (it.getChildAt(0) as TextView).text.toString() == neighbor.displayName }
                }
                fun left(v: View): Int {
                    check(v.isLaidOut && !v.isLayoutRequested && v.isAttachedToWindow && v.width > 0)
                    return IntArray(2).also(v::getLocationOnScreen)[0]
                }
                val outerLeft = left(viewport)
                val outerWidth = viewport.width
                assertEquals(dp(104), outerWidth)
                assertTrue("Old scene margin must differ from card gutter", outerWidth / 8 < dp(16))
                val cardLeft = left(card)
                val cardRight = cardLeft + card.width
                assertEquals(left(cardButton), cardLeft)
                assertEquals(cardButton.width, card.width)
                assertEquals(outerLeft + dp(16), cardLeft)
                assertEquals(outerLeft + outerWidth - dp(16), cardRight)
                val waveLeft = left(wave)
                assertEquals(cardLeft + dp(14), waveLeft)
                assertEquals(cardRight - dp(14), waveLeft + wave.width)
                assertTrue(starts.isEmpty())
            }
        }
    }
}
