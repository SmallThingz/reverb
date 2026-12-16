package app.smallthingz.reverb

/** Owns navigation from the button callback, before the pager's coroutine can start. */
internal class NativeOnboardingNavigationState {
    private val pending = mutableMapOf<Any, (() -> Unit)?>()
    var predictiveBackTarget: OnboardingBackTarget? = null
        private set

    fun begin(): Any = Any().also { pending[it] = null }

    fun attachCancellation(owner: Any, cancel: () -> Unit) {
        val attached = pending[owner] != null
        val facts = (if (attached || owner in pending) 1 else 0) or
            (if (predictiveBackTarget != null) 2 else 0) or
            (if (pending.size > 1) 4 else 0) or (if (attached) 8 else 0)
        when (LibraryRouter.firstRunDraft(3, facts = facts).toInt()) {
            0 -> return cancel()
            1 -> Unit
            2 -> pending.remove(owner)
            else -> error("Unknown first-run attachment plan")
        }
        pending[owner] = cancel
    }

    fun complete(owner: Any) { pending.remove(owner) }

    fun beginPredictiveBack(sourcePage: Int): OnboardingBackTarget {
        val pages = LibraryRouter.firstRunDraft(4, sourcePage)
        val target = OnboardingBackTarget((pages shr 32).toInt(), pages.toInt())
        predictiveBackTarget = target
        // Completion may synchronously remove its cancellation callback; iterate an owned snapshot.
        pending.values.filterNotNull().forEach { it() }
        return target
    }

    fun ownsPredictiveBack(target: OnboardingBackTarget): Boolean = predictiveBackTarget === target

    fun endPredictiveBack(target: OnboardingBackTarget) {
        if (ownsPredictiveBack(target)) predictiveBackTarget = null
    }

    fun mayNavigate(): Boolean = predictiveBackTarget == null

    // Resolve against live pager facts on the click, never a cached frame.
    fun footer(previous: Boolean, settled: Int, target: Int, scrolling: Boolean, back: Boolean): Int =
        LibraryRouter.route(0x4f430002, settled or (target shl 2) or (if (previous) 16 else 0) or
            (if (scrolling) 32 else 0) or (if (back) 64 else 0) or
            (if (mayNavigate()) 0 else 128) or (if (pending.isEmpty()) 0 else 256))
}
