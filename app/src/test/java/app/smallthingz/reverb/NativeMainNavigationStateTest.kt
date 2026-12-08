package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativePanelDrag
import app.smallthingz.nativecomponents.reverb.NativeScreenRequests
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import org.junit.Assert.*
import org.junit.Test

class NativeMainNavigationStateTest {
    @Test fun restoredPanelPairsUnwindInOrderAndKeepEachCoveredCaller() {
        val panels = listOf("library", "settings", "incidents", "about")
        for (lower in panels) for (upper in panels.filter { it != lower }) {
            val saved = listOf("home", lower, upper)
            val routes = NativeRouteStack(false, saved)
            val requests = NativeScreenRequests(routes)
            val lowerCaller = requests.caller(lower)
            val lowerRequest = requests.begin(lowerCaller, NativeScreenRequests.Kind.PICKER, 7)
            val upperCaller = requests.caller(upper)
            val upperRequest = requests.begin(upperCaller, NativeScreenRequests.Kind.PERMISSION, 7)

            assertEquals(saved, routes.snapshot())
            assertTrue(routes.back())
            assertEquals(lower, routes.current)
            assertEquals(listOf(upperRequest.key), requests.retireRemoved())
            assertSame(lowerCaller, requests.caller(lower))
            assertTrue(requests.deliver(lowerRequest.key, lowerRequest.kind) { route, code ->
                assertEquals(lower, route)
                assertEquals(7, code)
            })
            assertThrows(IllegalStateException::class.java) { requests.begin(upperCaller, upperRequest.kind, 7) }
            assertTrue(routes.back())
            assertEquals("home", routes.current)
            assertFalse(routes.back())
        }
    }

    @Test fun libraryHeaderReplacementAndAboutOverlayHaveDifferentCallerLifetimes() {
        for (next in listOf("settings", "incidents", "about")) {
            val routes = NativeRouteStack(false, listOf("home", "library"))
            val requests = NativeScreenRequests(routes)
            val library = requests.caller("library")
            val pending = requests.begin(library, NativeScreenRequests.Kind.PICKER, 1)
            assertTrue(routes.navigate(next))
            val removed = requests.retireRemoved()
            assertTrue(routes.back())
            if (next == "about") {
                assertEquals("library", routes.current)
                assertSame(library, requests.caller("library"))
                assertTrue(removed.isEmpty())
            } else {
                assertEquals("home", routes.current)
                assertEquals(listOf(pending.key), removed)
                assertTrue(routes.navigate("library"))
                assertNotSame(library, requests.caller("library"))
            }
        }
    }

    @Test fun homeRevealStartsAtItsOwnEdgeAndOnlyCommittedTravelNavigates() {
        val routes = NativeRouteStack(false, null)
        val drag = NativePanelDrag(slop = 4f)
        for ((crossing, direction, destination) in listOf(
            Triple(48f, 1, "settings"), Triple(52f, -1, "library"),
        )) {
            val down = crossing - direction * 4f
            fun cross() {
                drag.begin(7, down, 100f, true)
                assertTrue(drag.move(crossing))
                assertEquals(destination, drag.route)
                assertEquals(0f, drag.progress, 0f)
            }
            cross()
            assertTrue(drag.move(crossing + direction * 36f))
            drag.cancel()
            assertNull(drag.finish())
            cross()
            assertTrue(drag.move(crossing + direction * 11f))
            assertNull(drag.finish())
            assertEquals("home", routes.current)
            cross()
            assertTrue(drag.move(crossing + direction * 12f))
            assertTrue(routes.navigate(requireNotNull(drag.finish())))
            assertEquals(destination, routes.current)
            assertTrue(routes.back())
        }
        drag.begin(7, 45f, 100f, true)
        assertTrue(drag.move(50f))
        assertNull(drag.route)
        assertTrue(drag.move(95f))
        assertNull(drag.finish())
    }

    @Test fun coveredHomeAndConfirmationBothBlockHomeReveal() {
        val home = NativePage("Home", listOf(NativeItem("nav:library", "Library"), NativeItem("nav:settings", "Settings")))
        assertTrue(admitsNativeHomePull("home", home))
        for (route in listOf("library", "settings", "incidents", "about", "onboarding")) {
            assertFalse(admitsNativeHomePull(route, home))
        }
        val cancel = NativeItem("cancel", "Cancel")
        val modal = NativeConfirmationSheet("Clear?", "", listOf(cancel), cancel.id)
        assertFalse(admitsNativeHomePull("home", home.copy(sheet = modal)))
        assertFalse(admitsNativeHomePull("home", home.copy(items = home.items + NativeItem("range", "", kind = "edit"))))
    }
}
