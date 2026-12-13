package app.smallthingz.reverb.nativeui

import android.content.Context
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.activity.OnBackPressedDispatcher
import smallthingz.ui.runtime.MonotonicFrameClock
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.InlinePlaybackRowOwner
import app.smallthingz.reverb.NativeInlinePlayerCallbacks
import app.smallthingz.reverb.NativeInlinePlayerInput
import app.smallthingz.reverb.NativeInlinePlayerPresentation
import app.smallthingz.reverb.NativeLibraryController
import app.smallthingz.reverb.NativeRecordingInlinePlayerController
import smallthingz.ui.input.phase.NativeViewPhasePointerNode
import app.smallthingz.reverb.RecordingEntity
import kotlinx.coroutines.CoroutineScope
import smallthingz.ui.util.closePreservingPrimaryFailure

/**
 * Concrete native row lease. Only the row and the controller own resources; this does not create a
 * second media backend or mutation owner. Back registration and phase routing belong to the window.
 */
internal class NativeLibraryPlayerLease(
    context: Context,
    private val recordingId: String,
    initialEnvironment: ReverbViewEnvironment,
    private val library: NativeLibraryController,
    private val lifecycleOwner: LifecycleOwner,
    private val backDispatcher: OnBackPressedDispatcher,
    private val scope: CoroutineScope,
    private val frames: MonotonicFrameClock,
    private val durationScale: () -> Float,
    inputRoot: View,
    private val changedNodes: () -> Unit,
) : LibraryInlineExpansionLease {
    private var environment = initialEnvironment
    private val container = FrameLayout(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        clipChildren = false
        clipToPadding = false
    }
    override val view: View get() = container
    private val fine = createReverbSpringFineSeekView(context, SpringFineSeekEnvironment(
        initialEnvironment.palette, initialEnvironment.textDensity,
        ViewConfiguration.get(context).scaledTouchSlop.toFloat(), frames, scope, inputRoot, { true }),
        initialEnvironment.appearance.springFineSeek)
    private val player = ReverbLibraryPlayerView(context, initialEnvironment, fine, inputRoot, frames, scope, durationScale)
    private val waveformNodes = listOf(player.waveformInput)
    private val fineSeekNodes = listOf(fine.fineSeekNode)
    private val puckNodes = listOf(fine.puckClickNode)
    private var controller: NativeRecordingInlinePlayerController? = null
    private var presentation: NativeInlinePlayerPresentation? = null
    private var closed = false
    private var attached = false
    private val trimBusyLease = Any()
    private var input: NativeInlinePlayerInput? = null
    private var back: NativeLibraryPredictiveBack? = null
    private var backOwner: InlinePlaybackRowOwner? = null
    private var backKeyInitialized = false
    private val motion = NativeInlineWaveformMotion(frames, scope, durationScale, player::setWaveformFrame)
        .apply { setPresentationActive(false) }

    /** The window updates the expansion-keyed predictive registration from these source values. */
    val playbackOwner: InlinePlaybackRowOwner? get() = input?.playbackOwner
    val screenActive: Boolean get() = input?.screenActive == true
    val currentPresentation: NativeInlinePlayerPresentation? get() = presentation

    init {
        container.addView(player, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    private val currentOwner = library::isCurrentPlaybackOwner
    private var commitBack: () -> Unit = {}

    private fun callbacks(recording: RecordingEntity) = NativeInlinePlayerCallbacks(
        onTrimRequestConsumed = { library.trimRequestConsumed(recordingId) },
        onTrimSaved = { library.refresh(showSpinner = false) },
        onTrimStateUncertain = { library.refresh(showSpinner = false) },
        onWaveformCached = library::waveformCached,
        onCollapse = library::collapse,
        // Source callback captures this bound revision; accepted work never redirects its target.
        onPlaybackFailed = { library.playbackFailed(recording, it) },
        onBusyChange = { library.localBusy(recordingId, it, trimBusyLease) })

    override fun bind(recording: RecordingEntity, owner: InlinePlaybackRowOwner?, expanded: Boolean,
                      screenActive: Boolean, trimRequested: Boolean) =
        bind(recording, owner, expanded, screenActive, trimRequested, waveformReadAllowed = true)

    override fun bind(recording: RecordingEntity, owner: InlinePlaybackRowOwner?, expanded: Boolean,
                      screenActive: Boolean, trimRequested: Boolean, waveformReadAllowed: Boolean) {
        if (closed) return
        require(recording.id == recordingId)
        // Even a stable binding must reach the controller: ownership and lifecycle
        // can change without a new input object. Keep callbacks tied to the exact row.
        val previous = input
        val active = screenActive && expanded && attached
        val next = if (previous != null && previous.recording === recording &&
            previous.trimRequested == trimRequested && previous.screenActive == active &&
            previous.playbackOwner === owner && previous.waveformReadAllowed == waveformReadAllowed) previous
        else NativeInlinePlayerInput(recording, trimRequested, active, owner, currentOwner,
            if (previous?.recording === recording) previous.callbacks else callbacks(recording), waveformReadAllowed)
        input = next
        motion.setPresentationActive(next.screenActive)
        val previousController = controller
        controller = bindAttachedLibraryPlayer(previousController, attached,
            create = {
                NativeRecordingInlinePlayerController(container.context, container,
                    lifecycleOwner, scope, next, ::publish)
            },
            bindExisting = { it.bind(next) })
        if (!backKeyInitialized || backOwner !== owner) {
            backKeyInitialized = true
            backOwner = owner
            commitBack = { finishBack(owner) }
            back?.close()
            back = NativeLibraryPredictiveBack(backDispatcher, lifecycleOwner, scope, frames, ::backFrame)
                .apply { animateCancellation = true }
        }
        back?.bind(next.screenActive && owner != null, commitBack)
        val currentController = controller
        if (previousController == null && currentController != null) {
            currentController.publishInitialPresentation()
        } else changedNodes()
    }

    private fun publish(next: NativeInlinePlayerPresentation) {
        if (closed) return
        val previous = presentation
        presentation = next
        player.bind(environment, next.state, next.actions, next.fineSeek)
        player.setWaveform(next.waveform)
        motion.bind(next.waveform, next.waveformLoading, next.waveformMorphStarted)
        if (previous == null || previous.fineSeek.enabled != next.fineSeek.enabled ||
            previous.state.trimMode != next.state.trimMode ||
            (previous.state.trimError == null) != (next.state.trimError == null)) changedNodes()
    }

    override fun setEnvironment(environment: ReverbViewEnvironment) {
        this.environment = environment
        presentation?.let { player.bind(environment, it.state, it.actions, it.fineSeek) }
    }
    override fun setPresentationAttached(attached: Boolean) {
        if (closed) return
        this.attached = attached
        // Detach stops decoration immediately. The following bind admits it using fresh screen
        // and expansion state, and still delivers the detached input to the retained controller.
        if (!attached) motion.setPresentationActive(false)
    }
    fun backFrame(active: Boolean, progress: Float, direction: Float) {
        controller?.backFrame(active, progress, direction)
    }
    fun finishBack(ownerAtRegistration: InlinePlaybackRowOwner?) = controller?.finishBack(ownerAtRegistration)

    fun prepareOrdinaryPlayback() {
        controller?.exitTrimForOrdinaryPlayback()
    }

    /** Exact leaves: source fine parent disappears when disabled; its disabled puck remains. */
    fun pointerNodes(view: View): List<NativeViewPhasePointerNode> = when {
        view === player.waveformInput.view -> waveformNodes
        view === fine -> if (fine.fineSeekInputEnabled) fineSeekNodes else emptyList()
        view === fine.puckClickView -> puckNodes
        else -> emptyList()
    }
    override fun closePresentation() {
        if (closed) return
        closed = true
        val previousBack = back
        val previousController = controller
        back = null
        backOwner = null
        commitBack = {}
        controller = null
        presentation = null
        input = null
        var failure = closePreservingPrimaryFailure(null) { previousBack?.close() }
        failure = closePreservingPrimaryFailure(failure) { previousController?.close() }
        failure = closePreservingPrimaryFailure(failure, motion::close)
        failure = closePreservingPrimaryFailure(failure, player::release)
        closePreservingPrimaryFailure(failure, changedNodes)?.let { throw it }
    }
}
