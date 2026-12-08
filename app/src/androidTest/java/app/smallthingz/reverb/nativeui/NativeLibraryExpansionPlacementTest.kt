package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot

import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenu
import app.smallthingz.nativecomponents.reverb.NativeWindowAnchoredMenu
import android.graphics.Rect
import android.view.View
import app.smallthingz.reverb.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLibraryExpansionPlacementTest {
    private fun LibraryPlacementMount.lastBounds(): Rect {
        val key = checkNotNull(page.detailTarget).key
        val first = checkNotNull(tag("$key.name"))
        val last = checkNotNull(tag("$key.cancel"))
        assertTrue(first.isAttachedToWindow && last.isAttachedToWindow)
        return Rect(0, top(first), viewport.width, top(last) + last.height)
    }

    private fun LibraryPlacementMount.scrollToLast() {
        runOnDeviceMain { viewport.scrollTo(0, viewport.getChildAt(0).height) }
        settle()
    }

    private fun LibraryPlacementMount.openInfo() {
        runOnDeviceMain {
            assertTrue(rowButton(records.last()).performLongClick())
            present()
        }
        settle()
        runOnDeviceMain {
            val menu = checkNotNull(page.anchoredMenu)
            val owner = NativeReverbWindow::class.java.getDeclaredField("anchoredMenu")
                .apply { isAccessible = true }.get(window)
            val mounted = NativeWindowAnchoredMenu::class.java.getDeclaredField("menu")
                .apply { isAccessible = true }.get(owner) as NativeAnchoredMenu
            val action = menu.actions.single { it.id.endsWith(".info") }
            val button = checkNotNull(mounted.panel?.findViewWithTag<View>(action.id))
            assertTrue(button.isAttachedToWindow && button.isEnabled)
            assertTrue(button.performClick())
            present()
        }
        settle()
    }

    @Test fun lastInfoCardBecomesFullyVisibleWithoutRebuildingCatalog() =
        withLibraryPlacement(records = List(12, ::placementRecord), width = 360, height = 600) {
            scrollToLast()
            lateinit var slots: List<NativeLibrarySlot>
            lateinit var id: String
            lateinit var neighbor: View
            lateinit var originalViewport: View
            var revision = -1L
            var collapsedTop = 0
            var collapsedHeight = 0
            runOnDeviceMain {
                slots = model.slots
                revision = model.revision
                id = rowId(records.last())
                val button = rowButton(records.last())
                originalViewport = viewport
                neighbor = rowButton(records[records.lastIndex - 1])
                collapsedTop = top(button)
                collapsedHeight = button.height
            }
            openInfo()
            runOnDeviceMain {
                val bounds = lastBounds()
                assertEquals(id, checkNotNull(page.detailTarget).key + ".open")
                assertSame(originalViewport, viewport)
                assertSame(neighbor, rowButton(records[records.lastIndex - 1]))
                assertSame("Finished slot descriptors retained", slots, model.slots)
                assertEquals("Catalog revision retained", revision, model.revision)
                assertTrue(bounds.height() > collapsedHeight)
                assertTrue(bounds.height() <= viewport.height)
                assertTrue(bounds.top >= viewport.paddingTop && bounds.top < collapsedTop)
                assertTrue(bounds.bottom <= viewport.height - viewport.paddingBottom)
            }
        }

    @Test fun oversizedInfoAnchorsItsStartAndUserScrollCanReachTheEnd() =
        withLibraryPlacement(records = List(12, ::placementRecord), width = 240, height = 220) {
            scrollToLast()
            openInfo()
            runOnDeviceMain {
                val bounds = lastBounds()
                assertTrue(bounds.height() > viewport.height)
                assertEquals(viewport.paddingTop, bounds.top)
                dragThumb(1f)
            }
            settle()
            var userY = 0
            runOnDeviceMain {
                assertTrue(lastBounds().bottom <= viewport.height)
                userY = viewport.scrollY
                present()
            }
            settle()
            runOnDeviceMain { assertEquals(userY, viewport.scrollY) }
        }

    @Test fun dismissalAndAcceptedUserInputRetirePostedRevealsBeforePlacement() =
        withLibraryPlacement(records = List(12, ::placementRecord), width = 320, height = 560) {
            scrollToLast()
            openInfo()
            var interrupted = 0
            runOnDeviceMain {
                // Change the actual viewport height and force its layout before the next pre-draw.
                val w = host.width
                val h = dp(240)
                host.layoutParams = host.layoutParams.apply { height = h }
                host.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                host.layout(host.left, host.top, host.left + w, host.top + h)
                dragThumb(.42f)
                interrupted = viewport.scrollY
                present()
            }
            settle()
            runOnDeviceMain {
                assertEquals(interrupted, viewport.scrollY)
                assertTrue(lastBounds().top > viewport.paddingTop)
                assertTrue(screen.back())
                present()
                assertNull(page.detailTarget)
            }
            settle()
            var dismissed = 0
            runOnDeviceMain { dismissed = viewport.scrollY }
            settle()
            runOnDeviceMain {
                assertEquals("No delayed reveal after dismissal", dismissed, viewport.scrollY)
                assertTrue(rowButton(records.last()).isAttachedToWindow)
            }
        }
}
