package app.smallthingz.reverb

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.lang.management.ManagementFactory
import java.security.DigestInputStream
import java.security.MessageDigest
import kotlin.random.Random

private fun le(bytes: Int, write: (ByteBuffer) -> Unit): ByteArray =
    ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN).also(write).array()

private fun chunk(id: String, bytes: ByteArray) = id.toByteArray() +
    le(4) { it.putInt(bytes.size) } + bytes + ByteArray(bytes.size and 1)

private fun fmt(code: Int, channels: Int, rate: Int, extra: Int, mismatch: Int) = chunk("fmt ", le(16 + extra) {
    val width = if (code == 3) 4 else code
    val stride = width * channels
    it.putShort((if (code == 3) 3 else 1).toShort())
    it.putShort(channels.toShort())
    it.putInt(rate)
    it.putInt(rate * stride + (if (mismatch == 1) 1 else 0))
    it.putShort((stride + (if (mismatch == 2) 1 else 0)).toShort())
    it.putShort((width * 8).toShort())
})

private fun wave(chunks: List<ByteArray>): ByteArray = "RIFF".toByteArray() +
    le(4) { it.putInt(4 + chunks.sumOf { c -> c.size }) } +
    "WAVE".toByteArray() + chunks.fold(byteArrayOf()) { acc, next -> acc + next }

// Exposes premature reads and null-vs-I/O distinction, and simulates a
// provider that sometimes returns zero in its bulk read overload.
private class Source(private val bytes: ByteArray, val failure: Int, val fragment: Boolean) : InputStream() {
    var consumed = 0
    private var calls = 0
    override fun read(): Int {
        if (consumed == failure) throw IOException("injected read failure at $failure")
        return if (consumed == bytes.size) -1 else bytes[consumed++].toInt() and 255
    }

    override fun read(into: ByteArray, offset: Int, len: Int): Int {
        if (consumed == failure) throw IOException("injected read failure at $failure")
        if (consumed == bytes.size) return -1
        if (fragment && ++calls % 3 == 0) return 0
        val width = if (fragment) 1 + (calls % 19) else len
        val n = minOf(len, width, bytes.size - consumed, if (failure < 0) len else failure - consumed)
        bytes.copyInto(into, offset, consumed, consumed + n)
        consumed += n
        return n
    }
}

private fun <T> outcome(block: () -> T): Any? = try {
    block()
} catch (e: IOException) {
    e.javaClass.name to e.message
}

