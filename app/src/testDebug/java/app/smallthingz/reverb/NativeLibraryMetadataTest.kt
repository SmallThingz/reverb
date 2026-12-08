package app.smallthingz.reverb

import android.content.Context
import android.content.res.Configuration
import android.text.BidiFormatter
import android.view.View
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NativeLibraryMetadataTest {
    @Test fun arabicRowKeepsTimestampDurationAndSizeInSeparateBidiRuns() {
        val app: Context = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag("ar")) }
        val context = app.createConfigurationContext(config)
        assertEquals(View.LAYOUT_DIRECTION_RTL, context.resources.configuration.layoutDirection)
        val row = RecordingEntity("internal-id", "جلسة.wav", "audio/wav", 1_700_000_000_000L,
            62_000L, 3L * 1024 * 1024, "PCM", RecordingStorageType.FILE, "/library")
        val fields = nativeLibraryRowMetadata(context, row).split(" • ")
        val bidi = BidiFormatter.getInstance(true)
        assertEquals(listOf(formatRecordingStartTimestamp(context, row.startedAtMillis),
            context.getString(R.string.duration_minutes_seconds, 1L, 2L), formatShortFileSize(row.sizeBytes))
            .map { bidi.unicodeWrap(it) }, fields)
        assertTrue(fields.last() != formatShortFileSize(row.sizeBytes))
    }

    @Test fun rtlMetadataResetsMixedFieldsIndependentlyAroundLiteralBullets() {
        val config = Configuration(RuntimeEnvironment.getApplication().resources.configuration).apply {
            setLocale(Locale.forLanguageTag("he"))
        }
        val rtl = config.layoutDirection == View.LAYOUT_DIRECTION_RTL
        assertTrue(rtl)
        // LTR-first with RTL exit: directional embedding + resets. RTL-first with LTR
        // exit: trailing reset only. The last, all-RTL field needs neither.
        val actual = app.smallthingz.nativecomponents.reverb.composeLibraryRowMetadata(
            rtl, "May אב", "דקה min", "בתים")
        assertEquals("\u200f\u202aMay אב\u202c\u200f \u2022 דקה min\u200f \u2022 בתים", actual)
    }
}
