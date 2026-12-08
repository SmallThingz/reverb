package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeSavingSummary
import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeCapturePollingTest : HomeRecorderFixture() {
    @get:Rule val temp = TemporaryFolder()

    private fun assertCancellableSaving(page: NativePage) {
        val saving = requireNotNull(page.homeCaptureSummary as? HomeSavingSummary)
        assertEquals(activity.getString(R.string.saving), saving.title)
        assertEquals(activity.getString(R.string.app_name), saving.appName)
        assertEquals(activity.getString(R.string.in_progress), saving.inProgress)
        val status = page.items.single { it.id == "home.status" }
        assertEquals("text", status.kind)
        assertEquals(saving.title, status.label)
        val cancel = page.items.single { it.id == "export.cancel" }
        assertEquals(activity.getString(R.string.common_cancel), cancel.label)
        assertTrue(cancel.enabled)
    }

    private fun item(id: String) = screen.page().items.single { it.id == id }
    private fun ReverbService.StateCallback.reply(generation: Long = 1, active: BufferSlot? = ONE_SHOT,
        listening: Boolean = false, oneSeconds: Float = 13f, retention: RetentionMode? = RetentionMode.TIME,
        exporting: Boolean = false) {
        state(generation, listening, active, oneSeconds, 12345L, 27f, 67890L, true, false, true, retention, exporting)
    }
    private fun ReverbService.reads() = Shadow.extract<HomeClearServiceShadow>(this).reads

    @Test fun repeatedFullIdleSamplesReuseStateAndLocalizeOnlyWhenDeliveryInputsChange() {
        val recorder = recorder()
        connect(recorder)
        val service = Shadow.extract<HomeClearServiceShadow>(recorder)
        fun deliver(generation: Long, exporting: Boolean = false) =
            service.reads.last().state(generation, false, ONE_SHOT, 13f, 12345L, 27f, 67890L,
                true, true, true, RetentionMode.TIME, exporting)
        fun stateOwner() = ReflectionHelpers.getField<Any>(screen, "lastSnapshot")
        activity.countHomeStrings = true
        deliver(1)
        assertTrue("Initial page must actually resolve Home strings", activity.homeStrings > 0)
        val initial = stateOwner()
        repeat(30) {
            poll()
            activity.homeStrings = 0
            deliver(1)
            assertSame(initial, stateOwner())
            assertEquals("Duplicate poll localized Home labels", 0, activity.homeStrings)
        }
        poll()
        deliver(2)
        assertNotSame(initial, stateOwner())
        assertFalse(item("home.capture.one").enabled)
        ReflectionHelpers.setField(recorder, "captureStoresAdmitted", true)
        ReflectionHelpers.setField(recorder, "captureInitializationPending", false)
        ReflectionHelpers.setField(recorder, "persistenceFailureBlocked", true)
        assertTrue(recorder.canRetryCaptureConfiguration())
        poll()
        deliver(2)
        assertTrue(item("home.capture.one").enabled)
        screen.action("home.select.loop", "")
        poll()
        deliver(2, exporting = true)
        assertTrue(item("home.select.loop").checked)
        assertNoncancellableSaving(screen.page())
        service.cancellable = true
        poll()
        deliver(2, exporting = true)
        assertCancellableSaving(screen.page())
        shadowOf(activity.application).denyPermissions(RECORD_AUDIO)
        poll()
        deliver(2, exporting = true)
        assertNotNull(item("permission.allow"))
        shadowOf(activity.application).grantPermissions(RECORD_AUDIO)
        poll()
        deliver(2, exporting = true)
        assertTrue(item("home.select.loop").checked)
        assertCancellableSaving(screen.page())
    }

    @Test fun fullStoppedOneShotAdmitsAuditionAndBufferSwipeWithoutCapture() {
        screen.restoreState(Bundle().apply { putByte("buffer", ONE_SHOT.storageCode) })
        val service = recorder()
        connect(service)
        val recorder = Shadow.extract<HomeClearServiceShadow>(service)
        fun ReverbService.StateCallback.fullOneShot(exporting: Boolean) =
            state(3, false, LOOPING, 15f, 30000L, 7f, 14000L, true, true, true, RetentionMode.TIME, exporting)
        recorder.reads.single().fullOneShot(exporting = true)
        assertFalse(item("home.range.one").enabled)
        poll()
        val afterExport = recorder.reads.last()

        val motion = NativeScreenMotion(
            activity, R.drawable.reverb_icon_arrow_back, R.drawable.reverb_icon_warning, R.string.back,
        ) { reverbButtonPresentation }.apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            admitsHomeOrigin = { hasWindowFocus() && admitsNativeHomePull("home", screen.page()) }
            admitsHome = { _, _ -> admitsHomeOrigin() }
            trackingHomeSwipe = { blob.trackingHomeSwipe }
            navigate = { error("Blob gesture opened panel $it") }
            preview = { error("Blob gesture started panel preview $it") }
        }
        activity.setContentView(motion)
        val actions = mutableListOf<String>()
        fun mount() = blob.mount(motion.content, item("home.capture.one"), 0, 0, 320, 160, false) { id, value ->
            actions.add(id)
            screen.action(id, value)
        }
        mount()
        try {
            fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
            motion.measure(exact(320), exact(240))
            motion.layout(0, 0, 320, 240)
            val view = motion.content.getChildAt(0)
            assertTrue(view.isAttachedToWindow && view.hasWindowFocus())
            assertFalse(view.createAccessibilityNodeInfo().actionList.any {
                it.id == AccessibilityNodeInfo.ACTION_CLICK
            })
            assertFalse(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))

            val origin = IntArray(2).also(motion::getLocationOnScreen)
            assertTrue(blob.hit(origin[0] + 200f, origin[1] + 60f))
            assertFalse(motion.admitsHome(origin[0] + 200f, origin[1] + 60f))
            var down = SystemClock.uptimeMillis()
            fun touch(action: Int, elapsed: Long, x: Float) {
                val event = MotionEvent.obtain(down, down + elapsed, action, x + origin[0], 60f + origin[1], 0)
                try {
                    event.offsetLocation(-origin[0].toFloat(), -origin[1].toFloat())
                    assertTrue(motion.dispatchTouchEvent(event))
                } finally {
                    event.recycle()
                }
            }

            val held = ViewConfiguration.getLongPressTimeout() + 10L
            touch(MotionEvent.ACTION_DOWN, 0, 200f)
            touch(MotionEvent.ACTION_MOVE, held, 120f)
            touch(MotionEvent.ACTION_CANCEL, held + 10, 120f)
            assertTrue(recorder.snapshotSlots.isEmpty())

            afterExport.fullOneShot(exporting = false)
            assertFalse(item("home.capture.one").enabled)
            assertTrue(item("home.range.one").enabled)
            mount()
            assertSame(view, motion.content.getChildAt(0))
            assertTrue(motion.admitsHome(origin[0] + 200f, origin[1] + 60f))
            assertFalse(view.createAccessibilityNodeInfo().actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
            down += held + 20
            touch(MotionEvent.ACTION_DOWN, 0, 200f)
            touch(MotionEvent.ACTION_UP, 10, 200f)
            assertTrue(actions.isEmpty())
            assertTrue(recorder.snapshotSlots.isEmpty())

            down += 20
            touch(MotionEvent.ACTION_DOWN, 0, 200f)
            touch(MotionEvent.ACTION_MOVE, held, 120f)
            touch(MotionEvent.ACTION_MOVE, held + 10, 80f)
            assertEquals(listOf(ONE_SHOT), recorder.snapshotSlots)
            val audition = ReflectionHelpers.getField<NativeBlobAudition>(blob, "audition")
            assertNotNull(ReflectionHelpers.getField<Any?>(audition, "token"))
            touch(MotionEvent.ACTION_CANCEL, held + 20, 80f)
            assertNull("CANCEL must retire the audition immediately", ReflectionHelpers.getField<Any?>(audition, "token"))
            assertTrue(actions.isEmpty())
            assertTrue(item("home.select.one").checked)

            PersistentAudioChunkStore(temp.newFolder(), overwriteOldest = false, directorySync = {}).use { store ->
                fun livePins(): Int = synchronized(store) { ReflectionHelpers.getField(store, "activeRangeLeases") }
                ReverbService.TimelineSnapshot(store.RangeLease(store, emptyList(), 0, 1000, 1.0)).use { late ->
                    assertEquals(1, livePins())
                    assertEquals(1, late.channelCount)
                    recorder.snapshotReply(late)
                    assertNull("A canceled reply must not start playback", ReflectionHelpers.getField<Any?>(audition, "transport"))
                    // The IO worker owns the close. Observe its release before fixture cleanup can close the lease.
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                    while (livePins() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
                    assertEquals("The canceled audition still pins its snapshot", 0, livePins())
                    assertThrows(IllegalStateException::class.java) { late.channelCount }
                    assertFalse(store.hasRangeLeaseCloseFailure())
                }
            }

            down += held + 30
            touch(MotionEvent.ACTION_DOWN, 0, 200f)
            touch(MotionEvent.ACTION_MOVE, 10, 80f)
            touch(MotionEvent.ACTION_UP, 20, 80f)
            assertTrue(item("home.select.one").checked)
            // Advance through the binding's choreographed settle and its direct Home commit.
            main.idleFor(400, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertTrue(item("home.select.loop").checked)
            assertEquals("home.capture.loop", screen.page().items.single { it.kind == "blob" }.id)
            assertTrue(actions.isEmpty())
            assertEquals(listOf(ONE_SHOT), recorder.snapshotSlots)
        } finally {
            blob.unmount()
        }
    }

    @Test fun bundleRestoredViewSurvivesFirstLiveSnapshotAndThenFollowsStartsAndSwitches() {
        screen.restoreState(Bundle().apply { putByte("buffer", ONE_SHOT.storageCode) })
        screen.start()
        assertTrue(item("home.select.one").checked)
        val loading = item("home.capture.one")
        assertEquals(activity.getString(R.string.loading_audio_history), loading.label)
        assertFalse(loading.checked)
        assertFalse(loading.enabled)
        assertEquals("", loading.value)
        assertFalse(screen.page().items.any { it.id == "home.primary" || it.id == "home.secondary" })

        val service = recorder()
        connect(service)
        service.reads().single().reply(active = LOOPING, listening = true)
        assertTrue(item("home.select.one").checked)
        assertFalse(item("home.capture.one").checked)
        assertEquals(formatShortTimer(13f), item("home.primary").label)
        assertFalse(screen.page().items.any { it.id == "home.secondary" })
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
