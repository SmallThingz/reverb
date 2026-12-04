package app.smallthingz.reverb

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import org.smallthingz.ui.ChoiceStyle

/** A detached Settings plane used only while recording a Picture. No screen owner or popup is installed. */
internal class NativeSettingsPreviewFaces(private val layer: FrameLayout) {
    private val calibration = NativeSettingsCalibrationSlots { _, _ -> }
    private var dial: NativeSettingsClearanceDial? = null
    private var compression: NativeCompressionSlider? = null

    fun place(items: List<NativeItem>, geometry: IntArray, dark: Boolean, compressionAlpha: Float) {
        for (at in 1 until geometry.size step 5) {
            val index = geometry[at]
            if (index < 0) break
            val item = items[index]
            val face: View = when (item.kind) {
                "settings-curve", "settings-calibration" -> {
                    calibration.bind(layer, item, dark, geometry, at, preview = true)
                    continue
                }
                "settings-dropdown" -> {
                    if (item.dropdown == null) continue
                    val style = ChoiceStyle(layer.context, android.R.attr.isLightTheme)
                    settingsDropdownRow(layer.context, style).apply {
                        surface(false, false, popup = false)
                        bindSettingsAnchor(item)
                    }
                }
                "compression-slider" -> NativeCompressionClip(layer.context).apply {
                    alpha = compressionAlpha
                    val slider = NativeCompressionSlider(layer.context)
                    compression = slider
                    slider.bind(item, dark, null)
                    addView(slider, FrameLayout.LayoutParams(-1, -2))
                }
                "settings-clearance" -> NativeSettingsClearanceDial(layer.context).also {
                    dial = it
                    it.bind(item, dark, null)
                }
                else -> continue
            }
            val left = geometry[at + 1]
            val top = geometry[at + 2]
            layer.addView(face, FrameLayout.LayoutParams(geometry[at + 3] - left,
                geometry[at + 4] - top, Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = left
                topMargin = top
            })
        }
    }

    fun close() {
        calibration.clear()
        compression?.close()
        compression = null
        dial?.close()
        dial = null
    }
}
