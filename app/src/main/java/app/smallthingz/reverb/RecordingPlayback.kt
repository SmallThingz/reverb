package app.smallthingz.reverb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class RecordingPlaybackState(
    val recording: RecordingEntity? = null,
    val prepared: Boolean = false,
    val playing: Boolean = false,
    val positionMillis: Int = 0,
    val durationMillis: Int = 0,
    val generation: Long = 0,
    val wantsPlayback: Boolean = false,
    val transportIntentRevision: Long = 0,
    val playbackAnchor: PlaybackPositionAnchor? = null,
) {
    fun matches(candidate: RecordingEntity): Boolean = recording?.let {
        samePlaybackRecording(it, candidate)
    } == true
}

internal fun samePlaybackRecording(first: RecordingEntity, second: RecordingEntity): Boolean =
    first.id == second.id && first.storageType == second.storageType &&
        first.fileIdentity.isNotBlank() && first.fileIdentity == second.fileIdentity &&
        first.sizeBytes == second.sizeBytes

/** No UI owners or callbacks cross the started-service handoff. Only the latest start is retained. */
@androidx.annotation.MainThread
internal object RecordingPlayback {
    private val mutableState = MutableStateFlow(RecordingPlaybackState())
    val state: StateFlow<RecordingPlaybackState> = mutableState.asStateFlow()
    private var nextRequest = 0L
    private var nextOwner = 0L
    private var pending: Start? = null
    private var service: RecordingPlaybackService? = null
    private val scrubAuthorities = RecordingScrubAuthorities()
    private val positionObservers = PlaybackPositionObservers { service?.positionObservationChanged() }
    internal data class Start(val token: Long, val recording: RecordingEntity, val positionMillis: Int?)

    fun play(context: Context, recording: RecordingEntity, positionMillis: Int? = null): Boolean {
        if (RecordingDeletionConsent.holdsPlayback(recording)) return false
        val app = context.applicationContext
        val retained = state.value
        val matching = retained.matches(recording)
        val cursor = PlaybackWire.transfer(0, retained.positionMillis.toLong(),
            positionMillis?.toLong() ?: Long.MAX_VALUE, matching,
            positionMillis == null && matching && service?.ownsRecording(recording) == true)
        val request = Start(++nextRequest, recording, if (cursor == Long.MAX_VALUE) null else cursor.toInt())
        pending = request
        // Incoming intent revokes a primed/playing scrub before service delivery can be delayed.
        scrubAuthorities.revoke()
        return try {
            val started: ComponentName? = app.startForegroundService(Intent(app, RecordingPlaybackService::class.java)
                    .putExtra(RecordingPlaybackService.EXTRA_REQUEST, request.token))
            checkNotNull(started) { "Playback service start was rejected" }
            true
        } catch (error: Exception) {
            releaseStart(2, request.token, pending === request)
            reportPlaybackFailure(app, error)
            false
        }
    }

    private fun releaseStart(event: Int, token: Long, matches: Boolean, attached: Boolean = true): Start? {
        val slot = pending ?: return null
        if (PlaybackWire.transfer(event, slot.token, token, matches, attached) != 1L) return null
        pending = null
        return slot
    }
    private fun cancelMatching(recording: RecordingEntity) {
        val slot = pending ?: return
        releaseStart(3, slot.token, samePlaybackRecording(slot.recording, recording))
    }
    internal fun takeStart(token: Long): Start? = releaseStart(1, token, true)
    internal fun hasPendingStart(): Boolean = pending != null
    internal fun cancelPendingStartFor(owner: RecordingPlaybackService) {
        val slot = pending ?: return
        releaseStart(3, slot.token, owner.ownsRecording(slot.recording), service === owner)
    }
    internal fun nextGeneration(): Long = ++nextOwner
    internal fun positionObserved(): Boolean = positionObservers.observed
    fun observePosition(token: Any, visible: Boolean) {
        positionObservers.observe(token, visible)
    }
    internal fun attach(owner: RecordingPlaybackService) {
        if (service !== owner) scrubAuthorities.revoke()
        service = owner
    }
    internal fun detach(owner: RecordingPlaybackService) {
        if (service === owner) { scrubAuthorities.retireServiceOwner(); service = null }
    }
    internal fun revokeScrub(owner: RecordingPlaybackService) {
        if (service === owner) scrubAuthorities.revoke()
    }
    internal fun retireServiceScrub(owner: RecordingPlaybackService) {
        if (service === owner) scrubAuthorities.retireServiceOwner()
    }
    internal fun publish(owner: RecordingPlaybackService, value: RecordingPlaybackState) {
        if (service !== owner) return
        // StateFlow delivery can queue behind the worker's Main acknowledgement. Revoke now.
        scrubAuthorities.published(value.generation, value.transportIntentRevision, value.prepared && value.recording != null)
        mutableState.value = value
    }
    private fun RecordingPlaybackState.admit(recording: RecordingEntity) =
        scrubMode(matches(recording), service?.ownsRecording(recording) == true, pending != null)

