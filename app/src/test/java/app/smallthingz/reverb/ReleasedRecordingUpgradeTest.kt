package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.os.Environment
import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReleasedRecordingUpgradeTest {
    // v0.1.0 (versionCode 1), dc65d5cac5a57fcedab5a43a666f7c0ae5d0fb0d:
    // RecordingDatabase.createSchema, RecordingFiles, ReverbConfig, PrefKey and RecorderPreferences.
    // Keep the legacy names, types and paths independent of current writers.
    @Test
    fun releasedV2CatalogAndStringPreferencesSurviveUpgradeAndReopen() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        // An earlier test may have left the singleton bound to another sandbox.
        RecordingDatabase.resetAfterCorruption()
        val prefs = app.getSharedPreferences(app.packageName, Context.MODE_PRIVATE)
        assertTrue(prefs.edit()
            .putString("CHANNEL_MODE", "stereo")
            .putString("PCM_SAMPLE_FORMAT", "pcm_float")
            .putString("OUTPUT_FORMAT", "wav")
            .putString("THEME_MODE", "dark")
            .putInt("SAMPLE_RATE", 96_000)
            .putBoolean("ONBOARDING_SHOWN", true)
            .commit())
        val before = prefs.all.toMap()

        val base = app.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: File(app.filesDir, "recordings")
        val directory = File(base, "Reverb")
        assertTrue(directory.mkdirs() || directory.isDirectory)
        val file = File(directory, "legacy.wav")
        assertTrue(file.createNewFile())
        // Fixed 8 kHz, 16-bit mono WAV header followed by 40 ms of synthetic PCM.
        val wave = Base64.getDecoder().decode("UklGRqQCAABXQVZFZm10IBAAAAABAAEAQB8AAIA+AAACABAAZGF0YYACAAA=") +
            ByteArray(640) { it.toByte() }
        file.writeBytes(wave)
        val name = "reverb-recordings.db"
        val path = app.getDatabasePath(name)
        assertFalse(path.exists())
        app.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS recordings (
                    id TEXT PRIMARY KEY NOT NULL,
                    displayName TEXT NOT NULL,
                    mimeType TEXT NOT NULL,
                    startedAtMillis INTEGER NOT NULL,
                    durationMillis INTEGER NOT NULL,
                    sizeBytes INTEGER NOT NULL,
                    codecSummary TEXT NOT NULL,
                    storageType TEXT NOT NULL,
                    directoryId TEXT NOT NULL,
                    createdAtMillis INTEGER NOT NULL,
                    lastSeenAtMillis INTEGER NOT NULL,
                    missingSinceMillis INTEGER
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX IF NOT EXISTS recordings_started_created_idx ON " +
                "recordings (startedAtMillis DESC, createdAtMillis DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS recordings_directory_started_created_idx ON " +
                "recordings (directoryId, startedAtMillis DESC, createdAtMillis DESC)")
            db.execSQL("INSERT INTO recordings VALUES (?, ?, 'audio/wav', 1000, 40, ?, 'PCM', 'FILE', ?, 1100, 1200, NULL)",
                arrayOf(file.absolutePath, file.name, file.length(), directory.absolutePath))
            db.version = 2
        }

        val expected = RecordingEntity(file.absolutePath, file.name, "audio/wav", 1000, 40, wave.size.toLong(),
            "PCM", RecordingStorageType.FILE, directory.absolutePath, createdAtMillis = 1100, lastSeenAtMillis = 1200)
        repeat(2) {
            val helper = RecordingDatabase.getInstance(app)
            try {
                val db = helper.readableDatabase
                assertEquals(path.canonicalFile, File(checkNotNull(db.path)).canonicalFile)
                assertEquals(RecordingDatabase.DATABASE_VERSION, db.version)
                // The reader also accepts legacy names alone. Check the physical backfill too.
                db.rawQuery("SELECT storageTypeCode FROM recordings", null).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(1, rows.getInt(0))
                }
                assertEquals(listOf(expected), helper.recordingDao().listAll())
                assertArrayEquals(wave, file.readBytes())
                file.inputStream().channel.use { assertEquals(320L, readWavPcmLayout(it).frameCount) }
                assertEquals(ChannelMode.STEREO, getConfiguredChannelMode(app))
                assertEquals(PcmSampleFormat.PCM_FLOAT, getConfiguredPcmSampleFormat(app))
                assertEquals(ExportFormat.WAV, getConfiguredOutputFormat(app))
                assertEquals(AppThemeMode.DARK, getConfiguredThemeMode(app))
                assertEquals(96_000, getConfiguredSampleRate(app))
                assertFalse(isOnboardingPending(app))
                assertEquals(before, getRecorderPreferences(app).all)
            } finally {
                // Close and release the singleton only. Never delete or recreate the database.
                RecordingDatabase.resetAfterCorruption()
            }
        }
    }
}
