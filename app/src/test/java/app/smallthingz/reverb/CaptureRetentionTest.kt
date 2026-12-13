package app.smallthingz.reverb

import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// The pre-batching scalar helper is now used only as an independent caller oracle.
internal fun oneShotRetainedChunkBytes(
    retentionValue: Long,
    retainedBeforeChunk: Long,
    chunkPayloadBytes: Long,
    frameBytes: Int,
): Long = CaptureWriter.trim(CaptureWriter.SIZE, retentionValue, retainedBeforeChunk, 0.0,
    chunkPayloadBytes, 0, frameBytes)

class CaptureRetentionTest {
    @Test fun loopingPlanMatchesOriginalAdmissionAndDropAtMixedRateBoundaries() {
        val random = Random(38183)
        repeat(2000) { index ->
            val rate = listOf(8000, 11025, 44100, 48000).random(random)
            val width = 1 shl random.nextInt(4)
            val frames = if (index % 19 == 0) 0L else random.nextLong(1, 131073)
            val payload = frames * width
            val used = payload + random.nextLong(1, 50000)
            val limit = random.nextLong(1, 12)
            val seconds = limit + random.nextInt(-2, 5) / rate.toDouble() + frames.toDouble() / rate
            for (mode in RetentionMode.entries) {
                val timed = mode == RetentionMode.TIME
                val bound = if (timed) limit else random.nextLong(1, used + 2000)
                val drop = if (timed) {
                    payload - oneShotRetainedChunkBytesForTime(
                        bound, (seconds - frames.toDouble() / rate).coerceAtLeast(0.0), frames, rate, width,
                    )
                } else loopingDropChunkBytesForSize((used - bound).coerceAtLeast(0L), payload, width)
                val exceeded = if (!timed) used > bound else if (payload == 0L) seconds > bound else drop > 0
                for (active in listOf(true, false)) for (exact in listOf(true, false)) {
                    val expected = when {
                        !exceeded -> 0L
                        active -> CaptureWriter.ACTIVE_BOUNDARY
                        drop <= 0L -> 0L
                        !exact || drop == payload -> CaptureWriter.RETIRE
                        else -> drop
                    }
                    assertEquals(expected, CaptureWriter.loopCut(
                        mode.storageCode.toInt(), bound, used, seconds, frames, rate, width, active, exact,
                    ))
                }
            }
        }
    }

    @Test fun batchedCutoffMatchesOriginalScalarWalkAcrossMixedBoundaries() {
        val random = Random(87122)
        val tile = LongArray(198)
        for (count in listOf(1, 47, 48, 49, 96, 97, 1025)) {
            repeat(40) {
                val rates = IntArray(count) { listOf(8000, 11025, 16000, 44100, 48000).random(random) }
                val frames = IntArray(count) { random.nextInt(1, 65537) }
                val widths = IntArray(count) { 1 shl random.nextInt(4) }
                for (mode in RetentionMode.entries) {
                    val timed = mode == RetentionMode.TIME
                    val limit = if (timed) random.nextLong(1, count * 4L + 2)
                        else random.nextLong(1, count * 127000L + 2)
                    var bytes = 0L
                    var seconds = 0.0
                    var expected = -1
                    var partial = 0L
                    for (i in frames.indices) {
                        val payload = frames[i].toLong() * widths[i]
                        val keep = if (timed) {
                            oneShotRetainedChunkBytesForTime(limit, seconds, frames[i].toLong(), rates[i], widths[i])
                        } else oneShotRetainedChunkBytes(limit, bytes, payload, widths[i])
                        if (keep != payload) {
                            expected = count - i - if (keep == 0L) 0 else 1
                            partial = keep
                            break
                        }
                        bytes += payload
                        seconds += frames[i].toDouble() / rates[i]
                    }

                    tile.fill(0)
                    var actual = -1
                    for (base in frames.indices step 48) {
                        repeat(minOf(48, count - base)) { row ->
                            val i = base + row
                            val p = 6 + 4 * row
                            tile[p] = frames[i].toLong() * widths[i]
                            tile[p + 1] = frames[i].toLong()
                            tile[p + 2] = rates[i].toLong()
                            tile[p + 3] = widths[i].toLong()
                        }
                        actual = CaptureWriter.oneShotSuffix(tile, count - base, mode.storageCode.toInt(), limit, false)
                        if (actual != -1) break
                    }
                    assertEquals(expected, actual)
                    assertEquals(partial, tile[2])
                }
            }
        }
    }

