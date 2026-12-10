package app.smallthingz.reverb.nativeui

// Ordinals are persisted by the existing permission request sequence. New entries append.
internal enum class OnboardingPermission { MICROPHONE, STORAGE, RECOVERY, NOTIFICATIONS, BATTERY, ALL_FILES, OVERLAY }

internal data class OnboardingPermissionStatus(
    val microphoneAllowed: Boolean,
    val storageRequired: Boolean,
    val storageAllowed: Boolean,
    val recoveryRequired: Boolean,
    val recoveryAllowed: Boolean,
    val notificationPermissionRequired: Boolean,
    val notificationsAllowed: Boolean,
    val batteryOptimizationAllowed: Boolean,
    val interactionEnabled: Boolean,
    val allFilesAvailable: Boolean = false,
    val allFilesAllowed: Boolean = false,
    val overlayAllowed: Boolean = true,
)

internal fun OnboardingPermissionStatus.isReadyForHighlightedContinue(): Boolean =
    microphoneAllowed && (!storageRequired || storageAllowed) &&
        (!recoveryRequired || recoveryAllowed || allFilesAllowed) &&
        (!notificationPermissionRequired || notificationsAllowed)
