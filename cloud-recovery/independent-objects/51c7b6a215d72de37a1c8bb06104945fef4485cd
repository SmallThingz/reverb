package app.smallthingz.reverb

/** Exactly the five released rememberSaveable fields; motion/selection/retention stay transient. */
internal data class NativeMainSavedNavigation(
    val showSettings: Boolean = false,
    val settingsBufferTargetCode: Int = -1,
    val showAboutDialog: Boolean = false,
    val showIncidents: Boolean = false,
    val showLibrary: Boolean = false,
)

/** Equivalent of rememberPagerState/three rememberScrollState saver payloads. */
internal data class NativeOnboardingViewportSavedState(
    val page: Int = 0,
    val offsetFraction: Float = 0f,
    val verticalPositions: List<Int> = listOf(0, 0, 0),
) {
    init { require(page in 0..2 && offsetFraction in -.5f.. .5f && verticalPositions.size == 3) }
}
