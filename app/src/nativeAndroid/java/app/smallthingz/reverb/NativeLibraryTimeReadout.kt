package app.smallthingz.reverb

import android.widget.TextView

/** The retained range updates the mounted time labels without republishing the catalog. */
internal class NativeLibraryTimeReadout(id: String) {
    private class Label(val id: String, val title: Int) {
        var view: TextView? = null
        var unit = -1L
        fun write(trim: Boolean) {
            val target = view?.takeIf { it.tag == id } ?: return
            val text = target.context.getString(title) + "\n" + nativeLibraryPlayerTimeText(unit, trim)
            if (!android.text.TextUtils.equals(target.text, text)) target.text = text
        }
    }

    private val position = Label(id + ".position", R.string.native_library_seek_time)
    private val duration = Label(id + ".duration", R.string.recording_details_duration)
    private var trim = false

    fun bind(positionView: TextView?, durationView: TextView?) {
        position.view = positionView
        duration.view = durationView
        position.write(trim)
        duration.write(trim)
    }

    fun unbind() {
        position.view = null
        duration.view = null
    }

    fun update(cursor: Int, total: Int, trimming: Boolean) {
        val modeChanged = trim != trimming
        trim = trimming
        val nextPosition = nativeLibraryPlayerTimeUnit(cursor, trim)
        if (modeChanged || nextPosition != position.unit) {
            position.unit = nextPosition
            position.write(trim)
        }
        val nextDuration = nativeLibraryPlayerTimeUnit(total, trim)
        if (modeChanged || nextDuration != duration.unit) {
            duration.unit = nextDuration
            duration.write(trim)
        }
    }
}
