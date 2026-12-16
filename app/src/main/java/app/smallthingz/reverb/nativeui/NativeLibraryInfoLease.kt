package app.smallthingz.reverb.nativeui

import android.content.Context
import android.util.Log
import app.smallthingz.reverb.InlinePlaybackRowOwner
import app.smallthingz.reverb.LibraryRouter
import app.smallthingz.reverb.R
import app.smallthingz.reverb.RecordingEntity
import app.smallthingz.reverb.RecordingStorageType
import app.smallthingz.reverb.describeRecordingLocation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import smallthingz.ui.reverb.ReverbInlineRecordingInfo

/** One expansion lifetime, with metadata/labels cached across row binds and theme-only changes. */
internal class NativeLibraryInfoLease(
    context: Context,
    environment: ReverbViewEnvironment,
    parent: CoroutineScope,
    private val publishRows: (ReverbInlineRecordingInfo, List<Pair<String, String>>) -> Unit =
        { info, rows -> info.bind(rows) },
    private val describeLocation: suspend (RecordingEntity) -> String = { recording ->
        // FILE can resolve the app's storage directory here. Never run this in bind/layout.
        withContext(Dispatchers.IO) { describeRecordingLocation(context.applicationContext, recording) }
    },
) : LibraryInlineExpansionLease {
    private val context = context
    private val scope = CoroutineScope(parent.coroutineContext + Job(parent.coroutineContext[Job]))
    override val view = ReverbInlineRecordingInfo(context, environment)
    // Narrow projection only; never retain a recording's waveform/file
    // identity just to decide if a localized row changed.
    private class Key(recording: RecordingEntity, val locale: String) {
        val id: String = recording.id
        val name: String = recording.displayName
        val directory: String = recording.directoryId
        val storage: RecordingStorageType = recording.storageType
        val codec: String = recording.codecSummary
        val mime: String = recording.mimeType

        fun matches(recording: RecordingEntity, locale: String) = this.locale == locale &&
            id == recording.id && name == recording.displayName && directory == recording.directoryId &&
            storage == recording.storageType && codec == recording.codecSummary && mime == recording.mimeType
    }

    private class Receipt(val key: Key, val intent: Any) { var job: Job? = null }

    private var key: Key? = null
    private var load: Receipt? = null
    private var intent: Any = Any()
    private var phase = 0
    private var quietBind = -1

    // Cache a native no-work receipt. Stable holder/frame rebinds neither
    // allocate metadata keys nor cross JNI.
    private fun transition(event: Int, facts: Int = 0): Int {
        val wire = phase or (facts shl 4) or (if (load != null) 128 else 0)
        if (event == BIND && wire == quietBind) return 0
        val result = LibraryRouter.route(0x4c490000 or event, wire)
        phase = result and PHASE_MASK
        val actions = result and PHASE_MASK.inv()
        quietBind = if (event == BIND && actions == 0) wire else -1
        if (actions and RETIRE_INTENT != 0) intent = Any()
        return actions
    }

    /** Unregister first; Job.cancel can synchronously reenter this lease. */
    private fun retire(actions: Int): Receipt? {
        if (actions and CANCEL_JOB == 0) return null
        return load.also { load = null }
    }

    private fun owns(key: Key, intent: Any, receipt: Receipt?): Boolean =
        this.key === key && this.intent === intent && (receipt == null || load === receipt)

    override fun bind(recording: RecordingEntity, owner: InlinePlaybackRowOwner?, expanded: Boolean,
        screenActive: Boolean, trimRequested: Boolean) {
        if (phase and CLOSED != 0) return
        if (!expanded) {
            retire(transition(BIND))?.job?.cancel()
            return
        }
        val entry = intent
        val locale = context.resources.configuration.locales.toLanguageTags()
        if (intent !== entry) return
        val matches = key?.matches(recording, locale) == true
        val actions = transition(BIND, 1 or (if (screenActive) 2 else 0) or (if (matches) 4 else 0))
        if (actions == 0) return

        val old = retire(actions)
        val next = if (actions and RESET_KEY != 0) Key(recording, locale).also { key = it } else checkNotNull(key)
        val admitted = intent
        // Reserve before canceling/rendering. A reentrant equal bind must
        // see the reservation, but only the still-current bind may start it.
        val receipt = if (actions and START_JOB != 0) Receipt(next, admitted).also { load = it } else null
        old?.job?.cancel()
        if (actions and (SHOW_LOADING or START_JOB) == 0 || !owns(next, admitted, receipt)) return
        val labels = arrayOf(context.getString(R.string.recording_details_codec),
            context.getString(R.string.recording_details_mime), context.getString(R.string.recording_details_location))
        fun rows(location: String) = listOf(labels[0] to next.codec, labels[1] to next.mime, labels[2] to location)
        if (!owns(next, admitted, receipt)) return
        if (actions and SHOW_LOADING != 0) {
            val loading = context.getString(R.string.recording_details_loading)
            if (!owns(next, admitted, receipt)) return
            publishRows(view, rows(loading))
        }
        if (receipt == null || !owns(next, admitted, receipt)) return
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val job = checkNotNull(coroutineContext[Job])
            fun current() = owns(receipt.key, receipt.intent, receipt) && receipt.job === job
            if (!current()) return@launch
            val location = try {
                describeLocation(recording)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                Log.w("RecordingInfo", "Could not describe recording location", failure)
                recording.id // The known URI/path remains truthful; no provider probing on main.
            }
            ensureActive()
            if (!current() || transition(COMPLETE, 4) and SHOW_RESULT == 0) return@launch
            // A successful lookup is represented by the resolved phase, not
            // a retained completed Job or callback that holds the whole row.
            load = null
            publishRows(view, rows(location))
        }
        if (!owns(next, admitted, receipt)) {
            task.cancel()
            return
        }
        receipt.job = task
        task.start() // A synchronous dispatcher may complete before start returns.
    }

    override fun setEnvironment(environment: ReverbViewEnvironment) = view.bindEnvironment(environment)

    override fun setPresentationAttached(attached: Boolean) {
        if (!attached) retire(transition(DETACH))?.job?.cancel()
    }

    override fun closePresentation() {
        retire(transition(CLOSE))?.job?.cancel()
        scope.cancel()
    }

    private companion object {
        const val BIND = 0
        const val DETACH = 1
        const val CLOSE = 2
        const val COMPLETE = 3
        const val PHASE_MASK = 15
        const val CLOSED = 2
        const val RESET_KEY = 16
        const val CANCEL_JOB = 32
        const val SHOW_LOADING = 64
        const val START_JOB = 128
        const val SHOW_RESULT = 256
        const val RETIRE_INTENT = 512
    }
}
