package app.smallthingz.reverb

/** Keep the key stable through position and playback updates. Replace it when the
 * recording, trim endpoint, editor opening, or input authority changes. */
internal data class NativeFineSeekModel(
    val interactionKey: Any,
    val durationSeconds: Float,
    val playing: Boolean,
    val enabled: Boolean,
    val compact: Boolean,
    val begin: (initialRate: Float) -> NativeFineSeekGesture?,
    val toggle: () -> Unit,
    val captureAdmission: () -> (() -> Boolean) = { { true } },
    val interactionStart: () -> Unit = {},
    val cancelInput: () -> Unit = {},
)
