package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryPlayerTimeText
import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryPlayerTimeUnit

import android.content.Context
import android.text.TextUtils
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import app.smallthingz.nativecomponents.reverb.PlayerTime
import app.smallthingz.nativecomponents.reverb.RangeViewSlots

internal fun publishedRangeView(id: String): NativeLibraryRangeView? =
    RangeViewSlots.published(id) as? NativeLibraryRangeView

internal fun bindTimeReadout(id: String, contentHost: FrameLayout): NativeLibraryTimeReadout? {
    val view = publishedRangeView(id) ?: return null
    val rangePlane = view.parent as? FrameLayout ?: return null
    if (!view.isAttachedToWindow || !contentHost.isAttachedToWindow ||
        rangePlane.parent !== contentHost.parent) return null
    return view.timeReadout?.also {
        it.bind(contentHost, contentHost.findViewWithTag(id + ".position"), contentHost.findViewWithTag(id + ".duration"))
    }
}

internal val NativeLibraryDetail.firstReadoutMillis get() = if (trimming) start else cursor
internal val NativeLibraryDetail.lastReadoutMillis get() = if (trimming) end else duration

internal fun nativeLibraryReadoutText(context: Context, unit: Long, trim: Boolean, preparing: Boolean): String =
    if (preparing) context.getString(R.string.recording_playback_preparing)
    else PlayerTime.nativeLibraryPlayerTimeText(unit, trim)

/** Numeric text is visible; only Trim adds a boundary name and its numeric state. */
internal class NativeLibraryTimeReadout(id: String, private val remeasure: () -> Unit) {
    private class Label(val id: String, val boundary: Int) {
        var view: TextView? = null
        var unit = -1L
        private var rawMillis = 0

        fun nextUnit(millis: Int, trim: Boolean, modeChanged: Boolean): Long {
            if (!modeChanged && unit >= 0 && millis == rawMillis) return unit
            rawMillis = millis
            return nativeLibraryPlayerTimeUnit(millis, trim)
        }

        private var named = false
        private var previousName: CharSequence? = null
        private var previousState: CharSequence? = null
        private var writtenName: CharSequence? = null
        private var writtenState: CharSequence? = null

        private fun releaseNames(target: TextView) {
            if (!named) return
            if (TextUtils.equals(target.contentDescription, writtenName)) target.contentDescription = previousName
            if (TextUtils.equals(ViewCompat.getStateDescription(target), writtenState))
                ViewCompat.setStateDescription(target, previousState)
            named = false
            previousName = null
            previousState = null
            writtenName = null
            writtenState = null
        }

        fun attach(next: TextView?) {
            if (view !== next) {
                view?.takeIf { it.tag == id }?.let(::releaseNames)
                // Never write to a retagged View. A later bind is a new lease.
                named = false
                previousName = null
                previousState = null
                writtenName = null
                writtenState = null
                view = next
            }
        }

        fun write(trim: Boolean, preparing: Boolean) {
            val target = view?.takeIf { it.tag == id } ?: return
            val text = nativeLibraryReadoutText(target.context, unit, trim, preparing)
            if (!TextUtils.equals(target.text, text)) {
                target.text = text
                app.smallthingz.reverb.nativeui.ReverbAndroidTypography.refreshPlayerTimestamp(target)
            }
            if (!trim) { releaseNames(target); return }
            if (!named) {
                previousName = target.contentDescription
                previousState = ViewCompat.getStateDescription(target)
                named = true
            }
            val name = target.context.getString(boundary)
            val state = if (preparing) nativeLibraryPlayerTimeText(unit, true) else text
            writtenName = name
            writtenState = state
            if (!TextUtils.equals(target.contentDescription, name)) target.contentDescription = name
            if (!TextUtils.equals(ViewCompat.getStateDescription(target), state)) ViewCompat.setStateDescription(target, state)
        }
    }

    private val first = Label(id + ".position", R.string.trim_start_accessibility)
    private val last = Label(id + ".duration", R.string.trim_end_accessibility)
    private var trim = false
    private var preparing = false

    private var plane: android.widget.FrameLayout? = null

    fun bind(host: android.widget.FrameLayout, positionView: TextView?, durationView: TextView?) {
        plane = host
        first.attach(positionView)
        last.attach(durationView)
        first.write(trim, preparing)
        last.write(trim, false)
    }

    fun unbindFrom(host: android.widget.FrameLayout?) {
        if (plane === host) unbind()
    }

    fun unbind() {
        plane = null
        first.attach(null)
        last.attach(null)
    }

    fun update(detail: NativeLibraryDetail) {
        val modeChanged = trim != detail.trimming
        val wasPreparing = preparing
        trim = detail.trimming
        preparing = detail.readoutPreparing
        val a = first.nextUnit(detail.firstReadoutMillis, trim, modeChanged)
        val b = last.nextUnit(detail.lastReadoutMillis, trim, modeChanged)
        if (!modeChanged && preparing == wasPreparing && a == first.unit && b == last.unit) return
        // Numeric glyphs are fixed-pitch ASCII. Only a change of timer field widths,
        // mode or localized Preparing text can change the requested geometry.
        val reshape = first.unit >= 0 && (modeChanged || preparing != wasPreparing ||
            (!preparing && widthClass(a, trim) != widthClass(first.unit, trim)) ||
            widthClass(b, trim) != widthClass(last.unit, trim))
        if (modeChanged || preparing != wasPreparing || a != first.unit) {
            first.unit = a
            first.write(trim, preparing)
        }
        if (modeChanged || b != last.unit) {
            last.unit = b
            last.write(trim, false)
        }
        if (reshape) remeasure()
    }

    // Int milliseconds are at most 596 hours. Distinguish M:SS, MM:SS,
    // H:MM:SS, HH:MM:SS, HHH:MM:SS. Trim's ".d" suffix is constant.
    private fun widthClass(unit: Long, trim: Boolean): Int {
        val seconds = if (trim) unit / 10 else unit
        return when {
            seconds < 600 -> 0
            seconds < 3600 -> 1
            seconds < 36000 -> 2
            seconds < 360000 -> 3
            else -> 4
        }
    }
}
