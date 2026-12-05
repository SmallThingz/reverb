package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeRangeInput
import app.smallthingz.nativecomponents.reverb.NativeLibraryRaster

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.random.Random
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [
    RangeMathLoaderShadow::class, RangeMathRasterShadow::class, InlineRangeLayersShadow::class, RangeMathMediaShadow::class,
], instrumentedPackages = [
    "app.smallthingz.reverb.ReverbAndroidRuntime", "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster",
    "app.smallthingz.reverb.TimelineAudioPreviewController", "app.smallthingz.nativecomponents.reverb.RangeLayers",
])
class RangeMathOptimizationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun withLibraryRange(duration: Int, check: (NativeLibraryRange) -> Unit) {
        val row = RecordingEntity("clip", "clip.wav", "audio/wav", 1, duration.toLong(), 0, "PCM",
            RecordingStorageType.FILE, "library")
        val scope = MainScope()
        try {
            val range = NativeLibraryRange(context, row, row.id, scope, {}, { throw it })
            try { check(range) } finally { range.close() }
        } finally { scope.cancel() }
    }

    @Test
    fun collapsedTrimAtMaximumDuration_keepsPositiveGapForEitherBoundary() = withLibraryRange(Int.MAX_VALUE) { range ->
        for (first in listOf(true, false)) {
            range.restoreTrim(Int.MAX_VALUE, Int.MAX_VALUE)
            assertTrue(range.prepared)
            range.boundary(first, Int.MAX_VALUE)
            assertEquals(Int.MAX_VALUE - 50, range.start)
            assertEquals(Int.MAX_VALUE, range.end)
            assertEquals(if (first) Int.MAX_VALUE - 50 else Int.MAX_VALUE, range.cursor)
            range.leaveTrim()
        }
    }

    @Test
    fun trimExtremeAndMalformedValues_matchWideArithmeticReference() {
        val durations = intArrayOf(Int.MIN_VALUE, -1, 0, 1, 25, 49, 50, 51, 1_000,
            Int.MAX_VALUE - 50, Int.MAX_VALUE - 1, Int.MAX_VALUE)
        val values = intArrayOf(Int.MIN_VALUE, -1, 0, 1, 49, 50, 51, Int.MAX_VALUE - 49, Int.MAX_VALUE)
        for (duration in durations) withLibraryRange(duration) { range ->
            for (start in values) for (end in values) {
                range.restoreTrim(start, end)
                if (duration <= 0) {
                    assertFalse(range.trimming)
                    for (request in values) for (first in listOf(true, false)) {
                        range.boundary(first, request)
                        assertEquals(0, range.start)
                        assertEquals(0, range.end)
                        assertEquals(0, range.cursor)
                    }
                    continue
                }
                assertTrue(range.prepared)
                val total = duration.toLong()
                val gap = minOf(total, 50L)
                // Restored nonpositive end is the sentinel for the decoded recording's end.
                val initialStart = start.toLong().coerceIn(0, total - gap)
                val savedEnd = if (end <= 0) total else end.toLong()
                val initialEnd = minOf(total, maxOf(savedEnd, initialStart + gap))
                assertEquals(initialStart, range.start.toLong())
                assertEquals(initialEnd, range.end.toLong())
                assertEquals(initialStart, range.cursor.toLong())
                for (request in values) for (first in listOf(true, false)) {
                    range.interval(initialStart.toInt(), initialEnd.toInt())
                    range.seek(Int.MAX_VALUE)
                    assertEquals(initialEnd, range.cursor.toLong())
                    range.boundary(first, request)
                    val moved = if (first) request.toLong().coerceIn(0, total - gap)
                        else request.toLong().coerceIn(gap, total)
                    val lower = if (first) moved else minOf(initialStart, moved - gap)
                    val upper = if (first) maxOf(initialEnd, moved + gap) else moved
                    val shape = "$duration/$start/$end/$request/$first"
                    assertEquals(shape, lower, range.start.toLong())
                    assertEquals(shape, upper, range.end.toLong())
                    assertEquals(shape, moved, range.cursor.toLong())
                    assertTrue(shape, range.start >= 0 && range.end <= duration &&
                        range.end.toLong() - range.start >= gap)
                }
                range.leaveTrim()
            }
        }
    }

    private fun progress(view: View, args: Bundle, value: Float): Boolean {
        args.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value)
        return view.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, args)
    }

    @Test
    fun endpointBounds_matchIndependentOracleBitsAcrossFloatExponentAndSubnormalEdges() {
        val bits = linkedSetOf(1, 2, 3, 0x007fffff, 0x00800000, 0x7f7fffff, 0.05f.toRawBits())
        for (exponent in 1..254) for (offset in -2..2) bits += (exponent shl 23) + offset
        val random = Random(26026)
        repeat(10_000) { bits += random.nextInt(1, 0x7f800000) }
        val view = View(context)
        val args = Bundle()
        for (raw in bits) {
            val duration = Float.fromBits(raw)
            // Round a wide subtraction once; the adjacent positive Float has the preceding encoding.
            val gap = minOf(0.05f.toDouble(), duration.toDouble())
            val latest = minOf((duration.toDouble() - gap).toFloat().toRawBits(), raw - 1)
            val input = NativeHomeRangeInput(view, duration.toDouble(),
                R.string.range_start_accessibility, R.string.range_end_accessibility, { true }, {}, { _, _ -> },
                {}, { _, _ -> }, { _, _ -> })
            try {
                assertTrue(progress(view, args, duration))
                assertEquals("latest start $raw", latest, input.start.toFloat().toRawBits())
                assertEquals(raw, input.end.toFloat().toRawBits())
                assertTrue(progress(view, args, 0f))
                assertEquals(0, input.start.toFloat().toRawBits())
                assertTrue(view.performClick())
                assertTrue(progress(view, args, 0f))
                assertEquals("earliest end $raw", gap.toFloat().toRawBits(), input.end.toFloat().toRawBits())
                assertEquals(0, input.start.toFloat().toRawBits())
                assertTrue(progress(view, args, duration))
                assertEquals(raw, input.end.toFloat().toRawBits())
            } finally { input.close() }
        }
        // A terminal Float identifies the exact snapshot end, including exact durations immediately either side of 12.5.
        for (exact in listOf(Math.nextDown(12.5), Math.nextUp(12.5))) {
            val input = NativeHomeRangeInput(view, exact,
                R.string.range_start_accessibility, R.string.range_end_accessibility, { true }, {}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> })
            try {
                assertTrue(view.performClick())
                assertTrue(progress(view, args, 6f))
                assertEquals(6.0, input.end, 0.0)
                assertTrue(progress(view, args, exact.toFloat()))
                assertEquals(exact, input.end, 0.0)
            } finally { input.close() }
        }
        for (duration in floatArrayOf(-0f, 0f, -1f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) {
                NativeHomeRangeContent(context, duration.toDouble(), { _, _ -> error("read") }, { _, _ -> error("commit") })
            }
        }
    }

    @Test
    fun failedInputBeginLeavesBothEndpointsUntouchedAndSubsequentActionsCommitOnce() {
        val view = View(context)
        val args = Bundle()
        val failure = IllegalStateException("input begin failed")
        var begins = 0
        var paints = 0
        val commits = mutableListOf<Pair<Double, Double>>()
        val input = NativeHomeRangeInput(view, 20.0,
            R.string.range_start_accessibility, R.string.range_end_accessibility, { true }, { if (++begins == 1) throw failure },
            { _, _ -> }, {}, { _, _ -> paints++ }, { lower, upper -> commits += lower to upper })
        try {
            input.bind(10.0, 20.0)
            assertSame(failure, assertThrows(IllegalStateException::class.java) { progress(view, args, 10.25f) })
            assertEquals(1, begins)
            assertEquals(1, paints)
            assertTrue(commits.isEmpty())
            assertEquals(10.0, input.start, 0.0)
            assertEquals(20.0, input.end, 0.0)
            for (invalid in floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
                assertFalse(progress(view, args, invalid))
            }
            assertTrue(progress(view, args, 10.25f))
            assertTrue(progress(view, args, 10.5f))
            assertEquals(3, begins)
            assertEquals(3, paints)
            assertEquals(listOf(10.25 to 20.0, 10.5 to 20.0), commits)
        } finally { input.close() }
    }
}

// The host has no Android ELF or decoded media. Leave all range state and input dispatch real.
@Implements(ReverbAndroidRuntime::class, isInAndroidSdk = false)
class RangeMathLoaderShadow {
    companion object {
        @JvmStatic @Implementation fun ensureLoaded() {}
    }
}

@Implements(NativeLibraryRaster::class, isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
class RangeMathRasterShadow {
    var binds = 0
        private set

    // Give independent physical ranges independent, non-sentinel handles.
    private var nextHandle = 256L
    @Implementation fun create(): Long = ++nextHandle
    @Implementation fun release(handle: Long) {}
    @Implementation fun bind(handle: Long, duration: Int, start: Int, end: Int, transport: Long, epoch: Long,
        position: Int, sampledAt: Long, playing: Boolean, lower: Int, upper: Int) { binds++ }
}

@Implements(TimelineAudioPreviewController::class, isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
class RangeMathMediaShadow {
    @Implementation fun prepareRecording(context: Context, recording: RecordingEntity, onPrepared: (Int) -> Unit,
        onError: (Throwable) -> Unit, onSourceCloseFailure: (Throwable) -> Unit) {
        onPrepared(Math.toIntExact(recording.durationMillis))
    }
}
