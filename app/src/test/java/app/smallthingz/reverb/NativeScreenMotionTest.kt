package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativePanelDrag
import app.smallthingz.nativecomponents.reverb.backPanelPose
import app.smallthingz.nativecomponents.reverb.horizontalPanelSign
import androidx.activity.BackEventCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeScreenMotionTest {
    private val drag = NativePanelDrag(8f)

    @Test fun downFromUpperZoneOpensSettingsAtTwelvePercentBeyondSlop() {
        drag.begin(7, 472f, 1000f, true)
        assertFalse(drag.move(479f))
        assertTrue(drag.move(480f))
        assertTrue(drag.move(599f))
        assertEquals(.119f, drag.progress, .0001f)
        assertNull(drag.finish())
        drag.begin(7, 472f, 1000f, true)
        assertTrue(drag.move(480f))
        assertTrue(drag.move(600f))
        assertEquals("settings", drag.finish())
    }

    @Test fun lowerZoneOpensLibraryAndReversalCanCancel() {
        drag.begin(7, 528f, 1000f, true)
        assertTrue(drag.move(520f))
        assertTrue(drag.move(370f))
        assertEquals("library", drag.finish())
        drag.begin(7, 800f, 1000f, true)
        assertTrue(drag.move(600f))
        assertTrue(drag.move(795f))
        assertEquals(0f, drag.progress, 0f)
        assertNull(drag.finish())
    }

    @Test fun excludedOriginDeadBandAndWrongAxisNeverClaimLaterMovement() {
        drag.begin(7, 200f, 1000f, false)
        assertFalse(drag.move(800f))
        drag.begin(7, 490f, 1000f, true)
        assertTrue(drag.move(500f))
        assertTrue(drag.move(800f))
        assertNull(drag.finish())
        drag.begin(7, 200f, 1000f, true)
        assertFalse(drag.move(200f)) // Horizontal-only movement supplies no vertical travel.
        assertNull(drag.finish())
        drag.begin(7, 200f, 1000f, true)
        assertTrue(drag.move(180f))
        assertEquals(0f, drag.progress, 0f)
        assertNull(drag.finish())
    }

    @Test fun cancelRetiresClaimAndDistance() {
        drag.begin(7, 350f, 1000f, true)
        assertTrue(drag.move(450f))
        drag.cancel()
        assertFalse(drag.move(700f))
        assertNull(drag.finish())
        assertEquals(0f, drag.progress, 0f)
    }

    @Test fun onlyPresentedHomeNavigationAdmitsPulls() {
        val items = listOf(NativeItem("nav:settings", ""), NativeItem("nav:library", ""))
        val home = NativePage("", items)
        assertTrue(admitsNativeHomePull("home", home))
        val cancel = NativeItem("cancel", "Cancel")
        val sheet = NativeConfirmationSheet("Confirm", "", listOf(cancel), cancel.id)
        assertFalse(admitsNativeHomePull("home", home.copy(sheet = sheet)))
        for (route in listOf("library", "settings", "incidents", "about", "onboarding"))
            assertFalse(admitsNativeHomePull(route, home))
        assertFalse(admitsNativeHomePull("home", null))
        assertFalse(admitsNativeHomePull("home", home.copy(items = items + NativeItem("draft.cancel", ""))))
        assertFalse(admitsNativeHomePull("home", home.copy(items = items + NativeItem("range", "", kind = "edit"))))
        assertFalse(admitsNativeHomePull("home", home.copy(items = listOf(items.first(), items.last().copy(enabled = false)))))
    }

    @Test fun predictiveBackContinuesFromInterruptedForwardPoseAndUsesPhysicalEdge() {
        assertEquals(.6f, backPanelPose(.6f, 0f), 0f)
        assertEquals(.3f, backPanelPose(.6f, .5f), .0001f)
        assertEquals(0f, backPanelPose(.6f, 1.5f), 0f)
        for (rtl in listOf(false, true)) {
            assertEquals(-1, horizontalPanelSign(BackEventCompat.EDGE_RIGHT, rtl))
            assertEquals(1, horizontalPanelSign(BackEventCompat.EDGE_LEFT, rtl))
            assertEquals(if (rtl) -1 else 1, horizontalPanelSign(BackEventCompat.EDGE_NONE, rtl))
        }
    }
}
