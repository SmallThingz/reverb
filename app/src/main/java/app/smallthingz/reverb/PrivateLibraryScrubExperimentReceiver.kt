package app.smallthingz.reverb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Explicit ordered shell command, present only in the signed test-only experiment. */
class PrivateLibraryScrubExperimentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isOrderedBroadcast || intent.action != "app.smallthingz.reverb.private.SESSION_EXPERIMENT") return
        val reply = try {
            PrivateLibraryScrubExperiment.command(intent)
        } catch (_: IllegalArgumentException) {
            JSONObject().put("error", "invalid-command")
        }
        reply.put("pid", Process.myPid()).put("elapsed_ns", SystemClock.elapsedRealtimeNanos())
        val data = Base64.encodeToString(reply.toString().toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP or Base64.URL_SAFE)
        setResult(if (reply.has("error")) 72 else 71, "RSE1:$data", null)
    }
}

/** Main-owned, one synthetic Library gesture. Worker reports contain only scalar observations. */
internal object PrivateLibraryScrubExperiment {
    private const val fixtureId = "content://media/external/audio/media/11700"
    private const val fixtureName = "Curie-BB-RD-synthetic20-1.wav"
    private const val fixtureBytes = 1_920_044L
    private const val armMillis = 8_000L
    private const val receiptMillis = 45_000L
    private val noncePattern = Regex("[0-9a-f]{32}")
    private val main = Handler(Looper.getMainLooper())
    private var pending: Run? = null

    private data class Player(val value: RecordingPlaybackState, val key: RecordingScrubKey, val session: Int) {
        fun json() = JSONObject().put("session", session)
            .put("generation", key.generation).put("transport_revision", key.transportIntentRevision)
            .put("playing", value.playing).put("wants_playback", value.wantsPlayback)
            .put("reported_position_ms", value.positionMillis)
    }

    private fun isFixture(recording: RecordingEntity) =
        recording.storageType == RecordingStorageType.MEDIASTORE && recording.id == fixtureId &&
            recording.displayName == fixtureName && recording.sizeBytes == fixtureBytes &&
            recording.fileIdentity.isNotBlank()

    private fun player(): Player? {
        val state = RecordingPlayback.state.value
        val recording = state.recording?.takeIf { state.prepared && isFixture(it) } ?: return null
        val (key, session) = RecordingPlayback.privateExperimentPlayerSession(recording) ?: return null
        return Player(state, key, session)
    }

    fun command(intent: Intent): JSONObject {
        check(Looper.myLooper() == Looper.getMainLooper())
        val operation = intent.getStringExtra("op")
        if (operation == "mark") return JSONObject()
        if (operation == "player") return player()?.json() ?: errorResult("fixture-player-unavailable")
        val nonce = intent.getStringExtra("nonce")?.takeIf(noncePattern::matches) ?: return errorResult("nonce")
        if (operation == "arm") return arm(intent, nonce)
        val run = pending?.takeIf { it.nonce == nonce } ?: return errorResult("unknown-run")
        return when (operation) {
            "status" -> run.json()
            "abort" -> {
                val requestedAt = SystemClock.elapsedRealtimeNanos()
                if (run.ticket?.abortPreview() == true) run.json().put("abort_request_ns", requestedAt)
                else errorResult("held-arrival-required")
            }
            "disarm-observation" -> if (run.gated) {
                disarmObservation(run)
                run.json()
            } else errorResult("held-arm-required")
            "close" -> run.json().also { close(run); it.put("closed", true) }
            else -> errorResult("operation")
        }
    }

    private fun errorResult(reason: String) = JSONObject().put("error", reason)

    private fun arm(intent: Intent, nonce: String): JSONObject {
        if (pending != null) return errorResult("run-exists")
        val shared = when (intent.getStringExtra("arm")) {
            "independent" -> false
            "shared" -> true
            else -> return errorResult("arm")
        }
        val gated = when (intent.getStringExtra("gate")) {
            "hold" -> true
            "open" -> false
            else -> return errorResult("gate")
        }
        val current = player() ?: return errorResult("fixture-player-unavailable")
        if (!current.value.playing || !current.value.wantsPlayback || current.key.retainedIdle ||
            intent.getIntExtra("session", -1) != current.session ||
            intent.getLongExtra("generation", -1L) != current.key.generation ||
            intent.getLongExtra("revision", -1L) != current.key.transportIntentRevision
        ) return errorResult("active-player-changed")

        val now = SystemClock.elapsedRealtimeNanos()
        val run = Run(nonce, current.key, current.session, checkNotNull(current.value.recording).fileIdentity,
            if (shared) current.session else null, gated, now + TimeUnit.MILLISECONDS.toNanos(armMillis))
        pending = run
        main.postDelayed({ close(run) }, receiptMillis)
        return run.json()
    }

