/* Source-derived FilesScreen edge pointerInput and foundation 1.11.2 vertical drag helpers. */
package app.smallthingz.reverb

import smallthingz.ui.input.phase.NativeDragPointerEvent
import smallthingz.ui.input.phase.NativePointerPass

import smallthingz.ui.input.pointer.PointerType

/** Initial-pass DOWN, then ordinary Main/Final vertical slop and drag, exactly as FilesScreen. */
internal class NativeLibraryEdgeDismiss(
    private val width: () -> Float,
    private val touchSlop: () -> Float,
    private val requiredDistance: () -> Float,
    private val onEdgeDown: () -> Unit = {},
    private val dismiss: () -> Unit,
) {
    /** Original body-local DOWN owns the whole stream, including reversals and pointer changes. */
    val reservesScroll get() = phase >= SLOP

    fun dispatchScroll(event: NativeDragPointerEvent, pass: NativePointerPass,
                       dispatch: (NativeDragPointerEvent, NativePointerPass) -> Unit) {
        if (!reservesScroll) dispatch(event, pass)
    }

    // The high word holds travel; the low word is a phase plus one-pass commands.
    private var state = 0L
    private val phase get() = state.toInt() and 7
    private var pointer = Long.MIN_VALUE
    private var threshold = 0f

    fun dispatch(event: NativeDragPointerEvent, pass: NativePointerPass) {
        val changes = event.changes
        when (phase) {
            OUTSIDE, WAIT_UP -> {
                if (pass == NativePointerPass.FINAL && changes.none { it.pressed }) restart()
                return
            }
            0 -> {
                if (pass != NativePointerPass.INITIAL || changes.isEmpty() || changes.any { !it.changedToDown }) return
                val down = changes.first()
                state = LibraryRouter.drag(0, 0L, 0, down.position.x, width())
                if (!reservesScroll) return
                onEdgeDown()
                pointer = down.id
                threshold = if (down.type == PointerType.Mouse) touchSlop() * (0.125f / 18f) else touchSlop()
                return
            }
        }
        if (pass == NativePointerPass.INITIAL) return
        if (pass == NativePointerPass.FINAL) {
            if (state and VERIFY_FINAL != 0L) {
                state = if (changes.firstOrNull { it.id == pointer }?.consumed == true)
                    WAIT_UP.toLong() else state and VERIFY_FINAL.inv()
            }
            return
        }
        val change = changes.firstOrNull { it.id == pointer }
        val next = if (change?.changedToUp == true) changes.firstOrNull { it.pressed } else null
        val flags = if (change == null) 8 else (if (change.consumed) 1 else 0) or
            (if (change.changedToUp) 2 else 0) or (if (next != null) 4 else 0)
        val limit = if (phase == DRAG && flags == 2) requiredDistance() else threshold
        state = LibraryRouter.drag(1, state, flags, change?.delta?.y ?: 0f, limit)
        if (state and CONSUME != 0L) change?.consume()
        if (state and TRANSFER != 0L) pointer = checkNotNull(next).id
        if (state and DISMISS != 0L) dismiss()
    }

    /** A canceled owner cannot transfer or commit; reservation lasts until all contacts lift. */
    fun cancelPointer(id: Long) {
        if (pointer == id && reservesScroll) state = WAIT_UP.toLong()
    }

    fun restart() {
        state = 0L
        pointer = Long.MIN_VALUE
    }

    private companion object {
        const val OUTSIDE = 1
        const val SLOP = 2
        const val DRAG = 3
        const val WAIT_UP = 4
        const val VERIFY_FINAL = 16L
        const val CONSUME = 32L
        const val TRANSFER = 64L
        const val DISMISS = 128L
    }
}
