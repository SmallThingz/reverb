package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.FeedbackEvent
import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost
import app.smallthingz.nativecomponents.reverb.RecordingSummaryPlane
import app.smallthingz.nativecomponents.reverb.closeRecordingSummaryScene
import app.smallthingz.nativecomponents.reverb.presentRecordingSummaries
import app.smallthingz.nativecomponents.reverb.bindLibrarySaveProgress
import app.smallthingz.nativecomponents.reverb.NativeLibraryRevealPlacement

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerHost
import app.smallthingz.nativecomponents.reverb.NativeOnboardingLoading
import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerModel

import app.smallthingz.nativecomponents.reverb.NativeCompressionExpansion

import app.smallthingz.nativecomponents.reverb.NativeAboutBackdrop

import app.smallthingz.nativecomponents.reverb.NativeHomeRangeFooter
import app.smallthingz.nativecomponents.reverb.NativeFeedbackOverlay
import app.smallthingz.nativecomponents.reverb.NativeLibraryPanelViewport
import app.smallthingz.nativecomponents.reverb.NativeLibraryRefreshViewport
import app.smallthingz.nativecomponents.reverb.NativeLibraryInfoPanel
import app.smallthingz.nativecomponents.reverb.LibraryInfoAnchor
import app.smallthingz.nativecomponents.reverb.NativeLibraryDetailBackVisuals
import app.smallthingz.nativecomponents.reverb.NativeWindowAnchoredMenu
import app.smallthingz.nativecomponents.reverb.NativeLibraryPinnedToolbar
import app.smallthingz.nativecomponents.reverb.NativeLibrarySelectionToolbar
import app.smallthingz.nativecomponents.reverb.NativeCompressionBandMeasure
import app.smallthingz.nativecomponents.reverb.NativeSettingsCompressionSlot
import app.smallthingz.nativecomponents.reverb.NativeSettingsCreationReveal
import app.smallthingz.nativecomponents.reverb.NativeSettingsPinnedToolbar
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownSlots
import app.smallthingz.nativecomponents.reverb.settingsDropdownDividerAtStart
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationSlots
import app.smallthingz.nativecomponents.reverb.NativeIncidentDetailMeasure
import app.smallthingz.nativecomponents.reverb.NativeCaptureControlMeasure
import app.smallthingz.nativecomponents.reverb.NativeCaptureControlStyle
import app.smallthingz.nativecomponents.reverb.presentMeasuredCapture
import app.smallthingz.nativecomponents.reverb.HomeCaptureSummary
import app.smallthingz.nativecomponents.reverb.HomeSavedSummary
import app.smallthingz.nativecomponents.reverb.NativeHomeSavedSummary
import app.smallthingz.nativecomponents.reverb.NativeHomeSavingDisposition
import app.smallthingz.nativecomponents.reverb.placeRestingHomePreviewBlob
import app.smallthingz.nativecomponents.reverb.NativeSettingsSelectorRecipe
import app.smallthingz.nativecomponents.reverb.NativeSettingsSelectorSlots
import app.smallthingz.nativecomponents.reverb.NativeLibraryTrimAppearance
import app.smallthingz.nativecomponents.reverb.NativeLibraryTrimHeading
import app.smallthingz.nativecomponents.reverb.NativeLibraryTrimStyle
import app.smallthingz.nativecomponents.reverb.NativeHomeTimelineAppearance
import app.smallthingz.nativecomponents.reverb.NativeHomeTimelineControls
import app.smallthingz.nativecomponents.reverb.NativeOnboardingRowAccessibility
import app.smallthingz.nativecomponents.reverb.NativeIncidentGestures
import app.smallthingz.nativecomponents.reverb.NativeWindowActionFocus
import app.smallthingz.nativecomponents.reverb.NativeWindowFineSeek
import app.smallthingz.nativecomponents.reverb.LibraryDetailMode
import app.smallthingz.nativecomponents.reverb.LibraryDetailTarget
import app.smallthingz.nativecomponents.reverb.NativeCatalogScrollView
import app.smallthingz.nativecomponents.reverb.NativeClearProgress
import app.smallthingz.nativecomponents.reverb.LibraryTimeReadout
import app.smallthingz.nativecomponents.reverb.TrimTimestampContent
import app.smallthingz.nativecomponents.reverb.NativeLibraryRenameField
import app.smallthingz.nativecomponents.reverb.NativeLibraryRenameMount
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationModel
import app.smallthingz.nativecomponents.reverb.applyMountedSceneBounds
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationWheel
import app.smallthingz.nativecomponents.reverb.NativeConfirmationWindow
import app.smallthingz.nativecomponents.reverb.MountedValidatedEditors
import app.smallthingz.nativecomponents.reverb.restoreMountedEditorSelection
import app.smallthingz.nativecomponents.reverb.editorKeysById
import app.smallthingz.nativecomponents.reverb.editorModelsByRestoreKey
import app.smallthingz.nativecomponents.reverb.snapshotMountedEditor
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.nativecomponents.reverb.ReverbNativeLibraries

import app.smallthingz.nativecomponents.reverb.RendererBridge
import app.smallthingz.nativecomponents.reverb.NativeHomeBufferProjection
import app.smallthingz.nativecomponents.reverb.LibraryWindowBridge
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Looper
import android.text.TextUtils
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.annotation.Keep
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.smallthingz.nativecomponents.reverb.NativeLibraryTrimButtons
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileRows
import app.smallthingz.nativecomponents.reverb.encodeReverbPage
import app.smallthingz.nativecomponents.reverb.NativeSettingsRecordingSection
import app.smallthingz.nativecomponents.reverb.NativeSettingsRecordingReceipt
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection
import app.smallthingz.nativecomponents.reverb.NativeSettingsCalibrationSlots
import app.smallthingz.nativecomponents.reverb.NativeSettingsPreviewFaces
import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileBitmapFactory
import app.smallthingz.nativecomponents.reverb.reverbQuickTileBitmap
import app.smallthingz.nativecomponents.reverb.bindTimeReadout
import app.smallthingz.nativecomponents.reverb.publishedRangeView
import kotlin.math.roundToInt
import org.smallthingz.ui.NativeSurfaceMaterial

internal object ReverbAndroidRuntime {
    private val library by lazy { ReverbNativeLibraries.loadRenderer() }

    @JvmStatic
    fun ensureLoaded() = library
}

internal data class NativeSettingsGeometry(
    val clearanceWidthDp: Int = 104,
    val tileGutterDp: Int = 16,
    val selectors: NativeSettingsSelectorRecipe = NativeSettingsSelectorRecipe(),
) {
    init { require(clearanceWidthDp >= 0 && tileGutterDp >= 0) }
}

