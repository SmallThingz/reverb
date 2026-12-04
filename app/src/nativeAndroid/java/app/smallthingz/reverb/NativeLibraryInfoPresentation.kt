package app.smallthingz.reverb

import android.content.Context
import android.util.Log
import android.view.View
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One expanded Info row. The renderer admits a lookup after placing its current control. */
internal class NativeLibraryInfoPresentation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val rowIo: CoroutineDispatcher,
    private val describeLocation: (Context, RecordingEntity) -> String,
    private val changed: () -> Unit,
) : View.OnAttachStateChangeListener, AutoCloseable {
    private data class Key(val id: String, val name: String, val directory: String,
        val storage: RecordingStorageType, val mime: String, val codec: String, val locales: String)

    private var key: Key? = null
    private var recording: RecordingEntity? = null
    private var anchor: View? = null
    private var lookup: Job? = null
    private var resolved: String? = null
    private var closed = false

    val location: String get() = resolved ?: context.getString(R.string.recording_details_loading)

    fun bind(recording: RecordingEntity) {
        if (closed) return
        val next = Key(recording.id, recording.displayName, recording.directoryId, recording.storageType,
            recording.mimeType, recording.codecSummary, context.resources.configuration.locales.toLanguageTags())
        if (key != next) {
            anchor?.let(::unmount)
            key = next
            resolved = null
        }
        this.recording = recording
    }

    fun mount(view: View) {
        if (closed) return
        val row = recording ?: return
        // Configuration delivery can re-place the current page before the screen publishes again.
        val wasResolved = resolved != null
        bind(row)
        if (wasResolved && resolved == null) changed()
        if (closed || recording !== row) return
        if (view !== anchor) anchor?.let(::unmount)
        if (!eligible(view)) {
            unmount(view)
            return
        }
        if (anchor == null) {
            anchor = view
            view.addOnAttachStateChangeListener(this)
        }
        if (resolved != null || lookup != null) return
        val admitted = key
        val pending = scope.launch(start = CoroutineStart.LAZY) {
            val value = try {
                withContext(rowIo) { describeLocation(context.applicationContext, row) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                Log.w("RecordingInfo", "Could not describe recording location", failure)
                row.id
            }
            ensureActive()
            if (anchor !== view || key != admitted || closed) return@launch
            if (!eligible(view)) {
                unmount(view)
                return@launch
            }
            lookup = null
            resolved = value
            changed()
        }
        lookup = pending
        pending.start()
    }

    private fun eligible(view: View) = view.isAttachedToWindow && view.isShown &&
        view.windowVisibility == View.VISIBLE

    fun unmount(view: View) {
        if (view !== anchor) return
        anchor = null
        view.removeOnAttachStateChangeListener(this)
        lookup?.cancel()
        lookup = null
    }

    override fun onViewAttachedToWindow(view: View) = Unit
    override fun onViewDetachedFromWindow(view: View) = unmount(view)

    override fun close() {
        closed = true
        anchor?.let(::unmount)
        key = null
        recording = null
        resolved = null
    }
}
