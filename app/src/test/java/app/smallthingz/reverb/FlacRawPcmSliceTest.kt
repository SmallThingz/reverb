package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.RandomAccessFile
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [FlacRawExtractorShadow::class])
class FlacRawPcmSliceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun seekAndRetainedBlockBorrowTheOriginalArrayAtExactFrameOffsets() {
        val file = folder.newFile()
        val streamInfo = ByteBuffer.allocate(34).apply {
            putShort(16)
            putShort(16)
            putLong(10, (8_000L shl 44) or (1L shl 41) or (15L shl 36) or 32L)
        }
        file.writeBytes(byteArrayOf(102, 76, 97, 67, -128, 0, 0, 34) + streamInfo.array())
        val original = ByteArray(32 * 4) { (it * 47 + 13).toByte() }
        FlacRawExtractorShadow.sampleRate = 8_000
        FlacRawExtractorShadow.original = original
        FlacRawExtractorShadow.extractorArray = null
        FlacRawExtractorShadow.releases = 0

        RandomAccessFile(file, "r").use { source ->
            FlacPcmDecoder(source.channel, RecordingReadCleanup.Propagate).use { decoder ->
                fun assertRead(first: Long, count: Long, expectedOffset: Int) {
                    var calls = 0
                    decoder.readFrames(first, count) { bytes, offset, length ->
                        calls++
                        assertSame(FlacRawExtractorShadow.extractorArray, bytes)
                        assertEquals(expectedOffset, offset)
                        assertEquals(count * 4, length.toLong())
                        val firstByte = first.toInt() * 4
                        assertArrayEquals(original.copyOfRange(firstByte, firstByte + length),
                            bytes.copyOfRange(offset, offset + length))
                    }
                    assertEquals(1, calls)
                }

                assertRead(18L, 3L, 8)
                assertEquals(1L, decoder.rawBlockDecodeCount)
                assertTrue(decoder.hasRetainedRawFrames(21L, 2L))
                assertRead(21L, 2L, 20)
                assertEquals(1L, decoder.rawBlockDecodeCount)
                assertRead(2L, 1L, 8)
                assertEquals(2L, decoder.rawBlockDecodeCount)
            }
            assertEquals(1, FlacRawExtractorShadow.releases)
            assertTrue(source.channel.isOpen)
        }
    }

    @Test fun displayedEofKeepsEveryDecodedFlacFrameAcrossRepeatedTrimPlans() {
        for (rate in listOf(44_100, 48_000)) for (frames in listOf(1, 17, 400, 44_145, 48_001)) {
            val original = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(frames) { putInt((it * 0x045d9f3b) xor 0x5a1234ef) }
            }.array()
            var current = original
            repeat(3) { pass ->
                // Model Android's raw FLAC extractor, as in the slice test above. No native encoder.
                val info = ByteBuffer.allocate(34).apply {
                    putShort(16); putShort(16)
                    putLong(10, (rate.toLong() shl 44) or (1L shl 41) or (15L shl 36) or (current.size / 4L))
                    position(18); put(MessageDigest.getInstance("MD5").digest(current))
                }.array()
                val file = folder.newFile()
                file.writeBytes(byteArrayOf(102, 76, 97, 67, -128, 0, 0, 34) + info)
                FlacRawExtractorShadow.sampleRate = rate
                FlacRawExtractorShadow.original = current
                val result = ByteArrayOutputStream()
                var closes = 0
                val writer = object : RecordingAudioWriter {
                    override val totalSampleBytesWritten get() = result.size().toLong()
                    override val totalFileBytesWritten get() = totalSampleBytesWritten
                    override fun write(bytes: ByteArray, offset: Int, count: Int) = result.write(bytes, offset, count)
                    override fun close() { closes++ }
                    override fun verify(context: Context, checkCancelled: () -> Unit): StableOutputFingerprint =
                        error("PCM copy does not publish")
                }
                RandomAccessFile(file, "r").use { source ->
                    val layout = readFlacInfo(source.channel).pcmLayout
                    val displayedEnd = (layout.durationSeconds * 1_000.0).toLong().coerceAtLeast(1L)
                    withAdmittedRecordingConversion(layout, ExportFormat.FLAC, 0L, if (pass == 1) null else displayedEnd,
                        useDisplayedEnd = true) { plan ->
                        assertEquals(frames.toLong(), plan.frameCount)
                        copyRecordingFrames(source.channel, layout, true, plan, writer)
                    }
                }
                assertEquals(1, closes)
                assertArrayEquals(original, result.toByteArray())
                current = result.toByteArray()
            }
        }
    }
}

@Implements(MediaExtractor::class)
class FlacRawExtractorShadow {
    companion object {
        lateinit var original: ByteArray
        var extractorArray: ByteArray? = null
        var releases = 0
        var sampleRate = 8_000
    }

    private var blockFirstFrame = 0

    @Implementation fun __constructor__() = Unit
    @Implementation fun setDataSource(source: MediaDataSource) = Unit
    @Implementation fun getTrackCount(): Int = 1
    @Implementation fun getTrackFormat(index: Int): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, sampleRate, 2)
    @Implementation fun selectTrack(index: Int) = Unit
    @Implementation fun seekTo(timeUs: Long, mode: Int) {
        check(mode == MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        blockFirstFrame = (timeUs * sampleRate / 1_000_000L / 16L).toInt() * 16
    }
    @Implementation fun getSampleTime(): Long = blockFirstFrame * 1_000_000L / sampleRate
    @Implementation fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
        extractorArray = buffer.array()
        buffer.position(offset)
        val count = minOf(64, original.size - blockFirstFrame * 4)
        buffer.put(original, blockFirstFrame * 4, count)
        return count
    }
    @Implementation fun advance(): Boolean {
        blockFirstFrame += 16
        return blockFirstFrame < original.size / 4
    }
    @Implementation fun release() { releases++ }
}
