package app.smallthingz.reverb

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LegacyPreferenceReadTest {
    @Test
    fun namedNullCaptureAuthorityIsCorruptionRatherThanFirstInstall() {
        for (key in listOf(PrefKey.AUDIO_MEMORY_ENABLED, PrefKey.CAPTURE_BUFFER_SLOT)) {
            assertThrows(IllegalStateException::class.java) {
                decodeDurableCaptureIntentPreferences(mapOf(key.name to null))
            }
        }
        assertEquals(
            DurableCaptureIntentPreferences(false, null),
            decodeDurableCaptureIntentPreferences(emptyMap<String, Any?>()),
        )
    }

    @Test
    fun legacySettingsReadCannotOverwriteConcurrentSave() {
        val values = mutableMapOf<String, Any>(PrefKey.CHANNEL_MODE.name to "stereo")
        val prefs = preferences(values) {
            values[PrefKey.CHANNEL_MODE.name] = ChannelMode.MONO.storageCode.toInt()
        }

        assertEquals(
            ChannelMode.STEREO,
            readByteBackedPreference(
                prefs, PrefKey.CHANNEL_MODE, ChannelMode.MONO,
                ChannelMode::fromStorageCode, ChannelMode::fromLegacyPrefValue,
            ),
        )
        assertEquals(ChannelMode.MONO.storageCode.toInt(), values[PrefKey.CHANNEL_MODE.name])
    }

    @Test
    fun legacyTileReadCannotOverwriteConcurrentCaptureHandoff() {
        val values = mutableMapOf<String, Any>(PrefKey.CAPTURE_BUFFER_SLOT.name to "ONE_SHOT")
        val prefs = preferences(values) {
            values[PrefKey.CAPTURE_BUFFER_SLOT.name] = ReverbService.BufferSlot.LOOPING.storageCode.toInt()
        }

        assertEquals(ReverbService.BufferSlot.ONE_SHOT, readCaptureBufferSlotPreference(prefs))
        assertEquals(
            ReverbService.BufferSlot.LOOPING.storageCode.toInt(),
            values[PrefKey.CAPTURE_BUFFER_SLOT.name],
        )
    }

    @Test
    fun canonicalSettingsRemainReadableWithoutAnEditor() {
        val prefs = preferences(mutableMapOf(PrefKey.CHANNEL_MODE.name to 2))
        assertEquals(
            ChannelMode.STEREO,
            readByteBackedPreference(
                prefs, PrefKey.CHANNEL_MODE, ChannelMode.MONO,
                ChannelMode::fromStorageCode, ChannelMode::fromLegacyPrefValue,
            ),
        )
    }

    @Test
    fun eachChoiceOwnsItsCanonicalCodesAndOnlyItsExactDeployedLegacyTokens() {
        fun <T : Any> verify(key: PrefKey, reader: RecorderChoice<T>, fallback: T,
            vararg rows: Triple<String, Int, T>) {
            fun sample(raw: Any): T = reader.read(preferences(mutableMapOf(key.name to raw)))
            for ((legacy, code, expected) in rows) {
                assertEquals(expected, sample(code))
                assertEquals(expected, sample(legacy))
                assertEquals(fallback, sample(legacy.uppercase()))
                assertEquals(fallback, sample(" $legacy"))
                assertEquals(fallback, sample(legacy + "\u0000"))
            }
            assertEquals(fallback, reader.read(preferences(mutableMapOf<String, Any>())))
            for (bad in listOf(true, 2L, Int.MIN_VALUE, Int.MAX_VALUE, -1, "", "\ud800", "z".repeat(4096))) {
                assertEquals(fallback, sample(bad))
            }
        }
        verify(PrefKey.OUTPUT_FORMAT, ExportFormat, ExportFormat.WAV,
            Triple("wav", 1, ExportFormat.WAV), Triple("flac", 2, ExportFormat.FLAC))
        verify(PrefKey.OUTPUT_CODEC, ExportCodec, ExportCodec.PCM_16, Triple("pcm_16", 1, ExportCodec.PCM_16))
        verify(PrefKey.PCM_SAMPLE_FORMAT, PcmSampleFormat, PcmSampleFormat.PCM_16,
            Triple("pcm_8", 1, PcmSampleFormat.PCM_8), Triple("pcm_16", 2, PcmSampleFormat.PCM_16),
            Triple("pcm_float", 3, PcmSampleFormat.PCM_FLOAT))
        verify(PrefKey.INPUT_ROUTE, InputRouteMode, InputRouteMode.AUTO,
            Triple("auto", 0, InputRouteMode.AUTO), Triple("builtin_mic", 1, InputRouteMode.BUILTIN_MIC))
        verify(PrefKey.CHANNEL_MODE, ChannelMode, ChannelMode.MONO,
            Triple("mono", 1, ChannelMode.MONO), Triple("stereo", 2, ChannelMode.STEREO))
        verify(PrefKey.THEME_MODE, AppThemeMode, AppThemeMode.SYSTEM,
            Triple("system", 0, AppThemeMode.SYSTEM), Triple("light", 1, AppThemeMode.LIGHT),
            Triple("dark", 2, AppThemeMode.DARK))
    }

    @Test
    fun legacyReadRemainsNonMutatingAcrossActualDomainBoundary() {
        val map = mutableMapOf<String, Any>(PrefKey.INPUT_ROUTE.name to "builtin_mic")
        val prefs = preferences(map) { map[PrefKey.INPUT_ROUTE.name] = 0 }
        assertEquals(InputRouteMode.BUILTIN_MIC, InputRouteMode.read(prefs))
        assertEquals(0, map[PrefKey.INPUT_ROUTE.name])
        assertEquals(InputRouteMode.AUTO, InputRouteMode.read(prefs))
    }

    private fun preferences(
        values: MutableMap<String, out Any>,
        afterLegacySample: () -> Unit = {},
    ): SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getInt" -> (values[args!![0]] ?: args[1]) as Int
            "getString" -> ((values[args!![0]] ?: args[1]) as String?).also {
                afterLegacySample()
            }
            "edit" -> error("A preference read must never acquire a writer")
            else -> error("Unexpected preference operation: ${method.name}")
        }
    } as SharedPreferences
}
