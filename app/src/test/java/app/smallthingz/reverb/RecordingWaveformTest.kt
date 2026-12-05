package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.WaveformEnvelope
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingWaveformTest {
    @Test
    fun sharedWaveformFindsStereoPeakOutsideBucketCenterAndReusesProbeBuffer() {
        val layout = WavPcmLayout(8_000, 2, PcmSampleFormat.PCM_16, 0L, 9_600L * 4)
        val reads = mutableListOf<Long>()
        var scratchOwner: ByteArray? = null
        val delivered = mutableListOf<Int>()
        val envelope = samplePcmWaveformEnvelopeProgressive(
            layout, RangeWaveformPass.COARSE,
            readPcm = { first, frames, scratch ->
                assertEquals(20, frames)
                if (scratchOwner == null) scratchOwner = scratch else assertSame(scratchOwner, scratch)
                scratch.fill(0)
                // A pulse in the right channel near the end of the first bucket.
                if (70L in first until first + frames) {
                    val offset = (70L - first).toInt() * 4 + 2
                    scratch[offset + 1] = 0x60
                }
                reads += first
            },
            onBucket = { index, _ -> delivered += index; false },
        )
        assertEquals(listOf(15L, 65L), reads)
        assertEquals(listOf(0), delivered)
        assertTrue(envelope[0] > 0f)
        assertTrue(envelope.drop(1).all { it == 0f })
    }

    @Test
    fun sharedWaveformBoundsProbesToOneFrameRecording() {
        val layout = WavPcmLayout(8_000, 1, PcmSampleFormat.PCM_16, 0L, 2L)
        var reads = 0
        val envelope = samplePcmWaveformEnvelopeProgressive(
            layout, RangeWaveformPass.DETAIL,
            readPcm = { first, frames, scratch ->
                assertEquals(0L, first)
                assertEquals(1, frames)
                scratch[0] = 0
                scratch[1] = 0x40
                reads++
            },
            onBucket = { _, _ -> false },
        )
        assertEquals(3, reads)
        assertTrue(envelope[0] > 0f)
    }

    @Test
    fun sharedWaveformDoesNotPublishIncompleteBucketAfterReadFailure() {
        val layout = WavPcmLayout(8_000, 1, PcmSampleFormat.PCM_16, 0L, 19_200L)
        val failure = IOException("decoder read failed")
        var reads = 0
        var published = false
        val actual = assertThrows(IOException::class.java) {
            samplePcmWaveformEnvelopeProgressive(
                layout, RangeWaveformPass.COARSE,
                readPcm = { _, _, _ -> if (++reads == 2) throw failure },
                onBucket = { _, _ -> published = true; true },
            )
        }
        assertSame(failure, actual)
        assertFalse(published)
    }

    @Test
    fun providerPcmRead_verifiesDescriptorHandoffBeforeConsumingBytes() {
        val expected = providerRecordingIdentity(
            RecordingStorageType.DOCUMENT,
            "content://docs/tree/root/document/clip",
            4L,
            7L,
        )
        val replacement = providerRecordingIdentity(
            RecordingStorageType.DOCUMENT,
            "content://docs/tree/root/document/other",
            4L,
            8L,
        )
        val events = mutableListOf<String>()

        assertThrows(IOException::class.java) {
            consumeProviderReadAfterVerifiedHandoff(
                expectedIdentity = expected,
                beforeOpenIdentity = expected,
                afterOpenIdentity = { events += "identity"; replacement },
                consume = { events += "consume"; Unit },
            )
        }

        assertEquals(listOf("identity"), events)
    }

    @Test
    fun wavLayoutParsesPcm16Frames() {
        val file = writePcm16Wav(
            sampleRate = 8_000,
            samples = ShortArray(8_000) { 2_000 },
        )
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = readWavPcmLayout(channel)
                assertEquals(8_000, layout.sampleRate)
                assertEquals(1, layout.channelCount)
                assertEquals(PcmSampleFormat.PCM_16, layout.sampleFormat)
                assertEquals(8_000L, layout.frameCount)
                assertEquals(1.0, layout.durationSeconds, 0.000_001)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun savedRecordingPcmRangeNormalizesToMonoPcm16AtRequestedRate() {
        val samples = ShortArray(8_000) { index -> ((index % 1_000) * 20 - 10_000).toShort() }
        val file = writePcm16Wav(sampleRate = 8_000, samples = samples)
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = readWavPcmLayout(channel)
                val pcm = readWavPcm16Range(
                    channel = channel,
                    layout = layout,
                    startSeconds = 0.25,
                    endSeconds = 0.50,
                    targetSampleRate = 16_000,
                )
                assertEquals(4_000, pcm.size / 2)
                assertTrue(pcm.any { it.toInt() != 0 })
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun floatPreviewSanitizesBeforeResamplingAndPreservesStereoChannels() {
        val bits = intArrayOf(
            0, Int.MIN_VALUE, 1, Int.MIN_VALUE + 1,
            0x007fffff, 0x807fffff.toInt(), 0x00800000, 0x80800000.toInt(),
            0x3f000000, 0xbf000000.toInt(), 0x3f7fffff, 0xbf7fffff.toInt(),
            0x3f800000, 0xbf800000.toInt(), 0x3f800001, 0xbf800001.toInt(),
            0x7f7fffff, 0xff7fffff.toInt(), 0x7f800000, 0xff800000.toInt(),
            0x7fc01234, 0xffc01234.toInt(), 0x7f800001,
        )
        val canonical = floatArrayOf(
            0f, -0f, Float.MIN_VALUE, -Float.MIN_VALUE,
            Float.fromBits(0x007fffff), -Float.fromBits(0x007fffff),
            Float.fromBits(0x00800000), -Float.fromBits(0x00800000),
            0.5f, -0.5f, Float.fromBits(0x3f7fffff), -Float.fromBits(0x3f7fffff),
            1f, -1f, 1f, -1f, 1f, -1f, 0f, 0f, 0f, 0f, 0f,
        )
        val source = testFile("float-preview-${System.nanoTime()}.wav")
        val reference = testFile("float-preview-reference-${System.nanoTime()}.wav")
        try {
            for (channels in 1..2) {
                val frames = 512
                val raw = ByteBuffer.allocate(frames * channels * 4).order(ByteOrder.LITTLE_ENDIAN)
                val finite = ByteBuffer.allocate(raw.capacity()).order(ByteOrder.LITTLE_ENDIAN)
                repeat(frames) { frame ->
                    repeat(channels) { channel ->
                        val index = (frame + channel * 7) % bits.size
                        raw.putInt(bits[index])
                        finite.putFloat(canonical[index])
                    }
                }
                val header = buildWavHeaderBytes(8_000, channels, PcmSampleFormat.PCM_FLOAT, raw.capacity().toLong())
                source.writeBytes(header + raw.array())
                reference.writeBytes(header + finite.array())
                FileInputStream(source).channel.use { actualChannel ->
                    FileInputStream(reference).channel.use { expectedChannel ->
                        val layout = readWavPcmLayout(actualChannel)
                        val expectedLayout = readWavPcmLayout(expectedChannel)
                        for (rate in listOf(4_000, 8_000, 16_000)) {
                            for ((start, end) in listOf(0.0 to 0.064, 0.000_0625 to 0.023_1875, 0.04 to 0.064)) {
                                val expected = readWavPcm16Range(expectedChannel, expectedLayout, start, end, rate)
                                val actual = readWavPcm16Range(actualChannel, layout, start, end, rate)
                                assertTrue(expected.any { it != 0.toByte() })
                                assertArrayEquals("channels=$channels rate=$rate range=$start..$end", expected, actual)
                            }
                        }
                    }
                }
            }
        } finally {
            source.delete()
            reference.delete()
        }
    }

    @Test
    fun savedRecordingPcmRangeRejectsOversizedSourceBeforeAllocation() {
        val file = testFile("oversized-source-${System.nanoTime()}.wav")
        file.writeBytes(byteArrayOf(0, 0))
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = WavPcmLayout(
                    sampleRate = 1,
                    channelCount = 2,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    dataOffsetBytes = 0L,
                    dataBytes = Int.MAX_VALUE.toLong() + 1L,
                )
                val failure = runCatching {
                    readWavPcm16Range(
                        channel = channel,
                        layout = layout,
                        startSeconds = 0.0,
                        endSeconds = layout.durationSeconds,
                        targetSampleRate = 1,
                    )
                }.exceptionOrNull()
                assertTrue(failure is IOException)
                assertEquals("Requested PCM source range is too large", failure?.message)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun savedRecordingReaderPreservesNativeChannelOrderAtEveryPcmFormatAndRate() {
        val file = testFile("channel-preview-${System.nanoTime()}.wav")
        try {
            for (format in PcmSampleFormat.entries) for (channels in 1..2) {
                val pcm = ByteBuffer.allocate(512 * channels * format.bytesPerSample).order(ByteOrder.LITTLE_ENDIAN)
                repeat(512) {
                    repeat(channels) { channel ->
                        val value = if (channel == 0) 0.5f else -0.25f
                        when (format) {
                            PcmSampleFormat.PCM_8 -> pcm.put((128 + value * 128).toInt().toByte())
                            PcmSampleFormat.PCM_16 -> pcm.putShort((value * 32768).toInt().toShort())
                            PcmSampleFormat.PCM_FLOAT -> pcm.putFloat(value)
                        }
                    }
                }
                file.writeBytes(buildWavHeaderBytes(8_000, channels, format, pcm.capacity().toLong()) + pcm.array())
                FileInputStream(file).use { input ->
                    var validations = 0
                    RecordingPcm16Reader(
                        channel = input.channel,
                        validateRead = { validations++; true },
                        closeAction = {}, // The outer stream owns this test descriptor.
                        layout = readWavPcmLayout(input.channel),
                    ).use { reader ->
                        assertEquals(channels, reader.channelCount)
                        assertEquals(0.064, reader.durationSeconds, 0.000_001)
                        for (rate in listOf(4_000, 8_000, 16_000)) {
                            val output = reader.readRange(0.01, 0.05, rate)
                            assertEquals(rate / 25 * channels * 2, output.size)
                            val samples = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN)
                            repeat(rate / 25) {
                                repeat(channels) { channel ->
                                    assertEquals(if (channel == 0) 16_384 else -8_192, samples.short.toInt())
                                }
                            }
                        }
                        assertEquals(6, validations)
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun savedRecordingPcmRangeRejectsOversizedOutputBeforeAllocation() {
        val file = testFile("oversized-output-${System.nanoTime()}.wav")
        file.writeBytes(byteArrayOf(0, 0))
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = WavPcmLayout(
                    sampleRate = 1,
                    channelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    dataOffsetBytes = 0L,
                    dataBytes = 2L,
                )
                val failure = runCatching {
                    readWavPcm16Range(
                        channel = channel,
                        layout = layout,
                        startSeconds = 0.0,
                        endSeconds = 1.0,
                        targetSampleRate = Int.MAX_VALUE,
                    )
                }.exceptionOrNull()
                assertTrue(failure is IOException)
                assertEquals("Requested PCM output range is too large", failure?.message)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun savedRecordingStereoRangeRejectsOversizedOutputBeforeReadingPayload() {
        val file = testFile("oversized-stereo-output-${System.nanoTime()}.wav")
        // Deliberately shorter than the declared frame: an incorrect mono byte bound
        // reaches EOF instead of attempting a huge allocation in this regression test.
        file.writeBytes(byteArrayOf(0, 0))
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = WavPcmLayout(1, 2, PcmSampleFormat.PCM_16, 0L, 4L)
                val failure = assertThrows(IOException::class.java) {
                    readWavPcm16Range(channel, layout, 0.0, 1.0, Int.MAX_VALUE / 2)
                }
                assertEquals("Requested PCM output range is too large", failure.message)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun savedRecordingWaveformUsesRangeExportShapeAndFindsLouderRegion() {
        val samples = ShortArray(12_000) { index ->
            if (index < 6_000) 500 else 28_000
        }
        val file = writePcm16Wav(sampleRate = 12_000, samples = samples)
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = readWavPcmLayout(channel)
                val envelope = sampleWavWaveformEnvelopeProgressive(
                    channel = channel,
                    layout = layout,
                    pass = RangeWaveformPass.COARSE,
                    onBucket = { _, _ -> true },
                )
                assertEquals(RANGE_WAVEFORM_COARSE_BUCKETS, envelope.size)
                assertTrue(envelope.all { it in 0f..1f })
                val firstHalf = envelope.take(envelope.size / 2).average()
                val secondHalf = envelope.drop(envelope.size / 2).average()
                assertTrue("loud half should remain visibly louder", secondHalf > firstHalf + 0.12)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun progressiveWaveformStopsAtRequestedFrontier() {
        val file = writePcm16Wav(
            sampleRate = 8_000,
            samples = ShortArray(8_000) { 12_000 },
        )
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = readWavPcmLayout(channel)
                val stopAfter = 11
                val envelope = sampleWavWaveformEnvelopeProgressive(
                    channel = channel,
                    layout = layout,
                    pass = RangeWaveformPass.COARSE,
                    onBucket = { index, _ -> index < stopAfter },
                )
                assertTrue(envelope.take(stopAfter + 1).all { it > 0f })
                assertTrue(envelope.drop(stopAfter + 1).all { it == 0f })
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun wavLayoutAcceptsPaddedOddPcm8Container() {
        val file = testFile("pcm8-padded-${System.nanoTime()}.wav")
        val payload = byteArrayOf(1, 2, 3)
        file.writeBytes(
            buildWavHeaderBytes(8_000, 1, PcmSampleFormat.PCM_8, payload.size.toLong()) +
                payload + byteArrayOf(0),
        )
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = readWavPcmLayout(channel)
                assertEquals(PcmSampleFormat.PCM_8, layout.sampleFormat)
                assertEquals(3L, layout.frameCount)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun wavLayoutAcceptsFloatFactChunkContainer() {
        val file = testFile("float-wave-${System.nanoTime()}.wav")
        val payload = ByteArray(8)
        file.writeBytes(buildWavHeaderBytes(8_000, 1, PcmSampleFormat.PCM_FLOAT, payload.size.toLong()) + payload)
        try {
            FileInputStream(file).channel.use { channel ->
                val layout = readWavPcmLayout(channel)
                assertEquals(PcmSampleFormat.PCM_FLOAT, layout.sampleFormat)
                assertEquals(2L, layout.frameCount)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun wavLayoutRejectsPartialFinalPcmFrame() {
        val file = testFile("partial-frame-${System.nanoTime()}.wav")
        val payload = byteArrayOf(1, 2, 3)
        file.writeBytes(
            buildWavHeaderBytes(
                sampleRate = 8_000,
                channelCount = 1,
                sampleFormat = PcmSampleFormat.PCM_16,
                dataSize = payload.size.toLong(),
            ) + payload + byteArrayOf(0),
        )
        try {
            val failure = runCatching {
                FileInputStream(file).channel.use(::readWavPcmLayout)
            }.exceptionOrNull()
            assertTrue(failure is IOException)
        } finally {
            file.delete()
        }
    }

    @Test
    fun wavLayoutRejectsBytesOutsideDeclaredRiffContainer() {
        val file = testFile("riff-trailing-${System.nanoTime()}.wav")
        val payload = byteArrayOf(1, 0, 2, 0)
        file.writeBytes(
            buildWavHeaderBytes(8_000, 1, PcmSampleFormat.PCM_16, payload.size.toLong()) +
                payload + byteArrayOf(99),
        )
        try {
            assertThrows(IOException::class.java) {
                FileInputStream(file).channel.use(::readWavPcmLayout)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun wavLayoutRejectsMissingOddDataPadding() {
        val file = testFile("riff-padding-${System.nanoTime()}.wav")
        val payload = byteArrayOf(1, 2, 3)
        file.writeBytes(
            buildWavHeaderBytes(8_000, 1, PcmSampleFormat.PCM_8, payload.size.toLong()) + payload,
        )
        try {
            assertThrows(IOException::class.java) {
                FileInputStream(file).channel.use(::readWavPcmLayout)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun wavLayoutRejectsInconsistentDeclaredByteRate() {
        val file = testFile("riff-byte-rate-${System.nanoTime()}.wav")
        val payload = byteArrayOf(1, 0, 2, 0)
        val bytes = buildWavHeaderBytes(8_000, 1, PcmSampleFormat.PCM_16, payload.size.toLong()) + payload
        // PCM RIFF fmt payload begins at byte 20; byte-rate is bytes 28..31.
        bytes[28] = 0
        bytes[29] = 0
        bytes[30] = 0
        bytes[31] = 0
        file.writeBytes(bytes)
        try {
            assertThrows(IOException::class.java) {
                FileInputStream(file).channel.use(::readWavPcmLayout)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun wavLayoutRejectsNonWaveInput() {
        val file = testFile("not-wave.bin")
        file.writeBytes(ByteArray(64) { it.toByte() })
        try {
            val failure = runCatching {
                FileInputStream(file).channel.use(::readWavPcmLayout)
            }.exceptionOrNull()
            assertTrue(failure is IOException)
        } finally {
            file.delete()
        }
    }

    @Test
    fun trimNameKeepsOriginalStemAndDoesNotOverwriteOriginal() {
        assertEquals("17892961950114 trim", trimmedRecordingBaseName("17892961950114.wav"))
        assertEquals("meeting notes trim", trimmedRecordingBaseName("meeting notes.wav"))
    }
    @Test
    fun inlineTrim_requiresPositiveDurationForIndependentPreparation() {
        assertFalse(canEnterInlineTrim(durationMillis = -1))
        assertFalse(canEnterInlineTrim(durationMillis = 0))
        assertTrue(canEnterInlineTrim(durationMillis = 120_000))
    }


    @Test
    fun sharedPcmMagnitudeMatchesExpectedScale() {
        val sample = (0.5f * Short.MAX_VALUE).roundToInt().toShort()
        val bytes = byteArrayOf(
            (sample.toInt() and 0xff).toByte(),
            ((sample.toInt() ushr 8) and 0xff).toByte(),
        )
        assertEquals(0.5f, WaveformEnvelope.peak(bytes, bytes.size, 2), 0.001f)
    }

    @Test
    fun waveformPeakSkipsNonFiniteFloatsAndIgnoresUnreadScratch() {
        val bytes = java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putFloat(Float.NaN).putFloat(Float.NEGATIVE_INFINITY).putFloat(-0.25f)
            .putFloat(-0.75f).putFloat(Float.POSITIVE_INFINITY).putFloat(7f).array()
        assertEquals(0.75f, WaveformEnvelope.peak(bytes, 20, 4), 0f)
        assertEquals(1f, WaveformEnvelope.peak(bytes, 24, 4), 0f)
        assertEquals(0f, WaveformEnvelope.peak(bytes, 0, 4), 0f)
    }

    @Test
    fun waveformCacheRoundTripsQuantizedDetailAndBuildsCoarseShape() {
        val detail = FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { index ->
            index.toFloat() / (RANGE_WAVEFORM_DETAIL_BUCKETS - 1).toFloat()
        }
        val encoded = encodeRecordingWaveform(detail)
        assertEquals(683, encoded.length)
        assertEquals(null, decodeRecordingWaveform("A".repeat(100_000)))
        val decoded = requireNotNull(decodeRecordingWaveform(encoded))
        assertEquals(RANGE_WAVEFORM_DETAIL_BUCKETS, decoded.size)
        decoded.indices.forEach { index ->
            assertEquals(detail[index], decoded[index], 1f / 255f + 0.0001f)
        }
        val coarse = coarseWaveformFromDetail(decoded)
        assertEquals(RANGE_WAVEFORM_COARSE_BUCKETS, coarse.size)
        assertTrue(coarse.first() < coarse.last())
    }

    @Test
    fun waveformRevisionChangesWhenPhysicalContentIdentityChanges() {
        val base = RecordingEntity(
            id = "id", displayName = "clip.wav", mimeType = "audio/wav",
            startedAtMillis = 1L, durationMillis = 2_000L, sizeBytes = 4_000L, codecSummary = "WAV",
            storageType = RecordingStorageType.FILE, directoryId = "dir", fileIdentity = "stat:a",
        )
        assertEquals(recordingWaveformRevision(base), recordingWaveformRevision(base.copy(displayName = "renamed.wav")))
        assertTrue(recordingWaveformRevision(base) != recordingWaveformRevision(base.copy(fileIdentity = "stat:b")))
        assertTrue(recordingWaveformRevision(base) != recordingWaveformRevision(base.copy(sizeBytes = 4_001L)))
        val provider = base.copy(
            id = "content://recording/7",
            storageType = RecordingStorageType.MEDIASTORE,
            fileIdentity = "provider:MEDIASTORE:old",
        )
        assertTrue(
            recordingWaveformRevision(provider) != recordingWaveformRevision(
                provider.copy(fileIdentity = "provider:MEDIASTORE:new"),
            ),
        )
    }

    @Test
    fun fileReadIdentity_requiresPinnedDescriptorAndCurrentPath() {
        val expected = "stat:1:2:100:5:77"
        assertTrue(
            fileReadIdentityRemainsCurrent(
                expectedIdentity = expected,
                descriptorIdentity = "statfd:1:2:100:5",
                pathIdentity = expected,
            ),
        )
        assertFalse(
            fileReadIdentityRemainsCurrent(
                expectedIdentity = expected,
                descriptorIdentity = "statfd:1:9:100:5",
                pathIdentity = expected,
            ),
        )
        assertFalse(
            fileReadIdentityRemainsCurrent(
                expectedIdentity = expected,
                descriptorIdentity = "statfd:1:2:100:5",
                pathIdentity = "stat:1:9:100:5:77",
            ),
        )
        assertFalse(
            fileReadIdentityRemainsCurrent(
                expectedIdentity = expected,
                descriptorIdentity = "statfd:1:2:100:5",
                pathIdentity = "",
            ),
        )
    }

    @Test
    fun waveformCacheValidationRejectsWrongRevisionMalformedPayloadAndMissingRows() {
        val recording = RecordingEntity(
            id = "id", displayName = "clip.wav", mimeType = "audio/wav",
            startedAtMillis = 1L, durationMillis = 2_000L, sizeBytes = 4_000L, codecSummary = "WAV",
            storageType = RecordingStorageType.FILE, directoryId = "dir", fileIdentity = "stat:a",
        )
        val encoded = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.25f })
        val revision = recordingWaveformRevision(recording)

        assertTrue(isValidRecordingWaveformCache(recording, encoded, revision))
        assertFalse(isValidRecordingWaveformCache(recording, encoded, "stale"))
        assertFalse(isValidRecordingWaveformCache(recording, "not-base64!", revision))
        assertFalse(
            isValidRecordingWaveformCache(
                recording.copy(missingSinceMillis = 123L), encoded, revision,
            ),
        )
    }

    @Test
    fun waveformCacheRebindsOnlyAcrossVerifiedIdentities() {
        val source = RecordingEntity(
            id = "old", displayName = "clip.wav", mimeType = "audio/wav",
            startedAtMillis = 1L, durationMillis = 2_000L, sizeBytes = 4_000L, codecSummary = "WAV",
            storageType = RecordingStorageType.FILE, directoryId = "old-dir", fileIdentity = "stat:old",
        )
        val encoded = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.6f })
        val cachedSource = source.copy(
            waveformData = encoded, waveformRevision = recordingWaveformRevision(source),
        )
        val target = source.copy(
            id = "content://media/9", storageType = RecordingStorageType.MEDIASTORE,
            directoryId = MEDIA_STORE_DIRECTORY_ID, fileIdentity = "provider:MEDIASTORE:new",
        )

        val rebound = rebindRecordingWaveformCache(cachedSource, target)
        assertEquals(encoded, rebound.waveformData)
        assertEquals(recordingWaveformRevision(target), rebound.waveformRevision)

        val malformed = rebindRecordingWaveformCache(cachedSource.copy(waveformData = "bad"), target)
        assertEquals("", malformed.waveformData)
        assertEquals("", malformed.waveformRevision)

        val staleSource = rebindRecordingWaveformCache(
            cachedSource.copy(waveformRevision = "stale-source-revision"), target,
        )
        assertEquals("", staleSource.waveformData)
        assertEquals("", staleSource.waveformRevision)

        val unproven = rebindRecordingWaveformCache(cachedSource, target.copy(fileIdentity = ""))
        assertEquals("", unproven.waveformData)
        assertEquals("", unproven.waveformRevision)
    }

    @Test
    fun providerIdentity_requiresTrustworthyRevisionAndChangesWithContentRevision() {
        val first = providerRecordingIdentity(
            RecordingStorageType.MEDIASTORE, "content://media/1", 4_000L, 10L,
        )
        assertTrue(first.startsWith("provider:${RecordingStorageType.MEDIASTORE.storageCode.toInt()}:"))
        assertEquals(first, providerRecordingIdentity(
            RecordingStorageType.MEDIASTORE, "content://media/1", 4_000L, 10L,
        ))
        assertTrue(first != providerRecordingIdentity(
            RecordingStorageType.MEDIASTORE, "content://media/1", 4_000L, 11L,
        ))
        assertEquals("", providerRecordingIdentity(
            RecordingStorageType.DOCUMENT, "content://docs/1", 4_000L, 0L,
        ))
        val legacy = first.replaceFirst(
            "provider:${RecordingStorageType.MEDIASTORE.storageCode.toInt()}:",
            "provider:MEDIASTORE:",
        )
        assertTrue(providerRecordingIdentityMatches(first, first))
        assertTrue(providerRecordingIdentityMatches(legacy, first))
        assertTrue(providerRecordingIdentityMatches(first, legacy))

        val request = VerifiedProviderRequest(
            storageType = RecordingStorageType.MEDIASTORE,
            sourceId = "content://media/external/audio/media/1",
            expectedIdentity = first,
            mimeType = "audio/wav",
            displayName = "clip.wav",
            sizeBytes = 4_000L,
        )
        assertEquals(request, decodeVerifiedProviderPathSegments(verifiedProviderPathSegments(request)))
        val documentRequest = request.copy(
            storageType = RecordingStorageType.DOCUMENT,
            sourceId = "content://docs/tree/root/document/1",
        )
        assertEquals(
            documentRequest,
            decodeVerifiedProviderPathSegments(verifiedProviderPathSegments(documentRequest)),
        )
        assertEquals(null, decodeVerifiedProviderPathSegments(verifiedProviderPathSegments(request).dropLast(1)))
        val aliasedSource = request.copy(sourceId = "content://me%64ia/external/audio/media/1")
        assertEquals(null, decodeVerifiedProviderPathSegments(verifiedProviderPathSegments(aliasedSource)))
        val mismatchedStorage = request.copy(storageType = RecordingStorageType.DOCUMENT)
        assertEquals(null, decodeVerifiedProviderPathSegments(verifiedProviderPathSegments(mismatchedStorage)))
        val malformedDocument = request.copy(
            storageType = RecordingStorageType.DOCUMENT,
            sourceId = "content://docs/tree/root/document/1?query=1",
        )
        assertEquals(null, decodeVerifiedProviderPathSegments(verifiedProviderPathSegments(malformedDocument)))
        assertEquals(request.mimeType, verifiedProviderMimeType(request, first))
        assertEquals(null, verifiedProviderMimeType(request, "provider:2:other:1234:9"))
        assertFalse(providerRecordingIdentityMatches("", first))
        assertFalse(providerRecordingIdentityMatches(first, ""))
        assertFalse(providerRecordingIdentityMatches(first, "provider:MEDIASTORE:other"))
    }

    @Test
    fun waveformCache_isDisabledWithoutPhysicalOrProviderIdentity() {
        val provider = RecordingEntity(
            id = "content://media/1", displayName = "clip.wav", mimeType = "audio/wav",
            startedAtMillis = 1L, durationMillis = 2_000L, sizeBytes = 4_000L, codecSummary = "WAV",
            storageType = RecordingStorageType.MEDIASTORE, directoryId = "dir",
        )
        assertEquals("", recordingWaveformRevision(provider))
        val encoded = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.4f })
        assertFalse(isValidRecordingWaveformCache(provider, encoded, ""))
        assertTrue(recordingWaveformRevision(provider.copy(fileIdentity = "provider:MEDIASTORE:x:4000:9")).isNotBlank())
    }

    private fun writePcm16Wav(sampleRate: Int, samples: ShortArray): File {
        val payload = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, sample ->
            payload[index * 2] = (sample.toInt() and 0xff).toByte()
            payload[index * 2 + 1] = ((sample.toInt() ushr 8) and 0xff).toByte()
        }
        val file = testFile("wave-${System.nanoTime()}.wav")
        FileOutputStream(file).use { output ->
            output.write(
                buildWavHeaderBytes(
                    sampleRate = sampleRate,
                    channelCount = 1,
                    sampleFormat = PcmSampleFormat.PCM_16,
                    dataSize = payload.size.toLong(),
                ),
            )
            output.write(payload)
        }
        return file
    }

    private fun testFile(name: String): File {
        val directory = File("build/tmp/recording-waveform-tests")
        check(directory.exists() || directory.mkdirs())
        return File(directory, name)
    }
    @Test
    fun pcmReader_terminalCloseFailureIsVisibleAndNotRetried() {
        val file = writePcm16Wav(
            sampleRate = 8_000,
            samples = shortArrayOf(1, 2, 3, 4),
        )
        val input = FileInputStream(file)
        val expected = IOException("reader close failed")
        var closeAttempts = 0
        val reader = RecordingPcm16Reader(
            channel = input.channel,
            validateRead = { true },
            closeAction = {
                closeAttempts++
                throw expected
            },
            layout = readWavPcmLayout(input.channel),
        )
        try {
            val thrown = assertThrows(IOException::class.java) { reader.close() }
            assertSame(expected, thrown)
            assertEquals(1, closeAttempts)

            reader.close()
            assertEquals(1, closeAttempts)
        } finally {
            input.close()
            file.delete()
        }
    }

}
