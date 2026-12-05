package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeRouteStackTest {
    @Test fun obsoleteRoutesAreIgnoredWithoutLosingValidHistory() {
        val stack = NativeRouteStack(false, listOf("home", "removed", "settings", "onboarding", "about", "old"))
        assertEquals(listOf("home", "settings", "about"), stack.snapshot())
        assertFalse(stack.navigate("old"))
        assertFalse(stack.navigate("About"))
        assertEquals("about", stack.current)
        assertTrue(stack.back())
        assertEquals("settings", stack.current)
        assertEquals("home", NativeRouteStack(false, listOf("old", "about")).current)
    }

    @Test fun pendingOnboardingOverridesStaleHistoryUntilFinish() {
        val stale = listOf("home", "settings", "incidents")
        val stack = NativeRouteStack(true, stale)
        assertEquals(listOf("onboarding"), stack.snapshot())
        assertFalse(stack.navigate("library"))
        assertFalse(stack.openSavedRecordingLibrary())
        assertEquals("onboarding", stack.current)
        assertFalse(stack.back())
        assertTrue(stack.navigate("home"))
        assertFalse(stack.back())
        assertTrue(stack.navigate("library"))
        assertTrue(stack.back())
        assertEquals("home", stack.current)
    }

    @Test fun completedOnboardingStartsAtHomeEvenWithStaleOnboardingState() {
        for (saved in listOf(null, emptyList(), listOf("onboarding"))) {
            val stack = NativeRouteStack(false, saved)
            assertEquals("home", stack.current)
            assertFalse(stack.navigate("onboarding"))
            assertFalse(stack.back())
        }
    }

    @Test fun libraryClosesWhenOpeningSettingsOrIncidents() {
        for (destination in listOf("settings", "incidents")) {
            val routes = NativeRouteStack(false, null)
            assertTrue(routes.navigate("library"))
            assertTrue(routes.navigate(destination))
            assertEquals(listOf("home", destination), routes.snapshot())
            assertTrue(routes.back())
            assertEquals("home", routes.current)
        }
    }

    @Test fun aboutReturnsToItsCallerAfterRecreation() {
        for (caller in listOf("home", "settings", "incidents", "library")) {
            val routes = NativeRouteStack(false, null)
            routes.navigate(caller)
            assertTrue(routes.navigate("about"))
            val saved = routes.snapshot()
            val restored = NativeRouteStack(false, saved)
            saved.clear()
            assertEquals("about", routes.current)
            assertTrue(restored.back())
            assertEquals(caller, restored.current)
        }
    }

    @Test fun restorationPreservesOpenLayersUntilSavedRecordingResetsThem() {
        for (history in listOf(
            listOf("home"),
            listOf("home", "library", "settings", "incidents", "about"),
            listOf("home", "settings", "library"),
        )) {
            val routes = NativeRouteStack(false, history)
            assertEquals(history, routes.snapshot())
            assertTrue(routes.openSavedRecordingLibrary())
            assertEquals(listOf("home", "library"), routes.snapshot())
            assertFalse(routes.openSavedRecordingLibrary())
            assertTrue(routes.back())
            assertEquals("home", routes.current)
            assertFalse(routes.back())
        }
    }

    @Test fun librarySwitchPrunesEveryLibraryLayerWithoutRepushingCaller() {
        for (target in listOf("settings", "incidents")) {
            val saved = listOf("home", "library", "about", target, "library")
            val routes = NativeRouteStack(false, saved)
            val other = NativeRouteStack(false, saved)
            assertTrue(routes.navigate(target))
            assertEquals(listOf("home", "about", target), routes.snapshot())
            assertEquals(saved, other.snapshot())
        }
    }

    @Test fun restoredDuplicatesCollapseAcrossObsoleteLayersAndStackCanGrow() {
        val routes = NativeRouteStack(false, listOf("home", "about", "removed", "about"))
        val expected = arrayListOf("home", "about")
        repeat(32) {
            val target = if (it % 2 == 0) "home" else "about"
            assertTrue(routes.navigate(target))
            expected.add(target)
        }
        assertEquals(expected, routes.snapshot())
        repeat(expected.size - 1) { assertTrue(routes.back()) }
        assertFalse(routes.back())
    }
}
