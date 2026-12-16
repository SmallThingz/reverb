package app.smallthingz.reverb

import app.smallthingz.reverb.PlaybackWire.ServiceEvent as Event
import app.smallthingz.reverb.PlaybackWire.ServiceEffect as Effect
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Saved-file transport only. Capture, durable saves and previews retain their own owners. */
class RecordingPlaybackService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ownership = RecordingPlaybackOwnership(RecordingPlayback::nextGeneration)
    private val instanceToken = java.util.UUID.randomUUID().toString()
    private var recording: RecordingEntity? = null
    private var player: MediaPlayer? = null
    private var source: InlinePlayerMediaSource? = null
    private var opening: Job? = null
    private var providerOpenDeadline: Runnable? = null
    private class QuietStart(val media: MediaPlayer, val generation: Long, val revision: Long, val receipt: Long) {
        lateinit var job: Job
    }
    private var quietStart: QuietStart? = null
    // Same-generation, same-player controls can nest without advancing a scrub's revision.
    private var controlReceipt = 0L
    private val prepared get() = ownership.prepared
    private val playing get() = ownership.playing
    private val position get() = ownership.position
    private val duration get() = ownership.duration
    private var clockIdentity = instanceToken
    private var foreground = false
    private var destroyed = false
    private var retainedPause = false
    private var scrubAdmission: RecordingScrubKey? = null
    private val idleRelease = object : Runnable {
        override fun run() {
            when (ownership.idle(hasCurrentScrub())) {
                PlaybackEffect.REARM -> main.postDelayed(this, PAUSED_IDLE_TIMEOUT_MILLIS)
                PlaybackEffect.RETAIN -> finishPlayback(retainPosition = true)
            }
        }
    }
    private var focus: AudioFocusRequest? = null
    private var focusConfirmed = false
    private lateinit var audio: AudioManager
    private var session: MediaSession? = null
    private var publishedMetadataTitle: String? = null
    private var publishedMetadataDuration = -1
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pauseFromControls()
        }
    }
    private var noisyRegistered = false
    private val progress = object : Runnable {
        override fun run() {
            if (ownership.beginTick(observed()) != PlaybackEffect.PUBLISH) return
            var published = false
            try {
                guarded { publish(updateNotification = false) }
                published = true
            } finally {
                applyProgress(ownership.endTick(published && observed()))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(AudioManager::class.java)
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        noisyRegistered = true
        ReverbNotificationChannels.ensure(this, ReverbNotificationChannel.PLAYBACK)
        RecordingPlayback.attach(this)
    }

    private fun openSession(generation: Long) {
        val current = MediaSession(this, "Reverb saved recording")
        // Register ownership before configuration so the normal failure path releases a partial session.
        session = current
        publishedMetadataTitle = null
        publishedMetadataDuration = -1
        current.setCallback(object : MediaSession.Callback() {
            override fun onPlay() {
                if (ownership.current(generation)) recording?.let { RecordingPlayback.play(this@RecordingPlaybackService, it) }
            }
            override fun onPause() {
                if (ownership.current(generation)) pauseFromControls()
            }
            override fun onStop() {
                if (ownership.current(generation)) stopFromControls()
            }
            override fun onSeekTo(pos: Long) {
                if (ownership.current(generation)) {
                    queueExternalTransport(pos, ownership.wantsPlayback, sessionSeek = true)
                }
            }
        }, main)
        current.isActive = true
    }

    private fun closeSession() {
        val retired = session ?: return
        session = null
        cleanup { retired.release() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        guarded { PlaybackFrame(intent = intent, startId = startId).run(Event.DELIVERY) }
        return START_NOT_STICKY
    }

    private fun pauseFromControls() {
        RecordingPlayback.cancelPendingStartFor(this)
        pauseCurrent()
    }

    private fun stopFromControls() {
        RecordingPlayback.cancelPendingStartFor(this)
        finishPlayback()
    }

    private fun start(next: RecordingEntity, requestedPosition: Int?, promote: Boolean = false) {
        PlaybackFrame(next = next, requestedPosition = requestedPosition, option = promote).run(Event.START)
    }

    private fun openSelectedTransport(next: RecordingEntity, token: Long) {
        opening = scope.launch {
            try {
                openPlaybackSource(next, token)
                if (!ownership.current(token) || destroyed) return@launch
                val pinned = source ?: return@launch
                val created = configureOwnedResourceOrRelease(MediaPlayer(), { it.release() }) { media ->
                    media.setAudioAttributes(attributes)
                    media.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                    media.setOnPreparedListener { current ->
                        if (currentPlayer(token, current)) guardedControl(controlReceipt) {
                            val measuredDuration = current.duration
                            // Preparation is a one-shot physical acknowledgement.
                            // A newer command for the same installed player still needs it.
                            if (!currentPlayer(token, current)) return@guardedControl
                            when (ownership.prepared(measuredDuration)) {
                                PlaybackEffect.RESTORE -> {
                                    // Preserve a retained position without changing a newer command's intent.
                                    ownership.seeks.request(position, false)?.let { current.seekTo(it) }
                                    publish()
                                }
                                PlaybackEffect.SEEK -> recording?.let { seekMatching(it, position, ownership.wantsPlayback) }
                                PlaybackEffect.RESUME -> resume()
                                PlaybackEffect.PUBLISH -> publish()
                            }
                        }
                    }
                    media.setOnSeekCompleteListener { current ->
                        if (currentPlayer(token, current) && ownership.seeks.pending) {
                            val receipt = controlReceipt
                            guardedControl(receipt) {
                                val queued = ownership.seeks.completed()
                                if (queued != null) {
                                    current.seekTo(queued)
                                } else {
                                    val sampledPosition = current.currentPosition
                                    if (!currentReceipt(receipt) || !currentPlayer(token, current)) return@guardedControl
                                    if (ownership.settled(sampledPosition) == PlaybackEffect.RESUME) resume()
                                    else publish()
                                }
                            }
                        }
                    }
                    media.setOnCompletionListener { current ->
                        if (currentPlayer(token, current) && playing) guardedControl(controlReceipt) {
                            when (ownership.completed(hasCurrentScrub())) {
                                PlaybackEffect.PUBLISH -> { main.removeCallbacks(progress); publish() }
                                PlaybackEffect.HOLD -> pauseTransport(releaseFocus = false)
                                PlaybackEffect.PAUSE -> pauseCurrent()
                            }
                        }
                    }
                    media.setOnErrorListener { current, what, extra ->
                        if (currentPlayer(token, current)) fail(IllegalStateException("Android media error: $what, $extra"))
                        true
                    }
                    media.setDataSource(pinned.descriptor)
                }
                player = created
                created.prepareAsync()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (ownership.current(token)) fail(error)
            }
        }
    }

    private fun armProviderOpenDeadline(token: Long) {
        val deadline = object : Runnable {
            override fun run() {
                if (providerOpenDeadline !== this || destroyed || !ownership.current(token)) return
                guarded {
                    when (ownership.expired(RecordingPlayback.hasPendingStart())) {
                        PlaybackEffect.RETAIN -> finishPlayback(retainPosition = true)
                        PlaybackEffect.STOP -> finishPlayback()
                        PlaybackEffect.FAIL -> {
                            val error = IOException("Recording provider did not respond in time")
                            reportUnexpectedRecordingOperationFailure(applicationContext, "Saved recording playback", error)
                            fail(error)
                        }
                    }
                }
            }
        }
        providerOpenDeadline = deadline
        check(main.postDelayed(deadline, PROVIDER_OPEN_TIMEOUT_MILLIS)) { "Playback source deadline dispatch was rejected" }
    }

    private fun clearProviderOpenDeadline() {
        providerOpenDeadline?.let(main::removeCallbacks)
        providerOpenDeadline = null
    }

    private suspend fun openPlaybackSource(next: RecordingEntity, token: Long) {
        val opened = AtomicReference<InlinePlayerMediaSource?>(null)
        fun open(signal: CancellationSignal?) =
            openInlinePlayerMediaSource(applicationContext, next, RecordingReadCleanup(::reportCleanup), signal)

        val isFile = next.storageType == RecordingStorageType.FILE
        val lane = if (isFile) fileOpenLane else providerOpenLane
        lane.withLock {
            try {
                if (isFile) {
                    withContext(Dispatchers.IO) { opened.set(open(null)) }
                } else {
                    coroutineScope {
                        val signal = CancellationSignal()
                        val retired = AtomicBoolean()
                        val worker = launch(Dispatchers.IO) {
                            opened.set(open(signal))
                            if (retired.get()) cleanup { opened.getAndSet(null)?.close() }
                        }
                        try {
                            worker.join()
                        } finally {
                            if (!isActive) {
                                // The worker and retirement compete for the FD. Once retirement is
                                // visible, a later publication is closed by the worker itself.
                                retired.set(true)
                                val rejected = opened.getAndSet(null)
                                if (rejected != null || !worker.isCompleted) {
                                    withContext(NonCancellable + Dispatchers.IO) {
                                        cleanup { rejected?.close() }
                                        // A cancellation callback can hang after the worker returns.
                                        // Keep the lane, but close every losing FD before waiting for it.
                                        if (!worker.isCompleted) signal.cancel()
                                    }
                                }
                            }
                        }
                    }
                }
                if (!destroyed && ownership.current(token)) {
                    opened.getAndSet(null)?.let { pinned ->
                        source = pinned
                        clearProviderOpenDeadline()
                    }
                }
            } finally {
                val unclaimed = opened.getAndSet(null)
                if (unclaimed != null) withContext(NonCancellable + Dispatchers.IO) { cleanup(unclaimed::close) }
            }
        }
    }

    private fun currentPlayer(token: Long, candidate: MediaPlayer) =
        !destroyed && ownership.current(token) && player === candidate

    internal fun ownsRecording(expected: RecordingEntity): Boolean = ownership.active &&
        recording?.let { samePlaybackRecording(it, expected) } == true

    private fun hasCurrentScrub(): Boolean = scrubAdmission?.let { key ->
        prepared && key.hasLiveLease && ownership.currentGesture(key.generation, key.transportIntentRevision)
    } == true

    internal fun scrubAudioSessionId(expected: RecordingEntity, key: RecordingScrubKey): Int? {
        if (key.retainedIdle || destroyed || !prepared || !ownsRecording(expected) ||
            !ownership.currentGesture(key.generation, key.transportIntentRevision)) return null
        scrubAdmission = key
        return player?.audioSessionId?.takeIf { it > 0 }
    }

    private fun observed() = !destroyed && RecordingPlayback.positionObserved()

    internal fun positionObservationChanged() = applyProgress(ownership.observationChanged(observed()))

    private fun applyProgress(effect: Long) {
        when (effect) {
            PlaybackEffect.POST_TICK -> if (!main.post(progress)) ownership.tickRejected()
            PlaybackEffect.REARM -> if (!main.postDelayed(progress, 250L)) ownership.tickRejected()
            PlaybackEffect.REMOVE_TICK -> main.removeCallbacks(progress)
        }
    }

    private fun queueExternalTransport(
        target: Long = Long.MAX_VALUE, restart: Boolean = true, sessionSeek: Boolean = false,
    ) {
        if (destroyed) return
        val generation = ownership.generation
        val previousRevision = ownership.transportIntentRevision
        val receipt = ++controlReceipt
        guardedControl(receipt) {
            ownership.discontinuity()
            cancelQuietStart()
            if (!currentControl(generation, previousRevision, receipt)) return
            main.removeCallbacks(idleRelease)
            val command = ownership.beginExternalCommand(target, restart, sessionSeek)
            val revision = ownership.transportIntentRevision
            fun ownsCommand() = currentReceipt(receipt) && ownership.currentGesture(generation, revision)
            // Publishing synchronously revokes the exact scrub lease; a nested
            // same-player seek may replace it without changing that revision again.
            publish()
            if (!ownsCommand()) return
            val posted = main.post {
                if (!ownsCommand()) return@post
                guardedControl(receipt) {
                    ownership.delivered()
                    // Resolve the row only after delivery: a verified rename may have rebound it.
                    if (command == 1L shl 32) resume()
                    else recording?.let { seekMatching(it, command.toInt(), command ushr 32 == 3L) }
                }
            }
            if (ownsCommand()) check(posted) { "Playback command dispatch was rejected" }
        }
    }

    private fun currentReceipt(receipt: Long) = !destroyed && controlReceipt == receipt

    private fun currentControl(generation: Long, revision: Long, receipt: Long): Boolean =
        currentReceipt(receipt) && ownership.generation == generation && ownership.transportIntentRevision == revision

    private fun quietOwner(start: QuietStart): Boolean =
        quietStart === start && !start.job.isCancelled && !start.job.isCompleted &&
            currentPlayer(start.generation, start.media) && currentControl(start.generation, start.revision, start.receipt)

    private fun takeQuietStart(): Job? {
        val retired = quietStart
        quietStart = null
        return retired?.job
    }

    private fun cancelQuietStart(external: Boolean = false) {
        val retired = takeQuietStart()
        if (external) ownership.cancelStarts() else ownership.clearQuiet()
        retired?.cancel()
    }

    private fun resume() {
        val effect = ownership.requestPlay()
        if (effect == PlaybackEffect.IGNORE) return
        main.removeCallbacks(idleRelease)
        val retired = quietStart
        // Duplicate resume on the same intent must not replace an in-flight
        // AudioFocus request or take its not-yet-confirmed ownership.
        if (effect == PlaybackEffect.START && retired != null && quietOwner(retired)) return
        val receipt = ++controlReceipt
        guardedControl(receipt) {
            when (effect) {
                PlaybackEffect.PUBLISH -> { publish(); return }
                PlaybackEffect.REWIND -> { recording?.let { seekMatching(it, 0, true) }; return }
                PlaybackEffect.START -> Unit
                else -> return
            }
            val generation = ownership.generation
            val revision = ownership.transportIntentRevision
            ensureForeground()
            if (!currentControl(generation, revision, receipt)) return
            val selected = player ?: return
            val start = QuietStart(selected, generation, revision, receipt)
            start.job = scope.launch(start = CoroutineStart.LAZY) {
                val mine = coroutineContext.job
                fun ownsStart() = start.job === mine && quietOwner(start)
                try {
                    if (!ownsStart()) return@launch
                    val quiet = previewQuietCoordinator.awaitQuiet()
                    if (!ownsStart()) return@launch
                    check(quiet) { "Previous audio preview could not be silenced" }
                    if (!ownership.mayStartAfterQuiet()) return@launch
                    val focusResult = acquireFocus()
                    if (!ownsStart()) return@launch
                    when (focusResult) {
                        FocusAdmission.REPLACED -> return@launch
                        FocusAdmission.DENIED -> {
                            pauseCurrent()
                            AppFeedbackCenter.post(getString(R.string.recording_playback_focus_denied), FeedbackTone.ERROR)
                            return@launch
                        }
                        FocusAdmission.GRANTED -> Unit
                    }
                    // Returning from Android AudioFocus is not a start receipt.
                    // The exact request and the current Rust quiet permit must agree.
                    if (ownership.consumeQuietStart() != PlaybackEffect.START) return@launch
                    try {
                        selected.start()
                    } catch (failure: Exception) {
                        if (!ownsStart()) settleRetiredHardwareStart(selected, generation)
                        throw failure
                    }
                    if (!ownsStart()) {
                        settleRetiredHardwareStart(selected, generation)
                        return@launch
                    }
                    applyProgress(ownership.started(observed()))
                    publish()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (ownsStart()) fail(error)
                } finally {
                    if (quietStart === start && start.job === mine) {
                        quietStart = null
                        if (currentControl(generation, revision, receipt) && ownership.waitingForQuiet) ownership.clearQuiet()
                    }
                }
            }
            // Main.immediate can run inline. Install before cancelling the old
            // owner or publishing to a synchronous Android/UI observer.
            quietStart = start
            ownership.awaitQuiet()
            var launched = false
            try {
                retired?.job?.cancel()
                if (!quietOwner(start)) return
                publish()
                if (quietOwner(start)) launched = start.job.start()
            } finally {
                if (!launched) {
                    if (quietStart === start) {
                        quietStart = null
                        if (currentControl(generation, revision, receipt)) ownership.clearQuiet()
                    }
                    start.job.cancel()
                }
            }
        }
    }

    /** A reentrant pause can arrive before START has published PLAYING. */
    private fun settleRetiredHardwareStart(media: MediaPlayer, generation: Long) {
        if (!currentPlayer(generation, media) || playing) return
        val revision = ownership.transportIntentRevision
        val receipt = controlReceipt
        cleanup {
            if (media.isPlaying && currentControl(generation, revision, receipt) && player === media &&
                ownership.active && !playing) media.pause()
        }
    }

    private enum class FocusAdmission { GRANTED, DENIED, REPLACED }

    private fun acquireFocus(): FocusAdmission {
        if (focus != null) return if (focusConfirmed) FocusAdmission.GRANTED else FocusAdmission.REPLACED
        val token = ownership.generation
        lateinit var request: AudioFocusRequest
        request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (ownership.current(token) && focus === request && change != AudioManager.AUDIOFOCUS_GAIN) {
                    pauseFromControls()
                }
            }, main).build()
        focusConfirmed = false
        focus = request
        val granted = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return when (PlaybackControlPlan.focus(focus === request, granted)) {
            PlaybackControlPlan.FOCUS_RETAIN -> {
                focusConfirmed = true
                FocusAdmission.GRANTED
            }
            PlaybackControlPlan.FOCUS_RETIRE_DENIED -> {
                abandonFocus()
                FocusAdmission.DENIED
            }
            PlaybackControlPlan.FOCUS_RETIRE_LATE_GRANT -> {
                // The synchronous callback may have abandoned while Android
                // was still deciding this exact request. Do not clear its replacement.
                cleanup { audio.abandonAudioFocusRequest(request) }
                FocusAdmission.REPLACED
            }
            else -> FocusAdmission.REPLACED
        }
    }

    private fun abandonFocus() {
        val owned = focus
        focus = null
        focusConfirmed = false
        if (owned != null) cleanup { audio.abandonAudioFocusRequest(owned) }
    }

    internal fun pauseMatching(expected: RecordingEntity) {
        if (recording?.let { samePlaybackRecording(it, expected) } == true) pauseCurrent()
    }
    internal fun pauseCurrent() {
        if (destroyed) return
        val receipt = ++controlReceipt
        guardedControl(receipt) {
            ownership.pauseCurrent()
            val generation = ownership.generation
            val revision = ownership.transportIntentRevision
            RecordingPlayback.revokeScrub(this)
            if (currentControl(generation, revision, receipt)) pauseTransport(releaseFocus = true, receipt = receipt)
        }
    }

    internal fun suspendForGestureMatching(expected: RecordingEntity, authority: RecordingScrubAuthority) {
        val key = authority.key
        if (destroyed || !authority.active || !ownsRecording(expected) ||
            !ownership.currentGesture(key.generation, key.transportIntentRevision)) return
        val receipt = ++controlReceipt
        guardedControl(receipt) {
            val handoff = ownership.handoff(player != null, authority.resumePlayback)
            // The gesture AudioTrack owns audible playback; keep focus until it resumes or is cancelled.
            if (pauseTransport(releaseFocus = false, receipt = receipt) && handoff == PlaybackEffect.HOLD &&
                authority.active && ownership.currentGesture(key.generation, key.transportIntentRevision)
            ) authority.acknowledgePlaybackSuspended()
        }
    }

    private fun pauseTransport(releaseFocus: Boolean, receipt: Long = ++controlReceipt): Boolean =
        guardedControl(receipt, false) {
            val generation = ownership.generation
            val revision = ownership.transportIntentRevision
            cancelQuietStart()
            if (!currentControl(generation, revision, receipt)) return@guardedControl false
            val selected = player
            val wasPlaying = playing
            val wasPrepared = prepared
            val plan = PlaybackControlPlan.pause(wasPlaying, wasPrepared, pending = false, releaseFocus = releaseFocus)
            if (plan and PlaybackControlPlan.PAUSE_MEDIA != 0) selected?.pause()
            if (!currentControl(generation, revision, receipt) || player !== selected) return@guardedControl false
            val sampled = PlaybackControlPlan.pause(wasPlaying, wasPrepared, ownership.seeks.pending, releaseFocus)
            val sample = sampled and PlaybackControlPlan.SAMPLE_PAUSE != 0
            val pausedPosition = if (sample) selected?.currentPosition ?: position else 0
            if (!currentControl(generation, revision, receipt) || player !== selected) return@guardedControl false
            ownership.paused(pausedPosition, sampled = sample)
            main.removeCallbacks(progress)
            if (plan and PlaybackControlPlan.RELEASE_FOCUS != 0) abandonFocus()
            if (!currentControl(generation, revision, receipt)) return@guardedControl false
            publish()
            if (!currentControl(generation, revision, receipt)) return@guardedControl false
            demotePaused()
            currentControl(generation, revision, receipt)
        }

    internal fun seekMatching(expected: RecordingEntity, target: Int, resume: Boolean) {
        if (destroyed || recording?.let { samePlaybackRecording(it, expected) } != true) return
        val generation = ownership.generation
        val before = ownership.transportIntentRevision
        val receipt = ++controlReceipt
        guardedControl(receipt) {
            RecordingPlayback.revokeScrub(this)
            if (!currentControl(generation, before, receipt)) return
            // Supersede an undelivered external hold without advancing the
            // scrub revision of a direct resume-seek. Revoke before Android reentry.
            val retired = takeQuietStart()
            ownership.beginDirectSeek()
            retired?.cancel()
            if (!currentControl(generation, before, receipt)) return
            if (resume) {
                main.removeCallbacks(idleRelease)
                ensureForeground()
                if (!currentControl(generation, before, receipt)) return
            }
            ownership.seekWithIntent(target, resume)
            val revision = ownership.transportIntentRevision
            val selected = player
            val plan = PlaybackControlPlan.seek(resume, prepared, playing)
            if (plan and PlaybackControlPlan.SEEK_MEDIA != 0) {
                if (plan and PlaybackControlPlan.PAUSE_MEDIA != 0) selected?.pause()
                if (!currentControl(generation, revision, receipt) || player !== selected) return
                ownership.paused()
                main.removeCallbacks(progress)
                ownership.seeks.request(position, resume)?.let { selected?.seekTo(it) }
            }
            if (!currentControl(generation, revision, receipt)) return
            val demote = plan and PlaybackControlPlan.DEMOTE != 0
            if (demote) abandonFocus()
            if (!currentControl(generation, revision, receipt)) return
            publish()
            if (demote && currentControl(generation, revision, receipt)) demotePaused()
        }
    }

    internal fun stopMatching(expected: RecordingEntity) {
        if (recording?.let { samePlaybackRecording(it, expected) } == true) finishPlayback()
    }
    internal fun renameMatching(expected: RecordingEntity, renamed: RecordingEntity) = guarded {
        if (recording?.let { samePlaybackRecording(it, expected) } != true) return@guarded
        when (ownership.rename(pinned = source != null)) {
            PlaybackEffect.START -> start(renamed, position)
            PlaybackEffect.PAUSE -> { start(renamed, position); pauseCurrent() }
            // The repository proved selected-byte continuity. Keep the pinned stream and position.
            PlaybackEffect.PUBLISH -> { recording = renamed; publish() }
        }
    }

    private fun ensureForeground() {
        if (foreground) return
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        foreground = true
    }

    private fun demotePaused() {
        if (foreground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
            foreground = false
        }
        main.removeCallbacks(idleRelease)
        main.postDelayed(idleRelease, PAUSED_IDLE_TIMEOUT_MILLIS)
    }

    private fun actionIntent(action: String): PendingIntent = PendingIntent.getService(this, 0,
        Intent(this, RecordingPlaybackService::class.java).apply {
            this.action = action
            data = android.net.Uri.parse("reverb-playback://control/$instanceToken/${ownership.generation}/$action")
            putExtra(EXTRA_GENERATION, ownership.generation)
            putExtra(EXTRA_INSTANCE, instanceToken)
        }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(): Notification {
        val transport = ownership.sessionState
        val offersPause = transport != PlaybackState.STATE_PAUSED
        val statusText = when (transport) {
            PlaybackState.STATE_BUFFERING -> R.string.recording_playback_preparing
            PlaybackState.STATE_PLAYING -> R.string.recording_playback_playing
            else -> R.string.recording_playback_paused
        }
        val open = recording?.let { RecordingPlaybackRequest.intentFor(this, it) } ?: Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification_saved)
            .setContentTitle(recording?.displayName ?: getString(R.string.app_name))
            .setContentText(getString(statusText))
            .setContentIntent(PendingIntent.getActivity(this, 7391, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setOnlyAlertOnce(true).setOngoing(offersPause).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(if (offersPause) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                getString(if (offersPause) R.string.player_pause else R.string.player_play),
                actionIntent(if (offersPause) ACTION_PAUSE else ACTION_PLAY))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.recording_playback_stop),
                actionIntent(ACTION_STOP))
            .setDeleteIntent(actionIntent(ACTION_STOP))
        // Platform MediaStyle avoids adding a second media framework to the app.
        val notice = builder.build()
        val token = session?.sessionToken ?: return notice
        return Notification.Builder.recoverBuilder(this, notice)
            .setStyle(Notification.MediaStyle().setMediaSession(token).setShowActionsInCompactView(0, 1))
            .build()
    }

    private fun publish(updateNotification: Boolean = true) {
        if (destroyed) return
        val advancing = ownership.advancing
        if (advancing) ownership.observed(player?.currentPosition ?: position)
        val anchor = PlaybackPositionAnchor(position, SystemClock.elapsedRealtime(), advancing, duration,
            ownership.clockEpoch, clockIdentity)
        val session = session
        RecordingPlayback.publish(this, RecordingPlaybackState(recording, ownership.ready, playing,
            position, duration, ownership.generation, wantsPlayback = ownership.wantsPlayback,
            transportIntentRevision = ownership.transportIntentRevision, playbackAnchor = anchor))
        if (!updateNotification || session == null || this.session !== session) return
        val title = recording?.displayName.orEmpty()
        // Seeks and transport changes still publish their clock/state, but not identical metadata.
        if (publishedMetadataTitle != title || publishedMetadataDuration != duration) {
            session.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration.toLong()).build())
            // A synchronous Stop or replacement can close this session in setMetadata.
            // A pause on the same session still needs the outer state update.
            if (this.session !== session) return
            publishedMetadataTitle = title
            publishedMetadataDuration = duration
        }
        session.setPlaybackState(PlaybackState.Builder().setActions(
            PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or PlaybackState.ACTION_SEEK_TO)
            .setState(ownership.sessionState, position.toLong(), if (playing) 1f else 0f).build())
        if (this.session === session && ownership.active) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        }
    }

    private fun finishPlayback(retainPosition: Boolean = false): Unit = PlaybackFrame(option = retainPosition).run(Event.FINISH)

    /** The service owns the Android objects, each invocation owns its exact detached or selected inputs. */
    private inner class PlaybackFrame(
        private val intent: Intent? = null,
        private val startId: Int = 0,
        private val next: RecordingEntity? = null,
        private val requestedPosition: Int? = null,
        private val option: Boolean = false,
    ) : java.util.function.IntUnaryOperator {
        private var request: RecordingPlayback.Start? = null
        private var token = 0L
        private var retiredPlayer: MediaPlayer? = null
        private var retiredSource: InlinePlayerMediaSource? = null
        private var retained: RecordingPlaybackState? = null

        fun run(event: Event) = PlaybackWire.service(event.ordinal, option, this)

        override fun applyAsInt(op: Int): Int {
            fun Boolean.bit() = if (this) 1 else 0
            when (Effect.entries[op]) {
                Effect.TAKE_START -> {
                    request = RecordingPlayback.takeStart(intent?.getLongExtra(EXTRA_REQUEST, -1L) ?: -1L)
                    return (request != null).bit()
                }
                Effect.START_REQUEST -> checkNotNull(request).let { start(it.recording, it.positionMillis, promote = true) }
                Effect.HAS_TICKET -> return (intent?.hasExtra(EXTRA_REQUEST) == true).bit()
                Effect.SUPERSEDED -> return ownership.superseded(RecordingPlayback.hasPendingStart()).toInt()
                Effect.STOP_DELIVERY -> stopSelfResult(startId)
                Effect.MATCH_CONTROL -> return (intent?.getStringExtra(EXTRA_INSTANCE) == instanceToken &&
                    ownership.current(intent.getLongExtra(EXTRA_GENERATION, -1L))).bit()
                Effect.CONTROL -> return when (checkNotNull(intent).action) {
                    ACTION_PAUSE -> 1
                    ACTION_STOP -> 2
                    ACTION_PLAY -> 3
                    else -> 0
                }
                Effect.PAUSE_CONTROL -> pauseFromControls()
                Effect.PAUSE_CURRENT -> pauseCurrent()
                Effect.STOP_CONTROL -> stopFromControls()
                Effect.FOREGROUND -> ensureForeground()
                Effect.RESUME_INTENT -> ownership.resume()
                Effect.QUEUE_CURRENT -> queueExternalTransport()
                Effect.ACTIVE -> return ownership.active.bit()
                Effect.PENDING_START -> return RecordingPlayback.hasPendingStart().bit()

                Effect.CLEAR_RETAINED_PAUSE -> retainedPause = false
                Effect.REMOVE_IDLE -> main.removeCallbacks(idleRelease)
                Effect.MATCH_RECORDING -> return (recording?.let { samePlaybackRecording(it, checkNotNull(next)) } == true &&
                    ownership.active).bit()
                Effect.QUEUE_POSITION -> queueExternalTransport(requestedPosition?.toLong() ?: Long.MAX_VALUE)
                Effect.CLOSE_SESSION -> closeSession()
                Effect.SELECT -> {
                    val selected = checkNotNull(next)
                    recording = selected
                    ownership.select(requestedPosition ?: 0, selected.durationMillis)
                    token = ownership.replace()
                }
                Effect.OPEN_SESSION -> {
                    openSession(token)
                    clockIdentity = "$instanceToken:$token"
                    ownership.discontinuity()
                }
                Effect.PUBLISH -> publish()
                Effect.PROVIDER -> return (checkNotNull(next).storageType != RecordingStorageType.FILE).bit()
                Effect.DEADLINE -> armProviderOpenDeadline(token)
                Effect.OPEN_SOURCE -> openSelectedTransport(checkNotNull(next), token)

                Effect.REVOKE_SCRUB -> {
                    RecordingPlayback.retireServiceScrub(this@RecordingPlaybackService)
                    scrubAdmission = null
                }
                Effect.CANCEL_QUIET -> {
                    ++controlReceipt
                    cancelQuietStart(external = true)
                }
                Effect.RETIRE -> ownership.retire()
                Effect.CANCEL_OPEN -> {
                    clearProviderOpenDeadline()
                    opening?.cancel()
                    opening = null
                }
                Effect.REMOVE_PROGRESS -> main.removeCallbacks(progress)
                Effect.DETACH_MEDIA -> {
                    retiredPlayer = player
                    player = null
                    retiredSource = source
                    source = null
                    ownership.detached()
                }
                Effect.RELEASE_PLAYER -> {
                    val owned = retiredPlayer
                    retiredPlayer = null
                    cleanup { owned?.release() }
                }
                Effect.CLOSE_SOURCE -> {
                    val owned = retiredSource
                    retiredSource = null
                    cleanup { owned?.close() }
                }
                Effect.ABANDON_FOCUS -> abandonFocus()

                Effect.RETAIN -> retained = RecordingPlaybackState(recording, false, false,
                    position, duration, ownership.generation)
                Effect.SET_RETAINED_PAUSE -> retainedPause = option
                Effect.FINISHED -> {
                    recording = null
                    ownership.finished()
                }
                Effect.DESTROYED -> return destroyed.bit()
                Effect.PUBLISH_TERMINAL -> cleanup {
                    publish()
                    retained?.let { RecordingPlayback.publish(this@RecordingPlaybackService, it) }
                }
                Effect.STOP_FOREGROUND -> {
                    cleanup { ServiceCompat.stopForeground(this@RecordingPlaybackService, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                    foreground = false
                }
                Effect.CANCEL_NOTICE -> cleanup {
                    getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
                }
                Effect.STOP_SERVICE -> stopSelf()
                Effect.RETAINED_PAUSE -> return retainedPause.bit()
                Effect.MARK_DESTROYED -> destroyed = true
                Effect.DETACH_SERVICE -> RecordingPlayback.detach(this@RecordingPlaybackService)
                Effect.CANCEL_SCOPE -> scope.cancel()
                Effect.UNREGISTER_NOISY -> if (noisyRegistered) {
                    noisyRegistered = false
                    cleanup { unregisterReceiver(noisy) }
                }
            }
            return 0
        }
    }

    private fun fail(error: Throwable) {
        finishPlayback()
        reportPlaybackFailure(applicationContext, error)
    }
    private inline fun guarded(block: () -> Unit) {
        if (destroyed) return
        try { block() } catch (error: Exception) { fail(error) }
    }
    private inline fun guardedControl(receipt: Long, block: () -> Unit) {
        guardedControl(receipt, Unit, block)
    }
    private inline fun <T> guardedControl(receipt: Long, retired: T, block: () -> T): T {
        if (!currentReceipt(receipt)) return retired
        return try { block() } catch (error: Exception) {
            if (currentReceipt(receipt)) fail(error)
            retired
        }
    }
    private fun cleanup(block: () -> Unit) {
        runCleanupReportingThrowable(block, ::reportCleanup)
    }
    private fun reportCleanup(error: Throwable) {
        RecordingIncidentStore.recordUnexpectedErrorInBackground(applicationContext, "Saved recording playback cleanup", error)
        reportPlaybackFailure(applicationContext, error)
    }
    override fun onDestroy() {
        if (destroyed) return
        PlaybackFrame().run(Event.DESTROY)
        super.onDestroy()
    }

    companion object {
        // A recreated service must also wait for any retired provider call.
        private val providerOpenLane = Mutex()
        private val fileOpenLane = Mutex()
        internal const val EXTRA_REQUEST = "playback_request"
        private const val EXTRA_GENERATION = "playback_generation"
        private const val EXTRA_INSTANCE = "playback_instance"
        private const val ACTION_PLAY = "app.smallthingz.reverb.playback.PLAY"
        private const val ACTION_PAUSE = "app.smallthingz.reverb.playback.PAUSE"
        private const val ACTION_STOP = "app.smallthingz.reverb.playback.STOP"
        private val CHANNEL = ReverbNotificationChannel.PLAYBACK.id
        private const val NOTIFICATION_ID = 7391
        private const val PROVIDER_OPEN_TIMEOUT_MILLIS = 15_000L
        private const val PAUSED_IDLE_TIMEOUT_MILLIS = 60_000L
    }
}
