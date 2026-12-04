package app.smallthingz.reverb

import android.os.Bundle
import java.io.ByteArrayInputStream
import java.io.DataInputStream

/** The renderer normally keeps Home mounted under About. A recreated Activity needs its
 * last presentation until Back resumes the live caller. Keep this transient Android saved
 * state bounded, just like the rest of the Activity's Binder transaction. */
internal class NativeAboutBackdrop(val route: String, val page: NativePage, val scroll: Int) {
    companion object {
        const val KEY = "reverb.native.about.backdrop"

        fun save(packet: ByteArray?, scroll: Int): Bundle = Bundle().apply {
            if (packet != null && packet.size <= 64 * 1024) {
                putByteArray("packet", packet)
                putInt("scroll", scroll)
            }
        }

        fun restore(state: Bundle?): NativeAboutBackdrop? {
            val bytes = state?.getByteArray("packet") ?: return null
            if (bytes.size > 64 * 1024) return null
            val input = DataInputStream(ByteArrayInputStream(bytes))
            fun string(): String {
                val length = input.readInt()
                require(length in 0..input.available())
                return ByteArray(length).also(input::readFully).toString(Charsets.UTF_8)
            }
            return try {
                val route = string()
                val title = string()
                val count = input.readInt()
                require(count in 0..input.available() / 18)
                val items = List(count) {
                    NativeItem(string(), string(), string(), string(), input.readBoolean(), input.readBoolean())
                }
                require(input.available() == 0 && route != "about")
                NativeAboutBackdrop(route, NativePage(title, items), state.getInt("scroll").coerceAtLeast(0))
            } catch (_: java.io.IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
