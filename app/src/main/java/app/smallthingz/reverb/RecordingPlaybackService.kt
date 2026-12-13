package app.smallthingz.reverb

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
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
    private var quietStart: Job? = null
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
                    queueExternalSeek(pos.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(), ownership.wantsPlayback)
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
        guarded {
            val request = RecordingPlayback.takeStart(intent?.getLongExtra(EXTRA_REQUEST, -1L) ?: -1L)
            if (request != null) {
                // Android 15+ requires foreground ownership before the delayed prepared callback asks for focus.
                start(request.recording, request.positionMillis, promote = true)
            } else if (intent?.hasExtra(EXTRA_REQUEST) == true) {
                // A newer foreground start can supersede this token before Android delivers it.
                // Honor the foreground-start deadline even if a paused owner already exists.
                when (ownership.superseded(RecordingPlayback.hasPendingStart())) {
                    PlaybackEffect.STOP -> stopSelfResult(startId)
                    PlaybackEffect.START -> ensureForeground()
                    PlaybackEffect.PAUSE -> { ensureForeground(); pauseCurrent() }
                }
            } else if (intent?.getStringExtra(EXTRA_INSTANCE) == instanceToken &&
                ownership.current(intent.getLongExtra(EXTRA_GENERATION, -1L))) {
                when (intent.action) {
                    ACTION_PAUSE -> pauseFromControls()
                    ACTION_STOP -> stopFromControls()
                    ACTION_PLAY -> { ensureForeground(); ownership.resume(); queueExternalTransport(::resume) }
                }
            } else if (!ownership.active && !RecordingPlayback.hasPendingStart()) stopSelfResult(startId)
        }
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
        retainedPause = false
        main.removeCallbacks(idleRelease)
        if (recording?.let { samePlaybackRecording(it, next) } == true && ownership.active) {
            if (promote) ensureForeground()
            ownership.resume()
            if (requestedPosition != null) queueExternalSeek(requestedPosition, resume = true)
            else queueExternalTransport(::resume)
            return
        }
        releaseTransport()
        closeSession()
        recording = next
        ownership.select(requestedPosition ?: 0, next.durationMillis)
        val token = ownership.replace()
        openSession(token)
        clockIdentity = "$instanceToken:$token"
        ownership.discontinuity()
        // Establish the exact token before rendering controls, still before opening any source.
        if (promote) ensureForeground()
        publish()
        if (next.storageType != RecordingStorageType.FILE) armProviderOpenDeadline(token)
        opening = scope.launch {
            try {
                openPlaybackSource(next, token)
                if (!ownership.current(token) || destroyed) return@launch
                val pinned = source ?: return@launch
                val created = configureOwnedResourceOrRelease(MediaPlayer(), { it.release() }) { media ->
                    media.setAudioAttributes(attributes)
                    media.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                    media.setOnPreparedListener { current ->
                        if (currentPlayer(token, current)) guarded {
                            when (ownership.prepared(current.duration)) {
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
                        if (currentPlayer(token, current) && ownership.seeks.pending) guarded {
                            val queued = ownership.seeks.completed()
                            if (queued != null) current.seekTo(queued)
                            else if (ownership.settled(current.currentPosition) == PlaybackEffect.RESUME) resume()
                            else publish()
                        }
                    }
                    media.setOnCompletionListener { current ->
                        if (currentPlayer(token, current) && playing) guarded {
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

    private fun queueExternalSeek(target: Int, resume: Boolean) = queueExternalTransport {
        // A verified rename may have rebound the pinned stream within this command's generation.
        recording?.let { seekMatching(it, target, resume) }
    }

    private fun queueExternalTransport(command: () -> Unit) = guarded {
        ownership.discontinuity()
        quietStart?.cancel()
        quietStart = null
        ownership.clearQuiet()
        main.removeCallbacks(idleRelease)
        val generation = ownership.generation
        val revision = ownership.beginExternalCommand()
        // Publishing synchronously revokes the exact scrub lease; UI collector scheduling is
        // not part of audible authority. No UI callback is retained by the service.
        publish()
        check(main.post {
            if (!destroyed && ownership.currentGesture(generation, revision)) {
                ownership.delivered()
                guarded(command)
            }
        }) { "Playback command dispatch was rejected" }
    }

    private fun resume() {
        val effect = ownership.requestPlay()
        if (effect == PlaybackEffect.IGNORE) return
        main.removeCallbacks(idleRelease)
        when (effect) {
            PlaybackEffect.PUBLISH -> { publish(); return }
            PlaybackEffect.REWIND -> { recording?.let { seekMatching(it, 0, true) }; return }
            PlaybackEffect.START -> Unit
            else -> return
        }
        ensureForeground()
        val selectedPlayer = player ?: return
        val generation = ownership.generation
        val revision = ownership.transportIntentRevision
        quietStart?.cancel()
        ownership.awaitQuiet()
        publish()
        quietStart = scope.launch {
            try {
                check(previewQuietCoordinator.awaitQuiet()) { "Previous audio preview could not be silenced" }
                if (!currentPlayer(generation, selectedPlayer) || !ownership.currentGesture(generation, revision) ||
                    ownership.afterQuiet() != PlaybackEffect.START) return@launch
                if (!acquireFocus()) {
                    pauseCurrent()
                    AppFeedbackCenter.post(getString(R.string.recording_playback_focus_denied), FeedbackTone.ERROR)
                    return@launch
                }
                ownership.clearQuiet()
                selectedPlayer.start()
                applyProgress(ownership.started(observed()))
                publish()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (currentPlayer(generation, selectedPlayer) && ownership.currentGesture(generation, revision)) fail(error)
            }
        }
    }

    private fun acquireFocus(): Boolean {
        if (focus != null) return true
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
        focus = request
        val granted = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (!granted) abandonFocus()
        return granted
    }

    private fun abandonFocus() {
        val owned = focus
        focus = null
        if (owned != null) cleanup { audio.abandonAudioFocusRequest(owned) }
    }

    internal fun pauseMatching(expected: RecordingEntity) {
        if (recording?.let { samePlaybackRecording(it, expected) } == true) pauseCurrent()
    }
    internal fun pauseCurrent() = guarded {
        ownership.discontinuity()
        ownership.pause()
        RecordingPlayback.revokeScrub(this)
        pauseTransport(releaseFocus = true)
    }
    internal fun suspendForGestureMatching(expected: RecordingEntity, authority: RecordingScrubAuthority) = guarded {
        val key = authority.key
        if (!authority.active || !ownsRecording(expected) ||
            !ownership.currentGesture(key.generation, key.transportIntentRevision)) return@guarded
        val handoff = ownership.handoff(player != null, authority.resumePlayback)
        // The gesture AudioTrack owns audible playback; keep focus until it resumes or is cancelled.
        pauseTransport(releaseFocus = false)
        if (handoff == PlaybackEffect.HOLD) authority.acknowledgePlaybackSuspended()
    }
    private fun pauseTransport(releaseFocus: Boolean) {
        quietStart?.cancel()
        quietStart = null
        ownership.clearQuiet()
        val sample = playing && prepared
        if (sample) player?.pause()
        if (sample && !ownership.seeks.pending) ownership.paused(player?.currentPosition ?: position, sampled = true)
        else ownership.paused()
        main.removeCallbacks(progress)
        if (releaseFocus) abandonFocus()
        publish()
        demotePaused()
    }
    internal fun seekMatching(expected: RecordingEntity, target: Int, resume: Boolean) = guarded {
        if (recording?.let { samePlaybackRecording(it, expected) } != true) return@guarded
        RecordingPlayback.revokeScrub(this)
        ownership.discontinuity()
        quietStart?.cancel()
        quietStart = null
        ownership.clearQuiet()
        if (resume) {
            main.removeCallbacks(idleRelease)
            ensureForeground()
            ownership.resume()
        } else {
            ownership.pause()
        }
        ownership.seekTo(target)
        if (prepared) {
            if (playing) player?.pause()
            ownership.paused()
            main.removeCallbacks(progress)
            ownership.seeks.request(position, resume)?.let { player?.seekTo(it) }
        }
        if (!resume) abandonFocus()
        publish()
        if (!resume) demotePaused()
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
        val transport = recordingPlaybackPhase(playing, ownership.wantsPlayback)
        val statusText = when (transport) {
            RecordingPlaybackPhase.PREPARING -> R.string.recording_playback_preparing
            RecordingPlaybackPhase.PLAYING -> R.string.recording_playback_playing
            RecordingPlaybackPhase.PAUSED -> R.string.recording_playback_paused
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
            .setOnlyAlertOnce(true).setOngoing(transport.offersPause).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .addAction(if (transport.offersPause) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                getString(if (transport.offersPause) R.string.player_pause else R.string.player_play),
                actionIntent(if (transport.offersPause) ACTION_PAUSE else ACTION_PLAY))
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
        RecordingPlayback.publish(this, RecordingPlaybackState(recording, ownership.ready, playing,
            position, duration, ownership.generation, wantsPlayback = ownership.wantsPlayback,
            transportIntentRevision = ownership.transportIntentRevision, playbackAnchor = anchor))
        if (!updateNotification) return
        val session = session ?: return
        val title = recording?.displayName.orEmpty()
        // Seeks and transport changes still publish their clock/state, but not identical metadata.
        if (publishedMetadataTitle != title || publishedMetadataDuration != duration) {
            session.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration.toLong()).build())
            publishedMetadataTitle = title
            publishedMetadataDuration = duration
        }
        session.setPlaybackState(PlaybackState.Builder().setActions(
            PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or PlaybackState.ACTION_SEEK_TO)
            .setState(if (playing) PlaybackState.STATE_PLAYING else if (ownership.wantsPlayback) PlaybackState.STATE_BUFFERING
                else PlaybackState.STATE_PAUSED, position.toLong(), if (playing) 1f else 0f).build())
        if (updateNotification && ownership.active) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        }
    }

    private fun releaseTransport() {
        RecordingPlayback.retireServiceScrub(this)
        scrubAdmission = null
        quietStart?.cancel()
        quietStart = null
        ownership.cancelStarts()
        main.removeCallbacks(idleRelease)
        ownership.retire()
        clearProviderOpenDeadline()
        opening?.cancel()
        opening = null
        main.removeCallbacks(progress)
        val ownedPlayer = player
        player = null
        val ownedSource = source
        source = null
        ownership.detached()
        cleanup { ownedPlayer?.release() }
        cleanup { ownedSource?.close() }
        abandonFocus()
    }
    private fun finishPlayback(retainPosition: Boolean = false) {
        val retained = if (retainPosition) RecordingPlaybackState(recording, false, false,
            position, duration, ownership.generation) else null
        retainedPause = retainPosition
        releaseTransport()
        recording = null
        ownership.finished()
        if (!destroyed) cleanup {
            publish()
            if (retained != null) RecordingPlayback.publish(this, retained)
        }
        closeSession()
        cleanup { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        foreground = false
        cleanup { getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
        if (!RecordingPlayback.hasPendingStart()) stopSelf()
    }
    private fun fail(error: Throwable) {
        finishPlayback()
        reportPlaybackFailure(applicationContext, error)
    }
    private inline fun guarded(block: () -> Unit) {
        if (destroyed) return
        try { block() } catch (error: Exception) { fail(error) }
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
        if (retainedPause) releaseTransport() else finishPlayback()
        destroyed = true
        RecordingPlayback.detach(this)
        scope.cancel()
        if (noisyRegistered) { noisyRegistered = false; cleanup { unregisterReceiver(noisy) } }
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
