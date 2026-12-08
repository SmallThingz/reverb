package app.smallthingz.reverb

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import app.smallthingz.reverb.ReverbService.BufferSlot
import app.smallthingz.reverb.ReverbService.BufferSlot.LOOPING
import app.smallthingz.reverb.ReverbService.BufferSlot.ONE_SHOT
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeCaptureBufferRestorationTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Home : HomeRecorderFixture() {
        fun item(id: String) = screen.page().items.single { it.id == id }
        fun selection(slot: BufferSlot) {
            assertEquals(slot == ONE_SHOT, item("home.select.one").checked)
            assertEquals(slot == LOOPING, item("home.select.loop").checked)
            assertEquals(slot.storageCode, screen.saveState().getByte("buffer"))
        }
    }

    private fun <T> withHome(block: Home.() -> T): T {
        val home = Home()
        home.setUp()
        try { return home.block() } finally { home.tearDown() }
    }

    private fun withRecorder(block: (ReverbService) -> Unit) {
        withHomeCaptureStores(temporary.newFolder()) { recorder, _ -> block(recorder) }
    }

    private fun ReverbService.report(listening: Boolean, active: BufferSlot) {
        ReflectionHelpers.setField(this, "activeBufferSlot", active)
        ReflectionHelpers.setField(this, "state", if (listening) ReverbService.STATE_LISTENING else ReverbService.STATE_READY)
        ReflectionHelpers.setField(this, "durableListeningIntentEnabled", listening)
        ReflectionHelpers.getField<AtomicLong>(this, "listeningCommandGeneration").incrementAndGet()
    }

    @Test
    @Config(shadows = [ServiceStateOsShadow::class])
    fun stoppedRecorderDestinationDoesNotReplaceBundleRestoredView() = withRecorder { service ->
        for ((viewed, destination) in listOf(ONE_SHOT to LOOPING, LOOPING to ONE_SHOT)) {
            service.report(false, destination)
            val saved = withHome {
                connect(service)
                main.idle()
                selection(destination)
                screen.action(if (viewed == ONE_SHOT) "home.select.one" else "home.select.loop", "")
                selection(viewed)
                screen.saveState()
            }
            withHome {
                screen.restoreState(saved)
                connect(service)
                selection(viewed)
                assertFalse(screen.page().items.any { it.id == "home.primary" || it.id == "home.secondary" })
                main.idle()
                assertEquals(formatShortFileSize(0), item("home.primary").label)
                selection(viewed)
            }
        }
    }

    @Test
    @Config(shadows = [ServiceStateOsShadow::class])
    fun firstRunningSnapshotEstablishesBaselineAndLaterStartsAndSwitchesAreFollowed() = withRecorder { service ->
        withHome {
            screen.restoreState(Bundle().apply { putByte("buffer", ONE_SHOT.storageCode) })
            service.report(true, LOOPING)
            connect(service)
            main.idle()
            selection(ONE_SHOT)
            assertEquals(formatShortFileSize(0), item("home.primary").label)
            poll()
            selection(ONE_SHOT)
            service.report(false, LOOPING)
            poll()
            selection(ONE_SHOT)
            service.report(true, LOOPING)
            poll()
            selection(LOOPING)
            assertTrue(item("home.capture.loop").checked)
            service.report(true, ONE_SHOT)
            poll()
            selection(ONE_SHOT)
            assertTrue(item("home.capture.one").checked)
        }
    }

    @Test
    @Config(shadows = [ServiceStateOsShadow::class])
    fun invalidSavedCodeUsesColdStartupUnlessUserChoosesBeforeDelivery() = withRecorder { service ->
        service.report(true, LOOPING)
        withHome {
            val legacy = Bundle().apply {
                putBundle("native_main_saveable", Bundle().apply { putInt("capture_buffer", -1) })
            }
            migratedNativeScreenStates(activity.savedStateRegistry, legacy)?.getBundle("home")?.let(screen::restoreState)
            assertFalse(screen.saveState().containsKey("buffer"))
            connect(service)
            main.idle()
            selection(LOOPING)
        }
        withHome {
            connect(service)
            assertFalse(screen.saveState().containsKey("buffer"))
            assertFalse(screen.page().items.any { it.id == "home.primary" || it.id == "home.secondary" })
            screen.action("home.select.one", "")
            selection(ONE_SHOT)
            main.idle()
            assertEquals(formatShortFileSize(0), item("home.primary").label)
            selection(ONE_SHOT)
        }
    }

    private fun ReverbService.StateCallback.reply(seconds: Float) =
        state(1, false, ONE_SHOT, seconds, 100, 0f, 0, true, false, true, RetentionMode.TIME, false)

    @Test
    @Config(shadows = [HomeClearServiceShadow::class], instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
    fun periodicStateReadsAreBoundedWhileExplicitRefreshStillRuns() = withHome {
        val service = recorder()
        connect(service)
        val recorder = Shadow.extract<HomeClearServiceShadow>(service)
        recorder.reads.single().reply(2f)
        repeat(24) { poll() }
        assertEquals(2, recorder.reads.size)
        val held = recorder.reads.last()
        PersistentAudioChunkStore(temporary.newFolder(), overwriteOldest = false, directorySync = {}).use { store ->
            val snapshot = ReverbService.TimelineSnapshot(store.RangeLease(store, emptyList(), 0, 1000, 1.0))
            screen.submitPinnedExport(service, ExportRange(0f, 1f, null), snapshot)
            recorder.exportReceiver.saveQueued("accepted")
        }
        assertEquals(3, recorder.reads.size)
        recorder.reads.last().reply(7f)
        assertEquals(formatShortTimer(7f), item("home.primary").label)
        poll()
        assertEquals(3, recorder.reads.size)
        held.reply(1f)
        assertEquals(formatShortTimer(7f), item("home.primary").label)
        poll()
        assertEquals(4, recorder.reads.size)
        recorder.reads.last().reply(8f)
        assertEquals(formatShortTimer(8f), item("home.primary").label)
    }

    @Test
    @Config(shadows = [ServiceStateOsShadow::class])
    fun awaitingStorageAndUnavailableStateReleasePeriodicAdmission() = withRecorder { service ->
        withHome {
            val responses = ArrayDeque<Runnable>()
            ReflectionHelpers.setField(service, "captureStoresReady", false)
            ReflectionHelpers.setField(service, "captureInitializationPending", true)
            ReflectionHelpers.setField(service, "mainHandler", object : Handler(Looper.getMainLooper()) {
                override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
                    responses.addLast(requireNotNull(msg.callback))
                    return true
                }
            })
            fun deliver() {
                assertEquals(1, responses.size)
                responses.removeFirst().run()
            }
            connect(service)
            deliver()
            repeat(2) {
                poll()
                poll()
                deliver()
                assertFalse(screen.page().items.any { it.id == "home.primary" || it.id == "home.secondary" })
                assertFalse(screen.saveState().containsKey("buffer"))
            }
            ReflectionHelpers.setField(service, "captureInitializationPending", false)
            assertTrue(service.isCaptureConfigurationUnavailable())
            assertFalse(service.canRetryCaptureConfiguration())
            val captureTaps = ReflectionHelpers.getField<Long>(service, "nextCaptureTap")
            repeat(2) {
                poll()
                deliver()
                for (suffix in listOf("one", "loop")) {
                    screen.action("home.select.$suffix", "")
                    assertEquals(activity.getString(R.string.buffer_disabled), item("home.primary").label)
                    val review = item("home.capture.$suffix")
                    assertTrue(review.enabled)
                    assertFalse(review.checked)
                    assertEquals(activity.getString(R.string.buffer_disabled), review.label)
                    assertEquals(activity.getString(R.string.background_review), review.value)
                    screen.action(review.id, "")
                    assertEquals(captureTaps, ReflectionHelpers.getField<Long>(service, "nextCaptureTap"))
                }
            }
        }
    }

    @Test
    @Config(shadows = [HomeClearServiceShadow::class], instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
    fun retiredConnectionCallbackCannotReleaseNewPeriodicAdmission() = withHome {
        val service = recorder()
        val reads = Shadow.extract<HomeClearServiceShadow>(service).reads
        connect(service)
        poll()
        assertEquals(2, reads.size)
        val retired = reads.last()
        screen.stop()
        connect(service)
        poll()
        assertEquals(4, reads.size)
        val current = reads.last()
        assertNotSame(retired, current)
        retired.awaitingStorage()
        retired.reply(99f)
        repeat(24) { poll() }
        assertEquals(4, reads.size)
        assertFalse(screen.page().items.any { it.id == "home.primary" || it.id == "home.secondary" })
        current.awaitingStorage()
        poll()
        assertEquals(5, reads.size)
        reads.last().reply(3f)
        assertEquals(formatShortTimer(3f), item("home.primary").label)
    }
}

