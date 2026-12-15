package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.IOException
import java.io.RandomAccessFile
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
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
        FlacRawExtractorShadow.channelCount = 2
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

    @Test fun onlyCurrentTrimExitReleasesRawScratchAndColdSeekReturnsTheSameFrames() {
        for (channels in 1..2) {
            val stride = channels * 2
            val stream = ByteBuffer.allocate(34).apply {
                putShort(16); putShort(16)
                putLong(10, (8_000L shl 44) or ((channels - 1L) shl 41) or (15L shl 36) or 32L)
            }
            val file = folder.newFile().apply {
                writeBytes(byteArrayOf(102, 76, 97, 67, -128, 0, 0, 34) + stream.array())
            }
            val original = ByteArray(32 * stride) { (it * 47 + 13).toByte() }
            FlacRawExtractorShadow.channelCount = channels
            FlacRawExtractorShadow.sampleRate = 8_000
            FlacRawExtractorShadow.original = original
            FlacRawExtractorShadow.releases = 0
            RandomAccessFile(file, "r").use { source ->
                val decoder = FlacPcmDecoder(source.channel, RecordingReadCleanup.Propagate)
                val reader = RecordingPcm16Reader(source.channel, { true }, {}, decoder.info.pcmLayout, decoder)
                val controller = TimelineAudioPreviewController()
                fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }
                val pool = field("executor").get(controller) as ThreadPoolExecutor
                val release = CountDownLatch(1)
                try {
                    field("preparedReader").set(controller, reader)
                    fun read() = pool.submit<ByteArray> { reader.readFramesPcm16(18L, 3) }.get(5, TimeUnit.SECONDS)
                    val baseline = read()
                    assertArrayEquals(original.copyOfRange(18 * stride, 21 * stride), baseline)
                    val warm = checkNotNull(FlacRawExtractorShadow.extractorArray)
                    assertEquals(65536 * stride, warm.size)
                    controller.stop()
                    assertArrayEquals(baseline, read())
                    assertEquals(1L, decoder.rawBlockDecodeCount)

                    // Replay an already-taken stale task after the next generation starts.
                    val busy = CountDownLatch(1)
                    pool.execute { busy.countDown(); release.await() }
                    assertTrue(busy.await(5, TimeUnit.SECONDS))
                    repeat(64) {
                        controller.stop(discardTrimScratch = true)
                        assertEquals(1, pool.queue.size)
                    }
                    val stale = checkNotNull(pool.queue.poll())
                    controller.stop()
                    pool.execute(stale)
                    release.countDown()
                    assertArrayEquals(baseline, read())
                    assertSame(warm, FlacRawExtractorShadow.extractorArray)
                    assertEquals(1L, decoder.rawBlockDecodeCount)

                    // An owner that was replaced in the same generation is not ours to clear.
                    val readerField = field("preparedReader")
                    val swapped = CountDownLatch(1)
                    val resume = CountDownLatch(1)
                    try {
                        pool.execute { swapped.countDown(); resume.await() }
                        assertTrue(swapped.await(5, TimeUnit.SECONDS))
                        controller.stop(discardTrimScratch = true)
                        readerField.set(controller, null)
                        resume.countDown()
                        pool.submit {}.get(5, TimeUnit.SECONDS)
                        assertTrue(decoder.hasRetainedRawFrames(18L, 3L))
                    } finally {
                        resume.countDown()
                        readerField.set(controller, reader)
                    }

                    controller.stop(discardTrimScratch = true)
                    pool.submit {}.get(5, TimeUnit.SECONDS)
                    assertFalse(decoder.hasRetainedRawFrames(18L, 3L))
                    assertEquals(0, FlacRawExtractorShadow.releases)
                    assertArrayEquals(baseline, read())
                    assertNotSame(warm, FlacRawExtractorShadow.extractorArray)
                    assertEquals(2L, decoder.rawBlockDecodeCount)
                    assertArrayEquals(baseline, read())
                    assertEquals(2L, decoder.rawBlockDecodeCount)
                } finally {
                    release.countDown()
                    controller.close()
                    assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
                }
                assertEquals(1, FlacRawExtractorShadow.releases)
                assertTrue(source.channel.isOpen)
            }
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
                FlacRawExtractorShadow.channelCount = 2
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

    @Test fun oddRateNonzeroFlacTrimCopiesExactSelectedFramesAndRejectsMissingTail() {
        data class Case(val rate: Int, val frames: Int, val first: Int, val interiorEnd: Int, val timedEnd: Int)
        for (case in listOf(Case(22_051, 445, 154, 418, 441), Case(44_117, 883, 308, 838, 882))) {
            for (channels in 1..2) {
                val frameBytes = channels * 2
                val original = ByteBuffer.allocate(case.frames * frameBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
                    repeat(case.frames) { frame ->
                        repeat(channels) { channel -> putShort((frame * 37 + channel * 9_001 - 16_000).toShort()) }
                    }
                }.array()
                val info = ByteBuffer.allocate(34).apply {
                    putShort(16); putShort(16)
                    putLong(10, (case.rate.toLong() shl 44) or ((channels - 1L) shl 41) or
                        (15L shl 36) or case.frames.toLong())
                    position(18); put(MessageDigest.getInstance("MD5").digest(original))
                }.array()
                val encodedFixture = byteArrayOf(102, 76, 97, 67, -128, 0, 0, 34) + info
                val file = folder.newFile().apply { writeBytes(encodedFixture) }
                for (format in ExportFormat.entries) for ((endMillis, displayed, endFrame) in listOf(
                    Triple(20L, true, case.frames), Triple(19L, true, case.interiorEnd),
                    Triple(20L, false, case.timedEnd),
                )) for (missingTail in listOf(false, true)) {
                    // Raw extractor output only: this does not exercise an Android native codec.
                    FlacRawExtractorShadow.sampleRate = case.rate
                    FlacRawExtractorShadow.channelCount = channels
                    FlacRawExtractorShadow.original = if (missingTail) original.copyOf(original.size - frameBytes) else original
                    FlacRawExtractorShadow.releases = 0
                    val output = ByteArrayOutputStream()
                    var closes = 0
                    val writer = object : RecordingAudioWriter {
                        override val totalSampleBytesWritten get() = output.size().toLong()
                        override val totalFileBytesWritten get() = totalSampleBytesWritten
                        override fun write(bytes: ByteArray, offset: Int, count: Int) = output.write(bytes, offset, count)
                        override fun close() { closes++ }
                        override fun verify(context: Context, checkCancelled: () -> Unit): StableOutputFingerprint =
                            error("PCM copy does not publish")
                    }
                    RandomAccessFile(file, "r").use { source ->
                        val layout = readFlacInfo(source.channel).pcmLayout
                        fun copy() = withAdmittedRecordingConversion(layout, format, 7L, endMillis,
                            maximumOutputFrames = (endFrame - case.first).toLong(), useDisplayedEnd = displayed) { plan ->
                            copyRecordingFrames(source.channel, layout, true, plan, writer)
                        }
                        if (missingTail && endFrame == case.frames) {
                            assertThrows(IOException::class.java) { copy() }
                        } else {
                            copy()
                            assertEquals((endFrame - case.first) * channels * 2, output.size())
                            assertArrayEquals("$case / $channels / $format / $endMillis / $displayed / $missingTail",
                                original.copyOfRange(case.first * frameBytes, endFrame * frameBytes), output.toByteArray())
                        }
                        assertTrue("Decoder must leave its caller's source open", source.channel.isOpen)
                    }
                    assertEquals(1, closes)
                    assertEquals(1, FlacRawExtractorShadow.releases)
                    assertArrayEquals(encodedFixture, file.readBytes())
                }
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
        var channelCount = 2
    }

    private var blockFirstFrame = 0

    @Implementation fun __constructor__() = Unit
    @Implementation fun setDataSource(source: MediaDataSource) = Unit
    @Implementation fun getTrackCount(): Int = 1
    @Implementation fun getTrackFormat(index: Int): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, sampleRate, channelCount)
    @Implementation fun selectTrack(index: Int) = Unit
    @Implementation fun seekTo(timeUs: Long, mode: Int) {
        check(mode == MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        blockFirstFrame = (timeUs * sampleRate / 1_000_000L / 16L).toInt() * 16
    }
    @Implementation fun getSampleTime(): Long = blockFirstFrame * 1_000_000L / sampleRate
    @Implementation fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
        extractorArray = buffer.array()
        buffer.position(offset)
        val frameBytes = channelCount * 2
        val firstByte = blockFirstFrame * frameBytes
        if (firstByte >= original.size) return -1
        val count = minOf(16 * frameBytes, original.size - firstByte)
        buffer.put(original, firstByte, count)
        return count
    }
    @Implementation fun advance(): Boolean {
        blockFirstFrame += 16
        return blockFirstFrame < original.size / (channelCount * 2)
    }
    @Implementation fun release() { releases++ }
}
