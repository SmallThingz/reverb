package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.DEFAULT_FLAC_COMPRESSION
import app.smallthingz.reverb.SilenceGateConfig

internal data class OnboardingPageContentState(
    val permissions: OnboardingPermissionStatus,
    val oneShotEnabled: Boolean,
    val loopingEnabled: Boolean,
    val outputCompression: Boolean,
    val skipSilence: Boolean,
    val compressionAvailable: Boolean,
    val silenceValid: Boolean,
    /** Visual enabled state; predictive preview retains these exact colors/switch states. */
    val controlsEnabled: Boolean,
    /** False only for Finish/predictive preview, never merely because the pager is moving. */
    val interactionEnabled: Boolean,
    val compressionLevel: Int = DEFAULT_FLAC_COMPRESSION,
    val silenceState: SettingsSilenceState? = null,
)

internal data class OnboardingPageActions(
    val requestPermission: (OnboardingPermission) -> Unit,
    val oneShotChanged: (Boolean) -> Unit,
    val loopingChanged: (Boolean) -> Unit,
    val compressionChanged: (Boolean) -> Unit,
    val skipSilenceChanged: (Boolean) -> Unit,
    /** -1 means no settled visible page, including swipe, predictive Back and detach. */
    val pageChanged: (Int) -> Unit = {},
    val compressionLevelChanged: (Int) -> Unit = {},
    val silenceActions: SettingsSilenceActions? = null,
)

internal data class SettingsSilenceState(
    val config: SilenceGateConfig,
    val enabled: Boolean = true,
    val maximumHz: Int = 20_000,
    val sampledPeaks: List<Float>? = null,
    val calibrationAllowed: Boolean = true,
    val calibrating: Boolean = false,
    val holdingCalibration: Boolean = false,
    val calibrationProgress: Float? = null,
    val calibrationError: String? = null,
    val calibrationUnavailableReason: String? = null,
)

internal interface SettingsSilenceActions {
    fun configChanged(config: SilenceGateConfig)
    fun calibrate()
    fun beginHeld(): Boolean
    fun completeTap()
    fun finishHeld()
    fun cancel()
}
