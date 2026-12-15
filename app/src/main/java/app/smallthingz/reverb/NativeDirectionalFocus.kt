package app.smallthingz.reverb

import smallthingz.ui.focus.FocusDirection
import smallthingz.ui.geometry.Rect

/** Measurements stay on the Android thread. Rust ranks a whole group without
 * any View references or native heap allocations. */
internal class NativeDirectionalFocus {
    private var coordinates = EMPTY
    private var busy = false

    fun <T> best(candidates: List<T>, origin: Rect, direction: FocusDirection, bounds: (T) -> Rect?): T? {
        val mode = direction.code()
        if (candidates.isEmpty()) return null
        val size = Math.addExact(8, Math.multiplyExact(candidates.size, 5))
        val nested = busy
        val rects = if (nested) FloatArray(size) else {
            if (coordinates.size < size) coordinates = FloatArray(size.coerceAtLeast(88))
            coordinates
        }
        busy = true
        try {
            origin.write(rects, 0)
            var at = 8
            for (candidate in candidates) {
                val measured = bounds(candidate)
                rects[at] = if (measured == null) 0f else 1f
                measured?.write(rects, at + 1)
                at += 5
            }
            val index = LibraryRouter.focusCandidates(rects, candidates.size, mode)
            return if (index < 0) null else candidates[index]
        } finally { busy = nested }
    }

    fun clear() { coordinates = EMPTY }

    private companion object { val EMPTY = FloatArray(0) }
}

internal fun <T> nativeBestDirectionalFocusCandidate(
    candidates: List<T>, focused: Rect, direction: FocusDirection, bounds: (T) -> Rect?,
): T? = NativeDirectionalFocus().best(candidates, focused, direction, bounds)

internal fun nativeIsBetterFocusCandidate(
    proposedCandidate: Rect, currentCandidate: Rect, focusedRect: Rect, direction: FocusDirection,
): Boolean {
    val rects = FloatArray(13)
    focusedRect.write(rects, 0)
    currentCandidate.write(rects, 4)
    rects[8] = 1f
    proposedCandidate.write(rects, 9)
    return LibraryRouter.focusCandidates(rects, 1, direction.code() or 4) == 0
}

private fun Rect.write(destination: FloatArray, at: Int) {
    destination[at] = left
    destination[at + 1] = top
    destination[at + 2] = right
    destination[at + 3] = bottom
}

private fun FocusDirection.code(): Int = when (this) {
    FocusDirection.Left -> 0
    FocusDirection.Right -> 1
    FocusDirection.Up -> 2
    FocusDirection.Down -> 3
    else -> error("Expected two-dimensional focus direction")
}
