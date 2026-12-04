package app.smallthingz.reverb

import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Looper
import androidx.activity.ComponentActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit.MILLISECONDS

class HomeClearBindingActivity : ComponentActivity() {
    val connections = mutableSetOf<ServiceConnection>()
    override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
        if (service.component?.className != ReverbService::class.java.name)
            return super.bindService(service, connection, flags)
        return connections.add(connection)
    }
    override fun unbindService(connection: ServiceConnection) {
        if (!connections.remove(connection)) super.unbindService(connection)
    }
}

/** Hold the state reply across unbind. Clear status and the destructive error read use the actual service. */
@Implements(ReverbService::class, isInAndroidSdk = false)
class HomeClearServiceShadow {
    val reads = mutableListOf<ReverbService.StateCallback>()
    lateinit var exportReceiver: ReverbService.AudioFileReceiver
    val snapshotSlots = mutableListOf<ReverbService.BufferSlot>()
    lateinit var snapshotReply: (ReverbService.TimelineSnapshot?) -> Unit
    @Implementation fun getState(callback: ReverbService.StateCallback) { reads.add(callback) }
    @Implementation fun setAppUiForeground(owner: Any, foreground: Boolean) {}
    @Implementation fun acquireTimelineSnapshot(slot: ReverbService.BufferSlot, callback: (ReverbService.TimelineSnapshot?) -> Unit) {
        snapshotSlots.add(slot)
        snapshotReply = callback
    }
    @Implementation fun dumpRecordingRange(snapshot: ReverbService.TimelineSnapshot, start: Float, end: Float,
                                          receiver: ReverbService.AudioFileReceiver, name: String) {
        exportReceiver = receiver
        snapshot.close()
    }
}

abstract class HomeRecorderFixture {
    internal val controller = Robolectric.buildActivity(HomeClearBindingActivity::class.java).setup()
    internal val activity = controller.get()
    internal val blob = NativeBlobBinding(activity)
    internal val screen = NativeHomeScreen(object : NativeScreenHost {
        override val activity get() = this@HomeRecorderFixture.activity
        override fun invalidate() {}
        override fun navigate(route: String) = error(route)
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission request")
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
    }, blob)
    internal val main = shadowOf(Looper.getMainLooper())
    private val originalEventIds = AppFeedbackCenter.events.value.map { it.id }.toSet()
    internal val newEvents get() = AppFeedbackCenter.events.value.filter { it.id !in originalEventIds }

    @Before fun setUp() {
        shadowOf(activity.application).grantPermissions(RECORD_AUDIO)
        controller.visible().windowFocusChanged(true)
    }

    @After fun tearDown() {
        screen.close()
        controller.pause().stop().destroy()
        for (event in newEvents) AppFeedbackCenter.acknowledge(event.id)
    }

    internal fun recorder() = Robolectric.buildService(ReverbService::class.java).get()
    internal fun connect(recorder: ReverbService) {
        screen.start()
        main.idleFor(300, MILLISECONDS)
        activity.connections.single().onServiceConnected(ComponentName(activity, ReverbService::class.java),
            recorder.BackgroundRecorderBinder())
    }
    internal fun poll() = main.idleFor(510, MILLISECONDS)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeClearFeedbackTest : HomeRecorderFixture() {
    private fun ReverbService.clear(id: Long, phase: BufferClearPhase) {
        ReflectionHelpers.setField(this, "bufferClearStatus", BufferClearStatus(id, ReverbService.BufferSlot.ONE_SHOT, phase))
    }
    private fun ReverbService.report(message: String) {
        ReflectionHelpers.getField<RecorderErrorState>(this, "recorderErrors").report(message)
    }

    @Test fun failureWhileUnboundIsShownOnceOnResumeAndRetiredStateCannotConsumeIt() {
        val recorder = recorder()
        recorder.clear(7, BufferClearPhase.RUNNING)
        connect(recorder)
        val stale = Shadow.extract<HomeClearServiceShadow>(recorder).reads.single()
        assertTrue(screen.page().items.any { it.id == "clear.cancel.7" })
        screen.stop()
        assertTrue(activity.connections.isEmpty())
        assertEquals(BufferClearPhase.RUNNING, recorder.currentBufferClearStatus()?.phase)
        recorder.clear(7, BufferClearPhase.FAILED)
        recorder.report("Clear failed while Home was unbound")

        controller.pause()
        connect(recorder)
        stale.state(99, true, ReverbService.BufferSlot.LOOPING, 5f, 10, 5f, 10,
            true, false, true, RetentionMode.TIME, false)
        poll()
        assertNull(screen.page().sheet)
        assertTrue(screen.page().items.single { it.id == "home.select.one" }.checked)
        controller.resume()
        // Leave the new recorder-state read outstanding, as during storage initialization.
        poll()
        val sheet = requireNotNull(screen.page().sheet)
        assertEquals("Clear failed while Home was unbound", sheet.message)
        assertFalse(screen.page().items.any { it.id == "clear.cancel.7" })
        screen.action(sheet.dismissId, "")
        poll()
        assertNull(screen.page().sheet)
        assertNull(recorder.consumePendingError())
    }

    @Test fun firstBindDrainsAnUnobservedFailureAndLaterOrdinaryServiceErrors() {
        val recorder = recorder()
        recorder.clear(5, BufferClearPhase.FAILED)
        recorder.report("Unobserved clear failure")
        connect(recorder)
        val sheet = requireNotNull(screen.page().sheet)
        assertEquals("Unobserved clear failure", sheet.message)
        screen.action(sheet.dismissId, "")
        poll()
        assertNull(screen.page().sheet)
        recorder.report("Recorder storage unavailable")
        poll()
        assertEquals("Recorder storage unavailable", screen.page().sheet?.message)
    }

    @Test fun onlyMatchingCancellationPostsOnceIncludingAcrossRebindToTheSameService() {
        val original = recorder()
        original.clear(10, BufferClearPhase.CANCELLING)
        connect(original)
        screen.stop()
        original.clear(10, BufferClearPhase.CANCELLED)
        connect(original)
        poll()
        val feedback = newEvents.single()
        assertEquals(activity.getString(R.string.clear_buffer_cancelled), feedback.message)
        assertEquals(FeedbackTone.INFO, feedback.tone)
        assertNull(screen.page().sheet)

        original.clear(11, BufferClearPhase.RUNNING)
        poll()
        screen.stop()
        val replacement = recorder()
        replacement.clear(11, BufferClearPhase.CANCELLED)
        connect(replacement)
        replacement.clear(12, BufferClearPhase.RUNNING)
        poll()
        replacement.clear(13, BufferClearPhase.CANCELLED)
        poll()
        assertEquals(listOf(feedback), newEvents)
    }
}
