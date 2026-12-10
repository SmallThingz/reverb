package app.smallthingz.reverb.nativeui

import android.app.Application
import android.content.Intent
import app.smallthingz.reverb.LibraryScreenFixture
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** The protected system broadcast is delivered by Robolectric. Physical placement runs in androidTest. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryRecyclerPlacementTest {
    @Test fun timeZoneChangeInvalidatesDayGroupsWhileAttachedAndAfterMissedBroadcast() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            LibraryScreenFixture().use { f ->
                // Same UTC day, opposite sides of midnight in Los Angeles.
                f.catalog = listOf(f.a.copy(startedAtMillis = 1_704_103_200_000L),
                    f.b.copy(startedAtMillis = 1_704_069_000_000L))
                fun headings() = f.page().items.filter { it.kind == "heading" }.map { it.label }
                f.start()
                val utc = headings().single()
                val scans = f.scans
                val invalidations = f.invalidations
                fun broadcast() {
                    f.owner.get().sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
                    f.idle()
                }
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                broadcast()
                val pacific = headings()
                assertEquals(2, pacific.distinct().size)
                assertEquals(scans, f.scans)
                assertEquals(invalidations + 1, f.invalidations)
                f.screen.stop()
                val stopped = f.invalidations
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
                broadcast()
                assertEquals(stopped, f.invalidations)
                assertEquals(pacific, headings())
                f.start()
                assertEquals(listOf(utc), headings())
            }
        } finally { TimeZone.setDefault(original) }
    }
}
