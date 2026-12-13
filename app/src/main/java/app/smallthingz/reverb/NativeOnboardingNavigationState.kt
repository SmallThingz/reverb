package app.smallthingz.reverb

/** Owns navigation from the button callback, before the pager's coroutine can start. */
internal class NativeOnboardingNavigationState {
    private val pending = mutableMapOf<Any, (() -> Unit)?>()
    var predictiveBackTarget: OnboardingBackTarget? = null
        private set

    fun begin(): Any = Any().also { pending[it] = null }

    fun attachCancellation(owner: Any, cancel: () -> Unit) {
        if (owner !in pending || predictiveBackTarget != null) return cancel()
        // Preserve attachment order when launches complete or reenter out of order.
        if (pending.size > 1 && pending[owner] == null) pending.remove(owner)
        pending[owner] = cancel
    }

    fun complete(owner: Any) { pending.remove(owner) }

    fun beginPredictiveBack(sourcePage: Int): OnboardingBackTarget {
        val source = sourcePage.coerceAtLeast(0)
        val target = OnboardingBackTarget(source, (source - 1).coerceAtLeast(0))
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
