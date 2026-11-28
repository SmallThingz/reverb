package app.smallthingz.reverb

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotExportTrimContinuityTest {
    @Test
    fun childSnapshotReexportAndTrimPreserveEveryFrameAcrossClearAndShortWrites() {
        val root = Files.createTempDirectory("snapshot-export-trim-").toFile()
        try {
            val rate = 44_100
            val frameBytes = 4 // Two PCM16 channels together carry one unique 32-bit frame identity.
            val totalFrames = 40_019
            val firstFrame = 7
            val endFrame = 40_003
            val expected = pcm(firstFrame, endFrame - firstFrame)
            PersistentAudioChunkStore(File(root, "store")).use { store ->
                store.configure(RetentionMode.SIZE, 4096L * frameBytes * 16,
                    rate, 2, PcmSampleFormat.PCM_16)
                val scratch = ByteArray(352 * frameBytes)
                var appended = 0
                while (appended < totalFrames) {
                    val frames = minOf(352, totalFrames - appended)
                    pcm(appended, frames).copyInto(scratch)
                    assertEquals(frames * frameBytes, store.append(scratch, 0, frames * frameBytes))
                    scratch.fill(0x55) // Reusing the capture buffer must not change accepted PCM.
                    appended += frames
                }
                val parent = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
                try {
                    // Fractional endpoints have unambiguous outward rounding on the source clock.
                    requireNotNull(parent.acquireSubRange((firstFrame + 0.25) / rate,
                        (endFrame - 0.25) / rate)).use { child ->
                        parent.close()
                        child.withSealedRange { frozen ->
                            assertTrue("Must cross real chunk boundaries", frozen.segments.size > 2)
                            assertEquals((endFrame - firstFrame).toLong(), frozen.segments.sumOf { it.frameCount })
                            val first = File(root, "first.wav")
                            export(frozen, first, rate, 352 * frameBytes)
                            assertPayload(first, expected)

                            // Retirement and replacement must leave this child's exact source readable.
                            store.configure(RetentionMode.SIZE, 128L * frameBytes * 16,
                                rate, 2, PcmSampleFormat.PCM_16)
                            store.clear()
                            val replacement = pcm(1_000_000, 1000)
                            assertEquals(replacement.size, store.append(replacement, 0, replacement.size))
                            val second = File(root, "second.wav")
                            export(frozen, second, rate, 704 * frameBytes)
                            assertArrayEquals(first.readBytes(), second.readBytes())

                            val trimStart = 221L
                            val trimFrames = (endFrame - firstFrame) - trimStart - 19L
                            val trimmed = File(root, "trimmed.wav")
                            copy(second, trimmed, trimStart, trimFrames)
                            val trimmedExpected = pcm(firstFrame + trimStart.toInt(), trimFrames.toInt())
                            assertPayload(trimmed, trimmedExpected)
                            val copiedAgain = File(root, "trimmed-again.wav")
                            copy(trimmed, copiedAgain, 0L, trimFrames)
                            assertArrayEquals(trimmed.readBytes(), copiedAgain.readBytes())
                            assertPayload(second, expected) // Both copy operations leave their sources intact.
                        }
                    }
                } finally {
                    parent.close()
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun export(range: FrozenPcmRange, file: File, rate: Int, batchBytes: Int) {
        val writer = writer(file, rate)
        var nonzeroOffset = false
        writer.use {
            val result = range.readNormalized(rate, 2, PcmSampleFormat.PCM_16, Long.MAX_VALUE,
                batchBytes) { bytes, offset, count ->
                nonzeroOffset = nonzeroOffset || offset != 0
                writer.write(bytes, offset, count)
                count
            }
            assertEquals(range.segments.sumOf { it.frameCount } * 4L, result.sampleBytes)
            assertEquals(result.sampleBytes, writer.totalSampleBytesWritten)
        }
        assertTrue("Exercise borrowed slices with nonzero offsets", nonzeroOffset)
    }

    private fun copy(source: File, destination: File, firstFrame: Long, frames: Long) {
        RandomAccessFile(source, "r").use { input ->
            val layout = readWavPcmLayout(input.channel)
            withAdmittedRecordingFrameRange(layout, ExportFormat.WAV, firstFrame, frames) { plan ->
                // This is the same PCM copy method used by saved-recording trim/conversion.
                copyRecordingFrames(input.channel, layout, false, plan, writer(destination, layout.sampleRate))
            }
        }
    }

    private fun assertPayload(file: File, expected: ByteArray) {
        RandomAccessFile(file, "r").use { input ->
            val layout = readWavPcmLayout(input.channel)
            assertEquals(expected.size / 4L, layout.frameCount)
            assertEquals(44_100, layout.sampleRate)
            assertEquals(2, layout.channelCount)
            assertEquals(PcmSampleFormat.PCM_16, layout.sampleFormat)
            assertEquals(layout.dataOffsetBytes + expected.size, input.length())
            val actual = ByteArray(expected.size)
            input.seek(layout.dataOffsetBytes)
            input.readFully(actual)
            assertArrayEquals(expected, actual)
        }
    }

    // Odd multiplication is bijective over 32 bits: no repeated 352-frame or chunk-sized blocks.
    private fun pcm(firstFrame: Int, frames: Int): ByteArray =
        ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(frames) { putInt(((firstFrame + it) * 0x045d9f3b) xor 0x5a1234ef) }
        }.array()

    private fun writer(file: File, rate: Int): WavAudioFileWriter {
        val access = RandomAccessFile(file, "rw")
        val output = object : WavSeekableOutput {
            override fun position(position: Long) { access.seek(position) }
            override fun write(buffer: ByteBuffer): Int {
                val limit = buffer.limit()
                buffer.limit(buffer.position() + minOf(7, buffer.remaining()))
                return try { access.channel.write(buffer) } finally { buffer.limit(limit) }
            }
            override fun truncate(size: Long) { access.setLength(size) }
            override fun force(metadata: Boolean) { access.channel.force(metadata) }
            override fun close() { access.close() }
        }
        val target = RecordingOutputTarget(
            id = file.path, displayName = file.name, mimeType = "audio/wav",
            storageType = RecordingStorageType.FILE, directoryId = file.parent,
            startedAtMillis = 1L, file = file, staging = true,
        )
        return WavAudioFileWriter(target, rate, 2, PcmSampleFormat.PCM_16, output)
    }
}
