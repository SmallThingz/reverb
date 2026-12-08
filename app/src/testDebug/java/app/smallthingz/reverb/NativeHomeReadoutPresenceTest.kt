package app.smallthingz.reverb

import android.app.Application
import app.smallthingz.reverb.ReverbService.BufferSlot.LOOPING
import app.smallthingz.reverb.ReverbService.BufferSlot.ONE_SHOT
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeReadoutPresenceTest : HomeRecorderFixture() {
    @Test fun unchangedMetricsFollowDisplayedStateAndRetireUntilReplacementIsHydrated() {
        val primary = "home.primary" to formatShortTimer(13f)
        val secondary = "home.secondary" to formatShortFileSize(12345L)
        fun expect(resting: HomeRestingBlob?, vararg rows: Pair<String, String>, icon: Boolean = false) {
            val page = screen.page()
            val items = page.items
            val capture = items.single { it.kind == "blob" }
            assertEquals("home.capture.one", capture.id)
            assertEquals(resting, page.homeRestingBlob)
            assertEquals(icon, page.homeFilledReadoutIcon)
            assertEquals(resting == null, capture.checked)
            when (resting) {
                HomeRestingBlob.FILLED -> {
                    assertEquals(false, capture.enabled)
                    assertEquals(true, page.homeRestingBlob?.visuallyEnabled)
                }
                HomeRestingBlob.DISABLED -> {
                    assertEquals(true, capture.enabled) // Actionable even though visually disabled.
                    assertEquals(false, page.homeRestingBlob?.visuallyEnabled)
                }
                else -> Unit
            }
            assertEquals(rows.toList(), items.filter { it.id == primary.first || it.id == secondary.first }
                .map { it.id to it.label })
        }
        fun ReverbService.StateCallback.report(active: Boolean = false, full: Boolean = false,
                                               mode: RetentionMode? = RetentionMode.TIME,
                                               slot: ReverbService.BufferSlot = ONE_SHOT, exporting: Boolean = false,
                                               enabled: Boolean = true) {
            state(1L, active, slot, 13f, 12345L, 27f, 67890L, enabled, full, true, mode, exporting)
        }

        screen.restoreState(android.os.Bundle().apply { putByte("buffer", ONE_SHOT.storageCode) })
        val first = recorder()
        connect(first)
        val reads = Shadow.extract<HomeClearServiceShadow>(first).reads
        expect(HomeRestingBlob.UNKNOWN)
        // First hydration keeps the restored selection even though the other buffer records.
        reads.single().report(active = true, full = true, slot = LOOPING)
        expect(HomeRestingBlob.FILLED, primary, secondary)
        poll()
        reads.last().report()
        expect(HomeRestingBlob.ENABLED, primary)
        poll()
        reads.last().report(active = true)
        expect(null, primary, secondary)
        poll()
        reads.last().report()
        expect(HomeRestingBlob.ENABLED, primary)
        poll()
        reads.last().report(full = true)
        expect(HomeRestingBlob.FILLED, primary, secondary, icon = true)
        poll()
        reads.last().report(full = true, exporting = true)
        expect(HomeRestingBlob.FILLED, primary, secondary)
        assertNoncancellableSaving(screen.page())

        poll()
        reads.last().report(full = true, enabled = false)
        expect(HomeRestingBlob.DISABLED, "home.primary" to activity.getString(R.string.buffer_disabled))

        screen.stop()
        val replacement = recorder()
        connect(replacement)
        expect(HomeRestingBlob.UNKNOWN)
        val next = Shadow.extract<HomeClearServiceShadow>(replacement).reads
        next.single().report(mode = null)
        expect(HomeRestingBlob.DISABLED, "home.primary" to activity.getString(R.string.buffer_disabled))
        poll()
        next.last().report(active = true)
        expect(null, primary, secondary)
    }
}
