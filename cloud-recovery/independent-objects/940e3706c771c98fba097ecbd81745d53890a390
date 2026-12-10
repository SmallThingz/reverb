package app.smallthingz.reverb

internal interface NavigationContract {
    val predictiveBackTarget: OnboardingBackTarget?
    fun begin(): Any
    fun attachCancellation(owner: Any, cancel: () -> Unit)
    fun complete(owner: Any)
    fun beginPredictiveBack(sourcePage: Int): OnboardingBackTarget
    fun ownsPredictiveBack(target: OnboardingBackTarget): Boolean
    fun endPredictiveBack(target: OnboardingBackTarget)
    fun mayNavigate(): Boolean
    fun mayFinish(onLastPage: Boolean, scrolling: Boolean, predictiveBack: Boolean): Boolean
}

// Both historical JUnit selectors exercise the same pure pager contract. The current
// Activity changes onboarding steps synchronously; its Back and restoration path is
// exercised separately by NativeOnboardingStartupActivityTest.
internal fun referenceNavigation(): NavigationContract = PagerNavigationFixture()
internal fun nativeNavigation(): NavigationContract = PagerNavigationFixture()

private class PagerNavigationFixture : NavigationContract {
    private val pending = mutableMapOf<Any, (() -> Unit)?>()
    override var predictiveBackTarget: OnboardingBackTarget? = null
        private set

    override fun begin(): Any = Any().also { pending[it] = null }

    override fun attachCancellation(owner: Any, cancel: () -> Unit) {
        if (owner in pending && mayNavigate()) pending[owner] = cancel else cancel()
    }

    override fun complete(owner: Any) {
        pending.remove(owner)
    }

    override fun beginPredictiveBack(sourcePage: Int): OnboardingBackTarget {
        val source = sourcePage.coerceAtLeast(0)
        val target = OnboardingBackTarget(source, (source - 1).coerceAtLeast(0))
        predictiveBackTarget = target
        // Completing a cancelled request can remove it from the map synchronously.
        pending.values.filterNotNull().forEach { cancel -> cancel() }
        return target
    }

    override fun ownsPredictiveBack(target: OnboardingBackTarget) = predictiveBackTarget === target

    override fun endPredictiveBack(target: OnboardingBackTarget) {
        if (ownsPredictiveBack(target)) predictiveBackTarget = null
    }

    override fun mayNavigate() = predictiveBackTarget == null

    override fun mayFinish(onLastPage: Boolean, scrolling: Boolean, predictiveBack: Boolean) =
        onLastPage && pending.isEmpty() && !scrolling && !predictiveBack && mayNavigate()
}
