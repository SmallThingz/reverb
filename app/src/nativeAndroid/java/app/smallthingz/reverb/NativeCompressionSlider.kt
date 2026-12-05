package app.smallthingz.reverb

import android.content.Context
import android.view.View
import app.smallthingz.nativecomponents.reverb.CompressionSliderFace

internal fun nativeOnboardingCompressionSlot(context: Context, kind: String): NativeOnboardingBodySlot? =
    if (kind == "compression-slider") NativeCompressionSlider(context) else null

/** Projects a published app item onto the same physical field across rebinds. */
internal class NativeCompressionSlider(context: Context) : CompressionSliderFace(
    context, R.string.compression_faster, R.string.compression_smaller,
), NativeOnboardingBodySlot {
    override val view: View get() = this

    override fun bind(item: NativeItem, dark: Boolean, dispatch: ((String) -> Unit)?) {
        if (closed) return
        require(item.kind == "compression-slider")
        val level = item.value.toIntOrNull()?.takeIf { it in 0..8 }
        bindFace(item.id, item.editorRestoreKey, item.label, level ?: 0, level != null,
            item.enabled, dark, dispatch)
    }
}
