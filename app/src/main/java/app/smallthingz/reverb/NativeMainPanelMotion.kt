package app.smallthingz.reverb

import androidx.activity.OnBackPressedDispatcher
import smallthingz.ui.animation.core.animate
import smallthingz.ui.animation.core.tween
import smallthingz.ui.runtime.MonotonicFrameClock
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.nativeui.NativeLibraryPredictiveBack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * One presented pose shared by ordinary navigation and the existing predictive Back owner.
 * Rust owns retargeting; the Android frame clock publishes only the latest admitted pose.
 * The actual window supplies the gated frame clock and duration scale for both owners.
 */
internal class NativeMainPanelMotion(
    initiallyVisible: Boolean,
    parentScope: CoroutineScope,
    dispatcher: OnBackPressedDispatcher,
    lifecycleOwner: LifecycleOwner,
    private val changed: () -> Unit,
    animateBackCancellation: Boolean = false,
) : AutoCloseable {
    private val scope = CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
    private val frames = requireNotNull(scope.coroutineContext[MonotonicFrameClock])
    private var presentedProgress = if (initiallyVisible) 1f else 0f
    private var targetFacts = if (initiallyVisible) 1 else 0
    private var dragPose = 0f
    private var animation: Job? = null
    private var animationGeneration = 0L
    private var animationTarget = 0L
    private var gestureActive = false
    private var closed = false
    private val back = NativeLibraryPredictiveBack(dispatcher, lifecycleOwner, scope, frames) { active, progress, _ ->
        val wasActive = gestureActive
        if (active && !wasActive) retireAnimation()
        gestureActive = active
        if (active) presentedProgress = 1f - progress.coerceIn(0f, 1f)
        // Cleanup can reset Back's internal progress. Keep the last visible pose until its next owner publishes.
        if (!active) animatePanel()
        if (!closed) changed()
    }.apply {
        animateCancellation = animateBackCancellation
        takeCurrentBackProgress = {
            retireAnimation()
            1f - presentedProgress
        }
    }
    val settledProgress: Float get() = presentedProgress
    val backPreviewActive: Boolean get() = gestureActive || back.commitCompleted
    val panelProgress: Float get() = presentedProgress

    private fun retireAnimation() {
        ++animationGeneration
        val retired = animation
        animation = null
        retired?.cancel()
    }

    private fun animatePanel() {
        if (closed) return
        val facts = targetFacts or (if (gestureActive || back.ownsProgress) 8 else 0) or
            (if (animation?.isActive == true) 16 else 0)
        val plan = LibraryRouter.drag(4, animationTarget, facts, dragPose, presentedProgress)
        when (plan.toInt() and 6) {
            0 -> return
            2 -> return retireAnimation()
            4 -> { animationTarget = plan; return }
        }
        retireAnimation()
        val generation = animationGeneration
        val start = presentedProgress
        animationTarget = plan
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (plan and 1L != 0L) {
                    frames.withFrameNanos {
                        if (!closed && !gestureActive && generation == animationGeneration) {
                            // Release before publication: a reentrant update must book a new frame.
                            animation = null
                            presentedProgress = Float.fromBits((animationTarget ushr 32).toInt())
                            changed()
                        }
                    }
                } else animate(start, Float.fromBits((plan ushr 32).toInt()), animationSpec = tween(220)) { value, _ ->
                    if (!closed && !gestureActive && generation == animationGeneration) {
                        presentedProgress = value
                        changed()
                    }
                }
            } finally {
                if (generation == animationGeneration) animation = null
            }
        }
        animation = next
        next.start()
    }

    /** Called after the actual retained navigation fields change, like the released SideEffect. */
    fun bind(visible: Boolean, dragging: Boolean, dragProgress: Float, backEnabled: Boolean, onBack: () -> Unit) {
        if (closed) return
        targetFacts = (if (visible) 1 else 0) or (if (dragging) 2 else 0) or (if (back.commitCompleted) 4 else 0)
        dragPose = dragProgress
        back.bind(backEnabled, onBack)
        animatePanel()
    }

    fun beginForwardMotion() = back.beginForwardMotion()

    override fun close() {
        if (closed) return
        closed = true
        retireAnimation()
        back.close()
        scope.cancel()
    }
}
