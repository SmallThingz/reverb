package app.smallthingz.reverb

import app.smallthingz.reverb.nativeui.OnboardingPermission
import app.smallthingz.reverb.nativeui.OnboardingPermissionStatus
import app.smallthingz.reverb.nativeui.permissionFacts

/** Android's saved-state adapter. Rust owns ordering, retries and external review transitions. */
internal class OnboardingPermissionRequestSequence(
    attempted: Set<OnboardingPermission> = emptySet(),
    pending: OnboardingPermission? = null,
    batteryLeftForeground: Boolean = false,
    settingsReview: Boolean = false,
    settingsLeftForeground: Boolean = false,
) {
    private var state = LibraryRouter.route(PROMPT,
        attempted.fold(0) { bits, p -> bits or (1 shl p.ordinal) } or
            (((pending?.ordinal ?: -1) + 1) shl 7) or
            (if (batteryLeftForeground) 1024 else 0) or
            (if (settingsReview) 2048 else 0) or
            (if (settingsLeftForeground) 4096 else 0))

    val attemptedMask get() = state and 127
    val pending get() = OnboardingPermission.entries.getOrNull(((state ushr 7) and 7) - 1)
    val batteryLeftForeground get() = state and 1024 != 0
    val settingsReview get() = state and 2048 != 0
    val settingsLeftForeground get() = state and 4096 != 0

    private fun dispatch(event: Int, facts: Int = 0): Boolean {
        val result = LibraryRouter.route(PROMPT or event, state or (facts shl 13))
        state = result and 8191
        return result and 8192 != 0
    }

    fun claimNext(status: OnboardingPermissionStatus, resumed: Boolean): OnboardingPermission? =
        if (dispatch(1, status.permissionFacts(resumed))) pending else null

    fun claimManual(permission: OnboardingPermission, status: OnboardingPermissionStatus, resumed: Boolean) =
        dispatch(8 + permission.ordinal, status.permissionFacts(resumed))

    fun completed(permission: OnboardingPermission) { dispatch(16 + permission.ordinal) }
    fun leftForeground() { dispatch(2) }
    fun returnedToForeground() { dispatch(3) }
    fun beginSettingsReview(previouslyRequested: Boolean, showsRationale: Boolean) =
        dispatch(4, (if (previouslyRequested) 1 else 0) or (if (showsRationale) 2 else 0))
    fun beginAllFilesReview() { check(dispatch(5)) }
    fun beginOverlayReview() { check(dispatch(6)) }

    companion object {
        private const val PROMPT = 0x4f500000
        fun attemptedFromMask(mask: Int): Set<OnboardingPermission> =
            OnboardingPermission.entries.filterTo(mutableSetOf()) { mask and (1 shl it.ordinal) != 0 }
    }
}
