package app.smallthingz.reverb

import smallthingz.ui.components.NativeWindowInsetsBinding
import smallthingz.ui.components.NativeFloatingPredictiveMotion

import smallthingz.ui.input.phase.NativePointerLayerShape
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.scroll.NativeVerticalPhaseBinding
import smallthingz.ui.scroll.NativeVerticalScrollAccessibilityBinding
import smallthingz.ui.scroll.NativeVerticalScrollState
import smallthingz.ui.scroll.NativeVerticalViewport
import smallthingz.ui.scroll.nativeBringIntoViewLocalRect
import smallthingz.ui.input.NativeAndroidInteropHost
import smallthingz.ui.input.phase.NativeAndroidInteropNode
import smallthingz.ui.input.phase.NativeClickPhaseEndpoint
import smallthingz.ui.input.phase.NativeClickPhaseHost
import smallthingz.ui.input.phase.NativeClickPhaseNode
import smallthingz.ui.input.phase.NativeDragPointerChange
import smallthingz.ui.input.phase.NativeViewPhasePointerNode
import smallthingz.ui.input.phase.NativeViewPointerHitLayout
import smallthingz.ui.input.phase.NativeWindowPointerCoordinates
import smallthingz.ui.input.phase.PhasePointerRoot
import smallthingz.ui.text.view.NativeTextSemanticsClip
import smallthingz.ui.text.view.NativeTextSemanticsClipPolicy
import smallthingz.ui.text.view.NativeTextSemanticsTransformPolicy
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.geometry.Offset
import smallthingz.ui.geometry.Size
import smallthingz.ui.graphics.Matrix
import smallthingz.ui.reverb.onboarding.ReverbOnboardingScreenLayout
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.nativeui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Equivalent of rememberPagerState/three rememberScrollState saver payloads. */
internal data class NativeOnboardingViewportSavedState(
    val page: Int = 0,
    val offsetFraction: Float = 0f,
    val verticalPositions: List<Int> = listOf(0, 0, 0),
) {
    init { require(page in 0..2 && offsetFraction in -.5f.. .5f && verticalPositions.size == 3) }
}

/**
 * The existing Activity/window supplies its actual safeDrawing insets and immutable environment.
 * Owner publishes draft/permission state; this renderer owns only the ONE pager/navigation state.
 * No new permission prompts, screen-state bus, Composition, DSL runtime or alternate render tree.
 *
 * The real host owns pager/vertical placement, one window accessibility queue, source occlusion,
 * predictive motion and insets. Source compilation is not native parity evidence; the isolated
 * full-screen fixture retains exact pixels/actions/restoration checks before production routing.
 */
