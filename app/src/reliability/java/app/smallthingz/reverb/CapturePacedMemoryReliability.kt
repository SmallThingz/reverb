package app.smallthingz.reverb

import android.content.Context
import android.media.AudioRecord
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

/** Screen-off synthetic queue + chunk-store probe. Never creates an AudioRecord or an Activity. */
internal fun verifyPacedCaptureMemory(context: Context, report: StringBuilder) {
    check(context.packageName == "app.smallthingz.reverb.reliability")
    val power = checkNotNull(context.getSystemService(PowerManager::class.java))
    check(!power.isInteractive)
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "paced-capture-").toFile()
    val out = File.createTempFile("capture-paced-memory-", ".json", context.filesDir)
    val data = JSONObject().put("passed", false).put("workload", "screen-off-pcm-v1")
        .put("scope", "Synthetic 1 Hz production queue and chunk store; no microphone, playback, app UI, energy, or 10-minute steady state")
    val format = PcmSampleFormat.PCM_16
    val seconds = 16
    val count = 48_000 * format.bytesPerSample
    val source = ByteArray(count) { (it * 19 + it / 131).toByte() }
    val storage = CaptureIoCoordinator.Storage(CapturePcmBudget.forFormat(48_000, 1, format.bytesPerSample))
    val store = PersistentAudioChunkStore(root, overwriteOldest = false)
    val worker = HandlerThread("paced-qa-writer").apply { start() }
    val writer = Handler(worker.looper)
    val done = CountDownLatch(1)
    val error = AtomicReference<Throwable>()
    var read = 0
    var written = 0
    var beginningCpu = 0L
    var beginningWall = 0L
    var start = 0L
    fun suspect(failure: Throwable) { error.compareAndSet(null, failure); done.countDown() }
    val fake = object : CaptureAudioInput {
        override val state = AudioRecord.STATE_INITIALIZED
        override val recordingState = AudioRecord.RECORDSTATE_RECORDING
        override fun startRecording(): Unit = error("Unexpected native start")
        override fun stop(): Unit = error("Unexpected native stop")
        override fun release(): Unit = error("Unexpected native release")
        override fun read(buffer: ByteBuffer, sizeInBytes: Int, readMode: Int): Int {
            check(sizeInBytes == count && readMode == AudioRecord.READ_BLOCKING && read < seconds)
            val deadline = start + (read + 1) * 1000L
            SystemClock.sleep((deadline - SystemClock.elapsedRealtime()).coerceIn(0L, 1000L))
            buffer.put(source)
            buffer.putInt(0, read++)
            return count
        }
    }
    fun pss(): Int {
        check(!power.isInteractive) { "Display woke; discard this trial" }
        return Debug.MemoryInfo().let { Debug.getMemoryInfo(it); it.totalPss.also { k -> check(k > 0) } }
    }
    fun waitFor(handler: Handler, body: () -> Unit) {
        val task = FutureTask { body() }
        check(handler.post(task))
        task.get(5, TimeUnit.SECONDS)
    }
    val coordinator = CaptureIoCoordinator(writer, { _, packet, bytes ->
        check(packet.lease.sequence == written.toLong() + 1 && packet.byteCount == count)
        check(store.append(bytes, 0, count) == count)
        store.syncActivePayloadToDisk()
        if (++written == 3) { data.put("pss_kib_begin", pss()); beginningCpu = Process.getElapsedCpuTime()
            beginningWall = SystemClock.elapsedRealtime() }
        if (written == seconds) {
            data.put("cpu_ms", Process.getElapsedCpuTime() - beginningCpu)
                .put("window_ms", SystemClock.elapsedRealtime() - beginningWall).put("pss_kib_end", pss())
            done.countDown()
        }
    }, { _, failure -> suspect(failure) }, ::suspect, ::suspect)
    var installed: CaptureIoCoordinator.Input? = null
    try {
        store.configure(RetentionMode.SIZE, 4_194_304L, 48_000, 1, format)
        data.put("pss_kib_idle", pss())
        waitFor(writer) {
            installed = coordinator.install(fake, 1, 1, storage, { ring ->
                if (read >= seconds || error.get() != null) { ring.stop(true); null }
                else checkNotNull(ring.reserve(CaptureReadIdentity(1, 1, 1, 0, 48_000, 1, 2, 2, read.toLong()), count))
            }, { true }, { false })
        }
        start = SystemClock.elapsedRealtime()
        coordinator.resumeInput()
        check(done.await(23, TimeUnit.SECONDS))
        error.get()?.let { throw it }
        val input = checkNotNull(installed)
        waitFor(input.handler) { }
        waitFor(writer) { check(coordinator.detach(fake)) }
        input.thread.join(3000)
        check(!input.thread.isAlive && read == seconds && written == seconds && storage.ring.isDrained())
        check(data.getLong("window_ms") in 11_500L..15_000L) { "Device did not stay on the expected cadence" }
        store.close()
        val expected = MessageDigest.getInstance("SHA-256")
        ByteBuffer.wrap(source).order(ByteOrder.nativeOrder()).also { reference ->
            repeat(seconds) { reference.putInt(0, it); expected.update(source) }
        }
        val observed = MessageDigest.getInstance("SHA-256")
        PersistentAudioChunkStore(root).use { reopened ->
            check(reopened.countFilledBytes() == count.toLong() * seconds)
            checkNotNull(reopened.acquireRange(0.0, seconds.toDouble())).use { range ->
                range.readNormalized(48_000, 1, format) { bytes, offset, length ->
                    observed.update(bytes, offset, length); length
                }
            }
        }
        check(expected.digest().contentEquals(observed.digest()))
        data.put("reopened_pcm_bytes", count * seconds).put("passed", true)
        report.appendLine("PASS capture_paced_memory exact_reopened_pcm=true")
    } finally {
        installed?.thread?.quitSafely()
        worker.quitSafely()
        installed?.thread?.join(3000)
        worker.join(3000)
        check(!worker.isAlive && installed?.thread?.isAlive != true)
        store.close() // Idempotent; all owned threads have finished.
        root.deleteRecursively()
        out.writeText(data.toString(2))
        report.appendLine("capture_paced_memory evidence=${out.absolutePath}")
    }
}
