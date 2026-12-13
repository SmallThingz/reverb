package app.smallthingz.reverb.nativeui

internal typealias OnboardingPermission = smallthingz.ui.reverb.onboarding.OnboardingPermission
internal typealias OnboardingPermissionStatus = smallthingz.ui.reverb.onboarding.OnboardingPermissionStatus

/** Stable primitive facts shared by the two Rust onboarding queries. */
internal fun OnboardingPermissionStatus.permissionFacts(resumed: Boolean = false): Int =
    (if (microphoneAllowed) 1 else 0) or (if (storageRequired) 2 else 0) or
        (if (storageAllowed) 4 else 0) or (if (recoveryRequired) 8 else 0) or
        (if (recoveryAllowed) 16 else 0) or (if (notificationPermissionRequired) 32 else 0) or
        (if (notificationsAllowed) 64 else 0) or (if (batteryOptimizationAllowed) 128 else 0) or
        (if (interactionEnabled) 256 else 0) or (if (allFilesAvailable) 512 else 0) or
        (if (allFilesAllowed) 1024 else 0) or (if (overlayAllowed) 2048 else 0) or
        (if (resumed) 4096 else 0)

internal fun OnboardingPermissionStatus.isReadyForHighlightedContinue(): Boolean =
    app.smallthingz.reverb.LibraryRouter.route(0x4f430000, permissionFacts()) and 16 != 0
