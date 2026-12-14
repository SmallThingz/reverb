package app.smallthingz.reverb

import kotlin.math.pow

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.util.Random
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentAudioChunkStoreDurabilityTest {
    @Test
    fun loopingAppendGrantFollowsLiveResizeAndExactChunkEdges() = withStoreRoot { root ->
        val pcm = pcmBytes(1066)
        PersistentAudioChunkStore(root).use { store ->
            fun append(offset: Int, bytes: Int, chunks: Int) {
                assertEquals(bytes, store.append(pcm, offset, bytes))
                assertEquals(chunks, requireNotNull(store.peekSnapshot()).chunkCount)
            }
            configure(store, 65536)
            append(0, 32, 1)
            configure(store, 256) // 16-byte cap: seal the existing oversized chunk first.
            append(32, 6, 2)
            append(38, 10, 2) // Exact edge seals now, not on the next append.
            configureTime(store, 1) // 1000-byte cap; no new chunk for an inner write.
            append(48, 18, 3)
            append(66, 996, 4) // Cross the new edge by 14 bytes.
            configure(store, 32768)
            append(1062, 4, 4)
            assertArrayEquals(pcm, readAll(store))
        }
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 32768)
            assertArrayEquals(pcm, readAll(store))
        }
    }

    @Test
    fun failedIndexPublicationKeepsPreviousSlotAndRetryCreatesFreshStaging() = withStoreRoot { root ->
        val target = File(root, BUFFER_INDEX_A_FILE_NAME)
        val previous = pcmBytes(64)
        val interrupted = pcmBytes(128)
        val retry = pcmBytes(256)
        publishAudioIndex(target, write = { it.write(previous) })
        val temp = File(root, target.name + ".tmp")
        assertThrows(AtomicMoveNotSupportedException::class.java) {
            publishAudioIndex(target, { it.write(interrupted) }) { source, destination ->
                assertEquals(target, destination)
                assertEquals(temp, source)
                assertArrayEquals(interrupted, source.readBytes())
                throw AtomicMoveNotSupportedException(source.path, destination.path, "injected")
            }
        }
        assertArrayEquals(previous, target.readBytes())
        // Observe the abandoned regular file across retry: reopening it for overwrite would
        // change what this reader sees even if the published index happened to look correct.
        temp.inputStream().use { abandoned ->
            publishAudioIndex(target, write = { it.write(retry) })
            assertArrayEquals(interrupted, abandoned.readBytes())
        }
        assertArrayEquals(retry, target.readBytes())
        assertFalse(temp.exists())
    }

    @Test
    fun restartIgnoresUnpublishedIndexAndRecoversExactPcm() = withStoreRoot { root ->
        val first = pcmBytes(512)
        val second = pcmBytes(128)
        val writer = PersistentAudioChunkStore(root)
        configure(writer, 65_536L)
        assertEquals(first.size, writer.append(first, 0, first.size))
        writer.sealActiveChunk()
        assertEquals(second.size, writer.append(second, 0, second.size))
        writer.checkpoint()
        val generation = latestIndex(root).first
        val target = File(root, if (generation % 2 == 0L) BUFFER_INDEX_B_FILE_NAME else BUFFER_INDEX_A_FILE_NAME)
        val previous = target.readBytes()
        val temp = File(root, target.name + ".tmp")
        // A process can stop mid-write, before the synced candidate is renamed.
        temp.outputStream().use { it.write(previous, 0, 12) }
        simulateProcessDeath(writer)
        assertArrayEquals(previous, target.readBytes())
        PersistentAudioChunkStore(root).use { recovered ->
            configure(recovered, 65_536L)
            assertArrayEquals(first + second, readAll(recovered))
            assertFalse(temp.exists())
            recovered.checkpoint()
        }
        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 65_536L)
            assertArrayEquals(first + second, readAll(reopened))
        }
    }

    @Test
    fun denseCheckpointMatchesLegacyLittleEndianBytesAcrossBlocks() = withStoreRoot { root ->
        val count = 1_400
        val expected = ByteBuffer.allocate(24 + count * 48 + 4).order(ByteOrder.LITTLE_ENDIAN)
        val payload = ByteArray(32)
        PersistentAudioChunkStore(root).use { store ->
            store.configure(RetentionMode.SIZE, 4L * 1024 * 1024, 8_000, 1)
            expected.putInt(0x52564958).putInt(2).putLong(0).putInt(count).putInt(count)
            repeat(count) { id ->
                val timestamp = 100_000L + id * 1_000L
                for (i in payload.indices) payload[i] = (id * 47 + i * 29).toByte()
                assertEquals(payload.size, store.appendCapturedAt(payload, 0, payload.size, timestamp))
                store.sealActiveChunk()
                val crc = CRC32().apply { update(payload) }
                expected.putInt(id).putInt(2).putLong(timestamp).putLong(32).putLong(16)
                    .putInt(8_000).putInt(1).putInt(2).putInt(crc.value.toInt())
            }
            val generation = latestIndex(root).first
            expected.putLong(8, generation)
            val crc = CRC32().apply { update(expected.array(), 0, expected.position()) }
            expected.putInt(crc.value.toInt())
            val slot = if (generation % 2 == 0L) BUFFER_INDEX_A_FILE_NAME else BUFFER_INDEX_B_FILE_NAME
            assertArrayEquals(expected.array(), File(root, slot).readBytes())
        }

        // A missing row exactly at the second read block must still count
        // as an interior gap. Falling back to a directory scan would hide it.
        val missing = 1364
        Files.delete(File(root, "chunks/$missing").toPath())
        val incidents = mutableListOf<String>()
        PersistentAudioChunkStore(root, null, true, onUnexpectedRecovery = incidents::add).use { reopened ->
            reopened.configure(RetentionMode.SIZE, 4L * 1024 * 1024, 8_000, 1)
            val pcm = ByteArray((count - 1) * 32) { offset ->
                val row = offset / 32
                val id = if (row < missing) row else row + 1
                (id * 47 + (offset % 32) * 29).toByte()
            }
            assertArrayEquals(pcm, readAll(reopened))
            assertEquals(listOf("Missing indexed audio chunks between recovered chunks: 1"), incidents)
        }
    }

    @Test
    fun retirementTombstoneWirePreservesLegacyNamesAndNumericCodes() {
        fun format(version: String, code: String) =
            CapturePolicy.readRetirementMarker("$version|0|17|48000|2|$code")?.get(4)
        assertEquals(2L, format("v1", "PCM_16"))
        assertEquals(2L, format("v2", "2"))
        assertEquals(2L, format("v2", "٢"))
        assertEquals(null, format("v2", "PCM_16"))
        assertEquals(null, format("v3", "2")) // v3 needs checksum and binding.
        assertEquals(null, format("v4", "2"))
    }
    @Test
    fun retirementTombstoneV3PreservesReleasedCrcAndNonCanonicalIdentityEnvelope() {
        val identity = java.util.Base64.getUrlEncoder().encodeToString(
            "stat:1:2:3:4:0".toByteArray(Charsets.UTF_8),
        )
        val body = "v3|4294967295|-8|48000|2|3|64|8|-2147483648|17|$identity"
        val checksum = CRC32().apply { update(body.toByteArray(Charsets.UTF_8)) }.value
        val payload = "$body|$checksum"
        val encoded = requireNotNull(CapturePolicy.retirementMarkerBytes(
            4_294_967_295L, -8, 48_000, 2, 3, 64, 8, Int.MIN_VALUE, 17, identity,
        ))
        assertArrayEquals(payload.toByteArray(Charsets.UTF_8), encoded)
        val fields = requireNotNull(CapturePolicy.readRetirementMarker(payload))
        assertArrayEquals(longArrayOf(4_294_967_295L, -8, 48_000, 2, 3, 64, 8, Int.MIN_VALUE.toLong(), 17),
            fields.copyOf(9))
        assertEquals(identity, payload.substring((fields[9] ushr 32).toInt(), fields[9].toInt()))
        assertEquals(null, CapturePolicy.readRetirementMarker(payload.replace("|64|", "|63|")))
        assertEquals(null, CapturePolicy.retirementMarkerBytes(
            0L, 0L, 48_000, 2, 1, 0L, 0L, 0, 1L, "x".repeat(256),
        ))
    }

    @Test

    fun finalizedAudio_survivesCloseAndReopenByteForByte() = withStoreRoot { root ->
        val expected = pcmBytes(24_000)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 512 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 512 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun nonRegularChunkIndex_failsClosedWithoutRewritingAudio() = withStoreRoot { root ->
        val expected = pcmBytes(24_000)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 512 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }
        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        val before = chunk.readBytes()
        val firstIndex = File(root, BUFFER_INDEX_A_FILE_NAME)
        val secondIndex = File(root, BUFFER_INDEX_B_FILE_NAME)
        firstIndex.deleteRecursively()
        secondIndex.deleteRecursively()
        assertTrue(firstIndex.mkdir())

        val reopened = PersistentAudioChunkStore(root)
        try {
            assertThrows(IOException::class.java) { configure(reopened, 512 * 1024L) }
        } finally {
            runCatching { reopened.close() }
        }
        assertArrayEquals(before, chunk.readBytes())
    }

    @Test
    fun brokenIndexes_recoverFromChunkFilesWithoutLosingAudio() = withStoreRoot { root ->
        val expected = pcmBytes(90_000)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 512 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }
        File(root, BUFFER_INDEX_A_FILE_NAME).writeBytes(byteArrayOf(1, 2, 3))
        File(root, BUFFER_INDEX_B_FILE_NAME).writeBytes(byteArrayOf(4, 5, 6))

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 512 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun loopingEviction_syncsPartialReplacementBeforeRetiringOldAudio() = withStoreRoot { root ->
        val capacity = 8_192L
        val initial = pcmBytes(capacity.toInt())
        val replacement = pcmBytes(256)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, capacity)
            assertEquals(initial.size, store.append(initial, 0, initial.size))
            assertEquals(replacement.size, store.append(replacement, 0, replacement.size))

            val durableField = PersistentAudioChunkStore::class.java.getDeclaredField("activeDurablePayloadBytes")
            durableField.isAccessible = true
            assertEquals(replacement.size.toLong(), durableField.getLong(store))
            assertTrue(store.countFilledBytes() <= capacity)
            assertTrue((initial + replacement).endsWithBytes(readAll(store)))
        }
    }

    @Test
    fun periodicPayloadSync_isIdempotentAndMakesNewActiveBytesDurable() = withStoreRoot { root ->
        val first = pcmBytes(16_000)
        val second = pcmBytes(8_000)
        val crashed = PersistentAudioChunkStore(root)
        configure(crashed, 512 * 1024L)
        assertEquals(first.size, crashed.append(first, 0, first.size))
        assertEquals(first.size.toLong(), crashed.syncActivePayloadToDisk())
        assertEquals(0L, crashed.syncActivePayloadToDisk())

        assertEquals(second.size, crashed.append(second, 0, second.size))
        assertEquals((first.size + second.size).toLong(), crashed.syncActivePayloadToDisk())
        simulateAbruptProcessDeathWithoutSync(crashed)

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 512 * 1024L)
            assertArrayEquals(first + second, readAll(reopened))
        }
    }

    @Test
    fun restartBeforeGapIndexPublication_recoversSealedSpansAndContinuesIds() = withStoreRoot { root ->
        val pcm = listOf(pcmBytes(320), pcmBytes(480), pcmBytes(640))
        val timestamps = listOf(1_000L, 1_350L, 2_100L)
        var forcedSlots = 0
        val crashed = PersistentAudioChunkStore(root, mutableSlotSync = { descriptor ->
            descriptor.sync()
            forcedSlots++
        })
        configure(crashed, 512 * 1024L)
        assertEquals(pcm.first().size, crashed.appendCapturedAt(pcm.first(), 0, pcm.first().size, timestamps.first()))
        crashed.sealActiveChunk()
        val indexed = latestIndex(root)
        assertEquals(1, indexed.second)
        val beforeGapForces = forcedSlots
        for (index in 1 until pcm.size) {
            val span = pcm[index]
            assertEquals(span.size, crashed.appendCapturedAt(span, 0, span.size, timestamps[index]))
            crashed.sealCaptureGap()
            assertEquals(indexed, latestIndex(root))
        }
        assertEquals(pcm.size - 1, forcedSlots - beforeGapForces)

        // Every gap closed its active descriptor. Leave the store without close/checkpoint
        // to simulate a restart with the older valid index and the forced orphan tail.
        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 512 * 1024L)
            assertArrayEquals(pcm[0] + pcm[1] + pcm[2], readAll(reopened))
            assertEquals(3, latestIndex(root).second)
            val next = pcmBytes(800)
            assertEquals(next.size, reopened.appendCapturedAt(next, 0, next.size, 3_000L))
            reopened.sealActiveChunk()
            requireNotNull(reopened.acquireRange(0.0, reopened.durationSeconds())).use { lease ->
                lease.withSealedRange { range ->
                    assertEquals(listOf(0u, 1u, 2u, 3u), range.segments.map { it.record.id })
                    assertEquals(timestamps + 3_000L, range.segments.map { it.record.createdAtMillis })
                    assertTrue(range.segments.none { it.continuesPreviousChunkAtAcquire })
                    assertTrue(range.segments.all { it.record.state == PersistentAudioChunkStore.ChunkState.FINALIZED })
                }
            }
            assertArrayEquals(pcm[0] + pcm[1] + pcm[2] + next, readAll(reopened))
        }
    }

    @Test
    fun captureGapSeals_coalesceFullIndexWritesOnPayloadSyncCadence() = withStoreRoot { root ->
        PersistentAudioChunkStore(root).use { store ->
            store.configure(RetentionMode.SIZE, 512 * 1024L, 8_000, 1, deferRetentionCleanup = true)
            val span = pcmBytes(320)
            fun appendSpan(ordinal: Int) {
                assertEquals(span.size, store.appendCapturedAt(span, 0, span.size, 1_000L + ordinal * 100L))
            }

            val initial = latestIndex(root)
            repeat(64) { ordinal ->
                appendSpan(ordinal)
                store.sealCaptureGap()
            }
            assertEquals(initial, latestIndex(root))
            store.checkpoint()
            val seeded = latestIndex(root)
            assertEquals(initial.first + 1L to 64, seeded)

            repeat(8) { offset ->
                appendSpan(64 + offset)
                store.sealCaptureGap()
                assertEquals(seeded, latestIndex(root))
            }
            assertEquals(0L, store.syncActivePayloadToDisk())
            val afterCadence = latestIndex(root)
            assertEquals(seeded.first + 1L to 72, afterCadence)
            assertEquals(0L, store.syncActivePayloadToDisk())
            assertEquals(afterCadence, latestIndex(root))

            appendSpan(72)
            store.sealCaptureGap()
            appendSpan(73)
            assertEquals(afterCadence, latestIndex(root))
            assertEquals(span.size.toLong(), store.syncActivePayloadToDisk())
            val withActive = latestIndex(root)
            assertEquals(afterCadence.first + 1L to 74, withActive)
            assertEquals(0L, store.syncActivePayloadToDisk())
            assertEquals(withActive, latestIndex(root))

            store.sealCaptureGap()
            assertEquals(withActive, latestIndex(root))
            store.sealActiveChunk()
            val afterStop = latestIndex(root)
            assertEquals(withActive.first + 1L to 74, afterStop)
            assertEquals(0L, store.syncActivePayloadToDisk())
            assertEquals(afterStop, latestIndex(root))
        }
    }

    @Test
    fun processDeath_recoversActiveChunkFromDurablePayloadEvenWithStaleHeader() = withStoreRoot { root ->
        val expected = pcmBytes(32_000)
        val crashed = PersistentAudioChunkStore(root)
        configure(crashed, 512 * 1024L)
        assertEquals(expected.size, crashed.append(expected, 0, expected.size))
        simulateProcessDeath(crashed)

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 512 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun processDeath_neverRecertifiesCorruptedCheckpointedActivePrefix() = withStoreRoot { root ->
        val checkpointed = pcmBytes(8_192)
        val tail = pcmBytes(4_096).mapIndexed { index, byte -> (byte.toInt() xor (index and 0x1f)).toByte() }.toByteArray()
        val crashed = PersistentAudioChunkStore(root)
        configure(crashed, 512 * 1024L)
        assertEquals(checkpointed.size, crashed.append(checkpointed, 0, checkpointed.size))
        crashed.checkpoint()
        assertEquals(tail.size, crashed.append(tail, 0, tail.size))
        simulateProcessDeath(crashed)

        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        val corrupted = chunk.readBytes().also { bytes ->
            val payloadOffset = 128
            bytes[payloadOffset + 137] = (bytes[payloadOffset + 137].toInt() xor 0x40).toByte()
        }
        chunk.writeBytes(corrupted)

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 512 * 1024L)
            assertFalse(reopened.hasData())
        }
        val preserved = File(root, "preserved").listFiles().orEmpty()
            .singleOrNull { ".corrupt" in it.name }
        assertNotNull(preserved)
        assertArrayEquals(corrupted, requireNotNull(preserved).readBytes())
    }

    @Test
    fun processDeath_recoversUncheckpointedTailOnlyWhenCheckpointedPrefixStillMatches() = withStoreRoot { root ->
        val checkpointed = pcmBytes(8_192)
        val tail = ByteArray(4_096) { index -> ((index * 43 + 19) and 0xff).toByte() }
        val expected = checkpointed + tail
        val crashed = PersistentAudioChunkStore(root)
        configure(crashed, 512 * 1024L)
        assertEquals(checkpointed.size, crashed.append(checkpointed, 0, checkpointed.size))
        crashed.checkpoint()
        assertEquals(tail.size, crashed.append(tail, 0, tail.size))
        simulateProcessDeath(crashed)

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 512 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun tornFinalFrame_isPreservedBeforeLiveRecoveryAlignsPayload() = withStoreRoot { root ->
        val expected = pcmBytes(12_000)
        val crashed = PersistentAudioChunkStore(root)
        configure(crashed, 512 * 1024L)
        assertEquals(expected.size, crashed.append(expected, 0, expected.size))
        simulateProcessDeath(crashed)

        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        RandomAccessFile(chunk, "rw").use { file ->
            file.seek(file.length())
            file.write(0x7f)
            file.fd.sync()
        }
        val tornLength = chunk.length()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 512 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
        val preserved = File(root, "preserved").listFiles().orEmpty()
            .singleOrNull { ".partial-frame" in it.name }
        assertNotNull(preserved)
        assertEquals(tornLength, requireNotNull(preserved).length())
    }

    @Test
    fun corruptAndUnrecognizedChunkArtifacts_areQuarantinedNotDeleted() = withStoreRoot { root ->
        val chunks = File(root, BUFFER_CHUNKS_FOLDER_NAME).apply { mkdirs() }
        val unrecognizedBytes = byteArrayOf(9, 8, 7, 6, 5)
        val corruptBytes = ByteArray(256) { index -> (index * 13).toByte() }
        File(chunks, "mystery.partial").writeBytes(unrecognizedBytes)
        File(chunks, "0").writeBytes(corruptBytes)

        PersistentAudioChunkStore(root).use { store -> configure(store, 64 * 1024L) }

        assertFalse(File(chunks, "mystery.partial").exists())
        assertFalse(File(chunks, "0").exists())
        val preserved = File(root, "preserved").listFiles().orEmpty()
        assertTrue(preserved.any { it.readBytes().contentEquals(unrecognizedBytes) })
        assertTrue(preserved.any { it.readBytes().contentEquals(corruptBytes) })
    }

    @Test
    fun legacyBufferDirectory_isNeverAutomaticallyDeleted() = withStoreRoot { root ->
        val legacy = File(root.parentFile, "${root.name}-legacy").apply { mkdirs() }
        val sentinel = File(legacy, "only-copy.raw").apply { writeBytes(byteArrayOf(4, 3, 2, 1)) }
        try {
            PersistentAudioChunkStore(
                rootDirectory = root,
                legacyDirectory = legacy,
                overwriteOldest = true,
            ).use { store -> configure(store, 64 * 1024L) }
            assertTrue(sentinel.isFile)
            assertArrayEquals(byteArrayOf(4, 3, 2, 1), sentinel.readBytes())
        } finally {
            legacy.deleteRecursively()
        }
    }

    @Test
    fun disablingOneShotRetention_preservesHistoryAcrossRestartUntilExplicitShrink() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        PersistentAudioChunkStore(root, overwriteOldest = false).use { store ->
            configure(store, 8_192L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
            configure(store, 0L)
            assertTrue(store.isFull()) // disabled is not writable
            assertArrayEquals(expected, readAll(store))
        }

        PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
            configure(reopened, 0L)
            assertTrue(reopened.hasData())
            assertArrayEquals(expected, readAll(reopened))
            configure(reopened, 4_096L)
            assertArrayEquals(expected.copyOf(4_096), readAll(reopened))
        }
    }

    @Test
    fun disablingLoopingRetention_preservesHistoryUntilExplicitClear() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        PersistentAudioChunkStore(root, overwriteOldest = true).use { store ->
            configure(store, 8_192L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
            configure(store, 0L)
            assertEquals(0, store.append(pcmBytes(1_024), 0, 1_024))
            assertTrue(store.hasData())
            assertArrayEquals(expected, readAll(store))
        }

        PersistentAudioChunkStore(root, overwriteOldest = true).use { reopened ->
            configure(reopened, 0L)
            assertTrue(reopened.hasData())
            assertArrayEquals(expected, readAll(reopened))
            reopened.clear()
            assertFalse(reopened.hasData())
            assertArrayEquals(ByteArray(0), readAllOrEmpty(reopened))
        }
    }

    @Test
    fun oneShotShrink_waitsForReadLeaseThenPreservesExactPrefixAcrossRestart() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        val store = PersistentAudioChunkStore(root, overwriteOldest = false)
        configure(store, 8_192L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))

        configure(store, 4_096L)
        assertEquals(4_096L, store.countFilledBytes())
        assertArrayEquals(expected, readLease(lease))
        lease.close()
        assertEquals(4_096L, store.countFilledBytes())
        assertArrayEquals(expected.copyOf(4_096), readAll(store))
        store.close()

        PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
            configure(reopened, 4_096L)
            assertArrayEquals(expected.copyOf(4_096), readAll(reopened))
        }
    }

    @Test
    fun rangeLeaseClose_releasesEveryChunkAfterRetentionCleanupFailure() = withStoreRoot { root ->
        val first = pcmBytes(8_192)
        val second = pcmBytes(8_192).map { byte -> (byte.toInt() xor 0x55).toByte() }.toByteArray()
        var failChunkDirectorySync = false
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            overwriteOldest = false,
            directorySync = { directory ->
                if (failChunkDirectorySync && directory.name == BUFFER_CHUNKS_FOLDER_NAME) {
                    throw IOException("Injected lease-close retention sync failure")
                }
            },
        )
        configure(store, 131_072L)
        assertEquals(first.size, store.append(first, 0, first.size))
        store.sealActiveChunk()
        assertEquals(second.size, store.append(second, 0, second.size))
        store.sealActiveChunk()
        val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))

        configure(store, 4_096L)
        assertFalse(store.hasRangeLeaseCloseFailure())
        failChunkDirectorySync = true
        assertThrows(IOException::class.java) { lease.close() }
        assertTrue(store.hasRangeLeaseCloseFailure())
        failChunkDirectorySync = false
        lease.close()
        assertTrue(store.hasRangeLeaseCloseFailure())

        // Retrying retention after the close failure must not find any record still pinned by
        // the already-closed lease. Otherwise the retired second chunk survives until restart.
        configure(store, 4_096L)
        store.close()
        assertTrue(store.hasRangeLeaseCloseFailure())
        val chunks = File(root, BUFFER_CHUNKS_FOLDER_NAME)
        assertFalse(File(chunks, "1").exists())
        assertTrue(
            chunks.listFiles().orEmpty().none { file ->
                file.name.startsWith(".reverb-retired-delete-") && file.name.endsWith(".pending")
            },
        )
    }

    @Test
    fun rangeLeaseClose_latchesMaintenanceCallbackFailureWithoutRetryingIt() = withStoreRoot { root ->
        val failure = IOException("Injected lease-close maintenance callback failure")
        var callbacks = 0
        val store = PersistentAudioChunkStore(root, overwriteOldest = false, directorySync = {},
            onMaintenanceNeeded = { callbacks++; throw failure })
        try {
            configure(store, 131_072L)
            val pcm = pcmBytes(8_192)
            assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
            store.sealActiveChunk()
            val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
            store.configure(RetentionMode.SIZE, 4_096L, 8_000, 1, PcmSampleFormat.PCM_16,
                deferRetentionCleanup = true)
            assertFalse(store.hasRangeLeaseCloseFailure())
            assertSame(failure, assertThrows(IOException::class.java) { lease.close() })
            assertTrue(store.hasRangeLeaseCloseFailure())
            lease.close()
            assertEquals(1, callbacks)
            assertTrue(store.hasRangeLeaseCloseFailure())
        } finally {
            store.close()
        }
        assertTrue(store.hasRangeLeaseCloseFailure())
    }

    @Test
    fun deferredLoopingRetention_shrinksOneChunkPerMaintenanceStepAndKeepsNewestAudio() =
        withStoreRoot { root ->
            val first = pcmBytes(16_000)
            val second = first.map { byte -> (byte.toInt() xor 0x33).toByte() }.toByteArray()
            val third = first.map { byte -> (byte.toInt() xor 0x66).toByte() }.toByteArray()
            PersistentAudioChunkStore(root, overwriteOldest = true).use { store ->
                configure(store, 512 * 1024L)
                for (chunk in listOf(first, second, third)) {
                    assertEquals(chunk.size, store.append(chunk, 0, chunk.size))
                    store.sealActiveChunk()
                }
                assertEquals(3, requireNotNull(store.peekSnapshot()).chunkCount)

                store.configure(
                    requestedRetentionMode = RetentionMode.SIZE,
                    requestedRetentionValue = third.size.toLong(),
                    requestedSampleRate = 8_000,
                    requestedChannelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true,
                )
                assertEquals(3, requireNotNull(store.peekSnapshot()).chunkCount)
                assertTrue(store.retentionMaintenanceNeeded())

                val firstStep = store.performRetentionMaintenanceStep()
                assertTrue(firstStep.progressed)
                assertTrue(firstStep.needsMore)
                assertFalse(firstStep.blocked)
                assertEquals(2, requireNotNull(store.peekSnapshot()).chunkCount)

                val secondStep = store.performRetentionMaintenanceStep()
                assertTrue(secondStep.progressed)
                assertFalse(secondStep.needsMore)
                assertEquals(1, requireNotNull(store.peekSnapshot()).chunkCount)
                assertFalse(store.retentionMaintenanceNeeded())
                assertArrayEquals(third, readAll(store))
            }
        }

    @Test
    fun deferredOneShotRetention_shrinksOneChunkPerMaintenanceStepAndKeepsOldestAudio() =
        withStoreRoot { root ->
            val first = pcmBytes(16_000)
            val second = first.map { byte -> (byte.toInt() xor 0x33).toByte() }.toByteArray()
            val third = first.map { byte -> (byte.toInt() xor 0x66).toByte() }.toByteArray()
            PersistentAudioChunkStore(root, overwriteOldest = false).use { store ->
                configure(store, 512 * 1024L)
                for (chunk in listOf(first, second, third)) {
                    assertEquals(chunk.size, store.append(chunk, 0, chunk.size))
                    store.sealActiveChunk()
                }
                assertEquals(3, requireNotNull(store.peekSnapshot()).chunkCount)

                store.configure(
                    requestedRetentionMode = RetentionMode.SIZE,
                    requestedRetentionValue = first.size.toLong(),
                    requestedSampleRate = 8_000,
                    requestedChannelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true,
                )
                assertEquals(3, requireNotNull(store.peekSnapshot()).chunkCount)
                assertTrue(store.retentionMaintenanceNeeded())

                val firstStep = store.performRetentionMaintenanceStep()
                assertTrue(firstStep.progressed)
                assertTrue(firstStep.needsMore)
                assertFalse(firstStep.blocked)
                assertEquals(2, requireNotNull(store.peekSnapshot()).chunkCount)

                val secondStep = store.performRetentionMaintenanceStep()
                assertTrue(secondStep.progressed)
                assertFalse(secondStep.needsMore)
                assertEquals(1, requireNotNull(store.peekSnapshot()).chunkCount)
                assertFalse(store.retentionMaintenanceNeeded())
                assertArrayEquals(first, readAll(store))
            }
        }

    @Test
    fun deferredOneShotRetention_retiresLeasedSuffixBeforeTrimmingExactOldestBoundary() =
        withStoreRoot { root ->
            val parts = (0 until 4).map { index ->
                pcmBytes(16_000).map { byte -> (byte.toInt() xor (index * 0x31)).toByte() }.toByteArray()
            }
            val allAudio = parts.fold(ByteArray(0)) { all, part -> all + part }
            val retainedAudio = parts[0] + parts[1].copyOfRange(0, 8_000)
            PersistentAudioChunkStore(root, overwriteOldest = false).use { store ->
                configure(store, 512 * 1024L)
                for (part in parts) {
                    assertEquals(part.size, store.append(part, 0, part.size))
                    store.sealActiveChunk()
                }
                assertEquals(4, requireNotNull(store.peekSnapshot()).chunkCount)
                requireNotNull(store.acquireRange(0.0, store.durationSeconds())).use { lease ->
                    store.configure(
                        requestedRetentionMode = RetentionMode.SIZE,
                        requestedRetentionValue = retainedAudio.size.toLong(),
                        requestedSampleRate = 8_000,
                        requestedChannelCount = 1,
                        sampleFormat = PcmSampleFormat.PCM_16,
                        deferRetentionCleanup = true,
                    )
                    for (remaining in 3 downTo 2) {
                        val step = store.performRetentionMaintenanceStep()
                        assertTrue(step.progressed)
                        assertTrue(step.needsMore)
                        assertFalse(step.blocked)
                        assertEquals(remaining, requireNotNull(store.peekSnapshot()).chunkCount)
                    }
                    val blocked = store.performRetentionMaintenanceStep()
                    assertFalse(blocked.progressed)
                    assertTrue(blocked.needsMore)
                    assertTrue(blocked.blocked)
                    assertArrayEquals(allAudio, readLease(lease))
                    assertArrayEquals(parts[0] + parts[1], readAll(store))
                }

                var passes = 0
                while (store.retentionMaintenanceNeeded()) {
                    assertTrue("Maintenance must finish after releasing the suffix lease", passes++ < 4)
                    val step = store.performRetentionMaintenanceStep()
                    assertTrue(step.progressed)
                    assertFalse(step.blocked)
                }
                assertEquals(2, requireNotNull(store.peekSnapshot()).chunkCount)
                assertArrayEquals(retainedAudio, readAll(store))
            }
            PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
                configure(reopened, retainedAudio.size.toLong())
                assertArrayEquals(retainedAudio, readAll(reopened))
            }
        }

    @Test
    fun deferredRetention_partialBoundaryKeepsNewestLoopingAndOldestOneShot() =
        withStoreRoot { root ->
            val first = pcmBytes(16_000)
            val second = first.map { byte -> (byte.toInt() xor 0x5a).toByte() }.toByteArray()
            val retentionBytes = 24_000L

            PersistentAudioChunkStore(File(root, "looping"), overwriteOldest = true).use { store ->
                configure(store, 512 * 1024L)
                for (chunk in listOf(first, second)) {
                    assertEquals(chunk.size, store.append(chunk, 0, chunk.size))
                    store.sealActiveChunk()
                }
                store.configure(
                    requestedRetentionMode = RetentionMode.SIZE,
                    requestedRetentionValue = retentionBytes,
                    requestedSampleRate = 8_000,
                    requestedChannelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true,
                )

                val step = store.performRetentionMaintenanceStep()
                assertTrue(step.progressed)
                assertFalse(step.needsMore)
                assertArrayEquals(first.copyOfRange(8_000, first.size) + second, readAll(store))
            }

            PersistentAudioChunkStore(File(root, "one-shot"), overwriteOldest = false).use { store ->
                configure(store, 512 * 1024L)
                for (chunk in listOf(first, second)) {
                    assertEquals(chunk.size, store.append(chunk, 0, chunk.size))
                    store.sealActiveChunk()
                }
                store.configure(
                    requestedRetentionMode = RetentionMode.SIZE,
                    requestedRetentionValue = retentionBytes,
                    requestedSampleRate = 8_000,
                    requestedChannelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true,
                )

                val step = store.performRetentionMaintenanceStep()
                assertTrue(step.progressed)
                assertFalse(step.needsMore)
                assertArrayEquals(first + second.copyOfRange(0, 8_000), readAll(store))
            }
        }

    @Test
    fun deferredTimeRetention_preservesCorrectPartialBoundaryForBothBuffers() =
        withStoreRoot { root ->
            // 8 kHz mono PCM16: 12,000 bytes = 0.75 seconds. Two chunks total 1.5 s,
            // so a 1-second limit requires an exact 0.5-second boundary trim.
            val first = pcmBytes(12_000)
            val second = first.map { byte -> (byte.toInt() xor 0x47).toByte() }.toByteArray()

            PersistentAudioChunkStore(File(root, "looping-time"), overwriteOldest = true).use { store ->
                configure(store, 512 * 1024L)
                for (chunk in listOf(first, second)) {
                    assertEquals(chunk.size, store.append(chunk, 0, chunk.size))
                    store.sealActiveChunk()
                }
                store.configure(
                    requestedRetentionMode = RetentionMode.TIME,
                    requestedRetentionValue = 1L,
                    requestedSampleRate = 8_000,
                    requestedChannelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true,
                )

                val step = store.performRetentionMaintenanceStep()
                assertTrue(step.progressed)
                assertFalse(step.needsMore)
                assertArrayEquals(first.copyOfRange(8_000, first.size) + second, readAll(store))
            }

            PersistentAudioChunkStore(File(root, "one-shot-time"), overwriteOldest = false).use { store ->
                configure(store, 512 * 1024L)
                for (chunk in listOf(first, second)) {
                    assertEquals(chunk.size, store.append(chunk, 0, chunk.size))
                    store.sealActiveChunk()
                }
                store.configure(
                    requestedRetentionMode = RetentionMode.TIME,
                    requestedRetentionValue = 1L,
                    requestedSampleRate = 8_000,
                    requestedChannelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true,
                )

                val step = store.performRetentionMaintenanceStep()
                assertTrue(step.progressed)
                assertFalse(step.needsMore)
                assertArrayEquals(first + second.copyOfRange(0, 4_000), readAll(store))
            }
        }

    @Test
    fun deferredRetention_leaseReleaseOnlyUnblocksMaintenanceWithoutDoingCleanupInline() =
        withStoreRoot { root ->
            val first = pcmBytes(16_000)
            val second = first.map { byte -> (byte.toInt() xor 0x2d).toByte() }.toByteArray()
            PersistentAudioChunkStore(root, overwriteOldest = true).use { store ->
                configure(store, 512 * 1024L)
                for (chunk in listOf(first, second)) {
                    assertEquals(chunk.size, store.append(chunk, 0, chunk.size))
                    store.sealActiveChunk()
                }
                val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
                store.configure(
                    requestedRetentionMode = RetentionMode.SIZE,
                    requestedRetentionValue = 24_000L,
                    requestedSampleRate = 8_000,
                    requestedChannelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true,
                )

                val blocked = store.performRetentionMaintenanceStep()
                assertFalse(blocked.progressed)
                assertTrue(blocked.needsMore)
                assertTrue(blocked.blocked)
                assertEquals(2, requireNotNull(store.peekSnapshot()).chunkCount)

                lease.close()
                assertEquals(2, requireNotNull(store.peekSnapshot()).chunkCount)
                assertTrue(store.retentionMaintenanceNeeded())

                val resumed = store.performRetentionMaintenanceStep()
                assertTrue(resumed.progressed)
                assertFalse(resumed.needsMore)
                assertArrayEquals(first.copyOfRange(8_000, first.size) + second, readAll(store))
            }
        }

    @Test
    fun repeatedRestartsAndIndexLoss_preserveTheEntireObservableTimeline() = withStoreRoot { root ->
        val expected = ByteArrayOutputStream()
        repeat(24) { iteration ->
            val additionSize = 2_048 + (iteration % 7) * 514
            val addition = pcmBytes(additionSize)
            PersistentAudioChunkStore(root).use { store ->
                configure(store, 512 * 1024L)
                assertArrayEquals(expected.toByteArray(), readAllOrEmpty(store))
                assertEquals(addition.size, store.append(addition, 0, addition.size))
                store.sealActiveChunk()
            }
            expected.write(addition)

            if (iteration % 5 == 4) {
                File(root, BUFFER_INDEX_A_FILE_NAME).writeBytes(byteArrayOf(0x55, iteration.toByte()))
                File(root, BUFFER_INDEX_B_FILE_NAME).writeBytes(byteArrayOf(0x33, iteration.toByte()))
            }

            PersistentAudioChunkStore(root).use { reopened ->
                configure(reopened, 512 * 1024L)
                assertArrayEquals(expected.toByteArray(), readAll(reopened))
            }
        }
    }

    @Test
    fun chunkIdWrap_preservesChronologyAcrossRestart() = withStoreRoot { root ->
        val expected = pcmBytes(1_536)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 8_192L)
            val nextId = PersistentAudioChunkStore::class.java.getDeclaredField("nextChunkId")
            nextId.isAccessible = true
            nextId.setInt(store, -2) // UInt.MAX_VALUE - 1
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 8_192L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun clearBuffer_doesNotInvalidateAnExportLeaseAlreadyInFlight() = withStoreRoot { root ->
        val expected = pcmBytes(32_000)
        val store = PersistentAudioChunkStore(root)
        configure(store, 128 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))

        store.clear()
        assertFalse(store.hasData())
        assertArrayEquals(expected, readLease(lease))
        lease.close()
        store.close()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertFalse(reopened.hasData())
        }
    }

    @Test
    fun incrementalClear_partialProgressSurvivesRestartWithoutExtraCheckpoint() = withStoreRoot { root ->
        val expected = pcmBytes(64_000)
        val crashed = PersistentAudioChunkStore(root)
        configure(crashed, 128 * 1024L)
        assertEquals(expected.size, crashed.append(expected, 0, expected.size))
        crashed.sealActiveChunk()
        val before = requireNotNull(crashed.peekSnapshot())
        assertTrue(before.chunkCount > 1)

        val step = crashed.clearOneChunk()
        assertFalse(step.complete)
        assertEquals(before.chunkCount - 1, step.remainingChunkCount)
        assertTrue(step.removedPayloadBytes > 0L)
        assertTrue(step.remainingPayloadBytes < before.filledBytes)

        val remainingAfterCancel = readAll(crashed)
        assertTrue(expected.endsWithBytes(remainingAfterCancel))

        // Reopen without closing/checkpointing the first store. Recovery must reconcile the
        // stale pre-clear index with the durable retirement/deletion of the first chunk.
        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertArrayEquals(remainingAfterCancel, readAll(reopened))
        }
    }

    @Test
    fun clearFailsClosedWhenRetirementJournalCannotBePersisted() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        val store = PersistentAudioChunkStore(root, overwriteOldest = true)
        configure(store, 64 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()

        val retiredPath = File(root, "retired")
        assertTrue(retiredPath.createNewFile())
        assertThrows(IOException::class.java) { store.clear() }
        assertTrue(store.hasData())
        assertArrayEquals(expected, readAll(store))
        store.close()
    }

    @Test
    fun retirementMarkerSyncFailure_neverDeletesChunkBeforeMarkerIsDurable() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        var failRetiredDirectorySync = false
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            overwriteOldest = true,
            directorySync = { directory ->
                if (failRetiredDirectorySync && directory.name == "retired") {
                    throw IOException("Injected retirement-marker directory sync failure")
                }
            },
        )
        configure(store, 64 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()

        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        val marker = File(File(root, "retired"), "0")
        failRetiredDirectorySync = true
        assertThrows(IOException::class.java) { store.clear() }

        // The first 4 KiB chunk has crossed the visible atomic retirement boundary, so
        // runtime follows that retirement even though marker fsync failed. The chunk bytes
        // themselves remain untouched until the marker directory becomes durable.
        assertEquals(4_096L, store.countFilledBytes())
        assertTrue(marker.isFile)
        assertTrue(chunk.isFile)
        store.checkpoint()
        assertTrue(chunk.isFile)

        failRetiredDirectorySync = false
        store.checkpoint()
        assertFalse(chunk.exists())
        assertFalse(marker.exists())
        assertEquals(4_096L, store.countFilledBytes())

        store.clear()
        assertFalse(store.hasData())
        store.close()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 64 * 1024L)
            assertFalse(reopened.hasData())
        }
    }

    @Test
    fun retirementMarkerRemovalSyncFailure_blocksIdReuseUntilRetryIsDurable() = withStoreRoot { root ->
        val expected = pcmBytes(1_024)
        var retiredSyncCount = 0
        var failMarkerRemovalSync = true
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            overwriteOldest = true,
            directorySync = { directory ->
                if (directory.name == "retired") {
                    retiredSyncCount++
                    if (failMarkerRemovalSync && retiredSyncCount == 2) {
                        throw IOException("Injected retirement-marker removal sync failure")
                    }
                }
            },
        )
        configure(store, 64 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()

        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        val marker = File(File(root, "retired"), "0")
        store.clear()

        assertFalse(store.hasData())
        assertFalse(chunk.exists())
        assertFalse(marker.exists())
        assertEquals(2, retiredSyncCount)

        val nextId = PersistentAudioChunkStore::class.java.getDeclaredField("nextChunkId")
        nextId.isAccessible = true
        nextId.setInt(store, 0)
        val collision = assertThrows(IOException::class.java) {
            store.append(expected, 0, expected.size)
        }
        assertTrue(collision.message?.contains("collision with live data") == true)

        failMarkerRemovalSync = false
        store.checkpoint()
        assertEquals(3, retiredSyncCount)

        nextId.setInt(store, 0)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()
        assertArrayEquals(expected, readAll(store))
        store.close()
    }

    @Test
    fun clear_surfacesActiveAccessCloseFailureAfterRetiringAudio() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        val store = PersistentAudioChunkStore(root)
        configure(store, 128 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        replaceActiveAccessWithFailingClose(store)

        val error = assertThrows(IOException::class.java) { store.clear() }
        assertActiveAccessCloseFailure(error)
        assertFalse(store.hasData())
        store.close()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertFalse(reopened.hasData())
        }
    }

    @Test
    fun resumedOneShotFull_preservesTerminalSealFailureWithNoWritableFrames() = withStoreRoot { root ->
        val expected = pcmBytes(16_384)
        val store = PersistentAudioChunkStore(root, overwriteOldest = false)
        configure(store, expected.size.toLong())
        assertEquals(100, store.append(expected, 0, 100))
        store.sealActiveChunk()
        assertEquals(expected.size - 100, store.append(expected, 100, expected.size - 100))
        assertTrue(store.isFull())
        // Full capacity is independent of the final chunk boundary after a partial prior span.
        replaceActiveAccessWithFailingClose(store)

        val error = assertThrows(IOException::class.java) { store.sealActiveChunk() }
        assertActiveAccessCloseFailure(error)
        assertEquals(expected.size.toLong(), store.countFilledBytes())
        assertArrayEquals(expected, readAll(store))
        store.close()

        PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
            configure(reopened, expected.size.toLong())
            assertTrue(reopened.isFull())
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun sealActiveChunk_surfacesActiveAccessCloseFailureAfterFinalizingAudio() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        val store = PersistentAudioChunkStore(root)
        configure(store, 128 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        replaceActiveAccessWithFailingClose(store)

        val error = assertThrows(IOException::class.java) { store.sealActiveChunk() }
        assertActiveAccessCloseFailure(error)
        assertEquals(expected.size.toLong(), store.countFilledBytes())
        assertArrayEquals(expected, readAll(store))
        store.close()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun activeChunkCreationFailure_reportsUncertainCleanupAndRecoversEmpty() = withStoreRoot { root ->
        var failChunkDirectorySync = false
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            directorySync = { directory ->
                if (failChunkDirectorySync && directory.name == BUFFER_CHUNKS_FOLDER_NAME) {
                    throw IOException("Injected active chunk creation directory sync failure")
                }
            },
        )
        configure(store, 128 * 1024L)

        val attempted = pcmBytes(4_096)
        failChunkDirectorySync = true
        val error = assertThrows(IOException::class.java) {
            store.append(attempted, 0, attempted.size)
        }
        assertTrue(error.message?.contains("Injected active chunk creation directory sync failure") == true)
        assertTrue(
            error.suppressed.any { suppressed ->
                suppressed.message?.contains("Unable to durably clean failed chunk creation") == true
            },
        )
        assertFalse(store.hasData())

        failChunkDirectorySync = false
        store.close()
        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertFalse(reopened.hasData())
        }
    }

    @Test
    fun append_partialWriteThenFailure_salvagesCompleteFramesAndDropsTornTail() = withStoreRoot { root ->
        val prefix = pcmBytes(4_096)
        val attempted = pcmBytes(8)
        val store = PersistentAudioChunkStore(root)
        configure(store, 128 * 1024L)
        assertEquals(prefix.size, store.append(prefix, 0, prefix.size))
        replaceActiveAccessWithPartialWriteFailure(store, bytesBeforeFailure = 7)

        val error = assertThrows(IOException::class.java) {
            store.append(attempted, 0, attempted.size)
        }
        assertTrue(error.message?.contains("Injected partial append failure") == true)

        val expected = prefix + attempted.copyOf(6)
        assertEquals(expected.size.toLong(), store.countFilledBytes())
        store.sealActiveChunk()
        assertArrayEquals(expected, readAll(store))
        val preserved = File(root, "preserved").listFiles().orEmpty()
            .singleOrNull { ".partial-append" in it.name }
        assertNotNull(preserved)
        store.close()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun tornAppendRecoversCompleteFramesWhenOnlySuffixFits() = checkLimitedTornPreservation(TornCase.APPEND)

    @Test
    fun tornSuffixBarrierFailureLeavesOriginalForNearFullRestart() = checkLimitedTornPreservation(TornCase.BARRIER_FAILURE)

    @Test
    fun restartReusesDurableAppendSuffixAfterCrashBeforeTruncate() = checkLimitedTornPreservation(TornCase.CRASH)

    @Test
    fun restartPreservesMismatchedExistingSuffixAndTornSource() = checkLimitedTornPreservation(TornCase.MISMATCH)

    @Test
    fun failedOriginalSyncCannotAuthorizeSuffixOnlyRecovery() = withStoreRoot { root ->
        lateinit var store: PersistentAudioChunkStore
        store = PersistentAudioChunkStore(rootDirectory = root, directorySync = { directory ->
            if (directory.name == "preserved" && File(directory, "0.partial-append").isFile) {
                // Invalidate the open original just before the ENOSPC fallback's durability barrier.
                simulateAbruptProcessDeathWithoutSync(store)
                throw java.nio.file.FileSystemException(directory.path, null, "No space left on device")
            }
        })
        configure(store, 128 * 1024L)
        val prefix = pcmBytes(4096)
        val attempted = pcmBytes(8)
        store.append(prefix, 0, prefix.size)
        val chunk = File(root, "$BUFFER_CHUNKS_FOLDER_NAME/0")
        val original = chunk.readBytes()
        replaceActiveAccessWithPartialWriteFailure(store, bytesBeforeFailure = 7)
        val error = assertThrows(IOException::class.java) { store.append(attempted, 0, attempted.size) }
        assertTrue(error.suppressed.any { it.cause is java.io.SyncFailedException })
        assertArrayEquals(original + attempted.copyOf(7), chunk.readBytes())
        assertTrue(File(root, "preserved").listFiles()!!.isEmpty())
        assertThrows(IOException::class.java) { store.close() }
        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertArrayEquals(prefix + attempted.copyOf(6), readAll(reopened))
        }
    }

    @Test
    fun restartReusesEmptyMarkerAfterCreateBeforeDirectorySync() = checkLimitedTornPreservation(TornCase.AFTER_CREATE)

    @Test
    fun sevenTornBytesRoundTripFromTheEmptyMarkerName() = withStoreRoot { root ->
        val pcm = ByteArray(512)
        val torn = byteArrayOf(0, 1, 15, 16, 127, -128, -1)
        fun configureStereo(store: PersistentAudioChunkStore) =
            store.configure(RetentionMode.SIZE, 128 * 1024L, 8000, 2, PcmSampleFormat.PCM_FLOAT)
        val writer = PersistentAudioChunkStore(root)
        configureStereo(writer)
        assertEquals(pcm.size, writer.append(pcm, 0, pcm.size))
        simulateProcessDeath(writer)
        val chunk = File(root, "$BUFFER_CHUNKS_FOLDER_NAME/0")
        val alignedEnd = chunk.length()
        chunk.appendBytes(torn)
        val digest = chunk.inputStream().use(::sha256).sha256.toHexString()
        PersistentAudioChunkStore(rootDirectory = root, directorySync = { directory ->
            if (directory.name == "preserved" && File(directory, "0.partial-frame").isFile) {
                throw java.nio.file.FileSystemException(directory.path, null, "No space left on device")
            }
            forceRecordingDirectoryDurable(directory)
        }).use { recovered ->
            configureStereo(recovered)
            assertEquals(pcm.size.toLong(), recovered.countFilledBytes())
        }
        assertEquals(alignedEnd, chunk.length())
        val marker = File(root, "preserved").listFiles()!!.single()
        assertEquals("0.torn-suffix-$alignedEnd-$digest-00010f107f80ff", marker.name)
        assertEquals(0L, marker.length())
        assertArrayEquals(torn, marker.name.substringAfterLast('-').hexToByteArray())
    }

    private enum class TornCase { APPEND, BARRIER_FAILURE, AFTER_CREATE, CRASH, MISMATCH }
    private class InterruptedMarkerCommit : Error()

    private fun checkLimitedTornPreservation(scenario: TornCase) = withStoreRoot { root ->
        val earlier = pcmBytes(320)
        val prefix = pcmBytes(4096)
        val attempted = pcmBytes(8)
        val expected = earlier + prefix + attempted.copyOf(6)
        val chunk = File(root, "$BUFFER_CHUNKS_FOLDER_NAME/1")
        var physicalEnd = 0L
        var failSuffix = scenario == TornCase.BARRIER_FAILURE
        var crash = scenario in setOf(TornCase.AFTER_CREATE, TornCase.CRASH, TornCase.MISMATCH)
        var awaitingSuffix = false
        var fullAttempts = 0
        var suffixCommits = 0
        val open = {
            PersistentAudioChunkStore(rootDirectory = root, directorySync = { directory ->
                if (directory.name == "preserved") {
                    val entries = directory.listFiles().orEmpty()
                    // Model storage refusing a full preservation commit but admitting a tiny one.
                    if (entries.any { it.length() == physicalEnd && physicalEnd > 0L }) {
                        fullAttempts++
                        awaitingSuffix = true
                        throw java.nio.file.FileSystemException(directory.path, null, "No space left on device")
                    }
                    if (awaitingSuffix && entries.any { "-suffix-" in it.name }) {
                        awaitingSuffix = false
                        assertEquals("truncate preceded the suffix barrier", physicalEnd, chunk.length())
                        if (failSuffix) throw IOException("Injected suffix directory barrier failure")
                        forceRecordingDirectoryDurable(directory)
                        suffixCommits++
                        if (crash) throw InterruptedMarkerCommit()
                    }
                }
            }, preservationFileIdentity = { file ->
                if (crash && scenario == TornCase.AFTER_CREATE && "-suffix-" in file.name) {
                    // The first observation follows the real exclusive create, before any barrier.
                    assertTrue(file.isFile)
                    assertEquals(0L, file.length())
                    awaitingSuffix = false
                    throw InterruptedMarkerCommit()
                }
                resolveFileIdentity(file)
            })
        }
        val store = open()
        configure(store, 128 * 1024L)
        store.append(earlier, 0, earlier.size)
        store.sealActiveChunk()
        store.append(prefix, 0, prefix.size)
        physicalEnd = chunk.length() + 7
        replaceActiveAccessWithPartialWriteFailure(store, bytesBeforeFailure = 7)
        val preserved = File(root, "preserved")
        var committedIdentity: String? = null
        if (crash) {
            assertThrows(InterruptedMarkerCommit::class.java) { store.append(attempted, 0, attempted.size) }
            simulateAbruptProcessDeathWithoutSync(store)
            crash = false
            val intact = chunk.readBytes()
            assertEquals(physicalEnd, intact.size.toLong())
            val suffix = preserved.listFiles()!!.single()
            val digest = sha256(intact.inputStream()).sha256.toHexString()
            assertEquals("1.torn-suffix-${physicalEnd - 1}-$digest-${byteArrayOf(attempted[6]).toHexString()}", suffix.name)
            assertEquals(0L, suffix.length())
            assertArrayEquals(byteArrayOf(attempted[6]), suffix.name.substringAfterLast('-').hexToByteArray())
            committedIdentity = resolveFileIdentity(suffix)
            if (scenario == TornCase.MISMATCH) {
                val changed = byteArrayOf(attempted[6].inc())
                suffix.writeBytes(changed)
                open().use { retry ->
                    assertThrows(IOException::class.java) { configure(retry, 128 * 1024L) }
                }
                assertArrayEquals(intact, chunk.readBytes())
                assertEquals(listOf(suffix), preserved.listFiles()!!.toList())
                assertArrayEquals(changed, suffix.readBytes())
                return@withStoreRoot
            }
        } else {
            assertThrows(IOException::class.java) { store.append(attempted, 0, attempted.size) }
        }
        if (failSuffix) {
            assertEquals(physicalEnd, chunk.length())
            assertEquals(attempted[6], chunk.readBytes().last())
            assertThrows(IOException::class.java) { store.sealActiveChunk() }
            simulateAbruptProcessDeathWithoutSync(store)
            val intact = chunk.readBytes()
            val pending = preserved.listFiles()!!.single()
            committedIdentity = resolveFileIdentity(pending)
            repeat(2) {
                open().use { retry ->
                    assertThrows(IOException::class.java) { configure(retry, 128 * 1024L) }
                }
                assertArrayEquals(intact, chunk.readBytes())
                assertEquals(listOf(pending), preserved.listFiles()!!.toList())
                assertEquals(0L, pending.length())
                assertTrue(fileIdentityMatches(committedIdentity, resolveFileIdentity(pending)))
            }
            failSuffix = false
        } else if (scenario == TornCase.APPEND) {
            assertEquals(physicalEnd - 1, chunk.length())
            store.sealActiveChunk()
            assertArrayEquals(expected, readAll(store))
            store.close()
        }

        open().use { recovered ->
            configure(recovered, 128 * 1024L)
            assertArrayEquals(expected, readAll(recovered))
        }
        assertEquals(when (scenario) {
            TornCase.APPEND -> 1
            TornCase.BARRIER_FAILURE -> 4
            else -> 2
        }, fullAttempts)
        assertEquals(if (scenario == TornCase.CRASH) 2 else 1, suffixCommits)
        val suffix = preserved.listFiles()!!.single()
        if (committedIdentity != null) assertTrue(fileIdentityMatches(committedIdentity, resolveFileIdentity(suffix)))
        assertEquals(0L, suffix.length())
        assertArrayEquals(byteArrayOf(attempted[6]), suffix.name.substringAfterLast('-').hexToByteArray())
    }

    @Test
    fun append_partialWriteWithUnpreservableTornTail_blocksFinalizationAndRecoversAfterRestart() =
        withStoreRoot { root ->
            val prefix = pcmBytes(4_096)
            val attempted = pcmBytes(8)
            var failPreservedDirectorySync = false
            val store = PersistentAudioChunkStore(
                rootDirectory = root,
                directorySync = { directory ->
                    if (failPreservedDirectorySync && directory.name == "preserved") {
                        throw IOException("Injected preserved-directory sync failure")
                    }
                },
            )
            configure(store, 128 * 1024L)
            assertEquals(prefix.size, store.append(prefix, 0, prefix.size))
            replaceActiveAccessWithPartialWriteFailure(store, bytesBeforeFailure = 7)

            failPreservedDirectorySync = true
            val error = assertThrows(IOException::class.java) {
                store.append(attempted, 0, attempted.size)
            }
            assertTrue(error.message?.contains("Injected partial append failure") == true)
            assertTrue(
                error.suppressed.any { suppressed ->
                    suppressed.message?.contains("Unable to preserve torn partial append") == true
                },
            )
            assertEquals((prefix.size + 6).toLong(), store.countFilledBytes())
            assertThrows(IOException::class.java) { store.sealActiveChunk() }

            simulateAbruptProcessDeathWithoutSync(store)
            failPreservedDirectorySync = false

            val expected = prefix + attempted.copyOf(6)
            PersistentAudioChunkStore(root).use { reopened ->
                configure(reopened, 128 * 1024L)
                assertArrayEquals(expected, readAll(reopened))
            }
            val preserved = File(root, "preserved").listFiles().orEmpty()
                .singleOrNull { ".partial-frame" in it.name }
            assertNotNull(preserved)
        }

    @Test
    fun close_surfacesActiveAccessCloseFailureWhileLeavingAudioRecoverable() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        val store = PersistentAudioChunkStore(root)
        configure(store, 128 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        replaceActiveAccessWithFailingClose(store)

        val error = assertThrows(IOException::class.java) { store.close() }
        assertActiveAccessCloseFailure(error)

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun close_surfacesCheckpointFailureWhileLeavingAudioRecoverable() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        val store = PersistentAudioChunkStore(root)
        configure(store, 64 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))

        val indexATemp = File(root, BUFFER_INDEX_A_FILE_NAME + ".tmp")
        val indexBTemp = File(root, BUFFER_INDEX_B_FILE_NAME + ".tmp")
        indexATemp.deleteRecursively()
        indexBTemp.deleteRecursively()
        assertTrue(indexATemp.mkdir())
        assertTrue(indexBTemp.mkdir())

        assertThrows(IOException::class.java) { store.close() }
        indexATemp.deleteRecursively()
        indexBTemp.deleteRecursively()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 64 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun truncationFsyncFailure_keepsRuntimeGeometryBoundToPublishedReplacement() = withStoreRoot { root ->
        val original = pcmBytes(8_192)
        var failDirectorySync = false
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            overwriteOldest = false,
            directorySync = { directory ->
                if (failDirectorySync && directory.name == BUFFER_CHUNKS_FOLDER_NAME) {
                    throw IOException("Injected post-replacement directory sync failure")
                }
            },
        )
        configure(store, 128 * 1024L)
        assertEquals(original.size, store.append(original, 0, original.size))
        store.sealActiveChunk()

        failDirectorySync = true
        assertThrows(IOException::class.java) { configure(store, 4_096L) }
        failDirectorySync = false

        val expected = original.copyOf(4_096)
        assertEquals(expected.size.toLong(), store.countFilledBytes())
        assertArrayEquals(expected, readAll(store))
        store.close()

        PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
            configure(reopened, 4_096L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }
    @Test
    fun oneShotShrink_recoversAtomicReplacementThatThrowsAfterCommit() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            overwriteOldest = false,
            atomicChunkReplace = { source, target ->
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
                throw IOException("Injected post-commit atomic move failure")
            },
        )
        configure(store, 8_192L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()

        configure(store, 4_100L)
        assertEquals(4_100L, store.countFilledBytes())
        assertArrayEquals(expected.copyOf(4_100), readAll(store))
        store.close()

        PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
            configure(reopened, 4_100L)
            assertArrayEquals(expected.copyOf(4_100), readAll(reopened))
        }
    }

    @Test
    fun oneShotShrink_failedAtomicReplacementKeepsOriginalCutoffAfterDurableSuffixRetirement() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            overwriteOldest = false,
            atomicChunkReplace = { _, _ -> throw IOException("Injected pre-commit atomic move failure") },
        )
        configure(store, 8_192L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()

        assertThrows(IOException::class.java) { configure(store, 4_100L) }
        // Newest-first retirement already committed chunks after the 512-byte cutoff
        // chunk. The failed atomic move leaves that entire original cutoff authoritative.
        val retained = expected.copyOf(4_608)
        assertEquals(retained.size.toLong(), store.countFilledBytes())
        assertArrayEquals(retained, readAll(store))
        store.close()
        PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
            configure(reopened, 8_192L)
            assertArrayEquals(retained, readAll(reopened))
        }
    }

    @Test
    fun oneShotShrink_uncertainReplacementPoisonsStoreAndPreservesTemp() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            overwriteOldest = false,
            atomicChunkReplace = { _, target ->
                target.writeBytes(byteArrayOf(1, 2, 3, 4))
                throw IOException("Injected ambiguous atomic move failure")
            },
        )
        configure(store, 8_192L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()

        val failure = assertThrows(IOException::class.java) { configure(store, 4_100L) }
        assertTrue(failure.message?.contains("replacement result is uncertain") == true)
        assertThrows(IOException::class.java) { store.hasData() }
        assertTrue(
            File(root, BUFFER_CHUNKS_FOLDER_NAME).listFiles().orEmpty()
                .any { it.isFile && it.name.endsWith(".truncate.tmp") },
        )
        assertThrows(IOException::class.java) { store.close() }
    }

    @Test
    fun atomicChunkReplacementClassification_acceptsOnlyExactKnownSide() {
        val original = CopyDigest(4L, byteArrayOf(1, 2, 3, 4))
        val replacement = CopyDigest(2L, byteArrayOf(5, 6, 7, 8))
        assertEquals(
            AtomicChunkReplacementState.ORIGINAL,
            classifyAtomicChunkReplacementAfterFailure(original, replacement, original),
        )
        assertEquals(
            AtomicChunkReplacementState.REPLACEMENT,
            classifyAtomicChunkReplacementAfterFailure(original, replacement, replacement),
        )
        assertEquals(
            AtomicChunkReplacementState.UNCERTAIN,
            classifyAtomicChunkReplacementAfterFailure(
                original, replacement, CopyDigest(4L, byteArrayOf(9, 9, 9, 9)),
            ),
        )
        assertEquals(
            AtomicChunkReplacementState.UNCERTAIN,
            classifyAtomicChunkReplacementAfterFailure(original, replacement, null),
        )
    }

    @Test
    fun retirementTombstone_neverFallsBackToNonAtomicReplacement() = withStoreRoot { root ->
        val retired = File(root, "retired").apply { mkdirs() }
        val target = File(retired, "7").apply { writeText("old") }
        val temp = File(retired, "7.tmp").apply { writeText("new") }

        assertThrows(IOException::class.java) {
            publishRetirementTombstoneAtomically(temp, target) { source, destination ->
                throw AtomicMoveNotSupportedException(source.path, destination.path, "injected")
            }
        }
        assertEquals("old", target.readText())
        assertEquals("new", temp.readText())
    }


    @Test
    fun retiredLeaseChunk_neverResurrectsWhenBothIndexesAreLost() = withStoreRoot { root ->
        val expected = pcmBytes(32_000)
        val crashed = PersistentAudioChunkStore(root)
        configure(crashed, 128 * 1024L)
        assertEquals(expected.size, crashed.append(expected, 0, expected.size))
        crashed.sealActiveChunk()
        val lease = requireNotNull(crashed.acquireRange(0.0, crashed.durationSeconds()))

        crashed.clear()
        assertFalse(crashed.hasData())
        val retirementMarker = File(root, "retired/0").readText()
        assertTrue(retirementMarker.startsWith("v3|0|"))
        assertEquals(PcmSampleFormat.PCM_16.storageCode.toInt().toString(), retirementMarker.split('|')[5])
        assertArrayEquals(expected, readLease(lease))
        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        assertTrue(chunk.isFile)
        crashed.close()

        File(root, BUFFER_INDEX_A_FILE_NAME).writeBytes(byteArrayOf(0x11, 0x22))
        File(root, BUFFER_INDEX_B_FILE_NAME).writeBytes(byteArrayOf(0x33, 0x44))

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertFalse(reopened.hasData())
        }
        assertFalse(chunk.exists())
        assertTrue(File(root, "retired").listFiles().orEmpty().isEmpty())
        // Intentionally do not close the abandoned lease: this models process death, where
        // in-memory references disappear without executing RangeLease.close().
    }

    @Test
    fun oversizedRetirementMarker_failsClosedWithoutReadingWholeFile() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 128 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }

        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        val chunkBefore = chunk.readBytes()
        val marker = File(root, "retired/0").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(1_024) { 'x'.code.toByte() })
        }

        PersistentAudioChunkStore(root).use { reopened ->
            val error = assertThrows(IOException::class.java) {
                configure(reopened, 128 * 1024L)
            }
            assertTrue(error.cause?.message?.contains("exceeds 256 bytes") == true)
        }

        assertEquals(1_024L, marker.length())
        assertTrue(chunk.isFile)
        assertArrayEquals(chunkBefore, chunk.readBytes())
    }

    @Test
    fun malformedRetirementMarker_neverResurrectsChunkAfterIndexLoss() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 128 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }
        val retired = File(root, "retired").apply { mkdirs() }
        File(retired, "0").writeText("v1|0|corrupt")
        File(root, BUFFER_INDEX_A_FILE_NAME).writeBytes(byteArrayOf(0x11, 0x22))
        File(root, BUFFER_INDEX_B_FILE_NAME).writeBytes(byteArrayOf(0x33, 0x44))

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertFalse(reopened.hasData())
        }
        assertFalse(File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0").exists())
        assertTrue(File(root, "preserved").listFiles().orEmpty().any { ".retired-ambiguous" in it.name })
    }

    @Test
    fun malformedRetirementMarker_neverOverwritesExistingRecoveryCopy() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 128 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }
        val retired = File(root, "retired").apply { mkdirs() }
        File(retired, "0").writeText("v1|0|corrupt")
        File(root, BUFFER_INDEX_A_FILE_NAME).writeBytes(byteArrayOf(0x11, 0x22))
        File(root, BUFFER_INDEX_B_FILE_NAME).writeBytes(byteArrayOf(0x33, 0x44))
        val preserved = File(root, "preserved").apply { mkdirs() }
        val sentinelBytes = byteArrayOf(9, 8, 7, 6)
        val sentinel = File(preserved, "0.retired-ambiguous").apply { writeBytes(sentinelBytes) }

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertFalse(reopened.hasData())
        }

        assertArrayEquals(sentinelBytes, sentinel.readBytes())
        val recovered = preserved.listFiles().orEmpty().single { it != sentinel && ".retired-ambiguous" in it.name }
        assertArrayEquals(expected, recovered.readBytes().takeLast(expected.size).toByteArray())
    }

    @Test
    fun storagePathState_neverTreatsUnavailableAsMissing() = withStoreRoot { root ->
        val present = File(root, "present").apply { writeText("data") }
        val missing = File(root, "missing")
        val nonDirectory = File(root, "not-a-directory").apply { writeText("data") }
        val unavailable = File(nonDirectory, "child")

        assertEquals(StoragePathState.PRESENT, storagePathState(present))
        assertEquals(StoragePathState.MISSING, storagePathState(missing))
        assertEquals(StoragePathState.UNAVAILABLE, storagePathState(unavailable))
        assertTrue(storagePathMayContainData(StoragePathState.PRESENT))
        assertFalse(storagePathMayContainData(StoragePathState.MISSING))
        assertTrue(storagePathMayContainData(StoragePathState.UNAVAILABLE))
    }

    @Test
    fun staleRetirementMarker_isClearedBeforeChunkIdReuse() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        val store = PersistentAudioChunkStore(root)
        configure(store, 128 * 1024L)
        val nextId = PersistentAudioChunkStore::class.java.getDeclaredField("nextChunkId")
        nextId.isAccessible = true
        nextId.setInt(store, 7)
        val retired = File(root, "retired").apply { mkdirs() }
        val stale = File(retired, "7").apply { writeText("v1|7|1|8000|1|PCM_16") }

        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()
        assertFalse(stale.exists())
        store.close()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun staleRetirementMarkerRemovalSyncFailure_blocksIdReuseUntilRetryBarrier() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        var retiredSyncs = 0
        var failRetiredSync = true
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            directorySync = { directory ->
                if (directory.name == "retired") {
                    retiredSyncs++
                    if (failRetiredSync && retiredSyncs == 1) {
                        throw IOException("Injected stale-marker removal sync failure")
                    }
                }
            },
        )
        configure(store, 128 * 1024L)
        val nextId = PersistentAudioChunkStore::class.java.getDeclaredField("nextChunkId")
        nextId.isAccessible = true
        nextId.setInt(store, 7)
        val retired = File(root, "retired").apply { mkdirs() }
        val stale = File(retired, "7").apply { writeText("v1|7|1|8000|1|PCM_16") }

        val failure = assertThrows(IOException::class.java) {
            store.append(expected, 0, expected.size)
        }
        assertTrue(failure.message?.contains("durably clear stale retirement marker") == true)
        assertFalse(stale.exists())
        assertFalse(File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "7").exists())
        assertEquals(1, retiredSyncs)

        failRetiredSync = false
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        assertEquals(2, retiredSyncs)
        store.sealActiveChunk()
        assertArrayEquals(expected, readAll(store))
        store.close()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun closeFlushesStaleRetirementMarkerRemovalBarrierBeforeIdOwnerDisappears() = withStoreRoot { root ->
        val expected = pcmBytes(4_096)
        var retiredSyncs = 0
        var failRetiredSync = true
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            directorySync = { directory ->
                if (directory.name == "retired") {
                    retiredSyncs++
                    if (failRetiredSync && retiredSyncs == 1) {
                        throw IOException("Injected stale-marker removal sync failure")
                    }
                }
            },
        )
        configure(store, 128 * 1024L)
        val nextId = PersistentAudioChunkStore::class.java.getDeclaredField("nextChunkId")
        nextId.isAccessible = true
        nextId.setInt(store, 7)
        File(root, "retired").apply { mkdirs() }
            .resolve("7")
            .writeText("v1|7|1|8000|1|PCM_16")

        assertThrows(IOException::class.java) {
            store.append(expected, 0, expected.size)
        }
        assertEquals(1, retiredSyncs)

        failRetiredSync = false
        store.close()
        assertEquals(2, retiredSyncs)

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertEquals(expected.size, reopened.append(expected, 0, expected.size))
            reopened.sealActiveChunk()
            assertArrayEquals(expected, readAll(reopened))
        }
    }

    @Test
    fun retiredChunk_waitsForEveryConcurrentReadLeaseBeforeDeletion() = withStoreRoot { root ->
        val expected = pcmBytes(32_000)
        val store = PersistentAudioChunkStore(root)
        configure(store, 128 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()
        val duration = store.durationSeconds()
        val first = requireNotNull(store.acquireRange(0.0, duration))
        val second = requireNotNull(store.acquireRange(0.0, duration))

        store.clear()
        assertFalse(store.hasData())
        first.close()
        assertArrayEquals(expected, readLease(second))
        second.close()
        store.close()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertFalse(reopened.hasData())
        }
    }

    @Test
    fun retiredLeaseChunk_preservesChangedPathBeforeDelayedDeletion() = withStoreRoot { root ->
        val expected = pcmBytes(32_000)
        val replacement = ByteArray(257) { index -> ((index * 31 + 5) and 0xff).toByte() }
        val store = PersistentAudioChunkStore(root)
        configure(store, 128 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()
        val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))

        store.clear()
        assertFalse(store.hasData())
        assertArrayEquals(expected, readLease(lease))
        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        val marker = File(root, "retired/0")
        assertTrue(chunk.isFile)
        assertTrue(marker.isFile)

        chunk.writeBytes(replacement)
        lease.close()

        assertFalse(chunk.exists())
        assertFalse(marker.exists())
        val preserved = File(root, "preserved").listFiles().orEmpty()
            .single { ".retired-changed" in it.name }
        assertArrayEquals(replacement, preserved.readBytes())
        store.close()
    }

    @Test
    fun retiredLeaseChunk_preservesByteIdenticalReplacementObjectBeforeDelayedDeletion() {
        for (deferred in listOf(false, true)) withStoreRoot { root ->
            PersistentAudioChunkStore(root).use { store ->
                configure(store, Long.MAX_VALUE)
                val expected = pcmBytes(160)
                assertEquals(expected.size, store.append(expected, 0, expected.size))
                store.sealActiveChunk()
                if (deferred) store.enableDeferredRetentionCleanup()
                val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
                try {
                    store.clear()
                    val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
                    val originalBytes = chunk.readBytes()
                    val originalIdentity = resolveFileIdentity(chunk)
                    // Keep the original inode allocated: an unlink/recreate fixture could reuse it.
                    val original = File(root, "original-retired-object")
                    Files.move(chunk.toPath(), original.toPath())
                    chunk.writeBytes(originalBytes)
                    assertFalse(sameFileObjectAcrossRename(originalIdentity, resolveFileIdentity(chunk)))

                    lease.close()
                    if (deferred) assertTrue(store.performRetentionMaintenanceStep().progressed)

                    assertFalse(store.hasData())
                    assertArrayEquals(originalBytes, original.readBytes())
                    assertTrue(
                        "Equal bytes do not authorize deleting a replacement object (deferred=$deferred)",
                        (chunk.isFile && chunk.readBytes().contentEquals(originalBytes)) ||
                            File(root, "preserved").listFiles().orEmpty().any {
                                it.readBytes().contentEquals(originalBytes)
                            },
                    )
                } finally {
                    lease.close()
                }
            }
        }
    }

    @Test
    fun deferredRetirement_preservesByteIdenticalReplacementBeforeAndAfterRecovery() {
        for (replaceBeforeRecovery in listOf(true, false)) withStoreRoot { root ->
            val crashed = PersistentAudioChunkStore(root)
            configure(crashed, Long.MAX_VALUE)
            val pcm = pcmBytes(160)
            assertEquals(pcm.size, crashed.append(pcm, 0, pcm.size))
            crashed.sealActiveChunk()
            // This lease dies with the simulated process, without a release callback.
            requireNotNull(crashed.acquireRange(0.0, crashed.durationSeconds()))
            crashed.clear()
            crashed.close()

            val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
            val bytes = chunk.readBytes()
            val originalIdentity = resolveFileIdentity(chunk)
            val original = File(root, "original-retired-object")
            fun replaceObject() {
                Files.move(chunk.toPath(), original.toPath())
                chunk.writeBytes(bytes)
                assertFalse(sameFileObjectAcrossRename(originalIdentity, resolveFileIdentity(chunk)))
            }
            if (replaceBeforeRecovery) replaceObject()
            PersistentAudioChunkStore(root).use { recovered ->
                recovered.configure(RetentionMode.SIZE, Long.MAX_VALUE, 8_000, 1, deferRetentionCleanup = true)
                assertFalse(recovered.hasData())
                if (!replaceBeforeRecovery) {
                    assertTrue(recovered.retentionMaintenanceNeeded())
                    replaceObject()
                    assertTrue(recovered.performRetentionMaintenanceStep().progressed)
                }
                assertArrayEquals(bytes, original.readBytes())
                assertTrue(
                    "Recovered retirement must keep its original object authority (before=$replaceBeforeRecovery)",
                    (chunk.isFile && chunk.readBytes().contentEquals(bytes)) ||
                        File(root, "preserved").listFiles().orEmpty().any { it.readBytes().contentEquals(bytes) },
                )
            }
        }
    }

    @Test
    fun retirementIdentity_survivesFailedMarkerBarrierWithoutRebindingReplacement() {
        for (replaceObject in listOf(false, true)) withStoreRoot { root ->
            var failMarkerSync = false
            PersistentAudioChunkStore(root, directorySync = { directory ->
                if (failMarkerSync && directory.name == "retired") throw IOException("Injected marker barrier failure")
            }).use { store ->
                configure(store, Long.MAX_VALUE)
                val pcm = pcmBytes(160)
                assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                store.sealActiveChunk()
                val chunk = File(root, "$BUFFER_CHUNKS_FOLDER_NAME/0")
                val bytes = chunk.readBytes()
                val originalIdentity = resolveFileIdentity(chunk)
                failMarkerSync = true
                assertThrows(IOException::class.java) { store.clear() }
                assertFalse(store.hasData())
                assertTrue(File(root, "retired/0").isFile)
                assertArrayEquals(bytes, chunk.readBytes())
                if (replaceObject) {
                    Files.move(chunk.toPath(), File(root, "original-retired-object").toPath())
                    chunk.writeBytes(bytes)
                    assertFalse(sameFileObjectAcrossRename(originalIdentity, resolveFileIdentity(chunk)))
                }
                failMarkerSync = false
                store.checkpoint()
                assertFalse(chunk.exists())
                assertFalse(File(root, "retired/0").exists())
                val preserved = File(root, "preserved").listFiles().orEmpty()
                if (replaceObject) {
                    assertTrue("Barrier retry rebound deletion to a replacement", preserved.any {
                        it.readBytes().contentEquals(bytes)
                    })
                } else {
                    assertTrue("Unchanged original lost its retirement authority", preserved.isEmpty())
                }
            }
        }
    }

    @Test
    fun legacyRetirementMarkers_preserveNumericAndHiddenChunksWithoutObjectAuthority() {
        for (version in listOf("v1", "v2")) {
            for (deferred in listOf(false, true)) {
                for (hiddenClaim in listOf(false, true)) withStoreRoot { root ->
                    val crashed = PersistentAudioChunkStore(root)
                    configure(crashed, Long.MAX_VALUE)
                    val pcm = pcmBytes(160)
                    assertEquals(pcm.size, crashed.append(pcm, 0, pcm.size))
                    crashed.sealActiveChunk()
                    requireNotNull(crashed.acquireRange(0.0, crashed.durationSeconds())) // Abandoned on process death.
                    crashed.clear()
                    crashed.close()
                    val marker = File(root, "retired/0")
                    val fields = marker.readText().split('|').take(6).toMutableList()
                    fields[0] = version
                    if (version == "v1") fields[5] = PcmSampleFormat.PCM_16.name
                    marker.writeText(fields.joinToString("|"))
                    val chunk = File(root, "$BUFFER_CHUNKS_FOLDER_NAME/0")
                    val bytes = chunk.readBytes()
                    if (hiddenClaim) Files.move(chunk.toPath(), File(chunk.parentFile,
                        ".reverb-retired-delete-${java.util.UUID.randomUUID()}.pending").toPath())

                    PersistentAudioChunkStore(root).use { recovered ->
                        recovered.configure(RetentionMode.SIZE, Long.MAX_VALUE, 8_000, 1,
                            deferRetentionCleanup = deferred)
                        assertFalse(recovered.hasData())
                        assertFalse(recovered.retentionMaintenanceNeeded())
                        assertFalse(marker.exists())
                        assertTrue("Legacy $version retirement lost bytes (deferred=$deferred, hidden=$hiddenClaim)",
                            File(root, "preserved").listFiles().orEmpty().any { it.readBytes().contentEquals(bytes) })
                    }
                }
            }
        }
    }

    @Test
    fun preservation_neverDeletesSourceReplacedAtPreservationCommit() = withStoreRoot { root ->
        val expected = pcmBytes(32_000)
        val firstReplacement = ByteArray(257) { index -> ((index * 31 + 5) and 0xff).toByte() }
        val lateReplacement = ByteArray(263) { index -> ((index * 37 + 9) and 0xff).toByte() }
        var chunk: File? = null
        var replaceAfterPreservedSync = false
        var replacementInjected = false
        val store = PersistentAudioChunkStore(
            rootDirectory = root,
            directorySync = { directory ->
                if (
                    replaceAfterPreservedSync && !replacementInjected &&
                    directory.name == "preserved"
                ) {
                    requireNotNull(chunk).writeBytes(lateReplacement)
                    replacementInjected = true
                }
            },
        )
        configure(store, 128 * 1024L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()
        val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))

        store.clear()
        assertArrayEquals(expected, readLease(lease))
        chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        val marker = File(root, "retired/0")
        requireNotNull(chunk).writeBytes(firstReplacement)
        replaceAfterPreservedSync = true

        lease.close()

        assertTrue(replacementInjected)
        assertFalse(marker.exists())
        val preserved = File(root, "preserved").listFiles().orEmpty()
        val firstPreserved = preserved.single { ".retired-changed" in it.name }
        assertArrayEquals(firstReplacement, firstPreserved.readBytes())
        assertTrue(
            (requireNotNull(chunk).isFile && requireNotNull(chunk).readBytes().contentEquals(lateReplacement)) ||
            preserved.any { file ->
                ".preserve-race-" in file.name && file.readBytes().contentEquals(lateReplacement)
            },
        )

        replaceAfterPreservedSync = false
        store.close()
    }

    @Test
    fun loopingExplicitShrink_retainsExactNewestBytesAfterBoundaryLeaseReleases() = withStoreRoot { root ->
        val expected = pcmBytes(30_000)
        val store = PersistentAudioChunkStore(root, overwriteOldest = true)
        configure(store, 131_072L)
        assertEquals(expected.size, store.append(expected, 0, expected.size))
        store.sealActiveChunk()
        val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))

        configure(store, 10_000L)
        assertTrue(store.countFilledBytes() >= 10_000L)
        assertArrayEquals(expected, readLease(lease))
        lease.close()

        assertEquals(10_000L, store.countFilledBytes())
        assertArrayEquals(expected.copyOfRange(expected.size - 10_000, expected.size), readAll(store))
        store.close()

        PersistentAudioChunkStore(root, overwriteOldest = true).use { reopened ->
            configure(reopened, 10_000L)
            assertEquals(10_000L, reopened.countFilledBytes())
            assertArrayEquals(expected.copyOfRange(expected.size - 10_000, expected.size), readAll(reopened))
        }
    }

    @Test
    fun loopingExplicitTimeShrink_retainsExactNewestFrameWindowAcrossRestart() = withStoreRoot { root ->
        val expected = pcmBytes(40_000) // 2.5 s at 8 kHz mono PCM16.
        PersistentAudioChunkStore(root, overwriteOldest = true).use { store ->
            configureTime(store, 10L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
            configureTime(store, 1L)
            assertEquals(16_000L, store.countFilledBytes())
            assertEquals(1.0, store.durationSeconds(), 0.000_001)
            assertArrayEquals(expected.copyOfRange(expected.size - 16_000, expected.size), readAll(store))
        }

        PersistentAudioChunkStore(root, overwriteOldest = true).use { reopened ->
            configureTime(reopened, 1L)
            assertEquals(16_000L, reopened.countFilledBytes())
            assertArrayEquals(expected.copyOfRange(expected.size - 16_000, expected.size), readAll(reopened))
        }
    }

    @Test
    fun randomizedOneShotRetention_restartsAndResizesMatchByteModel() = withStoreRoot { root ->
        val random = Random(0x5eedL)
        var capacity = 16_384L
        var expected = byteArrayOf()
        var store = PersistentAudioChunkStore(root, overwriteOldest = false)
        configure(store, capacity)
        try {
            expected = pcmBytes(32)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            configure(store, 0L)
            assertArrayEquals("Off must preserve retained history", expected, readAllOrEmpty(store))
            configure(store, capacity)
            repeat(160) { iteration ->
                when (random.nextInt(5)) {
                    0, 1, 2 -> {
                        val count = (1 + random.nextInt(2_048)) * 2
                        val bytes = ByteArray(count) { random.nextInt(256).toByte() }
                        val writable = (capacity - expected.size.toLong()).coerceAtLeast(0L)
                            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        val expectedWritten = minOf(count, writable) - minOf(count, writable) % 2
                        val actual = store.append(bytes, 0, bytes.size)
                        assertEquals("append at iteration $iteration", expectedWritten, actual)
                        if (actual > 0) expected += bytes.copyOf(actual)
                    }
                    3 -> {
                        capacity = (random.nextInt(8_193) * 2).toLong()
                        configure(store, capacity)
                        if (capacity > 0L && expected.size.toLong() > capacity) {
                            expected = expected.copyOf(capacity.toInt())
                        }
                    }
                    else -> {
                        store.close()
                        store = PersistentAudioChunkStore(root, overwriteOldest = false)
                        configure(store, capacity)
                    }
                }
                assertArrayEquals("timeline mismatch at iteration $iteration", expected, readAllOrEmpty(store))
            }
        } finally {
            store.close()
        }

        PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
            configure(reopened, capacity)
            assertArrayEquals(expected, readAllOrEmpty(reopened))
        }
    }

    @Test
    fun randomizedLoopingRetention_isAlwaysAnExactRecentSuffixAcrossRestarts() = withStoreRoot { root ->
        val random = Random(0x10_0f_1aL)
        var capacity = 8_192L
        val completeHistory = ByteArrayOutputStream()
        var store = PersistentAudioChunkStore(root, overwriteOldest = true)
        configure(store, capacity)
        try {
            repeat(220) { iteration ->
                var expectedAfterTransition: ByteArray? = null
                var appended = false
                when (random.nextInt(6)) {
                    0, 1, 2, 3 -> {
                        val count = (1 + random.nextInt(2_048)) * 2
                        val bytes = ByteArray(count) { random.nextInt(256).toByte() }
                        assertEquals("looping append at $iteration", count, store.append(bytes, 0, count))
                        completeHistory.write(bytes)
                        appended = true
                    }
                    4 -> {
                        val retainedBeforeResize = readAllOrEmpty(store)
                        capacity = ((256 + random.nextInt(8_000)) * 2).toLong()
                        val expectedSize = minOf(capacity, retainedBeforeResize.size.toLong()).toInt()
                        expectedAfterTransition = retainedBeforeResize.copyOfRange(
                            retainedBeforeResize.size - expectedSize,
                            retainedBeforeResize.size,
                        )
                        configure(store, capacity)
                    }
                    else -> {
                        expectedAfterTransition = readAllOrEmpty(store)
                        store.close()
                        store = PersistentAudioChunkStore(root, overwriteOldest = true)
                        configure(store, capacity)
                    }
                }

                val observed = readAllOrEmpty(store)
                if (appended) assertTrue("accepted append lost all history at $iteration", observed.isNotEmpty())
                assertTrue("capacity exceeded at $iteration", observed.size.toLong() <= capacity)
                val all = completeHistory.toByteArray()
                assertTrue("retained data is not a suffix at $iteration", all.endsWithBytes(observed))
                expectedAfterTransition?.let { expected ->
                    assertArrayEquals("resize or restart changed retained bytes at $iteration", expected, observed)
                }
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun loopingRetentionShrink_neverRetiresCorruptedFinalizedChunk() = withStoreRoot { root ->
        val first = pcmBytes(8_192)
        val second = ByteArray(8_192) { index -> ((index * 37 + 11) and 0xff).toByte() }
        PersistentAudioChunkStore(root, overwriteOldest = true).use { store ->
            configure(store, 64 * 1024L)
            assertEquals(first.size, store.append(first, 0, first.size))
            store.sealActiveChunk()
            assertEquals(second.size, store.append(second, 0, second.size))
            store.sealActiveChunk()
        }
        val firstChunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        RandomAccessFile(firstChunk, "rw").use { file ->
            file.seek(128L + 137L)
            val original = file.read()
            file.seek(128L + 137L)
            file.write(original xor 0x40)
            file.fd.sync()
        }
        val corruptedBytes = firstChunk.readBytes()

        PersistentAudioChunkStore(root, overwriteOldest = true).use { reopened ->
            assertThrows(IOException::class.java) { configure(reopened, second.size.toLong()) }
        }
        assertTrue(firstChunk.isFile)
        assertArrayEquals(corruptedBytes, firstChunk.readBytes())
    }

    @Test
    fun oneShotRetentionShrink_neverRetiresCorruptedFinalizedTailChunk() = withStoreRoot { root ->
        val first = pcmBytes(8_192)
        val second = ByteArray(8_192) { index -> ((index * 41 + 23) and 0xff).toByte() }
        PersistentAudioChunkStore(root, overwriteOldest = false).use { store ->
            configure(store, 64 * 1024L)
            assertEquals(first.size, store.append(first, 0, first.size))
            store.sealActiveChunk()
            assertEquals(second.size, store.append(second, 0, second.size))
            store.sealActiveChunk()
        }
        val chunkFiles = File(root, BUFFER_CHUNKS_FOLDER_NAME).listFiles().orEmpty()
            .filter { it.name.toUIntOrNull() != null }
            .sortedBy { it.name.toUInt() }
        val secondChunk = requireNotNull(chunkFiles.lastOrNull())
        RandomAccessFile(secondChunk, "rw").use { file ->
            file.seek(128L + 311L)
            val original = file.read()
            file.seek(128L + 311L)
            file.write(original xor 0x10)
            file.fd.sync()
        }
        val corruptedBytes = secondChunk.readBytes()

        PersistentAudioChunkStore(root, overwriteOldest = false).use { reopened ->
            val beforeShrink = requireNotNull(reopened.peekSnapshot())
            assertTrue(beforeShrink.chunkCount >= 2)
            assertEquals((first.size + second.size).toLong(), beforeShrink.filledBytes)
            assertThrows(IOException::class.java) { readAll(reopened) }
            assertThrows(IOException::class.java) { configure(reopened, first.size.toLong()) }
        }
        assertTrue(secondChunk.isFile)
        assertArrayEquals(corruptedBytes, secondChunk.readBytes())
    }

    @Test
    fun loopingRetentionBoundaryTrim_neverRecertifiesCorruptedFinalizedChunk() {
        // The first 2,000 payload bytes will be dropped. Corruption on either side
        // must prevent publication, even when all of the retained PCM looks valid.
        for (corruptOffset in listOf(1999L, 2000L)) withStoreRoot { root ->
            checkCorruptLoopingBoundary(root, corruptOffset)
        }
    }

    private fun checkCorruptLoopingBoundary(root: File, corruptOffset: Long) {
        val expected = pcmBytes(16_000)
        PersistentAudioChunkStore(root, overwriteOldest = true).use { store ->
            configure(store, 64 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }
        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        RandomAccessFile(chunk, "rw").use { file ->
            file.seek(128L + corruptOffset)
            val original = file.read()
            file.seek(128L + corruptOffset)
            file.write(original xor 0x20)
            file.fd.sync()
        }
        val corruptedBytes = chunk.readBytes()

        PersistentAudioChunkStore(root, overwriteOldest = true).use { reopened ->
            // The oldest 4 KiB chunk spans the trim boundary.
            assertThrows(IOException::class.java) { configure(reopened, 14_000L) }
        }
        assertTrue(chunk.isFile)
        assertArrayEquals(corruptedBytes, chunk.readBytes())
    }

    @Test
    fun explicitClear_stillDeletesCorruptedFinalizedChunk() = withStoreRoot { root ->
        val expected = pcmBytes(8_192)
        PersistentAudioChunkStore(root, overwriteOldest = true).use { store ->
            configure(store, 64 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
        }
        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        RandomAccessFile(chunk, "rw").use { file ->
            file.seek(file.length() - 1L)
            val original = file.read()
            file.seek(file.length() - 1L)
            file.write(original xor 0x01)
            file.fd.sync()
        }

        PersistentAudioChunkStore(root, overwriteOldest = true).use { reopened ->
            configure(reopened, 64 * 1024L)
            reopened.clear()
            assertFalse(reopened.hasData())
        }
        assertFalse(chunk.exists())
    }

    @Test
    fun checksumCorruption_isDetectedWithoutDeletingTheOnlyChunk() = withStoreRoot { root ->
        val expected = pcmBytes(16_000)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 128 * 1024L)
            store.append(expected, 0, expected.size)
            store.sealActiveChunk()
        }
        val chunk = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), "0")
        RandomAccessFile(chunk, "rw").use { file ->
            file.seek(file.length() - 1L)
            val original = file.read()
            file.seek(file.length() - 1L)
            file.write(original xor 0x01)
            file.fd.sync()
        }
        val corruptedBytes = chunk.readBytes()

        PersistentAudioChunkStore(root).use { reopened ->
            configure(reopened, 128 * 1024L)
            assertThrows(IOException::class.java) { readAll(reopened) }
        }
        assertTrue(chunk.isFile)
        assertArrayEquals(corruptedBytes, chunk.readBytes())
    }

    @Test
    fun waveformSampling_isBoundedReadOnlyAndDetectsSignal() = withStoreRoot { root ->
        val expected = pcmBytes(96_000)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 128 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
            val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
            try {
                val published = ArrayList<Int>()
                val envelope = lease.sampleWaveformEnvelopeProgressive(64) { index, _ ->
                    published += index
                    true
                }
                assertEquals((0 until 64).toList(), published)
                assertEquals(64, envelope.size)
                assertTrue(envelope.all { it in 0f..1f })
                assertTrue(envelope.any { it > 0.05f })
                assertTrue(envelope.distinct().size > 1)
                val shaped = lease.sampleWaveformEnvelopeProgressive(64, shaped = true) { index, value ->
                    val expected = ((envelope[index] - 0.00008f) * 3.6f).coerceIn(0f, 1f).pow(0.28f)
                    assertEquals(expected, value, 1e-7f)
                    index < 17
                }
                assertTrue(shaped.drop(18).all { it == 0f })
            } finally {
                lease.close()
            }
            assertArrayEquals(expected, readAll(store))
        }
    }

    @Test
    fun waveformSampling_surfacesTerminalReaderCloseFailureWithoutRetry() = withStoreRoot { root ->
        val expectedBytes = pcmBytes(24_000)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 128 * 1024L)
            assertEquals(expectedBytes.size, store.append(expectedBytes, 0, expectedBytes.size))
            store.sealActiveChunk()
            val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
            val closeFailure = IOException("Injected waveform reader close failure")
            var closeAttempts = 0
            try {
                val thrown = assertThrows(IOException::class.java) {
                    lease.sampleWaveformEnvelopeProgressive(
                        bucketCount = 16,
                        accessCloser = { access ->
                            closeAttempts++
                            access.close()
                            throw closeFailure
                        },
                    ) { _, _ -> true }
                }
                assertSame(closeFailure, thrown)
                assertEquals(1, closeAttempts)
            } finally {
                lease.close()
            }
            assertArrayEquals(expectedBytes, readAll(store))
        }
    }

    @Test
    fun waveformSampling_preservesReadFailureAndSuppressesTerminalCloseFailure() = withStoreRoot { root ->
        val expectedBytes = pcmBytes(24_000)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 128 * 1024L)
            assertEquals(expectedBytes.size, store.append(expectedBytes, 0, expectedBytes.size))
            store.sealActiveChunk()
            val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
            val readFailure = IOException("Injected waveform read failure")
            val closeFailure = IOException("Injected waveform reader close failure")
            var closeAttempts = 0
            try {
                val thrown = assertThrows(IOException::class.java) {
                    lease.sampleWaveformEnvelopeProgressive(
                        bucketCount = 16,
                        accessFactory = { file ->
                            object : RandomAccessFile(file, "r") {
                                override fun seek(pos: Long) {
                                    throw readFailure
                                }
                            }
                        },
                        accessCloser = { access ->
                            closeAttempts++
                            access.close()
                            throw closeFailure
                        },
                    ) { _, _ -> true }
                }
                assertSame(readFailure, thrown)
                assertEquals(listOf(closeFailure), readFailure.suppressed.toList())
                assertEquals(1, closeAttempts)
            } finally {
                lease.close()
            }
            assertArrayEquals(expectedBytes, readAll(store))
        }
    }

    @Test
    fun waveformSampling_canStopAtPublishedFrontier() = withStoreRoot { root ->
        val expected = pcmBytes(96_000)
        PersistentAudioChunkStore(root).use { store ->
            configure(store, 128 * 1024L)
            assertEquals(expected.size, store.append(expected, 0, expected.size))
            store.sealActiveChunk()
            val lease = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
            try {
                val published = ArrayList<Int>()
                lease.sampleWaveformEnvelopeProgressive(64) { index, _ ->
                    published += index
                    index < 11
                }
                assertEquals((0..11).toList(), published)
            } finally {
                lease.close()
            }
            assertArrayEquals(expected, readAll(store))
        }
    }

    private fun assertActiveAccessCloseFailure(error: IOException) {
        assertTrue(
            error.message?.contains("Injected active access close failure") == true ||
                error.suppressed.any { it.message?.contains("Injected active access close failure") == true },
        )
    }

    private fun configure(store: PersistentAudioChunkStore, retentionBytes: Long) {
        store.configure(
            requestedRetentionMode = RetentionMode.SIZE,
            requestedRetentionValue = retentionBytes,
            requestedSampleRate = 8_000,
            requestedChannelCount = 1,
            sampleFormat = PcmSampleFormat.PCM_16,
        )
    }

    private fun configureTime(store: PersistentAudioChunkStore, retentionSeconds: Long) {
        store.configure(
            requestedRetentionMode = RetentionMode.TIME,
            requestedRetentionValue = retentionSeconds,
            requestedSampleRate = 8_000,
            requestedChannelCount = 1,
            sampleFormat = PcmSampleFormat.PCM_16,
        )
    }

    /** Each full index publication advances the on-disk generation on one of the two files. */
    private fun latestIndex(root: File): Pair<Long, Int> = listOf(BUFFER_INDEX_A_FILE_NAME, BUFFER_INDEX_B_FILE_NAME)
        .mapNotNull { name ->
            val file = File(root, name)
            if (!file.isFile) return@mapNotNull null
            val header = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            header.getLong(8) to header.getInt(20)
        }
        .maxBy { it.first }

    private fun readAllOrEmpty(store: PersistentAudioChunkStore): ByteArray {
        if (!store.hasData()) return byteArrayOf()
        return readAll(store)
    }

    private fun readAll(store: PersistentAudioChunkStore): ByteArray {
        val duration = store.durationSeconds()
        val lease = requireNotNull(store.acquireRange(0.0, duration))
        return lease.use(::readLease)
    }

    private fun readLease(lease: PersistentAudioChunkStore.RangeLease): ByteArray =
        readStoreTestPcm16Mono8Khz(lease)

    private fun ByteArray.endsWithBytes(suffix: ByteArray): Boolean {
        if (suffix.size > size) return false
        val start = size - suffix.size
        for (index in suffix.indices) {
            if (this[start + index] != suffix[index]) return false
        }
        return true
    }

    private fun replaceActiveAccessWithPartialWriteFailure(
        store: PersistentAudioChunkStore,
        bytesBeforeFailure: Int,
    ) {
        require(bytesBeforeFailure > 0)
        val recordField = PersistentAudioChunkStore::class.java.getDeclaredField("activeRecord")
        recordField.isAccessible = true
        val record = requireNotNull(recordField.get(store) as? PersistentAudioChunkStore.ChunkRecord)

        val accessField = PersistentAudioChunkStore::class.java.getDeclaredField("activeAccess")
        accessField.isAccessible = true
        val previous = requireNotNull(accessField.get(store) as? RandomAccessFile)
        previous.close()
        val failing = object : RandomAccessFile(record.file, "rw") {
            override fun write(bytes: ByteArray, offset: Int, count: Int) {
                super.write(bytes, offset, minOf(bytesBeforeFailure, count))
                throw IOException("Injected partial append failure")
            }
        }
        failing.seek(record.payloadOffsetBytes + record.payloadBytes)
        accessField.set(store, failing)
    }

    private fun replaceActiveAccessWithFailingClose(store: PersistentAudioChunkStore) {
        val recordField = PersistentAudioChunkStore::class.java.getDeclaredField("activeRecord")
        recordField.isAccessible = true
        val record = requireNotNull(recordField.get(store) as? PersistentAudioChunkStore.ChunkRecord)

        val accessField = PersistentAudioChunkStore::class.java.getDeclaredField("activeAccess")
        accessField.isAccessible = true
        val previous = requireNotNull(accessField.get(store) as? RandomAccessFile)
        previous.close()
        accessField.set(
            store,
            object : RandomAccessFile(record.file, "rw") {
                override fun close() {
                    super.close()
                    throw IOException("Injected active access close failure")
                }
            },
        )
    }

    private fun simulateAbruptProcessDeathWithoutSync(store: PersistentAudioChunkStore) {
        val field = PersistentAudioChunkStore::class.java.getDeclaredField("activeAccess")
        field.isAccessible = true
        val access = requireNotNull(field.get(store) as? RandomAccessFile)
        access.close()
        field.set(store, null)
    }

    private fun simulateProcessDeath(store: PersistentAudioChunkStore) {
        val field = PersistentAudioChunkStore::class.java.getDeclaredField("activeAccess")
        field.isAccessible = true
        val access = requireNotNull(field.get(store) as? RandomAccessFile)
        access.fd.sync()
        access.close()
        field.set(store, null)
    }

    private fun pcmBytes(size: Int): ByteArray {
        require(size % 2 == 0)
        return ByteArray(size) { index -> ((index * 29 + index / 17 + 7) and 0xff).toByte() }
    }

    private inline fun withStoreRoot(block: (File) -> Unit) =
        withTestDirectory("build/tmp/durability-tests", "store-", block)
}
