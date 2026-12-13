package app.smallthingz.reverb

import android.os.Debug
import android.os.Looper
import kotlin.math.abs
import kotlin.math.pow

/** Synthetic, single-thread CPU only; no microphone, provider, disk or actual decoder. */
internal fun verifyWaveformProbeCosts(report: StringBuilder) {
    check(Looper.myLooper() != Looper.getMainLooper())
    // Every legal PCM16 length; rotate through every signed minimum lane and
    // leave a full-scale poison suffix outside the declared byte count.
    val pcm = ByteArray(512)
    for (samples in 1..256) {
        pcm.fill(0)
        if (samples < 256) pcm[2 * samples + 1] = 0x80.toByte()
        for (at in intArrayOf(0, samples / 2, samples - 1)) {
            for (value in intArrayOf(0, 1, -257, 32767, -32768)) {
                pcm[2 * at] = value.toByte()
                pcm[2 * at + 1] = (value shr 8).toByte()
                check(PcmTile.probePeak(pcm, 2 * samples, PcmSampleFormat.PCM_16) == abs(value) / 32768f)
            }
            pcm[2 * at] = 0
            pcm[2 * at + 1] = 0
        }
    }
    for (bytes in intArrayOf(16, 80, 96, 160, 192, 510)) {
        pcm.fill(0)
        pcm[bytes - 1] = 0x10
        probeCpu(report, "peak16_$bytes", 4096) {
            check(PcmTile.probePeak(pcm, bytes, PcmSampleFormat.PCM_16) == 0.125f)
        }
    }

    for (pass in RangeWaveformPass.entries) for (channels in 1..2) {
        val total = 173_021L
        val layout = WavPcmLayout(48000, channels, PcmSampleFormat.PCM_16, 0, total * channels * 2)
        var reads = 0
        val probes = pass.probesPerBucket
        val source = WaveformProbeReader { first, n, scratch, offset ->
            val bucket = reads / probes
            val p = reads++ % probes
            val low = total * bucket / pass.bucketCount
            val high = total * (bucket + 1) / pass.bucketCount
            val center = low + (high - low) * (2 * p + 1) / (2 * probes)
            check(first == center - n / 2 && n == pass.framesPerProbe)
            check(offset == p * layout.frameBytes * n)
            // Only the final channel of each probe carries the signal.
            scratch[offset + layout.frameBytes * n - 1] = ((bucket % 31) + p).toByte()
        }
        val expected = FloatArray(pass.bucketCount) {
            val raw = ((it % 31) + probes - 1) / 128f
            ((raw - 0.00008f) * 3.6f).coerceIn(0f, 1f).pow(0.28f)
        }
        probeCpu(report, "pass_${pass.name}_$channels", 16) {
            reads = 0
            var published = 0
            val actual = samplePcmWaveformEnvelopeProgressive(layout, pass, source) { index, value ->
                check(index == published++ && abs(expected[index] - value) <= 1e-7f)
                true
            }
            check(published == expected.size && reads == expected.size * probes)
            check(actual.size == expected.size && abs(actual.last() - expected.last()) <= 1e-7f)
        }
    }
    report.appendLine("PASS waveform_probe_costs rows=10 pcm16_checks=3840")
}

private inline fun probeCpu(
    report: StringBuilder, operation: String, count: Int, selector: String = "waveform_probe_costs", run: () -> Unit,
) {
    val cpu = LongArray(8)
    for (i in cpu.indices) {
        val start = Debug.threadCpuTimeNanos()
        repeat(count) { run() }
        cpu[i] = Debug.threadCpuTimeNanos() - start
        check(cpu[i] > 0)
    }
    val median = cpu.drop(1).sorted()[3] / count
    report.appendLine("$selector op=$operation batch=$count median_cpu_ns=$median " +
        "warmup_then_batch_ns=${cpu.joinToString(",")}")
}

/** Real sealed storage and timeline preview; no audio device or external media. */
internal fun verifyTimelineProbeCosts(context: android.content.Context, report: StringBuilder) {
    check(context.packageName == "app.smallthingz.reverb.reliability")
    check(Looper.myLooper() != Looper.getMainLooper())
    val format = PcmSampleFormat.PCM_16
    for (channels in 1..2) {
        val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "timeline-probes-").toFile()
        try {
            val pcm = ByteArray(48_000 * channels * 2)
            val output = java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            repeat(48_000) { frame ->
                if (channels == 2) output.putShort(0)
                output.putShort((-128 * (1 + (frame / 64) % 31)).toShort())
            }
            PersistentAudioChunkStore(root).use { store ->
                store.configure(RetentionMode.SIZE, 4_194_304L, 48_000, channels, format)
                check(store.append(pcm, 0, pcm.size) == pcm.size)
                store.sealActiveChunk()
            }
            PersistentAudioChunkStore(root).use { reopened ->
                check(reopened.countFilledBytes() == pcm.size.toLong())
                val lease = checkNotNull(reopened.acquireRange(0.0, 1.0))
                ReverbService.TimelineSnapshot(lease).use { snapshot ->
                    var position = 0
                    lease.readNormalized(48_000, channels, format) { data, offset, length ->
                        repeat(length) { check(pcm[position++] == data[offset + it]) }
                        length
                    }
                    check(position == pcm.size)
                    for (pass in RangeWaveformPass.entries) {
                        val expected = lease.sampleWaveformEnvelopeProgressive(
                            pass.bucketCount, pass.probesPerBucket, pass.framesPerProbe,
                        ) { _, _ -> true }
                        for (i in expected.indices) {
                            val raw = expected[i]
                            check(raw > 0f && raw < 0.125f)
                            expected[i] = ((raw - 0.00008f) * 3.6f).pow(0.28f)
                        }
                        probeCpu(report, "pass_${pass.name}_$channels", 4, "timeline_probe_costs") {
                            var published = 0
                            val actual = snapshot.readWaveformEnvelopeProgressive(pass) { index, value ->
                                check(index == published++ && abs(expected[index] - value) <= 1e-7f)
                                true
                            }
                            check(published == expected.size && actual.size == expected.size)
                            for (i in actual.indices) check(abs(actual[i] - expected[i]) <= 1e-7f)
                        }
                    }
                }
            }
        } finally {
            check(root.deleteRecursively())
        }
    }
    report.appendLine("PASS timeline_probe_costs rows=4 reopened_pcm_bytes=288000")
}

