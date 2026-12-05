package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import app.smallthingz.nativecomponents.reverb.RangeLayers

import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

class InlinePlaybackVisibilityLifetimeTest : InlineLibraryPlaybackFixture() {
    private fun progressQueued(): Boolean {
        val service = checkNotNull(ReflectionHelpers.getField<RecordingPlaybackService?>(RecordingPlayback, "service"))
        val handler = ReflectionHelpers.getField<Handler>(service, "main")
        val progress = ReflectionHelpers.getField<Runnable>(service, "progress")
        return handler.hasCallbacks(progress)
    }

    private fun advancePastTwoTicks() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(550))
    }

    private fun dispatchButton(suffix: String) {
        frame()
        val item = checkNotNull(activity.nativeScreenPage()).items.single { it.id.endsWith(".$suffix") }
        assertTrue(item.id, item.enabled)
        assertTrue(item.id, activity.dispatchNativeAction(item.id, ""))
        frame()
    }

    private fun restartActivity() {
        controller.restart().start().resume()
        ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer").setStarted(false)
        ReflectionHelpers.getField<NativeWindowInsetsFrame>(activity, "insetHost").setMaterialTheme(null)
        controller.windowFocusChanged(true)
        idle()
        frame()
    }

    private fun checkRetired(range: NativeLibraryRange) {
        assertNull(detail)
        assertNull(range.view.parent)
        val probe = FrameLayout(activity)
        RangeViewSlots.mount(probe, range.id, 0, 0, 100, 32)
        assertEquals(0, probe.childCount)
    }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun pausedActivityReleasesPositionSamplingAndResumeUsesTheAdvancingService() =
        withPlayer { row, original, media, _ ->
            assertTrue(progressQueued())
            val generation = live.generation
            val beforePause = live.positionMillis
            controller.pause()
            try {
                idle()
                assertFalse(RecordingPlayback.positionObserved())
                assertFalse(progressQueued())
                val held = live
                advancePastTwoTicks()
                assertSame(held, live)
                assertTrue(media.isReallyPlaying && media.currentPositionRaw > held.positionMillis)
            } finally { controller.resume() }
            idle()
            assertSame(original, detail)
            assertTrue(progressQueued())
            assertTrue(live.playing && live.matches(row))
            assertEquals(generation, live.generation)
            assertTrue(live.positionMillis > beforePause)
            assertEquals(live.positionMillis, original.cursor)
            noStart()
        }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun stoppedActivityRetiresMountedViewAndReopensAtTheSameServicePosition() =
        withPlayer { row, original, media, _ ->
            val generation = live.generation
            val beforeStop = live.positionMillis
            controller.pause().stop()
            try {
                idle()
                checkRetired(original)
                assertNull(activity.nativeScreenPage())
                assertFalse(RecordingPlayback.positionObserved())
                assertFalse(progressQueued())
                val held = live
                advancePastTwoTicks()
                assertSame(held, live)
                assertTrue(media.isReallyPlaying && media.currentPositionRaw > held.positionMillis)
            } finally { restartActivity() }
            val reopened = checkNotNull(detail)
            assertNotSame(original.view, reopened.view)
            mount(reopened)
            idle()
            assertTrue(progressQueued())
            assertTrue(live.playing && live.matches(row))
            assertEquals(generation, live.generation)
            assertTrue(live.positionMillis > beforeStop)
            assertEquals(live.positionMillis, reopened.cursor)
            noStart()
        }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun physicalDetachRetiresSamplingUntilTheSamePlayerIsMountedAgain() =
        withPlayer { row, original, media, _ ->
            assertTrue(original.view.isAttachedToWindow && progressQueued())
            (original.view.parent as ViewGroup).removeView(original.view)
            idle()
            assertSame(original, detail)
            assertFalse(original.view.isAttachedToWindow)
            assertFalse(RecordingPlayback.positionObserved())
            assertFalse(progressQueued())
            val held = live
            advancePastTwoTicks()
            assertSame(held, live)
            assertTrue(media.isReallyPlaying && media.currentPositionRaw > held.positionMillis)
            mount(original)
            idle()
            assertTrue(progressQueued())
            assertTrue(live.matches(row) && live.playing)
            assertEquals(held.generation, live.generation)
            assertTrue(live.positionMillis > held.positionMillis)
            assertEquals(live.positionMillis, original.cursor)
            noStart()
        }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun servicePauseWhileStoppedSurvivesRestartWithoutReopeningOrRestartingAudio() =
        withPlayer { row, original, media, _ ->
            val generation = live.generation
            controller.pause().stop()
            try {
                idle()
                checkRetired(original)
                assertFalse(progressQueued())
                advancePastTwoTicks()
                RecordingPlayback.pause(row)
                assertTrue(live.positionMillis > 0)
                assertEquals(media.currentPositionRaw, live.positionMillis)
            } finally { restartActivity() }
            assertNull(detail)
            assertTrue(live.matches(row) && live.prepared)
            assertFalse(media.isReallyPlaying || live.playing || live.wantsPlayback)
            assertEquals(generation, live.generation)
            assertEquals(media.currentPositionRaw, live.positionMillis)
            assertFalse(progressQueued())
            noStart()
        }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun anotherVisibleObserverAdvancesTheServiceWithoutRebindingThePausedWindow() =
        withPlayer(10_000) { row, original, media, _ ->
            val raster = Shadow.extract<InlineRangeLayersShadow>(RangeLayers.INSTANCE)
            val handle = ReflectionHelpers.getField<Long>(original.view, "handle")
            assertTrue(handle > 0L)
            val frames = mutableListOf<Pair<InlineRangeLayersShadow.DisplayBind, RecordingPlaybackState>>()
            var wireOwner: Long? = null
            var identity: Any? = null
            fun checkBindingsSince(mark: Int, cleared: Boolean) {
                assertTrue("No physical Library bind", frames.size > mark)
                assertSame(original, detail)
                assertEquals(handle, ReflectionHelpers.getField<Long>(original.view, "handle"))
                for ((bind, atCall) in frames.subList(mark, frames.size)) {
                    assertEquals(handle, bind.handle)
                    assertTrue("Presented while inactive", bind.active)
                    assertEquals(original.duration, bind.duration)
                    assertEquals(0, bind.start)
                    assertEquals(original.duration, bind.end)
                    if (cleared) {
                        assertFalse(atCall.matches(row))
                        assertEquals(0L, bind.owner)
                        assertEquals(0L, bind.epoch)
                        assertEquals(0, bind.position)
                        assertEquals(0L, bind.sampledAt)
                        assertFalse(bind.playing)
                        assertEquals(0, bind.lower)
                        assertEquals(0, bind.upper)
                    } else {
                        assertTrue(atCall.matches(row) && atCall.prepared)
                        val anchor = checkNotNull(atCall.playbackAnchor)
                        assertTrue(bind.owner > 0)
                        if (wireOwner == null) {
                            wireOwner = bind.owner
                            identity = anchor.transportIdentity
                        }
                        assertEquals(identity, anchor.transportIdentity)
                        assertEquals(checkNotNull(wireOwner), bind.owner)
                        assertEquals(anchor.epoch, bind.epoch)
                        assertEquals(anchor.positionMillis, bind.position)
                        assertEquals(anchor.sampledAtElapsedRealtimeMillis, bind.sampledAt)
                        assertEquals(anchor.playing, bind.playing)
                        assertEquals(anchor.startMillis, bind.lower)
                        assertEquals(anchor.endMillis, bind.upper)
                    }
                }
                assertEquals(live, frames.last().second)
            }
            val previousProbe = raster.observeBind
            val visibleOwner = Any()
            RecordingPlayback.observePosition(visibleOwner, true)
            try {
                raster.observeBind = {
                    assertEquals(android.os.SystemClock.elapsedRealtime(), it.now)
                    frames += it to live
                }
                advancePastTwoTicks()
                checkBindingsSince(0, cleared = false)
                assertTrue(raster.binds > 0)
                val resumeMark = frames.size
                controller.pause()
                val beforeResume = try {
                    idle()
                    val pausedBinds = raster.binds
                    val position = live.positionMillis
                    assertTrue(progressQueued())
                    advancePastTwoTicks()
                    assertTrue(live.playing && live.positionMillis > position)
                    assertEquals(pausedBinds, raster.binds)
                    // Same service identity, DIFFERENT epoch: replay of the pre-pause
                    // anchor must not pass merely because its timing happened to match.
                    val priorEpoch = checkNotNull(live.playbackAnchor).epoch
                    RecordingPlayback.seek(row, 4000, resume = true)
                    assertEquals(4000, media.pendingSeek)
                    media.invokeSeekCompleteListener()
                    idle()
                    assertTrue(live.playing && checkNotNull(live.playbackAnchor).epoch > priorEpoch)
                    assertEquals(pausedBinds, raster.binds)
                    pausedBinds
                } finally { controller.resume() }
                idle()
                assertTrue(raster.binds > beforeResume)
                checkBindingsSince(resumeMark, cleared = false)
                assertSame(original, detail)
                assertTrue(live.matches(row) && media.isReallyPlaying)
                assertEquals(live.positionMillis, original.cursor)
                (original.view.parent as ViewGroup).removeView(original.view)
                idle()
                val remountMark = frames.size
                val detachedBinds = raster.binds
                val detachedAt = live.positionMillis
                advancePastTwoTicks()
                assertTrue(live.playing && live.positionMillis > detachedAt)
                assertEquals(detachedBinds, raster.binds)
                mount(original)
                idle()
                assertTrue(raster.binds > detachedBinds)
                checkBindingsSince(remountMark, cleared = false)
                assertEquals(live.positionMillis, original.cursor)

                // No transport is bound to this recording after a stop, even if the
                // service publishes a final sample. Neither stale owner nor epoch may
                // survive reattachment. Stop the real fixture service while detached.
                (original.view.parent as ViewGroup).removeView(original.view)
                idle()
                val beforeStop = raster.binds
                val clearMark = frames.size
                RecordingPlayback.stop(row)
                idle()
                assertFalse(live.matches(row))
                assertEquals(beforeStop, raster.binds)
                mount(original)
                idle()
                checkBindingsSince(clearMark, cleared = true)
                noStart()
            } finally {
                raster.observeBind = previousProbe
                RecordingPlayback.observePosition(visibleOwner, false)
            }
        }

    private fun checkTextDetail(action: String) = withPlayer { row, original, media, _ ->
        assertTrue(progressQueued())
        dispatchButton(action)
        idle()
        checkRetired(original)
        assertFalse(RecordingPlayback.positionObserved())
        assertFalse(progressQueued())
        val held = live
        advancePastTwoTicks()
        assertSame(held, live)
        assertTrue(live.matches(row) && live.playing && media.isReallyPlaying)
        assertTrue(media.currentPositionRaw > held.positionMillis)
        noStart()
    }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun renameRetiresRangeAndStopsSamplingWhilePlaybackContinues() = checkTextDetail("rename")

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun infoRetiresRangeAndStopsSamplingWhilePlaybackContinues() = checkTextDetail("info")

    @Test fun pauseRetiresTrimPreviewAndRejectsItsLateCallbacksAfterResume() {
        val original = open(a)
        expectStart(a)
        dispatchButton("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        dispatchButton("play")
        val prior = InlineRecordingPreviewShadow.previews.single()
        assertTrue(original.previewPlaying)
        controller.pause()
        try {
            idle()
            assertFalse(original.previewPlaying)
        } finally { controller.resume() }
        idle()
        val frozen = original.cursor
        prior.progress(PreviewPlaybackSample(1.5, android.os.SystemClock.elapsedRealtime(), 1.75))
        prior.finished()
        assertSame(original, detail)
        assertEquals(frozen, original.cursor)
        assertTrue(original.trimming)
        assertFalse(original.previewPlaying)
        assertEquals(1, InlineRecordingPreviewShadow.previews.size)
        noStart()
    }
}