/** One main-thread owner per Activity host. Call close before replacing the host. */
@Keep
internal class NativeReverbWindow(
    private val activity: ComponentActivity,
    private val host: FrameLayout,
    private val blobBinding: NativeBlobBinding,
    private val settingsGeometry: NativeSettingsGeometry = NativeSettingsGeometry(),
    private val feedbackHost: FrameLayout = host,
    private val admitsLibraryBodyDismiss: () -> Boolean = { true },
    private val didDismissLibrary: (() -> Unit)? = null,
    private val admitsIncidentOccurrenceMenu: () -> Boolean = { true },
    onRenameEditorSubmit: ((NativeLibraryRenameMount, String) -> Boolean)? = null,
    private val onAction: (String, String) -> Boolean,
) : AutoCloseable {
    private val captureMeasure = NativeCaptureControlMeasure(NativeCaptureControlStyle())
    internal var captureControlStyle: NativeCaptureControlStyle
        get() = captureMeasure.style
        set(value) {
            checkMain()
            if (captureMeasure.style != value) {
                captureMeasure.updateStyle(value)
                if (captureMeasure.bounds != null) render(true)
            }
        }
    internal val captureControlBounds get() = captureMeasure.bounds?.let { android.graphics.Rect(it) }

    internal var settingsIntrinsicBottom: Int? = null
        private set
    private var handle = 0L
    private var closed = false
    private var started = false
    private var awaitingPage = true
    private var dark = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    private var showingAbout = false
    private val catalog = NativeLibraryWindowHost()
    private var sheet: NativeConfirmationSheet? = null
    private var confirmation: NativeConfirmationWindow? = null
    private var dispatchingConfirmation: String? = null
    private class RestoredKeyboard(
        val editor: EditText,
        val layer: FrameLayout? = null,
        val destination: String = "",
        val item: NativeItem? = null,
    )
    private var restoreKeyboard: RestoredKeyboard? = null
    private val ownsPendingIme: (EditText) -> Boolean = { field ->
        restoreKeyboard?.let { it.editor === field && ownsRestoredKeyboard(it) } == true
    }
    private var restoredBackdrop = activity.savedStateRegistry.consumeRestoredStateForKey(NativeAboutBackdrop.KEY)
    private var route = ""
    private var title = ""
    private var items = ArrayList<NativeItem>()
    private val saveProgressItems: () -> MutableList<NativeItem> = { items }
    private var editorsReady = false
    private var packet: ByteArray? = null
    private var onboardingModel: NativeOnboardingPagerModel<NativePage, NativeItem>? = null
    private var onboardingKeys: NativeWindowActionFocus? = null
    private var onboardingHost: NativeOnboardingPagerHost<NativePage, NativeItem>? = null
    private var onboardingLoading: NativeOnboardingLoading? = null
    internal fun mountedOnboardingPager(): NativeOnboardingPagerHost<NativePage, NativeItem>? =
        onboardingHost?.takeIf { started && !closed && !awaitingPage && !showingAbout &&
            route == "onboarding" && sheet == null && hasHostArea() && it.isAttachedToWindow &&
            it.isShown && it.hasWindowFocus() && it.pager.width > 0 && it.pager.height > 0 }

    private var scroll: ScrollView? = null
    internal val libraryViewport: ScrollView?
        get() = scroll?.takeIf { started && !closed && route == "library" }
    internal val incidentsViewport: ScrollView?
        get() = scroll?.takeIf { started && !closed && !showingAbout && route == "incidents" }
    private var contentHost: FrameLayout? = null
    private var readoutOwner: LibraryTimeReadout? = null

    private inner class TrimReadoutMount(
        val publication: List<NativeItem>,
        val index: Int,
        val item: NativeItem,
        val sceneHandle: Long,
        val content: FrameLayout,
        val fields: FrameLayout,
        val range: NativeLibraryRangeView,
    ) : () -> Boolean {
        fun matchesScene(): Boolean = route == "library" && items === publication &&
            publication.getOrNull(index) === item && handle == sceneHandle && sceneHandle != 0L &&
            contentHost === content && fieldsHost === fields && range.parent === fields &&
            content.parent != null && fields.parent === content.parent && range.tag == item.id

        override fun invoke(): Boolean {
            val readout = readoutOwner ?: return false
            return committedTrimReadout === this && !updating && !drawingPreview && !fullRenderPending &&
                started && !closed && !awaitingPage && !controlsSuppressed && !showingAbout &&
                sheet == null && confirmation == null && !anchoredMenu.active && !libraryDetailIsModal() &&
                matchesScene() && range.timeReadout === readout
        }
    }

    private var committedTrimReadout: TrimReadoutMount? = null

    private fun captureTrimReadoutMount(publication: List<NativeItem>, index: Int): TrimReadoutMount? {
        val item = publication.getOrNull(index) ?: return null
        if (item.trimReadoutBoundaries == null) return null
        val content = contentHost ?: return null
        val fields = fieldsHost ?: return null
        val range = publishedRangeView(item.id) ?: return null
        return TrimReadoutMount(publication, index, item, handle, content, fields, range)
    }

    private fun bindCommittedTrimReadout(expectedAttempt: Any? = null): Boolean {
        val mount = committedTrimReadout ?: return false
        val readout = readoutOwner ?: return false
        val content = mount.content as? TrimTimestampContent ?: return false
        if (!content.isTrimKeyAttemptCurrent(expectedAttempt) || !mount()) return false
        readout.bindBoundaries(mount.item.trimReadoutBoundaries, mount)
        return publishCommittedTrimKeys(mount, readout, expectedAttempt)
    }

    private fun publishCommittedTrimKeys(
        mount: TrimReadoutMount, readout: LibraryTimeReadout, expectedAttempt: Any? = null,
    ): Boolean {
        val content = mount.content as? TrimTimestampContent ?: return false
        val boundaries = mount.item.trimReadoutBoundaries ?: return false
        if (!content.isTrimKeyAttemptCurrent(expectedAttempt) || readoutOwner !== readout || !mount()) return false
        content.publishTrimKeys(readout, mount.range, boundaries, mount, expectedAttempt)
        return content.isTrimKeyAttemptCurrent(expectedAttempt) && readoutOwner === readout && mount()
    }

    private fun releaseReadouts(preserveTrimFocus: Boolean = false) {
        val content = contentHost
        val readout = readoutOwner
        readoutOwner = null
        var failure = closePreservingPrimaryFailure(null) { readout?.unbindFrom(content) }
        if (!preserveTrimFocus && (contentHost !== content || readoutOwner == null)) {
            failure = closePreservingPrimaryFailure(failure) { (content as? TrimTimestampContent)?.clearTrimKeys() }
        }
        failure?.let { throw it }
    }

    private fun bindReadouts(publication: List<NativeItem>? = null, index: Int = -1) {
        if (route != "library" || !started || closed || awaitingPage || controlsSuppressed ||
            showingAbout || sheet != null || anchoredMenu.active) return
        val plane = contentHost ?: return
        val current = items
        val range = if (publication === current) current.getOrNull(index)
            else current.firstOrNull { it.kind == "library-range" }
        readoutOwner = bindTimeReadout(range?.id ?: return, plane)
        if (!updating) bindCommittedTrimReadout()
    }
    private var fieldsHost: RecordingSummaryPlane? = null
    private var settingsTileSection: NativeSettingsTileSection? = null
    private var homeRange: NativeLibraryRangeView? = null
    private var homeTimeline: NativeHomeTimelineControls? = null
    private var durationWheel: NativeHomeDurationWheel? = null
    private var rangeFooter: NativeHomeRangeFooter? = null
    private var rangeLayoutKey: String? = null

    private fun rangeKey(destination: String, model: List<NativeItem>): String? {
        if (destination != "home") return null
        return model.firstOrNull { it.kind == "library-range" || it.id == "range.preparing" }?.id
    }

    private val fineSeek = NativeWindowFineSeek(R.string.player_play, R.string.player_pause)
    private val tileRows = settingsTileRows(::dispatch)
    private val trimButtons = NativeLibraryTrimButtons(reverbTypography, ::dispatch)
    private val trimStyle = NativeLibraryTrimStyle(host)
    private val trimHeading = NativeLibraryTrimHeading(R.drawable.reverb_icon_content_cut, trimStyle)
    internal var trimAppearance: NativeLibraryTrimAppearance
        get() = trimStyle.appearance
        set(value) {
            checkMain()
            if (trimStyle.appearance == value) return
            trimStyle.appearance = value
            if (route == "library" && items.any { it.kind == "library-range" || it.id.endsWith(".trim-heading") }) render(true)
        }

    private fun bindTrimPalette() {
        if (route != "library") {
            trimHeading.bind(null, trimAppearance, dark)
            return
        }
        val waveIndex = items.indexOfFirst { it.kind == "library-range" }
        if (waveIndex < 0) return
        val waveId = items[waveIndex].id
        val wave = fieldsHost?.findViewWithTag<NativeLibraryRangeView>(waveId) ?: return
        if (!drawingPreview && wave.parent === fieldsHost && wave.tag == waveId) wave.setLibraryPalette(dark)
    }

    private val infoPanel = NativeLibraryInfoPanel(R.string.close, ::dispatch)
    private var libraryInfo: LibraryInfoAnchor? = null
    private var infoGeometry: IntArray? = null
    private var selectionPublished = false
    private var progressPacketPending = false
    private var packetNeedsEncoding = false
    private var durationDraft: String? = null
    private val bufferProjection = NativeHomeBufferProjection()
    private val savingDisposition = NativeHomeSavingDisposition()
    internal fun admitsSavingCancel(): Boolean = savingDisposition.admitsCancel()

    private var homeCaptureSummary: HomeCaptureSummary? = null

    // The published items retain action authority. Never mask a Cancel (even a
    // disabled one) or draw both the stock status and the passive projection.
    private fun passiveCaptureSummary(route: String, page: NativePage): HomeCaptureSummary? {
        val data = page.homeCaptureSummary ?: return null
        if (route != "home" || page.sheet != null || page.anchoredMenu != null ||
            (data is HomeSavedSummary && data.metadata.playingDescription != null) ||
            page.items.any { it.id == "export.cancel" || it.id == "home.status" }) return null
        return data
    }

    private var savedFace: NativeHomeSavedSummary? = null
    private var savedEpoch = 0L
    private var placingSavedFace = false
    private fun newSavedFace(fields: FrameLayout) = NativeHomeSavedSummary(fields.context,
        R.drawable.reverb_icon_audio_file, R.drawable.reverb_icon_play) { reverbTypography }

    private fun withdrawSavedFace() {
        ++savedEpoch
        placingSavedFace = false
        val old = savedFace
        savedFace = null
        old?.clear()
    }

    // Only the final stationary capture packet: swipe, one blob, surface, selector specs.
    private fun savedBodyTop(packet: IntArray, publication: List<NativeItem>, height: Int): Int? {
        if (packet.size != 21 || packet[1] != -3 || packet[11] != -4 || packet[16] != -5) return null
        val blob = publication.getOrNull(packet[6]) ?: return null
        if (blob.kind != "blob" || (blob.id != "home.capture.one" && blob.id != "home.capture.loop")) return null
        return packet[3].takeIf { it in 0..height }
    }

    private var homeFilledReadouts = false
    private var homeFilledReadoutIcon = false
    private var filledIconBounds: android.graphics.Rect? = null
    private val bufferPose: (ReverbService.BufferSlot, Float, Float) -> Unit = { slot, angle, scale ->
        bufferProjection.pose(slot == ReverbService.BufferSlot.ONE_SHOT, angle, scale)
        bufferProjection.updateInkPose(slot == ReverbService.BufferSlot.ONE_SHOT,
            homeFilledReadouts && started && !closed && !awaitingPage && !updating && !showingAbout &&
                !fullRenderPending && blobBinding.bufferSettled)
    }

    internal fun mountedHomeRange(): Pair<String, NativeLibraryRangeView>? {
        checkMain()
        val view = homeRange ?: return null
        val id = view.tag as? String ?: return null
        if (!started || closed || awaitingPage || updating || showingAbout || sheet != null || route != "home" ||
            view.parent !== fieldsHost || !view.isEnabled || !view.isAttachedToWindow || !view.isShown ||
            !view.hasWindowFocus() || view.windowVisibility != View.VISIBLE || view.width <= 0 || view.height <= 0 ||
            items.none { it.kind == "library-range" && it.id == id && it.enabled }) return null
        return id to view
    }

    private val settingsDurationSlots = NativeSettingsDurationSlots()
    private val settingsSelectorSlots = NativeSettingsSelectorSlots(settingsGeometry.selectors, reverbSettingsSelectorResources) { id, value ->
        if (route == "settings" && !controlsSuppressed) dispatch(id, value)
    }
    private val compressionSlot = NativeSettingsCompressionSlot(
        R.string.compression_faster, R.string.compression_smaller, reverbTypography, ::dispatch,
    )
    private val compressionMeasure = NativeCompressionBandMeasure(R.string.compression_faster, R.string.compression_smaller, reverbTypography)
    private var settingsPublication: NativePage? = null
    private var submittedCompressionItem: NativeItem? = null
    private val compressionExpansion = NativeCompressionExpansion(host, ReverbCompressionRows) {
        if (route == "settings" && settingsPublication != null) render(false, compressionFrame = true)
    }
    private val calibrationSlots = NativeSettingsCalibrationSlots(
        ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources, dispatch = ::dispatch,
    )
    private val dropdownSlots = NativeSettingsDropdownSlots(
        R.string.open_options, R.string.native_dropdown_previous_option,
        R.string.native_dropdown_next_option, ::dispatch,
    )
    private val pinnedToolbar = NativeSettingsPinnedToolbar(R.color.reverb_window_dark, R.color.reverb_window_light)
    private val libraryHeader = NativeLibraryPinnedToolbar<NativeItem>(
        open = { controls, backdrop, fields -> RendererBridge.openConfigured(this@NativeReverbWindow, controls, backdrop, fields, activity.classLoader, reverbWindowBindings) },
        present = { scene, header, width, height ->
            RendererBridge.presentWithCapture(scene, encodePage("library", NativePage("", header)), width, height,
                host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, 0, null)
        },
        close = RendererBridge::nativeClose,
    )
    private val actionFocus = NativeWindowActionFocus()
    private var retiringValidationLayer: FrameLayout? = null
    private var validationPass = 0L
    private var updatingPass = 0L
    private val validatedEditors = MountedValidatedEditors<NativeItem>(
        MountedValidatedEditors.Admission { layer, publication, pass, sceneHandle, covered ->
            pass == validationPass && updating && started && !closed && !awaitingPage &&
                layer !== retiringValidationLayer && layer === fieldsHost && items === publication &&
                handle == sceneHandle && showingAbout == covered
        },
        { it.trimBoundaryProgress },
    )
    private val anchoredMenu = NativeWindowAnchoredMenu<NativeItem>(activity, ::menuRouteLive, ::ownsMenuRow, onAction)
    private var mountedContextDark = dark
    private var incidentFrame: ViewGroup? = null
    private var incidentSelecting = false
    private var pendingEditors = activity.savedStateRegistry.consumeRestoredStateForKey(EDITOR_STATE)
    private class EditorRestoreOwner(
        val saved: Bundle,
        val publication: List<NativeItem>,
        val layer: FrameLayout,
        val destination: String,
        val preserveLiveFocus: Boolean,
    ) {
        fun matches(saved: Bundle, publication: List<NativeItem>, layer: FrameLayout, destination: String,
                    preserveLiveFocus: Boolean): Boolean =
            this.saved === saved && this.publication === publication && this.layer === layer && this.destination == destination &&
                this.preserveLiveFocus == preserveLiveFocus
    }
    private var restoringEditors: EditorRestoreOwner? = null
    private var deferredEditorRestore: EditorRestoreOwner? = null
    private val retryEditorRestore = Runnable {
        val owner = deferredEditorRestore ?: return@Runnable
        deferredEditorRestore = null
        if (restoringEditors == null && canPostEditorRestore(owner)) {
            val entries = owner.saved.getBundle("fields") ?: return@Runnable
            restoreEditors(owner, entries)
        }
    }
    private var surface: FrameLayout? = null
    private val feedback = NativeFeedbackOverlay<FeedbackEvent>(feedbackHost, { it.message }, { it.tone.name }, { reverbTypography })
    private var feedbackEvent: FeedbackEvent? = null

    private var feedbackRouteAllowed = false
    private var controlsSuppressed = false
    private var feedbackSuppressed = false
    private var feedbackPlacement: String? = null
    private var libraryShowsUndo = false

    val canShowFeedback: Boolean
        get() = started && !closed && !feedbackSuppressed && feedbackRouteAllowed &&
            (feedbackPlacement != null || !libraryShowsUndo) && feedbackHost.isShown &&
            feedbackHost.windowVisibility == View.VISIBLE && feedbackHost.hasWindowFocus() &&
            feedbackHost.width > 0 && feedbackHost.height > 0

    fun setControlsSuppressed(suppressed: Boolean) {
        checkMain()
        if (closed || suppressed == controlsSuppressed) return
        val waiting = if (suppressed) null else pendingEditors
        val keyboard = if (suppressed) null else restoreKeyboard?.takeIf { it.item != null }
        val publication = items
        val layer = fieldsHost
        val sceneHandle = handle
        controlsSuppressed = suppressed
        if (suppressed) savingDisposition.clear()
        if (homeCaptureSummary != null) {
            if (suppressed) withdrawSavedFace() else render(true)
        }
        bindLibraryRefresh()
        if (suppressed) releaseReadouts() else if (!updating && !fullRenderPending) bindReadouts()
        libraryHeader.suppress(suppressed || showingAbout || sheet != null || anchoredMenu.active ||
            libraryDetailIsModal() || !NativeLibraryPinnedToolbar.hasHeader(items))
        if (suppressed) (scroll as? NativeLibraryPanelViewport)?.revokeBodyDismiss()
        onboardingHost?.refreshSlotInput()
        calibrationSlots.setDialInputAllowed(!suppressed)
        compressionSlot.suppress(suppressed)
        if (settingsSelectorSlots.hasMountedSelectors && route == "settings") {
            fieldsHost?.let { prepareSettingsSelectors(it) }
        }
        fun stillUncovered() = !controlsSuppressed && !closed && started && !awaitingPage &&
            handle == sceneHandle && fieldsHost === layer && items === publication && layer?.isAttachedToWindow == true
        if (!suppressed && stillUncovered()) {
            if (waiting != null && pendingEditors === waiting) {
                val entries = waiting.getBundle("fields")
                if (entries != null && entries.keySet().any { entries.getBundle(it)?.getBoolean("focused") == true })
                    restoreEditors(preserveLiveFocus = true)
            }
            // Restoring an entry may have created its own posted request or re-covered the Window.
            if (keyboard != null && restoreKeyboard === keyboard && stillUncovered()) showRestoredKeyboard()
        }
    }

    fun setFeedbackPlacement(route: String, suppressed: Boolean) {
        checkMain()
        if (closed) return
        feedbackPlacement = route
        feedbackSuppressed = suppressed
        if (suppressed) feedbackEvent = null
        renderFeedback()
    }

    fun setFeedbackSuppressed(suppressed: Boolean) {
        setControlsSuppressed(suppressed)
        if (closed) return
        feedbackPlacement = null
        feedbackSuppressed = suppressed
        if (suppressed) feedbackEvent = null
        renderFeedback()
    }

    fun showFeedback(event: FeedbackEvent?) {
        checkMain()
        if (closed) return
        feedbackEvent = event.takeIf { canShowFeedback }
        renderFeedback()
    }

    private fun renderFeedback() {
        if (canShowFeedback) feedback.bind(feedbackEvent, feedbackPlacement ?: route, dark)
        else feedback.reset()
    }

    private data class ViewportRestore(val route: String, val rows: List<String>, val index: Int, val offset: Int,
        val reveal: NativeLibraryRevealPlacement?, val ownsRoute: () -> Boolean)
    private var pendingPosition: ViewportRestore? = null
    private var measuredIncidentRows = emptyList<String>()
    private var libraryDetail: LibraryDetailTarget? = null
    private var renameLiveMount: NativeLibraryRenameMount? = null
    private val renameEditorSubmit: ((NativeLibraryRenameMount, String) -> Boolean)? =
        onRenameEditorSubmit?.let { submit ->
            { mount, draft ->
                val layer = fieldsHost
                if (renameLiveMount !== mount || !started || awaitingPage || closed || updating || fullRenderPending ||
                    drawingPreview || showingAbout || controlsSuppressed || route != "library" || handle == 0L ||
                    libraryDetail?.mode != LibraryDetailMode.RENAME || sheet != null || confirmation != null ||
                    anchoredMenu.active || layer == null || !layer.isAttachedToWindow || layer.parent !== surface ||
                    !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) false
                else {
                    val savedEditors = pendingEditors
                    val keyboard = restoreKeyboard
                    val accepted = submit(mount, draft)
                    if (accepted && renameLiveMount === mount && fieldsHost === layer) {
                        if (pendingEditors === savedEditors) pendingEditors = null
                        if (restoreKeyboard === keyboard) restoreKeyboard = null
                    }
                    accepted
                }
            }
        }
    private var renameFocus: NativeLibraryRenameFocus? = null
    private var spentRenameFocus: java.lang.ref.WeakReference<NativeLibraryRenameFocus>? = null
    private val resumeEditorFocus = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME && renameFocus != null) host.post { promoteRenameFocus() }
    }
    private val detailBackVisuals = NativeLibraryDetailBackVisuals<NativeLibraryDetailBackTarget>(::detailBackMount)
    private var creationReveal: NativeSettingsCreationReveal<QuickSettingsTileEditorTarget>? = null
    private var rowTops = emptyMap<String, Int>()

    private fun rowTop(id: String): Int? = rowTops[id]

    private val selectionToolbar = NativeLibrarySelectionToolbar<NativeItem>(
        open = { content, backdrop, fields -> RendererBridge.openConfigured(this@NativeReverbWindow, content, backdrop, fields, activity.classLoader, reverbWindowBindings) },
        present = { window, toolbar, width, height ->
            val previous = drawingPreview
            drawingPreview = true
            try {
                RendererBridge.presentWithCapture(window, encodePage("library", NativePage("", toolbar)), width, height,
                    host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                    host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, 0, null)
            } finally { drawingPreview = previous }
        }, close = RendererBridge::nativeClose)

    internal fun librarySelectionBackFrame(target: NativeLibrarySelectionBackTarget, active: Boolean, progress: Float, edge: Int) {
        checkMain()
        if (active) (scroll as? NativeLibraryPanelViewport)?.revokeBodyDismiss()
        val eligible = started && !closed && !awaitingPage && !showingAbout && route == "library" &&
            sheet == null && !anchoredMenu.active && selectionPublished
        selectionToolbar.frame(target, active, progress, edge, contentHost.takeIf { eligible })
    }

    internal fun libraryDetailBackFrame(target: NativeLibraryDetailBackTarget, active: Boolean, progress: Float, edge: Int) {
        checkMain()
        if (active) (scroll as? NativeLibraryPanelViewport)?.revokeBodyDismiss()
        detailBackVisuals.frame(target, active, progress, edge)
    }

    private fun detailBackMount(target: NativeLibraryDetailBackTarget): NativeLibraryDetailBackVisuals.Mount? {
        if (!started || closed || awaitingPage || route != "library" || showingAbout || sheet != null || anchoredMenu.active) return null
        val detail = libraryDetail ?: return null
        if (detail.key != target.rowKey || detail.mode != LibraryDetailMode.PLAYBACK) return null
        val fields = fieldsHost ?: return null
        val id = target.detail.id
        if (target.view.parent !== fields || target.view.tag != id || !target.view.isAttachedToWindow ||
            fields.findViewWithTag<View>(id) !== target.view) return null
        val model = catalog.model ?: return null
        val slot = model.itemRows[id] ?: return null
        if (model.slots.getOrNull(slot)?.id != target.rowKey + ".open") return null
        val scene = contentHost?.getChildAt(0) as? ViewGroup ?: return null
        val groups = scene.getChildAt(0) as? ViewGroup ?: return null
        val controls = scene.getChildAt(1) as? ViewGroup ?: return null
        return NativeLibraryDetailBackVisuals.Mount(fields, controls, groups, model.itemRows, slot)
    }

    internal fun viewportPosition(destination: String, rows: List<String>): IntArray? {
        if (destination == "incidents") {
            val viewport = scroll ?: return null
            if (!started || closed || showingAbout || awaitingPage || updating || !viewport.isLaidOut ||
                viewport.isLayoutRequested || host.isLayoutRequested || measuredIncidentRows != rows ||
                pendingPosition?.let { it.route == destination && it.rows == rows && it.ownsRoute() } == true) return null
        }
        pendingPosition?.takeIf { it.reveal == null && it.route == destination && it.rows == rows && it.ownsRoute() }?.let {
            return intArrayOf(it.index, it.offset)
        }
        if (route != destination || rows.isEmpty()) return null
        val scrollY = scroll?.scrollY ?: scrollPosition
        if (destination == "library") return catalog.position(rows, scrollY, "library.status" in rowTops)
        val first = rowTop(rows.first()) ?: return null
        val y = scrollY.toLong() + if (destination == "incidents") 0 else first
        val index = rows.indexOfLast { id -> rowTop(id)?.let { it <= y } == true }.coerceAtLeast(0)
        val offset = (y - (rowTop(rows[index]) ?: first)).coerceIn(0, Int.MAX_VALUE.toLong())
        return intArrayOf(index, offset.toInt())
    }

    internal fun restoreViewport(destination: String, rows: List<String>, index: Int, offset: Int,
                                 reveal: NativeLibraryRevealPlacement? = null,
                                 ownsRoute: () -> Boolean = { true }) {
        if (rows.isEmpty() || !ownsRoute() || reveal?.active == false) {
            reveal?.finish()
            return
        }
        if (destination == "library") catalog.cancelAnchor()
        if (pendingPosition?.reveal !== reveal) pendingPosition?.reveal?.finish()
        pendingPosition = ViewportRestore(destination, if (reveal != null) emptyList() else if (rows === catalog.model?.orderedIds) rows else rows.toList(),
            index.coerceIn(rows.indices), offset.coerceAtLeast(0), reveal, ownsRoute)
        scheduleViewportRestore()
    }

    private fun scheduleViewportRestore() {
        val request = pendingPosition ?: return
        val viewport = scroll ?: return
        if (route != request.route || showingAbout || !started || awaitingPage) return
        viewport.postOnAnimation {
            if (pendingPosition !== request || scroll !== viewport || route != request.route ||
                closed || !started || awaitingPage || showingAbout) return@postOnAnimation
            if (!request.ownsRoute() || request.reveal?.active == false) {
                request.reveal?.finish()
                pendingPosition = null
                requestLibraryWindow(viewport)
                return@postOnAnimation
            }
            if (request.route == "settings" && request.rows.any { id -> items.none { it.id == id } }) {
                // A removed section cannot retain a queued scroll until that ID happens to reappear.
                pendingPosition = null
                return@postOnAnimation
            }
            if (!viewport.isLaidOut || viewport.isLayoutRequested || host.isLayoutRequested) {
                scheduleViewportRestore()
                return@postOnAnimation
            }
            if (route == "incidents" && measuredIncidentRows != request.rows) return@postOnAnimation
            val target = if (request.reveal != null) {
                val top = catalog.measuredTop(request.reveal.rowId) ?: return@postOnAnimation
                if (top < 0) {
                    request.reveal.finish()
                    pendingPosition = null
                    requestLibraryWindow(viewport)
                    return@postOnAnimation
                }
                top
            } else if (route == "library") {
                catalog.restoreY(request.rows, request.index, request.offset, "library.status" in rowTops)
                    ?: return@postOnAnimation
            } else {
                val first = rowTop(request.rows.first()) ?: return@postOnAnimation
                val top = rowTop(request.rows[request.index]) ?: return@postOnAnimation
                val origin = if (route == "incidents" && (request.index != 0 || request.offset != 0)) 0 else first
                (top.toLong() - origin + request.offset).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            }
            viewport.scrollTo(0, target)
            if (pendingPosition === request) {
                request.reveal?.finish()
                pendingPosition = null
                requestLibraryWindow(viewport)
            }
        }
    }

    private var scrollPosition = 0
    private var updating = false
    private var drawingPreview = false
    private var fullRenderPending = false
    private var lastWidth = -1
    private var lastHeight = -1
    private var lastRtl: Boolean? = null
    private var lastFontScale = -1f
    private var lastIncidentLocales: android.os.LocaleList? = null
    private var lastDensity = -1f
    private fun needsLoadingMount() = route == "onboarding" && onboardingLoading?.mounted != true &&
        items.singleOrNull()?.kind == "onboarding-progress"

    private val mountLoadingAfterLayout = Runnable {
        if (needsLoadingMount()) render(false)
    }
    private val resized = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (needsLoadingMount() && hasHostArea()) {
            // The viewport's children have already been laid out. Mount the scene and spinner
            // after this traversal so adding them requests their first measure and layout.
            host.removeCallbacks(mountLoadingAfterLayout)
            host.post(mountLoadingAfterLayout)
        } else {
            render(false)
        }
    }
    private fun hasHostArea() = host.width > host.paddingLeft + host.paddingRight &&
        host.height > host.paddingTop + host.paddingBottom

    private val reconcileCapture = Runnable {
        if (started && !closed && !awaitingPage && !showingAbout && !updating && captureMeasure.measure(contentHost)) render(true)
    }
    private val captureLayout = android.view.ViewTreeObserver.OnGlobalLayoutListener {
        if (captureMeasure.bounds != null && !updating) {
            host.removeCallbacks(reconcileCapture)
            host.post(reconcileCapture)
        }
    }
    private val retireEmptyHost = Runnable {
        if (started && !closed && !hasHostArea() && (scroll != null || onboardingHost != null)) {
            release(lostSize = true)
        }
    }

    init {
        checkMain()
        activity.savedStateRegistry.registerSavedStateProvider(EDITOR_STATE) { snapshotEditors() ?: Bundle() }
        activity.savedStateRegistry.registerSavedStateProvider(NativeAboutBackdrop.KEY) {
            restoredBackdrop ?: NativeAboutBackdrop.save(if (showingAbout) currentPacket() else null, scroll?.scrollY ?: scrollPosition)
        }
        host.addOnLayoutChangeListener(resized)
        activity.lifecycle.addObserver(resumeEditorFocus)
        blobBinding.onBufferPose = bufferPose
    }

    fun setStarted(started: Boolean) {
        checkMain()
        if (closed || this.started == started) return
        this.started = started
        awaitingPage = true
        if (!started) {
            renameLiveMount = null
            clearCoveredHomeRangePreview()
            creationReveal?.cancel()
            creationReveal = null
            pendingPosition?.takeIf { it.reveal != null }?.let {
                it.reveal?.finish()
                pendingPosition = null
            }
            renameFocus?.let { spentRenameFocus = java.lang.ref.WeakReference(it) }
            renameFocus = null
            feedbackEvent = null
            release()
            if (showingAbout && packet != null) restoredBackdrop = NativeAboutBackdrop.save(currentPacket(), scrollPosition)
            packet = null
            packetNeedsEncoding = false
            items = ArrayList()
            homeCaptureSummary = null
            homeFilledReadouts = false
            homeFilledReadoutIcon = false
            sheet = null
            libraryDetail = null
            libraryInfo = null
            durationDraft = null
            onboardingModel = null
            catalog.publish(null)
            rowTops = emptyMap()
            measuredIncidentRows = emptyList()
        }
    }

    fun setDark(dark: Boolean) {
        checkMain()
        if (closed || this.dark == dark) return
        // Keep the original row, popup panel and keyboard focus through a palette change.
        val viewport = scroll
        val keepSettingsControls = route == "settings" && (settingsDurationSlots.hasMountedWheels ||
            compressionSlot.mounted || settingsSelectorSlots.hasMountedSelectors)
        val pager = onboardingHost
        if (pager != null && onboardingModel != null) {
            (pager.context as ContextThemeWrapper).setTheme(
                if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        } else if (viewport != null && (route == "library" || keepSettingsControls)) {
            // These controls own the current physical gesture. Retheme the attached widget
            // context and rebind faces in place; the dropdown constructs a themed ChoiceStyle.
            if (keepSettingsControls) dropdownSlots.clear()
            (viewport.context as ContextThemeWrapper).setTheme(
                if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
            mountedContextDark = dark
        } else if (!anchoredMenu.active) release()
        this.dark = dark
        renderFeedback()
        render(true)
    }

    fun present(route: String, page: NativePage) {
        checkMain()
        check(!closed)
        if (route != "home" || page.sheet != null || page.anchoredMenu != null) savingDisposition.clear()
        if (route != "about" && (route != "onboarding" || page.items.none { it.kind == "onboarding-progress" })) {
            retireOnboardingLoading()
        }
        homeRange?.let { view ->
            if (route != "home" || page.sheet != null ||
                page.items.none { it.kind == "library-range" && it.id == view.tag }) detachHomeRange()
        }
        // The old view can still be attached until the new page is laid out.
        val publishedFit = if (route == "settings") page.items.firstOrNull { it.kind == "settings-clearance" } else null
        if (publishedFit == null) calibrationSlots.clearDial()
        else if (!publishedFit.enabled || page.sheet != null || page.anchoredMenu != null) {
            calibrationSlots.disableDial(publishedFit, dark)
        }
        val reveal = page.settingsCreationReveal.takeIf { route == "settings" && page.sheet == null && page.anchoredMenu == null }
        val revealChanged = creationReveal !== reveal
        if (revealChanged) {
            creationReveal?.cancel()
            creationReveal = reveal
        }
        if (route != "library" || page.sheet != null || page.anchoredMenu != null) releaseReadouts()
        val firstPresentation = awaitingPage
        if (started) awaitingPage = false
        val backdrop = if (route == "about" && packet == null) restoreNativeAboutBackdrop(restoredBackdrop) else null
        restoredBackdrop = null
        if (route == "about" && packet == null && backdrop != null) {
            // The saved backdrop has display values only. The caller supplies verified editor keys on return.
            present(backdrop.route, backdrop.page.copy(editorsReady = false))
            scrollPosition = backdrop.scroll
            scroll?.let { viewport ->
                viewport.post { if (showingAbout && scroll === viewport) viewport.scrollTo(0, backdrop.scroll) }
            }
        }
        // All drafts publish the same duration action ID. Their waveform ID owns the live wheel.
        val nextDraft = if (route == "home" && page.sheet == null && page.anchoredMenu == null &&
            page.items.any { it.kind == "home-duration" && it.durationWheel != null }) {
            page.items.firstOrNull { it.kind == "library-range" }?.id
        } else null
        if (durationDraft != nextDraft) {
            releaseDurationWheel()
            durationDraft = nextDraft
        }
        selectionPublished = route == "library" && page.sheet == null && page.anchoredMenu == null &&
            page.items.any { it.id == "library.selection.count" }
        if (!selectionPublished) selectionToolbar.clear()
        val previousInfo = libraryInfo
        libraryDetail = page.detailTarget.takeIf { route == "library" && page.sheet == null }
        libraryHeader.suppress(controlsSuppressed || route != "library" || page.sheet != null ||
            page.anchoredMenu != null || libraryDetailIsModal() || !NativeLibraryPinnedToolbar.hasHeader(page.items))
        if (route != "library" || page.sheet != null || page.anchoredMenu != null || libraryDetailIsModal()) {
            (scroll as? NativeLibraryPanelViewport)?.revokeBodyDismiss()
            (scroll as? NativeLibraryRefreshViewport)?.bindRefresh(false, null)
        }
        libraryInfo = page.libraryInfo.takeIf { libraryDetail?.mode == LibraryDetailMode.INFO && page.anchoredMenu == null }
        if (libraryInfo !== previousInfo || libraryInfo == null) {
            infoGeometry = null
            infoPanel.clear()
        }
        val intent = page.libraryRenameFocus.takeIf { libraryDetail?.mode == LibraryDetailMode.RENAME &&
            page.anchoredMenu == null && route == "library" }
        renameFocus = intent?.takeUnless { it === spentRenameFocus?.get() }
        if (intent == null) spentRenameFocus = null
        if (renameFocus != null) host.post { promoteRenameFocus() }
        if (libraryDetail?.mode != LibraryDetailMode.PLAYBACK || page.anchoredMenu != null) detailBackVisuals.clear()
        (scroll as? NativeCatalogScrollView)?.detailReveal?.update(libraryDetail)
        val aboutChanged = showingAbout != (route == "about")
        if (aboutChanged && route == "about") pendingEditors = snapshotEditors()
        showingAbout = route == "about"
        val nextRenameMount = page.renameLiveMount.takeIf {
            route == "library" && libraryDetail?.mode == LibraryDetailMode.RENAME && page.anchoredMenu == null
        }
        val renameMountChanged = renameLiveMount !== nextRenameMount
        if (renameMountChanged && renameLiveMount != null) {
            renameLiveMount = null
            // About keeps the underlying shell for display, not as a live input owner.
            fieldsHost?.let(NativeLibraryRenameField::cover)
        }
        val selectingIncidents = route == "incidents" && page.incidentSelecting
        val incidentModeChanged = incidentSelecting != selectingIncidents
        incidentSelecting = selectingIncidents
        val menu = page.anchoredMenu.takeIf { !showingAbout && page.sheet == null && !selectingIncidents }
        val menuChanged = anchoredMenu.publish(route, menu)
        // An unconsumed trigger can outlive a null publication on the same route.
        if (selectingIncidents && incidentModeChanged && !menuChanged) anchoredMenu.close()
        if (menu == null && !showingAbout && handle != 0L && mountedContextDark != dark) release()
        if (route != "settings" && !showingAbout) dropdownSlots.clear()
        libraryShowsUndo = route == "library" && page.items.any { it.id.endsWith(".undo") }
        feedbackRouteAllowed = page.sheet == null && menu == null && route != "onboarding" && route != "about"
        if (!feedbackRouteAllowed || (feedbackPlacement == null && libraryShowsUndo)) showFeedback(null)
        // The About owner mounts a separate modal window over the last activity scene.
        if (showingAbout) {
            homeCaptureSummary = null
            if (savedFace != null) withdrawSavedFace()
            onboardingHost?.refreshSlotInput()
            if (aboutChanged) trimButtons.cover()
            pendingPosition?.takeIf { it.reveal != null && !it.ownsRoute() }?.let {
                it.reveal?.finish()
                pendingPosition = null
            }
            fineSeek.clear()
            tileRows.clear()
            (scroll as? NativeLibraryRefreshViewport)?.bindRefresh(false, null)
            dismissConfirmation()
            sheet = null
            if (firstPresentation || (aboutChanged && this.route == "settings")) render(true)
            return
        }
        if (route == "settings") settingsDurationSlots.retain(page.items) else {
            settingsDurationSlots.clear()
            settingsSelectorSlots.clear()
        }
        val nextPager = page.onboardingPager.takeIf { route == "onboarding" }
        if ((onboardingModel == null) != (nextPager == null)) release()
        onboardingModel = nextPager
        settingsPublication = page.takeIf { route == "settings" }
        if (route == "settings") {
            val wasVisible = compressionExpansion.targetVisible
            compressionExpansion.bind(page, "flac")
            val visual = compressionExpansion.visualPage(page)
            compressionSlot.retain(visual.items.firstOrNull { it.kind == "compression-slider" },
                page.sheet != null || page.anchoredMenu != null || visual !== page,
                reversing = !wasVisible && compressionExpansion.targetVisible)
        } else {
            compressionExpansion.reset()
            compressionSlot.close()
            submittedCompressionItem = null
        }
        val catalogChanged = catalog.publish(page.libraryWindow)
        val filledReadouts = route == "home" && page.homeRestingBlob == HomeRestingBlob.FILLED
        val filledIcon = filledReadouts && page.homeFilledReadoutIcon
        val previousProgress = sheet?.clearProgress
        val nextProgress = page.sheet?.clearProgress
        val sameProgressOwner = previousProgress?.owner === nextProgress?.owner &&
            previousProgress?.operationId == nextProgress?.operationId
        val refreshProgress = route == "home" && confirmation != null && !fullRenderPending && !updating &&
            previousProgress != null && nextProgress != null && sameProgressOwner
        val saved = if (started) passiveCaptureSummary(route, page) else null
        val sameSaved = saved === homeCaptureSummary && !placingSavedFace &&
            (saved == null || controlsSuppressed || savedFace != null)
        val sameScene = sameSaved && homeFilledReadouts == filledReadouts && homeFilledReadoutIcon == filledIcon &&
            !renameMountChanged && !incidentModeChanged && !revealChanged && libraryInfo === previousInfo &&
            !menuChanged && !aboutChanged && !catalogChanged &&
            handle != 0L && !firstPresentation && packet != null && this.route == route &&
            title == page.title && editorsReady == page.editorsReady && sameProgressOwner &&
            (sheet == page.sheet || refreshProgress)
        if (sameScene && items == page.items) {
            if (refreshProgress && sheet != page.sheet) {
                sheet = page.sheet
                bindConfirmation()
            }
            bindLibraryRefresh()
            if (libraryInfo != null) bindVisibleInfo()
            return
        }
        if (sameScene && !fullRenderPending && route == "library" && page.libraryWindow != null && bindSaveProgress(page.items)) {
            packetNeedsEncoding = true
            progressPacketPending = true
            return
        }
        if (pendingEditors?.getString("route") != route) pendingEditors = null
        if (this.route != route) {
            dismissConfirmation()
            restoreKeyboard = null
            rowTops = emptyMap()
            if (pendingPosition?.route != route) {
                pendingPosition?.reveal?.finish()
                pendingPosition = null
            }
            scrollPosition = 0
            scroll?.scrollTo(0, 0)
        }
        if (page.sheet != null && sheet == null && this.route == route) pendingEditors = snapshotEditors()
        if (placingSavedFace || saved == null && savedFace != null) withdrawSavedFace()
        homeCaptureSummary = saved
        this.route = route
        renameLiveMount = nextRenameMount
        sheet = page.sheet
        renderFeedback()
        title = page.title
        rangeLayoutKey = rangeKey(route, page.items)
        items = ArrayList(page.items)
        homeFilledReadouts = filledReadouts
        homeFilledReadoutIcon = filledIcon
        editorsReady = page.editorsReady
        packet = encodeReverbPage(route, page.title, page.items, live = true)
        packetNeedsEncoding = false
        render(true)
    }

    private fun matchesMountedSettings(page: NativePage): Boolean {
        if (route != "settings" || showingAbout || awaitingPage || updating || title != page.title ||
            sheet != page.sheet || items.size != page.items.size) return false
        return items.indices.all { index ->
            val live = items[index]
            val next = page.items[index]
            if (live == next) return@all true
            // The screen republishes duration callbacks on page(). Only the same editor and
            // visible model may lend a scrolled, or still settling, wheel to this picture.
            val current = live.settingsDuration ?: return@all false
            val requested = next.settingsDuration ?: return@all false
            current.interaction === requested.interaction && current.revision == requested.revision &&
                current.seconds == requested.seconds && current.maximum == requested.maximum &&
                live.copy(settingsDuration = requested) == next
        }
    }

    // Store draw commands and display values only. The Home screen remains the sole owner
    // of the draft, waveform and input callbacks while a notification covers it.
    private data class RangePictureKey(
        val boundsInWindow: android.graphics.Rect, val padding: android.graphics.Rect,
        val insets: androidx.core.graphics.Insets?, val dark: Boolean,
        val direction: Int, val configuration: Configuration, val title: String, val rows: List<RangePictureRow>,
    )
    private data class RangePictureRow(val id: String, val label: String, val value: String, val kind: String,
        val enabled: Boolean, val checked: Boolean, val seconds: Double?, val maximum: Double?, val timelineSeconds: Float?)
    private data class CoveredRange(val key: RangePictureKey, val picture: android.graphics.Picture)
    private var coveredHomeRange: CoveredRange? = null

    private fun rangePictureKey(page: NativePage): RangePictureKey {
        val origin = IntArray(2)
        host.getLocationInWindow(origin)
        val bounds = android.graphics.Rect(origin[0], origin[1], origin[0] + host.width, origin[1] + host.height)
        val insets = ViewCompat.getRootWindowInsets(host)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        return RangePictureKey(bounds, android.graphics.Rect(host.paddingLeft, host.paddingTop, host.paddingRight, host.paddingBottom),
            insets, dark, host.layoutDirection, Configuration(host.resources.configuration), page.title,
            page.items.map { RangePictureRow(it.id, it.label, it.value, it.kind, it.enabled, it.checked,
                it.durationWheel?.seconds, it.durationWheel?.maximum, it.fineSeek?.durationSeconds) })
    }

    private fun recordMountedRange(id: String): android.graphics.Picture? {
        val footer = rangeFooter?.takeIf { it.draft == id } ?: return null
        val viewport = scroll ?: return null
        if (!started || closed || !hasHostArea() || !viewport.isAttachedToWindow || !viewport.isLaidOut ||
            !footer.isAttachedToWindow || !footer.isLaidOut) return null
        return android.graphics.Picture().apply {
            val canvas = beginRecording(host.width, host.height)
            try {
                for (child in arrayOf<View>(viewport, footer)) {
                    val save = canvas.save()
                    try {
                        canvas.translate(child.left.toFloat(), child.top.toFloat())
                        canvas.clipRect(0, 0, child.width, child.height)
                        canvas.translate(-child.scrollX.toFloat(), -child.scrollY.toFloat())
                        child.draw(canvas)
                    } finally { canvas.restoreToCount(save) }
                }
            } finally { endRecording() }
        }
    }

    fun captureCoveredHomeRange(page: NativePage) {
        checkMain()
        clearCoveredHomeRangePreview()
        val wave = homeRange ?: return
        val id = page.items.singleOrNull { it.kind == "library-range" }?.id ?: return
        if (route != "home" || showingAbout || awaitingPage || sheet != null || page.sheet != null || rangeLayoutKey != id ||
            wave.tag != id || wave.parent !== fieldsHost || !wave.isAttachedToWindow || !wave.isLaidOut ||
            lastWidth <= 0 || lastHeight <= 0 || host.isLayoutRequested) return
        val key = rangePictureKey(page)
        if (key != rangePictureKey(NativePage(title, items))) return
        val picture = recordMountedRange(id) ?: return
        coveredHomeRange = CoveredRange(key, picture)
    }

    fun clearCoveredHomeRangePreview() {
        checkMain()
        coveredHomeRange = null
    }

    /** Record an inert preview using the same JNI layout and paint path as the live scene. */
    fun motionPreview(route: String, page: NativePage): android.graphics.Picture? {
        val width = host.width
        val height = host.height
        if (!started || closed || width <= 0 || height <= 0) return null
        val sameSettings = route == "settings" && matchesMountedSettings(page)
        if (sameSettings) {
            val viewport = scroll
            if (viewport != null && viewport.isLaidOut && !viewport.isLayoutRequested) {
                // Use the live scrollbar position, pinned toolbar, sampled progress and wheel faces.
                return android.graphics.Picture().apply {
                    val canvas = beginRecording(width, height)
                    try {
                        canvas.clipRect(viewport.left, viewport.top, viewport.right, viewport.bottom)
                        canvas.translate((viewport.left - viewport.scrollX).toFloat(), (viewport.top - viewport.scrollY).toFloat())
                        viewport.draw(canvas)
                    } finally { endRecording() }
                }
            }
        }
        val range = rangeKey(route, page.items)
        if (range != null) {
            if (this.route == "home") return recordMountedRange(range)
            val cached = coveredHomeRange ?: return null
            if (this.route != "library" || showingAbout || awaitingPage || sheet != null ||
                page.sheet != null || cached.key != rangePictureKey(page)) return null
            return cached.picture
        }
        if (route == "onboarding" && page.onboardingPager != null) {
            onboardingHost?.let { surface ->
                val picture = android.graphics.Picture()
                val canvas = picture.beginRecording(width, height)
                try { surface.draw(canvas) } finally { picture.endRecording() }
                return picture
            }
        }
        // A detached render for a different owner uses only its own target state.
        val useLiveExpansion = sameSettings && page.items.any { it.id == "flac" }
        val visual = if (useLiveExpansion) compressionExpansion.visualPage(page) else page
        val previewCaptureMeasure = if (route == "home" && visual.items.any { it.id.startsWith("home.capture.") })
            NativeCaptureControlMeasure(captureMeasure.style) else null
        val previewDark = dark
        val previewDensity = host.resources.displayMetrics.density
        val previewRtl = host.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val previewFontScale = host.resources.configuration.fontScale
        val previewContext = if (route == "settings") themedContext() else host.context
        val layers = FrameLayout(previewContext)
        val content = FrameLayout(previewContext)
        val fields = RecordingSummaryPlane(
            previewContext, inert = true,
            audioFileId = R.drawable.reverb_icon_audio_file, playId = R.drawable.reverb_icon_play,
            openPlayerLabelId = R.string.recording_open_player, openOptionsLabelId = R.string.open_options,
            selectLabelId = R.string.recording_select, deselectLabelId = R.string.recording_deselect,
        ) { reverbTypography }
            .also(RangeViewSlots::markPreview)
        val settingsPreview = if (route == "settings") NativeSettingsPreviewFaces(
            fields, ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources,
            R.string.compression_faster, R.string.compression_smaller, reverbTypography,
        ) else null
        val previewTiles = if (route == "settings" && visual.items.any { it.tileRow != null }) settingsTileRows(null) else null
        val previewSelectors = if (route == "settings") NativeSettingsSelectorSlots(settingsGeometry.selectors, reverbSettingsSelectorResources) else null
        layers.layoutDirection = host.layoutDirection
        val previewTileSection = if (route == "settings") {
            fields.layoutDirection = layers.layoutDirection
            newTileSection(fields, layers.layoutDirection)
        } else null
        val previewRecordingSection = if (route == "settings") NativeSettingsRecordingSection(previewContext).also { section ->
            section.layoutDirection = layers.layoutDirection
            section.nativePane.layoutDirection = layers.layoutDirection
            section.fieldPane.layoutDirection = layers.layoutDirection
            fields.addView(section, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT))
        } else null
        layers.addView(content)
        layers.addView(fields)
        val ownerItems = items
        val ownerHandle = handle
        val ownerRoute = this.route
        val ownerPass = validationPass
        val ownerFields = fieldsHost
        val ownerContent = contentHost
        val ownerLayers = surface
        val ownerScroll = scroll
        val ownerAwaiting = awaitingPage
        val ownerCovered = showingAbout
        ReverbAndroidRuntime.ensureLoaded()
        val temporary = RendererBridge.openConfigured(this@NativeReverbWindow, content, layers, fields, activity.classLoader, reverbWindowBindings)
        var ownedPreviewTrim: NativeLibraryTrimButtons? = null
        var ownedPreviewCatalog: NativeLibraryWindowHost? = null
        val wasUpdating = updating
        val wasDrawingPreview = drawingPreview
        val previewUpdatingPass = updatingPass
        var previewFailure: Throwable? = null
        updating = true
        drawingPreview = true
        var previewSaved: NativeHomeSavedSummary? = null
        var previewTileDuration: java.io.Closeable? = null
        var previewRecordingDuration: java.io.Closeable? = null
        fun ownsPreviewScene() = started && !closed && drawingPreview && updating &&
            validationPass == ownerPass && items === ownerItems && handle == ownerHandle && this.route == ownerRoute &&
            fieldsHost === ownerFields && contentHost === ownerContent && surface === ownerLayers && scroll === ownerScroll &&
            awaitingPage == ownerAwaiting && showingAbout == ownerCovered && content.parent === layers && fields.parent === layers &&
            host.width == width && host.height == height && dark == previewDark &&
            host.resources.displayMetrics.density == previewDensity && host.resources.configuration.fontScale == previewFontScale &&
            (host.layoutDirection == View.LAYOUT_DIRECTION_RTL) == previewRtl
        try {
            // Record every successfully constructed owner inside the returned-handle scope.
            // Constructor/binding failure must still reach the one original native close.
            val previewTrim = if (route == "library") NativeLibraryTrimButtons(reverbTypography, null)
                .also { ownedPreviewTrim = it } else null
            val previewHeading = if (previewTrim != null)
                NativeLibraryTrimHeading(R.drawable.reverb_icon_content_cut, trimStyle) else null
            val previewCatalog = NativeLibraryWindowHost().also { ownedPreviewCatalog = it }
            if (previewRecordingSection != null) {
                if (!ownsPreviewScene()) return null
                previewRecordingSection.attachToWindow(temporary)
                if (!ownsPreviewScene()) return null
            }
            if (previewTileSection != null) {
                RendererBridge.attachSettingsTileSection(temporary, previewTileSection, previewTileSection.nativePane)
                previewSelectors?.prepare(fields, visual.items, dark, interactive = false, tileLayer = previewTileSection.fieldPane)
            }
            previewCatalog.publish(page.libraryWindow)
            previewTrim?.prepare(fields, visual.items, dark, true)
            val rename = NativeLibraryRenameField.prepare(fields, visual.items, previewCatalog.model != null, dark, null, reverbTypography)
            val naturalHeight = if (route == "settings" || route == "onboarding") {
                compressionMeasure.height(previewContext, visual.items, width, layers.layoutDirection, dark)
            } else 0
            val compressionHeightPx = if (useLiveExpansion) compressionExpansion.previewHeight(naturalHeight) else naturalHeight
            val rtl = host.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val fontScale = host.resources.configuration.fontScale
            fun presentPreview(bytes: ByteArray?, captureWords: IntArray? = presentMeasurementRequest(route)) =
                if (previewCatalog.model == null)
                    RendererBridge.presentWithCapture(temporary, bytes, width, height, previewDensity, previewDark,
                        rtl, fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx,
                        captureWords)
                else fields.presentRecordingSummaries(if (route == "library") visual.items else emptyList()) {
                    LibraryWindowBridge.presentWithTrim(temporary, bytes, width, height, previewDensity, previewDark,
                        rtl, fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx,
                        0, height, previewHeading)
                }
            val payload = previewCatalog.packet(encodePage(route, visual), visual.items)
            var geometry = if (previewCaptureMeasure != null && previewCatalog.model == null) {
                previewCaptureMeasure.presentMeasuredCapture(content, visual.items, payload,
                    stillCurrent = {
                        started && !closed && updating && drawingPreview && content.parent === layers &&
                            fields.parent === layers && host.width == width && host.height == height &&
                            dark == previewDark && (host.layoutDirection == View.LAYOUT_DIRECTION_RTL) == rtl &&
                            host.resources.displayMetrics.density == previewDensity &&
                            host.resources.configuration.fontScale == fontScale
                    },
                    present = { bytes, words -> presentPreview(bytes, words) }) ?: return null
            } else presentPreview(payload)
            if (previewCaptureMeasure != null && visual.sheet == null) {
                visual.homeRestingBlob?.let { face ->
                    placeRestingHomePreviewBlob(layers, content, visual.items, geometry, width, height, previewDark,
                        face.full, face.visuallyEnabled, previewCaptureMeasure.takeIf { visual.homeFilledReadoutIcon },
                        R.drawable.reverb_icon_check, R.string.buffer_filled)
                }
            }
            if (previewTileSection != null) {
                val rows = previewTiles?.prepare(previewTileSection.fieldPane, visual.items, geometry,
                    interactive = false, dark = dark) ?: headingOnlyTileRefit(visual.items, geometry)
                if (rows != null) geometry = RendererBridge.refitSettingsTiles(temporary, width, height,
                    host.resources.displayMetrics.density, dark, rtl, fontScale, settingsGeometry.clearanceWidthDp,
                    settingsGeometry.tileGutterDp, compressionHeightPx, rows)
            }
            if (route == "incidents") {
                val heights = NativeIncidentDetailMeasure.changedHeights(visual.items, content, geometry)
                if (heights != null) geometry = RendererBridge.refitIncidentDetails(
                    temporary, width, height, host.resources.displayMetrics.density, dark, rtl, fontScale,
                    settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx, heights)
            }
            if (previewHeading != null) geometry = previewHeading.place(content, visual.items, geometry,
                trimAppearance, dark, layers.layoutDirection == View.LAYOUT_DIRECTION_RTL, previewCatalog.model?.itemRows) { presentPreview(null) }
            // Only the final genuine ordinary/refitted output may identify the Recording partition.
            val recordingReceipt = if (previewRecordingSection != null) {
                if (!ownsPreviewScene()) return null
                val receipt = NativeSettingsRecordingReceipt.read(temporary, visual.items, geometry, IntArray(7))
                if (!ownsPreviewScene() || !previewRecordingSection.ownsPreviewRows(fields, receipt)) return null
                receipt
            } else null
            if (previewTileSection != null) {
                previewTileSection.placeFromGeometry(visual.items, geometry, dark)
                val position = previewTileSection.layoutParams as FrameLayout.LayoutParams
                previewSelectors?.place(visual.items, geometry, tileOriginX = position.leftMargin, tileOriginY = position.topMargin)
                previewTiles?.bind(previewTileSection.fieldPane, visual.items, geometry,
                    originX = position.leftMargin, originY = position.topMargin)
                if (previewTileSection.visibility == View.VISIBLE) {
                    previewTileDuration = settingsDurationSlots.mountTilePreview(previewTileSection.fieldPane, visual.items, geometry,
                        dark, layers.layoutDirection, originX = position.leftMargin, originY = position.topMargin)
                }
            }
            passiveCaptureSummary(route, visual)?.takeIf { previewCaptureMeasure != null }?.let { data ->
                val bodyTop = savedBodyTop(geometry, visual.items, height) ?: return null
                if (!started || closed || !drawingPreview || fields.parent !== layers ||
                    host.width != width || host.height != height || dark != previewDark) return null
                val face = newSavedFace(fields)
                previewSaved = face
                face.place(fields, data, width, height, bodyTop, previewDark, rtl, true)
            }
            settingsPreview?.placeRecording(visual.items, geometry, dark,
                if (useLiveExpansion) compressionExpansion.alpha else 1f, recordingReceipt, previewRecordingSection)
            if (recordingReceipt != null) {
                val section = checkNotNull(previewRecordingSection)
                if (!ownsPreviewScene()) return null
                previewRecordingDuration = settingsDurationSlots.mountRecordingPreview(section.fieldPane, visual.items, geometry,
                    recordingReceipt, previewDark, layers.layoutDirection)
                if (!ownsPreviewScene() || !section.placePreview(recordingReceipt, previewDark)) return null
                if (!checkNotNull(settingsPreview).bindRecordingTextSurface(section, recordingReceipt) || !ownsPreviewScene()) return null
            }
            rename?.place(visual.items, geometry)
            previewTrim?.place(visual.items, geometry)
            layers.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            layers.layout(0, 0, width, height)
            if (previewRecordingSection != null && (!ownsPreviewScene() || !previewRecordingSection.ownsPreviewRows(fields, recordingReceipt) ||
                recordingReceipt != null && !previewRecordingSection.ownsPreviewAutoStartDivider(recordingReceipt))) return null
            if (route == "home" || route == "library") {
                generateSequence(host.parent) { it.parent }.filterIsInstance<NativeScreenMotion>()
                    .firstOrNull()?.prepareLibraryGlyphPreview(route, layers)
            }
            return android.graphics.Picture().apply {
                val canvas = beginRecording(width, height)
                try {
                    layers.draw(canvas)
                    if (route == "settings") {
                        settingsDurationSlots.drawPreviewOutsideRecording(canvas, previewContext, visual.items, geometry, dark,
                            layers.layoutDirection, skipTile = true, recording = recordingReceipt)
                    }
                    if (route == "home" || route == "library") drawRangeControlsPreview(canvas, route, page, geometry)
                } finally { endRecording() }
                if (previewRecordingSection != null && (!ownsPreviewScene() || !previewRecordingSection.ownsPreviewRows(fields, recordingReceipt) ||
                recordingReceipt != null && !previewRecordingSection.ownsPreviewAutoStartDivider(recordingReceipt))) return null
            }
        } catch (failure: Throwable) {
            previewFailure = failure
            throw failure
        } finally {
            // One attempted drain, no retry/rollback/close certificate. The existing shared
            // inline primitive retains the first failure and appends later distinct failures.
            var failure = previewFailure
            failure = closePreservingPrimaryFailure(failure) { previewRecordingSection?.stopPreviewAutoStartDivider() }
            failure = closePreservingPrimaryFailure(failure) { previewRecordingSection?.retirePreviewTextSurface() }
            failure = closePreservingPrimaryFailure(failure) { previewRecordingSection?.stopPalette() }
            failure = closePreservingPrimaryFailure(failure) { previewSaved?.clear() }
            failure = closePreservingPrimaryFailure(failure) { ownedPreviewCatalog?.reset() }
            failure = closePreservingPrimaryFailure(failure) {
                fields.closeRecordingSummaryScene { RendererBridge.nativeClose(temporary) }
            }
            failure = closePreservingPrimaryFailure(failure) {
                // A throwing currentness getter cannot strand this preview's paint flags.
                // A superseding pass still owns its own updating flag.
                var restoreUpdating = false
                try { restoreUpdating = wasUpdating && ownsPreviewScene() } finally {
                    drawingPreview = wasDrawingPreview
                    if (updatingPass == previewUpdatingPass) updating = restoreUpdating
                }
            }
            failure = closePreservingPrimaryFailure(failure) { previewRecordingDuration?.close() }
            failure = closePreservingPrimaryFailure(failure) { previewTileDuration?.close() }
            failure = closePreservingPrimaryFailure(failure) { previewTiles?.clear() }
            failure = closePreservingPrimaryFailure(failure) { previewSelectors?.clear() }
            failure = closePreservingPrimaryFailure(failure) { settingsPreview?.close() }
            failure = closePreservingPrimaryFailure(failure) { ownedPreviewTrim?.clear() }
            failure = closePreservingPrimaryFailure(failure) { previewRecordingSection?.releasePreviewAutoStartDivider() }
            val terminalFailure = failure
            if (previewFailure == null && terminalFailure != null) throw terminalFailure
        }
    }

    private fun currentPacket(): ByteArray? {
        if (packetNeedsEncoding) {
            packet = encodeReverbPage(route, title, items, live = true)
            packetNeedsEncoding = false
        }
        return packet
    }

    private fun encodePage(route: String, page: NativePage) =
        encodeReverbPage(route, page.title, page.items, live = false)

    private fun themedContext() = ContextThemeWrapper(activity, if (dark) android.R.style.Theme_Material_NoActionBar
        else android.R.style.Theme_Material_Light_NoActionBar)

    private fun libraryDetailIsModal() = libraryDetail?.mode == LibraryDetailMode.RENAME ||
        libraryDetail?.mode == LibraryDetailMode.INFO

    private fun attach() {
        ReverbAndroidRuntime.ensureLoaded()
        mountedContextDark = dark
        val context = themedContext()
        val viewport = object : NativeLibraryRefreshViewport(context, R.string.template_percent, R.string.in_progress,
            admitsDismiss = {
                this === scroll && isAttachedToWindow && isShown && windowVisibility == View.VISIBLE &&
                    hasWindowFocus() && hasHostArea() && height > 0 && started && !closed && !updating &&
                    !awaitingPage && !controlsSuppressed && route == "library" &&
                    !showingAbout && sheet == null && !anchoredMenu.active && !libraryDetailIsModal() &&
                    (if (didDismissLibrary != null) admitsLibraryBodyDismiss()
                     else items.any { it.id == "nav:back" && it.enabled })
            },
            dismiss = { if (didDismissLibrary != null) didDismissLibrary.invoke() else dispatch("nav:back", "") },
        ) {
            override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
                super.onScrollChanged(l, t, oldl, oldt)
                if (scroll === this) libraryHeader.scrollChanged()
                if (scroll === this && route == "settings" && !updating && t != oldt) creationReveal?.cancel()
                requestLibraryWindow(this)
                if (!updating) bindVisibleInfo()
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                post {
                    if (scroll === this) {
                        bindLibraryRefresh()
                        bindVisibleInfo()
                    }
                }
            }

            override fun onDetachedFromWindow() {
                if (scroll === this) {
                    cancelDeferredEditorRestore()
                    infoPanel.clear()
                }
                super.onDetachedFromWindow()
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus && scroll === this && started && !awaitingPage && !updating) {
                    bindLibraryRefresh()
                    restoreEditors()
                    promoteRenameFocus()
                    showRestoredKeyboard()
                    if (scroll === this && !updating && !fullRenderPending) {
                        val mount = committedTrimReadout
                        val readout = readoutOwner
                        if (mount != null && readout != null) publishCommittedTrimKeys(mount, readout)
                    }
                }
                else if (!hasWindowFocus && scroll === this) {
                    feedbackEvent = null
                    feedback.reset()
                }
            }

            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                post { if (scroll === this) render(true) }
            }

            override fun onRtlPropertiesChanged(layoutDirection: Int) {
                super.onRtlPropertiesChanged(layoutDirection)
                post { if (scroll === this) render(false) }
            }
        }.apply {
            isFillViewport = true
            onUserScroll = {
                if (started && !closed && !updating && !awaitingPage && !showingAbout &&
                    sheet == null && route == "library" && scroll === this) {
                    catalog.cancelAnchor()
                    pendingPosition?.takeIf { it.reveal != null }?.let {
                        it.reveal?.finish()
                        pendingPosition = null
                        requestLibraryWindow(this)
                    }
                    catalog.model?.onUserScroll?.invoke()
                }
            }
        }
        val layers = FrameLayout(context)
        val content = object : TrimTimestampContent(context) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                // TextView.setHeight requests a traversal even if the enclosing row stays the same size.
                captureLayout.onGlobalLayout()
            }
        }
        val inputLayer = RecordingSummaryPlane(
            context, inert = false,
            audioFileId = R.drawable.reverb_icon_audio_file, playId = R.drawable.reverb_icon_play,
            openPlayerLabelId = R.string.recording_open_player, openOptionsLabelId = R.string.open_options,
            selectLabelId = R.string.recording_select, deselectLabelId = R.string.recording_deselect,
        ) { reverbTypography }
        layers.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        layers.addView(inputLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        viewport.addView(layers, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        handle = RendererBridge.openConfigured(this@NativeReverbWindow, content, layers, inputLayer, activity.classLoader, reverbWindowBindings)
        contentHost = content
        fieldsHost = inputLayer
        surface = layers
        viewport.viewTreeObserver.addOnGlobalLayoutListener(captureLayout)
        viewport.addOnLayoutChangeListener(resized)
        scroll = viewport
        host.addView(viewport, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        // A cold page may first acquire an area inside the host's layout callback.
        // The host can finish that traversal without measuring the child it just added.
        if (host.isAttachedToWindow) host.post {
            if (scroll === viewport && started && !closed && !awaitingPage && hasHostArea() &&
                viewport.isLayoutRequested && (viewport.width == 0 || viewport.height == 0)) {
                host.requestLayout()
            }
        }
        val position = scrollPosition
        if (position > 0) viewport.post { if (scroll === viewport) viewport.scrollTo(0, position) }
    }

    private fun bindSaveProgress(next: List<NativeItem>): Boolean {
        if (items.size != next.size) return false
        val controls = (contentHost?.getChildAt(0) as? ViewGroup)?.getChildAt(1) as? ViewGroup ?: return false
        return bindLibrarySaveProgress(controls, saveProgressItems, next) { old, item ->
            item.saveJobPhase != null && item.saveJobStatus != null && old.copy(value = item.value) == item
        }
    }

    private fun bindVisibleInfo() {
        val viewport = scroll as? NativeCatalogScrollView ?: return
        val info = libraryInfo ?: return
        val key = libraryDetail?.key ?: return
        val data = infoGeometry ?: return
        if (!started || closed || awaitingPage || showingAbout || sheet != null || anchoredMenu.active ||
            !viewport.isAttachedToWindow) return
        val window = catalog.model ?: return
        val id = "$key.location"
        val slot = window.itemRows[id]
        val child = if (slot != null && slot in window.first until window.endExclusive &&
            window.slots.getOrNull(slot)?.id == "$key.open") {
            val controls = (contentHost?.getChildAt(0) as? ViewGroup)?.getChildAt(1) as? ViewGroup
            controls?.findViewWithTag<View>(id)?.takeIf { view ->
                view.isAttachedToWindow && view.isShown && view.height > 0 &&
                    view.bottom > viewport.scrollY + viewport.pinnedHeaderHeight && view.top < viewport.scrollY + viewport.height
            }
        } else null
        infoPanel.bind(viewport, host, info, key, items, data, child, libraryHeader.layer ?: viewport)
    }

    private fun requestLibraryWindow(viewport: ScrollView) {
        pendingPosition?.takeIf { it.reveal != null && (it.reveal.active == false || !it.ownsRoute()) }?.let {
            it.reveal?.finish()
            pendingPosition = null
        }
        catalog.update(viewport) { started && !closed && !awaitingPage && !showingAbout &&
            sheet == null && route == "library" && scroll === viewport && pendingPosition == null }
    }

    private fun bindLibraryRefresh() {
        val viewport = scroll as? NativeLibraryRefreshViewport ?: return
        val refresh = if (route == "library" && started && !closed && !awaitingPage && !controlsSuppressed &&
            !showingAbout && sheet == null && !anchoredMenu.active && !libraryDetailIsModal())
            items.firstOrNull { it.id == "library.refresh" } else null
        viewport.bindRefresh(refresh?.enabled == false, refresh?.let { { dispatch(it.id, "") } })
    }

    private fun newTileSection(layer: FrameLayout, direction: Int) = NativeSettingsTileSection(layer.context).also { section ->
        setTileSectionDirection(section, direction)
        layer.addView(section, FrameLayout.LayoutParams(0, 0, Gravity.TOP or Gravity.LEFT))
    }

    private fun setTileSectionDirection(section: NativeSettingsTileSection, direction: Int) {
        section.layoutDirection = direction
        section.nativePane.layoutDirection = direction
        section.fieldPane.layoutDirection = direction
    }

    private fun liveTileSection(layer: FrameLayout, direction: Int): NativeSettingsTileSection {
        settingsTileSection?.let {
            check(it.parent === layer)
            setTileSectionDirection(it, direction)
            return it
        }
        val section = newTileSection(layer, direction)
        try {
            RendererBridge.attachSettingsTileSection(handle, section, section.nativePane)
        } catch (failure: Throwable) {
            closePreservingPrimaryFailure(failure) { layer.removeView(section) }
            throw failure
        }
        settingsTileSection = section
        return section
    }

    // Even a loading or empty tile section can have a real mounted heading to refit.
    private fun headingOnlyTileRefit(items: List<NativeItem>, geometry: IntArray): IntArray? {
        var heading = -1
        for (i in items.indices) {
            val item = items[i]
            if (item.id == "tiles.title") {
                if (item.kind != "heading" || heading >= 0) return null
                heading = i
            } else if (NativeSettingsTileRows.kind(item) != null) return null
        }
        if (heading < 0) return null
        var at = 1
        while (geometry.size - at >= 5 && geometry[at] >= 0) {
            if (geometry[at] == heading) return emptyTileWords
            at += 5
        }
        return null
    }

    private fun prepareSettingsSelectors(layer: FrameLayout) {
        settingsSelectorSlots.prepare(layer, items, dark,
            started && !awaitingPage && !closed && !showingAbout && sheet == null && !anchoredMenu.active && !controlsSuppressed,
            tileLayer = checkNotNull(settingsTileSection).fieldPane)
    }

    private fun presentMeasurementRequest(route: String): IntArray? = when (route) {
        "home" -> captureMeasure.borrowForPresent()
        "incidents" -> incidentDayHeadingFitRequest
        else -> null
    }

    private fun render(changed: Boolean) = render(changed, compressionFrame = false)

    private fun render(changed: Boolean, compressionFrame: Boolean) {
        val epoch = savedEpoch
        try {
            renderScene(changed, compressionFrame)
        } catch (failure: Throwable) {
            // Attach/prepare can fail before the post-layout attempt is armed.
            // Never withdraw a newer render's owner on this older stack.
            if (savedFace != null && epoch == savedEpoch) {
                fullRenderPending = true
                closePreservingPrimaryFailure(failure) { withdrawSavedFace() }
            }
            throw failure
        }
    }

    // Dropdown close restores focus synchronously. An older render may finish only its
    // own finally block, not publish geometry or continue retiring a newer scene.
    private fun ownsDropdownPass(
        pass: Long, sceneHandle: Long, publication: List<NativeItem>, layer: FrameLayout?,
        content: FrameLayout?, layers: FrameLayout?, viewport: ViewGroup,
        destination: String, covered: Boolean, sceneDark: Boolean,
    ): Boolean = validationPass == pass && updatingPass == pass && updating &&
        started && !closed && !awaitingPage && !drawingPreview &&
        handle == sceneHandle && items === publication && route == destination &&
        showingAbout == covered && dark == sceneDark &&
        layer != null && content != null && layers != null && layer !== retiringValidationLayer &&
        fieldsHost === layer && contentHost === content && surface === layers && scroll === viewport &&
        layer.parent === layers && content.parent === layers && layers.parent === viewport && viewport.parent === host

    private fun renderScene(changed: Boolean, compressionFrame: Boolean) {
        if (!started || awaitingPage || closed) return
        // A publication can arrive while either the host or its viewport has no usable area.
        // Keep it pending even if the next layout restores exactly the last submitted size.
        if (changed) fullRenderPending = true
        if (!hasHostArea()) {
            savingDisposition.clear()
            if (savedFace != null) withdrawSavedFace()
            // Finish this layout pass before removing the viewport. A positive resize in
            // the same pass keeps its scene; a sustained loss releases its JNI references.
            if (scroll != null || onboardingHost != null) {
                host.removeCallbacks(retireEmptyHost)
                host.post(retireEmptyHost)
            }
            if (confirmation != null) bindConfirmation()
            return
        }
        onboardingModel?.let { model ->
            val mounted = onboardingHost ?: run {
                ReverbAndroidRuntime.ensureLoaded()
                val theme = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
                val context = ContextThemeWrapper(activity, theme)
                NativeOnboardingPagerHost(context, dark = dark,
                    rows = ReverbCompressionRows, typography = { reverbTypography },
                    createSlot = ::createReverbOnboardingSlot,
                    isCurrentMount = { !controlsSuppressed && mountedOnboardingPager() === it },
                    open = { content, layers, fields -> RendererBridge.openConfigured(this@NativeReverbWindow, content, layers, fields, activity.classLoader, reverbWindowBindings) },
                    paint = { scene, page, width, height, keys, heightForCompression ->
                        onboardingKeys = keys
                        try { RendererBridge.presentWithCapture(scene, encodePage("onboarding", page), width, height,
                            host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                            host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp,
                            settingsGeometry.tileGutterDp, heightForCompression(
                                compressionMeasure.height(context, page.items, width, host.layoutDirection, dark)), null)
                        } finally { onboardingKeys = null }
                    }, closeScene = RendererBridge::nativeClose, action = ::dispatch).also {
                    onboardingHost = it
                    host.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                }
            }
            mounted.bind(model, dark)
            bindConfirmation()
            fullRenderPending = false
            return
        }
        if (packet == null) return
        if (handle == 0L) attach()
        val viewport = checkNotNull(scroll)
        (viewport as? NativeCatalogScrollView)?.apply {
            darkThumb = dark
            catalogThumb = route == "library" || route == "incidents"
        }
        bindLibraryRefresh()
        val width = viewport.width - viewport.paddingLeft - viewport.paddingRight
        // Reserve the bar from the safe host, never from the content height of the scroll child.
        val key = rangeLayoutKey
        val leavingRange = rangeFooter != null && key == null
        if (rangeFooter?.draft != key) {
            rangeFooter?.retire()
            rangeFooter = key?.let {
                NativeHomeRangeFooter(viewport.context, it, dark, rangeFooterIds,
                    { reverbButtonPresentation }, ::dispatch).also { footer ->
                    host.addView(footer, host.indexOfChild(viewport) + 1,
                        FrameLayout.LayoutParams(MATCH_PARENT, 0, Gravity.BOTTOM))
                }
            }
            viewport.scrollTo(0, 0)
        }
        val footer = rangeFooter
        val available = host.height - host.paddingTop - host.paddingBottom
        val reserved = footer?.reservedHeight(available) ?: 0
        if (footer != null) {
            val params = footer.layoutParams as FrameLayout.LayoutParams
            if (params.height != reserved) { params.height = reserved; footer.layoutParams = params }
        }
        val viewportParams = viewport.layoutParams as FrameLayout.LayoutParams
        if (viewportParams.bottomMargin != reserved) {
            viewportParams.bottomMargin = reserved
            viewport.layoutParams = viewportParams
        }
        val height = when {
            footer != null -> (available - reserved).coerceAtLeast(1)
            leavingRange -> available
            else -> viewport.height - viewport.paddingTop - viewport.paddingBottom
        }
        if (width <= 0 || height <= 0) {
            savingDisposition.clear()
            if (savedFace != null) withdrawSavedFace()
            return
        }
        val density = viewport.resources.displayMetrics.density
        val rtl = host.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val fontScale = host.resources.configuration.fontScale
        val incidentLocales = if (route == "incidents") host.resources.configuration.locales else null
        val submitPage = fullRenderPending || lastWidth < 0
        if (!submitPage && !compressionFrame && lastWidth == width && lastHeight == height && lastDensity == density &&
            lastRtl == rtl && lastFontScale == fontScale && lastIncidentLocales == incidentLocales) return
        // Only a real presentation, not the unchanged-size fast return above.
        // Relinquish the previous exact physical lease before native setters can
        // recycle either control. Revocation is not baseline confirmation.
        savingDisposition.revokeBeforePresent()
        val trimKeyHost = if (route == "library") contentHost as? TrimTimestampContent else null
        val priorTrimMount = committedTrimReadout
        val hadTrimKeys = trimKeyHost != null && priorTrimMount?.content === trimKeyHost && readoutOwner != null
        committedTrimReadout = null
        val stagedTrimReadout: TrimReadoutMount?
        var trimKeyAttempt: Any? = null
        var trimKeysCompleted = false
        val filledItems = if (homeFilledReadouts && route == "home" && !showingAbout && rangeLayoutKey == null) items else null
        val filledBlob = filledItems?.singleOrNull { it.kind == "blob" }?.takeIf {
            !it.checked && (it.id == "home.capture.one" || it.id == "home.capture.loop")
        }
        val saved = homeCaptureSummary.takeIf { route == "home" && !showingAbout && !controlsSuppressed &&
            sheet == null && !anchoredMenu.active && rangeLayoutKey == null }
        val savedItems = items
        val savedFields = fieldsHost
        val savedAttempt = if (saved != null) ++savedEpoch else savedEpoch
        var savedCommitted = false
        val filledHandle = handle
        val filledContent = contentHost
        val filledLayers = surface
        val filledOneShot = filledBlob?.id == "home.capture.one"
        fun ownsFilledIconScene() = filledBlob != null && homeFilledReadouts && homeFilledReadoutIcon &&
            started && !closed && !awaitingPage && !showingAbout && !drawingPreview &&
            route == "home" && rangeLayoutKey == null && items === filledItems && handle == filledHandle &&
            contentHost === filledContent && surface === filledLayers && scroll === viewport &&
            filledContent != null && filledLayers != null && filledContent.parent === filledLayers &&
            filledLayers.parent === viewport && viewport.parent === host
        val savedDark = dark
        fun sameSavedScene() = savedAttempt == savedEpoch && started && !closed && !awaitingPage &&
            !showingAbout && !controlsSuppressed && !drawingPreview && route == "home" &&
            homeCaptureSummary === saved && items === savedItems && sheet == null && !anchoredMenu.active &&
            handle == filledHandle && scroll === viewport && surface === filledLayers && contentHost === filledContent &&
            fieldsHost === savedFields && savedFields != null && savedFields.parent === filledLayers &&
            filledContent != null && filledContent.parent === filledLayers && filledLayers != null &&
            filledLayers.parent === viewport && viewport.parent === host && dark == savedDark &&
            width == viewport.width - viewport.paddingLeft - viewport.paddingRight &&
            height == viewport.height - viewport.paddingTop - viewport.paddingBottom &&
            viewport.resources.displayMetrics.density == density && host.resources.configuration.fontScale == fontScale &&
            rtl == (host.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        fun settledFilledFace() = blobBinding.bufferSettled &&
            (blobBinding.renderedBuffer == ReverbService.BufferSlot.ONE_SHOT) == filledOneShot
        val mayReflow = !updating && ownsFilledIconScene() && settledFilledFace()
        var iconReflow: NativeHomeBufferProjection.Reflow? = null
        var reflowCompleted = false
        val coveredAtEntry = showingAbout
        val dropdownRoute = route
        val pass = ++validationPass
        var layoutUpdating = true
        var renderFailure: Throwable? = null
        var stagedFilledControls: ViewGroup? = null
        updatingPass = pass
        updating = true
        try {
            compressionSlot.clearTextSurface()
            if (hadTrimKeys) trimKeyAttempt = trimKeyHost?.suspendTrimKeys()
            selectionToolbar.beforeLayout()
            detailBackVisuals.beforeLayout()
            if (mayReflow) {
                if (!updating || !ownsFilledIconScene()) return
                if (settledFilledFace()) {
                    iconReflow = bufferProjection.beginFilledIconReflow(
                        checkNotNull(filledLayers), checkNotNull(filledContent), checkNotNull(filledBlob).id)
                    if (!updating || !ownsFilledIconScene()) return
                }
            }
            val reflow = iconReflow
            if (reflow != null && settledFilledFace()) {
                bufferProjection.unbindForReflow(reflow)
                if (!updating || !ownsFilledIconScene()) return
            } else bufferProjection.unbind()
            actionFocus.begin(host.findFocus())
            val rename = NativeLibraryRenameField.prepare(checkNotNull(fieldsHost), items, catalog.model != null,
                dark, ::dispatch, reverbTypography, liveMount = renameLiveMount, submit = renameEditorSubmit)
            if (route == "library") {
                trimButtons.prepare(checkNotNull(fieldsHost), items, dark, !showingAbout && sheet == null && !anchoredMenu.active)
            } else trimButtons.clear()
            // A locked Settings page can replace controls even while retaining its body. A queued accessibility
            // action can still hold the actual Android View after native-ui revoked its token.
            val tileSection = if (route == "settings") {
                val layer = checkNotNull(fieldsHost)
                liveTileSection(layer, host.layoutDirection).also { prepareSettingsSelectors(layer) }
            } else {
                settingsTileSection?.visibility = View.GONE
                null
            }
            val previousSettingsInputs = if (route == "settings" && !editorsReady) {
                val oldScene = contentHost?.getChildAt(0) as? ViewGroup
                val oldControls = oldScene?.getChildAt(1) as? ViewGroup
                val oldTileControls = tileSection?.nativePane?.getChildAt(0) as? ViewGroup
                buildList<View> {
                    validatedEditors.appendTo(this)
                    if (oldControls != null) for (i in 0 until oldControls.childCount) add(oldControls.getChildAt(i))
                    if (oldTileControls != null) for (i in 0 until oldTileControls.childCount) add(oldTileControls.getChildAt(i))
                }
            } else emptyList()
            val settings = settingsPublication.takeIf { route == "settings" }
            if (settings != null && lastWidth < 0) compressionExpansion.bind(settings, "flac")
            val visual = settings?.let(compressionExpansion::visualPage)
            val placedItems = visual?.items ?: items
            val readoutItems = placedItems.takeIf { route == "library" && !drawingPreview && it === items }
            val readoutIndex = readoutItems?.indexOfFirst { it.kind == "library-range" } ?: -1
            stagedTrimReadout = readoutItems?.let { captureTrimReadoutMount(it, readoutIndex) }
            if (trimKeyHost != null && (trimKeyAttempt != null || stagedTrimReadout?.content === trimKeyHost)) {
                if (!updating || contentHost !== trimKeyHost || committedTrimReadout != null) return
                if (trimKeyAttempt == null) trimKeyAttempt = trimKeyHost.suspendTrimKeys()
                if (!trimKeyHost.isTrimKeyAttemptCurrent(trimKeyAttempt)) return
            }
            val slider = if (settings == null) null else placedItems.firstOrNull { it.kind == "compression-slider" }
            val animated = slider != null && placedItems.any { it.id == "flac" }
            val naturalHeight = if (slider != null)
                compressionMeasure.height(viewport.context, placedItems, width, host.layoutDirection, dark) else 0
            val compressionHeightPx = if (animated) compressionExpansion.height(naturalHeight) else naturalHeight
            fun presentScene(
                bytes: ByteArray?, captureWords: IntArray? = presentMeasurementRequest(route),
                sceneHandle: Long = handle, sceneDark: Boolean = dark,
            ) = if (catalog.model == null)
                RendererBridge.presentWithCapture(sceneHandle, bytes, width, height, density, sceneDark, rtl, fontScale,
                    settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx, captureWords)
            else checkNotNull(fieldsHost).presentRecordingSummaries(if (route == "library") placedItems else emptyList()) {
                LibraryWindowBridge.presentWithTrim(sceneHandle, bytes, width, height, density, sceneDark, rtl, fontScale,
                    settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx,
                    viewport.scrollY, viewport.height, trimHeading)
            }
            val homeCapture = route == "home" && placedItems.any { it.id.startsWith("home.capture.") }
            var geometry = try {
                val payload = when {
                    visual != null && (submitPage || submittedCompressionItem != slider) ->
                        if (visual === settings) currentPacket() else encodePage(route, visual)
                    visual == null && (submitPage || progressPacketPending) ->
                        catalog.packet(checkNotNull(currentPacket()), items)
                    else -> null
                }
                // AndroidAppWindow may re-use a physical Content::Text and only set its text.
                // Revoke the old pair while it still owns its tags, before ANY native pass.
                releaseReadouts(preserveTrimFocus = trimKeyAttempt != null && contentHost === trimKeyHost)
                if (trimKeyAttempt != null &&
                    (!updating || contentHost !== trimKeyHost || trimKeyHost?.isTrimKeyAttemptCurrent(trimKeyAttempt) != true)
                ) return
                val packet = if (homeCapture && catalog.model == null) {
                    val sceneHandle = handle
                    val sceneContent = checkNotNull(contentHost)
                    val sceneLayers = checkNotNull(surface)
                    val sceneDark = dark
                    val covered = showingAbout
                    val viewportHeight = viewport.height
                    captureMeasure.presentMeasuredCapture(sceneContent, placedItems, payload,
                        stillCurrent = {
                            started && !closed && !awaitingPage && updating && !drawingPreview &&
                                route == "home" && placedItems === items && handle == sceneHandle &&
                                scroll === viewport && surface === sceneLayers && contentHost === sceneContent &&
                                sceneContent.parent === sceneLayers && sceneLayers.parent === viewport &&
                                showingAbout == covered && dark == sceneDark &&
                                viewport.width - viewport.paddingLeft - viewport.paddingRight == width &&
                                viewport.height == viewportHeight && viewport.resources.displayMetrics.density == density &&
                                (host.layoutDirection == View.LAYOUT_DIRECTION_RTL) == rtl &&
                                host.resources.configuration.fontScale == fontScale
                        },
                        present = { bytes, words -> presentScene(bytes, words, sceneHandle, sceneDark) }) ?: return
                } else presentScene(payload)
                if (route == "library") trimHeading.place(checkNotNull(contentHost), placedItems, packet,
                    trimAppearance, dark, rtl, catalog.model?.itemRows) { presentScene(null) }
                else if (tileSection != null && !showingAbout) {
                    val rows = tileRows.prepare(tileSection.fieldPane, placedItems, packet,
                        interactive = sheet == null && !anchoredMenu.active, dark = dark)
                        ?: headingOnlyTileRefit(placedItems, packet)
                    if (rows == null) packet else RendererBridge.refitSettingsTiles(handle, width, height, density,
                        dark, rtl, fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp,
                        compressionHeightPx, rows)
                } else packet
            } catch (failure: Throwable) {
                catalog.failed()
                progressPacketPending = true
                throw failure
            }
            submittedCompressionItem = slider
            progressPacketPending = false
            if (!homeCapture) captureMeasure.clear()
            if (route == "incidents") {
                val heights = NativeIncidentDetailMeasure.changedHeights(items, checkNotNull(contentHost), geometry)
                if (heights != null) geometry = RendererBridge.refitIncidentDetails(
                    handle, width, height, density, dark, rtl, fontScale,
                    settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx, heights)
            }
            for (old in previousSettingsInputs) if (!old.isAttachedToWindow) {
                old.cancelPendingInputEvents()
                old.isEnabled = false
                old.isFocusable = false
                old.isClickable = false
                old.isLongClickable = false
                old.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            val settingsTail = if (tileSection != null) tileSection.placeFromGeometry(placedItems, geometry, dark) else -1
            val sectionPosition = tileSection?.layoutParams as? FrameLayout.LayoutParams
            val tileOriginX = sectionPosition?.leftMargin ?: 0
            val tileOriginY = sectionPosition?.topMargin ?: 0
            if (tileSection != null) settingsSelectorSlots.place(placedItems, geometry, tileOriginX, tileOriginY)
            rename?.place(placedItems, geometry)
            trimButtons.place(placedItems, geometry)
            bindTrimPalette()
            footer?.bind(items, actionFocus)
            if (route == "library" && NativeLibraryPinnedToolbar.hasHeader(items)) {
                libraryHeader.bind(host, viewport as NativeCatalogScrollView, items, width)
            } else libraryHeader.clear()
            actionFocus.end()
            if (savedFields == null || !validatedEditors.reconcile(savedFields, savedItems, pass, filledHandle, coveredAtEntry)) return
            val layers = checkNotNull(surface)
            val scene = contentHost?.getChildAt(0) as? ViewGroup
            val controls = scene?.getChildAt(1) as? ViewGroup
            bindIncidentGestures(controls)
            anchoredMenu.bind(dark)
            if (route == "settings" && controls != null) pinnedToolbar.bind(controls, viewport, placedItems, dark)
            else pinnedToolbar.clear()
            if (tileSection != null && !showingAbout) {
                tileRows.bind(tileSection.fieldPane, placedItems, geometry, originX = tileOriginX, originY = tileOriginY)
            } else tileRows.clear()
            bindConfirmation()
            restoreEditors()
            // A focus restore may synchronously replace this pass before any dropdown/field binding.
            if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,
                viewport, dropdownRoute, coveredAtEntry, savedDark)) return
            if (renameFocus != null) viewport.post { if (scroll === viewport) promoteRenameFocus() }
            val contentHeight = geometry[0]
            val tops = mutableMapOf<String, Int>()
            var mounted = false
            var calibrationMounted = false
            var clearanceMounted = false
            var wheelPlaced = false
            var homeRangePlaced = false
            var puckPlaced = false
            val dropdownIds = mutableSetOf<String>()
            var anchor: Int? = null
            var swipeBounds: android.graphics.Rect? = null
            settingsIntrinsicBottom = null
            var offset = 1
            while (offset < geometry.size) {
                if (geometry[offset] == -4) break // Terminal capture surface and selector specs.
                if (geometry[offset] == -3) {
                    check(route == "home" && offset + 4 < geometry.size)
                    swipeBounds = android.graphics.Rect(geometry[offset + 1], geometry[offset + 2],
                        geometry[offset + 3], geometry[offset + 4])
                    offset += 5
                    continue
                }
                if (geometry[offset] == -2) {
                    check(route == "settings" && offset == settingsTail)
                    settingsIntrinsicBottom = geometry[offset + 1]
                    break
                }
                if (geometry[offset] == -6) {
                    anchor = catalog.receipt(handle, geometry, offset, viewport.height)
                    break
                }
                if (geometry[offset] == INCIDENT_DAY_HEADING_FIT || geometry[offset] == INCIDENT_HEADING_FIT) {
                    check(route == "incidents" && offset == 1 + 5 * placedItems.size && offset == geometry.lastIndex)
                    break
                }
                val item = placedItems[geometry[offset]]
                tops[item.id] = geometry[offset + 2]
                if (route == "onboarding" && item.kind == "onboarding-progress") {
                    placeOnboardingLoading(item, geometry, offset)
                }
                if (item.kind == "fine-seek" && item.fineSeek != null && !showingAbout) {
                    val model = item.fineSeek
                    val enabled = item.enabled && sheet == null && !anchoredMenu.active && model.enabled
                    val gestureHeight = if (model.compact) {
                        val trim = items.any { it.kind == "edit" && it.id.endsWith(".start") }
                        (density * if (trim) 104f else 120f).roundToInt().coerceAtMost(height)
                    } else null
                    fineSeek.bind(checkNotNull(fieldsHost), item.id, item.label,
                        if (enabled == model.enabled) model else model.copy(enabled = enabled),
                        dark, geometry, offset, gestureHeight)
                    puckPlaced = true
                }
                if (route == "home" && item.kind == "library-range" && sheet == null && !showingAbout) {
                    bindHomeRange(item, geometry, offset)
                    homeRangePlaced = true
                }
                if (durationDraft != null && item.kind == "home-duration") {
                    item.durationWheel?.let { model ->
                        bindDurationWheel(item, model, geometry, offset)
                        wheelPlaced = true
                    }
                }
                if (route == "settings" && item.kind == "compression-slider") {
                    if (validationPass != pass || handle != filledHandle || items !== savedItems ||
                        fieldsHost !== savedFields || contentHost !== filledContent || surface !== filledLayers ||
                        scroll !== viewport || !started || closed || awaitingPage || drawingPreview) return
                    val textSurface = RendererBridge.compressionTextSurface(filledHandle, geometry, geometry[offset])
                    if (validationPass != pass || handle != filledHandle || items !== savedItems ||
                        fieldsHost !== savedFields || contentHost !== filledContent || surface !== filledLayers ||
                        scroll !== viewport || !started || closed || awaitingPage || drawingPreview) {
                        textSurface?.retire()
                        return
                    }
                    compressionSlot.place(checkNotNull(savedFields), item, geometry, offset, dark,
                        !showingAbout && sheet == null && !anchoredMenu.active && (!animated || compressionExpansion.targetVisible),
                        if (animated) compressionExpansion.alpha else 1f, textSurface)
                    if (validationPass != pass) return
                }
                if (route == "settings" && item.kind == "settings-duration") {
                    val interactive = !showingAbout && sheet == null && !anchoredMenu.active
                    if (item.id == "tile.seconds") {
                        val section = checkNotNull(tileSection)
                        check(section.visibility == View.VISIBLE)
                        settingsDurationSlots.bind(section.fieldPane, item, geometry, offset, interactive, dark, tileOriginX, tileOriginY)
                    } else settingsDurationSlots.bind(checkNotNull(fieldsHost), item, geometry, offset, interactive, dark)
                }
                if (item.kind == "settings-dropdown" && route == "settings") {
                    if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,
                        viewport, dropdownRoute, coveredAtEntry, savedDark)) return
                    val anchor = if (showingAbout || sheet != null) item.copy(enabled = false) else item
                    val dividerAtStart = settingsDropdownDividerAtStart(placedItems, geometry, offset, rtl)
                    val face = dropdownSlots.bindRow(checkNotNull(savedFields), anchor, geometry, offset, dividerAtStart, 0, 0)
                    if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,
                        viewport, dropdownRoute, coveredAtEntry, savedDark)) return
                    if (anchor.dropdown != null && face == null) {
                        fullRenderPending = true // Current supplier refusal is not a completed render.
                        return
                    }
                    dropdownIds.add(item.id)
                }
                if (route == "settings" && (item.kind == "settings-curve" || item.kind == "settings-calibration" ||
                        item.kind == "settings-clearance")) {
                    val dialAllowed = if (item.kind == "settings-clearance") {
                        clearanceMounted = true
                        !showingAbout && sheet == null && !anchoredMenu.active
                    } else true
                    calibrationSlots.bind(checkNotNull(fieldsHost), item, dark, geometry, offset, dialAllowed = dialAllowed)
                    calibrationMounted = true
                }
                if (item.kind == "blob") {
                    // Keep native readout children above the blob, and the page material below both.
                    if (controls != null) {
                        val filled = item === filledBlob && placedItems === filledItems &&
                            contentHost === filledContent && handle == filledHandle
                        bufferProjection.bind(controls, item.id,
                            (geometry[offset+1] + geometry[offset+3]) * .5f,
                            (geometry[offset+2] + geometry[offset+4]) * .5f)
                        if (filled) {
                            bufferProjection.stageFilledInk(controls, item.id, dark)
                            stagedFilledControls = controls
                            if (homeFilledReadoutIcon && filledContent != null) {
                                val local = filledIconBounds ?: android.graphics.Rect().also { filledIconBounds = it }
                                local.setEmpty()
                                if (captureMeasure.consumeIconBounds(geometry, geometry[offset], item.id, local)) {
                                    bufferProjection.stageFilledIcon(layers, filledContent,
                                        geometry[offset + 1], geometry[offset + 2], local,
                                        R.drawable.reverb_icon_check, R.string.buffer_filled)
                                }
                            }
                        }
                    }
                    blobBinding.mount(layers, item, geometry[offset+1], geometry[offset+2],
                        geometry[offset+3], geometry[offset+4], dark, checkNotNull(swipeBounds), ::dispatch)
                    mounted = true
                }
                offset += 5
            }
            if (slider == null) compressionSlot.close()
            if (!wheelPlaced) releaseDurationWheel()
            if (!homeRangePlaced) detachHomeRange()
            if (!puckPlaced) fineSeek.clear()
            if (!calibrationMounted) calibrationSlots.clear() else if (!clearanceMounted) calibrationSlots.clearDial()
            if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,
                viewport, dropdownRoute, coveredAtEntry, savedDark)) return
            dropdownSlots.retain(dropdownIds)
            if (!ownsDropdownPass(pass, filledHandle, savedItems, savedFields, filledContent, filledLayers,
                viewport, dropdownRoute, coveredAtEntry, savedDark)) return
            if (!mounted) {
                blobBinding.unmount()
            }
            if (layers.minimumHeight != contentHeight) layers.minimumHeight = contentHeight
            infoGeometry = geometry.takeIf { libraryInfo != null && route == "library" }
            if (infoGeometry != null) {
                bindVisibleInfo()
                viewport.post { if (scroll === viewport && infoGeometry === geometry) bindVisibleInfo() }
            }
            selectionToolbar.rebind(contentHost)
            bindReadouts(readoutItems, readoutIndex)
            detailBackVisuals.afterLayout()
            rowTops = tops
            creationReveal?.let { reveal ->
                reveal.place(viewport, placedItems, geometry) {
                    creationReveal === reveal && scroll === viewport && started && !closed && !awaitingPage &&
                        !showingAbout && route == "settings" && sheet == null && pendingPosition == null
                }
            }
            val incidentRows = if (route == "incidents") tops.keys.filter { id ->
                id.startsWith("day.") || id.startsWith("group.") || id.startsWith("row.")
            } else emptyList()
            if (incidentRows != measuredIncidentRows) {
                if (pendingPosition?.let { it.route == "incidents" && it.rows == measuredIncidentRows } == true)
                    pendingPosition = null
                measuredIncidentRows = incidentRows
            }
            val target = anchor
            if (target != null && pendingPosition != null) catalog.cancelAnchor()
            if (target != null && pendingPosition == null) {
                catalog.placeAnchor(viewport) { scroll === viewport && pendingPosition == null &&
                    started && !closed && route == "library" && !showingAbout && !awaitingPage }
            }
            val detail = libraryDetail
            if (detail != null && viewport is NativeCatalogScrollView) {
                val editor = if (detail.mode == LibraryDetailMode.RENAME)
                    fieldsHost?.findViewWithTag<EditText>(detail.key + ".name-edit") else null
                val explicitPlacement = pendingPosition != null
                viewport.detailReveal.update(detail)
                viewport.detailReveal.bind(viewport, items, geometry, editor) {
                    !explicitPlacement && scroll === viewport && started && !closed && pendingPosition == null && !showingAbout && sheet == null
                }
            }
            scheduleViewportRestore()
            requestLibraryWindow(viewport)
            lastWidth = width
            lastHeight = height
            lastDensity = density
            lastRtl = rtl
            lastFontScale = fontScale
            lastIncidentLocales = incidentLocales
            fullRenderPending = false
            updating = false
            layoutUpdating = false
            if (filledBlob != null && stagedFilledControls != null &&
                started && !closed && !awaitingPage && !showingAbout && !drawingPreview && !fullRenderPending &&
                route == "home" && homeFilledReadouts && items === filledItems && handle == filledHandle &&
                contentHost === filledContent && scroll === viewport &&
                (filledContent?.getChildAt(0) as? ViewGroup)?.getChildAt(1) === stagedFilledControls) {
                val oneShot = blobBinding.renderedBuffer == ReverbService.BufferSlot.ONE_SHOT
                bufferProjection.confirmInkPose(oneShot, blobBinding.bufferSettled && oneShot == filledOneShot)
            }
            val trimMount = stagedTrimReadout
            val trimAttempt = trimKeyAttempt
            if (trimMount != null && trimAttempt != null && trimKeyHost != null &&
                trimMount.content === trimKeyHost && trimMount.matchesScene() &&
                trimKeyHost.isTrimKeyAttemptCurrent(trimAttempt)) {
                committedTrimReadout = trimMount
                trimKeysCompleted = bindCommittedTrimReadout(trimAttempt)
            }
            reflowCompleted = iconReflow != null && stagedFilledControls != null && !updating && !fullRenderPending &&
                ownsFilledIconScene() && settledFilledFace() &&
                (filledContent?.getChildAt(0) as? ViewGroup)?.getChildAt(1) === stagedFilledControls
            if (saved != null && savedFields != null && homeCapture && mounted && !fullRenderPending &&
                sameSavedScene()) {
                val bodyTop = savedBodyTop(geometry, savedItems, height) ?: return
                if (bodyTop != swipeBounds?.top) return
                val face = savedFace ?: newSavedFace(savedFields).also { savedFace = it }
                placingSavedFace = true
                try {
                    face.place(savedFields, saved, width, height, bodyTop, savedDark, rtl, false)
                    savedCommitted = sameSavedScene() && savedFace === face
                } finally { if (savedEpoch == savedAttempt) placingSavedFace = false }
            }
        } catch (failure: Throwable) {
            renderFailure = failure
            throw failure
        } finally {
            if (layoutUpdating && updatingPass == pass) updating = false
            var failure = renderFailure
            val keys = trimKeyAttempt
            if (trimKeyHost != null && keys != null) {
                failure = closePreservingPrimaryFailure(failure) { trimKeyHost.finishTrimKeys(keys, trimKeysCompleted) }
            }
            iconReflow?.let { token ->
                failure = closePreservingPrimaryFailure(failure) {
                    bufferProjection.finishFilledIconReflow(token, reflowCompleted)
                }
            }
            if (saved != null && (!savedCommitted || failure != null) && savedAttempt == savedEpoch) {
                fullRenderPending = true
                failure = closePreservingPrimaryFailure(failure) { withdrawSavedFace() }
            }
            if (renderFailure == null) failure?.let { throw it }
        }
    }

    private fun bindHomeRange(item: NativeItem, geometry: IntArray, offset: Int) {
        val parent = checkNotNull(fieldsHost)
        val view = publishedRangeView(item.id) ?: return detachHomeRange()
        val controls = nativeHomeTimelineControls(view)
        if (homeRange !== view || homeTimeline !== controls) detachHomeRange()
        val timeline = android.graphics.Rect(geometry[offset + 1], geometry[offset + 2],
            geometry[offset + 3], geometry[offset + 4])
        val appearance = controls?.appearance ?: NativeHomeTimelineAppearance()
        val wave = appearance.waveformBounds(timeline, parent.resources.displayMetrics.density)
        RangeViewSlots.mount(parent, item.id, wave.left, wave.top, wave.width(), wave.height())
        if (view.parent !== parent) return
        view.isEnabled = item.enabled
        homeRange = view
        homeTimeline = controls
        controls?.mount(parent, timeline) { target ->
            // A menu action may arrive before the Activity regains focus. The content owner
            // validates its menu transaction; this gate verifies the exact visible target.
            started && !closed && !awaitingPage && !updating && !showingAbout && route == "home" &&
                sheet == null && !anchoredMenu.active && homeRange === view && homeTimeline === controls &&
                view.parent === fieldsHost && view.tag == item.id && view.isEnabled &&
                items.any { it.id == item.id && it.kind == "library-range" && it.enabled } &&
                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                target.parent === parent && target.isEnabled && target.isAttachedToWindow && target.isShown &&
                target.windowVisibility == View.VISIBLE && target.getGlobalVisibleRect(android.graphics.Rect())
        }
    }

    private fun detachHomeRange() {
        val controls = homeTimeline
        homeTimeline = null
        controls?.unmount()
        val view = homeRange ?: return
        homeRange = null
        if (view.parent === fieldsHost) {
            view.isEnabled = false
            fieldsHost?.removeView(view)
        }
    }

    private fun bindDurationWheel(item: NativeItem, model: NativeHomeDurationModel, geometry: IntArray, offset: Int) {
        val layer = checkNotNull(fieldsHost)
        val wheel = durationWheel ?: NativeHomeDurationWheel(layer.context).also {
            it.tag = item.id
            durationWheel = it
            layer.addView(it)
        }
        wheel.applyMountedSceneBounds(geometry, offset)
        wheel.bind(model, item.label, item.enabled, dark)
    }

    private fun releaseDurationWheel() {
        val wheel = durationWheel ?: return
        durationWheel = null
        try { wheel.release() } finally { (wheel.parent as? ViewGroup)?.removeView(wheel) }
    }

    private fun drawRangeControlsPreview(canvas: android.graphics.Canvas, destination: String, page: NativePage, geometry: IntArray) {
        val draftId = page.items.firstOrNull { it.kind == "library-range" }?.id
        for (offset in 1 until geometry.size step 5) {
            if (geometry[offset] == -3) continue
            if (geometry[offset] < 0) break // The catalog trailer contains row tops, not item indices.
            val item = page.items[geometry[offset]]
            val view = when (item.kind) {
                "library-range" -> if (destination == "home") homeRange else
                    fieldsHost?.findViewWithTag<NativeLibraryRangeView>(item.id)
                "fine-seek" -> fineSeek.preview(item.id, item.fineSeek)
                "home-duration" -> durationWheel?.takeIf { item.durationWheel != null && draftId == durationDraft }
                else -> null
            } ?: continue
            if (view.tag != item.id || view.parent !== fieldsHost || view.width <= 0 || view.height <= 0) continue
            val slot = android.graphics.Rect(geometry[offset + 1], geometry[offset + 2],
                geometry[offset + 3], geometry[offset + 4])
            val bounds = if (destination == "home" && item.kind == "library-range") {
                (nativeHomeTimelineControls(view as NativeLibraryRangeView)?.appearance ?: NativeHomeTimelineAppearance())
                    .waveformBounds(slot, view.resources.displayMetrics.density)
            } else slot
            val save = canvas.save()
            try {
                canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                canvas.scale(bounds.width().toFloat() / view.width, bounds.height().toFloat() / view.height)
                canvas.clipRect(0, 0, view.width, view.height)
                view.draw(canvas)
            } finally { canvas.restoreToCount(save) }
        }
    }

    @androidx.annotation.Keep
    private fun bindActionKeys(view: View, id: String) {
        if (view is android.widget.Button) onboardingKeys?.let {
            it.bind(view, "onboarding", id)
            view.accessibilityDelegate = NativeOnboardingRowAccessibility.INSTANCE
            return
        }
        if (updating && !drawingPreview && view is android.widget.Button) actionFocus.bind(view, route, id)
    }

    @androidx.annotation.Keep
    private fun bindRecordingRow(button: android.widget.Button, id: String, selected: Boolean): String? {
        if (!updating || button.parent !== fieldsHost) return null
        actionFocus.bind(button, route, id)
        return activity.getString(if (selected) R.string.recording_deselect else R.string.recording_select)
    }

    @androidx.annotation.Keep
    private fun dispatchRecordingMenu(view: View, id: String, origin: android.graphics.PointF?) {
        rememberMenuAnchor(view, id, origin)
        dispatch(id, "long-press")
    }

    private fun bindIncidentGestures(controls: ViewGroup?) {
        if (incidentFrame !== controls || incidentsViewport == null) {
            incidentFrame?.let(NativeIncidentGestures::clear)
            incidentFrame = null
        }
        if (incidentsViewport == null || controls == null) return
        val published = items
        fun currentPublication() = incidentsViewport != null && incidentFrame === controls && items === published
        NativeIncidentGestures.bind(controls, published, incidentSelecting, onMenuAnchor = { view, id, origin ->
            if (currentPublication() && incidentOccurrenceMenuAllowed()) rememberMenuAnchor(view, id, origin)
        }) { id, value ->
            if (currentPublication() && (value != "context.open" || incidentOccurrenceMenuAllowed())) dispatch(id, value)
        }
        incidentFrame = controls
    }

    private fun incidentOccurrenceMenuAllowed() = !incidentSelecting && admitsIncidentOccurrenceMenu()

    private fun menuRouteLive(destination: String): Boolean =
        route == destination && started && !awaitingPage && !closed && !showingAbout && sheet == null

    private fun rememberMenuAnchor(view: View, id: String, origin: android.graphics.PointF?) {
        if (!updating) anchoredMenu.remember(route, view, id, origin)
    }

    private fun ownsMenuRow(view: View, id: String): Boolean {
        if (route == "library") return view.parent === fieldsHost && actionFocus.owns(view, route, id)
        val frame = incidentFrame ?: return false
        if (route != "incidents" || view.parent !== frame || !incidentOccurrenceMenuAllowed()) return false
        val index = items.indexOfFirst { it.id == id }
        return index >= 0 && frame.getChildAt(frame.childCount - items.size + index) === view
    }

    internal fun consumeAnchoredMenuAction(id: String): Boolean = anchoredMenu.consume(id)

    private fun dismissConfirmation() {
        val previous = confirmation
        confirmation = null
        previous?.close()
    }

    private fun bindConfirmation() {
        val model = sheet
        if (showingAbout || model == null) {
            dismissConfirmation()
            return
        }
        val current = confirmation ?: run {
            val destination = route
            lateinit var window: NativeConfirmationWindow
            window = NativeConfirmationWindow(activity, confirmationWindowResources) { id -> deliverConfirmation(window, destination, id) }
            // The dialog owns focus and Back. Keep the caller's draft and IME visibility for its return.
            if (pendingEditors == null) pendingEditors = snapshotEditors()
            confirmation = window
            fieldsHost?.findFocus()?.let { focused ->
                WindowCompat.getInsetsController(activity.window, focused).hide(WindowInsetsCompat.Type.ime())
                focused.clearFocus()
            }
            window
        }
        current.bind(model, dark)
    }

    /** Called by the Activity before dispatching a modal ID. A page button or stale menu
     * cannot acquire the permission that exists only while the current dialog is delivering. */
    internal fun consumeConfirmationAction(id: String, progress: NativeClearProgress? = null): Boolean {
        val mounted = sheet?.clearProgress
        if (dispatchingConfirmation != id || mounted?.owner !== progress?.owner ||
            mounted?.operationId != progress?.operationId) return false
        dispatchingConfirmation = null
        return true
    }

    private fun deliverConfirmation(window: NativeConfirmationWindow, destination: String, id: String): Boolean {
        if (confirmation !== window || route != destination || !started || closed || showingAbout ||
            dispatchingConfirmation != null || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        val model = sheet ?: return false
        if (model.clearProgress != null && (destination != "home" || updating || awaitingPage)) return false
        val action = model.actions.firstOrNull { it.id == id && it.enabled } ?: return false
        dispatchingConfirmation = id
        return try {
            onAction(id, action.value) && dispatchingConfirmation == null
        } finally {
            dispatchingConfirmation = null
        }
    }

    private fun showRestoredKeyboard() {
        val request = restoreKeyboard ?: return
        val editor = request.editor
        if (!editor.isAttachedToWindow || !editor.isFocused || sheet != null || showingAbout || !started || closed ||
            (request.item != null && awaitingPage) || !ownsRestoredKeyboard(request)) {
            if (restoreKeyboard === request) restoreKeyboard = null
            return
        }
        // The physical request stays borrowed only while the verified, focused field above still owns it.
        if (request.item != null && controlsSuppressed) return
        if (editor.hasWindowFocus() && restoreKeyboard === request) {
            restoreKeyboard = null
            WindowCompat.getInsetsController(activity.window, editor).show(WindowInsetsCompat.Type.ime())
        }
    }

    private fun editorRestoreScene(destination: String, layer: FrameLayout): Boolean =
        route == destination && fieldsHost === layer && editorsReady && !showingAbout && sheet == null

    private fun ownsRestoredKeyboard(request: RestoredKeyboard): Boolean {
        val item = request.item ?: return true // Fresh rename has its own admission.
        val layer = request.layer ?: return false
        if (!editorRestoreScene(request.destination, layer)) return false
        val current = items.lastOrNull { it.kind == "edit" && it.id == item.id } ?: return false
        val editor = request.editor
        return current.editorRestoreKey == item.editorRestoreKey && current.value == item.value &&
            current.enabled && editor.isEnabled && layer.findViewWithTag<View>(item.id) === editor &&
            TextUtils.equals(editor.text, current.value)
    }

    private fun promoteRenameFocus() {
        val request = renameFocus ?: return
        if (!started || closed || awaitingPage || !editorsReady || showingAbout || anchoredMenu.active ||
            sheet != null || route != "library" || libraryDetail?.mode != LibraryDetailMode.RENAME ||
            request.fieldId != libraryDetail?.key + ".name-edit" ||
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (items.none { it.kind == "edit" && it.id == request.fieldId && it.enabled }) return
        val editor = fieldsHost?.findViewWithTag<View>(request.fieldId) as? EditText ?: return
        if (!editor.isEnabled || !editor.isAttachedToWindow || !editor.isShown || !editor.hasWindowFocus() ||
            editor.windowVisibility != View.VISIBLE || !editor.isFocusable) return
        // The screen checks the live editing session on both sides of the focus callback.
        // A temporarily blocked descendant can retry on the next presentation or focus return.
        if (!request.tryAcquire { editor.requestFocus() && editor.isFocused }) return
        if (renameFocus !== request) return
        renameFocus = null
        spentRenameFocus = java.lang.ref.WeakReference(request)
        restoreKeyboard = RestoredKeyboard(editor)
        showRestoredKeyboard()
    }

    /** The screen owns raw text, including incomplete numbers. Only restore selection for
     * the same field and published draft. A revised model always takes precedence. */
    private fun snapshotEditors(): Bundle? {
        val layer = fieldsHost ?: return pendingEditors
        if (!editorsReady || confirmation != null || showingAbout) return pendingEditors
        val keys = editorKeysById(items)
        if (keys.isEmpty()) return null
        val entries = Bundle()
        val saved = pendingEditors
        val pending = saved?.getBundle("fields")
        for (item in items) {
            val key = keys[item.id] ?: continue
            val deferred = pending?.getBundle(key)?.takeIf { it.getString("text") == item.value }
            val editor = layer.findViewWithTag<View>(item.id) as? EditText
            if (editor == null) {
                if (deferred != null) entries.putBundle(key, deferred)
                continue
            }
            if (deferred != null && TextUtils.equals(deferred.getString("text"), editor.text) &&
                (!editor.isEnabled || (deferred.getBoolean("focused") && !editor.isFocused &&
                    (!editor.hasWindowFocus() || (controlsSuppressed && saved?.getString("route") == route))))) {
                entries.putBundle(key, deferred)
                continue
            }
            entries.putBundle(key, snapshotMountedEditor(editor, ownsPendingIme))
        }
        if (entries.isEmpty) return null
        return Bundle().apply {
            putString("route", route)
            putBundle("fields", entries)
        }
    }

    private fun currentEditorRestore(owner: EditorRestoreOwner): Boolean =
        pendingEditors === owner.saved && items === owner.publication && started && !closed && !awaitingPage &&
            editorRestoreScene(owner.destination, owner.layer)

    private fun canPostEditorRestore(owner: EditorRestoreOwner): Boolean =
        host.isAttachedToWindow && owner.layer.isAttachedToWindow && currentEditorRestore(owner)

    private fun cancelDeferredEditorRestore() {
        if (deferredEditorRestore == null) return
        deferredEditorRestore = null
        host.removeCallbacks(retryEditorRestore)
    }

    private fun restoreEditors(preserveLiveFocus: Boolean = false) {
        val saved = pendingEditors ?: return
        if (!started || closed || awaitingPage) return
        val destination = saved.getString("route") ?: return
        val layer = fieldsHost ?: return
        if (!editorRestoreScene(destination, layer)) return
        val entries = saved.getBundle("fields") ?: return
        val publication = items
        val active = restoringEditors
        if (active != null) {
            // Only a real nested call for a different ready owner can request a later pass.
            if (!active.matches(saved, publication, layer, destination, preserveLiveFocus) &&
                host.isAttachedToWindow && layer.isAttachedToWindow &&
                deferredEditorRestore?.matches(saved, publication, layer, destination, preserveLiveFocus) != true) {
                deferredEditorRestore = EditorRestoreOwner(saved, publication, layer, destination, preserveLiveFocus)
            }
            return
        }
        cancelDeferredEditorRestore()
        restoreEditors(EditorRestoreOwner(saved, publication, layer, destination, preserveLiveFocus), entries)
    }

    private fun restoreEditors(owner: EditorRestoreOwner, entries: Bundle) {
        val saved = owner.saved
        val layer = owner.layer
        val destination = owner.destination
        restoringEditors = owner
        try {
            val waiting = Bundle()
            val models = editorModelsByRestoreKey(owner.publication)
            for (key in entries.keySet()) {
                if (!currentEditorRestore(owner)) return
                val entry = entries.getBundle(key) ?: continue
                val item = models[key] ?: continue
                if (entry.getString("text") != item.value) continue
                val editor = layer.findViewWithTag<View>(item.id) as? EditText
                if (editor == null || !item.enabled || !editor.isEnabled) {
                    waiting.putBundle(key, entry)
                    continue
                }
                val originalText = editor.text
                if (!TextUtils.equals(originalText, item.value)) continue
                val focused = entry.getBoolean("focused")
                // Uncover may release a deferred request, not replace a live selection or mint another IME request.
                if (focused && owner.preserveLiveFocus && editor.isFocused) continue
                if (focused && controlsSuppressed) {
                    waiting.putBundle(key, entry)
                    continue
                }
                val previousKeyboard = restoreKeyboard
                val text = if (focused) {
                    val acquired = editor.requestFocus()
                    if (!currentEditorRestore(owner)) return
                    val liveText = editor.text
                    if (layer.findViewWithTag<View>(item.id) !== editor ||
                        liveText !== originalText || !TextUtils.equals(liveText, item.value)) continue
                    if (!acquired || !editor.isEnabled) {
                        waiting.putBundle(key, entry)
                        continue
                    }
                    if (!editor.isFocused) continue // A focus listener redirected a successful request.
                    if (controlsSuppressed) { // The focus callback covered the same, still-current field.
                        waiting.putBundle(key, entry)
                        continue
                    }
                    liveText
                } else originalText
                restoreMountedEditorSelection(editor, text, entry)
                if (focused && entry.getBoolean("ime") && currentEditorRestore(owner) && restoreKeyboard === previousKeyboard &&
                    editor.isFocused && editor.isEnabled && layer.findViewWithTag<View>(item.id) === editor &&
                    editor.text === text && TextUtils.equals(editor.text, item.value)) {
                    val request = RestoredKeyboard(editor, layer, destination, item)
                    restoreKeyboard = request
                    editor.post { if (restoreKeyboard === request) showRestoredKeyboard() }
                }
            }
            if (currentEditorRestore(owner)) pendingEditors = if (waiting.isEmpty) null else Bundle(saved).apply { putBundle("fields", waiting) }
        } catch (failure: Throwable) {
            deferredEditorRestore = null
            throw failure
        } finally {
            restoringEditors = null
            val deferred = deferredEditorRestore
            if (deferred != null) {
                var posted = false
                try {
                    if (canPostEditorRestore(deferred)) posted = host.post(retryEditorRestore)
                } finally {
                    if (!posted) deferredEditorRestore = null
                }
            }
        }
    }

    @Keep
    private fun dispatch(id: String, value: String) {
        if (route == "home" && id == "export.cancel" && !admitsSavingCancel()) return
        if (onboardingHost?.admitsAction(id) == false) return
        if (started && !awaitingPage && !closed && !updating && !showingAbout && sheet == null && !anchoredMenu.active) {
            restoreKeyboard = null
            // Fresh input takes precedence over a deferred selection from before stop.
            pendingEditors = null
            onAction(id, value)
        }
    }

    private fun placeOnboardingLoading(item: NativeItem, bounds: IntArray, offset: Int) {
        val layer = checkNotNull(fieldsHost)
        val owner = onboardingLoading ?: NativeOnboardingLoading().also { onboardingLoading = it }
        owner.place(layer, item.label, bounds, offset, dark)
    }

    private fun retireOnboardingLoading() {
        val owner = onboardingLoading ?: return
        onboardingLoading = null
        owner.clear()
    }

    private fun release(lostSize: Boolean = false) {
        ++validationPass
        val layer = fieldsHost
        val previous = retiringValidationLayer
        retiringValidationLayer = layer
        try { releaseWindow(lostSize, layer) }
        finally { retiringValidationLayer = previous }
    }

    private fun releaseWindow(lostSize: Boolean, retiringLayer: FrameLayout?) {
        savingDisposition.clear()
        if (savedFace != null || homeCaptureSummary != null) withdrawSavedFace()
        cancelDeferredEditorRestore()
        host.removeCallbacks(mountLoadingAfterLayout)
        retireOnboardingLoading()
        host.removeCallbacks(retireEmptyHost)
        host.removeCallbacks(reconcileCapture)
        captureMeasure.clear()
        libraryHeader.clear()
        selectionToolbar.clear()
        infoGeometry = null
        progressPacketPending = false
        onboardingHost?.let {
            onboardingHost = null
            it.retire()
            host.removeView(it)
        }
        committedTrimReadout = null
        releaseReadouts()
        pendingEditors = snapshotEditors()
        bufferProjection.unbind()
        detailBackVisuals.clear()
        fineSeek.clear()
        tileRows.clear()
        infoPanel.clear()
        fieldsHost?.let(NativeLibraryRenameField::retire)
        if (lostSize) anchoredMenu.retireAnchor() else anchoredMenu.close()
        settingsIntrinsicBottom = null
        (scroll as? NativeCatalogScrollView)?.detailReveal?.update(null)
        detachHomeRange()
        releaseDurationWheel()
        compressionSlot.close()
        compressionExpansion.reset()
        submittedCompressionItem = null
        if (!started || closed) settingsPublication = null
        settingsSelectorSlots.clear()
        settingsDurationSlots.clear()
        trimButtons.clear()
        trimHeading.bind(null, trimAppearance, dark)
        calibrationSlots.clear()
        dropdownSlots.clear()
        if (!closed && route == "library") catalog.suspendAt(scroll?.scrollY ?: scrollPosition) else catalog.reset()
        pinnedToolbar.clear()
        actionFocus.clear()
        validatedEditors.retire(retiringLayer)
        restoreKeyboard = null
        // A confirmation owns a separate window and remains usable above a zero-size caller.
        if (!lostSize) dismissConfirmation()
        incidentFrame?.let(NativeIncidentGestures::clear)
        incidentFrame = null
        blobBinding.unmount()
        if (feedbackHost === host || !started || lostSize) feedback.reset()
        fieldsHost.closeRecordingSummaryScene {
            if (handle != 0L) RendererBridge.nativeClose(handle)
            handle = 0
        }
        // The screen can still own its range view (and raster handle) while resized to zero.
        // Leave it parentless so it cannot keep the retired viewport and all its peers alive.
        fieldsHost?.removeAllViews()
        scroll?.let { viewport ->
            scrollPosition = viewport.scrollY
            if (viewport.viewTreeObserver.isAlive) viewport.viewTreeObserver.removeOnGlobalLayoutListener(captureLayout)
            (viewport as? NativeLibraryRefreshViewport)?.bindRefresh(false, null)
            viewport.removeOnLayoutChangeListener(resized)
            host.removeView(viewport)
        }
        scroll = null
        contentHost = null
        fieldsHost = null
        settingsTileSection = null
        surface = null
        lastWidth = -1
    }

    override fun close() {
        checkMain()
        if (closed) return
        renameLiveMount = null
        creationReveal?.cancel()
        creationReveal = null
        release()
        closed = true
        feedbackEvent = null
        feedback.reset()
        settingsPublication = null
        clearCoveredHomeRangePreview()
        compressionExpansion.close()
        pendingPosition?.reveal?.finish()
        pendingPosition = null
        if (blobBinding.onBufferPose === bufferPose) blobBinding.onBufferPose = null
        activity.savedStateRegistry.unregisterSavedStateProvider(EDITOR_STATE)
        activity.lifecycle.removeObserver(resumeEditorFocus)
        renameFocus = null
        spentRenameFocus = null
        pendingEditors = null
        activity.savedStateRegistry.unregisterSavedStateProvider(NativeAboutBackdrop.KEY)
        host.removeOnLayoutChangeListener(resized)
        packet = null
        packetNeedsEncoding = false
        items = ArrayList()
    }


    private companion object {
        const val INCIDENT_HEADING_FIT = -9
        const val INCIDENT_DAY_HEADING_FIT = -10
        val incidentDayHeadingFitRequest = intArrayOf(INCIDENT_DAY_HEADING_FIT)
        val emptyTileWords = IntArray(0)
        val settingsTileBitmapFactory = NativeSettingsTileBitmapFactory { looping, amount, unit ->
            reverbQuickTileBitmap(looping, amount, unit)
        }

        fun settingsTileRows(dispatch: ((String, String) -> Unit)?) = NativeSettingsTileRows(
            reverbTypography, QUICK_SAVE_TILE_COUNT, settingsTileBitmapFactory,
            R.drawable.reverb_icon_add, R.drawable.reverb_icon_settings, R.drawable.reverb_icon_delete, dispatch,
        )

        val rangeFooterIds = NativeHomeRangeFooter.Ids(
            R.string.close, R.string.buffer_one_shot, R.string.buffer_loop,
            R.drawable.ic_qs_one_shot, R.drawable.ic_qs_looping,
        )
        const val EDITOR_STATE = "reverb.native.window.editors"
        fun checkMain() = check(Looper.myLooper() === Looper.getMainLooper()) { "NativeReverbWindow requires the main thread" }
    }
}
