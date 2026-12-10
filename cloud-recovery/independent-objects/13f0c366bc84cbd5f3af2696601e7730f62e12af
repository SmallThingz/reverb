package app.smallthingz.reverb

/** Three fill pages, independent vertical scroll positions, and the footer outside the moving viewport. */
internal data class NativeOnboardingPagerModel(
    val pages: List<NativePage>,
    val footer: List<NativeItem>,
    val currentPage: Int,
    val offsetFraction: Float,
    val settledPage: Int,
    val targetPage: Int?,
    val moving: Boolean,
    val visible: Boolean,
    val vertical: List<Int>,
    val enabled: Boolean,
    // Report the measured position on each change. Only an idle, visible viewport admits body actions.
    val onPosition: (page: Int, offset: Float, moving: Boolean, visible: Boolean) -> Unit,
    val onVertical: (page: Int, offset: Int) -> Unit,
    val clearanceSession: Any? = null,
)
