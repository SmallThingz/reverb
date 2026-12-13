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