    @Test fun malformedCatalogIsNotAnInstructionToRetireEverything() {
        val tile = LongArray(198)
        assertEquals(-2, CaptureWriter.oneShotSuffix(tile, 1, CaptureWriter.SIZE, 64, false))
        assertEquals(-2, CaptureWriter.oneShotSuffix(tile, 2, CaptureWriter.SIZE, 64, true))
        assertEquals(-2, CaptureWriter.oneShotSuffix(LongArray(9), 1, CaptureWriter.SIZE, 64, false))
    }

    @Test fun pinnedMixedRatePrefixSurvivesCatalogTilesIdWrapAndRestart() {
        for (deferred in listOf(false, true)) {
            withTestDirectory("build/tmp/retention-prefix", "store-") { root ->
                val parts = List(110) { row ->
                    ByteArray(if (row % 2 == 0) 162 else 324) { (row * 19 + it).toByte() }
                }
                // These 81/8000 s rows expose a real one-frame distinction in
                // the old clocks. The linear prefix sums to 0.9922500000000023;
                // its 61.99999999998181 frames fall just outside the tolerance.
                // Deferred cleanup uses compensated aggregate minus newest.
                val boundaryFrames = if (deferred) 62 else 61
                val kept = parts.take(98) + listOf(parts[98].copyOf(boundaryFrames * 2))
                val expected = kept.sumOf { it.size.toLong() }
                fun chunk(row: Int) = File(root, "chunks/${(row - 64).toUInt()}")
                fun open() = PersistentAudioChunkStore(root, overwriteOldest = false, directorySync = {})
                open().use { store ->
                    store.configure(RetentionMode.SIZE, 1_048_576L, 8_000, 1)
                    store.javaClass.getDeclaredField("nextChunkId").apply {
                        isAccessible = true
                        setInt(store, -64)
                    }
                    parts.forEachIndexed { row, part ->
                        val rate = if (row % 2 == 0) 8_000 else 16_000
                        store.configure(RetentionMode.SIZE, 1_048_576L, rate, 1)
                        assertEquals(part.size, store.appendCapturedAt(part, 0, part.size, 1000L * row))
                        store.sealActiveChunk()
                    }
                    requireNotNull(store.acquireRange(0.0, Double.MAX_VALUE)).use {
                        store.configure(RetentionMode.TIME, 1L, 8_000, 1, deferRetentionCleanup = deferred)
                        if (deferred) {
                            repeat(parts.size - kept.size) {
                                assertTrue(store.performRetentionMaintenanceStep().progressed)
                            }
                            assertTrue(store.performRetentionMaintenanceStep().blockedOnLease)
                        } else {
                            assertEquals(parts.size, store.peekSnapshot()!!.chunkCount)
                        }
                        val boundary = chunk(98).readBytes()
                        assertArrayEquals(parts[98], boundary.copyOfRange(128, boundary.size))
                    }
                    var passes = 0
                    while (store.retentionMaintenanceNeeded()) {
                        assertTrue(passes++ < parts.size)
                        assertTrue(store.performRetentionMaintenanceStep().progressed)
                    }
                    assertEquals(expected, store.countFilledBytes())
                }
                open().use { reopened ->
                    reopened.configure(RetentionMode.SIZE, 1_048_576L, 8_000, 1)
                    assertEquals(kept.size, reopened.peekSnapshot()!!.chunkCount)
                    assertEquals(expected, reopened.countFilledBytes())
                    kept.forEachIndexed { row, bytes ->
                        val stored = chunk(row).readBytes()
                        assertArrayEquals(bytes, stored.copyOfRange(128, stored.size))
                    }
                }
            }
        }
    }
}

internal fun loopingDropChunkBytesForSize(
    excessBytes: Long,
    chunkPayloadBytes: Long,
    frameBytes: Int,
): Long = CaptureWriter.trim(CaptureWriter.LOOPING, excessBytes, 0L, 0.0, chunkPayloadBytes, 0, frameBytes)
