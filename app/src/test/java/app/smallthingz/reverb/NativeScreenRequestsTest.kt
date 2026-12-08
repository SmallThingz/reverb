package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenRequests
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import app.smallthingz.nativecomponents.reverb.NativeScreenRequests.Kind
import org.junit.Assert.*
import org.junit.Test

class NativeScreenRequestsTest {
    @Test fun recreationDeliversOverlappingCodesToTheirCallersOnce() {
        val routes = NativeRouteStack(false, listOf("home", "settings"))
        val before = NativeScreenRequests(routes)
        val picker = before.begin(before.caller("settings"), Kind.PICKER, 7)
        routes.navigate("library")
        val permission = before.begin(before.caller("library"), Kind.PERMISSION, 7)
        val second = before.begin(before.caller("library"), Kind.PERMISSION, 7)
        routes.navigate("about")
        val after = NativeScreenRequests(NativeRouteStack(false, routes.snapshot()), before.snapshot())
        assertFalse(after.deliver(picker.key, Kind.PERMISSION) { _, _ -> fail() })
        val received = mutableListOf<Pair<String, Int>>()
        for (req in listOf(second, picker, permission)) {
            assertTrue(after.deliver(req.key, req.kind) { route, code -> received += route to code })
            assertFalse(after.deliver(req.key, req.kind) { _, _ -> fail() })
        }
        assertEquals(listOf("library" to 7, "settings" to 7, "library" to 7), received)
        assertTrue(after.snapshot().isEmpty())
    }

    @Test fun removedCallerCannotLaunchOrReceiveAfterRouteReentry() {
        val routes = NativeRouteStack(false, listOf("home", "settings"))
        val requests = NativeScreenRequests(routes)
        val caller = requests.caller("settings")
        val old = requests.begin(caller, Kind.PICKER, 1)
        routes.back()
        assertEquals(listOf(old.key), requests.retireRemoved())
        routes.navigate("settings")
        assertThrows(IllegalStateException::class.java) { requests.begin(caller, Kind.PICKER, 1) }
        val fresh = requests.begin(requests.caller("settings"), Kind.PICKER, 1)
        assertFalse(requests.deliver(old.key, Kind.PICKER) { _, _ -> fail() })
        requests.cancel(fresh.key)
        assertTrue(requests.registrations().isEmpty())
    }

    @Test fun libraryExitExpiresItsRequestEvenAfterLibraryReopens() {
        for (destination in listOf("settings", "incidents")) {
            val routes = NativeRouteStack(false, listOf("home", "library"))
            val requests = NativeScreenRequests(routes)
            val pending = requests.begin(requests.caller("library"), Kind.PERMISSION, 7)
            routes.navigate(destination)
            assertEquals(listOf(pending.key), requests.retireRemoved())
            routes.openSavedRecordingLibrary()
            assertFalse(requests.deliver(pending.key, pending.kind) { _, _ -> fail() })
        }
    }

    @Test fun savedRecordingExpiresAllRemovedScreenRequestsAfterRecreation() {
        val history = listOf("home", "library", "settings", "incidents", "about")
        val before = NativeScreenRequests(NativeRouteStack(false, history))
        val launches = history.associateWith { before.begin(before.caller(it), Kind.PICKER, 1) }
        val routes = NativeRouteStack(false, history)
        val requests = NativeScreenRequests(routes, before.snapshot())
        assertTrue(routes.openSavedRecordingLibrary())
        val expired = listOf("settings", "incidents", "about")
        assertEquals(expired.map { launches.getValue(it).key }.toSet(), requests.retireRemoved().toSet())
        for (route in expired) {
            assertFalse(requests.deliver(launches.getValue(route).key, Kind.PICKER) { _, _ -> fail() })
        }
        for (route in listOf("home", "library")) {
            assertTrue(requests.deliver(launches.getValue(route).key, Kind.PICKER) { target, _ ->
                assertEquals(route, target)
            })
        }
    }

    @Test fun restoreHonorsOnboardingGateAndRejectsMalformedKeys() {
        val routes = NativeRouteStack(false, listOf("home", "library"))
        val requests = NativeScreenRequests(routes)
        requests.begin(requests.caller("library"), Kind.PICKER, 4)
        val stale = requests.snapshot()
        assertTrue(NativeScreenRequests(NativeRouteStack(true, routes.snapshot()), stale).registrations().isEmpty())
        assertTrue(NativeScreenRequests(routes, listOf("old", "native-request-v1/library/PICKER/4/no")).snapshot().isEmpty())
    }
}
