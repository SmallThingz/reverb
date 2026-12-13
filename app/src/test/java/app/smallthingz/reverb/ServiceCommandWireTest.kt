package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class ServiceCommandWireTest {
    @Test fun eachStartedActionKeepsItsOwnRouteAndNoExtraSuffixIsAccepted() {
        val routes = mapOf(
            ReverbService.ACTION_QUICK_SAVE to ServiceWire.QUICK_SAVE,
            ReverbService.ACTION_RECOMPRESS to ServiceWire.RECOMPRESS,
            "app.smallthingz.reverb.UI_CAPTURE_KEEPALIVE" to ServiceWire.UI,
            ReverbService.ACTION_APPLY_SETTINGS to ServiceWire.APPLY_SETTINGS,
            ReverbService.ACTION_SETTINGS_RUNTIME_KEEPALIVE to ServiceWire.SETTINGS,
            ReverbService.ACTION_EXPORT_KEEPALIVE to ServiceWire.EXPORT,
            ReverbService.ACTION_BUFFER_CLEAR_KEEPALIVE to ServiceWire.CLEAR,
            ReverbService.ACTION_RETENTION_MAINTENANCE_KEEPALIVE to ServiceWire.RETENTION,
            ReverbService.ACTION_QUICK_TILE_COMMAND to ServiceWire.TILE,
        )
        for (debug in listOf(false, true)) {
            assertEquals(ServiceWire.CAPTURE, ServiceWire.start(null, debug))
            assertEquals(ServiceWire.CAPTURE, ServiceWire.start("", debug))
            for ((action, route) in routes) {
                assertEquals(route, ServiceWire.start(action, debug))
                for (other in listOf(action + "\u0000", action + "x", action.dropLast(1), "š" + action.drop(1))) {
                    assertEquals(ServiceWire.CAPTURE, ServiceWire.start(other, debug))
                }
            }
        }
    }

    @Test fun onlyDebugBuildsMayRunQaCommandsWithoutListening() {
        val enable = ReverbService.ACTION_DEBUG_ENABLE_LISTENING
        assertEquals(ServiceWire.DEBUG_ENABLE, ServiceWire.start(enable, true))
        assertEquals(ServiceWire.CAPTURE, ServiceWire.start(enable, false))
        assertFalse(debugCommandRunsWithoutListening(enable, true))
        for (action in listOf(ReverbService.ACTION_DEBUG_CLEAR_BUFFER, ReverbService.ACTION_DEBUG_DISABLE_LISTENING,
            enable + "X", ReverbService.DEBUG_ACTION_PREFIX, ReverbService.DEBUG_ACTION_PREFIX + "🙂".repeat(10_000))) {
            assertTrue(debugCommandRunsWithoutListening(action, true))
            assertFalse(debugCommandRunsWithoutListening(action, false))
            assertEquals(ServiceWire.CAPTURE, ServiceWire.start(action, false))
        }
    }

    @Test fun timeoutSeparatesDurableCaptureEpochAndDataSyncCancellation() {
        for (listening in listOf(false, true)) for (enabled in listOf(false, true)) for (sync in listOf(false, true)) {
            val plan = ServiceWire.timeout(listening, enabled, sync)
            assertEquals(listening && enabled, plan and ServiceWire.PAUSE_CAPTURE != 0)
            assertEquals(sync, plan and ServiceWire.CANCEL_SYNC != 0)
        }
    }

    @Test fun noDuplicateAlertsOrHealthyMicFromRetiredPolicy() {
        for (previous in 0..3) for (supported in listOf(false, true)) for (current in listOf(false, true)) {
            for (silenced in -1..1) {
                val expected = when {
                    !supported -> ServiceWire.RECORDING
                    !current || silenced < 0 -> 3
                    silenced > 0 -> ServiceWire.SILENCED
                    else -> ServiceWire.RECORDING
                }
                assertEquals(if (expected == previous) 0 else expected,
                    ServiceWire.status(previous, supported, current, silenced))
            }
        }
    }
}
