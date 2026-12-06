package app.smallthingz.reverb

import android.content.Context
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.LibraryTimeReadout
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.nativecomponents.reverb.libraryReadoutText

internal fun publishedRangeView(id: String): NativeLibraryRangeView? =
    RangeViewSlots.published(id) as? NativeLibraryRangeView

internal fun bindTimeReadout(id: String, contentHost: FrameLayout): LibraryTimeReadout? {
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
    libraryReadoutText(context, R.string.recording_playback_preparing, unit, trim, preparing)

internal fun LibraryTimeReadout.update(detail: NativeLibraryDetail) =
    update(detail.trimming, detail.readoutPreparing, detail.firstReadoutMillis, detail.lastReadoutMillis)
