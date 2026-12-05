package app.smallthingz.reverb

import android.os.Bundle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlin.random.Random
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NativeAboutBackdropDifferentialTest {
    // Independent pre-migration stream reader. Compare the entire display model, not just acceptance.
    private fun reference(bytes: ByteArray, scroll: Int): Triple<String, NativePage, Int>? {
        if (bytes.size > 65536) return null
        val input = DataInputStream(ByteArrayInputStream(bytes))
        fun text(): String {
            val n = input.readInt()
            require(n in 0..input.available())
            return ByteArray(n).also(input::readFully).toString(Charsets.UTF_8)
        }
        return try {
            val route = text()
            val title = text()
            val count = input.readInt()
            require(count in 0..input.available() / 18)
            val rows = List(count) { NativeItem(text(), text(), text(), text(), input.readBoolean(), input.readBoolean()) }
            require(input.available() == 0 && route != "about")
            Triple(route, NativePage(title, rows), scroll.coerceAtLeast(0))
        } catch (_: java.io.IOException) { null } catch (_: IllegalArgumentException) { null }
    }

    private fun packet(count: Int, route: String = "library", title: ByteArray = byteArrayOf()): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun text(raw: ByteArray) { out.writeInt(raw.size); out.write(raw) }
            text(route.toByteArray()); text(title); out.writeInt(count)
            repeat(count) { i ->
                text("id:$i".toByteArray())
                text("à\u0000🙂".toByteArray())
                text(byteArrayOf(0xC0.toByte(), 0x80.toByte()))
                text(byteArrayOf())
                out.writeByte(if (i and 1 == 0) 0 else 0x80)
                out.writeByte(if (i and 2 == 0) 0xFF else 0)
            }
        }
        return bytes.toByteArray()
    }

    @Test fun retainAndReplayMatchBoundedStream() {
        fun compare(bytes: ByteArray, scroll: Int) {
            val expected = reference(bytes, scroll)
            val state = NativeAboutBackdrop.save(bytes, scroll)
            check(state.containsKey("packet") == (bytes.size <= 65536))
            check(state.containsKey("scroll") == (bytes.size <= 65536))
            if (bytes.size <= 65536) check(state.getByteArray("packet") === bytes && state.getInt("scroll") == scroll)
            fun read(bundle: Bundle) = NativeAboutBackdrop.restore(bundle)?.let { Triple(it.route, it.page, it.scroll) }
            check(read(state) == expected)
            // Restore is its own input boundary. Bypass save, including with an oversized valid-looking packet.
            check(read(Bundle().apply { putByteArray("packet", bytes); putInt("scroll", scroll) }) == expected)
        }
        check(NativeAboutBackdrop.restore(null) == null)
        check(!NativeAboutBackdrop.save(null, 7).containsKey("scroll"))
        listOf(0, 1, 31, 32, 33, 63, 64, 65, 200).forEach { compare(packet(it), it - 32) }
        val good = packet(3)
        for (size in 0..good.size) compare(good.copyOf(size), Int.MAX_VALUE)
        compare(good + byteArrayOf(0), 2)
        compare(packet(1, "about"), 1)
        compare(packet(0, "", ByteArray(65536 - 12)), -1)
        compare(packet(0, "", ByteArray(65537 - 12)), -1)
        // Exactly 64 KiB ending in a row's flags, and the maximum number of empty rows.
        val one = packet(1, "")
        compare(packet(1, "", ByteArray(65536 - one.size)), 9)
        val maxRows = (65536 - 12) / 18
        compare(ByteArray(12 + 18 * maxRows).apply {
            this[10] = (maxRows ushr 8).toByte(); this[11] = maxRows.toByte()
        }, 10)
        val random = Random(78129)
        repeat(320) {
            val damaged = good.copyOf()
            val at = random.nextInt(damaged.size)
            damaged[at] = random.nextInt(256).toByte()
            compare(damaged, random.nextInt())
        }
    }
}
