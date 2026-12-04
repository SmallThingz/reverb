package app.smallthingz.reverb

import android.content.Context
import android.view.View

internal fun nativeOnboardingCalibrationSlot(context: Context, kind: String): NativeOnboardingBodySlot? =
    when (kind) {
        "settings-curve" -> OnboardingCurveSlot(context)
        "settings-calibration" -> OnboardingPressSlot(context)
        else -> null
    }

private class OnboardingCurveSlot(context: Context) : NativeOnboardingBodySlot {
    private var send: ((String) -> Unit)? = null
    override val view = NativeSettingsCurve(context) { send?.invoke(it) }

    override fun bind(item: NativeItem, dark: Boolean, dispatch: ((String) -> Unit)?) {
        send = dispatch
        view.bind(item, dark, inputAllowed = dispatch != null)
        view.exposeInput(dispatch != null)
    }

    override fun cancelGesture() = view.cancelDrag()
    override fun close() {
        send = null
        cancelGesture()
        view.isEnabled = false
        view.exposeInput(false)
    }
}

private class OnboardingPressSlot(context: Context) : NativeOnboardingBodySlot {
    private var send: ((String) -> Unit)? = null
    override val view = NativeCalibrationPressButton(context) { send?.invoke(it) }

    override fun bind(item: NativeItem, dark: Boolean, dispatch: ((String) -> Unit)?) {
        send = dispatch
        view.bind(item, dark, inputAllowed = dispatch != null)
        view.exposeInput(dispatch != null)
    }

    override fun cancelGesture() = view.cancelSample()
    override fun close() {
        view.retire()
        send = null
        view.exposeInput(false)
    }
}

private fun View.exposeInput(admitted: Boolean) {
    isFocusable = admitted && isEnabled
    isClickable = admitted && isEnabled
    importantForAccessibility = if (admitted) View.IMPORTANT_FOR_ACCESSIBILITY_YES
        else View.IMPORTANT_FOR_ACCESSIBILITY_NO
}
