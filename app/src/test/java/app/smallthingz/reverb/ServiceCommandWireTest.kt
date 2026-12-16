package app.smallthingz.reverb

import app.smallthingz.reverb.ServiceWire.Start
import app.smallthingz.reverb.ServiceWire.Work
import app.smallthingz.reverb.ServiceWire.Expiry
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

    @Test fun boundedUtf16RoutingPreservesRealDispatchAndDebugClassification() {
        val prefix = "app.smallthingz.reverb."
        fun assertRoute(action: String?, debug: Boolean, route: Int, first: Start) {
            assertEquals(route, ServiceWire.start(action, debug))
            val trace = mutableListOf<Start>()
            ServiceWire.dispatch(action, debug) { code -> trace.add(Start.entries[code]); true }
            assertEquals(first, trace.first())
        }
        val routes = listOf(
            Triple("QUICK_SAVE", ServiceWire.QUICK_SAVE, Start.SAVE),
            Triple("RECOMPRESS", ServiceWire.RECOMPRESS, Start.RECOMPRESS),
            Triple("UI_CAPTURE_KEEPALIVE", ServiceWire.UI, Start.REMEMBER_ID),
            Triple("APPLY_SETTINGS", ServiceWire.APPLY_SETTINGS, Start.APPLY),
            Triple("SETTINGS_RUNTIME_KEEPALIVE", ServiceWire.SETTINGS, Start.SETTINGS_ACTIVE),
            Triple("EXPORT_KEEPALIVE", ServiceWire.EXPORT, Start.FOREGROUND_EXPORT),
            Triple("BUFFER_CLEAR_KEEPALIVE", ServiceWire.CLEAR, Start.CLEAR_ACTIVE),
            Triple("RETENTION_MAINTENANCE_KEEPALIVE", ServiceWire.RETENTION, Start.RETENTION_ACTIVE),
            Triple("QUICK_TILE_COMMAND", ServiceWire.TILE, Start.REMEMBER_ID),
        )
        for (debug in listOf(false, true)) {
            assertRoute(null, debug, ServiceWire.CAPTURE, Start.REMEMBER_ID)
            for ((name, route, first) in routes) {
                val action = prefix + name
                assertRoute(action, debug, route, first)
                for (cut in action.indices) {
                    assertRoute(action.take(cut), debug, ServiceWire.CAPTURE, Start.REMEMBER_ID)
                    val nonAsciiAlias = (action[cut].code + 256).toChar()
                    assertRoute(action.replaceRange(cut, cut + 1, nonAsciiAlias.toString()),
                        debug, ServiceWire.CAPTURE, Start.REMEMBER_ID)
                }
                assertRoute(action + "x".repeat(4096), debug, ServiceWire.CAPTURE, Start.REMEMBER_ID)
            }
            val enable = prefix + "debug.ENABLE_LISTENING"
            assertRoute(enable, debug, if (debug) ServiceWire.DEBUG_ENABLE else ServiceWire.CAPTURE,
                if (debug) Start.DEBUG_ENABLED else Start.REMEMBER_ID)
            for (len in listOf(0, 1, 33, 34, 35, 36, 64, 4096)) {
                val action = prefix + "debug." + "\uD800".repeat(len)
                assertRoute(action, debug, if (debug) ServiceWire.DEBUG_STOPPED else ServiceWire.CAPTURE,
                    if (debug) Start.DEBUG else Start.REMEMBER_ID)
            }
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

    @Test fun rejectedPromotionAndPostHaveDifferentRollbackOwners() {
        for (rejection in listOf(Start.ADMIT_MIC, Start.PROMOTE_MIC, Start.POST_MIC, null)) {
            val trace = mutableListOf<Start>()
            val sticky = ServiceWire.dispatch(null, false) {
                val op = Start.entries[it]
                trace.add(op)
                op != rejection
            }
            val expected = mutableListOf(Start.REMEMBER_ID, Start.ADMIT_MIC)
            if (rejection != Start.ADMIT_MIC) expected.add(Start.PROMOTE_MIC)
            if (rejection == null || rejection == Start.POST_MIC) expected.add(Start.POST_MIC)
            if (rejection != Start.PROMOTE_MIC) expected.add(if (rejection == null) Start.DEBUG else Start.SETTLE)
            assertEquals(expected, trace)
            assertEquals(rejection == null, sticky)
        }
    }

    @Test fun nestedSettlementPrecedesTheStickySample() {
        val trace = mutableListOf<Any>()
        assertTrue(ServiceWire.dispatch(ReverbService.ACTION_EXPORT_KEEPALIVE, false) {
            val op = Start.entries[it]
            trace.add(op)
            if (op == Start.SETTLE) ServiceWire.work(ServiceWire.SETTLE) { work ->
                trace.add(Work.entries[work])
                Work.entries[work] == Work.DRAIN
            }
            op == Start.STICKY
        })
        assertEquals(listOf(Start.FOREGROUND_EXPORT, Start.EXPORT_ACTIVE, Start.SETTLE,
            Work.DESTROYING, Work.COMMAND, Work.DRAIN, Start.STICKY), trace)
    }

    @Test fun exportDisappearingDuringRecheckCannotStopAReplacement() {
        val trace = mutableListOf<Work>()
        var first = true
        ServiceWire.work(ServiceWire.SETTLE) {
            val op = Work.entries[it]
            trace.add(op)
            op == Work.EXPORT && first.also { first = false }
        }
        assertEquals(listOf(Work.DESTROYING, Work.COMMAND, Work.DRAIN, Work.PENDING,
            Work.CAPTURE, Work.EXPORT, Work.DESTROYING, Work.EXPORT), trace)
    }

    @Test fun failedColdStartCannotRefreshOrSwallowThePlatformException() {
        val denial = SecurityException()
        val trace = mutableListOf<Work>()
        val caught = assertThrows(SecurityException::class.java) {
            ServiceWire.work(ServiceWire.BEGIN_CLEAR) {
                val op = Work.entries[it]
                trace.add(op)
                if (op == Work.START_CLEAR) throw denial
                true
            }
        }
        assertSame(denial, caught)
        assertEquals(listOf(Work.COLD, Work.START_CLEAR), trace)
    }

    @Test fun timeoutRetiresWorkBeforeDrainAndStopsOnTheFirstThrownEffect() {
        val expected = Expiry.entries.toList()
        for (cut in expected) {
            val failure = IllegalStateException()
            val trace = mutableListOf<Expiry>()
            val caught = assertThrows(IllegalStateException::class.java) {
                ServiceWire.expire(ServiceWire.CANCEL_SYNC) {
                    val op = Expiry.entries[it]
                    trace.add(op)
                    if (op == cut) throw failure
                    op != Expiry.UI
                }
            }
            assertSame(failure, caught)
            assertEquals(expected.take(cut.ordinal + 1), trace)
        }
    }
}
