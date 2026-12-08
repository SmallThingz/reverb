package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackEvent
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeOnboardingFeedbackQueueTest {
    @Test fun recreatedScreenShowsEveryPersistenceFailureOnceAndPreservesUnrelatedEventsInOrder() {
        val lifecycle = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val host = object : NativeScreenHost {
            override val activity = lifecycle.get()
            override fun invalidate() {}
            override fun navigate(route: String) = error("Unexpected navigation")
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }
        val initial = AppFeedbackCenter.events.value
        val posted = mutableListOf<FeedbackEvent>()
        fun post(text: String, tone: FeedbackTone): FeedbackEvent {
            AppFeedbackCenter.post(text, tone)
            return AppFeedbackCenter.events.value.last().also { posted += it }
        }
        val failure = host.activity.getString(R.string.recorder_state_persist_failed)
        try {
            val head = post("Pending notification", FeedbackTone.INFO)
            val first = post(failure, FeedbackTone.ERROR)
            val middle = post("Unrelated failure", FeedbackTone.ERROR)
            val second = post(failure, FeedbackTone.ERROR)
            val tail = post("Saved", FeedbackTone.SUCCESS)
            AppFeedbackCenter.acknowledgeDisplayed(first.copy())
            assertEquals(initial + listOf(head, first, middle, second, tail), AppFeedbackCenter.events.value)
            val saved = NativeOnboardingScreen(host).use { screen ->
                // Simulate a previous process that used the same numeric ID.
                screen.restoreState(Bundle().apply { putLong("dismissed_failure", first.id) })
                screen.start()
                val sheet = requireNotNull(screen.page().sheet)
                assertEquals("failure.dismiss.${first.id}", sheet.dismissId)
                assertEquals(failure, sheet.message)
                screen.action(sheet.dismissId, "")
                screen.action(sheet.dismissId, "") // A delayed duplicate must leave the next failure eligible.
                assertEquals(initial + listOf(head, middle, second, tail), AppFeedbackCenter.events.value)
                screen.saveState()
            }
            assertFalse(saved.containsKey("dismissed_failure"))
            NativeOnboardingScreen(host).use { replacement ->
                replacement.restoreState(saved)
                replacement.start()
                val sheet = requireNotNull(replacement.page().sheet)
                assertEquals("failure.dismiss.${second.id}", sheet.dismissId)
                replacement.action(sheet.dismissId, "")
                assertNull(replacement.page().sheet)
                assertEquals(initial + listOf(head, middle, tail), AppFeedbackCenter.events.value)
                AppFeedbackCenter.acknowledge(tail.id)
                assertEquals(initial + listOf(head, middle, tail), AppFeedbackCenter.events.value)
            }
        } finally {
            posted.forEach(AppFeedbackCenter::acknowledgeDisplayed)
            lifecycle.destroy()
        }
    }
}