/** Sealed synthetic PCM only. No AudioTrack, microphone or shared media. */
internal fun verifyPcmRefillCosts(context: android.content.Context, report: StringBuilder) {
    check(context.packageName == "app.smallthingz.reverb.reliability")
    check(Looper.myLooper() != Looper.getMainLooper())
    val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "pcm-refills-").toFile()
    val format = PcmSampleFormat.PCM_16
    val pcm = ByteArray(96_000) { ((it * 37) xor (it ushr 7)).toByte() }
    try {
        PersistentAudioChunkStore(root).use { store ->
            store.configure(RetentionMode.SIZE, 2_000_000L, 96_000, 2, format)
            check(store.append(pcm, 0, pcm.size) == pcm.size)
            store.sealActiveChunk()
        }
        PersistentAudioChunkStore(root).use { store ->
            val lease = checkNotNull(store.acquireRange(0.0, .250))
            ReverbService.TimelineSnapshot(lease).use { snapshot ->
                var cursor = 0
                lease.readNormalized(96_000, 2, format) { data, offset, length ->
                    repeat(length) { check(pcm[cursor++] == data[offset + it]) }
                    length
                }
                check(cursor == pcm.size)
                for (rate in intArrayOf(96_000, 48_000)) for (ms in intArrayOf(40, 120)) {
                    val end = ms / 1000.0
                    // Independent streaming consumer with the same exact 1:1 or 2:1 phase.
                    val expected = ByteArray(rate * ms / 1000 * 4)
                    var at = 0
                    checkNotNull(store.acquireRange(0.0, end)).use { range ->
                        range.readNormalized(rate, 2, format, Long.MAX_VALUE, allowOutsideRangeContext = false) {
                            bytes, offset, length ->
                            bytes.copyInto(expected, at, offset, offset + length)
                            at += length
                            length
                        }
                    }
                    check(at == expected.size)
                    val unityScratch = PcmNormalizer.SegmentScratch()
                    for (unity in booleanArrayOf(true, false)) {
                        val path = if (unity) "unity" else "shuttle"
                        fun read() = if (unity) readTimelineUnityPcm16(snapshot, 0.0, end, 0.0, end, rate, 2, unityScratch) {}
                            else readTimelineShuttlePcm16(snapshot, 0.0, end, rate, 2, {})
                        check(expected.contentEquals(read()))
                        probeCpu(report, "${path}_${rate}_$ms", 4, "pcm_refill_costs") {
                            check(expected.contentEquals(read()))
                        }
                    }
                }
            }
        }
        report.appendLine("PASS pcm_refill_costs rows=8 reopened_pcm_bytes=96000")
    } finally {
        check(root.deleteRecursively())
    }
}

/** Synthetic cached PCM only. Compare full packed bytes and prefix float bits across builds. */
internal fun verifyShuttleGrainCosts(report: StringBuilder) {
    check(Looper.myLooper() != Looper.getMainLooper())
    val hz = 96_000
    val first = 28_800
    val start = first.toDouble() / hz
    val packed = java.util.zip.CRC32()
    val bits = java.util.zip.CRC32()
    var samples = 0
    ShuttlePcmNative.openRun().use {
        for (channels in 1..2) {
            val stride = channels * 2
            val window = ByteArray(hz * stride) { (it * 37 + 9).toByte() }
            for (rate in floatArrayOf(-1f, 2f, -8f, 4096f)) {
                val end = start + shuttleSourceGrainSeconds(rate)
                val isolated = sliceShuttlePcm16(window, 0.0, start, end, hz, channels, signedRate = rate)
                val expected = transformShuttlePcm16(isolated, rate, channels)
                val frames = isolated.size / stride
                val outputs = expected.size / stride
                check(outputs == 2_304 && frames >= outputs)
                val step = (frames - 1).toDouble() / (outputs - 1)
                fun floats(input: ByteArray, offset: Int) = ShuttlePcmNative.filter(
                    input, offset, frames, channels, rate < 0f, outputs, outputs, step,
                )
                val reference = floats(isolated, 0)
                val actual = floats(window, first)
                check(actual.size == outputs * channels && actual.size == reference.size)
                for (i in actual.indices) {
                    val word = actual[i].toRawBits()
                    check(word == reference[i].toRawBits())
                    for (shift in 0..24 step 8) bits.update(word ushr shift)
                }
                samples += actual.size
                packed.update(expected)
                probeCpu(report, "grain_${channels}_${rate.toInt()}", 8, "shuttle_grain_costs") {
                    val bytes = renderShuttlePcm16(window, 0.0, start, end, hz, channels, signedRate = rate)
                    check(bytes.contentEquals(expected))
                }
            }
        }
    }
    report.appendLine("PASS shuttle_grain_costs rows=8 samples=$samples " +
        "packed_crc32=${packed.value} float_bits_crc32=${bits.value}")
}
