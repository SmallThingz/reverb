package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.LibraryRenameItem
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationModel
import app.smallthingz.nativecomponents.reverb.ConfirmationAction
import app.smallthingz.nativecomponents.reverb.TrimAccessibility
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity

internal data class NativePage(
    val title: String,
    val items: List<NativeItem>,
    val editorsReady: Boolean = true,
    val sheet: NativeConfirmationSheet? = null,
    val libraryWindow: NativeLibraryWindow? = null,
    val detailTarget: LibraryDetailTarget? = null,
    val anchoredMenu: NativeAnchoredMenuModel? = null,
    val libraryRenameFocus: NativeLibraryRenameFocus? = null,
    val libraryInfo: NativeLibraryInfoPresentation? = null,
    val onboardingPager: NativeOnboardingPagerModel? = null,
    val settingsCreationReveal: NativeSettingsCreationReveal? = null,
)

internal data class NativeItem(
    override val id: String,
    override val label: String,
    override val value: String = "",
    override val kind: String = "button",
    override val enabled: Boolean = true,
    val checked: Boolean = false,
    override val editorRestoreKey: String? = null,
    val curve: NativeSettingsCurveModel? = null,
    val dropdown: NativeSettingsDropdownModel? = null,
    val validationError: String? = null,
    val durationWheel: NativeHomeDurationModel? = null,
    val fineSeek: NativeFineSeekModel? = null,
    val calibrationProgress: Float? = null,
    val calibrationSampleId: Long? = null,
    val trimBoundaryProgress: TrimAccessibility? = null,
    val saveJobPhase: SavePhase? = null,
    val saveJobStatus: String? = null,
    val settingsDuration: NativeSettingsDurationModel? = null,
    val clearanceSession: Any? = null,
    val tileBuffer: NativeTileBufferBinding? = null,
) : ConfirmationAction, LibraryRenameItem

internal interface NativeScreenHost {
    val activity: ComponentActivity
    val isCurrentRoute: Boolean get() = true
    val effectiveDark: Boolean get() = getConfiguredThemeMode(activity).nativeIsDark(
        activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES)
    fun navigate(route: String)
    fun openBufferSettings(slot: ReverbService.BufferSlot) { navigate("settings") }
    fun closeAfterSettingsAction() { activity.onBackPressedDispatcher.onBackPressed() }
    /** Row index and pixel offset in the supplied ordered section/row IDs. */
    fun viewportPosition(rows: List<String>): IntArray? = null
    fun restoreViewport(rows: List<String>, index: Int, offset: Int) {}
    fun restoreLibraryReveal(rows: List<String>, index: Int, placement: NativeLibraryRevealPlacement) {
        restoreViewport(rows, index, 0)
        placement.finish()
    }
    fun invalidate()
    fun previewTheme(mode: AppThemeMode?)
    fun launchPicker(code: Int, intent: Intent)
    fun requestPermissions(code: Int, names: Array<String>)
}

internal interface NativeScreen : AutoCloseable {
    fun page(): NativePage
    fun action(id: String, value: String)
    val previewsRouteBack: Boolean get() = false
    fun back(): Boolean = false
    fun start() {}
    fun themeChanged() {}
    fun stop() {}
    fun saveState(): Bundle? = null
    fun restoreState(state: Bundle) {}
    fun activityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean = false
    fun permissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray): Boolean = false
    override fun close() {}
}
