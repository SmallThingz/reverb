package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import app.smallthingz.nativecomponents.reverb.HomeSavingSummary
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
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.TimeUnit.MILLISECONDS

class HomeClearBindingActivity : ComponentActivity() {
    val connections = mutableSetOf<ServiceConnection>()
    var countHomeStrings = false
    var homeStrings = 0
    override fun getResources(): android.content.res.Resources {
        if (countHomeStrings && Thread.currentThread().stackTrace.any {
                it.className == NativeHomeScreen::class.java.name && it.methodName == "text"
            }) homeStrings++
        return super.getResources()
    }
    override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
        if (service.component?.className != ReverbService::class.java.name)
            return super.bindService(service, connection, flags)
        return connections.add(connection)
    }
    override fun unbindService(connection: ServiceConnection) {
        if (!connections.remove(connection)) super.unbindService(connection)
    }
}

/** Hold recorder callbacks at the service boundary while tests exercise the real Home owner. */
@Implements(ReverbService::class, isInAndroidSdk = false)
class HomeClearServiceShadow {
    val reads = mutableListOf<ReverbService.StateCallback>()
    lateinit var exportReceiver: ReverbService.AudioFileReceiver
    val snapshotSlots = mutableListOf<ReverbService.BufferSlot>()
    lateinit var snapshotReply: (ReverbService.TimelineSnapshot?) -> Unit
    var onDump: (ReverbService.TimelineSnapshot, Float, Float) -> Unit = { _, _, _ -> }
    var cancellable = false
    @Implementation fun currentExportCancellable(): Boolean = cancellable
    @Implementation fun getState(callback: ReverbService.StateCallback) { reads.add(callback) }
    @Implementation fun setAppUiForeground(owner: Any, foreground: Boolean) {}
    @Implementation fun acquireTimelineSnapshot(slot: ReverbService.BufferSlot, callback: (ReverbService.TimelineSnapshot?) -> Unit) {
        snapshotSlots.add(slot)
        snapshotReply = callback
    }
    @Implementation fun dumpRecordingRange(snapshot: ReverbService.TimelineSnapshot, start: Float, end: Float,
                                          receiver: ReverbService.AudioFileReceiver, name: String) {
        exportReceiver = receiver
        try { onDump(snapshot, start, end) } finally { snapshot.close() }
    }
}

abstract class HomeRecorderFixture {
    internal val controller = run {
        // setup() registers the decor. Legacy graphics needs ADD_FLAG_APP_VISIBLE at that point.
        val option = "robolectric.areWindowsMarkedVisible"
        val previous = System.setProperty(option, "true")
        try {
            Robolectric.buildActivity(HomeClearBindingActivity::class.java).setup()
        } finally {
            if (previous == null) System.clearProperty(option) else System.setProperty(option, previous)
        }
    }
    internal val activity = controller.get()
    internal val blob = NativeBlobBinding(activity) {
        val content = activity.findViewById<android.view.ViewGroup>(android.R.id.content)
        if (content != null && content.childCount == 1) content.getChildAt(0) else null
    }
    internal var onInvalidated: () -> Unit = {}
    internal val screen = NativeHomeScreen(object : NativeScreenHost {
        override val activity get() = this@HomeRecorderFixture.activity
        override fun invalidate() = onInvalidated()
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
    internal fun assertNoncancellableSaving(page: NativePage) {
        val saving = requireNotNull(page.homeCaptureSummary as? HomeSavingSummary)
        assertEquals(activity.getString(R.string.saving), saving.title)
        assertEquals(activity.getString(R.string.app_name), saving.appName)
        assertEquals(activity.getString(R.string.in_progress), saving.inProgress)
        assertFalse(page.items.any { it.id == "home.status" || it.id == "export.cancel" })
    }

    internal fun poll() = main.idleFor(510, MILLISECONDS)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class CapturePendingSavePresentationTest : HomeRecorderFixture() {
    @get:Rule val temp = TemporaryFolder()

    @Test fun elapsedAnimationAndStaleIdlePollCannotDismissUnacknowledgedSave() {
        val recorder = recorder()
        connect(recorder)
        val service = Shadow.extract<HomeClearServiceShadow>(recorder)
        fun ReverbService.StateCallback.idleRecorder() {
            state(1, false, ReverbService.BufferSlot.ONE_SHOT, 1f, 4096L, 0f, 0L,
                true, false, true, RetentionMode.TIME, false)
        }
        fun item(id: String) = screen.page().items.single { it.id == id }
        service.reads.single().idleRecorder()
        val duration = item("home.primary")
        assertFalse(screen.page().items.any { it.id == "home.secondary" })
        var firstSavingPage: NativePage? = null
        onInvalidated = {
            val page = screen.page()
            if (firstSavingPage == null && page.items.any { it.id == "nav:library" && !it.enabled }) {
                firstSavingPage = page
            }
        }
        screen.action("home.full.one", "")
        assertEquals(listOf(ReverbService.BufferSlot.ONE_SHOT), service.snapshotSlots)
        PersistentAudioChunkStore(temp.newFolder(), overwriteOldest = false, directorySync = {}).use { store ->
            service.snapshotReply(ReverbService.TimelineSnapshot(store.RangeLease(store, emptyList(), 0, 1000, 1.0)))
        }

        val first = requireNotNull(firstSavingPage)
        assertNoncancellableSaving(first)
        val firstItems = first.items
        assertFalse(firstItems.single { it.id == "home.full.one" }.enabled)
        assertFalse(firstItems.single { it.id == "home.capture.one" }.enabled)
        onInvalidated = {}
        assertNoncancellableSaving(screen.page())
        assertFalse(item("nav:library").enabled)
        assertSame(duration, item("home.primary"))
        assertFalse(screen.page().items.any { it.id == "home.secondary" })
        var answered = service.reads.size
        repeat(600) {
            main.idleFor(17, MILLISECONDS)
            activity.window.decorView.viewTreeObserver.dispatchOnPreDraw()
            while (answered < service.reads.size) service.reads[answered++].idleRecorder()
            assertNoncancellableSaving(screen.page())
            assertFalse(item("nav:library").enabled)
        }
        assertTrue("Expected idle service polls during presentation", answered > 1)

        service.exportReceiver.saveQueued("durable-job")
        assertTrue(item("nav:library").enabled)
        screen.page().let { page ->
            assertFalse(page.homeCaptureSummary is HomeSavingSummary)
            assertFalse(page.items.any { it.id == "home.status" })
        }
        main.idleFor(2000, MILLISECONDS)
        screen.page().let { page ->
            assertFalse(page.homeCaptureSummary is HomeSavingSummary)
            assertFalse(page.items.any { it.id == "home.status" })
        }
    }
}