    fun canScrub(recording: RecordingEntity): Boolean = mutableState.value.admit(recording) != 0
    fun acquireScrub(recording: RecordingEntity): RecordingScrubAuthority? {
        val value = mutableState.value
        val mode = value.admit(recording)
        val key = value.scrubKey(mode) ?: return null
        return scrubAuthorities.acquire(key, resumePlayback = mode == SCRUB_RESUME,
            playbackAudioSessionId = service?.scrubAudioSessionId(recording, key))
    }
    fun isScrubCurrent(recording: RecordingEntity, authority: RecordingScrubAuthority): Boolean {
        if (!scrubAuthorities.owns(authority)) return false
        val key = authority.key
        val value = mutableState.value
        val mode = value.admit(recording)
        return mode != 0 && key.retainedIdle == (mode == SCRUB_RETAINED) &&
            key.generation == value.generation && key.transportIntentRevision == value.transportIntentRevision
    }
    fun finishScrub(authority: RecordingScrubAuthority) = scrubAuthorities.finish(authority)
    fun pause(recording: RecordingEntity) {
        cancelMatching(recording)
        if (!pauseRetained(recording)) service?.pauseMatching(recording)
    }
    fun pauseCurrent() {
        pending = null
        scrubAuthorities.revoke()
        val recording = mutableState.value.recording
        if (recording == null || !pauseRetained(recording)) service?.pauseCurrent()
    }
    private fun pauseRetained(recording: RecordingEntity): Boolean {
        if (mutableState.value.admit(recording) != SCRUB_RETAINED) return false
        updateRetainedPosition(mutableState.value.positionMillis)
        return true
    }
    private fun updateRetainedPosition(positionMillis: Int) {
        scrubAuthorities.revoke()
        val value = mutableState.value
        mutableState.value = value.copy(
            positionMillis = positionMillis.coerceIn(0, value.durationMillis),
            transportIntentRevision = value.transportIntentRevision + 1L,
            playbackAnchor = null,
        )
    }
    fun suspendForGesture(recording: RecordingEntity, authority: RecordingScrubAuthority) {
        if (scrubAuthorities.owns(authority)) service?.suspendForGestureMatching(recording, authority)
    }
    fun seek(recording: RecordingEntity, positionMillis: Int, resume: Boolean) {
        if (!resume && mutableState.value.admit(recording) == SCRUB_RETAINED) {
            updateRetainedPosition(positionMillis)
        } else service?.seekMatching(recording, positionMillis, resume)
    }
    fun stop(recording: RecordingEntity) {
        cancelMatching(recording)
        service?.stopMatching(recording)
        if (service?.ownsRecording(recording) != true && mutableState.value.matches(recording)) {
            scrubAuthorities.revoke()
            mutableState.value = RecordingPlaybackState(generation = mutableState.value.generation)
        }
    }
    fun renamed(original: RecordingEntity, renamed: RecordingEntity) {
        pending = pending?.let { retargetPlaybackStartAfterRename(it, original, renamed) }
        service?.renameMatching(original, renamed)
        if (mutableState.value.matches(original)) {
            mutableState.value = mutableState.value.copy(recording = renamed)
        }
    }
}

internal fun retargetPlaybackStartAfterRename(
    start: RecordingPlayback.Start,
    original: RecordingEntity,
    renamed: RecordingEntity,
): RecordingPlayback.Start = if (PlaybackWire.transfer(4, start.token, start.token,
    samePlaybackRecording(start.recording, original), false) == 2L) {
    start.copy(recording = renamed)
} else start

internal fun reportPlaybackFailure(context: Context, error: Throwable) {
    android.util.Log.w("RecordingPlayback", "Saved recording playback failed", error)
    AppFeedbackCenter.post(actionableErrorMessage(context,
        context.getString(R.string.recording_playback_failed), error), FeedbackTone.ERROR)
}

private const val SCRUB_RESUME = 2
private const val SCRUB_RETAINED = 3

private fun RecordingPlaybackState.scrubMode(matching: Boolean, owner: Boolean, pending: Boolean) =
    PlaybackWire.scrub(durationMillis, matching, owner, pending, prepared, playing, wantsPlayback)

private fun RecordingPlaybackState.scrubKey(mode: Int) =
    if (mode == 0) null else RecordingScrubKey(generation, transportIntentRevision, retainedIdle = mode == SCRUB_RETAINED)

/** A retained cursor can use the independent preview reader without starting MediaPlayer. */
internal fun recordingScrubAdmission(
    state: RecordingPlaybackState,
    matchingRecording: Boolean,
    serviceOwnsRecording: Boolean,
    pendingStart: Boolean,
): RecordingScrubKey? = state.scrubKey(state.scrubMode(matchingRecording, serviceOwnsRecording, pendingStart))
