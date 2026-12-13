package app.smallthingz.reverb

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeExportAudioOwnershipTest {
    @Test
    fun previewTrackBuffer_rejectsPlatformErrorSentinel() {
        for (reported in listOf(-2, -1, 0)) {
            org.junit.Assert.assertThrows(IOException::class.java) {
                resolvePreviewAudioTrackBufferBytes(
                    reportedMinBufferBytes = reported,
                    minimumBufferBytes = 9_600,
                )
            }
        }
    }

    @Test
    fun previewTrackBuffer_keepsLargerHardwareMinimum() {
        assertEquals(12_288, resolvePreviewAudioTrackBufferBytes(12_288, 9_600))
    }

    @Test
    fun previewTrackBuffer_appliesPositiveFloor() {
        assertEquals(9_600, resolvePreviewAudioTrackBufferBytes(4_096, 9_600))
    }

    @Test
    fun cleanupThrowableIsReportedWithoutEscapingCleanup() {
        val expected = IOException("thread start failed")
        var observed: Throwable? = null

        runCleanupReportingThrowable(
            cleanup = { throw expected },
            onFailure = { observed = it },
        )

        assertSame(expected, observed)
    }

    @Test
    fun cleanupReporterFailureCannotEscapeCleanup() {
        runCleanupReportingThrowable(
            cleanup = { throw IOException("thread start failed") },
            onFailure = { throw IllegalStateException("report failed") },
        )
    }

    @Test
    fun shuttleTriesExactOutputPolicyInOrderThroughEveryFailedPrefix() {
        data class Request(val rate: Int, val music: Boolean, val session: Int?)
        for (source in listOf(null, 32_000, 44_100, 48_000, 96_000))
        for (ordinary in listOf(false, true))
        for (session in listOf(null, 0, 9157, Int.MIN_VALUE, Int.MAX_VALUE))
        for (minimum in listOf(-2, 0, 4096)) {
            val expected = buildList {
                if (ordinary && (source == 44_100 || source == 48_000)) {
                    if (session != null) add(Request(source, true, session))
                    add(Request(source, true, null))
                }
                if (minimum > 0) add(Request(96_000, false, null))
                add(Request(48_000, false, null))
            }
            for (rejections in 0..expected.size) {
                val failures = List(rejections) { IOException("rejected $it") }
                val attempts = mutableListOf<Request>()
                val report: (Throwable) -> Unit = { throw AssertionError(it) }
                try {
                    val (selected, rate) = createShuttleWithSampleRateFallback(minimum, report,
                        source, ordinary, session) { hz, music, id, cleanup ->
                        assertSame(report, cleanup)
                        val request = Request(hz, music, id)
                        attempts += request
                        if (attempts.size <= rejections) throw failures[attempts.lastIndex]
                        request
                    }
                    assertEquals(expected[rejections], selected)
                    assertEquals(selected.rate, rate)
                } catch (failure: IOException) {
                    assertEquals(expected.size, rejections)
                    assertSame(failures.last(), failure)
                }
                assertEquals(expected.take(rejections + 1), attempts)
                failures.zipWithNext { earlier, later -> assertSame(earlier, later.suppressed.single()) }
            }
        }
    }

    @Test
    fun shuttleFallsBackWhenPreferredTrackCreationFails() {
        val attempts = mutableListOf<Int>()
        val cleanupFailures = mutableListOf<Throwable>()
        val (created, sampleRate) = createShuttleWithSampleRateFallback(
            4_096, { cleanupFailures += it },
        ) { rate, _, _, _ ->
            attempts += rate
            if (rate == 96_000) throw IOException("96 kHz track rejected")
            "track"
        }

        assertEquals("track", created)
        assertEquals(48_000, sampleRate)
        assertEquals(listOf(96_000, 48_000), attempts)
        assertTrue(cleanupFailures.isEmpty())
    }

    @Test
    fun shuttleFallbackFailureRetainsPreferredFailure() {
        val cleanupFailures = mutableListOf<Throwable>()
        val failure = org.junit.Assert.assertThrows(IOException::class.java) {
            createShuttleWithSampleRateFallback<Unit>(4_096, { cleanupFailures += it }) { rate, _, _, _ ->
                throw IOException("$rate rejected")
            }
        }

        assertEquals("48000 rejected", failure.message)
        assertEquals(1, failure.suppressed.size)
        assertEquals("96000 rejected", failure.suppressed.single().message)
        assertTrue(cleanupFailures.isEmpty())
    }

    @Test
    fun shuttleSourceRateSanitizesInvalidAndExtremeInput() {
        assertEquals(0f, sanitizedShuttleSourceRate(Float.NaN), 0f)
        assertEquals(0f, sanitizedShuttleSourceRate(Float.POSITIVE_INFINITY), 0f)
        assertEquals(4_096f, sanitizedShuttleSourceRate(10_000f), 0f)
        assertEquals(-4_096f, sanitizedShuttleSourceRate(-10_000f), 0f)
        assertEquals(1.25f, sanitizedShuttleSourceRate(1.25f), 0f)
    }

    @Test
    fun successfulPreviewTrackRelease_doesNotReportFailure() {
        var released = false
        var reported = false

        runCleanupReportingThrowable(
            cleanup = { released = true },
            onFailure = { reported = true },
        )

        assertTrue(released)
        assertFalse(reported)
    }
}
