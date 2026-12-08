package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import app.smallthingz.nativecomponents.reverb.IdentityFrameMailbox
import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.content.ComponentName
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.DurationBounds
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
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
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeRangeExportTest : HomeRecorderFixture() {
    @get:Rule val temp = TemporaryFolder()
    private val service = recorder()
    private val callbacks = Shadow.extract<HomeClearServiceShadow>(service)
    private fun start(recording: Boolean = false) {
        connect(service)
        reply(recording)
    }
    private fun reply(recording: Boolean, oneSeconds: Float = 10f, active: BufferSlot = ONE_SHOT) =
        callbacks.reads.last().state(1, recording, active, oneSeconds, 10000L, 20f, 20000L,
            true, false, true, RetentionMode.TIME, false)
    private fun item(id: String) = screen.page().items.single { it.id == id }
    private fun wave() = screen.page().items.single { it.kind == "library-range" }.id
    private fun tap(id: String) = screen.action(id, "")
    private fun store() = PersistentAudioChunkStore(temp.newFolder(), overwriteOldest = false, directorySync = {})
    private fun PersistentAudioChunkStore.snapshot(seconds: Double) =
        ReverbService.TimelineSnapshot(this.RangeLease(this, emptyList(), 0, 1000, seconds))
    private fun range(slot: BufferSlot, snapshot: ReverbService.TimelineSnapshot): String {
        tap(if (slot == ONE_SHOT) "home.range.one" else "home.range.loop")
        assertEquals(slot, callbacks.snapshotSlots.last())
        callbacks.snapshotReply(snapshot)
        return wave()
    }
    private fun mount(id: String) = FrameLayout(activity).apply { RangeViewSlots.mount(this, id, 0, 0, 240, 96) }
    private fun assertClosed(snapshot: ReverbService.TimelineSnapshot) {
        // Home withdraws the view synchronously, then releases the service lease on its IO worker.
        repeat(500) {
            try { snapshot.channelCount } catch (_: IllegalStateException) { return }
            Thread.sleep(10)
        }
        fail("The retired timeline snapshot remained readable")
    }

    @Test fun coveredPreviewRequiresTheOriginalBoundDraftThroughDisconnectAndReconnect() {
        start()
        store().use { source ->
            val pinned = source.snapshot(8.0)
            val id = range(ONE_SHOT, pinned)
            screen.action("range.end", "3.75")
            val view = requireNotNull(RangeViewSlots.published(id))
            assertNull(screen.coveredRangePreviewPage())
            assertTrue(screen.coverRangeForLibrary())
            fun preview() = requireNotNull(screen.coveredRangePreviewPage())
            val page = preview()
            assertEquals(id, page.items.single { it.kind == "library-range" }.id)
            assertEquals("3.75", page.items.single { it.id == "range.end" }.value)
            val app = shadowOf(activity.application)
            app.denyPermissions(RECORD_AUDIO)
            try { assertNull(screen.coveredRangePreviewPage()) } finally { app.grantPermissions(RECORD_AUDIO) }
            assertEquals(id, preview().items.single { it.kind == "library-range" }.id)
            assertNull(view.parent)
            assertEquals(listOf(ONE_SHOT), callbacks.snapshotSlots)

            val connection = activity.connections.single()
            val name = ComponentName(activity, ReverbService::class.java)
            connection.onServiceDisconnected(name)
            assertNull(screen.coveredRangePreviewPage())
            assertNull(RangeViewSlots.published(id))
            connection.onServiceConnected(name, service.BackgroundRecorderBinder())
            assertNull(screen.coveredRangePreviewPage())
            assertClosed(pinned)
            screen.start()
            assertFalse(screen.page().items.any { it.kind == "library-range" })
            assertEquals(listOf(ONE_SHOT), callbacks.snapshotSlots)
        }
    }

    @Test fun frozenSelectionTransfersOriginalLeaseOnceAndRemembersOnlyTheExportedSlot() {
        start()
        store().use { source ->
            tap("home.select.loop")
            val snapshot = source.snapshot(12.3456789)
            val id = range(LOOPING, snapshot)
            val layer = mount(id)
            assertEquals(1, layer.childCount)
            assertEquals(snapshot.durationSeconds, item("range.end").value.toDouble(), 0.0)
            screen.action("range.start", "1.25")
            screen.action("range.end", "4.75")
            poll()
            reply(false, oneSeconds = 300f)
            assertEquals(id, wave())
            assertEquals("4.75", item("range.end").value)
            var transfers = 0
            callbacks.onDump = { pinned, start, end ->
                transfers++
                assertSame(snapshot, pinned)
                assertEquals(1, pinned.channelCount)
                assertEquals(1.25f, start, 0f)
                assertEquals(4.75f, end, 0f)
                assertEquals(0, layer.childCount)
                assertEquals(0, mount(id).childCount)
            }
            tap("range.submit")
            tap("range.submit")
            assertEquals(1, transfers)
            assertClosed(snapshot)
            assertNull(getRememberedRangeExport(activity, LOOPING))
            callbacks.exportReceiver.fileReady(RecordingEntity("saved", "saved", "audio/wav", 0, 3500, 7000, "PCM",
                RecordingStorageType.FILE, ""))
            assertEquals(RememberedRangeExport(3500, 7596), getRememberedRangeExport(activity, LOOPING))
            assertNull(getRememberedRangeExport(activity, ONE_SHOT))
        }
    }

    @Test fun staleRepliesFromBackSlotRoundTripAndStopReleaseOnlyTheirOwnSnapshots() {
        start()
        store().use { source ->
            tap("home.range.one")
            val old = callbacks.snapshotReply
            assertEquals(activity.getString(R.string.preparing_audio_selection), item("range.preparing").label)
            poll()
            reply(recording = true, active = LOOPING)
            poll()
            reply(recording = true, active = ONE_SHOT)
            val stale = source.snapshot(4.0)
            old(stale)
            assertClosed(stale)
            tap("home.range.one")
            val canceled = callbacks.snapshotReply
            assertTrue(screen.back())
            val afterBack = source.snapshot(3.0)
            canceled(afterBack)
            assertClosed(afterBack)
            tap("home.range.one")
            val disconnected = callbacks.snapshotReply
            screen.stop()
            connect(service)
            reply(false)
            val current = source.snapshot(8.0)
            val id = range(ONE_SHOT, current)
            val afterStop = source.snapshot(2.0)
            disconnected(afterStop)
            assertClosed(afterStop)
            assertEquals(id, wave())
            assertEquals(1, current.channelCount)
            assertTrue(screen.back())
            assertClosed(current)
            assertEquals(0, mount(id).childCount)
        }
    }

    @Test fun missingAndEmptySnapshotsLeaveCaptureAvailableAndFullExportKeepsItsRequestedSlot() {
        start()
        store().use { source ->
            val empty = source.snapshot(0.0)
            for (reply in listOf(null, empty)) {
                tap("home.range.one")
                callbacks.snapshotReply(reply)
                assertFalse(screen.page().items.any { it.kind == "library-range" })
                assertTrue(item("home.range.one").enabled)
                assertEquals(activity.getString(R.string.nothing_to_export), newEvents.last().message)
                AppFeedbackCenter.acknowledge(newEvents.last().id)
            }
            assertClosed(empty)
            tap("home.full.one")
            assertEquals(ONE_SHOT, callbacks.snapshotSlots.last())
            tap("home.select.loop")
            val original = source.snapshot(6.0)
            var transfers = 0
            callbacks.onDump = { snapshot, start, end ->
                transfers++
                assertSame(original, snapshot)
                assertEquals(0f, start, 0f)
                assertEquals(6f, end, 0f)
            }
            callbacks.snapshotReply(original)
            assertEquals(1, transfers)
            assertTrue(item("home.select.loop").checked)
            assertClosed(original)
        }
    }

    @Test fun cancelAndConfirmClampRetireTheirOwnViewsBeforeReleaseOrExport() {
        start()
        store().use { source ->
            val config = currentExportConfig(activity, service)
            val limit = exportDurationLimitExactSeconds(config.format, config.codec, config.sampleRate, config.channelCount, config.sampleFormat)
            val duration = limit + 500.0
            val canceled = source.snapshot(duration)
            val first = range(ONE_SHOT, canceled)
            tap("range.submit")
            val cancel = requireNotNull(screen.page().sheet).dismissId
            assertEquals(1, canceled.channelCount)
            tap(cancel)
            assertClosed(canceled)
            assertEquals(0, mount(first).childCount)
            val accepted = source.snapshot(duration)
            val next = range(ONE_SHOT, accepted)
            assertNotEquals(first, next)
            var count = 0
            callbacks.onDump = { pinned, from, end ->
                count++
                assertSame(accepted, pinned)
                assertEquals(0, mount(next).childCount)
                assertEquals(500f, from, .02f)
                assertEquals(duration.toFloat(), end, 0f)
            }
            tap("range.submit")
            tap("export.confirm")
            tap("export.confirm")
            assertEquals(1, count)
            assertClosed(accepted)
        }
    }

    @Test fun durationFloorKeepsTheOriginWhenResizingEitherEndpoint() {
        start()
        store().use { source ->
            val minimum = .05f.toDouble()
            val pinned = source.snapshot(72_000.0)
            range(ONE_SHOT, pinned)
            screen.action("range.start", "0")
            screen.action("range.end", "1")
            screen.action("range.duration", "-1")
            assertEquals(0.0, item("range.start").value.toDouble(), 0.0)
            assertEquals(minimum, item("range.end").value.toDouble(), 0.0)

            screen.action("range.start", "0")
            screen.action("range.duration", "-1")
            assertEquals(0.0, item("range.start").value.toDouble(), 0.0)
            assertEquals(minimum, item("range.end").value.toDouble(), 0.0)
            assertTrue(screen.back())
            assertClosed(pinned)
        }
    }

    @Test fun exactCapJustBelowTheFloatMinimumWinsForBothEndpoints() {
        val end = .05f
        val cap = .05
        assertTrue(end.toDouble() > cap)
        for (request in listOf(-1.0, 1.0)) {
            fun resize(editEnd: Boolean) = requireNotNull(
                DurationBounds(72_000.0, 0f, end, editEnd, cap).resizedEndpoint(request))
            assertEquals(Math.nextDown(end).toDouble(), resize(true), 0.0)
            val start = resize(false)
            assertTrue(start > 0.0)
            assertTrue(end.toDouble() - start <= cap)
            assertTrue(end.toDouble() - Math.nextDown(start.toFloat()).toDouble() > cap)
        }
    }

    @Test fun handoffRetiresOnlyCaptureVisualizationAndReturningHomeRegistersOnce() {
        start(recording = true)
        val host = FrameLayout(activity)
        activity.setContentView(host)
        val mailbox = ReflectionHelpers.getField<IdentityFrameMailbox<ReverbService.VisualizationCallback, ReverbService.VisualizationFrame>>(
            service, "visualizationCallbacks")
        fun mountBlob() = blob.mount(host, item("home.capture.one"), 0, 0, 240, 240, false, screen::action)
        mountBlob()
        try {
            val target = host.getChildAt(0)
            assertTrue(item("home.capture.one").checked)
            assertTrue(target.isAttachedToWindow && target.isShown && target.hasWindowFocus())
            assertEquals(android.view.View.VISIBLE, target.windowVisibility)
            val first = requireNotNull(mailbox.currentRegistration()) { "Visible recording has no visualization lease" }
            val connection = activity.connections.single()
            store().use { source ->
                val pinned = source.snapshot(4.0)
                tap("home.range.one")
                assertNotNull(item("range.preparing"))
                assertNull(mailbox.currentRegistration())
                assertSame(connection, activity.connections.single())
                callbacks.snapshotReply(pinned)
                wave()
                assertNull(mailbox.currentRegistration())
                assertSame(connection, activity.connections.single())
                blob.unmount()
                assertTrue(screen.back())
                assertClosed(pinned)
            }
            mountBlob()
            val next = requireNotNull(mailbox.currentRegistration())
            assertNotSame(first, next)
            mountBlob()
            assertSame(next, mailbox.currentRegistration())
            assertEquals(1, mailbox.size())
        } finally { blob.unmount() }
    }

    @Test fun predictiveBackUsesPreAcquisitionGeometryAndOnlyCommitsItsAdmittedDraft() {
        start()
        val host = FrameLayout(activity)
        activity.setContentView(host)
        fun placeBlob(left: Int, outgoing: NativeItem = item("home.capture.one")) {
            blob.mount(host, outgoing, left, 0, left + 240, 240, false, screen::action)
            host.measure(MeasureSpec.makeMeasureSpec(480, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(640, MeasureSpec.EXACTLY))
            host.layout(0, 0, 480, 640)
        }
        try {
            store().use { store ->
                placeBlob(0)
                val atTap = requireNotNull(blob.captureOpeningSource())
                val outgoing = item("home.capture.one")
                tap("home.range.one")
                assertEquals(atTap, screen.rangeOpeningSource)
                placeBlob(80, outgoing)
                assertEquals(atTap.cx + 80f, requireNotNull(blob.captureOpeningSource()).cx, .001f)
                val pinned = store.snapshot(8.0)
                callbacks.snapshotReply(pinned)
                val id = wave()
                blob.unmount()
                val frozen = requireNotNull(screen.rangeOpeningSource)
                assertEquals(atTap, frozen)
                assertFalse(screen.commitRangeBack(id))
                assertSame(frozen, screen.beginRangeBack(id))
                assertSame(frozen, screen.beginRangeBack(id))
                screen.action("range.end", "3")
                assertEquals(8.0, item("range.end").value.toDouble(), 0.0)
                screen.cancelRangeBack(id)
                assertFalse(screen.commitRangeBack(id))
                screen.action("range.end", "3")
                assertEquals("3", item("range.end").value)
                assertSame(frozen, screen.beginRangeBack(id))
                assertTrue(screen.commitRangeBack(id))
                assertClosed(pinned)
                assertNull(screen.rangeOpeningSource)

                placeBlob(40)
                val second = store.snapshot(9.0)
                val freshId = range(ONE_SHOT, second)
                assertNotEquals(id, freshId)
                assertNull(screen.beginRangeBack(id))
                assertNotNull(screen.beginRangeBack(freshId))
                screen.cancelRangeBack(id)
                assertFalse(screen.commitRangeBack(id))
                assertTrue(screen.commitRangeBack(freshId))
                assertClosed(second)
            }
        } finally { blob.unmount() }
    }

    @Test fun nonvisualInvocationClosesOnlyTheFocusedLiveDraftWithoutAConfirmation() {
        start()
        store().use { store ->
            val first = store.snapshot(10.0)
            val id = range(ONE_SHOT, first)
            assertNull(screen.beginRangeBack(id))
            controller.windowFocusChanged(false)
            assertFalse(screen.closeRangeWithoutMotion(id))
            controller.windowFocusChanged(true)
            assertTrue(screen.closeRangeWithoutMotion(id))
            assertClosed(first)
            val config = currentExportConfig(activity, service)
            val cap = exportDurationLimitExactSeconds(config.format, config.codec, config.sampleRate,
                config.channelCount, config.sampleFormat)
            val second = store.snapshot(cap + 100)
            val replacement = range(ONE_SHOT, second)
            assertFalse(screen.closeRangeWithoutMotion(id))
            tap("range.submit")
            assertNotNull(screen.page().sheet)
            assertFalse(screen.closeRangeWithoutMotion(replacement))
            assertEquals(1, second.channelCount)
            tap("draft.cancel")
            assertClosed(second)
        }
    }

    @Test fun longOffsetEditsCannotSubmitACollapsedRangeAndShortSnapshotsKeepTheirExactEnd() {
        start()
        store().use { source ->
            val long = source.snapshot(18001.0)
            range(ONE_SHOT, long)
            screen.action("range.start", "18000.001")
            screen.action("range.end", "18000.002")
            assertFalse(item("range.preview").enabled)
            assertFalse(item("range.submit").enabled)
            tap("range.submit")
            assertEquals(1, long.channelCount)
            screen.action("range.end", "18000.1")
            assertTrue(item("range.submit").enabled)
            assertTrue(screen.back())
            val short = source.snapshot(.0250000001)
            range(ONE_SHOT, short)
            assertEquals(short.durationSeconds, item("range.end").value.toDouble(), 0.0)
            assertTrue(item("range.submit").enabled)
            tap("draft.cancel")
            assertClosed(short)
        }
    }

    @Test
    @Config(shadows = [HomeClearServiceShadow::class, ServiceStateOsShadow::class])
    fun previewFromPinnedPcmIsRevokedOnPauseAndCannotRestartWithoutWindowFocus() {
        start()
        val previousRoot = ServiceStateOsShadow.fixtureRoot
        ServiceStateOsShadow.fixtureRoot = temp.root.toPath().toAbsolutePath().normalize()
        try {
            ShadowAudioTrack.setMinBufferSize(256)
            store().use { source ->
                source.configure(RetentionMode.SIZE, 200000L, 8000, 1, PcmSampleFormat.PCM_16)
                val pcm = ByteArray(64000) { (it % 127).toByte() }
                assertEquals(pcm.size, source.append(pcm, 0, pcm.size))
                source.sealActiveChunk()
                val pinned = ReverbService.TimelineSnapshot(requireNotNull(source.acquireRange(0.0, 4.0)))
                val id = range(ONE_SHOT, pinned)
                tap("range.preview")
                assertEquals(activity.getString(R.string.player_pause), item("range.preview").label)
                controller.pause()
                assertEquals(activity.getString(R.string.player_play), item("range.preview").label)
                controller.windowFocusChanged(false)
                controller.resume()
                tap("range.preview")
                assertEquals(activity.getString(R.string.player_play), item("range.preview").label)
                assertEquals(id, wave())
                assertTrue(screen.back())
                assertClosed(pinned)
            }
        } finally { ServiceStateOsShadow.fixtureRoot = previousRoot }
    }
}
