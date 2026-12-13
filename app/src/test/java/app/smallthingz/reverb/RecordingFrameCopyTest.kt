package app.smallthingz.reverb

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class RecordingFrameCopyTest {
    private class Writer(val events: MutableList<String> = mutableListOf()) : RecordingAudioWriter {
        val bytes = ByteArrayOutputStream()
        var writeFailure: IOException? = null
        var closeFailure: IOException? = null
        override val totalSampleBytesWritten get() = bytes.size().toLong()
        override val totalFileBytesWritten get() = totalSampleBytesWritten
        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            events += "write:$count"
            writeFailure?.let { throw it }
            this.bytes.write(bytes, offset, count)
        }
        override fun close() { events += "close"; closeFailure?.let { throw it } }
        override fun verify(context: Context, checkCancelled: () -> Unit): StableOutputFingerprint =
            error("Copying must not acquire verification/publication authority")
    }

    @Test fun repeatedFullTrimAndCopyKeepEveryFrameAtTheDisplayedEnd() {
        for (rate in listOf(44_100, 48_000)) for (frames in listOf(1, 17, 400, 44_145, 48_001)) {
            val original = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(frames) { putInt((it * 0x045d9f3b) xor 0x5a1234ef) }
            }.array()
            for (format in ExportFormat.entries) {
                var current = original
                repeat(3) { pass ->
                    withSource(current) { source ->
                        val layout = WavPcmLayout(rate, 2, PcmSampleFormat.PCM_16, 0L, current.size.toLong())
                        val displayedEnd = (layout.durationSeconds * 1_000.0).toLong().coerceAtLeast(1L)
                        val plan = if (pass == 1) {
                            withAdmittedRecordingConversion(layout, format, 0L, null) { it }
                        } else if (format == ExportFormat.WAV) {
                            val end = recordingTrimEndFrame(displayedEnd, rate, layout.frameCount, RecordingFrameRounding.NEAREST)
                            withAdmittedRecordingFrameRange(layout, format, 0L, end) { it }
                        } else withAdmittedRecordingConversion(layout, format, 0L, displayedEnd,
                            useDisplayedEnd = true) { it }
                        val writer = Writer()
                        source.inputStream().channel.use { channel ->
                            // Exercise the exact PCM handed to either encoder, without a platform codec.
                            copyRecordingFrames(channel, layout, false, plan, writer)
                        }
                        assertEquals(frames.toLong(), plan.frameCount)
                        assertArrayEquals(original, writer.bytes.toByteArray())
                        assertEquals(1, writer.events.count { it == "close" })
                        assertArrayEquals(current, source.readBytes())
                        current = writer.bytes.toByteArray()
                    }
                }
            }
        }
    }

    @Test fun oddRateDisplayedEofAndInteriorCopyOnlySelectedPayloadAcrossLayouts() {
        // Source bounds are tabulated, not obtained from another trim/conversion route.
        data class Case(val rate: Int, val frames: Int, val first: Int, val interiorEnd: Int, val timedEnd: Int)
        val cases = listOf(Case(22_051, 445, 154, 418, 441), Case(44_117, 883, 308, 838, 882))
        for (case in cases) for (channels in 1..2) for (sampleFormat in PcmSampleFormat.entries) {
            val frameBytes = channels * sampleFormat.bytesPerSample
            val payload = ByteArray(case.frames * frameBytes) { index ->
                ((index * 73) xor (index ushr 3) xor (index ushr 9)).toByte()
            }
            // An odd offset and readable trailing guards catch wrong origin and over-read.
            val prefix = ByteArray(13) { 0x6d }
            val suffix = ByteArray(3 * frameBytes) { 0x37 }
            val original = prefix + payload + suffix
            withSource(original) { source ->
                val layout = WavPcmLayout(case.rate, channels, sampleFormat, 13L, payload.size.toLong())
                val formats = if (sampleFormat == PcmSampleFormat.PCM_FLOAT) listOf(ExportFormat.WAV)
                    else ExportFormat.entries
                for (format in formats) for ((endMillis, displayed, endFrame) in listOf(
                    Triple(20L, true, case.frames), Triple(19L, true, case.interiorEnd),
                    Triple(20L, false, case.timedEnd),
                )) {
                    val selected = payload.copyOfRange(case.first * frameBytes, endFrame * frameBytes)
                    val expected = if (format == ExportFormat.FLAC && sampleFormat == PcmSampleFormat.PCM_8) {
                        // Unsigned PCM8 has a zero low byte and a sign-biased high byte in PCM16.
                        ByteArray(selected.size * 2) { index ->
                            if (index % 2 == 0) 0 else (selected[index / 2].toInt() xor 0x80).toByte()
                        }
                    } else selected
                    val writer = Writer()
                    source.inputStream().channel.use { channel ->
                        withAdmittedRecordingConversion(layout, format, 7L, endMillis,
                            maximumOutputFrames = (endFrame - case.first).toLong(),
                            useDisplayedEnd = displayed) { plan ->
                            copyRecordingFrames(channel, layout, false, plan, writer)
                        }
                        assertTrue("Copy must not close its caller's source", channel.isOpen)
                    }
                    val outputSampleBytes = if (format == ExportFormat.FLAC) 2 else sampleFormat.bytesPerSample
                    assertEquals((endFrame - case.first) * channels * outputSampleBytes, writer.bytes.size())
                    assertArrayEquals("$case / $channels / $sampleFormat / $format / $endMillis / $displayed",
                        expected, writer.bytes.toByteArray())
                    assertEquals(1, writer.events.count { it == "close" })
                    assertArrayEquals(original, source.readBytes())
                }
            }
        }
    }

    @Test fun wavTrimAdmissionChoosesNearestFramesBeforeReadingOrPublishing() {
        val pcm = ByteArray(883 * 4) { (it * 73).toByte() }
        val layout = WavPcmLayout(44_117, 2, PcmSampleFormat.PCM_16, 0, pcm.size.toLong())
        withSource(pcm) { source ->
            source.inputStream().channel.use { channel ->
                for ((until, end) in listOf(19L to 838, 20L to 883)) {
                    // 7ms rounds to 309, not 308. The displayed EOF includes the last frame.
                    val writer = Writer()
                    val count = (end - 309).toLong()
                    assertThrows(RecordingOutputCapacityException::class.java) {
                        layout.admitted(ExportFormat.WAV, WavReader.WAV_TRIM, 7L, until, count - 1)
                    }
                    val plan = layout.admitted(ExportFormat.WAV, WavReader.WAV_TRIM, 7L, until, null)
                    assertEquals(RecordingConversionPlan(309, count, PcmSampleFormat.PCM_16), plan)
                    copyRecordingFrames(channel, layout, false, plan, writer)
                    assertArrayEquals(pcm.copyOfRange(309 * 4, end * 4), writer.bytes.toByteArray())
                    assertEquals(listOf("write:" + count * 4, "close"), writer.events)
                    assertTrue(channel.isOpen)
                }
            }
            assertArrayEquals(pcm, source.readBytes())
        }
    }

    @Test fun actualCopyPreservesSelectedBytesAcrossBufferBoundaryAndFormats() {
        for (format in PcmSampleFormat.entries) for (channels in 1..2) {
            val frameBytes = format.bytesPerSample * channels
            val original = ByteArray(140_003 * frameBytes) { index ->
                ((index * 31) xor (index ushr 7) xor (index ushr 16)).toByte()
            }
            withSource(original) { source ->
                val writer = Writer()
                source.inputStream().channel.use { channel ->
                    copyRecordingFrames(channel, WavPcmLayout(44_100, channels, format, 0, original.size.toLong()),
                        false, RecordingConversionPlan(221, 139_781, format), writer)
                    assertTrue(channel.isOpen)
                }
                assertArrayEquals(original.copyOfRange(221 * frameBytes, 140_002 * frameBytes), writer.bytes.toByteArray())
                assertEquals(1, writer.events.count { it == "close" })
                assertArrayEquals(original, source.readBytes())
            }
        }
    }

    @Test fun pcm8ConversionKeepsUnsignedMidpointAndLittleEndianSamples() {
        withSource(byteArrayOf(0, 127, 128.toByte(), 255.toByte())) { source ->
            val writer = Writer()
            source.inputStream().channel.use { channel ->
                copyRecordingFrames(channel, WavPcmLayout(8_000, 1, PcmSampleFormat.PCM_8, 0, 4),
                    false, RecordingConversionPlan(0, 4, PcmSampleFormat.PCM_16), writer)
            }
            assertArrayEquals(byteArrayOf(0, -128, 0, -1, 0, 0, 0, 127), writer.bytes.toByteArray())
        }
    }

    @Test fun cancellationBeforeWriteAndAfterLastWriteBothCloseWithoutVerification() {
        for (cancelAt in 1..2) withSource(byteArrayOf(1, 2)) { source ->
            val events = mutableListOf<String>()
            val writer = Writer(events)
            val failure = IOException("cancel")
            var checks = 0
            source.inputStream().channel.use { channel ->
                assertSame(failure, assertThrows(IOException::class.java) {
                    copyRecordingFrames(channel, WavPcmLayout(8_000, 1, PcmSampleFormat.PCM_16, 0, 2),
                        false, RecordingConversionPlan(0, 1, PcmSampleFormat.PCM_16), writer) {
                        events += "check"; if (++checks == cancelAt) throw failure
                    }
                })
                assertTrue(channel.isOpen)
            }
            assertEquals(if (cancelAt == 1) listOf("check", "close")
                else listOf("check", "write:2", "check", "close"), events)
        }
    }

    @Test fun writeFailureRemainsPrimaryWhenCloseAlsoFails() {
        withSource(byteArrayOf(1, 2)) { source ->
            val writer = Writer()
            val primary = IOException("write").also { writer.writeFailure = it }
            val cleanup = IOException("close").also { writer.closeFailure = it }
            source.inputStream().channel.use { channel ->
                assertSame(primary, assertThrows(IOException::class.java) {
                    copyRecordingFrames(channel, WavPcmLayout(8_000, 1, PcmSampleFormat.PCM_16, 0, 2),
                        false, RecordingConversionPlan(0, 1, PcmSampleFormat.PCM_16), writer)
                })
            }
            assertArrayEquals(arrayOf(cleanup), primary.suppressed)
            assertEquals(listOf("write:2", "close"), writer.events)
        }
    }

    private fun withSource(bytes: ByteArray, block: (File) -> Unit) {
        val file = File.createTempFile("frame-copy-", ".pcm")
        try { file.writeBytes(bytes); block(file) } finally { file.delete() }
    }
}
