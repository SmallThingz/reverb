package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

@org.robolectric.annotation.Implements(TimelineAudioPreviewController::class, isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
internal class FineSeekProjectionAudioShadow {
    @org.robolectric.annotation.Implementation
    fun startShuttle(snapshot: ReverbService.TimelineSnapshot, atSeconds: Double, rate: Float,
                     fromSeconds: Double, untilSeconds: Double) { projected = atSeconds }
    @org.robolectric.annotation.Implementation
    fun updateShuttle(atSeconds: Double, rate: Float, fromSeconds: Double, untilSeconds: Double) {
        projected = atSeconds
    }
    companion object { var projected = Double.NaN }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class,
    shadows = [HomeClearServiceShadow::class, FineSeekProjectionAudioShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService", "app.smallthingz.reverb.TimelineAudioPreviewController"])
class FineSeekPositionTest : HomeDurationFixture() {
    // Source-seconds for the released 60 Hz frame at horizontal pull .01 and raw Y 2.
    private val slowDelta = .0012269972f

    private fun start(endTarget: Boolean = false): NativeFineSeekGesture {
        select(endTarget)
        val item = screen.page().items.single { it.id == content().id + ".fine-seek" }
        return requireNotNull(requireNotNull(item.fineSeek).begin(.1f))
    }

    private fun openLong() {
        openRange(72_000.0)
        select(true, 71_000.0)
        select(false, 70_000.0)
    }

    private fun step(gesture: NativeFineSeekGesture, delta: Float) = assertTrue(gesture.commit(delta, .04f))

    @Test fun ordinarySlowFramesReachTheProductionRangeUpdateAtSeventyThousandSeconds() {
        openLong()
        for (end in listOf(false, true)) {
            val gesture = start(end)
            val initial = endpoint(end)
            assertTrue(slowDelta * 3 < Math.ulp(initial.toFloat()) / 2)
            repeat(300) {
                assertTrue(gesture.shuttle(.1f, slowDelta))
                step(gesture, slowDelta * 2)
                assertTrue(gesture.shuttle(.1f, 0f))
            }
            val expected = initial + slowDelta.toDouble() * 600
            assertEquals(expected.toFloat(), endpoint(end).toFloat(), 0f)
            assertEquals(expected, FineSeekProjectionAudioShadow.projected, .000001)
            assertTrue(gesture.finish())
        }
    }

    @Test fun reversingTheSameGestureRecoversBothPositiveAndNegativeRoundingRemainders() {
        openLong()
        val gesture = start()
        repeat(300) { step(gesture, slowDelta * 2) }
        assertTrue(endpoint(false) > 70_000)
        repeat(300) { step(gesture, -slowDelta * 2) }
        assertEquals(70_000.0, endpoint(false), 0.0)
        step(gesture, .003f)
        assertEquals(70_000.0, endpoint(false), 0.0)
        step(gesture, .003f)
        assertEquals(Math.nextUp(70_000f).toDouble(), endpoint(false), 0.0)
        step(gesture, -.003f)
        assertEquals(70_000.0, endpoint(false), 0.0)
        assertTrue(gesture.finish())
    }

    @Test
    fun shuttleProjectionIncludesResidualAndPendingWithoutConsumingEither() {
        openRange(72_000.0)
        select(true, 71_000.0)
        select(false, 70_000.0)
        val model = requireNotNull(screen.page().items.single { it.id == content().id + ".fine-seek" }.fineSeek)
        val gesture = requireNotNull(model.begin(.1f))
        try {
            assertTrue(gesture.commit(.002f, .04f))
            assertEquals(70_000.0, endpoint(false), 0.0)
            val expected = 70_000.0 + .002f.toDouble() + .001f.toDouble()
            repeat(4) {
                assertTrue(gesture.shuttle(.1f, .001f))
                assertEquals(expected, FineSeekProjectionAudioShadow.projected, 0.0)
            }
            assertTrue(gesture.commit(.002f, .04f))
            assertEquals(Math.nextUp(70_000f).toDouble(), endpoint(false), 0.0)
            assertTrue(gesture.shuttle(.1f, 0f))
            assertEquals(70_000.0 + .002f.toDouble() * 2, FineSeekProjectionAudioShadow.projected, 0.0)
            assertTrue(gesture.finish())
        } finally { gesture.cancel() }
    }

    @Test fun cancelAndFreshGestureDiscardResidualAndUndrainedMotion() {
        openLong()
        val old = start()
        step(old, .003f)
        assertTrue(old.shuttle(.1f, .003f))
        old.cancel()
        assertFalse(old.finish())
        val fresh = start()
        step(fresh, .003f)
        assertEquals(70_000.0, endpoint(false), 0.0)
        assertTrue(fresh.finish())
    }

    @Test fun retiredGestureCannotResetTheNewerOwnersResidual() {
        openLong()
        val old = start()
        assertTrue(old.shuttle(.1f, .003f))
        select(true)
        val fresh = start()
        step(fresh, .003f)
        old.cancel()
        assertFalse(old.finish())
        step(fresh, .003f)
        assertEquals(Math.nextUp(70_000f).toDouble(), endpoint(false), 0.0)
    }

    @Test fun targetDirectEditAndBoundsChangesRebaseRatherThanReusePreviousMotion() {
        openLong()
        step(start(), .003f)
        val end = start(true)
        step(end, .003f)
        assertEquals(71_000.0, endpoint(true), 0.0)
        select(true, 70_500.0)
        assertFalse(end.commit(.003f, .04f))
        step(start(true), .003f)
        assertEquals(70_500.0, endpoint(true), 0.0)
        assertTrue(screen.back())
        openRange(73_000.0)
        select(true, 70_000.0)
        step(start(true), .003f)
        assertEquals(70_000.0, endpoint(true), 0.0)
    }

    @Test fun rangeBoundsDiscardOverscrollBeforeSmallInwardMotionAndKeepCornerPushing() {
        openLong()
        select(true, 72_000.0)
        val end = start(true)
        repeat(20) { step(end, 100f) }
        step(end, -.002f)
        assertEquals(72_000.0, endpoint(true), 0.0)
        step(end, -.002f)
        assertEquals(Math.nextDown(72_000f).toDouble(), endpoint(true), 0.0)
        select(false, 0.0)
        select(true, .05f.toDouble())
        val first = start()
        repeat(20) { step(first, -100f) }
        step(first, .01f)
        assertEquals(.01f, endpoint(false).toFloat(), 0f)
        assertEquals(.06f, endpoint(true).toFloat(), .000001f)
        val limit = 72_000f - .05f
        step(first, Float.MAX_VALUE)
        assertEquals(limit, endpoint(false).toFloat(), 0f)
        assertTrue(endpoint(false) < endpoint(true))
        step(first, -.02f)
        assertTrue(endpoint(false) < limit)
    }

    @Test fun shortTimelinesKeepPrecisionAndExistingMinimumGap() {
        openRange(30.0)
        select(false, 25.0)
        select(true, 29.0)
        val gesture = start()
        val delta = .0000005112488f
        repeat(300) { step(gesture, 2 * delta) }
        assertTrue(gesture.finish())
        assertEquals((25.0 + delta.toDouble() * 600).toFloat(), endpoint(false).toFloat(), 0f)
        assertEquals(29.0, endpoint(true), 0.0)
        assertTrue(screen.back())
        openRange(.02)
        for (end in listOf(false, true)) {
            val tiny = start(end)
            step(tiny, 100f)
            step(tiny, -100f)
            assertTrue(tiny.finish())
            assertEquals(0.0, endpoint(false), 0.0)
            assertEquals(.02, endpoint(true), 0.0)
        }
    }

    private class LibraryPrecision : InlineLibraryPlaybackEnvironment() {
        fun pauseAndResume() {
            controller.pause()
            controller.resume().windowFocusChanged(true)
        }

        fun begin(range: NativeLibraryRange) = requireNotNull(
            library.page().items.single { it.id == range.id + ".fine-seek" }.fineSeek
        ).begin(1f).let { requireNotNull(it) }
    }

    private fun libraryPrecision(block: LibraryPrecision.() -> Unit) {
        val fixture = LibraryPrecision()
        val cleanup = PreviewFixtureCleanup()
        try {
            fixture.startLibraryEnvironment()
            fixture.block()
        } catch (primary: Throwable) {
            cleanup.record(primary)
        } finally {
            cleanup.attempt { fixture.stopLibraryEnvironment() }
        }
        cleanup.throwIfFailed()
    }

    @org.robolectric.annotation.Config(application = ReverbApplication::class,
        shadows = [PlaybackSessionOsShadow::class, RangeMathLoaderShadow::class, RangeMathRasterShadow::class,
            InlineRangeLayersShadow::class, InlineRecordingPreviewShadow::class, InlineTrimWriterShadow::class],
        instrumentedPackages = ["app.smallthingz.reverb.ReverbAndroidRuntime", "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster",
            "app.smallthingz.nativecomponents.reverb.RangeLayers", "app.smallthingz.reverb.RecordingTrimKt"])
    @Test fun ordinarySharedFramesAccumulateSubMillisecondLibraryPlaybackAndTrimMotion() = libraryPrecision {
        withPlayer { _, range, _, _ ->
            // Released 30s timeline, 0.01 horizontal pull, zero vertical pull, 60Hz.
            val delta = 0.000012837145f
            for (target in 0..2) {
                if (target == 1) {
                    range.trim()
                    InlineRecordingPreviewShadow.preparations.last().ready(30_000)
                    range.interval(10_000, 20_000)
                }
                if (target != 0) range.boundary(target == 1, if (target == 1) 10_000 else 20_000)
                val gesture = begin(range)
                val initial = range.cursor
                val audio = InlineRecordingPreviewShadow.shuttles.last()
                repeat(600) { i ->
                    val pending = if (i % 2 == 0) delta else 0f
                    if (pending == 0f) assertTrue(gesture.commit(2 * delta, .04f))
                    assertTrue(gesture.shuttle(1f, pending))
                }
                val expected = initial + delta.toDouble() * 600 * 1000
                assertEquals(expected.roundToInt(), range.cursor)
                if (target == 1) assertEquals(range.cursor, range.start)
                if (target == 2) assertEquals(range.cursor, range.end)
                assertEquals(expected / 1000, audio.updates.last().first, 1e-7)
                assertTrue(gesture.finish())
            }
        }
    }

    @org.robolectric.annotation.Config(application = ReverbApplication::class,
        shadows = [PlaybackSessionOsShadow::class, RangeMathLoaderShadow::class, RangeMathRasterShadow::class,
            InlineRangeLayersShadow::class, InlineRecordingPreviewShadow::class, InlineTrimWriterShadow::class],
        instrumentedPackages = ["app.smallthingz.reverb.ReverbAndroidRuntime", "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster",
            "app.smallthingz.nativecomponents.reverb.RangeLayers", "app.smallthingz.reverb.RecordingTrimKt"])
    @Test fun inlineRoundingReversalBoundsAndProductionPauseRevokeResidual() = libraryPrecision {
        withPlayer { _, range, _, _ ->
            var gesture = begin(range)
            val initial = range.cursor
            fun step(delta: Float) = assertTrue(gesture.commit(delta, .04f))
            step(.0004f)
            assertEquals(initial, range.cursor)
            step(.0004f)
            assertEquals(initial + 1, range.cursor)
            step(-.0004f)
            assertEquals(initial, range.cursor)
            pauseAndResume()
            assertFalse(gesture.commit(.0004f, .04f))
            gesture = begin(range)
            val fresh = range.cursor
            step(.0004f)
            assertEquals(fresh, range.cursor)
            repeat(10) { step(10f) }
            repeat(3) { step(-.0002f) }
            assertEquals(1999, range.cursor)
            repeat(10) { step(-10f) }
            repeat(3) { step(.0002f) }
            assertEquals(1, range.cursor)
            gesture.cancel()
            range.trim()
            InlineRecordingPreviewShadow.preparations.last().ready(2000)
            for (start in listOf(true, false)) {
                range.interval(0, 2000)
                range.boundary(start, if (start) 0 else 2000)
                gesture = begin(range)
                step(10f)
                val bound = if (start) 1950 else 2000
                assertEquals(bound, range.cursor)
                repeat(3) { step(-.0002f) }
                assertEquals(bound - 1, if (start) range.start else range.end)
                assertTrue(range.end - range.start >= 50)
                gesture.cancel()
            }
        }
    }
}