/** A bound recorder can exercise its real state reader and snapshot acquisition without opening audio input. */
internal fun withHomeCaptureStores(root: File, block: (ReverbService, PersistentAudioChunkStore) -> Unit) {
    val previous = ServiceStateOsShadow.fixtureRoot
    ServiceStateOsShadow.fixtureRoot = root.toPath().toAbsolutePath().normalize()
    try {
        PersistentAudioChunkStore(root.resolve("one"), overwriteOldest = false, directorySync = {}).use { one ->
            PersistentAudioChunkStore(root.resolve("loop"), directorySync = {}).use { loop ->
                for (store in listOf(one, loop)) {
                    store.configure(RetentionMode.SIZE, 1_048_576L, 8000, 1, PcmSampleFormat.PCM_16)
                }
                val service = Robolectric.buildService(ReverbService::class.java).get()
                ReflectionHelpers.setField(service, "audioHandler", Handler(Looper.getMainLooper()))
                ReflectionHelpers.setField(service, "oneShotAudioChunkStore", one)
                ReflectionHelpers.setField(service, "loopingAudioChunkStore", loop)
                ReflectionHelpers.setField(service, "captureStoresReady", true)
                ReflectionHelpers.setField(service, "configuredRetentionMode", RetentionMode.SIZE)
                block(service, one)
            }
        }
    } finally { ServiceStateOsShadow.fixtureRoot = previous }
}
