package app.smallthingz.reverb

import java.io.IOException
import java.io.InterruptedIOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShuttleConfigurationCleanupTest {
    private class TrackOwner(
        val rate: Int,
        val configurationFailure: Exception? = null,
        val releaseFailure: Throwable? = null,
    ) {
        var releases = 0

        fun configured(onReleaseFailure: (Throwable) -> Unit): TrackOwner =
            configureRangePreviewTrackOrRelease(
                owner = this,
                release = { owner ->
                    owner.releases++
                    owner.releaseFailure?.let { throw it }
                },
                onReleaseFailure = onReleaseFailure,
            ) { owner ->
                owner.configurationFailure?.let { throw it }
            }
    }

    @Test
    fun preferredCleanupIsReportedBeforeSuccessfulFallbackOwnsTrack() {
        val primary = IOException("96 kHz configuration rejected")
        val cleanup = IOException("preferred track release failed")
        val preferred = TrackOwner(96_000, primary, cleanup)
        val fallback = TrackOwner(48_000)
        val events = mutableListOf<String>()
        val reports = mutableListOf<Throwable>()

        val (owner, rate) = createShuttleWithSampleRateFallback(
            preferredMinBufferBytes = 4_096,
            onConfigurationReleaseFailure = {
                events += "cleanup"
                reports += it
            },
        ) { sampleRate, _, _, reportCleanup ->
            events += "create-$sampleRate"
            (if (sampleRate == 96_000) preferred else fallback).configured(reportCleanup)
        }

        assertSame(fallback, owner)
        assertEquals(48_000, rate)
        assertEquals(listOf("create-96000", "cleanup", "create-48000"), events)
        assertEquals(listOf(cleanup), reports)
        assertEquals(listOf(cleanup), primary.suppressed.toList())
        assertEquals(1, preferred.releases)
        assertEquals(0, fallback.releases)
    }

    @Test
    fun bothRejectedAttemptsReportTheirOwnCleanupOnceBeforeTerminalFailure() {
        val firstPrimary = IOException("96 kHz configuration rejected")
        val lastPrimary = IOException("48 kHz configuration rejected")
        val firstCleanup = AssertionError("preferred release failed")
        val lastCleanup = IOException("fallback release failed")
        val preferred = TrackOwner(96_000, firstPrimary, firstCleanup)
        val fallback = TrackOwner(48_000, lastPrimary, lastCleanup)
        val reports = mutableListOf<Throwable>()

        val observed = assertThrows(IOException::class.java) {
            createShuttleWithSampleRateFallback(
                preferredMinBufferBytes = 4_096,
                onConfigurationReleaseFailure = { reports += it },
            ) { rate, _, _, reportCleanup ->
                (if (rate == 96_000) preferred else fallback).configured(reportCleanup)
            }
        }

        assertSame(lastPrimary, observed)
        assertEquals(listOf(firstCleanup, lastCleanup), reports)
        assertEquals(listOf(firstCleanup), firstPrimary.suppressed.toList())
        assertEquals(listOf(lastCleanup, firstPrimary), lastPrimary.suppressed.toList())
        assertEquals(1, preferred.releases)
        assertEquals(1, fallback.releases)
    }

    @Test
    fun cancelledTerminalSetupStillReportsOnlyItsActualCleanup() {
        for (cleanup in listOf(null, IOException("cancelled owner release failed"))) {
            val cancellation = InterruptedIOException("setup cancelled before audio starts")
            val owner = TrackOwner(48_000, cancellation, cleanup)
            val reports = mutableListOf<Throwable>()
            val attemptedRates = mutableListOf<Int>()

            val observed = assertThrows(InterruptedIOException::class.java) {
                createShuttleWithSampleRateFallback(
                    preferredMinBufferBytes = 0,
                    onConfigurationReleaseFailure = { reports += it },
                ) { rate, _, _, reportCleanup ->
                    attemptedRates += rate
                    owner.configured(reportCleanup)
                }
            }

            assertSame(cancellation, observed)
            assertEquals(listOf(48_000), attemptedRates)
            assertEquals(listOfNotNull(cleanup), reports)
            assertEquals(listOfNotNull(cleanup), cancellation.suppressed.toList())
            assertEquals(1, owner.releases)
        }
    }

    @Test
    fun configurationSuppressionWithoutReleaseFailureDoesNotBecomeCleanupFeedback() {
        val primary = IOException("96 kHz configuration rejected")
        primary.addSuppressed(IOException("unrelated configuration detail"))
        val preferred = TrackOwner(96_000, primary)
        val fallback = TrackOwner(48_000)
        val reports = mutableListOf<Throwable>()

        val (owner, _) = createShuttleWithSampleRateFallback(
            preferredMinBufferBytes = 4_096,
            onConfigurationReleaseFailure = { reports += it },
        ) { rate, _, _, reportCleanup ->
            (if (rate == 96_000) preferred else fallback).configured(reportCleanup)
        }

        assertSame(fallback, owner)
        assertTrue(reports.isEmpty())
        assertEquals(1, preferred.releases)
        assertEquals(0, fallback.releases)
    }

    @Test
    fun cleanupReporterFailureDoesNotReplacePrimaryOrPreventFallback() {
        val primary = IOException("96 kHz configuration rejected")
        val cleanup = IOException("preferred track release failed")
        val preferred = TrackOwner(96_000, primary, cleanup)
        val fallback = TrackOwner(48_000)
        val reports = mutableListOf<Throwable>()

        val (owner, _) = createShuttleWithSampleRateFallback(
            preferredMinBufferBytes = 4_096,
            onConfigurationReleaseFailure = {
                reports += it
                throw IllegalStateException("cleanup reporter failed")
            },
        ) { rate, _, _, reportCleanup ->
            (if (rate == 96_000) preferred else fallback).configured(reportCleanup)
        }

        assertSame(fallback, owner)
        assertEquals(listOf(cleanup), reports)
        assertEquals(listOf(cleanup), primary.suppressed.toList())
        assertEquals(1, preferred.releases)
        assertEquals(0, fallback.releases)
    }

    @Test
    fun fatalFailureShortCircuitsTheLadderWithoutChainingEarlierRecoverableFailures() {
        val first = IOException("shared session unavailable")
        val fatal = AssertionError("nonrecoverable factory failure")
        val attempted = mutableListOf<Pair<Int, Int?>>()
        val observed = assertThrows(AssertionError::class.java) {
            createShuttleWithSampleRateFallback<Unit>(4096, {}, 44100, ordinary = true, playbackSession = 7) { rate, _, session, _ ->
                attempted += rate to session
                if (session != null) throw first
                throw fatal
            }
        }
        assertSame(fatal, observed)
        assertTrue(fatal.suppressed.isEmpty())
        assertEquals(listOf(44100 to 7, 44100 to null), attempted)
    }

    @Test
    fun repeatedExactThrowableSkipsSelfSuppressionAndPreservesAllFallbackAttempts() {
        for (acceptLast in listOf(false, true)) {
            val repeated = IOException("same throwable returned by several platform attempts")
            val attempted = mutableListOf<Triple<Int, Boolean, Int?>>()
            fun run(): Pair<String, Int> = createShuttleWithSampleRateFallback(
                preferredMinBufferBytes = 4096,
                onConfigurationReleaseFailure = {},
                sourceRate = 44100,
                ordinary = true,
                playbackSession = 7,
            ) { rate, music, session, _ ->
                attempted += Triple(rate, music, session)
                if (acceptLast && rate == 48000) "fallback" else throw repeated
            }
            if (acceptLast) assertEquals("fallback" to 48000, run())
            else assertSame(repeated, assertThrows(IOException::class.java) { run() })
            assertTrue(repeated.suppressed.isEmpty())
            assertEquals(listOf(Triple(44100, true, 7), Triple(44100, true, null),
                Triple(96000, false, null), Triple(48000, false, null)), attempted)
        }
    }

    @Test
    fun nestedFactoryHasItsOwnOrderedAttemptAndCanReturnNullAsAnOwnerValue() {
        val attempted = mutableListOf<Int>()
        val (outer, rate) = createShuttleWithSampleRateFallback<String?>(4096, {}) { sample, _, _, _ ->
            attempted += sample
            if (sample == 96000) {
                val (nested, nestedRate) = createShuttleWithSampleRateFallback<String?>(0, {}) { inner, _, _, _ ->
                    attempted += inner
                    null
                }
                assertEquals(null, nested)
                assertEquals(48000, nestedRate)
                throw IOException("outer attempt rejected after nested callback")
            }
            "outer"
        }
        assertEquals("outer", outer)
        assertEquals(48000, rate)
        assertEquals(listOf(96000, 48000, 48000), attempted)
    }
}