internal class NativeOnboardingScreenView private constructor(
    context: Context,
    private var environment: ReverbViewEnvironment,
    initialState: OnboardingPageContentState,
    private val lifecycleOwner: LifecycleOwner,
    private val actions: OnboardingPageActions,
    private val onFinish: () -> Unit,
    private val pointer: OnboardingPointerGeometry,
    parentScope: CoroutineScope,
    private val dispatcher: OnBackPressedDispatcher,
    private val restored: NativeOnboardingViewportSavedState,
    externalWindowText: NativeWindowTextAccessibilityOwner?,
    observeWindowInsets: Boolean,
) : PhasePointerRoot(
    context, pointer.coordinates::rootToScreen, pointer.coordinates::coordinates,
    pointer.rootLayout, pointer.coordinates::begin,
), AutoCloseable {
    override fun focusableViewAvailable(view: View) {
        // Source clickables are virtual Compose focus nodes: enabling Back does not announce a new
        // Android child to ViewRoot and steal focus after a semantic click. Explicit requestFocus
        // and keyboard traversal still use the existing native focus path. Real AndroidView widgets
        // retain their platform availability behavior.
        if (view !is NativeClickPhaseHost) super.focusableViewAvailable(view)
    }

    private val ownerJob = SupervisorJob(parentScope.coroutineContext[Job])
    // Caller supplies the ONE reviewed native window runtime: preserve its lifecycle-gated frame
    // clock and duration-scale context. Replacing either with raw AndroidUiDispatcher is incorrect.
    private val scope = CoroutineScope(parentScope.coroutineContext + ownerJob)
    private val frames = requireNotNull(scope.coroutineContext[MonotonicFrameClock])
    private val density = environment.textDensity
    private val navigation = NativeOnboardingNavigationState()
    private var state = initialState
    private var closed = false
    private var reportedPage = -1
    private var pageFacts = initialState.facts()
    private var planFrom = 0
    private var planTo = pageFacts or (1 shl 21)
    private var plans = LibraryRouter.firstRunPages(planFrom, planTo)
    private var pendingPages = 0
    private var lastChromeFacts = -1
    private var chrome = 0
    private var contentLaidOut = false
    private var safeDrawing = Rect()
    private val screenLayout = ReverbSlotLayout()
    private var inputScope: CoroutineScope? = null
    private var inputJob: Job? = null
    private var backFrameJob: Job? = null
    private var backEdge = BackEventCompat.EDGE_NONE
    // Same released rememberPredictiveBackMotion helper as About; reuse the reviewed scalar engine.
    private val backMotion = NativeFloatingPredictiveMotion()
    private val pager = NativeOnboardingPager(scope, density, onChanged = ::pagerChanged)
    private val pageArea = ReverbOnboardingScreenLayout.createPageArea(context)
    private val overscroll = NativeHorizontalOverscroll(context, density,
        ReverbOnboardingScreenLayout.overscrollColor(environment.palette)) { invalidate() }
    private val scrolling = NativeOnboardingPagerScrollOwner(pager, overscroll) {
        this::viewport.isInitialized && viewport.isAttachedToWindow
    }
    private val scrollStates = List(3) { NativeVerticalScrollState(restored.verticalPositions[it]) }
    private val typography = ReverbOnboardingScreenLayout.typography(environment)
    private val pages: List<OnboardingPageContentView> = List(3) { page -> createPage(page, initialState, plans) }
    private lateinit var viewport: NativeOnboardingPlacedPagerViewport
    private lateinit var horizontal: NativeOnboardingPagerPhaseBinding
    private val vertical = java.util.IdentityHashMap<NativeVerticalViewport, NativeVerticalPhaseBinding>()
    private val verticalAccessibility = java.util.IdentityHashMap<NativeVerticalViewport, NativeVerticalScrollAccessibilityBinding>()
    private val footer = OnboardingFooterView(context, environment, inputRoot = { this })
    private var preview: OnboardingPageContentView? = null
    private var footerActions: AutoCloseable? = null
    private var footerText: AutoCloseable? = null
    val sourceTextTransforms = NativeTextSemanticsTransformPolicy(::populateSourceTextTransform)
    private val windowText = externalWindowText ?: NativeWindowTextAccessibilityOwner(
        this, NativeTextSemanticsClipPolicy(::sourceWindowTextClip),
        rootContentClip = { smallthingz.ui.geometry.Rect(0f, 0f, width.toFloat(), height.toFloat()) },
        transformPolicy = sourceTextTransforms)
    var externalAccessibilityOcclusion: () -> List<android.graphics.Rect> = { emptyList() }
    private val accessibility = NativeOnboardingAccessibility(this, { viewport }, { preview }, footer,
        externalOcclusion = { externalAccessibilityOcclusion() }, transformPolicy = sourceTextTransforms,
        additionalSemanticLeaf = { it is SilenceCurveView })
    private val scrollEvents = windowText.openScrollEvents(scope,
        onScrollGeometryChanged = { invalidate() },
        // Actual native Views own their live focus bounds; there is no copied semantics cache.
        onBatchFinished = {},
    )
    private lateinit var pagerAccessibility: NativeOnboardingPagerAccessibility
    private val insets = if (observeWindowInsets) NativeWindowInsetsBinding(this) { delivered ->
        val value = delivered.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() or
            androidx.core.view.WindowInsetsCompat.Type.ime() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
        setSafeDrawingInsets(Rect(value.left, value.top, value.right, value.bottom))
    } else null
    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackStarted(event: BackEventCompat) {
            beginBack()
            backEdge = event.swipeEdge
            applyMotion()
        }
        override fun handleOnBackProgressed(event: BackEventCompat) {
            if (!backMotion.active) beginBack()
            backEdge = event.swipeEdge
            backMotion.progressed(event.progress)
            applyMotion()
        }
        override fun handleOnBackCancelled() = cancelBack()
        override fun handleOnBackPressed() {
            if (!backMotion.active || backMotion.hasContinuation) beginBack() // New ordinary Back replaces an earlier commit stream.
            if (backMotion.committed()) {
                applyMotion()
                finishBackCommit()
            } else scheduleBackFrames()
        }
    }

    init {
        pointer.root = this
        clipChildren = false
        clipToPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        viewport = NativeOnboardingPlacedPagerViewport(context, pager, density, pages, overscroll, frames, scope) {
            // Geometry/membership changes alone do not mutate the retained per-page scroll state.
            pointer.retireRemovedClicks()
        }
        horizontal = NativeOnboardingPagerPhaseBinding(viewport, pager, scrolling,
            { requireNotNull(inputScope) }, { ViewConfiguration.get(context).scaledTouchSlop.toFloat() },
            { ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat() },
            { !stateIsFinishing && !backMotion.active })
        for (page in pages) {
            addVertical(page)
            page.connect(lifecycleOwner, actions)
            bindText(page)
        }
        pageArea.addView(viewport, FrameLayout.LayoutParams(-1, -1))
        addView(pageArea, FrameLayout.LayoutParams(-1, -1))
        addView(footer, FrameLayout.LayoutParams(-1, -2))
        pagerAccessibility = NativeOnboardingPagerAccessibility(viewport, pager, scope,
            accessibility.geometry, { userScrollEnabled }, accessibility::pagerNode, scrollEvents)
        viewport.sourceAccessibility = pagerAccessibility
        viewport.accessibilityDelegate = pagerAccessibility
        footerActions = footer.connect({ footerClick(true) }, { footerClick(false) })
        footerText = footer.bindTextAccessibility(windowText, accessibility) { child ->
            !closed && accessibility.node(child).present
        }
        dispatcher.addCallback(lifecycleOwner, backCallback)
        pager.requestScrollToPage(restored.page, restored.offsetFraction)
        publishState()
    }

    private val beyondBoundsFocus = NativePagerBeyondBoundsFocus(
        focused = ::findFocus,
        placed = { viewport.placedPages },
        existingPages = { viewport.focusPlacedPages() },
        userScrollEnabled = { userScrollEnabled },
        pageOf = { view ->
            var cursor: View? = view
            var found: Int? = null
            while (cursor != null && cursor !== this) {
                val index = pages.indexOf(cursor)
                if (index >= 0) { found = index; break }
                cursor = cursor.parent as? View
            }
            found
        },
        candidatesInPlacementOrder = { page ->
            buildList {
                fun visit(view: View) {
                    if (view.visibility != View.VISIBLE) return
                    if (view.isFocusable) add(view)
                    if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
                }
                visit(pages[page])
            }
        },
        rtl = { layoutDirection == View.LAYOUT_DIRECTION_RTL },
        pageBounds = { page -> nativeBringIntoViewLocalRect(this, pages[page].sourceVerticalViewport,
            smallthingz.ui.geometry.Rect(0f, 0f, pages[page].width.toFloat(), pages[page].height.toFloat())) },
        focusBounds = { view -> nativeBringIntoViewLocalRect(this, view,
            smallthingz.ui.geometry.Rect(0f, 0f, view.width.toFloat(), view.height.toFloat())) },
        withExtraPage = { page, block -> viewport.withFocusSearchPage(page, block) },
    )

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (super.dispatchKeyEvent(event)) return true // Descendant's activation/page key wins first.
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val forward = when (event.keyCode) {
            KeyEvent.KEYCODE_TAB -> !event.isShiftPressed
            KeyEvent.KEYCODE_NAVIGATE_NEXT -> true
            KeyEvent.KEYCODE_NAVIGATE_PREVIOUS -> false
            else -> {
                val direction = when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> smallthingz.ui.focus.FocusDirection.Left
                    KeyEvent.KEYCODE_DPAD_RIGHT -> smallthingz.ui.focus.FocusDirection.Right
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP -> smallthingz.ui.focus.FocusDirection.Up
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> smallthingz.ui.focus.FocusDirection.Down
                    else -> return false
                }
                return beyondBoundsFocus.moveDirectional(direction)
            }
        }
        return beyondBoundsFocus.move(forward)
    }

    private val stateIsFinishing get() = !state.controlsEnabled
    private val userScrollEnabled get() = !stateIsFinishing && !backMotion.active

    /** Replacement keeps draft state external; no per-page copy mutates an owner independently. */
    fun bind(value: OnboardingPageContentState) = bindPages(value, false)

    private fun bindPages(value: OnboardingPageContentState, reset: Boolean) {
        val shown = preview
        val facts = value.facts()
        val next = facts or value.changesFrom(state) or (if (reset) 1 shl 21 else 0) or
            (((shown?.page ?: -1) + 1) shl 25) or (pendingPages shl 27)
        // One projection for all pages. Repeated calibration samples require no JNI.
        if (planFrom != pageFacts || planTo != next) {
            planFrom = pageFacts
            planTo = next
            plans = LibraryRouter.firstRunPages(planFrom, planTo)
        }
        pageFacts = facts
        state = value
        // Publish before Android callbacks. A nested publication must reset
        // only the as-yet unapplied slots, never cancel the same input twice.
        pendingPages = 15
        for (page in pages) {
            pendingPages = pendingPages and (1 shl page.page).inv()
            page.bind(value, environment.palette, (plans ushr (page.page * 8)) and 255)
            if (pendingPages == 0) return // Superseded during dispatch.
        }
        pendingPages = 0
        if (shown != null && preview === shown && plans ushr 24 and 7 != 0)
            shown.bind(value.copy(interactionEnabled = false), environment.palette, plans ushr 24)
        if (stateIsFinishing && backMotion.active) cancelBack()
        publishState()
        pointer.retireRemovedClicks()
    }

    /** Activity palette preview keeps this same pager, drafts, gestures and semantic identities. */
    fun setPalette(palette: ReverbPalette) {
        if (environment.palette === palette) return
        environment = environment.withPalette(palette)
        overscroll.setGlowColor(ReverbOnboardingScreenLayout.overscrollColor(palette))
        bindPages(state, true)
    }

    /** Actual source Surface and pager clips outside each page subtree, including shared Activity ownership. */
    fun sourceWindowTextClip(view: View): NativeTextSemanticsClip =
        if (view === this || (this::viewport.isInitialized && view === viewport))
            NativeTextSemanticsClip.Rectangle(smallthingz.ui.geometry.Rect(
                0f, 0f, view.width.toFloat(), view.height.toFloat()))
        else NativeTextSemanticsClip.Unclipped

    /** Only this known port of the preview graphicsLayer overrides semantic transform math. */
    private fun populateSourceTextTransform(view: View, target: Matrix): Boolean {
        if (view !== preview) return false
        populateOnboardingPreviewSemanticTransform(target, view.width, view.height,
            view.translationX, view.translationY, view.scaleX, view.scaleY)
        return true
    }

    fun setSafeDrawingInsets(insets: Rect) {
        if (safeDrawing == insets) return
        safeDrawing = Rect(insets)
        requestLayout()
    }

    fun saveViewportState() = NativeOnboardingViewportSavedState(
        pager.currentPage, pager.currentPageOffsetFraction.coerceIn(-.5f, .5f),
        scrollStates.map { it.value },
    )

    private fun bindText(page: OnboardingPageContentView) {
        page.bindTextAccessibility(windowText, accessibility) { child -> !closed && accessibility.node(child).present }
    }

    private fun createPage(page: Int, value: OnboardingPageContentState, projection: Int) = OnboardingPageContentView(
        context, page, typography, density, environment.sharedFontResolver, value,
        environment.palette, scrollStates[page], frames, scope, scrolling.pageNestedHost,
        initialPlan = (projection ushr (page * 8)) and 255,
        inputRoot = { this },
        parentInterested = { change ->
            pages.getOrNull(page)?.sourceVerticalViewport?.let { vertical[it]?.interested(change) } == true ||
                (this::horizontal.isInitialized && horizontal.interested(change))
        },
    )

    private fun addVertical(page: OnboardingPageContentView) {
        val source = page.sourceVerticalViewport
        source.sourceAccessibilityNode = { accessibility.node(source) }
        source.sourceAccessibilityChildren = { accessibility.children(source) }
        verticalAccessibility[source] = NativeVerticalScrollAccessibilityBinding(source, scrollEvents) {
            !closed && accessibility.node(source).present
        }
        vertical[source] = NativeVerticalPhaseBinding(source,
            { ViewConfiguration.get(context).scaledTouchSlop.toFloat() },
            { ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat() },
            { change -> page.parent === viewport && horizontal.interested(change) })
    }

    private fun pagerChanged() {
        if (!this::viewport.isInitialized) return
        viewport.onPagerChanged()
        publishState()
    }

    private fun publishState() {
        val source = navigation.predictiveBackTarget?.sourcePage ?: -1
        val ready = inputScope != null && isAttachedToWindow && contentLaidOut && isShown && windowVisibility == VISIBLE
        val facts = (pageFacts and 0xfff) or (pager.settledPage shl 12) or (pager.targetPage shl 14) or
            ((source + 1) shl 16) or (if (stateIsFinishing) 1 shl 18 else 0) or
            (if (closed) 1 shl 19 else 0) or (if (ready) 1 shl 20 else 0) or
            (if (backMotion.active) 1 shl 21 else 0) or (if (pager.isScrollInProgress) 1 shl 22 else 0)
        // Pager offset changes every frame; discrete presentation facts rarely do.
        if (lastChromeFacts != facts) {
            chrome = LibraryRouter.route(0x4f430000, facts)
            lastChromeFacts = facts
        }
        footer.bind(chrome and 3, (chrome ushr 2) and 3, chrome and 16 != 0,
            stateIsFinishing, environment.palette)
        if (this::horizontal.isInitialized) horizontal.updateEnabled()
        backCallback.isEnabled = chrome and 32 != 0
        val visiblePage = (chrome ushr 6) - 1
        for (index in pages.indices) pages[index].pageInteractionAllowed(index == visiblePage)
        if (reportedPage != visiblePage) {
            reportedPage = visiblePage // Set before callback: owner publication may synchronously bind this screen.
            actions.pageChanged(visiblePage)
        }
    }

    private fun footerClick(previous: Boolean) {
        val target = navigation.footer(previous, pager.settledPage, pager.targetPage,
            pager.isScrollInProgress, backMotion.active)
        if (target == 3) return onFinish()
        if (target !in 0..2) return
        val owner = navigation.begin() // Acquired before coroutine dispatch, like the released callback.
        val job = scope.launch { pager.animateScrollToPage(target) }
        job.invokeOnCompletion { navigation.complete(owner); if (!closed) publishState() }
        navigation.attachCancellation(owner) { job.cancel() }
    }

    private fun beginBack() {
        backFrameJob?.cancel()
        navigation.predictiveBackTarget?.let(navigation::endPredictiveBack)
        // Pin before cancelling button animation; its cancellation may change settledPage.
        val target = navigation.beginPredictiveBack(pager.settledPage)
        pager.requestScrollToPage(target.sourcePage)
        backMotion.started()
        backEdge = BackEventCompat.EDGE_NONE
        replacePreview(target)
        applyMotion()
    }

    private fun replacePreview(target: OnboardingBackTarget) {
        clearPreview()
        if (target.sourcePage <= 0) return
        val visual = state.copy(interactionEnabled = false)
        val shown = createPage(target.destinationPage, visual, LibraryRouter.firstRunPages(0, visual.facts() or (1 shl 21)))
        preview = shown
        addVertical(shown)
        // Hidden source node, visible descendants, no permission/action owner.
        bindText(shown)
        pageArea.addView(shown, 0, FrameLayout.LayoutParams(-1, -1))
    }

    private fun clearPreview() {
        preview?.let { shown ->
            shown.close()
            pageArea.removeView(shown)
            vertical.remove(shown.sourceVerticalViewport)?.close()
            verticalAccessibility.remove(shown.sourceVerticalViewport)?.close()
        }
        preview = null
    }

    private fun cancelBack() {
        backFrameJob?.cancel()
        backFrameJob = null
        backMotion.cancelled()
        navigation.predictiveBackTarget?.let(navigation::endPredictiveBack)
        clearPreview()
        backEdge = BackEventCompat.EDGE_NONE
        applyMotion()
    }

    private fun scheduleBackFrames() {
        backFrameJob?.cancel()
        backFrameJob = scope.launch {
            while (isActive && backMotion.hasContinuation) {
                val completed = frames.withFrameNanos { time -> backMotion.frame(time, scope.coroutineContext[smallthingz.ui.MotionDurationScale]?.scaleFactor ?: 1f) }
                applyMotion()
                if (completed) finishBackCommit()
            }
        }
    }

    private fun finishBackCommit() {
        val target = navigation.predictiveBackTarget
        if (target != null && navigation.ownsPredictiveBack(target)) pager.requestScrollToPage(target.destinationPage)
        backMotion.finishCommitCallback()
        if (target != null) navigation.endPredictiveBack(target)
        clearPreview()
        backEdge = BackEventCompat.EDGE_NONE
        applyMotion()
    }

    private fun applyMotion() {
        val progress = if (backMotion.active) backMotion.progress.coerceIn(0f, 1f) else 0f
        val direction = predictiveBackHorizontalDirection(backEdge)
        ReverbOnboardingScreenLayout.applyPredictiveBack(viewport, preview, pageArea.width, direction, progress)
        publishState()
    }

    override fun onMeasure(w: Int, h: Int) {
        check(MeasureSpec.getMode(w) == MeasureSpec.EXACTLY && MeasureSpec.getMode(h) == MeasureSpec.EXACTLY)
        val width = MeasureSpec.getSize(w)
        val height = MeasureSpec.getSize(h)
        screenLayout.frame(width, height, density.density,
            safeDrawing.left, safeDrawing.top, safeDrawing.right, safeDrawing.bottom)
        screenLayout.measure(ReverbSlotLayout.FOOTER, footer)
        screenLayout.measure(ReverbSlotLayout.PAGE, pageArea, footer.measuredHeight)
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        screenLayout.place(ReverbSlotLayout.PAGE, pageArea, footer.measuredHeight)
        screenLayout.place(ReverbSlotLayout.FOOTER, footer, footer.measuredHeight)
        // View sets its first isLaidOut flag after this callback returns; our children are already
        // laid out here. Publish readiness now, without waiting for an unrelated second layout.
        contentLaidOut = true
        applyMotion()
    }

    override fun onAttachedToWindow() {
        contentLaidOut = false
        // Parent is attached before children: the horizontal binding asks for this attached scope.
        inputJob = SupervisorJob(ownerJob)
        inputScope = CoroutineScope(scope.coroutineContext + requireNotNull(inputJob))
        super.onAttachedToWindow()
    }

    override fun onDetachedFromWindow() {
        contentLaidOut = false
        inputJob?.cancel()
        inputJob = null
        inputScope = null
        cancelBack()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (this::viewport.isInitialized) publishState()
    }

    override fun close() {
        if (closed) return
        closed = true
        backCallback.remove()
        insets?.close()
        cancelPointerInput()
        pointer.close()
        cancelBack()
        horizontal.close()
        vertical.values.toList().forEach(AutoCloseable::close)
        vertical.clear()
        verticalAccessibility.values.toList().forEach(AutoCloseable::close)
        verticalAccessibility.clear()
        pagerAccessibility.close()
        scrollEvents.close()
        pages.forEach(AutoCloseable::close)
        footerActions?.close()
        footerText?.close()
        scope.cancel()
    }

    internal fun pointerNodes(view: View): List<NativeViewPhasePointerNode> {
        var pageParent: View? = view
        while (pageParent != null && pageParent !== this) {
            if (pageParent is OnboardingPageContentView && !pageParent.acceptsPointerInput) return emptyList()
            pageParent = pageParent.parent as? View
        }
        for (page in pages) page.pointerNodes(view).let { if (it.isNotEmpty()) return it }
        preview?.pointerNodes(view)?.let { if (it.isNotEmpty()) return it }
        if (view is SilenceCurveView) return pointer.androidLeaf(view)
        return when {
        view === viewport -> horizontal.nodes
        view is NativeVerticalViewport -> vertical[view]?.nodes ?: emptyList()
        view is NativeClickPhaseHost -> listOf(pointer.click(view, view.nativeClickEndpoint) { change ->
            var parent = view.parent
            while (parent is View) {
                if (parent is NativeVerticalViewport) return@click vertical[parent]?.interested(change) == true
                parent = parent.parent
            }
            false
        })
        else -> emptyList()
        }
    }

    internal fun isPager(view: View) = view === viewport
    internal fun isFooterButton(view: View) = view is NativeClickPhaseHost && view.parent === footer

    companion object {
        fun create(
            context: Context, environment: ReverbViewEnvironment, state: OnboardingPageContentState,
            lifecycleOwner: LifecycleOwner, actions: OnboardingPageActions, onFinish: () -> Unit,
            parentScope: CoroutineScope, dispatcher: OnBackPressedDispatcher,
            restored: NativeOnboardingViewportSavedState = NativeOnboardingViewportSavedState(),
            externalWindowText: NativeWindowTextAccessibilityOwner? = null,
            observeWindowInsets: Boolean = true,
        ): NativeOnboardingScreenView = NativeOnboardingScreenView(context, environment, state,
            lifecycleOwner, actions, onFinish, OnboardingPointerGeometry(environment),
            parentScope, dispatcher, restored, externalWindowText, observeWindowInsets)
    }
}