fun main() {
    val rand = Random(774)
    val path = Files.createTempFile("reverb-wave-check", ".wav")
    var streaming = 0
    var seekable = 0
    try {
        repeat(3200) { trial ->
            val code = rand.nextInt(1, 4)
            val rate = listOf(1, 8000, 16_000, 44100, 48_000, 96_000, Int.MAX_VALUE)[rand.nextInt(7)]
            val channels = rand.nextInt(1, 3)
            val front = fmt(code, if (trial % 12 == 0) 3 else channels, rate, rand.nextInt(5),
                if (trial % 11 == 0) 1 + rand.nextInt(2) else 0)
            val audio = chunk("data", rand.nextBytes(rand.nextInt(2049)))
            val parts = arrayListOf(front, audio)
            if (trial % 5 == 0) parts += chunk("JUNK", rand.nextBytes(rand.nextInt(21)))
            if (trial % 11 == 1) parts += front
            if (trial % 11 == 2) parts += audio
            if (trial % 11 == 3) parts.remove(audio)
            if (trial % 11 == 4) parts.remove(front)
            if (trial % 2 == 0) parts.shuffle(rand)
            var bytes = wave(parts)
            when (trial % 8) {
                0 -> bytes = bytes.copyOf(rand.nextInt(bytes.size))
                1 -> bytes += byteArrayOf(0, 1)
                2 -> bytes[rand.nextInt(bytes.size)] = rand.nextInt(256).toByte()
                3 -> bytes = byteArrayOf(0, 0, 0)
            }
            Files.write(path, bytes)
            FileChannel.open(path, StandardOpenOption.READ).use { fd ->
                val before = outcome { oracle.readWavPcmLayout(fd) }
                val after = outcome { readWavPcmLayout(fd) }
                check(before == after) { "seekable $trial: $before != $after" }
                check(fd.position() == 0L)
                seekable++
            }
            for (failure in intArrayOf(-1, rand.nextInt(bytes.size + 1))) {
                for (fragment in listOf(false, true)) {
                    val a = Source(bytes, failure, fragment)
                    val b = Source(bytes, failure, fragment)
                    val expected = outcome { oracle.recovered(a) }
                    val actual = outcome { WavReader.stream(b)?.let { it.durationMillis to it.byteCount } }
                    check(expected == actual && a.consumed == b.consumed) {
                        "stream $trial at $failure, fragment $fragment: ${a.consumed} $expected != ${b.consumed} $actual"
                    }
                    streaming++
                }
            }
        }
        for (format in PcmSampleFormat.entries) {
            for (channels in 1..2) {
                val width = channels * format.bytesPerSample
                for (frames in listOf(1, 20, 777)) {
                    val size = width * frames
                    val bytes = rand.nextBytes(size)
                    val native = buildWavHeaderBytes(8000, channels, format, size.toLong()) +
                        bytes + ByteArray(size and 1)
                    val formatChunk = fmt(format.storageCode, channels, 8000,
                        if (format == PcmSampleFormat.PCM_FLOAT) 2 else 0, 0)
                    val chunks = mutableListOf(formatChunk)
                    if (format == PcmSampleFormat.PCM_FLOAT) chunks += chunk("fact", le(4) { it.putInt(frames) })
                    chunks += chunk("data", bytes)
                    check(native.contentEquals(wave(chunks)))
                }
            }
        }
        val fixture = wave(listOf(fmt(2, 1, 8000, 0, 0), chunk("data", rand.nextBytes(14_000))))
        val want = MessageDigest.getInstance("SHA-256").digest(fixture)
        val digest = MessageDigest.getInstance("SHA-256")
        val result = WavReader.stream(DigestInputStream(ByteArrayInputStream(fixture), digest))
        check(result?.byteCount == fixture.size.toLong() && digest.digest().contentEquals(want))
        if (System.getenv("WAV_BENCH") != null) bench(path, fixture)
        val closed = FileChannel.open(path, StandardOpenOption.READ).also { it.close() }
        check(outcome { oracle.readWavPcmLayout(closed) } == outcome { readWavPcmLayout(closed) })
    } finally {
        Files.deleteIfExists(path)
    }
    println("PASS $seekable seekable and $streaming stream checks, including interrupted I/O and extent equality")
}

private fun bench(path: Path, fixture: ByteArray) {
    val monitor = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    monitor.isThreadAllocatedMemoryEnabled = true
    @Suppress("DEPRECATION")
    val thread = Thread.currentThread().id
    fun compare(label: String, repeats: Int, first: () -> Long, second: () -> Long) {
        val times = Array(2) { mutableListOf<Long>() }
        val bytes = Array(2) { mutableListOf<Long>() }
        var sum = 0L
        repeat(24) { batch ->
            for (j in 0..1) {
                val lane = (batch + j) and 1
                val fn = if (lane == 0) first else second
                val startBytes = monitor.getThreadAllocatedBytes(thread)
                val start = System.nanoTime()
                repeat(repeats) { sum += fn() }
                val elapsed = System.nanoTime() - start
                val allocated = monitor.getThreadAllocatedBytes(thread) - startBytes
                if (batch >= 7) {
                    times[lane] += elapsed / repeats
                    bytes[lane] += allocated / repeats
                }
            }
        }
        check(sum > 0)
        fun mid(xs: List<Long>) = xs.sorted()[xs.size / 2]
        println("$label ns/call=${times.map(::mid)} B/call=${bytes.map(::mid)} (old, new)")
    }
    Files.write(path, fixture)
    FileChannel.open(path, StandardOpenOption.READ).use { fd ->
        compare("WAV seekable", 1200, { oracle.readWavPcmLayout(fd).frameCount }, { readWavPcmLayout(fd).frameCount })
    }
    compare("WAV stream", 130,
        { oracle.recovered(ByteArrayInputStream(fixture))!!.first },
        { WavReader.stream(ByteArrayInputStream(fixture))!!.durationMillis },
    )
}
