package app.smallthingz.reverb

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class SaveCatalogHandoffTest {
    @Test fun explicitAndStartupRecoveryKeepFailedJobsVisibleThroughRetirement() {
        val flags = listOf(false, true)
        for (phase in SavePhase.entries) for (retired in flags) for (startup in flags) {
            val row = PendingSave("id", "name", 0, 1, phase, publishedRecordingId = "output",
                publishedRecordingIdentity = "rev", terminallyRetired = retired, startupDiscovered = startup)
            val terminal = retired && phase != SavePhase.FAILED
            assertEquals(!terminal, durableSaveNeedsProgressNotification(row))
            assertEquals(phase == SavePhase.FAILED, row.presentation and SavePolicy.ALERT != 0)
            assertEquals(terminal, row.matchesPublishedRecording(mapOf("output" to "rev")))
            for (loaded in flags) for (failure in flags) for (user in flags) {
                val ready = DurableSaveJobs.Readiness(loaded, if (failure) "unavailable" else null)
                val eligible = phase == SavePhase.FAILED || phase == SavePhase.QUEUED && startup
                assertEquals(!loaded || failure || user && eligible,
                    retryDurableSavesForLibraryRefresh(ready, listOf(row), user))
                assertEquals(!loaded || failure, retryDurableSavesForLibraryRefresh(ready, emptyList(), user))
            }
        }
    }

    @Test fun progressRemainsIndeterminateOrBelowOneHundredUntilRetirement() {
        val row = PendingSave("id", "name", 1, 2, SavePhase.SAVING)
        val rng = Random(343)
        assertNull(renderedSaveNotification(row).percent)
        for (i in -1..100) {
            val p = i / 100f
            for (value in listOf(Math.nextDown(p), p, Math.nextUp(p), Float.NaN, Float.fromBits(rng.nextInt()))) {
                val expected = if (value.isFinite()) (value.coerceIn(0f, .99f) * 100).toInt() else null
                assertEquals(expected, renderedSaveNotification(row.copy(progress = value)).percent)
            }
        }
    }

    @Test fun conflatedReordersAndStaleRevisionsMatchAnUnindexedCatalogScan() {
        val rng = Random(901)
        val revisions = listOf(null, " ", "rev", "old")
        val visible = mapOf("output" to "rev")
        fun row() = PendingSave(rng.nextInt(8).toString(), "job", 1, 2, SavePhase.entries.random(rng),
            publishedRecordingId = if (rng.nextBoolean()) "output" else null,
            publishedRecordingIdentity = revisions.random(rng), terminallyRetired = rng.nextBoolean())
        fun terminal(r: PendingSave) = r.terminallyRetired && r.phase != SavePhase.FAILED
        fun observed(r: PendingSave) = terminal(r) && r.publishedRecordingId == "output" && r.publishedRecordingIdentity == "rev"
        repeat(4096) {
            val old = List(rng.nextInt(12)) { row() }
            val now = (old.filter { rng.nextBoolean() } + List(rng.nextInt(6)) { row() }).shuffled(rng)
            val added = now.any { n -> terminal(n) && n.publishedRecordingId != null &&
                !n.publishedRecordingIdentity.isNullOrBlank() && !observed(n) && old.none {
                    it.id == n.id && terminal(it) && it.publishedRecordingId == n.publishedRecordingId &&
                        it.publishedRecordingIdentity == n.publishedRecordingIdentity } }
            val removed = old.any { o -> now.none { it.id == o.id } && !observed(o) }
            assertEquals(added || removed, durableSaveCompletionNeedsCatalogRefresh(old, now, visible))
        }
    }
}
