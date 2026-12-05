package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ClearanceDial
import app.smallthingz.nativecomponents.reverb.ClearanceDialResources

internal val clearanceDialResources = ClearanceDialResources(
    R.string.silence_fit_short, R.string.silence_fit_value, R.string.silence_fit_reset,
    R.id.silence_fit_reset, R.id.native_clearance_label_measure,
    SILENCE_MIN_CLEARANCE_DB, SILENCE_MAX_CLEARANCE_DB, SILENCE_DEFAULT_CLEARANCE_DB,
)

/** Only the app's publication structure crosses here; the physical dial has no dependency on it. */
internal fun ClearanceDial.bind(item: NativeItem, dark: Boolean, onValue: ((Float) -> Unit)?) {
    if (closed) return
    require(item.kind == "settings-clearance")
    bindFace(item.id, item.label, item.value.toFloatOrNull() ?: Float.NaN, item.enabled,
        item.clearanceSession, dark, onValue)
}
