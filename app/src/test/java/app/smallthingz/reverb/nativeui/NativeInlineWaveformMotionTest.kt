package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeLibraryWaveformMotion
import app.smallthingz.nativecomponents.reverb.NativeWaveformClock
import app.smallthingz.nativecomponents.reverb.WaveformDurationScale
import android.view.Choreographer
import app.smallthingz.reverb.NativeWaveformFrame
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class NativeInlineWaveformMotionTest {
    private fun recordingMotion(clock: NativeWaveformClock, scale: WaveformDurationScale,
                                record: (NativeWaveformFrame) -> Unit) =
        NativeLibraryWaveformMotion(clock, scale) { morph, coarse, detail, phase ->
            record(NativeWaveformFrame(morph, coarse, detail, phase))
        }

    @Test fun unchangedFramesAreSkippedAcrossWaveformRevisionsAndTrueVisualChangesPublish() {
        val clock = ManualFrames()
        val published = mutableListOf<NativeWaveformFrame>()
        var scale = 0f
        val motion = recordingMotion(clock, { scale }) { published += it }
        try {
            motion.bind(.5f, .25f, loading = false, morphStarted = false)
            repeat(12) { motion.bind(.5f, .25f, loading = false, morphStarted = false) }
            assertEquals(1, published.size)

            motion.bind(1f, 1f, loading = false, morphStarted = false)
            assertEquals(2, published.size)
            assertEquals(1f, published.last().visibleCoarseFraction, 0f)
            assertEquals(1f, published.last().visibleDetailFraction, 0f)

            motion.bind(1f, 1f, loading = false, morphStarted = true)
            assertEquals(3, published.size)
            assertEquals(1f, published.last().morphProgress, 0f)
            assertEquals(0, clock.pendingCount)

            scale = 1f
            motion.bind(1f, 1f, loading = true, morphStarted = true)

            assertEquals(1, clock.pendingCount)
            clock.frame(1_000_000_000L)

            assertEquals(3, published.size)
            clock.frame(1_100_000_000L)

            assertEquals(4, published.size)
            assertEquals(.1f, published.last().wobblePhaseSeconds, .000001f)
        } finally {
            motion.close()
        }
    }

    @Test fun zeroScalePublishesNewAvailabilityAndMorphWithoutRequestingFrames() {
        val clock = ManualFrames()
        var latest: NativeWaveformFrame? = null
        val motion = recordingMotion(clock, { 0f }) { latest = it }
        try {
            motion.bind(.5f, .25f, loading = true, morphStarted = true)

            assertEquals(.5f, latest!!.visibleCoarseFraction, 0f)
            assertEquals(.25f, latest!!.visibleDetailFraction, 0f)
            assertEquals(1f, latest!!.morphProgress, 0f)
            assertEquals(0f, latest!!.wobblePhaseSeconds, 0f)
            assertEquals(0, clock.pendingCount)
            motion.bind(1f, 1f, loading = false, morphStarted = true)

            assertEquals(1f, latest!!.visibleCoarseFraction, 0f)
            assertEquals(1f, latest!!.visibleDetailFraction, 0f)
            assertEquals(0, clock.pendingCount)
        } finally { motion.close() }
    }

    @Test fun runningLoopSnapsAtZeroAndResumesWithoutCountingTheStoppedInterval() {
        val clock = ManualFrames()
        var scale = 1f
        var latest: NativeWaveformFrame? = null
        val motion = recordingMotion(clock, { scale }) { latest = it }
        try {
            motion.bind(1f, 1f, true, true)
            clock.frame(10_000_000_000L)
            clock.frame(10_100_000_000L)
            val phase = latest!!.wobblePhaseSeconds
            assertEquals(.1f, phase, .000001f)
            assertTrue(latest!!.morphProgress < 1f)
            scale = 0f
            clock.frame(10_200_000_000L)
            assertEquals(phase, latest!!.wobblePhaseSeconds, 0f)
            assertEquals(1f, latest!!.morphProgress, 0f)
            assertEquals(1f, latest!!.visibleCoarseFraction, 0f)
            assertEquals(1f, latest!!.visibleDetailFraction, 0f)
            assertEquals(0, clock.pendingCount)
            scale = 2f
            motion.bind(1f, 1f, true, true)
            clock.frame(100_000_000_000L)
            assertEquals(phase, latest!!.wobblePhaseSeconds, 0f)
            clock.frame(100_200_000_000L)
            assertEquals(phase + .1f, latest!!.wobblePhaseSeconds, .000001f)
        } finally { motion.close() }
    }

    @Test fun sameTargetBindAtZeroCancelsTheAlreadyQueuedFrame() {
        val clock = ManualFrames()
        var scale = 1f
        var latest: NativeWaveformFrame? = null
        val motion = recordingMotion(clock, { scale }) { latest = it }
        try {
            motion.bind(1f, 1f, true, true)
            assertEquals(1, clock.pendingCount)
            scale = 0f
            motion.bind(1f, 1f, true, true)
            assertEquals(1f, latest!!.morphProgress, 0f)
            assertEquals(0, clock.pendingCount)
        } finally { motion.close() }
    }

    @Test fun phaseIntegratesEachPositiveScaleAndSettlingDrains() {
        val clock = ManualFrames()
        var scale = 2f
        var latest: NativeWaveformFrame? = null
        val motion = recordingMotion(clock, { scale }) { latest = it }
        try {
            motion.bind(0f, 0f, true, false)
            clock.frame(0L)
            clock.frame(200_000_000L)
            assertEquals(.1f, latest!!.wobblePhaseSeconds, .000001f)
            scale = .5f
            clock.frame(300_000_000L)
            assertEquals(.3f, latest!!.wobblePhaseSeconds, .000001f)
            motion.bind(0f, 0f, false, false)
            repeat(14) { clock.frame(400_000_000L + it * 10_000_000L) }
            assertEquals(0, clock.pendingCount)
            val phase = latest!!.wobblePhaseSeconds
            motion.bind(0f, 0f, true, false)
            clock.frame(100_000_000_000L)
            assertEquals(phase, latest!!.wobblePhaseSeconds, 0f)
            motion.close()
            assertEquals(0, clock.pendingCount)
        } finally { motion.close() }
    }

    @Test fun detachedLoadingMotionWaitsWithoutIntegratingHiddenTimeAndKeepsLatestTargets() {
        val clock = ManualFrames()
        val published = mutableListOf<NativeWaveformFrame>()
        var reads = 0
        var scale = 1f
        val motion = recordingMotion(clock, { reads++; scale }) { published += it }
        try {
            motion.bind(.5f, .25f, loading = true, morphStarted = true)

            assertEquals(1, clock.pendingCount)
            clock.frame(1_000_000_000L)
            clock.frame(1_100_000_000L)
            val visible = published.last()
            val visibleCount = published.size
            assertEquals(.1f, visible.wobblePhaseSeconds, .000001f)
            assertTrue(visible.morphProgress > 0f && visible.morphProgress < 1f)

            val beforeHide = reads
            motion.setPresentationActive(false)
            scale = 0f
            assertEquals(0, clock.pendingCount)
            motion.bind(.75f, .5f, loading = true, morphStarted = true)
            motion.bind(1f, 1f, loading = true, morphStarted = true)
            clock.frame(20_000_000_000L)
            assertEquals(0, clock.pendingCount)
            assertEquals(visibleCount, published.size)

            assertEquals(beforeHide, reads)
            scale = 2f
            motion.setPresentationActive(true)
            assertEquals(beforeHide + 1, reads)
            motion.setPresentationActive(true)
            assertEquals(beforeHide + 1, reads)

            assertEquals(1, clock.pendingCount)
            clock.frame(30_000_000_000L)
            assertEquals(visibleCount, published.size)
            assertEquals(visible, published.last())
            assertEquals(beforeHide + 2, reads)
            scale = .5f
            clock.frame(30_100_000_000L)
            assertEquals(beforeHide + 3, reads)
            assertEquals(.3f, published.last().wobblePhaseSeconds, .000001f)
            assertTrue(published.last().morphProgress > visible.morphProgress)
            assertTrue(published.last().morphProgress < 1f)
            clock.frame(31_000_000_000L)
            assertEquals(1f, published.last().visibleCoarseFraction, 0f)
            assertEquals(1f, published.last().visibleDetailFraction, 0f)
            assertEquals(1f, published.last().morphProgress, 0f)
            motion.close()
            assertEquals(0, clock.pendingCount)
        } finally { motion.close() }
    }

    @Test fun aCapturedFrameFromBeforeDeactivationCannotSampleAfterReactivation() {
        val clock = ManualFrames()
        val published = mutableListOf<NativeWaveformFrame>()
        val motion = recordingMotion(clock, { 1f }) { published += it }
        try {
            motion.bind(1f, 1f, loading = true, morphStarted = true)

            clock.frame(1_000_000_000L)
            val stale = clock.captureFrame(1_100_000_000L)
            motion.setPresentationActive(false)
            motion.setPresentationActive(true)

            assertEquals(1, clock.pendingCount)
            val beforeStale = published.toList()
            stale()
            assertEquals(beforeStale, published)
            assertEquals(1, clock.pendingCount)
            clock.frame(30_000_000_000L)
            assertEquals(beforeStale, published)
        } finally { motion.close() }
    }

    @Test fun consumedPostAndRetiredLeaseCannotDriveTheReadyRangeSink() {
        app.smallthingz.reverb.ReverbAndroidRuntime.ensureLoaded()
        val raster = app.smallthingz.nativecomponents.reverb.NativeLibraryRaster.INSTANCE
        val layers = app.smallthingz.nativecomponents.reverb.RangeLayers.INSTANCE
        val clock = ManualFrames()
        val handle = raster.create()
        val deliveries = mutableListOf<NativeWaveformFrame>()
        var reads = 0
        fun lease() = recordingMotion(clock, { reads++; 1f }) { frame ->
            layers.motion(handle, frame.morphProgress, frame.visibleCoarseFraction,
                frame.visibleDetailFraction, frame.wobblePhaseSeconds)
            deliveries += frame
        }
        fun pixels(): ByteArray = try {
            val bytes = checkNotNull(layers.body(handle, 192, 48, 1f, -1, 0xff44aaff.toInt()))
            ByteArray(bytes.remaining()).also { bytes.get(it) }
        } finally { layers.releaseBody(handle) }
        fun assertRejected(replay: () -> Unit) {
            val before = pixels()
            val history = deliveries.toList()
            val readsBefore = reads
            assertEquals(1, clock.pendingCount)
            replay()
            assertEquals(readsBefore, reads)
            assertEquals(history, deliveries)
            assertEquals(1, clock.pendingCount)
            assertArrayEquals(before, pixels())
        }
        val old = lease()
        try {
            val samples = FloatArray(32) { if (it % 2 == 0) .125f else .875f }
            layers.progress(handle, samples, 32, samples, 32)
            old.bind(1f, 1f, true, true)
            val first = clock.captureFrame(1_000_000_000L)
            first() // consumed: a distinct next post is now pending
            assertRejected(first)
            val beforeAdvance = deliveries.size
            clock.frame(1_100_000_000L)
            assertEquals(beforeAdvance + 1, deliveries.size)
            assertEquals(.1f, deliveries.last().wobblePhaseSeconds, 0f)
            val retired = clock.captureFrame(9_000_000_000L)
            old.close()
            val fresh = lease()
            try {
                fresh.bind(.5f, .25f, true, true)
                clock.frame(2_000_000_000L)
                assertRejected(retired) // same live raster; new motion owner and new pending post
                val history = deliveries.size
                val before = pixels()
                clock.frame(2_215_000_000L)
                assertEquals(history + 1, deliveries.size)
                val f = deliveries.last()
                val easing = android.view.animation.PathInterpolator(.4f, 0f, .2f, 1f)
                assertEquals(.5f * easing.getInterpolation(.5f), f.visibleCoarseFraction, 0f)
                assertEquals(.215f, f.wobblePhaseSeconds, 0f)
                assertFalse(before.contentEquals(pixels()))
                assertEquals(1, clock.pendingCount)
            } finally { fresh.close() }
        } finally { old.close(); raster.release(handle) }
        assertEquals(0, clock.pendingCount)
    }

    internal class ManualFrames : NativeWaveformClock {
        private val requests = linkedSetOf<Choreographer.FrameCallback>()
        val pendingCount get() = requests.size
        override fun post(frame: Choreographer.FrameCallback) { check(requests.add(frame)) }
        override fun remove(frame: Choreographer.FrameCallback) { requests.remove(frame) }
        fun captureFrame(time: Long): () -> Unit {
            val ready = requests.toList()
            requests.clear()
            return { ready.forEach { it.doFrame(time) } }
        }
        fun frame(time: Long) = captureFrame(time)()
    }
}
