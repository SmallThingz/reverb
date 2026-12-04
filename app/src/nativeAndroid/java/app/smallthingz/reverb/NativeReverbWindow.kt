package app.smallthingz.reverb

import android.content.res.Configuration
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
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.math.roundToInt

internal object ReverbAndroidRuntime {
    private val library by lazy { System.loadLibrary("reverb_ui") }

    @JvmStatic
    fun ensureLoaded() = library
}

internal data class NativeSettingsGeometry(val clearanceWidthDp: Int = 104, val tileGutterDp: Int = 16) {
    init { require(clearanceWidthDp >= 0 && tileGutterDp >= 0) }
}

/** One main-thread owner per Activity host. Call close before replacing the host. */
@Keep
internal class NativeReverbWindow(
    private val activity: ComponentActivity,
    private val host: FrameLayout,
    private val blobBinding: NativeBlobBinding,
    private val settingsGeometry: NativeSettingsGeometry = NativeSettingsGeometry(),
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
    internal var trimAppearance = NativeLibraryTrimAppearance()
        set(value) {
            checkMain()
            if (field == value) return
            field = value
            if (route == "library" && items.any { it.id.endsWith(".trim-heading") }) render(true)
        }

    @Keep private fun libraryTrimMetrics() = trimAppearance.metrics(host.resources.displayMetrics.density)

    private fun bindTrimGeometry(geometry: IntArray) {
        val heading = items.firstOrNull { it.id.endsWith(".trim-heading") }
        trimHeading.bind(heading?.let { contentHost?.findViewWithTag<android.widget.TextView>(it.id) }, trimAppearance)
        if (route != "library") return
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
    private val bufferPose = bufferProjection::pose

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

    private val calibrationSlots = NativeSettingsCalibrationSlots(::dispatch)
    private val dropdownSlots = NativeSettingsDropdownSlots(::dispatch)
    private val pinnedToolbar = NativeSettingsPinnedToolbar()
    private val actionFocus = NativeWindowActionFocus()
    private val validatedEditors = mutableSetOf<EditText>()
    private val recordingRows = NativeLibraryRecordingRows(::rememberMenuAnchor)
    private val anchoredMenu = NativeWindowAnchoredMenu(activity, ::menuRouteLive, ::ownsMenuRow, onAction)
    private var mountedContextDark = dark
    private var incidentFrame: ViewGroup? = null
    private var pendingEditors = activity.savedStateRegistry.consumeRestoredStateForKey(EDITOR_STATE)
    private var surface: FrameLayout? = null
    private val feedback = NativeFeedbackOverlay(host)
    private var feedbackEvent: FeedbackEvent? = null

    private var feedbackRouteAllowed = false
    private var feedbackSuppressed = false

    val canShowFeedback: Boolean
        get() = started && !closed && !feedbackSuppressed && feedbackRouteAllowed && host.isShown &&
            host.windowVisibility == View.VISIBLE && host.hasWindowFocus() && host.width > 0 && host.height > 0

    fun setFeedbackSuppressed(suppressed: Boolean) {
        checkMain()
        if (closed || suppressed == feedbackSuppressed) return
        feedbackSuppressed = suppressed
        if (suppressed) {
            feedbackEvent = null
            feedback.reset()
        }
    }

    fun showFeedback(event: FeedbackEvent?) {
        checkMain()
        if (closed) return
        feedbackEvent = event.takeIf { canShowFeedback }
        renderFeedback()
    }

    private fun renderFeedback() {
        if (canShowFeedback) feedback.bind(feedbackEvent, route, dark)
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
    private var rowTops = emptyMap<String, Int>()

    private fun rowTop(id: String): Int? = rowTops[id]

    private val selectionToolbar = NativeLibrarySelectionToolbar(
        open = { content, backdrop, fields -> nativeOpen(content, backdrop, fields, activity.classLoader) },
        present = { window, toolbar, width, height ->
            val previous = drawingPreview
            drawingPreview = true
            try {
                nativePresent(window, encodePage("library", NativePage("", toolbar)), width, height,
                    host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                    host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp)
            } finally { drawingPreview = previous }
        }, close = ::nativeClose)

    internal fun librarySelectionBackFrame(target: NativeLibrarySelectionBackTarget, active: Boolean, progress: Float, edge: Int) {
        checkMain()
        val eligible = started && !closed && !awaitingPage && !showingAbout && route == "library" &&
            sheet == null && !anchoredMenu.active && selectionPublished
        selectionToolbar.frame(target, active, progress, edge, contentHost.takeIf { eligible })
    }

    internal fun libraryDetailBackFrame(target: NativeLibraryDetailBackTarget, active: Boolean, progress: Float, edge: Int) {
        checkMain()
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
        pendingPosition = ViewportRestore(destination, if (reveal == null) rows.toList() else emptyList(),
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
                val slot = catalog.measuredIndex(request.reveal.rowId) ?: return@postOnAnimation
                if (slot < 0) {
                    request.reveal.finish()
                    pendingPosition = null
                    requestLibraryWindow(viewport)
                    return@postOnAnimation
                }
                catalog.revealY(request.reveal.rowId) ?: return@postOnAnimation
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
    private var lastWidth = -1
    private var lastHeight = -1
    private var lastRtl: Boolean? = null
    private var lastFontScale = -1f
    private var lastIncidentLocales: android.os.LocaleList? = null
    private var lastDensity = -1f
    private val resized = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> render(false) }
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
        if (route == "library" && viewport != null) {
            // The scroll gesture, installed listener and pinned rows belong to this viewport.
            // Re-resolve palette attributes from its retained widget context.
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
        homeRange?.let { view ->
            if (route != "home" || page.sheet != null ||
                page.items.none { it.kind == "library-range" && it.id == view.tag }) detachHomeRange()
        }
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
        feedbackRouteAllowed = page.sheet == null && menu == null && route != "onboarding" && route != "about" &&
            !(route == "library" && page.items.any { it.id.endsWith(".undo") })
        if (!feedbackRouteAllowed) showFeedback(null)
        // The About owner mounts a separate modal window over the last activity scene.
        if (showingAbout) {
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
        val nextPager = page.onboardingPager.takeIf { route == "onboarding" }
        if ((onboardingModel == null) != (nextPager == null)) release()
        onboardingModel = nextPager
        val catalogChanged = catalog.publish(page.libraryWindow)
        val sameScene = libraryInfo === previousInfo && !menuChanged && !aboutChanged && !catalogChanged &&
            handle != 0L && !firstPresentation && packet != null && this.route == route &&
            title == page.title && editorsReady == page.editorsReady && sheet == page.sheet
        if (sameScene && items == page.items) {
            if (libraryInfo != null) bindVisibleInfo()
            return
        }
        if (sameScene && route == "library" && page.libraryWindow != null && bindSaveProgress(page.items)) {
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
        packet = encodePage(route, page)
        packetNeedsEncoding = false
        render(true)
    }

    /** Record an inert preview using the same JNI layout and paint path as the live scene. */
    fun motionPreview(route: String, page: NativePage): android.graphics.Picture? {
        val width = host.width
        val height = host.height
        if (!started || closed || width <= 0 || height <= 0) return null
        val range = rangeKey(route, page.items)
        if (range != null) {
            // A Range picture must reflect the actual scrolled body, caret and puck. Taking it
            // from the mounted layers also avoids binding editable peers against a live draft.
            val footer = rangeFooter?.takeIf { it.draft == range } ?: return null
            val viewport = scroll ?: return null
            return android.graphics.Picture().apply {
                val canvas = beginRecording(width, height)
                try {
                    for (layer in arrayOf<View>(viewport, footer)) {
                        val save = canvas.save()
                        try {
                            canvas.translate(layer.left.toFloat(), layer.top.toFloat())
                            canvas.clipRect(0, 0, layer.width, layer.height)
                            // View.draw normally receives its scroll translation from drawChild.
                            canvas.translate(-layer.scrollX.toFloat(), -layer.scrollY.toFloat())
                            layer.draw(canvas)
                        } finally { canvas.restoreToCount(save) }
                    }
                } finally { endRecording() }
            }
        }
        if (route == "onboarding" && page.onboardingPager != null) {
            onboardingHost?.let { surface ->
                val picture = android.graphics.Picture()
                val canvas = picture.beginRecording(width, height)
                try { surface.draw(canvas) } finally { picture.endRecording() }
                return picture
            }
        }
        val layers = FrameLayout(host.context)
        val content = FrameLayout(host.context)
        val fields = FrameLayout(host.context).also(NativeLibraryRangeSlots::markPreview)
        layers.layoutDirection = host.layoutDirection
        layers.addView(content)
        layers.addView(fields)
        ReverbAndroidRuntime.ensureLoaded()
        val temporary = nativeOpen(content, layers, fields, activity.classLoader)
        val previewTrim = if (route == "library") NativeLibraryTrimButtons(null) else null
        val wasUpdating = updating
        updating = true
        drawingPreview = true
        try {
            val previewCatalog = NativeLibraryWindowHost().apply { publish(page.libraryWindow) }
            previewTrim?.prepare(fields, page.items, dark, true)
            val rename = NativeLibraryRenameField.prepare(fields, page.items, previewCatalog.model != null, dark, null)
            fun presentPreview(bytes: ByteArray?) = nativePresent(temporary, bytes, width, height,
                host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp)
            var geometry = presentPreview(previewCatalog.packet(encodePage(route, page), page.items))
            if (route == "incidents") geometry = fitIncidentDetails(page.items, content, geometry) { presentPreview(null) }
            rename?.place(page.items, geometry)
            previewTrim?.place(page.items, geometry)
            page.items.firstOrNull { it.id.endsWith(".trim-heading") }?.let {
                NativeLibraryTrimHeading().bind(content.findViewWithTag<android.widget.TextView>(it.id), trimAppearance)
            }
            layers.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            layers.layout(0, 0, width, height)
            return android.graphics.Picture().apply {
                val canvas = beginRecording(width, height)
                try {
                    layers.draw(canvas)
                    if (route == "settings") tileRows.drawPreview(canvas, page.items, geometry)
                    if (route == "home" || route == "library") drawRangeControlsPreview(canvas, route, page, geometry)
                } finally { endRecording() }
            }
        } finally {
            try { nativeClose(temporary) } finally {
                drawingPreview = false
                updating = wasUpdating
                previewTrim?.clear()
            }
        }
    }

    private fun currentPacket(): ByteArray? {
        if (packetNeedsEncoding) {
            packet = encodePage(route, title, items)
            packetNeedsEncoding = false
        }
        return packet
    }

    private fun encodePage(route: String, page: NativePage) = encodePage(route, page.title, page.items)

    private fun encodePage(route: String, title: String, items: List<NativeItem>): ByteArray {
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
            for (item in items) {
                string(item.id)
                string(item.label)
                string(item.value)
                string(if (route == "settings") NativeSettingsTileRows.kind(item) ?: item.kind else item.kind)
                stream.writeBoolean(item.enabled)
                stream.writeBoolean(item.checked)
            }
        }
        return bytes.toByteArray()
    }

    private fun attach() {
        ReverbAndroidRuntime.ensureLoaded()
        mountedContextDark = dark
        val theme = if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
        val context = ContextThemeWrapper(activity, theme)
        val viewport = object : NativeLibraryRefreshViewport(context,
            admitsDismiss = { started && !closed && !awaitingPage && !showingAbout && sheet == null && route == "library" &&
                items.any { it.id == "nav:back" && it.enabled } },
            dismiss = { dispatch("nav:back", "") },
        ) {
            override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
                super.onScrollChanged(l, t, oldl, oldt)
                requestLibraryWindow(this)
                if (!updating) bindVisibleInfo()
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                post { if (scroll === this) bindVisibleInfo() }
            }

            override fun onDetachedFromWindow() {
                if (scroll === this) infoPanel.clear()
                super.onDetachedFromWindow()
            }

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                if (hasWindowFocus && scroll === this && started && !awaitingPage && !updating) {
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
        handle = nativeOpen(content, layers, inputLayer, activity.classLoader)
        contentHost = content
        fieldsHost = inputLayer
        surface = layers
        viewport.viewTreeObserver.addOnGlobalLayoutListener(captureLayout)
        viewport.addOnLayoutChangeListener(resized)
        scroll = viewport
        host.addView(viewport, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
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
                    view.bottom > viewport.scrollY && view.top < viewport.scrollY + viewport.height
            }
        } else null
        infoPanel.bind(viewport, host, info, key, items, data, child)
    }

    private fun requestLibraryWindow(viewport: ScrollView) {
        pendingPosition?.takeIf { it.reveal != null && (it.reveal.active == false || !it.ownsRoute()) }?.let {
            it.reveal?.finish()
            pendingPosition = null
        }
        catalog.update(viewport) { started && !closed && !awaitingPage && !showingAbout &&
            sheet == null && route == "library" && scroll === viewport && pendingPosition == null }
    }

    private fun render(changed: Boolean) {
        if (!started || awaitingPage || closed) return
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
                NativeOnboardingPagerHost(ContextThemeWrapper(activity, theme),
                    isCurrentMount = { mountedOnboardingPager() === it },
                    open = { content, layers, fields -> nativeOpen(content, layers, fields, activity.classLoader) },
                    paint = { scene, page, width, height, keys ->
                        onboardingKeys = keys
                        try { nativePresent(scene, encodePage("onboarding", page), width, height,
                            host.resources.displayMetrics.density, dark, host.layoutDirection == View.LAYOUT_DIRECTION_RTL,
                            host.resources.configuration.fontScale, settingsGeometry.clearanceWidthDp,
                            settingsGeometry.tileGutterDp)[0] } finally { onboardingKeys = null }
                    }, closeScene = ::nativeClose, action = ::dispatch).also {
                    onboardingHost = it
                    host.addView(it, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                }
            }
            mounted.bind(model)
            bindConfirmation()
            return
        }
        if (packet == null) return
        if (handle == 0L) attach()
        val viewport = checkNotNull(scroll)
        (viewport as? NativeCatalogScrollView)?.apply {
            darkThumb = dark
            catalogThumb = route == "library" || route == "incidents"
        }
        val refresh = items.firstOrNull { it.id == "library.refresh" && route == "library" && !showingAbout && sheet == null }
        (viewport as? NativeLibraryRefreshViewport)?.bindRefresh(refresh?.enabled == false,
            refresh?.let { { dispatch(it.id, "") } })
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
        if (!changed && lastWidth == width && lastHeight == height && lastDensity == density &&
            lastRtl == rtl && lastFontScale == fontScale && lastIncidentLocales == incidentLocales) return
        updating = true
        try {
            selectionToolbar.beforeLayout()
            detailBackVisuals.beforeLayout()
            bufferProjection.unbind()
            actionFocus.begin(host.findFocus())
            recordingRows.begin()
            val rename = NativeLibraryRenameField.prepare(checkNotNull(fieldsHost), items, catalog.model != null, dark, ::dispatch)
            if (route == "library") {
                trimButtons.prepare(checkNotNull(fieldsHost), items, dark, !showingAbout && sheet == null && !anchoredMenu.active)
            } else trimButtons.clear()
            // A provisional Settings page removes its old controls. A queued accessibility
            // action can still hold the actual Android View after native-ui revoked its token.
            val previousSettingsInputs = if (route == "settings" && !editorsReady && items.any { it.id == "loading" }) {
                val oldScene = contentHost?.getChildAt(0) as? ViewGroup
                val oldControls = oldScene?.getChildAt(1) as? ViewGroup
                buildList<View> {
                    addAll(validatedEditors)
                    if (oldControls != null) for (i in 0 until oldControls.childCount) add(oldControls.getChildAt(i))
                }
            } else emptyList()
            fun presentScene(bytes: ByteArray?) = nativePresent(handle, bytes, width, height, density, dark, rtl, fontScale,
                settingsGeometry.clearanceWidthDp, settingsGeometry.tileGutterDp)
            var geometry = try {
                val payload = if (changed || progressPacketPending || lastWidth < 0)
                    catalog.packet(checkNotNull(currentPacket()), items) else null
                presentScene(payload)
            } catch (failure: Throwable) {
                catalog.invalidateSubmission()
                progressPacketPending = true
                throw failure
            }
            catalog.presented()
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
            rename?.place(items, geometry)
            trimButtons.place(items, geometry)
            bindTrimGeometry(geometry)
            recordingRows.end()
            footer?.bind(items, actionFocus)
            actionFocus.end()
            bindFieldValidation()
            val layers = checkNotNull(surface)
            val scene = contentHost?.getChildAt(0) as? ViewGroup
            val controls = scene?.getChildAt(1) as? ViewGroup
            bindIncidentGestures(controls)
            anchoredMenu.bind(dark)
            if (route == "settings" && controls != null) pinnedToolbar.bind(controls, viewport, items, dark)
            else pinnedToolbar.clear()
            if (route == "settings" && !showingAbout) {
                tileRows.bind(checkNotNull(fieldsHost), items, geometry, sheet == null && !anchoredMenu.active, dark)
            } else tileRows.clear()
            bindConfirmation()
            restoreEditors()
            if (renameFocus != null) viewport.post { if (scroll === viewport) promoteRenameFocus() }
            val contentHeight = geometry[0]
            val tops = mutableMapOf<String, Int>()
            var mounted = false
            var calibrationMounted = false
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
                if (geometry[offset] == -1) {
                    anchor = catalog.measured(geometry, offset + 1, viewport.scrollY)
                    break
                }
                val item = items[geometry[offset]]
                tops[item.id] = geometry[offset + 2]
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
                if (item.kind == "settings-dropdown" && route == "settings") {
                    val anchor = if (showingAbout || sheet != null) item.copy(enabled = false) else item
                    dropdownSlots.bind(checkNotNull(fieldsHost), anchor, geometry, offset)
                    dropdownIds.add(item.id)
                }
                if (route == "settings" && (item.kind == "settings-curve" || item.kind == "settings-calibration")) {
                    calibrationSlots.bind(checkNotNull(fieldsHost), item, dark, geometry, offset)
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
            if (!wheelPlaced) releaseDurationWheel()
            if (!homeRangePlaced) detachHomeRange()
            if (!puckPlaced) fineSeek.clear()
            if (!calibrationMounted) calibrationSlots.clear()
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
            if (route == "library" && !showingAbout && sheet == null && !anchoredMenu.active) {
                val range = items.firstOrNull { it.kind == "library-range" }
                if (range != null) NativeLibraryRangeSlots.bindTimeReadout(range.id, checkNotNull(contentHost))
            }
            detailBackVisuals.afterLayout()
            rowTops = tops
            val incidentRows = if (route == "incidents") tops.keys.filter { id ->
                id.startsWith("day.") || id.startsWith("group.") || id.startsWith("row.")
            } else emptyList()
            if (incidentRows != measuredIncidentRows) {
                if (pendingPosition?.let { it.route == "incidents" && it.rows == measuredIncidentRows } == true)
                    pendingPosition = null
                measuredIncidentRows = incidentRows
            }
            val target = anchor
            if (target != null && pendingPosition == null) {
                catalog.placeAnchor(viewport, target) { scroll === viewport && pendingPosition == null &&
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
        } finally {
            updating = false
        }
    }

    private fun bindHomeRange(item: NativeItem, geometry: IntArray, offset: Int) {
        val parent = checkNotNull(fieldsHost)
        val view = NativeLibraryRangeSlots.published(item.id) ?: return detachHomeRange()
        val controls = nativeHomeTimelineControls(view)
        if (homeRange !== view || homeTimeline !== controls) detachHomeRange()
        val timeline = android.graphics.Rect(geometry[offset + 1], geometry[offset + 2],
            geometry[offset + 3], geometry[offset + 4])
        val appearance = controls?.appearance ?: NativeHomeTimelineAppearance()
        val wave = appearance.waveformBounds(timeline, parent.resources.displayMetrics.density)
        val old = view.layoutParams as? FrameLayout.LayoutParams
        if (view.parent !== parent || old == null || old.leftMargin != wave.left || old.topMargin != wave.top ||
            old.width != wave.width() || old.height != wave.height()) {
            NativeLibraryRangeSlots.mount(parent, item.id, wave.left, wave.top, wave.width(), wave.height())
        }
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
    private fun bindRecordingRow(button: android.widget.Button, id: String, selected: Boolean, rippleColor: Int) {
        if (!updating || button.parent !== fieldsHost) return
        actionFocus.bind(button, route, id)
        val label = if (selected) R.string.recording_deselect else R.string.recording_select
        recordingRows.bind(button, id, selected, activity.getString(label), rippleColor, ::dispatch)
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
        if (route == "library") return view.parent === fieldsHost && recordingRows.owns(view, id)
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
            window = NativeConfirmationWindow(activity) { id -> deliverConfirmation(window, destination, id) }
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
        val mounted = mutableSetOf<EditText>()
        for (item in items) {
            if (item.kind != "edit") continue
            val editor = layer.findViewWithTag<View>(item.id) as? EditText ?: continue
            mounted.add(editor)
            NativeFieldValidation.bind(editor, item.label, item.validationError, item.trimBoundaryProgress)
        }
        (validatedEditors - mounted).forEach(NativeFieldValidation::release)
        validatedEditors.clear()
        validatedEditors.addAll(mounted)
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

    private fun release(lostSize: Boolean = false) {
        host.removeCallbacks(retireEmptyHost)
        host.removeCallbacks(reconcileCapture)
        captureMeasure.clear()
        selectionToolbar.clear()
        infoGeometry = null
        progressPacketPending = false
        onboardingHost?.let {
            onboardingHost = null
            it.retire()
            host.removeView(it)
        }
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
        trimButtons.clear()
        trimHeading.bind(null, trimAppearance)
        calibrationSlots.clear()
        dropdownSlots.clear()
        catalog.reset()
        pinnedToolbar.clear()
        actionFocus.clear()
        recordingRows.clear()
        validatedEditors.forEach(NativeFieldValidation::release)
        validatedEditors.clear()
        restoreKeyboard = null
        // A confirmation owns a separate window and remains usable above a zero-size caller.
        if (!lostSize) dismissConfirmation()
        incidentFrame?.let(NativeIncidentGestures::clear)
        incidentFrame = null
        blobBinding.unmount()
        feedback.reset()
        if (handle != 0L) nativeClose(handle)
        handle = 0
        // The screen can still own its range view (and raster handle) while resized to zero.
        // Leave it parentless so it cannot keep the retired viewport and all its peers alive.
        fieldsHost?.removeAllViews()
        scroll?.let { viewport ->
            scrollPosition = viewport.scrollY
            if (viewport.viewTreeObserver.isAlive) viewport.viewTreeObserver.removeOnGlobalLayoutListener(captureLayout)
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
        release()
        closed = true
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

    private external fun nativeOpen(host: FrameLayout, backdrop: FrameLayout, fields: FrameLayout, loader: ClassLoader): Long
    private external fun nativePresent(handle: Long, page: ByteArray?, width: Int, height: Int, density: Float, dark: Boolean, rtl: Boolean, fontScale: Float, clearanceWidthDp: Int, tileGutterDp: Int): IntArray
    private external fun nativeClose(handle: Long)

    private companion object {
        const val EDITOR_STATE = "reverb.native.window.editors"
        fun checkMain() = check(Looper.myLooper() === Looper.getMainLooper()) { "NativeReverbWindow requires the main thread" }
    }
}
