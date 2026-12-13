package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.LibraryRouter

/** Immutable projection from reverb_ui::library_chrome. No View, callbacks or persisted state. */
internal class LibraryChrome private constructor(val count: Int, private val facts: Int, private val bits: Int) {
    val body get() = bits and 3
    fun normal(preview: Boolean) = bits and (if (preview) 8 else 4) != 0
    val selected get() = bits and 16 != 0
    val incidents get() = bits and 32 != 0
    val inlineBack get() = bits and 64 != 0
    val selectionBack get() = bits and 128 != 0
    val undo get() = bits and 256 != 0
    fun slot(index: Int) = (bits ushr (10 + index * 5)) and 31

    companion object {
        fun project(previous: LibraryChrome?, count: Int, busy: Boolean, canDelete: Boolean,
            incidents: Boolean, normal: Boolean, empty: Boolean = false, failed: Boolean = false,
            loaded: Boolean = false, refreshing: Boolean = false, active: Boolean = false,
            inlineOpen: Boolean = false, undo: Boolean = false): LibraryChrome {
            var flags = 0
            if (empty) flags = flags or 1
            if (failed) flags = flags or 2
            if (loaded) flags = flags or 4
            if (refreshing) flags = flags or 8
            if (active) flags = flags or 16
            if (inlineOpen) flags = flags or 32
            if (busy) flags = flags or 64
            if (canDelete) flags = flags or 128
            if (incidents) flags = flags or 256
            if (normal) flags = flags or 512
            if (undo) flags = flags or 1024
            if (previous != null && previous.count == count && previous.facts == flags) return previous
            return LibraryChrome(count, flags, LibraryRouter.route(0x4c430000 or flags, count))
        }
    }
}

/** An immutable menu plan, never a lease on a row or an action target. */
internal class RecordingMenu private constructor(private val facts: Int, private val bits: Int) {
    val hide get() = bits == 0
    val awaitingLayout get() = bits == 1
    val replace get() = bits and 3 == 3
    fun slot(index: Int) = (bits ushr (2 + 5 * index)) and 31

    fun project(requested: Boolean, laidOut: Boolean, active: Boolean, sameLifetime: Boolean,
                busy: Boolean, canDelete: Boolean): RecordingMenu {
        var flags = 0
        if (requested) flags = flags or 1
        if (laidOut) flags = flags or 2
        if (active) flags = flags or 4
        if (sameLifetime) flags = flags or 8
        if (busy) flags = flags or 16
        if (canDelete) flags = flags or 32
        if (flags == facts) return this
        return RecordingMenu(flags, LibraryRouter.route(0x4c4d0000, flags))
    }

    companion object { val Initial = RecordingMenu(-1, 0) }
}
