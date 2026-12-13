package app.smallthingz.reverb

internal enum class ExportSelection { SNAPSHOT, LIVE, TAIL, QUICK }

// Keep the two primitive coordinates on the stack. In particular, no boxed
// Pair or selector survives inside the live store's lease transaction.
internal inline fun <T> withExportRange(
    mode: ExportSelection, available: Double, first: Float, second: Float, limit: Double,
    acquire: (Double, Double) -> T,
): T = acquire(
    CapturePolicy.exportEdge(mode.ordinal, available, first, second, limit, false),
    CapturePolicy.exportEdge(mode.ordinal, available, first, second, limit, true),
)

internal fun rangeSnapshotStartSeconds(availableSeconds: Double, startSeconds: Float, endSeconds: Float): Double =
    CapturePolicy.exportEdge(ExportSelection.SNAPSHOT.ordinal, availableSeconds, startSeconds, endSeconds,
        Double.POSITIVE_INFINITY, false)

internal fun rangeSnapshotEndSeconds(availableSeconds: Double, startSeconds: Float, endSeconds: Float): Double =
    CapturePolicy.exportEdge(ExportSelection.SNAPSHOT.ordinal, availableSeconds, startSeconds, endSeconds,
        Double.POSITIVE_INFINITY, true)