/** Input adapters for ACTUAL Views; no copied rendering/state hierarchy or per-frame registry. */
private class OnboardingPointerGeometry(private val environment: ReverbViewEnvironment) {
    lateinit var root: NativeOnboardingScreenView
    val coordinates = NativeWindowPointerCoordinates { root }
    private val clicks = java.util.IdentityHashMap<View, NativeClickPhaseNode>()
    private val androidLeaves = java.util.IdentityHashMap<View, NativeAndroidInteropNode>()
    val rootLayout: NativeViewPointerHitLayout = Layout { root }
    fun click(view: View, endpoint: NativeClickPhaseEndpoint, interested: (NativeDragPointerChange) -> Boolean) =
        clicks.getOrPut(view) { NativeClickPhaseNode(view, endpoint, interested) }

    fun androidLeaf(view: View): List<NativeViewPhasePointerNode> = listOf(androidLeaves.getOrPut(view) {
        NativeAndroidInteropNode(view, (view.parent as NativeAndroidInteropHost).nativeInteropRequests)
    })

    fun retireRemovedClicks() {
        fun belongs(view: View): Boolean {
            var cursor: View? = view
            while (cursor != null) {
                if (cursor === root) return true
                cursor = cursor.parent as? View
            }
            return false
        }
        clicks.keys.filterNot(::belongs).forEach { clicks.remove(it)?.cancel() }
        androidLeaves.keys.filterNot(::belongs).forEach { androidLeaves.remove(it)?.close() }
    }

