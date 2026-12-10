package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeStartupRouteWhileFinishingTest {
    @Test fun publishedPreferenceDuringFinishCannotUncoverRestoredRoutes() = runBlocking {
        withTimeout(5_000) {
            val coordinator = OnboardingFinishCoordinator()
            val shown = AtomicBoolean(false)
            val published = CompletableDeferred<Unit>()
            val finishReload = CompletableDeferred<Unit>()
            assertTrue(coordinator.submit({
                shown.set(true)
                published.complete(Unit)
                finishReload.await()
                true
            }, { throw AssertionError("Finish failed", it) }))
            try {
                published.await()
                assertTrue(shown.get())
                assertEquals(OnboardingFinishState.RUNNING, coordinator.state.value)
                val waiting = NativeRouteStack(onboardingPendingForUi(coordinator.state.value) { !shown.get() },
                    listOf("home", "settings"))
                assertEquals(listOf("onboarding"), waiting.snapshot())
                finishReload.complete(Unit)
                coordinator.state.first { it == OnboardingFinishState.SUCCEEDED }
                val completed = NativeRouteStack(onboardingPendingForUi(coordinator.state.value) { !shown.get() },
                    waiting.snapshot())
                assertEquals(listOf("home"), completed.snapshot())
            } finally {
                finishReload.complete(Unit)
            }
        }
        Unit
    }
}
