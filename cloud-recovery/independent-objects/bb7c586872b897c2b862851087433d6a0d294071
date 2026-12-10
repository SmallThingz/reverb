package app.smallthingz.reverb

import android.os.Bundle
import app.smallthingz.nativecomponents.reverb.AboutBackdrop

/** The renderer normally keeps Home mounted under About. A recreated Activity needs its
 * last presentation until Back resumes the live caller. Keep this transient Android saved
 * state bounded, just like the rest of the Activity's Binder transaction. */
internal class NativeAboutBackdrop(val route: String, val page: NativePage, val scroll: Int) {
    companion object {
        const val KEY = "reverb.native.about.backdrop"

        fun save(packet: ByteArray?, scroll: Int): Bundle = Bundle().apply {
            packet?.let { AboutBackdrop.retain(it) }?.let {
                putByteArray("packet", it)
                putInt("scroll", scroll)
            }
        }

        fun restore(state: Bundle?): NativeAboutBackdrop? {
            val bytes = state?.getByteArray("packet") ?: return null
            val plan = AboutBackdrop.replay(bytes, state.getInt("scroll")) ?: return null
            // Materialize Java UTF-8 exactly as before, including replacement of malformed input.
            fun text(start: Int, end: Int) = String(bytes, start, end - start, Charsets.UTF_8)
            val route = text(4, plan[1])
            val title = text(plan[1] + 4, plan[2])
            var start = plan[2] + 8 // row count and first length
            val items = List((plan.size - 3) / 4) { row ->
                val i = 3 + 4 * row
                val flags = plan[i + 3]
                val end = flags and 0x1ffff
                val item = NativeItem(text(start, plan[i]), text(plan[i] + 4, plan[i + 1]),
                    text(plan[i + 1] + 4, plan[i + 2]), text(plan[i + 2] + 4, end),
                    (flags and 0x20000) != 0, (flags and 0x40000) != 0)
                start = end + 6 // previous flags and next length
                item
            }
            return NativeAboutBackdrop(route, NativePage(title, items), plan[0])
        }
    }
}