    fun close() {
        clicks.values.forEach { it.cancel() }
        clicks.clear()
        androidLeaves.values.forEach { it.close() }
        androidLeaves.clear()
    }

    private inner class Layout(private val getView: () -> View) : NativeViewPointerHitLayout {
        private val view get() = getView()
        override val placed get() = view.isAttachedToWindow && view.visibility == View.VISIBLE
        override val size get() = Size(view.width.toFloat(), view.height.toFloat())
        override val minimumTouchTarget get() = ReverbOnboardingScreenLayout.minimumTouchTarget(environment.textDensity)
        override val nodes get() = root.pointerNodes(view)
        override val childrenInHitOrder: List<NativeViewPointerHitLayout> get() {
            val group = view as? ViewGroup ?: return emptyList()
            return (group.childCount - 1 downTo 0).map { index -> Layout { group.getChildAt(index) } }
        }
        override fun screenToLocal(screen: Offset) = coordinates.coordinates(view).local(screen)
        override fun withinLayerBounds(local: Offset): Boolean {
            val target = view
            val width = target.width.toFloat()
            val height = target.height.toFloat()
            val density = environment.textDensity
            return when {
                root.isPager(target) -> ReverbOnboardingScreenLayout.pagerHitContains(width, height, density, local)
                target is NativeVerticalViewport -> ReverbOnboardingScreenLayout.pageScrollHitContains(width, height, density, local)
                target is SettingsExpansionView -> local.x >= 0f && local.x < width && local.y >= 0f && local.y < height
                target is NativePointerLayerShape -> target.containsPointerLayer(local.x, local.y)
                target is NativeGroupLayout -> target.containsVisualPoint(local.x, local.y)
                target is SettingsOutputCompressionView || target is SettingsSilenceView -> true // One outer group clips both consecutive controls.
                target.parent is NativeGroupLayout -> ReverbOnboardingScreenLayout.groupRowHitContains(width, height, density, local)
                root.isFooterButton(target) -> ReverbOnboardingScreenLayout.footerButtonHitContains(width, height, density, local)
                else -> true // The remaining released Column/Box/page/body boundaries have no clip.
            }
        }
    }
}
