package app.smallthingz.reverb

import android.os.Bundle

/** Onboarding edits stay in a restorable draft until the existing atomic Finish transaction. */
internal class NativeOnboardingDraft private constructor(
    var oneShotEnabled: Boolean,
    var loopingEnabled: Boolean,
    originalAudio: OnboardingAudioSelection,
    var outputCompression: Boolean,
    var skipSilence: Boolean,
    var compressionLevel: Int,
    var silenceConfig: SilenceGateConfig,
    var silenceHistogram: String?,
) {
    var originalAudio: OnboardingAudioSelection = originalAudio
        private set
    val displayedSilence: SilenceGateConfig
        get() = silenceConfig.let { if (it.enabled == skipSilence) it else it.copy(enabled = skipSilence) }
    val selectedAudio: OnboardingAudioSelection
        get() = OnboardingAudioSelection(outputCompression, skipSilence, compressionLevel, displayedSilence, silenceHistogram)

    /** Native plan says which payloads follow fresh settings and whether capture input changed. */
    fun refreshUntouchedAudio(fresh: OnboardingAudioSelection, inputChanged: Boolean = false): Boolean {
        val original = originalAudio
        val curve = fresh.silenceConfig ?: SilenceGateConfig()
        val level = fresh.flacCompression ?: DEFAULT_FLAC_COMPRESSION
        val facts = flag(outputCompression, 1) or flag(original.outputCompressionEnabled, 2) or
            flag(fresh.outputCompressionEnabled, 4) or flag(skipSilence, 8) or
            flag(original.skipSilenceEnabled, 16) or flag(fresh.skipSilenceEnabled, 32) or
            flag(original.flacCompression != null, 64) or flag(silenceConfig.points == original.silenceConfig?.points, 128) or
            flag(silenceHistogram == original.silenceHistogram, 256) or
            flag(silenceConfig.points == curve.points && silenceConfig.clearanceDb.toBits() == curve.clearanceDb.toBits(), 512) or
            flag(silenceHistogram == fresh.silenceHistogram, 1024) or flag(inputChanged, 2048)
        val plan = LibraryRouter.firstRunDraft(1, compressionLevel, original.flacCompression ?: 0, level, facts).toInt()
        if (plan and 1 != 0) outputCompression = fresh.outputCompressionEnabled
        if (plan and 2 != 0) skipSilence = fresh.skipSilenceEnabled
        if (plan and 4 != 0) compressionLevel = level
        if (plan and 8 != 0) silenceConfig = curve
        if (plan and 16 != 0) silenceHistogram = fresh.silenceHistogram
        originalAudio = fresh.copy(
            outputCompressionEnabled = if (plan and 1 != 0) fresh.outputCompressionEnabled else original.outputCompressionEnabled,
            skipSilenceEnabled = if (plan and 2 != 0) fresh.skipSilenceEnabled else original.skipSilenceEnabled,
            flacCompression = if (plan and 4 != 0) fresh.flacCompression else original.flacCompression,
            silenceConfig = if (plan and 8 != 0) fresh.silenceConfig else original.silenceConfig,
            silenceHistogram = if (plan and 16 != 0) fresh.silenceHistogram else original.silenceHistogram,
        )
        return plan and 32 != 0
    }

    fun save(): Bundle = Bundle().apply {
        putBoolean(ONE_SHOT, oneShotEnabled)
        putBoolean(LOOPING, loopingEnabled)
        putBoolean(ORIGINAL_COMPRESSION, originalAudio.outputCompressionEnabled)
        putBoolean(ORIGINAL_SILENCE, originalAudio.skipSilenceEnabled)
        putBoolean(COMPRESSION, outputCompression)
        putBoolean(SILENCE, skipSilence)
        putInt(AUDIO_EDITOR_VERSION, 1)
        putInt(ORIGINAL_LEVEL, originalAudio.flacCompression ?: DEFAULT_FLAC_COMPRESSION)
        putString(ORIGINAL_CURVE, encodeSilenceGate(originalAudio.silenceConfig ?: SilenceGateConfig()))
        putString(ORIGINAL_HISTOGRAM, originalAudio.silenceHistogram)
        putInt(LEVEL, compressionLevel)
        putString(CURVE, encodeSilenceGate(silenceConfig))
        putString(HISTOGRAM, silenceHistogram)
    }

    companion object {
        private const val ONE_SHOT = "one_shot"
        private const val LOOPING = "looping"
        private const val ORIGINAL_COMPRESSION = "original_compression"
        private const val ORIGINAL_SILENCE = "original_silence"
        private const val COMPRESSION = "compression"
        private const val SILENCE = "silence"
        private const val AUDIO_EDITOR_VERSION = "audio_editor_version"
        private const val ORIGINAL_LEVEL = "original_level"
        private const val ORIGINAL_CURVE = "original_curve"
        private const val ORIGINAL_HISTOGRAM = "original_histogram"
        private const val LEVEL = "level"
        private const val CURVE = "curve"
        private const val HISTOGRAM = "histogram"

        private fun flag(value: Boolean, bit: Int) = if (value) bit else 0

        fun restore(configuration: OnboardingConfiguration, saved: Bundle?): NativeOnboardingDraft {
            fun restored(key: String, bit: Int): Int =
                if (saved?.containsKey(key) == true) (bit shl 6) or flag(saved.getBoolean(key), bit shl 12) else 0
            val audio = configuration.audio
            val switches = flag(configuration.buffers.oneShotEnabled, 1) or flag(configuration.buffers.loopingEnabled, 2) or
                flag(audio.outputCompressionEnabled, 4) or flag(audio.skipSilenceEnabled, 8) or
                restored(ONE_SHOT, 1) or restored(LOOPING, 2) or restored(ORIGINAL_COMPRESSION, 4) or
                restored(ORIGINAL_SILENCE, 8) or restored(COMPRESSION, 16) or restored(SILENCE, 32)
            val editors = saved?.takeIf { it.getInt(AUDIO_EDITOR_VERSION) == 1 }
            fun rawLevel(key: String): Int = if (editors?.containsKey(key) == true) editors.getInt(key) else -1
            val originalLevel = rawLevel(ORIGINAL_LEVEL)
            val selectionLevel = rawLevel(LEVEL)
            val plan = LibraryRouter.firstRunDraft(0, switches, originalLevel, selectionLevel).toInt()
            val defaultLevel = audio.flacCompression ?: DEFAULT_FLAC_COMPRESSION
            fun curve(key: String): SilenceGateConfig = try {
                editors?.getString(key)?.let(::decodeSilenceGate)
            } catch (_: IllegalArgumentException) {
                null
            } ?: audio.silenceConfig ?: SilenceGateConfig()
            fun histogram(key: String): String? = if (editors?.containsKey(key) == true)
                editors.getString(key)?.takeIf { decodeSilenceCalibrationHistogram(it) != null }
                else audio.silenceHistogram
            return NativeOnboardingDraft(
                oneShotEnabled = plan and 1 != 0,
                loopingEnabled = plan and 2 != 0,
                originalAudio = OnboardingAudioSelection(plan and 4 != 0, plan and 8 != 0,
                    if (plan and 64 != 0) originalLevel else defaultLevel, curve(ORIGINAL_CURVE),
                    histogram(ORIGINAL_HISTOGRAM)),
                outputCompression = plan and 16 != 0,
                skipSilence = plan and 32 != 0,
                compressionLevel = if (plan and 128 != 0) selectionLevel else defaultLevel,
                silenceConfig = curve(CURVE),
                silenceHistogram = histogram(HISTOGRAM),
            )
        }
    }
}
