package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.Cold
import app.smallthingz.reverb.CaptureWriter.Cold.*
import app.smallthingz.reverb.CaptureWriter.Recovery.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ColdRetirementTest {
    @Test fun dispositionRetainsV3ProofAndRejectsUnownedClaims() {
        fun trace(hidden: Boolean, deferred: Boolean, expected: Int, vararg plan: Pair<Cold, Int>) {
            var i = 0
            val result = CaptureWriter.cold((if (hidden) HIDDEN else NUMERIC).ordinal, deferred, 3, IntArray(64)) { code, _ ->
                val (command, reply) = plan[i++]
                assertEquals(command, Cold.entries[code.toInt()])
                reply.toLong()
            }
            assertEquals(plan.size, i)
            assertEquals(expected, result)
        }
        val owned = arrayOf(MATCH to 1, SAME_OBJECT to 1, BIND to 1)
        val unpinned = arrayOf(PINNED to 0, UNBLOCK to 1)
        trace(false, false, 3, MATCH to 0, AMBIGUOUS to 1)
        trace(false, false, 3, MATCH to 1, SAME_OBJECT to 0, AMBIGUOUS to 1)
        trace(false, false, 3, *owned, PINNED to 1, KEEP to 1)
        trace(false, true, 3, *owned, *unpinned, KEEP to 1)
        for (proof in 0..1) {
            trace(false, false, 4, *owned, *unpinned, CLAIM to 1, VERIFY to proof,
                (if (proof == 1) UNLINK else PRESERVE) to 1, STAGE to 1)
        }
        trace(true, false, 0, MATCH to 0)
        trace(true, true, 0, MATCH to 1, PINNED to 1, SAME_OBJECT to 0)
        trace(true, true, 1, MATCH to 1, *unpinned, SAME_OBJECT to 1, KEEP to 1)
        trace(true, false, 0, MATCH to 1, *unpinned, VERIFY to 0)
        trace(true, false, -1, MATCH to 1, *unpinned, VERIFY to 1, REPLAY to 0)
        trace(true, false, 1, MATCH to 1, *unpinned, VERIFY to 1, REPLAY to 1)
    }

    @Test fun unsignedBatchRechecksPinsAndPathsAndStopsOnEveryThrownEffect() {
        val failure = IOException("injected recovery fault")
        val events = mutableListOf<Pair<Cold, Long>>()
        fun run(fault: Int): Int {
            var cursor = 0
            val queued = IntArray(64).apply { this[0] = -1; this[1] = Int.MIN_VALUE }
            return CaptureWriter.cold(FINISH.ordinal, false, 2, queued) { code, arg ->
                val step = Cold.entries[code.toInt()]
                events += step to arg
                if (events.size == fault) throw failure
                when (step) {
                    NEXT -> if (cursor < 66) cursor++.toLong() else -1L
                    ABSENT -> if (arg == 0L) 0 else 1
                    RECHECK -> if (arg == 0x80000000L || arg == 8L) 0 else 1
                    else -> 1
                }
            }
        }
        assertEquals(0, run(-1))
        val all = events.toList()
        assertEquals(listOf(CHUNKS, RECHECK, REMOVE, RECHECK, MARKERS, RELEASE), all.take(6).map { it.first })
        assertEquals(listOf(0xffffffffL) + (1L..65L).filterNot { it == 8L },
            all.filter { it.first == RELEASE }.map { it.second })
        assertEquals(listOf(CHUNKS, MARKERS, CHUNKS, MARKERS, CHUNKS, MARKERS),
            all.map { it.first }.filter { it == CHUNKS || it == MARKERS })
        for (at in all.indices) {
            events.clear()
            assertSame(failure, runCatching { run(at + 1) }.exceptionOrNull())
            assertEquals(all.take(at + 1), events)
        }
    }

    @Test fun numericFullBatchNeverReleasesBeforeMarkerSync() {
        val queued = IntArray(64) { it }
        val seen = mutableListOf<Pair<Cold, Long>>()
        assertEquals(0, CaptureWriter.cold(NUMERIC.ordinal, false, 63, queued) { code, arg ->
            val step = Cold.entries[code.toInt()]
            seen += step to arg
            if (step == STAGE) queued[arg.toInt()] = -1
            if (step == PINNED) 0 else 1
        })
        assertTrue(STAGE to 63L in seen)
        assertEquals(RELEASE to 0xffffffffL, seen.last())
        assertEquals(64, seen.count { it.first == REMOVE })
        assertTrue(seen.indexOfFirst { it.first == MARKERS } < seen.indexOfFirst { it.first == RELEASE })
        for (count in listOf(-1, 64)) {
            assertEquals(-1, CaptureWriter.cold(NUMERIC.ordinal, false, count, queued) { _, _ -> error("bad count") })
        }
    }

    @Test fun actualAbsentBatchKeepsMarkersUntilChunkSyncAndRetriesWithoutResurrection() {
        val parent = File("build/tmp/cold-retirement").apply { mkdirs() }
        val root = Files.createTempDirectory(parent.toPath(), "claim-").toFile()
        try {
            val retired = File(root, "retired").apply { mkdir() }
            val chunks = File(root, "chunks").apply { mkdir() }
            repeat(65) { File(retired, it.toString()).writeText("v1|$it|17|8000|1|PCM_16") }
            val failure = IOException("chunk barrier")
            PersistentAudioChunkStore(root, directorySync = { if (it == chunks) throw failure }).use { store ->
                assertSame(failure, runCatching { store.hasData() }.exceptionOrNull())
                assertEquals(65, retired.list()!!.size)
            }
            val events = mutableListOf<Pair<String, Int>>()
            PersistentAudioChunkStore(root, directorySync = {
                if (it == chunks || it == retired) events += it.name to retired.list()!!.size
            }).use { store ->
                assertFalse(store.hasData())
                assertEquals(listOf("chunks" to 65, "retired" to 1, "chunks" to 1, "retired" to 0), events.take(4))
                assertTrue(retired.list()!!.isEmpty())
            }
        } finally { root.deleteRecursively() }
    }
}
