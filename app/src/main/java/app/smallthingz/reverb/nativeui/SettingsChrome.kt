package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.LibraryRouter

/** Low nibble is the render plan. Keep input bits alongside it for calibration ticks. */
internal class SettingsChrome private constructor(private val word: Int) {
    val undo get() = word and 1 != 0
    val doneEnabled get() = word and 2 != 0
    val navigationEnabled get() = word and 4 != 0
    val interceptBack get() = word and 8 != 0

    // Same bind key as the original toolbar: low seven facts plus effective navigation.
    // A system Back ownership change alone must not rebind or replay the hint.
    val toolbarKey get() = (word ushr 4 and 127) or ((word and 4) shl 5)

    companion object {
        fun project(changed: Boolean, saving: Boolean, calibrating: Boolean, tile: Boolean,
            duration: Boolean, permission: Boolean, editors: Boolean, loadingBack: Boolean,
            active: Boolean, blockHydration: Boolean, previous: SettingsChrome? = null): SettingsChrome {
            var facts = 0
            if (changed) facts = facts or 1
            if (saving) facts = facts or 2
            if (calibrating) facts = facts or 4
            if (tile) facts = facts or 8
            if (duration) facts = facts or 16
            if (permission) facts = facts or 32
            if (editors) facts = facts or 64
            if (loadingBack) facts = facts or 128
            if (active) facts = facts or 256
            if (blockHydration) facts = facts or 512
            if (previous != null && previous.word ushr 4 == facts) return previous
            return SettingsChrome((facts shl 4) or LibraryRouter.route(0x53540000, facts))
        }
    }
}
