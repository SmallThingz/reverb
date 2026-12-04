package app.smallthingz.reverb

import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.os.Bundle
import app.smallthingz.reverb.ReverbService.BufferSlot
import app.smallthingz.reverb.ReverbService.BufferSlot.LOOPING
import app.smallthingz.reverb.ReverbService.BufferSlot.ONE_SHOT
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeCapturePollingTest : HomeRecorderFixture() {
    @get:Rule val temp = TemporaryFolder()

    private fun item(id: String) = screen.page().items.single { it.id == id }
    private fun ReverbService.StateCallback.reply(generation: Long = 1, active: BufferSlot? = ONE_SHOT,
        listening: Boolean = false, oneSeconds: Float = 13f, retention: RetentionMode? = RetentionMode.TIME,
        exporting: Boolean = false) {
        state(generation, listening, active, oneSeconds, 12345L, 27f, 67890L, true, false, true, retention, exporting)
    }
    private fun ReverbService.reads() = Shadow.extract<HomeClearServiceShadow>(this).reads

    @Test fun bundleRestoredViewSurvivesFirstLiveSnapshotAndThenFollowsStartsAndSwitches() {
        screen.restoreState(Bundle().apply { putByte("buffer", ONE_SHOT.storageCode) })
        screen.start()
        assertTrue(item("home.select.one").checked)
        val loading = item("home.capture.one")
        assertEquals(activity.getString(R.string.loading_audio_history), loading.label)
        assertFalse(loading.checked)
        assertFalse(loading.enabled)
        assertEquals("", loading.value)
        assertEquals("—", item("home.primary").label)

        val service = recorder()
        connect(service)
        service.reads().single().reply(active = LOOPING, listening = true)
        assertTrue(item("home.select.one").checked)
        assertFalse(item("home.capture.one").checked)
        assertEquals(formatShortTimer(13f), item("home.primary").label)
        assertEquals(formatShortFileSize(12345L), item("home.secondary").label)
        poll()
        service.reads().last().reply(active = LOOPING, listening = true)
        assertTrue(item("home.select.one").checked)
        poll()
        service.reads().last().reply(active = LOOPING)
        assertTrue(item("home.select.one").checked)
        poll()
        service.reads().last().reply(generation = 2, active = LOOPING, listening = true, retention = RetentionMode.SIZE)
        assertTrue(item("home.select.loop").checked)
        assertTrue(item("home.capture.loop").checked)
        assertEquals(formatShortFileSize(67890L), item("home.primary").label)
        assertEquals(formatShortTimer(27f), item("home.secondary").label)
        poll()
        service.reads().last().reply(generation = 3, active = ONE_SHOT, listening = true)
        assertTrue(item("home.capture.one").checked)
        assertEquals(ONE_SHOT.storageCode, screen.saveState().getByte("buffer"))
        poll()
        service.reads().last().reply(generation = 4, active = ONE_SHOT)
        screen.stop()
        val replacement = recorder()
        connect(replacement)
        assertTrue(item("home.select.one").checked)
        assertFalse(item("home.capture.one").enabled)
        replacement.reads().single().reply(generation = 0, active = LOOPING, listening = true)
        assertTrue(item("home.select.loop").checked)
        assertTrue(item("home.capture.loop").checked)
    }

    @Test fun explicitExportCompletionRefreshBypassesSlowPollAndOlderRepliesCannotUndoIt() {
        val service = recorder()
        connect(service)
        val reads = service.reads()
        reads.single().reply()
        poll()
        val slowPoll = reads.last()
        repeat(3) { poll() }
        assertEquals(2, reads.size)

        PersistentAudioChunkStore(temp.newFolder(), overwriteOldest = false, directorySync = {}).use { store ->
            val snapshot = ReverbService.TimelineSnapshot(store.RangeLease(store, emptyList(), 0, 1000, 1.0))
            screen.submitPinnedExport(service, ExportRange(0f, 1f, null), snapshot)
            assertFalse(item("nav:library").enabled)
            Shadow.extract<HomeClearServiceShadow>(service).exportReceiver.saveQueued("accepted")
        }
        assertEquals(3, reads.size)
        reads.last().reply(generation = 4, oneSeconds = 55f)
        assertTrue(item("nav:library").enabled)
        poll()
        assertEquals(3, reads.size)
        slowPoll.reply(generation = 4, oneSeconds = 1f, exporting = true)
        assertEquals(formatShortTimer(55f), item("home.primary").label)
        assertTrue(item("nav:library").enabled)
        poll()
        assertEquals(4, reads.size)
        reads.last().reply(generation = 3, active = LOOPING, listening = true, exporting = true)
        assertTrue(item("home.select.one").checked)
        assertTrue(item("nav:library").enabled)
        poll()
        reads.last().reply(generation = 5, exporting = true)
        assertFalse(item("nav:library").enabled)
        shadowOf(activity.application).denyPermissions(RECORD_AUDIO)
        poll()
        reads.last().reply(generation = 5, exporting = true)
        assertTrue(item("permission.allow").enabled)
        assertTrue(item("nav:library").enabled)
    }

    @Test fun sameServiceRebindRejectsOldRepliesAndStorageWaitOnlyReleasesItsOwnPoll() {
        val service = recorder()
        connect(service)
        val reads = service.reads()
        val oldExplicit = reads.single()
        poll()
        val oldPoll = reads.last()
        screen.action("home.select.loop", "")
        screen.stop()
        connect(service)
        poll()
        val currentPoll = reads.last()
        val count = reads.size
        assertFalse(item("home.capture.loop").enabled)
        oldPoll.awaitingStorage()
        oldExplicit.reply(generation = 100, active = ONE_SHOT, listening = true)
        poll()
        assertEquals(count, reads.size)
        assertTrue(item("home.select.loop").checked)
        assertEquals(activity.getString(R.string.loading_audio_history), item("home.capture.loop").label)
        currentPoll.awaitingStorage()
        poll()
        assertEquals(count + 1, reads.size)
        reads.last().reply(generation = 0, active = ONE_SHOT, retention = null)
        assertTrue(item("home.select.loop").checked)
        assertEquals(activity.getString(R.string.buffer_disabled), item("home.primary").label)
        poll()
        reads.last().reply(generation = 1, active = LOOPING, listening = true)
        assertTrue(item("home.capture.loop").checked)
    }
}
