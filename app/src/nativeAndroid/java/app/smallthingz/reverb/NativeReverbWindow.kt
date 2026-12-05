package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeConfirmationWindow
import app.smallthingz.nativecomponents.reverb.ValidatedEditText
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.nativecomponents.reverb.ReverbNativeLibraries

import app.smallthingz.nativecomponents.reverb.RendererBridge
import app.smallthingz.nativecomponents.reverb.NativeHomeBufferProjection
import app.smallthingz.nativecomponents.reverb.LibraryWindowBridge
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.annotation.Keep
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.smallthingz.reverb.nativeui.NativeLibraryTrimButtons
import app.smallthingz.reverb.nativeui.NativeSettingsTileRows
import app.smallthingz.reverb.nativeui.ReverbAndroidTypography
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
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
    private val onAction: (String, String) -> Boolean,
) : AutoCloseable {
    private val captureMeasure = NativeCaptureControlMeasure()
    internal var captureControlStyle = NativeCaptureControlStyle()
        set(value) {
            checkMain()
            if (field != value) {
                field = value
                if (captureMeasure.bounds != null) render(true)
            }
        }
    internal val captureControlBounds get() = captureMeasure.bounds?.let { android.graphics.Rect(it) }

    @Keep private fun captureControlInputs() = captureMeasure.inputs(captureControlStyle)

    private val noIncidentHeights = IntArray(0)
    private var measuredIncidentHeights = noIncidentHeights
    @Keep private fun incidentDetailHeights(): IntArray = measuredIncidentHeights

    private fun fitIncidentDetails(items: List<NativeItem>, content: FrameLayout, geometry: IntArray,
                                   presentAgain: () -> IntArray): IntArray {
        val details = items.indices.filter { items[it].kind == "text" && items[it].id.startsWith("detail.") }
        if (details.isEmpty()) return geometry
        val scene = content.getChildAt(0) as ViewGroup
        val controls = scene.getChildAt(1) as ViewGroup
        val first = controls.childCount - items.size // Optional scene title precedes the published controls.
        check(first in 0..1 && geometry.size == 1 + items.size * 5)
        var changed = false
        val heights = IntArray(details.size) { slot ->
            val index = details[slot]
            val offset = 1 + 5 * index
            check(geometry[offset] == index)
            val width = geometry[offset + 3] - geometry[offset + 1]
            val text = controls.getChildAt(first + index) as android.widget.TextView
            text.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val height = text.measuredHeight
            if (height != geometry[offset + 4] - geometry[offset + 2]) changed = true
            height
        }
        if (!changed) return geometry
        measuredIncidentHeights = heights
        return try { presentAgain() } finally { measuredIncidentHeights = noIncidentHeights }
    }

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
    private var restoreKeyboard: EditText? = null
    private var restoredBackdrop = activity.savedStateRegistry.consumeRestoredStateForKey(NativeAboutBackdrop.KEY)
    private var route = ""
    private var title = ""
    private var items = ArrayList<NativeItem>()
    private var editorsReady = false
    private var packet: ByteArray? = null
    private var onboardingModel: NativeOnboardingPagerModel? = null
    private var onboardingKeys: NativeWindowActionFocus? = null
    private var onboardingHost: NativeOnboardingPagerHost? = null
    private var onboardingLoading: ProgressBar? = null
    internal fun mountedOnboardingPager(): NativeOnboardingPagerHost? =
        onboardingHost?.takeIf { started && !closed && !awaitingPage && !showingAbout &&
            route == "onboarding" && sheet == null && hasHostArea() && it.isAttachedToWindow &&
            it.isShown && it.hasWindowFocus() && it.pager.width > 0 && it.pager.height > 0 }

    private var scroll: ScrollView? = null
    internal val libraryViewport: ScrollView?
        get() = scroll?.takeIf { started && !closed && route == "library" }
    internal val incidentsViewport: ScrollView?
        get() = scroll?.takeIf { started && !closed && !showingAbout && route == "incidents" }
    private var contentHost: FrameLayout? = null
    private var readoutOwner: NativeLibraryTimeReadout? = null

    private fun releaseReadouts() {
        readoutOwner?.unbindFrom(contentHost)
        readoutOwner = null
    }

    private fun bindReadouts() {
        if (route != "library" || !started || closed || awaitingPage || controlsSuppressed ||
            showingAbout || sheet != null || anchoredMenu.active) return
        val plane = contentHost ?: return
        val range = items.firstOrNull { it.kind == "library-range" } ?: return
        readoutOwner = bindTimeReadout(range.id, plane)
    }
    private var fieldsHost: FrameLayout? = null
    private var homeRange: NativeLibraryRangeView? = null
    private var homeTimeline: NativeHomeTimelineControls? = null
    private var durationWheel: NativeHomeDurationWheel? = null
    private var rangeFooter: NativeHomeRangeFooter? = null
    private var rangeLayoutKey: String? = null

    private fun rangeKey(destination: String, model: List<NativeItem>): String? {
        if (destination != "home") return null
        return model.firstOrNull { it.kind == "library-range" || it.id == "range.preparing" }?.id
    }

    private val fineSeek = NativeWindowFineSeek()
    private val tileRows = NativeSettingsTileRows(::dispatch)
    private val trimButtons = NativeLibraryTrimButtons(::dispatch)
    private val trimHeading = NativeLibraryTrimHeading()
    private var measuringTrimHeading = trimHeading
    internal var trimAppearance = NativeLibraryTrimAppearance()
        set(value) {
            checkMain()
            if (field == value) return
            field = value
            if (route == "library" && items.any { it.kind == "library-range" || it.id.endsWith(".trim-heading") }) render(true)
        }

    @Keep private fun libraryTrimMetrics() = trimAppearance.metrics(host.resources.displayMetrics.density, measuringTrimHeading.measuredHeight)

    private fun bindTrimGeometry(geometry: IntArray) {
        val heading = items.firstOrNull { it.id.endsWith(".trim-heading") }
        if (route != "library") {
            trimHeading.bind(null, trimAppearance, dark)
            return
        }
        val waveIndex = items.indexOfFirst { it.kind == "library-range" }
        if (waveIndex < 0) return
        val wave = fieldsHost?.findViewWithTag<NativeLibraryRangeView>(items[waveIndex].id) ?: return
        // Both rectangles come from the same mirrored Rust placement. The input halo uses
        // the actual inset of the painted card, including its clamp in a narrow window.
        var cardLeft: Int? = null
        var waveLeft: Int? = null
        if (heading != null) {
            val name = heading.id.removeSuffix(".trim-heading") + ".name"
            var at = 1
            while (at < geometry.size && geometry[at] >= 0) {
                val index = geometry[at]
                if (index == waveIndex) waveLeft = geometry[at + 1]
                if (items[index].id == name) cardLeft = geometry[at + 1]
                at += 5
            }
        }
        wave.trimCardInsetPx = if (cardLeft != null && waveLeft != null) (waveLeft - cardLeft).coerceAtLeast(0) else null
    }

    private val infoPanel = NativeLibraryInfoPanel(::dispatch)
    private var libraryInfo: NativeLibraryInfoPresentation? = null
    private var infoGeometry: IntArray? = null
    private var selectionPublished = false
    private var progressPacketPending = false
    private var packetNeedsEncoding = false
    private var durationDraft: String? = null
    private val bufferProjection = NativeHomeBufferProjection()
    private val bufferPose: (ReverbService.BufferSlot, Float, Float) -> Unit = { slot, angle, scale ->
        bufferProjection.pose(slot == ReverbService.BufferSlot.ONE_SHOT, angle, scale)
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
    private val settingsSelectorSlots = NativeSettingsSelectorSlots(settingsGeometry.selectors) { id, value ->
        if (route == "settings" && !controlsSuppressed) dispatch(id, value)
    }
    private val compressionSlot = NativeSettingsCompressionSlot(::dispatch)
    private val compressionMeasure = NativeCompressionBandMeasure()
    private var settingsPublication: NativePage? = null
    private var submittedCompressionItem: NativeItem? = null
    private val compressionExpansion = NativeCompressionExpansion(host) {
        if (route == "settings" && settingsPublication != null) render(false, compressionFrame = true)
    }
    private val calibrationSlots = NativeSettingsCalibrationSlots(::dispatch)
    private val dropdownSlots = NativeSettingsDropdownSlots(::dispatch)
    private val pinnedToolbar = NativeSettingsPinnedToolbar()
    private val libraryHeader = NativeLibraryPinnedToolbar(
        open = { controls, backdrop, fields -> RendererBridge.openWithSwitchBinding(this@NativeReverbWindow, controls, backdrop, fields, activity.classLoader, ReverbAndroidTypography.port(), ReverbSwitchPorts.binding()) },
        present = { scene, header, width, height ->
            RendererBridge.nativePresent(scene, encodePage("library", NativePage("", header)), width, height,
                host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, 0)
        },
        close = RendererBridge::nativeClose,
    )
    private val actionFocus = NativeWindowActionFocus()
    private val validatedEditors = mutableSetOf<EditText>()
    private val anchoredMenu = NativeWindowAnchoredMenu(activity, ::menuRouteLive, ::ownsMenuRow, onAction)
    private var mountedContextDark = dark
    private var incidentFrame: ViewGroup? = null
    private var pendingEditors = activity.savedStateRegistry.consumeRestoredStateForKey(EDITOR_STATE)
    private var surface: FrameLayout? = null
    private val feedback = NativeFeedbackOverlay(feedbackHost)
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
        controlsSuppressed = suppressed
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
    private var renameFocus: NativeLibraryRenameFocus? = null
    private var spentRenameFocus: java.lang.ref.WeakReference<NativeLibraryRenameFocus>? = null
    private val resumeEditorFocus = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME && renameFocus != null) host.post { promoteRenameFocus() }
    }
    private val detailBackVisuals = NativeLibraryDetailBackVisuals(::detailBackMount)
    private var creationReveal: NativeSettingsCreationReveal? = null
    private var rowTops = emptyMap<String, Int>()

    private fun rowTop(id: String): Int? = rowTops[id]

    private val selectionToolbar = NativeLibrarySelectionToolbar(
        open = { content, backdrop, fields -> RendererBridge.openWithSwitchBinding(this@NativeReverbWindow, content, backdrop, fields, activity.classLoader, ReverbAndroidTypography.port(), ReverbSwitchPorts.binding()) },
        present = { window, toolbar, width, height ->
            val previous = drawingPreview
            drawingPreview = true
            try {
                RendererBridge.nativePresent(window, encodePage("library", NativePage("", toolbar)), width, height,
                    host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                    host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, 0)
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
        return NativeLibraryDetailBackVisuals.Mount(fields, controls, groups, model, slot)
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
    private fun needsLoadingMount() = route == "onboarding" && onboardingLoading == null &&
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
        if (viewport != null && (route == "library" || keepSettingsControls)) {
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
        val backdrop = if (route == "about" && packet == null) NativeAboutBackdrop.restore(restoredBackdrop) else null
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
        val menu = page.anchoredMenu.takeIf { !showingAbout && page.sheet == null }
        val menuChanged = anchoredMenu.publish(route, menu)
        if (menu == null && !showingAbout && handle != 0L && mountedContextDark != dark) release()
        if (route != "settings" && !showingAbout) dropdownSlots.clear()
        libraryShowsUndo = route == "library" && page.items.any { it.id.endsWith(".undo") }
        feedbackRouteAllowed = page.sheet == null && menu == null && route != "onboarding" && route != "about"
        if (!feedbackRouteAllowed || (feedbackPlacement == null && libraryShowsUndo)) showFeedback(null)
        // The About owner mounts a separate modal window over the last activity scene.
        if (showingAbout) {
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
        val sameScene = !revealChanged && libraryInfo === previousInfo && !menuChanged && !aboutChanged && !catalogChanged &&
            handle != 0L && !firstPresentation && packet != null && this.route == route &&
            title == page.title && editorsReady == page.editorsReady && sheet == page.sheet
        if (sameScene && items == page.items) {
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
        this.route = route
        sheet = page.sheet
        renderFeedback()
        title = page.title
        rangeLayoutKey = rangeKey(route, page.items)
        items = ArrayList(page.items)
        editorsReady = page.editorsReady
        packet = encodePage(route, page.title, page.items, live = true)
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
        val previewContext = if (route == "settings") themedContext() else host.context
        val layers = FrameLayout(previewContext)
        val content = FrameLayout(previewContext)
        val fields = FrameLayout(previewContext).also(RangeViewSlots::markPreview)
        val settingsPreview = if (route == "settings") NativeSettingsPreviewFaces(fields) else null
        val previewSelectors = if (route == "settings") NativeSettingsSelectorSlots(settingsGeometry.selectors) else null
        layers.layoutDirection = host.layoutDirection
        layers.addView(content)
        layers.addView(fields)
        ReverbAndroidRuntime.ensureLoaded()
        val temporary = RendererBridge.openWithSwitchBinding(this@NativeReverbWindow, content, layers, fields, activity.classLoader, ReverbAndroidTypography.port(), ReverbSwitchPorts.binding())
        val previewTrim = if (route == "library") NativeLibraryTrimButtons(null) else null
        val previewHeading = if (previewTrim != null) NativeLibraryTrimHeading() else null
        val previousHeading = measuringTrimHeading
        val previewCatalog = NativeLibraryWindowHost()
        val wasUpdating = updating
        updating = true
        drawingPreview = true
        try {
            if (previewHeading != null) measuringTrimHeading = previewHeading
            previewSelectors?.prepare(fields, visual.items, dark, interactive = false)
            previewCatalog.publish(page.libraryWindow)
            previewTrim?.prepare(fields, visual.items, dark, true)
            val rename = NativeLibraryRenameField.prepare(fields, visual.items, previewCatalog.model != null, dark, null)
            val naturalHeight = if (route == "settings" || route == "onboarding") {
                compressionMeasure.height(previewContext, visual.items, width, layers.layoutDirection, dark)
            } else 0
            val compressionHeightPx = if (useLiveExpansion) compressionExpansion.previewHeight(naturalHeight) else naturalHeight
            val rtl = host.layoutDirection == View.LAYOUT_DIRECTION_RTL
            val fontScale = host.resources.configuration.fontScale
            fun presentPreview(bytes: ByteArray?) = if (previewCatalog.model == null)
                RendererBridge.nativePresent(temporary, bytes, width, height, host.resources.displayMetrics.density,
                    dark, rtl, fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx)
            else LibraryWindowBridge.present(temporary, bytes, width, height, host.resources.displayMetrics.density,
                dark, rtl, fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx, 0, height)
            var geometry = presentPreview(previewCatalog.packet(encodePage(route, visual), visual.items))
            if (route == "incidents") geometry = fitIncidentDetails(visual.items, content, geometry) { presentPreview(null) }
            if (previewHeading != null) geometry = previewHeading.place(content, visual.items, geometry,
                trimAppearance, dark, layers.layoutDirection == View.LAYOUT_DIRECTION_RTL, previewCatalog.model) { presentPreview(null) }
            previewSelectors?.place(visual.items, geometry)
            settingsPreview?.place(visual.items, geometry, dark, if (useLiveExpansion) compressionExpansion.alpha else 1f)
            rename?.place(visual.items, geometry)
            previewTrim?.place(visual.items, geometry)
            layers.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            layers.layout(0, 0, width, height)
            if (route == "home" || route == "library") {
                generateSequence(host.parent) { it.parent }.filterIsInstance<NativeScreenMotion>()
                    .firstOrNull()?.prepareLibraryGlyphPreview(route, layers)
            }
            return android.graphics.Picture().apply {
                val canvas = beginRecording(width, height)
                try {
                    layers.draw(canvas)
                    if (route == "settings") {
                        tileRows.drawPreview(canvas, visual.items, geometry)
                        settingsDurationSlots.drawPreview(canvas, previewContext, visual.items, geometry, dark, layers.layoutDirection)
                    }
                    if (route == "home" || route == "library") drawRangeControlsPreview(canvas, route, page, geometry)
                } finally { endRecording() }
            }
        } finally {
            measuringTrimHeading = previousHeading
            try { try { previewCatalog.reset() } finally { RendererBridge.nativeClose(temporary) } } finally {
                drawingPreview = false
                updating = wasUpdating
                previewSelectors?.clear()
                settingsPreview?.close()
                previewTrim?.clear()
            }
        }
    }

    private fun currentPacket(): ByteArray? {
        if (packetNeedsEncoding) {
            packet = encodePage(route, title, items, live = true)
            packetNeedsEncoding = false
        }
        return packet
    }

    private fun encodePage(route: String, page: NativePage) = encodePage(route, page.title, page.items)

    private fun encodePage(route: String, title: String, items: List<NativeItem>, live: Boolean = false): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { stream ->
            fun string(s: String) {
                val encoded = s.toByteArray(Charsets.UTF_8)
                stream.writeInt(encoded.size)
                stream.write(encoded)
            }
            string(route)
            string(title)
            stream.writeInt(items.size)
            val header = live && route == "library" && NativeLibraryPinnedToolbar.hasHeader(items)
            for ((index, item) in items.withIndex()) {
                string(item.id)
                string(item.label)
                string(item.value)
                string(when {
                    header && index < 3 -> "library-header-slot"
                    item.kind == "library-header-slot" -> "button" // Restored About backdrop or passive picture.
                    route == "settings" -> NativeSettingsTileRows.kind(item) ?: item.kind
                    else -> item.kind
                })
                stream.writeBoolean(item.enabled)
                stream.writeBoolean(item.checked)
            }
        }
        return bytes.toByteArray()
    }

    private fun themedContext() = ContextThemeWrapper(activity, if (dark) android.R.style.Theme_Material_NoActionBar
        else android.R.style.Theme_Material_Light_NoActionBar)

    private fun libraryDetailIsModal() = libraryDetail?.mode == LibraryDetailMode.RENAME ||
        libraryDetail?.mode == LibraryDetailMode.INFO

    private fun attach() {
        ReverbAndroidRuntime.ensureLoaded()
        mountedContextDark = dark
        val context = themedContext()
        val viewport = object : NativeLibraryRefreshViewport(context,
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
                if (scroll === this) infoPanel.clear()
                super.onDetachedFromWindow()
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus && scroll === this && started && !awaitingPage && !updating) {
                    bindLibraryRefresh()
                    restoreEditors()
                    promoteRenameFocus()
                    showRestoredKeyboard()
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
        val content = object : FrameLayout(context) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                // TextView.setHeight requests a traversal even if the enclosing row stays the same size.
                captureLayout.onGlobalLayout()
            }
        }
        val inputLayer = FrameLayout(context)
        layers.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        layers.addView(inputLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        viewport.addView(layers, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        handle = RendererBridge.openWithSwitchBinding(this@NativeReverbWindow, content, layers, inputLayer, activity.classLoader, ReverbAndroidTypography.port(), ReverbSwitchPorts.binding())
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

    // A percentage changes the text within an already-sized pending-save row. Collect before
    // writing so a structural change takes the ordinary full bind without partially updating.
    private fun bindSaveProgress(next: List<NativeItem>): Boolean {
        if (items.size != next.size) return false
        val controls = (contentHost?.getChildAt(0) as? ViewGroup)?.getChildAt(1) as? ViewGroup ?: return false
        val updates = mutableListOf<Pair<Int, android.widget.TextView>>()
        for (i in next.indices) {
            val old = items[i]
            val item = next[i]
            if (old == item) continue
            if (item.kind != "text" || !item.id.startsWith("save-job:") || item.saveJobPhase == null ||
                item.saveJobStatus == null || old.copy(value = item.value) != item) return false
            val label = controls.findViewWithTag<android.widget.TextView>(item.id) ?: return false
            updates.add(i to label)
        }
        if (updates.isEmpty()) return false
        for ((index, view) in updates) {
            val item = next[index]
            items[index] = item
            view.text = if (item.value.isEmpty()) item.label else "${item.label}\n${item.value}"
        }
        return true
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

    private fun prepareSettingsSelectors(layer: FrameLayout) {
        settingsSelectorSlots.prepare(layer, items, dark,
            started && !awaitingPage && !closed && !showingAbout && sheet == null && !anchoredMenu.active && !controlsSuppressed)
    }

    private fun render(changed: Boolean) = render(changed, compressionFrame = false)

    private fun render(changed: Boolean, compressionFrame: Boolean) {
        if (!started || awaitingPage || closed) return
        // A publication can arrive while either the host or its viewport has no usable area.
        // Keep it pending even if the next layout restores exactly the last submitted size.
        if (changed) fullRenderPending = true
        if (!hasHostArea()) {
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
                    isCurrentMount = { !controlsSuppressed && mountedOnboardingPager() === it },
                    open = { content, layers, fields -> RendererBridge.openWithSwitchBinding(this@NativeReverbWindow, content, layers, fields, activity.classLoader, ReverbAndroidTypography.port(), ReverbSwitchPorts.binding()) },
                    paint = { scene, page, width, height, keys, heightForCompression ->
                        onboardingKeys = keys
                        try { RendererBridge.nativePresent(scene, encodePage("onboarding", page), width, height,
                            host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                            host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp,
                            settingsGeometry.tileGutterDp, heightForCompression(
                                compressionMeasure.height(context, page.items, width, host.layoutDirection, dark)))
                        } finally { onboardingKeys = null }
                    }, closeScene = RendererBridge::nativeClose, action = ::dispatch).also {
                    onboardingHost = it
                    host.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                }
            }
            mounted.bind(model)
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
                NativeHomeRangeFooter(viewport.context, it, dark, ::dispatch).also { footer ->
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
        if (width <= 0 || height <= 0) return
        val density = viewport.resources.displayMetrics.density
        val rtl = host.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val fontScale = host.resources.configuration.fontScale
        val incidentLocales = if (route == "incidents") host.resources.configuration.locales else null
        val submitPage = fullRenderPending || lastWidth < 0
        if (!submitPage && !compressionFrame && lastWidth == width && lastHeight == height && lastDensity == density &&
            lastRtl == rtl && lastFontScale == fontScale && lastIncidentLocales == incidentLocales) return
        updating = true
        try {
            selectionToolbar.beforeLayout()
            detailBackVisuals.beforeLayout()
            bufferProjection.unbind()
            actionFocus.begin(host.findFocus())
            val rename = NativeLibraryRenameField.prepare(checkNotNull(fieldsHost), items, catalog.model != null, dark, ::dispatch)
            if (route == "library") {
                trimButtons.prepare(checkNotNull(fieldsHost), items, dark, !showingAbout && sheet == null && !anchoredMenu.active)
            } else trimButtons.clear()
            // A provisional Settings page removes its old controls. A queued accessibility
            // action can still hold the actual Android View after native-ui revoked its token.
            if (route == "settings") prepareSettingsSelectors(checkNotNull(fieldsHost))
            val previousSettingsInputs = if (route == "settings" && !editorsReady && items.any { it.id == "loading" }) {
                val oldScene = contentHost?.getChildAt(0) as? ViewGroup
                val oldControls = oldScene?.getChildAt(1) as? ViewGroup
                buildList<View> {
                    addAll(validatedEditors)
                    if (oldControls != null) for (i in 0 until oldControls.childCount) add(oldControls.getChildAt(i))
                }
            } else emptyList()
            val settings = settingsPublication.takeIf { route == "settings" }
            if (settings != null && lastWidth < 0) compressionExpansion.bind(settings, "flac")
            val visual = settings?.let(compressionExpansion::visualPage)
            val placedItems = visual?.items ?: items
            val slider = if (settings == null) null else placedItems.firstOrNull { it.kind == "compression-slider" }
            val animated = slider != null && placedItems.any { it.id == "flac" }
            val naturalHeight = if (slider != null)
                compressionMeasure.height(viewport.context, placedItems, width, host.layoutDirection, dark) else 0
            val compressionHeightPx = if (animated) compressionExpansion.height(naturalHeight) else naturalHeight
            fun presentScene(bytes: ByteArray?) = if (catalog.model == null)
                RendererBridge.nativePresent(handle, bytes, width, height, density, dark, rtl, fontScale,
                    settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx)
            else LibraryWindowBridge.present(handle, bytes, width, height, density, dark, rtl, fontScale,
                settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp, compressionHeightPx,
                viewport.scrollY, viewport.height)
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
                releaseReadouts()
                val packet = presentScene(payload)
                if (route == "library") trimHeading.place(checkNotNull(contentHost), placedItems, packet,
                    trimAppearance, dark, rtl, catalog.model) { presentScene(null) }
                else packet
            } catch (failure: Throwable) {
                catalog.failed()
                progressPacketPending = true
                throw failure
            }
            submittedCompressionItem = slider
            progressPacketPending = false
            if (route == "home" && items.any { it.id.startsWith("home.capture.") }) {
                captureMeasure.accept(geometry)
                if (captureMeasure.measure(contentHost)) geometry = presentScene(null)
            } else captureMeasure.clear()
            if (route == "incidents") geometry = fitIncidentDetails(items, checkNotNull(contentHost), geometry) { presentScene(null) }
            for (old in previousSettingsInputs) if (!old.isAttachedToWindow) {
                old.cancelPendingInputEvents()
                old.isEnabled = false
                old.isFocusable = false
                old.isClickable = false
                old.isLongClickable = false
                old.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            if (route == "settings") settingsSelectorSlots.place(placedItems, geometry)
            rename?.place(placedItems, geometry)
            trimButtons.place(placedItems, geometry)
            bindTrimGeometry(geometry)
            footer?.bind(items, actionFocus)
            if (route == "library" && NativeLibraryPinnedToolbar.hasHeader(items)) {
                libraryHeader.bind(host, viewport as NativeCatalogScrollView, items, width)
            } else libraryHeader.clear()
            actionFocus.end()
            bindFieldValidation()
            val layers = checkNotNull(surface)
            val scene = contentHost?.getChildAt(0) as? ViewGroup
            val controls = scene?.getChildAt(1) as? ViewGroup
            bindIncidentGestures(controls)
            anchoredMenu.bind(dark)
            if (route == "settings" && controls != null) pinnedToolbar.bind(controls, viewport, placedItems, dark)
            else pinnedToolbar.clear()
            if (route == "settings" && !showingAbout) {
                tileRows.bind(checkNotNull(fieldsHost), placedItems, geometry, sheet == null && !anchoredMenu.active, dark)
            } else tileRows.clear()
            bindConfirmation()
            restoreEditors()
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
                    check(route == "settings" && offset + 2 == geometry.size)
                    settingsIntrinsicBottom = geometry[offset + 1]
                    break
                }
                if (geometry[offset] == -6) {
                    anchor = catalog.receipt(handle, geometry, offset, viewport.height)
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
                    fineSeek.bind(checkNotNull(fieldsHost), item, if (enabled == model.enabled) model else model.copy(enabled = enabled),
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
                    compressionSlot.place(checkNotNull(fieldsHost), item, geometry, offset, dark,
                        !showingAbout && sheet == null && !anchoredMenu.active && (!animated || compressionExpansion.targetVisible),
                        if (animated) compressionExpansion.alpha else 1f)
                }
                if (route == "settings" && item.kind == "settings-duration") {
                    settingsDurationSlots.bind(checkNotNull(fieldsHost), item, geometry, offset,
                        !showingAbout && sheet == null && !anchoredMenu.active, dark)
                }
                if (item.kind == "settings-dropdown" && route == "settings") {
                    val anchor = if (showingAbout || sheet != null) item.copy(enabled = false) else item
                    dropdownSlots.bind(checkNotNull(fieldsHost), anchor, geometry, offset)
                    dropdownIds.add(item.id)
                }
                if (route == "settings" && (item.kind == "settings-curve" || item.kind == "settings-calibration" ||
                        item.kind == "settings-clearance")) {
                    val face = if (item.kind == "settings-clearance") {
                        clearanceMounted = true
                        if (showingAbout || sheet != null || anchoredMenu.active) item.copy(enabled = false) else item
                    } else item
                    calibrationSlots.bind(checkNotNull(fieldsHost), face, dark, geometry, offset)
                    calibrationMounted = true
                }
                if (item.kind == "blob") {
                    // Keep native readout children above the blob, and the page material below both.
                    if (controls != null) bufferProjection.bind(controls, item.id,
                        (geometry[offset+1] + geometry[offset+3]) * .5f,
                        (geometry[offset+2] + geometry[offset+4]) * .5f)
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
            dropdownSlots.retain(dropdownIds)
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
            bindReadouts()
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
        } finally {
            updating = false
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
        val left = geometry[offset + 1]
        val top = geometry[offset + 2]
        val width = geometry[offset + 3] - left
        val height = geometry[offset + 4] - top
        val bounds = wheel.layoutParams as FrameLayout.LayoutParams
        if (bounds.leftMargin != left || bounds.topMargin != top || bounds.width != width || bounds.height != height) {
            wheel.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.LEFT or Gravity.TOP).apply {
                leftMargin = left
                topMargin = top
            }
        }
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
                "fine-seek" -> fineSeek.preview(item)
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
            view.accessibilityDelegate = NativeOnboardingRowAccessibility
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
        NativeIncidentGestures.bind(controls, published, onMenuAnchor = ::rememberMenuAnchor) { id, value ->
            if (incidentsViewport != null && incidentFrame === controls && items === published) dispatch(id, value)
        }
        incidentFrame = controls
    }

    private fun menuRouteLive(destination: String): Boolean =
        route == destination && started && !awaitingPage && !closed && !showingAbout && sheet == null

    private fun rememberMenuAnchor(view: View, id: String, origin: android.graphics.PointF?) {
        if (!updating) anchoredMenu.remember(route, view, id, origin)
    }

    private fun ownsMenuRow(view: View, id: String): Boolean {
        if (route == "library") return view.parent === fieldsHost && actionFocus.owns(view, route, id)
        val frame = incidentFrame ?: return false
        if (route != "incidents" || view.parent !== frame) return false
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
    internal fun consumeConfirmationAction(id: String): Boolean {
        if (dispatchingConfirmation != id) return false
        dispatchingConfirmation = null
        return true
    }

    private fun deliverConfirmation(window: NativeConfirmationWindow, destination: String, id: String): Boolean {
        if (confirmation !== window || route != destination || !started || closed || showingAbout ||
            dispatchingConfirmation != null || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        val action = sheet?.actions?.firstOrNull { it.id == id && it.enabled } ?: return false
        dispatchingConfirmation = id
        return try {
            onAction(id, action.value) && dispatchingConfirmation == null
        } finally {
            dispatchingConfirmation = null
        }
    }

    private fun showRestoredKeyboard() {
        val editor = restoreKeyboard ?: return
        if (!editor.isAttachedToWindow || !editor.isFocused || sheet != null || showingAbout || !started || closed) {
            restoreKeyboard = null
            return
        }
        if (editor.hasWindowFocus()) {
            restoreKeyboard = null
            WindowCompat.getInsetsController(activity.window, editor).show(WindowInsetsCompat.Type.ime())
        }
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
        restoreKeyboard = editor
        showRestoredKeyboard()
    }

    /** The screen owns raw text, including incomplete numbers. Only restore selection for
     * the same field and published draft. A revised model always takes precedence. */
    private fun editorKeys(): Map<String, String> = items.asSequence()
        .filter { it.kind == "edit" }
        .associate { it.id to (it.editorRestoreKey?.let { key -> "verified/$key" } ?: "field/${it.id}") }

    private fun bindFieldValidation() {
        val layer = fieldsHost ?: return
        // Catalog frames normally have no editor. Do not allocate a set just to clear it.
        var mounted: LinkedHashSet<EditText>? = null
        val publication = items
        for (i in publication.indices) {
            val item = publication[i]
            if (item.kind != "edit") continue
            val editor = layer.findViewWithTag<View>(item.id) as? EditText ?: continue
            if (mounted == null) mounted = LinkedHashSet()
            mounted.add(editor)
            ValidatedEditText.bind(editor, item.label, item.validationError, item.trimBoundaryProgress)
        }
        if (mounted == null && validatedEditors.isEmpty()) return
        if (validatedEditors.isNotEmpty()) {
            // Work on a snapshot: clearing a platform delegate can synchronously notify accessibility.
            (validatedEditors - mounted.orEmpty()).forEach(ValidatedEditText::release)
        }
        validatedEditors.clear()
        if (mounted != null) validatedEditors.addAll(mounted)
    }

    private fun snapshotEditors(): Bundle? {
        val layer = fieldsHost ?: return pendingEditors
        if (!editorsReady || confirmation != null || showingAbout) return pendingEditors
        val keys = editorKeys()
        val entries = Bundle()
        val pending = pendingEditors?.getBundle("fields")
        for (item in items) {
            val key = keys[item.id] ?: continue
            val deferred = pending?.getBundle(key)?.takeIf { it.getString("text") == item.value }
            val editor = layer.findViewWithTag<View>(item.id) as? EditText
            if (editor == null) {
                if (deferred != null) entries.putBundle(key, deferred)
                continue
            }
            if (deferred != null && deferred.getString("text") == editor.text.toString() &&
                (!editor.isEnabled || (deferred.getBoolean("focused") && !editor.isFocused && !editor.hasWindowFocus()))) {
                entries.putBundle(key, deferred)
                continue
            }
            entries.putBundle(key, Bundle().apply {
                putString("text", editor.text.toString())
                putInt("start", editor.selectionStart)
                putInt("end", editor.selectionEnd)
                putBoolean("focused", editor.isFocused)
                putBoolean("ime", editor.isFocused && (restoreKeyboard === editor ||
                    ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == true))
            })
        }
        if (entries.isEmpty) return null
        return Bundle().apply {
            putString("route", route)
            putBundle("fields", entries)
        }
    }

    private fun restoreEditors() {
        val saved = pendingEditors ?: return
        if (saved.getString("route") != route || showingAbout || sheet != null) return
        val layer = fieldsHost ?: return
        if (!editorsReady) return
        val keys = editorKeys()
        val entries = saved.getBundle("fields") ?: return
        val waiting = Bundle()
        // A definitive page can publish a field before it can accept focus.
        val models = items.filter { it.kind == "edit" }.associateBy { keys[it.id] }
        for (key in entries.keySet()) {
            val entry = entries.getBundle(key) ?: continue
            val item = models[key] ?: continue
            if (entry.getString("text") != item.value) continue
            val editor = layer.findViewWithTag<EditText>(item.id)
            if (editor == null || !editor.isEnabled) {
                waiting.putBundle(key, entry)
                continue
            }
            val text = editor.text
            if (entry.getString("text") != text.toString()) continue
            if (entry.getBoolean("focused")) {
                if (!editor.requestFocus()) {
                    waiting.putBundle(key, entry)
                    continue
                }
                if (entry.getBoolean("ime")) {
                    restoreKeyboard = editor
                    editor.post { if (restoreKeyboard === editor) showRestoredKeyboard() }
                }
            }
            val start = entry.getInt("start", -1)
            val end = entry.getInt("end", -1)
            if (start in 0..text.length && end in 0..text.length) editor.setSelection(start, end)
        }
        pendingEditors = if (waiting.isEmpty) null else Bundle(saved).apply { putBundle("fields", waiting) }
    }

    @Keep
    private fun dispatch(id: String, value: String) {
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
        val spinner = onboardingLoading ?: ProgressBar(layer.context).apply {
            tag = "onboarding.loading"
            isIndeterminate = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            indeterminateTintList = ColorStateList.valueOf(NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.FILLED_FILL))
        }.also { onboardingLoading = it }
        ViewCompat.setStateDescription(spinner, item.label)
        val left = bounds[offset + 1]
        val top = bounds[offset + 2]
        val width = bounds[offset + 3] - left
        val height = bounds[offset + 4] - top
        val old = spinner.layoutParams as? FrameLayout.LayoutParams
        if (old?.width == width && old.height == height && old.leftMargin == left && old.topMargin == top) return
        val params = FrameLayout.LayoutParams(width, height, Gravity.LEFT or Gravity.TOP)
        params.leftMargin = left
        params.topMargin = top
        if (spinner.parent == null) layer.addView(spinner, params) else spinner.layoutParams = params
    }

    private fun retireOnboardingLoading() {
        val indicator = onboardingLoading ?: return
        onboardingLoading = null
        (indicator.parent as? ViewGroup)?.removeView(indicator)
    }

    private fun release(lostSize: Boolean = false) {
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
        validatedEditors.forEach(ValidatedEditText::release)
        validatedEditors.clear()
        restoreKeyboard = null
        // A confirmation owns a separate window and remains usable above a zero-size caller.
        if (!lostSize) dismissConfirmation()
        incidentFrame?.let(NativeIncidentGestures::clear)
        incidentFrame = null
        blobBinding.unmount()
        if (feedbackHost === host || !started || lostSize) feedback.reset()
        if (handle != 0L) RendererBridge.nativeClose(handle)
        handle = 0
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
        surface = null
        lastWidth = -1
    }

    override fun close() {
        checkMain()
        if (closed) return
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
        const val EDITOR_STATE = "reverb.native.window.editors"
        fun checkMain() = check(Looper.myLooper() === Looper.getMainLooper()) { "NativeReverbWindow requires the main thread" }
    }
}
