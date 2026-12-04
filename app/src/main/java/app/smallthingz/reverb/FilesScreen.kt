package app.smallthingz.reverb

internal fun isLibraryDismissEdge(x: Float, width: Float): Boolean {
    if (!x.isFinite() || !width.isFinite() || width <= 0f) return false
    val edgeWidth = width * 0.13f
    return x <= edgeWidth || x >= width - edgeWidth
}

internal fun finishLibraryExpandedBack(
    owner: InlinePlaybackRowOwner?,
    isCurrentOwner: (InlinePlaybackRowOwner) -> Boolean,
    isMutationActive: (String) -> Boolean,
    collapse: () -> Unit,
): Boolean {
    owner ?: return false
    return finishInlineBackForCurrentRow(
        owner = owner,
        isCurrentOwner = isCurrentOwner,
        trimSaving = isMutationActive(owner.recordingId),
        trimMode = false,
        leaveTrim = {},
        collapse = collapse,
    )
}
