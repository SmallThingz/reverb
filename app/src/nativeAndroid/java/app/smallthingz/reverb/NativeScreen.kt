package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.FrequencyCurveItem
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurveModel

import app.smallthingz.nativecomponents.reverb.NativeLibraryWindow
import app.smallthingz.nativecomponents.reverb.NativeLibraryInfoPresentation

import app.smallthingz.nativecomponents.reverb.CalibrationActionItem
import app.smallthingz.nativecomponents.reverb.ClearanceDialItem

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerModel

import app.smallthingz.nativecomponents.reverb.NativeCompressionExpansion

import app.smallthingz.nativecomponents.reverb.NativeLibraryViewport
import app.smallthingz.nativecomponents.reverb.NativeFormEntries
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuModel
import app.smallthingz.nativecomponents.reverb.CompressionActionItem
import app.smallthingz.nativecomponents.reverb.NativeSettingsCreationReveal
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownModel
import app.smallthingz.nativecomponents.reverb.SettingsDropdownItem
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationModel
import app.smallthingz.nativecomponents.reverb.SettingsDurationItem
import app.smallthingz.nativecomponents.reverb.SelectorActionItem
import app.smallthingz.nativecomponents.reverb.PhysicalActionItem
import app.smallthingz.nativecomponents.reverb.SettingsTileRowItem
import app.smallthingz.nativecomponents.reverb.RecordingSummaryItem
import app.smallthingz.nativecomponents.reverb.RecordingSummaryMetadata
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileRowModel
import app.smallthingz.nativecomponents.reverb.IncidentGestureItem
import app.smallthingz.nativecomponents.reverb.LibraryDetailTarget
import app.smallthingz.nativecomponents.reverb.LibraryTimeReadout
import app.smallthingz.nativecomponents.reverb.LibraryRevealItem
import app.smallthingz.nativecomponents.reverb.NativeFineSeekModel
import app.smallthingz.nativecomponents.reverb.LibraryRenameItem
import app.smallthingz.nativecomponents.reverb.NativeLibraryRenameMount
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationModel
import app.smallthingz.nativecomponents.reverb.HomeCaptureSummary
import app.smallthingz.nativecomponents.reverb.ConfirmationAction
import app.smallthingz.nativecomponents.reverb.TrimAccessibility
import android.content.Intent
import androidx.activity.ComponentActivity

internal data class NativePage(
    val title: String,
    val items: List<NativeItem>,
    val editorsReady: Boolean = true,
    val sheet: NativeConfirmationSheet? = null,
    val libraryWindow: NativeLibraryWindow? = null,
    val detailTarget: LibraryDetailTarget? = null,
    val anchoredMenu: NativeAnchoredMenuModel<NativeItem>? = null,
    val libraryRenameFocus: NativeLibraryRenameFocus? = null,
    val libraryInfo: NativeLibraryInfoPresentation<RecordingEntity>? = null,
    val onboardingPager: NativeOnboardingPagerModel<NativePage, NativeItem>? = null,
    val settingsCreationReveal: NativeSettingsCreationReveal<QuickSettingsTileEditorTarget>? = null,
    val incidentSelecting: Boolean = false,
    val homeRestingBlob: HomeRestingBlob? = null,
    val homeFilledReadoutIcon: Boolean = false,
    val renameLiveMount: NativeLibraryRenameMount? = null,
    val homeCaptureSummary: HomeCaptureSummary? = null,
) {
    companion object : NativeFormEntries.Models<NativeItem, NativePage> {
        override fun item(
            id: String, label: String, value: String, kind: String, enabled: Boolean, checked: Boolean,
            validationError: String?, tileRow: NativeSettingsTileRowModel?,
        ): NativeItem = NativeItem(id, label, value, kind, enabled, checked,
            validationError = validationError, tileRow = tileRow)

        override fun page(
            title: String, items: List<NativeItem>, editorsReady: Boolean, sheet: NativeConfirmationSheet?,
        ): NativePage = NativePage(title, items, editorsReady, sheet)
    }
}

internal enum class HomeRestingBlob(val full: Boolean, val visuallyEnabled: Boolean) {
    UNKNOWN(false, false),
    DISABLED(false, false),
    ENABLED(false, true),
    FILLED(true, true),
}

internal data class NativeItem(
    override val id: String,
    override val label: String,
    override val value: String = "",
    override val kind: String = "button",
    override val enabled: Boolean = true,
    override val checked: Boolean = false,
    override val editorRestoreKey: String? = null,
    override val curve: NativeSettingsCurveModel? = null,
    override val dropdown: NativeSettingsDropdownModel? = null,
    override val validationError: String? = null,
    val durationWheel: NativeHomeDurationModel? = null,
    val fineSeek: NativeFineSeekModel? = null,
    override val calibrationProgress: Float? = null,
    override val calibrationSampleId: Long? = null,
    val trimBoundaryProgress: TrimAccessibility? = null,
    val saveJobPhase: SavePhase? = null,
    val saveJobStatus: String? = null,
    override val settingsDuration: NativeSettingsDurationModel? = null,
    override val clearanceSession: Any? = null,
    override val tileBuffer: NativeTileBufferBinding? = null,
    override val tileRow: NativeSettingsTileRowModel? = null,
    override val recordingSummary: RecordingSummaryMetadata? = null,
    override val recordingSelectionActive: Boolean = false,
    val trimReadoutBoundaries: LibraryTimeReadout.Boundaries? = null,
) : ConfirmationAction, LibraryRenameItem, LibraryRevealItem, IncidentGestureItem, PhysicalActionItem, SelectorActionItem, SettingsDurationItem, SettingsDropdownItem, CompressionActionItem, CalibrationActionItem, FrequencyCurveItem, SettingsTileRowItem, ClearanceDialItem, RecordingSummaryItem

/** Adapt only immutable row/page copies; the shared reveal owns the motion and its mounted lifetime. */
internal object ReverbCompressionRows : NativeCompressionExpansion.Rows<NativePage, NativeItem> {
    override fun items(page: NativePage) = page.items
    override fun disable(item: NativeItem) = item.copy(enabled = false)
    override fun withItems(page: NativePage, items: List<NativeItem>) = page.copy(items = items)
}

internal interface NativeScreenHost : NativeLibraryViewport.Host {
    val activity: ComponentActivity
    val isCurrentRoute: Boolean get() = true
    val effectiveDark: Boolean get() = getConfiguredThemeMode(activity).nativeIsDark(
        activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES)
    fun navigate(route: String)
    fun openBufferSettings(slot: ReverbService.BufferSlot) { navigate("settings") }
    fun closeAfterSettingsAction() { activity.onBackPressedDispatcher.onBackPressed() }
    /** Row index and pixel offset in the supplied ordered section/row IDs. */
    override fun viewportPosition(rows: List<String>): IntArray? = null
    override fun restoreViewport(rows: List<String>, index: Int, offset: Int) {}
    fun invalidate()
    fun previewTheme(mode: AppThemeMode?)
    fun launchPicker(code: Int, intent: Intent)
    fun requestPermissions(code: Int, names: Array<String>)
}

internal fun admitsNativeHomePull(route: String, page: NativePage?): Boolean =
    route == "home" && page != null && page.sheet == null &&
        page.items.any { it.id == "nav:settings" && it.enabled } &&
        page.items.any { it.id == "nav:library" && it.enabled } &&
        page.items.none { it.id == "draft.cancel" || it.kind == "edit" }
