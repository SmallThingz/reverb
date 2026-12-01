package app.smallthingz.reverb.bufferedsaveisolated

import android.app.Application
import app.smallthingz.reverb.*
import app.smallthingz.reverb.ReverbService.BufferSlot
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, BufferedSaveRouteShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.bufferedsaveisolated"])
@LooperMode(LooperMode.Mode.PAUSED)
class HistoricalLoopExportTest {
    @Test fun wrappedLoopFullSaveAfterRangeKeepsNewestFrames() = exercise(true)

    @Test fun wrappedLoopFullSaveWithoutRangeKeepsNewestFrames() = exercise(false)

    private fun exercise(rangeFirst: Boolean) = BufferedSaveServiceRouteTest().withFixture { f ->
        // The fixture wrote 17 distinct seconds into a deferred 16-second looping store.
        assertTrue(f.store.performRetentionMaintenanceStep().progressed)
        assertEquals(16.0, f.store.durationSeconds(), 0.0)
        val secondBytes = 8000 * 4
        // Same duration as the loop so that a wrong-slot export can pass a duration check.
        val older = ByteBuffer.allocate(16 * secondBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(16 * 8000) { putInt(-1 - it) }
        }.array()
        PersistentAudioChunkStore(File(f.root, "one-shot"), legacyDirectory = null, overwriteOldest = false).use { oneShot ->
            oneShot.configure(RetentionMode.TIME, 16L, 8000, 2, PcmSampleFormat.PCM_16)
            assertEquals(older.size, oneShot.append(older, 0, older.size))
            ReverbService::class.java.getDeclaredField("oneShotAudioChunkStore")
                .apply { isAccessible = true }.set(f.service, oneShot)
            if (rangeFirst) {
                assertExport(f, BufferSlot.LOOPING, 2f, 5f, f.pcm.copyOfRange(3 * secondBytes, 6 * secondBytes))
            }
            assertExport(f, BufferSlot.LOOPING, 0f, null, f.pcm.copyOfRange(secondBytes, f.pcm.size))
            assertExport(f, BufferSlot.ONE_SHOT, 0f, null, older)
            f.rejectMaterializationAndDrain()
        }
    }

    private fun assertExport(f: BufferedSaveServiceRouteTest.Fixture, slot: BufferSlot,
                             start: Float, end: Float?, expected: ByteArray) {
        var delivered: ReverbService.TimelineSnapshot? = null
        f.service.acquireTimelineSnapshot(slot) { delivered = it }
        f.finishAdmission()
        val snapshot = requireNotNull(delivered)
        val priorJobs = f.receiver.queued.size
        try {
            val range = buildCustomExportRange(snapshot.durationSeconds, start, end ?: snapshot.durationSeconds.toFloat(),
                currentExportConfig(f.context, f.service))
            f.service.dumpRecordingRange(snapshot, range.startSeconds, range.endSeconds, f.receiver, "")
            f.finishAdmission()
        } finally {
            snapshot.close()
        }
        assertTrue(f.receiver.failures.toString(), f.receiver.failures.isEmpty())
        val id = f.receiver.queued.drop(priorJobs).single()
        val job = f.journal.read(id)
        val request = job.request
        assertEquals(ExportFormat.WAV, request.format)
        val file = File(f.root, "$id.wav")
        val target = RecordingOutputTarget(id = file.path, displayName = file.name, mimeType = "audio/wav",
            storageType = RecordingStorageType.FILE, directoryId = f.root.path, startedAtMillis = 1L,
            file = file, staging = true)
        // Use the admitted job and real WAV encoder with host seekable output.
        RandomAccessFile(file, "rw").use { access ->
            val output = object : WavSeekableOutput {
                override fun position(position: Long) = access.seek(position)
                override fun write(buffer: ByteBuffer) = access.channel.write(buffer)
                override fun truncate(size: Long) = access.setLength(size)
                override fun force(metadata: Boolean) = access.channel.force(metadata)
                override fun close() = access.close()
            }
            WavAudioFileWriter(target, request.sampleRate, request.channelCount, request.sampleFormat, output).use { writer ->
                job.source.range.readNormalized(request.sampleRate, request.channelCount, request.sampleFormat,
                    Long.MAX_VALUE) { bytes, offset, count ->
                    writer.write(bytes, offset, count)
                    count
                }
            }
        }
        RandomAccessFile(file, "r").use { input ->
            val layout = readWavPcmLayout(input.channel)
            assertEquals(8000, layout.sampleRate)
            assertEquals(2, layout.channelCount)
            assertEquals(PcmSampleFormat.PCM_16, layout.sampleFormat)
            assertEquals(expected.size / 4L, layout.frameCount)
            input.seek(layout.dataOffsetBytes)
            val actual = ByteArray(expected.size)
            input.readFully(actual)
            fun frame(bytes: ByteArray, offset: Int) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(offset)
            assertEquals("first frame of $slot", frame(expected, 0), frame(actual, 0))
            assertEquals("last frame of $slot", frame(expected, expected.size - 4), frame(actual, actual.size - 4))
            assertArrayEquals(expected, actual)
        }
    }
}
