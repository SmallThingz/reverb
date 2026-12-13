package app.smallthingz.reverb

import java.io.DataOutputStream
import java.io.File
import kotlin.random.Random

fun main(args: Array<String>) {
    val random = Random(618)
    val writer = CaptureWriter
    val rates = intArrayOf(0, 8000, 44100, 48000, 96000)
    val frames = intArrayOf(0, 1, 2, 4, 8)
    val boundaryBytes = intArrayOf(0, 1, 127, 128, 129, 512, 65_536, 65_537)
    DataOutputStream(File(args[0]).outputStream().buffered()).use { out ->
        repeat(2200) { i ->
            val rate = rates[i % rates.size]
            val width = frames[random.nextInt(frames.size)]
            val limit = random.nextLong(28800)
            val used = random.nextLong(28800)
            val payload = random.nextLong(4096)
            val time = if (i % 11 == 0) Double.NaN else random.nextDouble(1800.0)
            val mode = random.nextInt(-1, 4)
            val count = random.nextInt(127)
            out.writeLong(writer.available(mode, limit, used, time, rate, width))
            out.writeLong(writer.limit(mode, limit, rate, width))
            out.writeLong(writer.trim(mode, limit, used, time, payload, rate, width))
            out.writeLong(writer.loopCut(mode, limit, used, time, payload, rate, width, i % 3 == 0, i % 7 == 0))
            out.writeInt(writer.plan(count, mode, limit, used, time, rate, width, payload))
            out.writeLong(writer.recover(used, width, i % 2 == 0, payload, count.toLong()))
            out.writeInt(writer.prefix(used, used + payload, count, width))

            val bytes = random.nextBytes(boundaryBytes[i % boundaryBytes.size])
            out.writeInt(writer.checkpoint(bytes))
            out.writeLong(writer.indexSpan(bytes, count, i.toLong(), i.toLong() + 256))
            out.writeInt(writer.encodeIndex(bytes, random.nextInt(4), count, i.toLong(), random.nextInt()))
            out.write(bytes)
            val ids = IntArray(i % 137) {
                (if (i % 5 == 0) random.nextInt(22) else random.nextInt())
            }
            out.writeInt(writer.orderRecovered(ids, if (i % 2 == 0) -1L else random.nextInt().toUInt().toLong()))
            ids.forEach(out::writeInt)

            val tile = LongArray(if (i % 2 == 0) 198 else 199)
            repeat(32) { row ->
                val p = 6 + row * 6
                tile[p] = random.nextLong(36000)
                tile[p + 1] = 48000
                tile[p + 3] = random.nextLong(36000)
            }
            out.writeBoolean(writer.window(tile, i % 33, i % 3, 48000, 0.1, 1.1, -1))
            out.writeInt(writer.oneShotSuffix(tile, i % 49, mode, limit, i % 2 == 0))
            tile.forEach(out::writeLong)
        }
    }
    println("28,600 CaptureWriter JNI calls")
}
