package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeDurationEdit
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationModel
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationWheel
import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.roundToInt

/** The interaction state is shared with Done/Save. Live admission is read again at settlement. */
internal class NativeSettingsDurationModel(
    val interaction: NotificationDurationInteractionState,
    val seconds: Int,
    val maximum: Int,
    val revision: Long,
    val readOwner: () -> Long?,
    val change: (Int) -> NotificationDurationCommit?,
    val interactionChanged: () -> Unit,
    val step: (Int, Int, Boolean) -> Int = ::notificationDurationStepSeconds,
)

/** Use the same Rust-backed faces, pointer stream, measurement and snap as the Home wheel. */
internal class NativeSettingsDurationWheel(context: Context) : NativeHomeDurationWheel(context, settingsInput = true) {
    private var current: NativeSettingsDurationModel? = null
    private var binding: NotificationDurationBinding? = null
    private var gesture: Any? = null
    private var retired = false
    private var caption = ""
    private var dark = false
    private var enabledForInput = false
    private var displayed: NativeHomeDurationModel? = null
    private val startGesture: () -> NativeHomeDurationEdit? = ::beginGesture

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun bind(model: NativeSettingsDurationModel, label: String, enabled: Boolean, dark: Boolean) {
        if (retired) return
        check(current == null || current?.interaction === model.interaction)
        current = model
        caption = label
        this.dark = dark
        enabledForInput = enabled
        val duration = binding ?: NotificationDurationBinding(model.interaction).also { binding = it }
        duration.update(model.seconds, model.maximum, enabled, model.revision)
        // A revision/limit change invalidates the receipt, while the visible snap still owns Save.
        val visual = displayed
        if (gesture != null && visual != null) super.bind(visual, caption, enabled, dark) else display()
    }

    private fun display() {
        val model = current ?: return
        val seconds = binding?.seconds ?: return
        val visual = NativeHomeDurationModel(seconds.toDouble(), model.maximum.toDouble(), startGesture)
        displayed = visual
        super.bind(visual, caption, enabledForInput, dark)
    }

    private fun hasInput() = !retired && enabledForInput && isEnabled && isAttachedToWindow &&
        isShown && windowVisibility == VISIBLE && hasWindowFocus()

    private fun beginGesture(): NativeHomeDurationEdit? {
        val model = current ?: return null
        val duration = binding ?: return null
        if (!hasInput()) return null
        val identity = Any()
        duration.beginInteraction(model.readOwner())
        gesture = identity
        try {
            model.interactionChanged()
        } catch (error: Throwable) {
            if (gesture === identity) {
                gesture = null
                duration.finishInteraction(null, model.change)
            }
            throw error
        }
        return NativeHomeDurationEdit { seconds ->
            if (gesture !== identity || retired) return@NativeHomeDurationEdit
            gesture = null
            if (seconds != null && seconds.isFinite()) duration.select(seconds.roundToInt())
            try {
                duration.finishInteraction(if (hasInput()) model.readOwner() else null, model.change)
            } finally {
                display()
                model.interactionChanged()
            }
        }
    }

    private fun commit(seconds: Int): Boolean {
        val model = current ?: return false
        val duration = binding ?: return false
        if (!hasInput() || model.interaction.pending) return false
        try {
            return duration.commitInput(seconds, model.readOwner(), model.change) != null
        } finally {
            display()
            model.interactionChanged()
        }
    }

    private fun step(forward: Boolean): Boolean {
        val model = current ?: return false
        val seconds = binding?.seconds ?: return false
        return commit(model.step(seconds, model.maximum, forward))
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT -> return step(true)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT -> return step(false)
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val model = current ?: return
        val value = binding?.seconds ?: return
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 1f, model.maximum.toFloat(),
            value.coerceIn(1, model.maximum).toFloat())
        if (isEnabled) {
            info.isScrollable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean = when (action) {
        android.R.id.accessibilityActionSetProgress -> {
            val value = args?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN)
            value != null && value.isFinite() && commit(value.roundToInt())
        }
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> step(true)
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> step(false)
        else -> super.performAccessibilityAction(action, args)
    }

    override fun release() {
        if (retired) return
        retired = true
        val model = current
        val notify = gesture != null
        current = null
        displayed = null
        gesture = null
        binding?.release()
        binding = null
        try { super.release() } finally { if (notify) model?.interactionChanged() }
    }
}
