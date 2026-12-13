package app.smallthingz.reverb

/** Wire actions for both Settings wheels. Synthetic steps have no running gesture. */
internal object DurationEdit {
    const val SET = 0
    const val SETTLE = 2
    const val UNIT = 3
    const val TILE = 1
    const val ENABLED = 2
    const val LIVE_OWNER = 4
    const val INTERACTING = 8
    const val SAME_GESTURE = 16
    const val READY = ENABLED or LIVE_OWNER
    fun direction(forward: Boolean) = if (forward) 1 else -1
}

internal fun quickTileRepresentableSeconds(seconds: Int): Int =
    LibraryRouter.duration(DurationEdit.SET, seconds, 86_400, DurationEdit.READY or DurationEdit.TILE)

internal fun quickTileStepSeconds(seconds: Int, maximum: Int, forward: Boolean): Int =
    LibraryRouter.duration(DurationEdit.direction(forward), seconds, maximum, DurationEdit.READY or DurationEdit.TILE)

internal fun quickTileAmountAndUnit(seconds: Int): Pair<Int, QuickSaveUnit> {
    val divisor = LibraryRouter.duration(DurationEdit.UNIT, seconds, 0, 0)
    require(divisor != 0) { "Tile duration must use whole minutes or hours" }
    return seconds / divisor to QuickSaveUnit.entries.first { it.seconds == divisor }
}
