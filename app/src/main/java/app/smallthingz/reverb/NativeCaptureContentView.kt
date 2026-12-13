package app.smallthingz.reverb

import smallthingz.ui.components.NativeCaptureControlSurface
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.input.phase.NativeViewPointerHitLayout
import smallthingz.ui.input.phase.NativeWindowPointerCoordinates
import smallthingz.ui.text.view.NativePlainTextViewGeometry
import smallthingz.ui.text.view.NativeSourceAccessibilityNode
import smallthingz.ui.text.view.NativeTextSemanticsClip
import smallthingz.ui.text.view.NativeTextSemanticsClipPolicy
import android.content.Context
import android.graphics.RectF
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.OnBackPressedDispatcher
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.geometry.Offset
import smallthingz.ui.geometry.Rect
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.ReverbService.BufferSlot
import app.smallthingz.reverb.nativeui.*
import kotlinx.coroutines.CoroutineScope

/**
 * CaptureScreen's released Box: exactly one normal/range body plus the retained save-status overlay.
 * Snapshot/service/durable mutation ownership remains exclusively NativeCaptureUiOwner.
 */
internal class NativeCaptureContentView(
    context: Context,
    private var environment: ReverbViewEnvironment,
    private val owner: NativeCaptureUiOwner,
    private val lifecycleOwner: LifecycleOwner,
    dispatcher: OnBackPressedDispatcher,
    private val scope: CoroutineScope,
    private val windowRoot: View,
    private val inputRoot: View,
    private val pointer: NativeWindowPointerCoordinates,
    private val textWindow: NativeWindowTextAccessibilityOwner,
    private val textGeometry: NativePlainTextViewGeometry,
    private val sourceNode: (View) -> NativeSourceAccessibilityNode,
    private val materialButtons: () -> NativeMaterialButtonHost,
    private val structureChanged: () -> Unit,
) : ViewGroup(context), AutoCloseable {
    private var current = owner.state.value
    private var closed = false
    private val captureLayout = ReverbSlotLayout()
    private var normal: ReverbHomeBodyOwner? = null
    private var rangeOwner: NativeRangeExportOwner? = null
    private var rangeView: ReverbRangeExportContent? = null
    private var rangePointer: NativeRangePointerBinding? = null
    private var rangeText: AutoCloseable? = null
    private var bodyText: NativePageTextAccessibilityOwner? = null
    private var renderedRangeConfig: ExportUiConfig? = null
    private var windowPresented = false
    private var lastHomeRoot: Rect? = null
    private var lastHomeBlob: Rect? = null
    private var sourceGeometry: RangeMorphSourceGeometry? = null
    private var backProgress = 0f
    private val rangeBack = NativeLibraryPredictiveBack(dispatcher, lifecycleOwner, scope,
        requireNotNull(scope.coroutineContext[MonotonicFrameClock])) { active, progress, _ ->
        backProgress = if (active) progress else 0f
        if (!closed) renderRange()
    }
    private val transient = NativeCaptureTransientHost(this, environment, owner, materialButtons(), scope)

    init {
        clipChildren = false; clipToPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(transient.statusCard)
        bind(current, environment)
    }

    /** Only these actual child layouts override Main's ordinary direct Home traversal. */
    fun pointerLayout(view: View): NativeViewPointerHitLayout? = when {
        view === rangeView -> rangePointer?.layout
        view === transient.statusCard -> transient.statusHitLayout
        else -> null
    }

    fun bind(state: NativeCaptureUiState, nextEnvironment: ReverbViewEnvironment) {
        if (closed) return
        val changedEnvironment = environment !== nextEnvironment
        val slot = state.rangeSnapshotBuffer
        val plan = LibraryRouter.route(0x484f0001, (if (slot != null) 1 else 0) or
            (if (state.rangeSavePending) 2 else 0) or (if (state.body.visualizerVisible) 4 else 0) or
            (if (rangeOwner?.selectedBuffer != slot) 8 else 0) or (if (normal != null) 16 else 0) or
            (if (current === state) 32 else 0) or (if (!changedEnvironment) 64 else 0))
        if (plan and 8 != 0) {
            transient.bind(state, environment)
            return
        }
        current = state
        environment = nextEnvironment
        rangeBack.bind(plan and 1 != 0, owner::dismissRangeExport)
        if (slot == null) {
            if (rangeView != null) disposeRange()
            sourceGeometry = null
            val body = normal ?: ReverbHomeBodyOwner(context, environment, state.body,
                state.selectedBuffer, owner.actions, scope, { inputRoot }, ::homeBoundsChanged).also {
                normal = it
                addView(it.view, 0)
                bindBodyText(it.view)
                structureChanged()
            }
            if (changedEnvironment) body.setEnvironment(environment)
            body.bind(state.body, state.selectedBuffer, owner.actions)
            updateMount()
        } else {
            if (plan and 4 != 0) {
                // Sample before detaching Home. The async snapshot belongs to this same morph.
                val controller = if (slot == BufferSlot.ONE_SHOT) state.body.oneShotController else state.body.loopingController
                sourceGeometry = rangeMorphSourceGeometry(lastHomeRoot, lastHomeBlob,
                    state.body.listening && state.body.activeBuffer == slot,
                    if (slot == BufferSlot.ONE_SHOT) state.body.oneShotEnabled else state.body.loopingEnabled,
                    owner.sampledBlobActivity(slot), controller.currentBaseRadiusFraction())
            }
            // Lease retirement clears the live frame, so the morph origin must already be frozen.
            owner.setHomeBlobMounted(false)
            normal?.let { bodyText?.close(); bodyText = null; removeView(it.view); it.close(); normal = null }
            if (plan and 2 != 0) {
                disposeRange()
                val metrics = if (slot == BufferSlot.ONE_SHOT) state.body.oneShotMetrics else state.body.loopingMetrics
                val created = NativeRangeExportOwner(context, lifecycleOwner, slot,
                    metrics.seconds.coerceAtLeast(.05f), scope, state.body.visualizerVisible, ::rangeRendered)
                rangeOwner = created
                val content = ReverbRangeExportContent(context, environment, created.state,
                    lifecycleOwner.lifecycle, scope, windowRoot, { inputRoot }) { waveform ->
                    val mapped = textGeometry.capture(waveform, Offset.Zero,
                        Rect(0f, 0f, waveform.width.toFloat(), waveform.height.toFloat()))
                    mapped?.let { created.waveformMeasured(it.visibleBoundsInRoot) }
                }
                rangeView = content
                rangePointer = NativeRangePointerBinding(content, pointer, { environment.textDensity.density },
                    { ViewConfiguration.get(context).scaledTouchSlop.toFloat() })
                addView(content, 0)
                bindBodyText(content)
                val pointerMembershipChanged = content.onLeafStructureChanged
                content.onLeafStructureChanged = {
                    pointerMembershipChanged()
                    bodyText?.refresh()
                    structureChanged()
                }
                rangeText = content.bindEndpointAccessibility(textWindow.textWindow, sourceNode)
                structureChanged()
            }
            // Capture this rendered config once. The accepted submit closure uses this exact value,
            // just as CaptureScreen's submitRangeExport captures its current composition's config.
            renderedRangeConfig = owner.rangeExportConfig()
            renderRange()
        }
        transient.bind(state, environment)
        requestLayout()
    }

    private fun bindBodyText(body: ViewGroup) {
        bodyText?.close()
        bodyText = textWindow.bindContent(body, NativeTextSemanticsClipPolicy { view ->
            if ((view.parent is NativeGroupLayout && (view.parent as NativeGroupLayout).pointerContent === view) ||
                view is NativeCaptureControlSurface)
                NativeTextSemanticsClip.Rectangle(Rect(0f, 0f, view.width.toFloat(), view.height.toFloat()))
            else NativeTextSemanticsClip.Unclipped
        }, sourceNode) { sourceNode(it).present }
    }

    private fun homeBoundsChanged(body: View, bodyLocal: RectF, blob: View) {
        lastHomeRoot = textGeometry.capture(body, Offset.Zero,
            Rect(bodyLocal.left, bodyLocal.top, bodyLocal.right, bodyLocal.bottom))?.visibleBoundsInRoot
        lastHomeBlob = textGeometry.capture(blob, Offset.Zero,
            Rect(0f, 0f, blob.width.toFloat(), blob.height.toFloat()))?.visibleBoundsInRoot
    }

    private fun renderRange() {
        val range = rangeOwner ?: return
        val config = renderedRangeConfig ?: return
        range.bind(current.rangeSnapshot, sourceGeometry, owner.rangeExportLimitSeconds(config),
            backProgress, current.body.visualizerVisible && !current.rangeSavePending, ::rangeRendered)
    }

    private fun rangeRendered(state: RangeExportEditorState, frame: NativeRangeExportPresentation) {
        if (closed) return
        val slot = rangeOwner?.selectedBuffer ?: return
        val config = renderedRangeConfig ?: return
        val visibleFrame = if (current.rangeSavePending) frame.copy(interactionReady = false, admissionPending = true) else frame
        rangeView?.bind(environment, visibleFrame, slot, owner::dismissRangeExport) {
            owner.submitRangeExport(state.startSeconds, state.endSeconds, config)
        }
        // Existing text objects read current paragraphs/geometry lazily. Refresh membership only
        // when the actual optional wheel/controls change, not on every morph/playback frame.
    }

    private fun disposeRange() {
        val pointer = rangePointer; rangePointer = null
        val endpoints = rangeText; rangeText = null
        val text = bodyText; bodyText = null
        val content = rangeView; rangeView = null
        val owner = rangeOwner; rangeOwner = null
        renderedRangeConfig = null
        var failure: Throwable? = null
        fun release(block: () -> Unit) { try { block() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
        } }
        release { pointer?.close() }; release { endpoints?.close() }; release { text?.close() }
        release { content?.let { removeView(it); it.close() } }; release { owner?.close() }
        structureChanged()
        failure?.let { throw it }
    }

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w); val height = MeasureSpec.getSize(h)
        captureLayout.frame(width, height, environment.textDensity.density)
        captureLayout.measure(ReverbSlotLayout.FULL, normal?.view)
        captureLayout.measure(ReverbSlotLayout.RANGE, rangeView)
        captureLayout.measure(ReverbSlotLayout.SAVE_CUE, transient.statusCard)
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        captureLayout.place(ReverbSlotLayout.FULL, normal?.view)
        captureLayout.place(ReverbSlotLayout.RANGE, rangeView)
        captureLayout.place(ReverbSlotLayout.SAVE_CUE, transient.statusCard)
    }

    private fun updateMount() {
        owner.setHomeBlobMounted(!closed && normal != null && windowPresented && isAttachedToWindow && isShown)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Attach runs before the window callback, which is skipped entirely for GONE.
        windowPresented = windowVisibility == VISIBLE
        updateMount()
    }

    // Focus and lifecycle alone do not track an invisible ancestor.
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (isAttachedToWindow) updateMount()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowPresented = visibility == VISIBLE
        if (isAttachedToWindow) updateMount()
    }

    override fun onDetachedFromWindow() {
        owner.setHomeBlobMounted(false)
        windowPresented = false
        super.onDetachedFromWindow()
    }

    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        fun release(block: () -> Unit) { try { block() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
        } }
        release { owner.setHomeBlobMounted(false) }
        release(rangeBack::close)
        release(::disposeRange)
        release { normal?.let { removeView(it.view); it.close() }; normal = null }
        release { bodyText?.close() }; bodyText = null
        release(transient::close)
        failure?.let { throw it }
    }
}