    fun bind(
        recording: RecordingEntity, authority: RecordingScrubAuthority, controller: TimelineAudioPreviewController,
    ): Run? {
        val run = pending ?: return null
        if (run.observationDisarmed || run.bound || run.armExpired() ||
            !isFixture(recording) || recording.fileIdentity != run.sourceIdentity ||
            !authority.active || !authority.resumePlayback || authority.key != run.key ||
            authority.playbackAudioSessionId != run.playerSession ||
            !RecordingPlayback.isScrubCurrent(recording, authority) || !RecordingPlayback.state.value.playing
        ) return null
        run.controller = WeakReference(controller)
        if (run.gated) {
            run.ticket = controller.armPrivateLibraryScrubPrewriteFence(authority.key, run.requestedSessionId)
        }
        run.bound = true
        return run
    }

    private fun disarmObservation(run: Run) {
        run.observationDisarmed = true
        run.ticket?.let { ticket -> run.controller?.get()?.disarmPrivateLibraryScrubPrewriteFence(ticket) }
    }

    private fun close(run: Run) {
        if (pending !== run) return
        disarmObservation(run)
        pending = null
    }

    internal class Run(
        val nonce: String,
        val key: RecordingScrubKey,
        val playerSession: Int,
        val sourceIdentity: String,
        val requestedSessionId: Int?,
        val gated: Boolean,
        private val armDeadline: Long,
    ) {
        var bound = false
        var observationDisarmed = false
        var controller: WeakReference<TimelineAudioPreviewController>? = null
        var ticket: PrivateLibraryScrubPrewriteFence.Ticket? = null
        @Volatile private var epoch: Long? = null
        @Volatile private var successorEpoch: Long? = null
        @Volatile private var output: Configured? = null
        @Volatile private var prime: Prime? = null
        @Volatile private var suspensionAckNs: Long? = null
        @Volatile private var nativePlayReturnNs: Long? = null

        private data class Configured(val requested: Int?, val actual: Int, val rate: Int,
                                      val nativeLibrary: Boolean, val elapsedNs: Long)
        private data class Prime(val frames: Int, val elapsedNs: Long)

        fun armExpired() = SystemClock.elapsedRealtimeNanos() >= armDeadline

        fun admit(next: Long) {
            if (epoch == null) epoch = next
            else if (successorEpoch == null) successorEpoch = next
        }

        fun configured(token: Long, requested: Int?, actual: Int, rate: Int, nativeLibrary: Boolean) {
            if (token == epoch) output = Configured(requested, actual, rate, nativeLibrary, SystemClock.elapsedRealtimeNanos())
        }

        fun firstWrite(token: Long, frames: Int) {
            if (token == epoch) prime = Prime(frames, SystemClock.elapsedRealtimeNanos())
        }

        fun handoff(token: Long, acknowledged: Boolean) {
            if (token == epoch && acknowledged) suspensionAckNs = SystemClock.elapsedRealtimeNanos()
        }

        fun playReturned(token: Long) {
            if (token == epoch) nativePlayReturnNs = SystemClock.elapsedRealtimeNanos()
        }

        fun json(): JSONObject = JSONObject()
            .put("nonce", nonce).put("gated", gated).put("bound", bound)
            .put("prebind_expired", !bound && armExpired()).put("arm_deadline_ns", armDeadline)
            .put("observation_disarmed", observationDisarmed)
            .put("fence_deadline_ns", ticket?.armDeadline ?: JSONObject.NULL)
            .put("initial_player_session", playerSession).put("initial_player_generation", key.generation)
            .put("requested_session", requestedSessionId ?: JSONObject.NULL)
            .put("epoch", epoch ?: JSONObject.NULL).put("successor_epoch", successorEpoch ?: JSONObject.NULL)
            .put("fence_admitted_epoch", ticket?.admittedEpoch ?: JSONObject.NULL)
            .put("fence_successor_epoch", ticket?.successorEpoch ?: JSONObject.NULL)
            .put("arrival", ticket?.arrival?.let {
                JSONObject().put("epoch", it.epoch).put("elapsed_ns", it.enteredElapsedRealtimeNanos)
                    .put("requested_session", it.requestedSessionId ?: JSONObject.NULL)
                    .put("actual_session", it.actualSessionId).put("rate", it.sampleRate)
            } ?: JSONObject.NULL)
            .put("exit", ticket?.exit?.let {
                JSONObject().put("reason", it.reason).put("elapsed_ns", it.elapsedRealtimeNanos)
            } ?: JSONObject.NULL)
            .put("setup_released_ns", ticket?.setupReleasedElapsedRealtimeNanos ?: JSONObject.NULL)
            .put("configured", output?.let {
                JSONObject().put("elapsed_ns", it.elapsedNs).put("requested_session", it.requested ?: JSONObject.NULL)
                    .put("actual_session", it.actual).put("rate", it.rate).put("native_library", it.nativeLibrary)
            } ?: JSONObject.NULL)
            .put("first_write", prime?.let {
                JSONObject().put("frames", it.frames).put("elapsed_ns", it.elapsedNs)
            } ?: JSONObject.NULL)
            .put("suspension_ack_observed_ns", suspensionAckNs ?: JSONObject.NULL)
            .put("native_play_return_ns", nativePlayReturnNs ?: JSONObject.NULL)
    }
}
