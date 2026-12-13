package app.smallthingz.reverb

import smallthingz.ui.util.closePreservingPrimaryFailure

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log

import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException
import java.io.PrintWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val MAX_PENDING_DURABLE_SAVE_ADMISSIONS = 4

internal class UiForegroundOwnerTracker {
    private val owners = IdentityHashMap<Any, Unit>()
    private var retired = false
    @Volatile private var foreground = false

    @Synchronized
    fun update(owner: Any, foreground: Boolean): Boolean {
        if (!foreground) owners.remove(owner)
        else if (!retired) owners[owner] = Unit
        this.foreground = owners.isNotEmpty()
        return this.foreground
    }

    fun isForeground(): Boolean = foreground

    @Synchronized
    fun clear() {
        owners.clear()
        foreground = false
    }

    @Synchronized
    fun retire() {
        retired = true
        clear()
    }

    @Synchronized
    fun size(): Int = owners.size
}

internal fun serviceOwnerRegistrationMayApply(
    serviceDestroying: Boolean,
    registering: Boolean,
): Boolean = !registering || !serviceDestroying

internal fun quickTileCommandBufferSlot(
    action: String?,
    storageCode: Int?,
): ReverbService.BufferSlot? = if (action == ReverbService.ACTION_QUICK_TILE_COMMAND && storageCode != null) {
    ReverbService.BufferSlot.fromStorageCode(storageCode)
} else {
    null
}

internal fun quickTileCommandNeedsMicrophoneForeground(foregroundServiceTypes: Int): Boolean =
    foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0

internal fun combineRecorderTerminalFailureMessages(
    primary: String,
    secondary: String?,
): String {
    val detail = secondary?.trim().orEmpty()
    if (detail.isBlank() || primary.contains(detail)) return primary
    return "$primary $detail"
}

internal fun combineRecorderTerminalPersistenceFailures(
    primary: String,
    intentPersisted: Boolean,
    persistenceSummary: String,
    intentFailureDetails: List<String>,
    sealFailureDetail: String?,
): String {
    if (intentPersisted && sealFailureDetail == null) return primary
    val details = (intentFailureDetails + listOfNotNull(sealFailureDetail))
        .map(String::trim).filter(String::isNotEmpty).distinct()
    val secondary = details.fold(persistenceSummary, ::combineRecorderTerminalFailureMessages)
    return combineRecorderTerminalFailureMessages(primary, secondary)
}

internal fun recorderCommandGenerationMayApply(
    expectedGeneration: Long?,
    currentGeneration: Long,
): Boolean = expectedGeneration == null || expectedGeneration == currentGeneration

// Keep the nullable platform result typed: compatibility wrappers returning Unit cannot own a start.
internal inline fun requireServiceStarted(start: () -> ComponentName?): ComponentName =
    start() ?: throw IllegalStateException("Service start returned no component")

internal enum class DurableSaveLifetimeRejection(val explanation: String) {
    SERVICE_STOPPING("Saving paused because the recording service is stopping"),
    FOREGROUND_TIMED_OUT("Saving paused because Android ended the background work lifetime"),
    SUPERSEDED_GENERATION("Saving paused because this work belongs to an earlier service generation"),
}

/** A modeled lifecycle refusal, with no fabricated platform cause. */
internal class DurableSaveLifetimeRejectedException(val rejection: DurableSaveLifetimeRejection) :
    IllegalStateException(rejection.explanation)

internal data class DurableSaveLifetimeAttempt(val failure: RuntimeException?)

/** Main-thread foreground handoff; never owns terminal delivery or cleanup. */
internal fun attemptDurableSaveLifetimeProtection(
    rejection: DurableSaveLifetimeRejection?,
    start: () -> ComponentName?,
    promote: () -> Unit,
): DurableSaveLifetimeAttempt {
    if (rejection != null) return DurableSaveLifetimeAttempt(DurableSaveLifetimeRejectedException(rejection))
    return try {
        requireServiceStarted(start)
        promote()
        DurableSaveLifetimeAttempt(null)
    } catch (error: RuntimeException) {
        DurableSaveLifetimeAttempt(error)
    }
}

internal inline fun commitRecorderPreferenceMutation(
    commit: () -> Boolean,
    onException: (Throwable) -> Unit = {},
): Boolean = try {
    commit()
} catch (error: Throwable) {
    runCatching { onException(error) }
    false
}

internal data class CaptureIntentPreferenceSnapshot(
    val enabled: DurablePreferenceValueSnapshot,
    val bufferSlot: DurablePreferenceValueSnapshot,
)

internal fun snapshotCaptureIntentPreferences(
    prefs: SharedPreferences,
): CaptureIntentPreferenceSnapshot = CaptureIntentPreferenceSnapshot(
    enabled = prefs.snapshotDurablePreferenceValue(PrefKey.AUDIO_MEMORY_ENABLED),
    bufferSlot = prefs.snapshotDurablePreferenceValue(PrefKey.CAPTURE_BUFFER_SLOT),
)

internal fun restoreCaptureIntentPreferences(
    prefs: SharedPreferences,
    snapshot: CaptureIntentPreferenceSnapshot,
    onException: (Throwable) -> Unit = {},
): Boolean {
    val editor = prefs.edit()
        .restoreDurablePreferenceValue(PrefKey.AUDIO_MEMORY_ENABLED, snapshot.enabled)
        .restoreDurablePreferenceValue(PrefKey.CAPTURE_BUFFER_SLOT, snapshot.bufferSlot)
    return commitRecorderPreferenceMutation(
        commit = editor::commit,
        onException = { error ->
            Log.e("ReverbService", "Recorder intent rollback commit threw", error)
            onException(error)
        },
    )
}

internal fun quickTileStartedLifetimeMayStop(
    serviceDestroying: Boolean,
    listeningIntentEnabled: Boolean,
    recorderState: Int,
    captureInitializationPending: Boolean,
    foregroundStartBlocked: Boolean,
    foregroundServiceTimedOut: Boolean,
    persistenceFailureBlocked: Boolean,
    exportActive: Boolean,
    bufferClearActive: Boolean,
    settingsRuntimeActive: Boolean,
    retentionActive: Boolean,
): Boolean = !serviceDestroying &&
    !serviceHasPendingCaptureInitializationLifetime(
        captureInitializationPending, listeningIntentEnabled, foregroundStartBlocked,
        foregroundServiceTimedOut, persistenceFailureBlocked,
    ) &&
    !serviceHasHealthyListeningLifetime(
        recorderState, listeningIntentEnabled, foregroundStartBlocked,
        foregroundServiceTimedOut, persistenceFailureBlocked,
    ) &&
    // A paused retry intent is not foreground work. Still retain any input whose Stop tail
    // has not yet moved it out of LISTENING, even if its durable intent was already disabled.
    recorderState != ReverbService.STATE_LISTENING &&
    !exportActive &&
    !bufferClearActive &&
    !settingsRuntimeActive &&
    !retentionActive

internal class IdentityOwnerRegistry<T : Any> {
    private val owners = ArrayList<T>()

    @Volatile
    private var active: T? = null

    fun current(): T? = active

    @Synchronized
    fun register(owner: T): Boolean {
        owners.removeAll { it === owner }
        val changed = active !== owner
        owners += owner
        active = owner
        return changed
    }

    @Synchronized
    fun unregister(owner: T): Boolean {
        val wasActive = active === owner
        owners.removeAll { it === owner }
        if (wasActive) active = owners.lastOrNull()
        return wasActive
    }

    @Synchronized
    fun clearAll() {
        owners.clear()
        active = null
    }

    @Synchronized
    fun size(): Int = owners.size
}

@SuppressLint("ImplicitSamInstance")
open class ReverbService : Service() {
    @Volatile
    private var sampleRate = PREFERRED_DEFAULT_SAMPLE_RATE

    @Volatile
    private var fillRate = 96_000L

    @Volatile
    private var audioSource = AudioSourceMode.defaultMode().sourceValue

    @Volatile
    private var sourceMode = AudioSourceMode.defaultMode()

    @Volatile
    private var channelMode = ChannelMode.MONO

    @Volatile
    private var pcmSampleFormat = PcmSampleFormat.PCM_16

    @Volatile
    private var outputFormat = ExportFormat.WAV

    @Volatile
    private var outputCodec = ExportCodec.PCM_16

    @Volatile
    private var inputRouteMode = InputRouteMode.AUTO

    @Volatile
    private var state = STATE_READY

    @Volatile
    private var activeBufferSlot = BufferSlot.ONE_SHOT

    @Volatile
    private var audioRecord: CaptureAudioInput? = null

    @Volatile
    private var audioRecordGeneration = Long.MIN_VALUE
    @Volatile private var bootCaptureConfirmation: BootCaptureConfirmation? = null
    @Volatile private var bootNoticeConfirmation: BootCaptureConfirmation? = null
    private var bootNoticeInputEpoch = Long.MIN_VALUE
    // A vacant input slot still has an owner during synchronous recovery. Every release,
    // including a vacant one, invalidates older operations so null cannot alias a successor.
    private val audioRecordReleaseGeneration = AtomicLong()

    private class CaptureInputOperationOwner(
        var input: CaptureAudioInput?,
        val continuityGeneration: Long,
        var releaseGeneration: Long,
    )

    private class CaptureRestartChain(val continuityGeneration: Long, val observedAtMillis: Long) {
        var attempts = 0
        var input: CaptureIoCoordinator.Input? = null
    }
    // Guarded by listeningIntentLock. Installation is not progress; only consumed replacement
    // PCM ends this chain. Continuous configuration restarts retain its original outage time.
    @Volatile private var captureRestartChain: CaptureRestartChain? = null

    // Only a positive, already-admitted read can carry drain authority into generic teardown.
    private class AcceptedCaptureReadOwner(
        val input: CaptureAudioInput,
        val continuityGeneration: Long,
        val releaseGeneration: Long,
        val commandGeneration: Long,
        val queued: Boolean = false,
    )

    private val listeningCommandGeneration = AtomicLong()
    // Accepted explicit intent retires queued foreground work without changing healthy PCM.
    private val foregroundAdmissionGeneration = AtomicLong()
    // Command versions also advance for harmless destination changes. This separate epoch
    // advances only when capture continuity breaks, so an in-flight read can survive a buffer
    // handoff without surviving Stop -> Start or failure boundaries.
    private val captureContinuityGeneration = AtomicLong()
    // Persistence interruption retires held gate output permanently. Ordinary Stop also
    // advances continuity, but must still flush PCM accepted before that command.
    @Volatile private var persistenceInterruptedCaptureEpoch = Long.MIN_VALUE
    private var silenceGateConfig = SilenceGateConfig()
    private var silenceGateStream: SilenceGateStream? = null
    private var silenceGateDrainOwner: AcceptedCaptureReadOwner? = null
    // Audio-thread ownership of the last retained PCM sink, independently of UI destination
    // generations. A final admitted old-destination read must finish before this moves.
    private var lastCaptureSinkSlot: BufferSlot? = null
    private var silenceGateSlot: BufferSlot? = null
    private var silenceGateEpoch = Long.MIN_VALUE
    private var silenceGateDelivering = false
    @Volatile private var silenceSampleRequest: SilenceSampleRequest? = null
    @Volatile private var serviceDestroying = false
    @Volatile private var captureInitializationPending = true
    @Volatile private var captureStoresAdmitted = false
    @Volatile private var captureStoresReady = false
    private val listeningIntentLock = captureIntentPreferenceLock
    @Volatile private var durableListeningIntentEnabled = false
    @Volatile private var durableCaptureBufferSlot: BufferSlot? = null
    @Volatile private var durableCaptureIntentAuthorityValid = false

    @Volatile
    private var foregroundStartBlocked = false
    // Guarded by listeningIntentLock. A focus-return retry is bounded to this capture intent.
    private val foregroundCaptureRetryGate = ForegroundCaptureRetryGate()

    @Volatile
    private var activeExportToken: ExportCancellationToken? = null

    @Volatile
    private var activeExportFuture: Future<*>? = null

    @Volatile
    private var activeExportReceiver: AudioFileReceiver? = null

    private val exportStateLock = Any()
    private var exportAdmissionClosed = false // Guarded only by the short exportStateLock.
    private val durableSaveOwners = linkedMapOf<Long, DurableSaveOwner>()
    private val exportUiGeneration = AtomicLong()
    private val durableWorkGeneration = AtomicLong()
    private var durableRecoveryQueued = false
    private lateinit var durableSaveAdmissionExecutor: ExecutorService
    private val durableSaveCoordinator by lazy { DurableSaveCoordinator.get(applicationContext) }

    @Volatile
    private var foregroundServiceTypes = 0

    private val foregroundPublication = RetentionForegroundPublication(
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
    )
    // Main-owned proof that the current foreground notification presents microphone status.
    private var publishedRecordingNotificationText: Int? = null

    @Volatile
    private var foregroundServiceTimedOut = false

    @Volatile
    private var persistenceFailureBlocked = false

    @Volatile
    private var cachedRetentionSampleBytes = 0L

    @Volatile
    private var oneShotBufferEnabled = true

    @Volatile
    private var loopingBufferEnabled = true

    @Volatile
    private var configuredRetentionMode: RetentionMode? = null

    @Volatile
    private var cachedConfigSnapshot: RecorderConfigurationSnapshot? = null

    @Volatile
    private var configuredCaptureSnapshot: RecorderConfigurationSnapshot? = null

    private val visualizationCallbacks = IdentityFrameMailbox<VisualizationCallback, VisualizationFrame>()
    private val deliverVisualizationFrame: (VisualizationCallback, VisualizationFrame) -> Unit = { callback, frame ->
        if (visualizationFrameMayDeliver(frame.captureCommandGeneration, frame.captureContinuityGeneration,
                listeningCommandGeneration.get(), captureContinuityGeneration.get(), serviceDestroying)) {
            callback.frame(frame)
        }
    }

    // Audio-owner-only; lifetimes without a visualizer never allocate FFT scratch.
    private var visualizationAnalyzer: VisualizationEngine? = null
    private var visualizationAnalyzerEpoch: Long? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val capturePolicyNotificationRefreshQueued = AtomicBoolean(false)
    private val capturePolicyNotificationRefresh = Runnable {
        capturePolicyNotificationRefreshQueued.set(false)
        refreshCapturePolicyNotificationOnMain()
    }
    private val visualizationDispatchScheduled = AtomicBoolean(false)
    private var visualizationFaulted = false

    private lateinit var audioThread: HandlerThread
    private lateinit var audioHandler: Handler
    private lateinit var exportWorkExecutor: ExecutorService
    private lateinit var durabilitySyncExecutor: ExecutorService
    private lateinit var bufferClearExecutor: ExecutorService
    private val durabilitySyncInFlight = AtomicBoolean(false)
    private val bufferClearLock = Any()
    private var bufferClearAdmissionClosed = false
    private val quickTileStateOwner = Any()
    private val nextBufferClearOperationId = AtomicLong(1L)
    @Volatile private var bufferClearStatus: BufferClearStatus? = null
    private var activeBufferClearOperation: BufferClearOperation? = null
    private val settingsRuntimeLifetime = SettingsRuntimeLifetime()
    // Queue ownership only; capture persistence never acquires this admission monitor.
    private val settingsAdmissionLock = Any()
    private var settingsAdmissionClosed = false
    private val captureControlFence = CaptureControlFence()
    private val retentionMaintenanceState = RetentionMaintenanceSchedulerState()
    private val retentionObservationPosted = AtomicBoolean()
    private val retentionObservation = Runnable {
        // A wake during the observation must be able to request another pass.
        retentionObservationPosted.set(false)
        scheduleRetentionMaintenanceIfNeeded()
    }
    @Volatile private var lastDurabilitySyncRequestNanos = 0L
    private lateinit var loopingAudioChunkStore: PersistentAudioChunkStore
    private lateinit var oneShotAudioChunkStore: PersistentAudioChunkStore

    private val appUiForegroundOwners = UiForegroundOwnerTracker()
    private val appUiForeground: Boolean get() = appUiForegroundOwners.isForeground()
    private val captureCommands = CaptureCommandAdmission()
    private var nextCaptureTap = 0L // Main only.
    private var latestAcceptedStopTap = 0L // Writer only.
    // Main-thread-only delivered capture lifetime: normal starts plus UI and Quick Settings tickets.
    private var captureCommandStartId = 0

    private val recorderErrors = RecorderErrorState()
    // State polling and its recovery marker are confined to the audio handler.
    private val recorderStateReadErrorGate = RecorderStateReadErrorGate()

    override fun onCreate() {
        super.onCreate()
        RecordingQuickTileStateCache.beginRuntime(quickTileStateOwner)
        val unexpectedBufferRecovery: (String) -> Unit = { detail ->
            RecordingIncidentStore.recordUnexpectedErrorInBackground(
                this,
                "Persistent audio buffer recovery",
                IllegalStateException(detail),
            )
        }
        loopingAudioChunkStore = PersistentAudioChunkStore(
            this,
            onUnexpectedRecovery = unexpectedBufferRecovery,
            onMaintenanceNeeded = { mainHandler.post { scheduleRetentionMaintenanceIfNeeded() } },
        )
        oneShotAudioChunkStore = PersistentAudioChunkStore(
            this,
            cacheFolderName = ONE_SHOT_BUFFER_CACHE_FOLDER_NAME,
            legacyCacheFolderName = null,
            overwriteOldest = false,
            onUnexpectedRecovery = unexpectedBufferRecovery,
            onMaintenanceNeeded = { mainHandler.post { scheduleRetentionMaintenanceIfNeeded() } },
        )
        createNotificationChannel()
        BootResumeNotification.discoverExistingNotice(this)
        audioThread = HandlerThread(THREAD_NAME_AUDIO, Process.THREAD_PRIORITY_AUDIO)
            .also { it.start() }
        audioHandler = Handler(audioThread.looper)
        captureIo = CaptureIoCoordinator(audioHandler,
            onPacket = ::consumeQueuedCapture,
            onInputFailure = ::finishQueuedInputFailure,
            onWriterFailure = { error -> pauseListeningAfterPersistenceFailure("queued PCM writer",
                error as? Exception ?: IOException("Queued PCM writer failed", error)) },
            onDispatchFailure = ::failCaptureWriterDispatch,
        )
        exportWorkExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, THREAD_NAME_EXPORT_WORK).apply {
                priority = Thread.NORM_PRIORITY
                isDaemon = true
            }
        }
        durableSaveAdmissionExecutor = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue(MAX_PENDING_DURABLE_SAVE_ADMISSIONS),
            { runnable -> Thread(runnable, "reverb-save-admission").apply { isDaemon = true } },
        )
        durableSaveCoordinator.setRecoveryRequest(this) {
            mainHandler.post { scheduleDurableSaveRecovery(allowForegroundRetry = true) }
        }
        scheduleDurableSaveRecovery()
        durabilitySyncExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "reverb-durability-sync").apply {
                isDaemon = true
            }
        }
        bufferClearExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "reverb-buffer-clear").apply {
                isDaemon = true
            }
        }
        try {
            loadDurableCaptureIntentPreferences()
        } catch (error: Exception) {
            synchronized(listeningIntentLock) { persistenceFailureBlocked = true }
            reportPersistentStoreFailure("load durable capture intent", error)
        }
        postCaptureWork post@ {
            try {
                // Previous Service teardown and accepted exports may still own these files.
                // Await the pair before taking either store monitor; main remains responsive.
                PersistentAudioChunkStore.awaitDirectoryOwnership(
                    listOf(loopingAudioChunkStore, oneShotAudioChunkStore),
                    cancelled = { serviceDestroying },
                )
                if (serviceDestroying) return@post
                captureStoresAdmitted = true
                loadConfiguredPreferences()
                configurePersistentBuffer()
                switchResolvedCaptureBufferOnAudioThread(notifyTiles = false) {
                    resolveConfiguredCaptureBufferSlot()
                }
                syncOneShotFullQuickTileOnAudioThread()
                captureStoresReady = true
            } catch (error: Exception) {
                captureInitializationPending = false
                if (!serviceDestroying) {
                    pauseListeningAfterPersistenceFailure("initialize", error)
                }
                return@post
            }
            if (serviceDestroying) return@post
            // Adoption remains on the same ordered audio owner as initialization and queued
            // capture commands. Main must never wait for a later command's durable commit.
            run {
                try {
                    if (serviceDestroying) return@run
                    val listeningIntentEnabled = isListeningEnabled()
                    if (!shouldAttemptAutomaticListeningStart(
                            listeningIntentEnabled = listeningIntentEnabled,
                            serviceDestroying = serviceDestroying,
                            foregroundStartBlocked = foregroundStartBlocked,
                            persistenceFailureBlocked = persistenceFailureBlocked,
                        )
                    ) return@run

                    val currentGeneration = listeningCommandGeneration.get()
                    if (shouldEnsureRuntimeCaptureAfterInitialization(
                            listeningIntentEnabled = listeningIntentEnabled,
                            recorderState = state,
                            serviceDestroying = serviceDestroying,
                            foregroundStartBlocked = foregroundStartBlocked,
                            persistenceFailureBlocked = persistenceFailureBlocked,
                        )
                    ) {
                        // Sticky onStartCommand can queue a start with the pre-initialization
                        // generation. Resolving the configured buffer may advance that generation;
                        // always ensure capture with the current one once initialization settles.
                        postCaptureWork(pauseInput = true) post@ { startAudioInputOnAudioThread(currentGeneration) }
                    } else {
                        innerStartListening(currentGeneration)
                    }
                } finally {
                    captureInitializationPending = false
                }
            }
        }
    }

    override fun onDestroy() {
        bootNoticeConfirmation?.close()
        bootCaptureConfirmation?.close()
        bootCaptureConfirmation = null
        // Accepted Settings posts precede the terminal audio close; later callers cannot enqueue.
        synchronized(settingsAdmissionLock) { settingsAdmissionClosed = true }
        // Retire cheap export admission before taking any durability-held intent monitor.
        // Accepted buffered work has already queued both its worker and audio preparation.
        synchronized(exportStateLock) {
            exportAdmissionClosed = true
            durableWorkGeneration.incrementAndGet()
        }
        durableSaveCoordinator.clearRecoveryRequest(this)
        if (::durableSaveAdmissionExecutor.isInitialized) durableSaveAdmissionExecutor.shutdown()
        synchronized(bufferClearLock) { bufferClearAdmissionClosed = true }
        // These short owners retire promptly even if a durability step owns the intent lock.
        // The explicit audio-tail/incident shutdown barrier below remains unchanged.
        captureCommands.closeAdmission()
        appUiForegroundOwners.retire()
        silenceSampleRequest?.fail(getString(R.string.silence_sample_failed))
        silenceSampleRequest = null
        // Generic service teardown is not a user Stop. Preserve the AudioRecord read that already
        // owns the microphone, but prevent any later queued/read-reschedule from starting once
        // teardown begins. Explicit Stop/failure paths already invalidate continuity themselves.
        synchronized(listeningIntentLock) {
            serviceDestroying = true
            publishCaptureIngress()
        }
        captureIo.closeAdmission()
        if (cancelActiveBufferClearForTeardown()) {
            AppFeedbackCenter.post(getString(R.string.clear_buffer_failed) + " " + getString(R.string.failure_service_stopped), FeedbackTone.ERROR)
        }
        retentionMaintenanceState.clear()
        if (::bufferClearExecutor.isInitialized) {
            // Do not interrupt a durability-critical chunk retirement already in flight.
            // Cancellation is observed between chunk steps; store close waits for the current
            // synchronized step before taking terminal ownership.
            bufferClearExecutor.shutdown()
        }
        visualizationCallbacks.clearAll()
        mainHandler.removeCallbacks(visualizationDispatcher)
        visualizationDispatchScheduled.set(false)
        mainHandler.removeCallbacks(capturePolicyNotificationRefresh)
        if (::durabilitySyncExecutor.isInitialized) {
            durabilitySyncExecutor.shutdownNow()
        }
        // Service teardown is not a user cancellation. Keep any in-flight export recoverable.
        flushAndPersistBeforeShutdown()
        // The terminal store-close task is now queued (or complete). Reject any later audio work
        // before doing main-thread incident/tile bookkeeping so nothing can queue behind close.
        // The reserved terminal control quits the writer after its native-return/drain acknowledgement.
        // Timestamp the outage after microphone teardown so incident duration does not include
        // the final in-flight batch that was still successfully persisted. Keep the marker armed
        // so later process-exit evidence can enrich this provisional same-session incident.
        // A planned Stop still draining is not yet an outage. Its armed marker preserves
        // process-death evidence; the drain owner publishes an incident only on actual failure.
        if (synchronized(listeningIntentLock) { pendingKnownCaptureStop == null }) {
            RecordingIncidentStore.recordCaptureServiceStopped(
                this, "Recorder service stopped while capture was running")
        }
        RecordingQuickTileStateCache.markServiceStopped(this, quickTileStateOwner)
        // markServiceStopped already installs the fail-closed snapshot and asynchronously
        // hydrates persisted stopped state. Dispatch it without republishing/invalidation.
        RecordingQuickTiles.refreshCachedSnapshot(this, requestSystemRefresh = true)
        stopForegroundTracked()

        if (::exportWorkExecutor.isInitialized) {
            // onDestroy runs on the main thread. Let already-started export work finish on its
            // executor; verified staging makes process loss recoverable, so waiting here only
            // adds UI/service teardown latency without strengthening durability.
            exportWorkExecutor.shutdown()
        }
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        requestMemoryPressureCheckpoint()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        requestMemoryPressureCheckpoint()
    }

    private val memoryPressureCheckpointPending = AtomicBoolean()

    private fun requestMemoryPressureCheckpoint() {
        if (serviceDestroying || !memoryPressureCheckpointPending.compareAndSet(false, true)) return
        if (!postCaptureWork(failCaptureOnFull = false, rejectIfDeferredPause = true,
                onRejected = { memoryPressureCheckpointPending.set(false) }) {
            // Coalesce queued callbacks, but allow one follow-up during this checkpoint's IO.
            memoryPressureCheckpointPending.set(false)
            if (!serviceDestroying && captureStoresAdmitted) checkpointPersistentStore("memory-pressure checkpoint")
        }) {
            memoryPressureCheckpointPending.set(false)
        }
    }

    override fun onBind(intent: Intent): IBinder {
        noteClientBound()
        return BackgroundRecorderBinder()
    }

    override fun onRebind(intent: Intent) {
        noteClientBound()
        super.onRebind(intent)
    }

    private fun noteClientBound() {
        retrySuspendedListeningIfUiForeground()
    }

    private fun retrySuspendedListeningIfUiForeground() {
        if (serviceDestroying || !::audioHandler.isInitialized) return
        // Bind, focus and lifecycle callbacks only enqueue. Clear may own the intent lock
        // across durable retirement; sampling and consuming retry flags belongs off main.
        // A refused observation has not consumed retry intent and must not interrupt capture.
        postCaptureWork(failCaptureOnFull = false, rejectIfDeferredPause = true) post@ {
            val retryGeneration = synchronized(listeningIntentLock) {
                if (
                    shouldRetrySuspendedListeningWithForegroundUi(
                        listeningIntentEnabled = isListeningEnabled(),
                        serviceDestroying = serviceDestroying,
                        appUiForeground = appUiForeground,
                        foregroundStartBlocked = foregroundStartBlocked,
                        foregroundServiceTimedOut = foregroundServiceTimedOut,
                        persistenceFailureBlocked = persistenceFailureBlocked,
                        foregroundStartRetryAvailable = foregroundCaptureRetryGate.retryAvailable,
                    )
                ) {
                    foregroundCaptureRetryGate.retryAccepted()
                    foregroundStartBlocked = false
                    foregroundServiceTimedOut = false
                    listeningCommandGeneration.get()
                } else {
                    null
                }
            }
            if (retryGeneration != null) innerStartListening(retryGeneration)
        }
    }

    override fun onUnbind(intent: Intent): Boolean {
        appUiForegroundOwners.clear()
        clearAllVisualizationCallbacks()
        return true
    }

    override fun dump(
        fd: FileDescriptor,
        writer: PrintWriter,
        args: Array<out String>,
    ) {
        if (!isDebuggableBuild()) {
            super.dump(fd, writer, args)
            return
        }
        val persisted = if (captureStoresReady && !serviceDestroying && ::loopingAudioChunkStore.isInitialized) {
            runCatching { loopingAudioChunkStore.peekSnapshot() }.getOrNull()
        } else {
            null
        }
        val oneShot = if (captureStoresReady && !serviceDestroying && ::oneShotAudioChunkStore.isInitialized) {
            runCatching { oneShotAudioChunkStore.peekSnapshot() }.getOrNull()
        } else {
            null
        }
        writer.println("ReverbService")
        writer.println("  state=$state")
        writer.println("  listeningEnabled=${isListeningEnabled()}")
        writer.println("  appUiForeground=$appUiForeground owners=${appUiForegroundOwners.size()}")
        writer.println("  visualizerAttached=${visualizationCallbacks.current() != null} clients=${visualizationCallbacks.size()}")
        writer.println("  activeBuffer=$activeBufferSlot")
        writer.println("  sampleRate=$sampleRate")
        writer.println("  channelCount=${channelMode.channelCount}")
        writer.println("  format=${outputFormat.legacyPrefValue}")
        writer.println("  codec=${outputCodec.legacyPrefValue}")
        writer.println("  fillRate=$fillRate")
        writer.println("  exportDir=${describeConfiguredOutputDirectory(this)}")
        writer.println(
            "  persisted filled=${persisted?.filledBytes ?: 0} duration=${persisted?.durationSeconds ?: 0.0} " +
                "chunks=${persisted?.chunkCount ?: 0} sampleRate=${persisted?.currentSampleRate ?: 0} " +
                "channelCount=${persisted?.currentChannelCount ?: 0} " +
                "lastWrite=${persisted?.lastWriteAtMillis ?: 0}",
        )
        writer.println(
            "  oneShot filled=${oneShot?.filledBytes ?: 0} duration=${oneShot?.durationSeconds ?: 0.0} " +
                "chunks=${oneShot?.chunkCount ?: 0}",
        )
        writer.println("  rawHistoryDirectory=${BUFFER_CACHE_FOLDER_NAME}/${BUFFER_CHUNKS_FOLDER_NAME}")
    }

    private fun commandOneShotFull(bufferSlot: BufferSlot): Boolean? {
        if (!captureStoresReady) return null
        if (bufferSlot != BufferSlot.ONE_SHOT || !oneShotBufferEnabled) return false
        return try {
            oneShotAudioChunkStore.isFull()
        } catch (error: Exception) {
            if (!serviceDestroying) reportPersistentStoreFailure("read one-shot availability", error)
            null
        }
    }

    internal fun isCaptureConfigurationUnavailable(): Boolean =
        !captureStoresReady || configuredRetentionMode == null

    internal fun canRetryCaptureConfiguration(): Boolean =
        canRetryCaptureConfiguration(commandAlreadyAccepted = false)

    private fun canRetryCaptureConfiguration(commandAlreadyAccepted: Boolean): Boolean =
        captureConfigurationRetryMayRun(
            configurationUnavailable = isCaptureConfigurationUnavailable(),
            persistenceFailureBlocked = persistenceFailureBlocked,
            storesAdmitted = captureStoresAdmitted,
            initializationPending = captureInitializationPending,
            recorderListening = state == STATE_LISTENING,
            serviceDestroying = serviceDestroying,
            otherWorkPending = (!commandAlreadyAccepted && captureCommands.isActive()) ||
                hasActiveExport() || hasActiveBufferClear() || settingsRuntimeLifetime.isActive() ||
                retentionMaintenanceState.isActive(),
        )

    private fun retainUiCaptureCommandLifetime(): Boolean {
        // The intent carries no command. A replacement Service must never replay
        // a tap admitted by this exact instance.
        val retained = startService(
            Intent(this, javaClass)
                .setAction(ACTION_UI_CAPTURE_KEEPALIVE),
        ) != null
        if (retained && quickTileCommandNeedsMicrophoneForeground(foregroundServiceTypes)) {
            try {
                val exporting = hasActiveExport()
                promoteForeground(
                    foregroundServiceTypes or foregroundServiceTypesForWork(
                        listening = true,
                        exporting = exporting,
                    ),
                    exporting = exporting,
                )
            } catch (error: RuntimeException) {
                // Reservation supports a delayed Start's foreground eligibility.
                // It must not prevent Stop. The original durable Start path still
                // handles promotion failure by preserving intent and pausing capture.
                Log.w(TAG, "Unable to reserve microphone foreground for Capture command", error)
            }
        }
        return retained
    }

    internal fun requestCaptureBlobTap(
        bufferSlot: BufferSlot,
        feedback: CaptureCommandFeedback<UiCaptureCommandResult>,
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (serviceDestroying ||
            (!captureStoresReady && !canRetryCaptureConfiguration())
        ) return false
        val control = captureControlFence.snapshot()
        val tap = ++nextCaptureTap
        val stop = sampleCaptureStopTarget(bufferSlot)
        val accepted = try {
            captureCommands.submit(
                retainLifetime = ::retainUiCaptureCommandLifetime,
                enqueue = { postCaptureCommandCompletion(it) },
                enqueueCommand = { postCaptureCommand(it, stop) },
                onIdle = {
                    mainHandler.post { releaseCaptureCommandStartedLifetimeIfIdle() }
                },
                onRejected = {
                    val message = getString(R.string.recording_unavailable)
                    feedback.postIfCurrent(
                        value = UiCaptureCommandResult(bufferSlot, CaptureBlobTapAction.NONE,
                            rejectedListeningCommand(), errorMessage = message),
                        enqueue = { mainHandler.post(it) }, isOwnerCurrent = { !serviceDestroying },
                        onUndelivered = { AppFeedbackCenter.post(message, FeedbackTone.ERROR) },
                    )
                },
            ) {
                val outcome = recorderErrors.captureCommand {
                    try {
                        when {
                            tap < latestAcceptedStopTap ->
                                UiCaptureCommandResult(bufferSlot, CaptureBlobTapAction.NONE, rejectedListeningCommand())
                            stop == null || !stop.usesExactStop -> executeCaptureBlobTapOnAudioThread(bufferSlot, control)
                            else -> UiCaptureCommandResult(bufferSlot, CaptureBlobTapAction.STOP,
                                executeCaptureStop(stop, bufferSlot, control, tap))
                        }
                    } catch (error: Exception) {
                        Log.e(TAG, "Capture command failed", error)
                        reportError(userFacingError(getString(R.string.recorder_state_persist_failed), error))
                        UiCaptureCommandResult(bufferSlot, CaptureBlobTapAction.NONE, rejectedListeningCommand())
                    }
                }
                feedback.postIfCurrent(
                    value = outcome.result.copy(errorMessage = outcome.errorMessage),
                    enqueue = { work -> mainHandler.post(work) },
                    isOwnerCurrent = { !serviceDestroying },
                    onUndelivered = { completion ->
                        completion.errorMessage?.let { AppFeedbackCenter.post(it, FeedbackTone.ERROR) }
                    },
                )
            }
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to admit Capture command", error)
            reportError(userFacingError(getString(R.string.recording_unavailable), error))
            false
        }
        if (!accepted) {
            // A rejected queue post may follow a successful started-lifetime reservation.
            // Only normal owner-aware settlement may release it.
            mainHandler.post { releaseCaptureCommandStartedLifetimeIfIdle() }
        }
        return accepted
    }

    private data class CaptureStopTarget(val fence: CaptureIoCoordinator.StopFence, val generation: Long) {
        val usesExactStop: Boolean get() = !fence.onlyIfReading || fence.usesStopBoundary
    }

    private fun sampleCaptureStopTarget(bufferSlot: BufferSlot): CaptureStopTarget? {
        if (!::captureIo.isInitialized) return null
        val earlierTap = captureCommands.isActive()
        return synchronized(captureIngressLock) {
            val published = captureIngress ?: return@synchronized null
            val input = captureIo.currentInput() ?: return@synchronized null
            if (!published.mayStart || published.destination != bufferSlot || published.input !== input.record ||
                published.release != input.releaseGeneration || published.continuity != input.continuityGeneration
            ) return@synchronized null
            CaptureStopTarget(CaptureIoCoordinator.StopFence(input, onlyIfReading = earlierTap), published.command)
        }
    }

    // FULL declines this public request before its command owns execution or changes
    // durable intent. CaptureCommandAdmission releases the unaccepted request's lifetime;
    // the existing capture stays healthy. Failures executing accepted work still use the
    // command's normal failure handling, and dispatch failure still owns global cleanup.
    private fun postCaptureCommand(work: Runnable, stop: CaptureStopTarget? = null): Boolean =
        postCaptureWork(pauseInput = stop != null, stop = stop?.fence,
            stopCommand = stop != null, failCaptureOnFull = false,
            onRejected = { rejectCaptureCommandWork(work) }) { work.run() }

    private fun postCaptureCommandCompletion(work: Runnable): Boolean {
        if (!::captureIo.isInitialized) return audioHandler.post(work)
        // Keep the command alive behind its Stop seal/release tail without freezing
        // a deferred Settings pause or acquiring another PCM prefix.
        return captureIo.postCompletion(rejected = { rejectCaptureCommandWork(work) },
            work = { work.run() }) == CaptureControlMailbox.Admission.ACCEPTED
    }

    private fun executeCaptureStop(
        target: CaptureStopTarget, bufferSlot: BufferSlot, control: Long, tap: Long,
    ): ListeningCommandResult {
        check(audioHandler.looper == Looper.myLooper())
        return synchronized(listeningIntentLock) {
            val input = target.fence.input
            if (!recorderCommandMayApply(target.generation, control) || !captureStoresReady ||
                captureIo.currentInput() !== input || input.record !== audioRecord ||
                input.releaseGeneration != audioRecordReleaseGeneration.get() ||
                input.continuityGeneration != captureContinuityGeneration.get() || activeBufferSlot != bufferSlot ||
                !isLogicalListeningState(state, durableListeningIntentEnabled)
            ) return@synchronized rejectedListeningCommand()
            disableListening(target.generation, control).also {
                // A Stop that overtook a read-blocked toggle supersedes that older tap.
                // Preserve newer taps and all the older non-toggle tickets.
                if (it.accepted) latestAcceptedStopTap = tap
            }
        }
    }

    private fun executeCaptureBlobTapOnAudioThread(
        bufferSlot: BufferSlot,
        control: Long,
    ): UiCaptureCommandResult {
        check(audioHandler.looper == Looper.myLooper())
        return synchronized(listeningIntentLock) {
            fun rejected() = UiCaptureCommandResult(
                bufferSlot, CaptureBlobTapAction.NONE, rejectedListeningCommand(),
            )
            if (!recorderCommandMayApply(null, control)) return@synchronized rejected()
            val stopping = isLogicalListeningState(state, durableListeningIntentEnabled) && activeBufferSlot == bufferSlot
            if (!stopping && isCaptureConfigurationUnavailable()) {
                if (!canRetryCaptureConfiguration(commandAlreadyAccepted = true)) return@synchronized rejected()
                if (!retryCaptureConfiguration(
                        resetReadiness = {
                            captureStoresReady = false
                            configuredRetentionMode = null
                        },
                        configure = {
                            loadConfiguredPreferences()
                            configurePersistentBuffer()
                            syncOneShotFullQuickTileOnAudioThread()
                        },
                        publishReadiness = { captureStoresReady = true },
                        onFailure = { error ->
                            pauseListeningAfterPersistenceFailure("retry recorder configuration", error)
                        },
                    )
                ) return@synchronized rejected()
            }
            if (!captureStoresReady) return@synchronized rejected()
            val generation = listeningCommandGeneration.get()
            val listening = isLogicalListeningState(state, durableListeningIntentEnabled)
            // A needed Stop never depends on a store availability probe or microphone permission.
            val action = if (listening && activeBufferSlot == bufferSlot) {
                CaptureBlobTapAction.STOP
            } else {
                val oneShotFull = commandOneShotFull(bufferSlot) ?: return@synchronized rejected()
                captureBlobTapAction(
                    requested = bufferSlot,
                    isListening = listening,
                    activeBuffer = activeBufferSlot,
                    oneShotEnabled = oneShotBufferEnabled,
                    oneShotFull = oneShotFull,
                    loopingEnabled = loopingBufferEnabled,
                )
            }
            // Resolve once under the existing durable authority lock. A failed commit is never
            // retried or reinterpreted as another toggle.
            val result = when (action) {
                CaptureBlobTapAction.START -> enableListening(bufferSlot, generation, control)
                CaptureBlobTapAction.STOP -> disableListening(generation, control)
                CaptureBlobTapAction.SWITCH -> selectCaptureBuffer(bufferSlot, generation, control)
                CaptureBlobTapAction.NONE -> rejectedListeningCommand()
            }
            UiCaptureCommandResult(bufferSlot, action, result)
        }
    }

    fun enableListening(
        bufferSlot: BufferSlot,
        expectedGeneration: Long? = null,
        expectedControl: Long? = null,
    ): ListeningCommandResult {
        if (serviceDestroying) return rejectedListeningCommand()
        if (!captureStoresReady && captureInitializationPending) {
            // Persist the requested intent now; initialization validates the writable destination
            // before opening AudioRecord. Stop/Destroy can invalidate its queued continuation.
            return setListeningEnabled(true, bufferSlot, expectedGeneration, expectedControl)
        }
        val oneShotFull = commandOneShotFull(bufferSlot) ?: return rejectedListeningCommand()
        if (!canActivateCaptureBuffer(
                requested = bufferSlot,
                oneShotEnabled = oneShotBufferEnabled,
                oneShotFull = oneShotFull,
                loopingEnabled = loopingBufferEnabled,
            )
        ) {
            return rejectedListeningCommand()
        }
        if (isLogicalListeningState(state, isListeningEnabled()) && activeBufferSlot != bufferSlot) {
            return ListeningCommandResult(accepted = false, generation = listeningCommandGeneration.get())
        }
        return setListeningEnabled(
            enabled = true,
            requestedBufferSlot = bufferSlot,
            expectedGeneration = expectedGeneration,
            expectedControl = expectedControl,
        )
    }

    fun disableListening(expectedGeneration: Long? = null, expectedControl: Long? = null): ListeningCommandResult {
        return setListeningEnabled(enabled = false, expectedGeneration = expectedGeneration, expectedControl = expectedControl)
    }

    fun selectCaptureBuffer(
        bufferSlot: BufferSlot,
        expectedGeneration: Long? = null,
        expectedControl: Long? = null,
    ): ListeningCommandResult {
        if (serviceDestroying) return rejectedListeningCommand()
        val oneShotFull = commandOneShotFull(bufferSlot) ?: return rejectedListeningCommand()
        val canActivate = canActivateCaptureBuffer(
            requested = bufferSlot,
            oneShotEnabled = oneShotBufferEnabled,
            oneShotFull = oneShotFull,
            loopingEnabled = loopingBufferEnabled,
        )
        if (!canActivate) return rejectedListeningCommand()

        val prefs = getRecorderPreferences(this)
        var previousActiveBuffer = bufferSlot
        var targetChanged = false
        var switchingWhileRecording = false
        var rollbackFailure: IOException? = null
        val generation = synchronized(listeningIntentLock) {
            if (!recorderCommandMayApply(expectedGeneration, expectedControl)) return rejectedListeningCommand()
            if (!durableCaptureIntentAuthorityValid) return@synchronized null
            val previousStoredSlot = durableCaptureBufferSlot
            val previousPreferences = snapshotCaptureIntentPreferences(prefs)
            previousActiveBuffer = activeBufferSlot
            val resolvedGeneration = if (activeBufferSlot == bufferSlot && previousStoredSlot == bufferSlot) {
                listeningCommandGeneration.get()
            } else if (!captureSlotNeedsPersistence(previousStoredSlot, bufferSlot)) {
                activeBufferSlot = bufferSlot
                targetChanged = true
                switchingWhileRecording = isLogicalListeningState(
                    state,
                    durableListeningIntentEnabled,
                )
                listeningCommandGeneration.incrementAndGet()
            } else if (!commitRecorderPreferenceMutation(
                    commit = {
                        prefs.edit().putInt(PrefKey.CAPTURE_BUFFER_SLOT, bufferSlot.storageCode.toInt()).commit()
                    },
                    onException = { error ->
                        Log.e(TAG, "Capture destination commit threw", error)
                        RecordingIncidentStore.recordUnexpectedErrorInBackground(
                            this,
                            "Capture destination preference commit",
                            error,
                        )
                    },
                )
            ) {
                val rollbackPersisted = restoreCaptureIntentAfterFailedMutation(
                    prefs = prefs,
                    snapshot = previousPreferences,
                    authorityWasValid = true,
                )
                if (captureCommandRollbackRequiresFailClosed(rollbackPersisted)) {
                    Log.e(TAG, "Unable to durably restore capture destination after failed selection")
                    rollbackFailure = IOException(
                        "Unable to restore capture destination after failed selection",
                    )
                }
                null
            } else {
                activeBufferSlot = bufferSlot
                targetChanged = true
                switchingWhileRecording = isLogicalListeningState(
                    state,
                    durableListeningIntentEnabled,
                )
                // Target selection is observable state even while idle, so version it too. The
                // stop path follows the durable listening=false intent and is intentionally not
                // cancelled by an unrelated target version change.
                listeningCommandGeneration.incrementAndGet()
            }
            if (resolvedGeneration != null && targetChanged) {
                durableCaptureBufferSlot = bufferSlot
            }
            if (resolvedGeneration != null && targetChanged && switchingWhileRecording) {
                // Keep the QS handoff marker ordered with the slot transaction. A later automatic
                // or user switch must be able to replace this marker before either snapshot emits.
                RecordingQuickTiles.beginHandoff(previousActiveBuffer, bufferSlot, resolvedGeneration)
            }
            if (resolvedGeneration != null) {
                captureControlFence.recordAcceptedControl(expectedControl)
            }
            publishCaptureIngress()
            resolvedGeneration
        }
        if (generation == null) {
            val failure = rollbackFailure
            if (failure != null) {
                pauseListeningAfterPersistenceFailure(
                    operation = "restore capture destination after failed selection",
                    error = failure,
                )
            } else {
                reportError(getString(R.string.recorder_state_persist_failed))
            }
            return ListeningCommandResult(accepted = false, generation = listeningCommandGeneration.get())
        }
        if (targetChanged) {
            if (switchingWhileRecording) {
                postCaptureWork post@ { adoptCaptureGenerationOnAudioThread(generation) }
            } else {
                postCaptureWork post@ { publishQuickTileSnapshotOnAudioThread(refreshTiles = true) }
            }
        }
        return ListeningCommandResult(accepted = true, generation = generation)
    }

    private fun adoptCaptureGenerationOnAudioThread(generation: Long) {
        check(audioHandler.looper == Looper.myLooper())
        val record = audioRecord
        val recordRunning = record != null && captureIo.currentInput()?.storage?.ring?.status()?.terminal == null && runCatching {
            record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        when (
            captureReaderTransition(
                requestedGeneration = generation,
                currentGeneration = listeningCommandGeneration.get(),
                listening = state == STATE_LISTENING && isListeningEnabled(),
                recordRunning = recordRunning,
            )
        ) {
            CaptureReaderTransition.IGNORE -> {
                publishQuickTileSnapshotOnAudioThread(refreshTiles = true)
                return
            }
            CaptureReaderTransition.RESTART -> {
                postCaptureWork(pauseInput = true) post@ {
                    startAudioInputOnAudioThread(generation = generation, continuousRestart = true)
                }
            }
            CaptureReaderTransition.ADOPT -> {

                audioRecordGeneration = generation
                publishQuickTileSnapshotOnAudioThread(refreshTiles = true)
                startQueuedCapture()
            }
        }
    }

    private fun recorderCommandMayApply(expectedGeneration: Long?, expectedControl: Long? = null): Boolean =
        !serviceDestroying && captureControlFence.mayApply(expectedControl) && recorderCommandGenerationMayApply(
            expectedGeneration = expectedGeneration,
            currentGeneration = listeningCommandGeneration.get(),
        )

    private fun rejectedListeningCommand(): ListeningCommandResult =
        ListeningCommandResult(accepted = false, generation = listeningCommandGeneration.get())

    private fun restoreCaptureIntentAfterFailedMutation(
        prefs: SharedPreferences,
        snapshot: CaptureIntentPreferenceSnapshot,
        authorityWasValid: Boolean,
    ): Boolean {
        val rollbackPersisted = restoreCaptureIntentPreferences(
            prefs = prefs,
            snapshot = snapshot,
            onException = { error ->
                RecordingIncidentStore.recordUnexpectedErrorInBackground(
                    this,
                    "Recorder intent rollback commit",
                    error,
                )
            },
        )
        durableCaptureIntentAuthorityValid = captureIntentAuthorityAfterRollback(
            authorityWasValid = authorityWasValid,
            rollbackPersisted = rollbackPersisted,
        )
        return rollbackPersisted
    }

    private fun setListeningEnabled(
        enabled: Boolean,
        requestedBufferSlot: BufferSlot? = null,
        expectedGeneration: Long? = null,
        expectedControl: Long? = null,
    ): ListeningCommandResult {
        val prefs = getRecorderPreferences(this)
        var intentRollbackFailure: IOException? = null
        val generation = synchronized(listeningIntentLock) {
            if (!recorderCommandMayApply(expectedGeneration, expectedControl)) return rejectedListeningCommand()
            val authorityWasValid = durableCaptureIntentAuthorityValid
            val previousEnabled = durableListeningIntentEnabled
            val previousStoredSlot = durableCaptureBufferSlot
            val previousPreferences = snapshotCaptureIntentPreferences(prefs)
            val requestedSlot = requestedBufferSlot ?: persistedCaptureBufferSlot() ?: activeBufferSlot
            val runtimeSlotChanged = enabled && requestedSlot != activeBufferSlot
            val stopIntentChanged = !enabled && previousEnabled
            val needsPersistence = captureIntentPersistenceRequired(
                authorityValid = authorityWasValid,
                previousEnabled = previousEnabled,
                requestedEnabled = enabled,
                previousStoredSlot = previousStoredSlot,
                requestedSlot = requestedSlot,
            )
            val commandGeneration = if (!needsPersistence) {
                if (enabled) {
                    activeBufferSlot = requestedSlot
                    foregroundStartBlocked = false
                    foregroundServiceTimedOut = false
                    persistenceFailureBlocked = false
                }
                if (runtimeSlotChanged) listeningCommandGeneration.incrementAndGet()
                else listeningCommandGeneration.get()
            } else {
                val editor = prefs.edit().putBoolean(PrefKey.AUDIO_MEMORY_ENABLED, enabled)
                if (enabled || !authorityWasValid) {
                    editor.putInt(PrefKey.CAPTURE_BUFFER_SLOT, requestedSlot.storageCode.toInt())
                }
                if (!commitRecorderPreferenceMutation(
                        commit = editor::commit,
                        onException = { error ->
                            Log.e(TAG, "Recorder intent commit threw", error)
                            RecordingIncidentStore.recordUnexpectedErrorInBackground(
                                this,
                                "Recorder intent preference commit",
                                error,
                            )
                        },
                    )
                ) {
                    val rollbackPersisted = restoreCaptureIntentAfterFailedMutation(
                        prefs = prefs,
                        snapshot = previousPreferences,
                        authorityWasValid = authorityWasValid,
                    )
                    if (captureCommandRollbackRequiresFailClosed(rollbackPersisted)) {
                        Log.e(TAG, "Unable to durably restore recorder intent after failed command")
                        intentRollbackFailure = IOException(
                            "Unable to restore recorder intent after failed command persistence",
                        )
                    }
                    null
                } else if (enabled) {
                    durableCaptureIntentAuthorityValid = true
                    durableListeningIntentEnabled = true
                    durableCaptureBufferSlot = requestedSlot
                    activeBufferSlot = requestedSlot
                    foregroundStartBlocked = false
                    foregroundServiceTimedOut = false
                    persistenceFailureBlocked = false
                    listeningCommandGeneration.incrementAndGet()
                } else {
                    // Reserve the armed session below before revoking input admission. Its
                    // disarm belongs to the eventual durable completed-prefix seal.
                    listeningCommandGeneration.get()
                }
            }
            val acceptedGeneration = if (commandGeneration == null || enabled) {
                commandGeneration
            } else {
                val reserved = try {
                    reserveKnownCaptureStopForDrain()
                    true
                } catch (error: Exception) {
                    Log.e(TAG, "Unable to reserve pending Stop evidence", error)
                    RecordingIncidentStore.recordUnexpectedErrorInBackground(this, "Prepare pending Stop evidence", error)
                    false
                }
                if (reserved) {
                    // Publish lifetime ownership before disabled intent can make Main observe
                    // an idle Service. The accepted drain, not its evidence token, owns release.
                    if (knownStopDrainOwner == null) knownStopDrainOwner = pendingKnownCaptureStop
                    finishCapturePolicyAtKnownStop()
                    durableCaptureIntentAuthorityValid = true
                    durableListeningIntentEnabled = false
                    durableCaptureBufferSlot = requestedSlot
                    if (captureIntentRepairClearsPersistenceBlock(authorityWasValid,
                            stopReservationAccepted = true)) persistenceFailureBlocked = false
                    captureContinuityGeneration.incrementAndGet()
                    if (stopIntentChanged) listeningCommandGeneration.incrementAndGet() else commandGeneration
                } else {
                    val rollbackPersisted = restoreCaptureIntentAfterFailedMutation(
                        prefs = prefs, snapshot = previousPreferences, authorityWasValid = authorityWasValid)
                    if (!rollbackPersisted) intentRollbackFailure = IOException(
                        "Unable to restore recorder intent after rejected Stop reservation")
                    null
                }
            }
            if (acceptedGeneration != null) {
                if (enabled) BootResumeNotification.dismissAutomaticStatus(this)
                else BootResumeNotification.dismiss(this)
                foregroundAdmissionGeneration.incrementAndGet()
                foregroundCaptureRetryGate.resetForExplicitIntent()
                captureControlFence.recordAcceptedControl(expectedControl)
            }
            publishCaptureIngress()
            // Queue under the intent transaction: a newer Start cannot arm input before
            // this accepted Stop has an explicit drain or terminal cleanup owner.
            if (acceptedGeneration != null && !enabled) innerStopListening()
            acceptedGeneration
        }
        if (generation == null) {
            val rollbackFailure = intentRollbackFailure
            if (rollbackFailure != null) {
                pauseListeningAfterPersistenceFailure(
                    operation = "restore recorder intent after rejected command",
                    error = rollbackFailure,
                )
            } else {
                reportError(getString(R.string.recorder_state_persist_failed))
            }
            return ListeningCommandResult(
                accepted = false,
                generation = listeningCommandGeneration.get(),
            )
        }
        if (enabled) {
            innerStartListening(generation)
        }
        return ListeningCommandResult(accepted = true, generation = generation)
    }

    private fun isListeningEnabled(): Boolean = synchronized(listeningIntentLock) {
        durableListeningIntentEnabled
    }

    private fun persistedCaptureBufferSlot(): BufferSlot? = synchronized(listeningIntentLock) {
        durableCaptureBufferSlot
    }

    private fun resolveConfiguredCaptureBufferSlot(): BufferSlot {
        val oneShotFull = oneShotBufferEnabled && oneShotAudioChunkStore.isFull()
        val persisted = persistedCaptureBufferSlot()
        return resolveAvailableCaptureBufferSlot(
            preferred = persisted ?: defaultStartupBufferSlot(
                oneShotEnabled = oneShotBufferEnabled,
                oneShotFull = oneShotFull,
                loopingEnabled = loopingBufferEnabled,
            ),
            oneShotEnabled = oneShotBufferEnabled,
            oneShotFull = oneShotFull,
            loopingEnabled = loopingBufferEnabled,
        ) ?: (persisted ?: BufferSlot.ONE_SHOT)
    }

    private fun ensureActiveCaptureTargetOnAudioThread(): Boolean =
        switchResolvedCaptureBufferOnAudioThread(notifyTiles = true) {
            resolveAvailableCaptureBufferSlot(
                preferred = activeBufferSlot,
                oneShotEnabled = oneShotBufferEnabled,
                oneShotFull = oneShotBufferEnabled && oneShotAudioChunkStore.isFull(),
                loopingEnabled = loopingBufferEnabled,
            )
        }

    private fun switchResolvedCaptureBufferOnAudioThread(
        notifyTiles: Boolean,
        drainOwner: AcceptedCaptureReadOwner? = null,
        resolveTargetLocked: () -> BufferSlot?,
    ): Boolean {
        check(audioHandler.looper == Looper.myLooper())
        var previousActiveBuffer = activeBufferSlot
        var switchingWhileRecording = false
        var switchGeneration = Long.MIN_VALUE
        var changed = false
        var persistenceError: IOException? = null
        var rollbackFailed = false
        var failedWhileListening = false

        val accepted = synchronized(listeningIntentLock) {
            if (serviceDestroying && drainOwner == null) return@synchronized false
            if (!durableCaptureIntentAuthorityValid) return@synchronized false
            // Completed PCM owns its data, but cannot replace a newer user's durable command.
            if (drainOwner?.queued == true &&
                drainOwner.commandGeneration != listeningCommandGeneration.get()) return@synchronized false
            val resolved = resolveTargetLocked() ?: return@synchronized false
            if (serviceDestroying && !(drainOwner != null &&
                    activeBufferSlot == BufferSlot.ONE_SHOT && resolved == BufferSlot.LOOPING &&
                    oneShotBufferEnabled && loopingBufferEnabled && oneShotAudioChunkStore.isFull() &&
                    acceptedCaptureDrainIsCurrent(
                        readContinuity = drainOwner.continuityGeneration,
                        currentContinuity = captureContinuityGeneration.get(),
                        readCommand = if (drainOwner.queued) listeningCommandGeneration.get() else drainOwner.commandGeneration,
                        currentCommand = listeningCommandGeneration.get(),
                        readRelease = drainOwner.releaseGeneration,
                        currentRelease = audioRecordReleaseGeneration.get(),
                        inputStillOwned = audioRecord === drainOwner.input &&
                            (drainOwner.queued || audioRecordGeneration == drainOwner.commandGeneration),
                        recorderListening = state == STATE_LISTENING,
                        listeningIntentEnabled = durableListeningIntentEnabled,
                    )
                )) return@synchronized false
            if (activeBufferSlot == resolved) return@synchronized true

            val prefs = getRecorderPreferences(this)
            val previousStoredSlot = durableCaptureBufferSlot
            val previousPreferences = snapshotCaptureIntentPreferences(prefs)
            val listeningEnabled = durableListeningIntentEnabled
            failedWhileListening = isLogicalListeningState(state, listeningEnabled)
            if (captureSlotNeedsPersistence(previousStoredSlot, resolved) &&
                !commitRecorderPreferenceMutation(
                    commit = {
                        prefs.edit().putInt(PrefKey.CAPTURE_BUFFER_SLOT, resolved.storageCode.toInt()).commit()
                    },
                    onException = { error ->
                        Log.e(TAG, "Capture handoff commit threw", error)
                        RecordingIncidentStore.recordUnexpectedErrorInBackground(
                            this,
                            "Capture handoff preference commit",
                            error,
                        )
                    },
                )
            ) {
                val rollbackPersisted = restoreCaptureIntentAfterFailedMutation(
                    prefs = prefs,
                    snapshot = previousPreferences,
                    authorityWasValid = true,
                )
                rollbackFailed = captureCommandRollbackRequiresFailClosed(rollbackPersisted)
                if (rollbackFailed) {
                    Log.e(TAG, "Unable to durably restore capture destination after failed handoff")
                }
                persistenceError = IOException("Unable to persist capture destination handoff")
                return@synchronized false
            }

            durableCaptureBufferSlot = resolved
            previousActiveBuffer = activeBufferSlot
            switchingWhileRecording = isLogicalListeningState(state, listeningEnabled)
            activeBufferSlot = resolved
            if (switchingWhileRecording) {
                switchGeneration = listeningCommandGeneration.incrementAndGet()
                // This marker is tiny in-memory state only. Keep it inside the destination lock
                // so older handoff callbacks cannot overwrite a newer winning slot transaction.
                if (!serviceDestroying) {
                    RecordingQuickTiles.beginHandoff(previousActiveBuffer, resolved, switchGeneration)
                }
            }
            changed = true
            publishCaptureIngress()
            true
        }

        if (!accepted) {
            persistenceError?.let { error ->
                if (serviceDestroying || failedWhileListening || rollbackFailed) {
                    // Losing the handoff transaction is an unexpected capture interruption, not
                    // evidence that the user asked recording to stop. Preserve durable intent so
                    // a later foreground bind can retry once persistence is healthy again.
                    pauseListeningAfterPersistenceFailure("capture destination handoff", error)
                } else {
                    reportPersistentStoreFailure("capture destination handoff", error)
                }
            }
            return false
        }
        if (!changed) return true

        if (switchingWhileRecording) {
            if (audioRecordGeneration != Long.MIN_VALUE) audioRecordGeneration = switchGeneration
        }
        if (!serviceDestroying) publishQuickTileSnapshotOnAudioThread(refreshTiles = notifyTiles)
        return true
    }

    private fun syncOneShotFullQuickTileOnAudioThread(refreshTiles: Boolean = true) {
        check(audioHandler.looper == Looper.myLooper())
        if (serviceDestroying) return
        val cacheGeneration = RecordingQuickTileStateCache.oneShotFullObservationGeneration()
        val full = oneShotBufferEnabled && oneShotAudioChunkStore.isFull()
        // Record every authoritative store observation, not only preference transitions.
        // Settings may temporarily make the process-local preference equal to this value before
        // a failed commit; the runtime generation must still advance so rollback cannot restore
        // stale Full state over the live store observation.
        RecordingQuickTileStateCache.observeRuntimeOneShotFull(this, quickTileStateOwner, full, cacheGeneration)
        publishQuickTileSnapshotOnAudioThread(refreshTiles = refreshTiles)
    }

    private fun readConfiguredCaptureSnapshot(): RecorderConfigurationSnapshot = withRetentionPersistenceLock {
        // A Settings commit can expose attempted preference values before its rollback.
        RecorderConfigurationSnapshot(
            format = getConfiguredOutputFormat(this),
            codec = getConfiguredOutputCodec(this),
            sampleFormat = getConfiguredPcmSampleFormat(this),
            sampleRate = getConfiguredSampleRate(this).takeIf { it > 0 }
                ?: PREFERRED_DEFAULT_SAMPLE_RATE,
            sourceMode = getConfiguredAudioSourceMode(this),
            channelMode = getConfiguredChannelMode(this),
            routeMode = getConfiguredInputRouteMode(this),
            flacCompression = getConfiguredFlacCompression(this),
        )
    }

    private fun loadDurableCaptureIntentPreferences() {
        val decoded = readDurableCaptureIntentPreferences(getRecorderPreferences(this))
        synchronized(listeningIntentLock) {
            durableListeningIntentEnabled = decoded.enabled
            durableCaptureBufferSlot = decoded.bufferSlot
            durableCaptureIntentAuthorityValid = true
        }
        if (!decoded.enabled) BootResumeNotification.dismiss(this)
    }

    private fun loadConfiguredPreferences() {
        loadSilenceGatePreferences()
        val configured = readConfiguredCaptureSnapshot()
        configuredCaptureSnapshot = configured
        sourceMode = configured.sourceMode
        channelMode = configured.channelMode
        inputRouteMode = configured.routeMode
        outputFormat = configured.format
        outputCodec = configured.codec
        pcmSampleFormat = configured.sampleFormat
        sampleRate = configured.sampleRate
        audioSource = sourceMode.sourceValue
        fillRate = sampleRate.toLong() * channelMode.channelCount * pcmSampleFormat.bytesPerSample
        publishConfigurationSnapshot()
        refreshCachedBufferSizing()
    }

    internal open fun loadConfiguration() {
        loadSilenceGatePreferences()
        val configured = readConfiguredCaptureSnapshot()
        configuredCaptureSnapshot = configured
        var selectedSourceMode = configured.sourceMode
        var selectedChannelMode = configured.channelMode
        var selectedRouteMode = configured.routeMode
        val selectedSampleFormat = configured.sampleFormat

        val requestedRate = configured.sampleRate
        val resolvedConfig = resolveOperationalConfiguration(
            preferredSourceMode = selectedSourceMode,
            preferredChannelMode = selectedChannelMode,
            preferredRouteMode = selectedRouteMode,
            preferredRate = requestedRate,
            preferredSampleFormat = selectedSampleFormat,
        )

        if (resolvedConfig != null) {
            selectedSourceMode = resolvedConfig.sourceMode
            selectedChannelMode = resolvedConfig.channelMode
            selectedRouteMode = resolvedConfig.routeMode
        }

        sampleRate = resolvedConfig?.sampleRate ?: 48_000
        pcmSampleFormat = resolvedConfig?.sampleFormat ?: PcmSampleFormat.PCM_16
        fillRate = sampleRate.toLong() * selectedChannelMode.channelCount * pcmSampleFormat.bytesPerSample
        sourceMode = selectedSourceMode
        channelMode = selectedChannelMode
        audioSource = selectedSourceMode.sourceValue
        outputFormat = configured.format
        outputCodec = configured.codec
        inputRouteMode = selectedRouteMode
        publishConfigurationSnapshot()
        refreshCachedBufferSizing()
    }

    private fun publishConfigurationSnapshot() {
        cachedConfigSnapshot = RecorderConfigurationSnapshot(
            format = outputFormat,
            codec = outputCodec,
            sampleFormat = pcmSampleFormat,
            sampleRate = sampleRate,
            sourceMode = sourceMode,
            channelMode = channelMode,
            routeMode = inputRouteMode,
            flacCompression = configuredCaptureSnapshot?.flacCompression ?: DEFAULT_FLAC_COMPRESSION,
        )
    }

    private fun refreshCachedBufferSizing() {
        cachedRetentionSampleBytes = getConfiguredMemorySizeBytes(
            context = this,
            sampleRate = sampleRate,
            channelMode = channelMode,
            sampleFormat = pcmSampleFormat,
        )
    }

    private fun resolveOperationalConfiguration(
        preferredSourceMode: AudioSourceMode,
        preferredChannelMode: ChannelMode,
        preferredRouteMode: InputRouteMode,
        preferredRate: Int,
        preferredSampleFormat: PcmSampleFormat,
    ): OperationalConfig? {
        val routeCandidates = listOf(preferredRouteMode) +
            supportedInputRouteModes(this).filter { it != preferredRouteMode }
        val sourceCandidates = listOf(preferredSourceMode) +
            AudioSourceMode.availableModes().filter { it != preferredSourceMode }
        val channelCandidates = listOf(preferredChannelMode) +
            ChannelMode.entries.filter { it != preferredChannelMode }
        val sampleFormatCandidates = listOf(preferredSampleFormat) +
            PcmSampleFormat.entries.filter { it != preferredSampleFormat }

        routeCandidates.forEach { routeMode ->
            sourceCandidates.forEach { sourceMode ->
                channelCandidates.forEach { channelMode ->
                    sampleFormatCandidates.forEach { sampleFormat ->
                        val sampleRate = resolveOperationalSampleRate(
                            this,
                            preferredRate,
                            sourceMode,
                            routeMode,
                            ExportFormat.WAV,
                            ExportCodec.PCM_16,
                            channelMode,
                            sampleFormat,
                        )
                        if (sampleRate > 0) {
                            return OperationalConfig(
                                sourceMode = sourceMode,
                                channelMode = channelMode,
                                routeMode = routeMode,
                                sampleFormat = sampleFormat,
                                sampleRate = sampleRate,
                            )
                        }
                    }
                }
            }
        }
        return null
    }

    private fun innerStartListening(generation: Long = listeningCommandGeneration.get()) {
        if (
            serviceDestroying ||
            generation != listeningCommandGeneration.get() ||
            !isListeningEnabled() ||
            foregroundServiceTimedOut ||
            foregroundStartBlocked ||
            persistenceFailureBlocked
        ) return
        state = STATE_LISTENING
        publishCaptureIngress()
        val attempt = newForegroundCaptureAttempt(generation)
        try {
            requireServiceStarted {
                startForegroundService(Intent(this, javaClass))
            }
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to start recorder foreground service", error)
            pauseListeningAfterForegroundStartFailure(attempt, error)
            return
        }
    }

    private fun newForegroundCaptureAttempt(generation: Long) = ForegroundCaptureAttempt(
        commandGeneration = generation,
        admissionGeneration = foregroundAdmissionGeneration.get(),
        foregroundAtAttempt = appUiForeground,
    )

    private fun pauseListeningAfterForegroundStartFailure(
        attempt: ForegroundCaptureAttempt,
        error: RuntimeException,
    ) {
        val pausedGeneration = synchronized(listeningIntentLock) {
            if (serviceDestroying || !attempt.isCurrent(
                    listeningCommandGeneration.get(), foregroundAdmissionGeneration.get(),
                )
            ) return
            // Background microphone-FGS rejection can recover on genuine UI foregrounding.
            // A failed eligible attempt must not be retried by its own error sheet losing
            // and restoring focus. Keep the attempt snapshot even if delivery was delayed.
            foregroundCaptureRetryGate.startFailed(attempt.foregroundAtAttempt)
            foregroundStartBlocked = true
            captureContinuityGeneration.incrementAndGet()
            state = STATE_PAUSED
            val next = listeningCommandGeneration.incrementAndGet()
            publishCaptureIngress()
            next
        }
        RecordingIncidentStore.recordCaptureInterrupted(
            this,
            "Capture stopped after foreground service start restriction",
        )
        postCaptureWork(pauseInput = true) post@ {
            if (serviceDestroying || pausedGeneration != listeningCommandGeneration.get() ||
                attempt.admissionGeneration != foregroundAdmissionGeneration.get() ||
                state == STATE_LISTENING
            ) return@post

            try {
                sealActiveChunks()
            } catch (sealError: Exception) {
                reportTerminalCaptureStoreFailure("seal after foreground start restriction", sealError)
            } finally {
                releaseAudioRecord()
                publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
            }
        }
        reportTerminalCaptureFailure(userFacingError(getString(R.string.audio_input_init_failed), error))
        requestServiceStopWhenExportIdle()
    }

    private fun startCaptureAfterForegroundAdmissionOnAudioThread(attempt: ForegroundCaptureAttempt) {
        check(audioHandler.looper == Looper.myLooper())
        synchronized(listeningIntentLock) {
            if (serviceDestroying || !attempt.isCurrent(
                    listeningCommandGeneration.get(), foregroundAdmissionGeneration.get(),
                ) ||
                !durableListeningIntentEnabled || foregroundServiceTimedOut ||
                foregroundStartBlocked || persistenceFailureBlocked
            ) return
            // A delayed platform start observes intent on main, but cannot overtake a durable
            // Stop or publish LISTENING from the intent value observed before that Stop.
            state = STATE_LISTENING
            publishCaptureIngress()
        }
        startAudioInputOnAudioThread(attempt.commandGeneration)
    }

    private fun startAudioInputOnAudioThread(
        generation: Long = listeningCommandGeneration.get(),
        continuousRestart: Boolean = false,
    ) {
        check(audioHandler.looper == Looper.myLooper())
        if (serviceDestroying || !captureStoresAdmitted || generation != listeningCommandGeneration.get()) return
        if (audioRecordGeneration == generation && audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING &&
            captureIo.currentInput()?.storage?.ring?.status()?.terminal == null && captureIo.currentInput() != null) return

        // A newer Start can be admitted before the old Stop callback was posted. Settle
        // that exact old session before a new marker can be armed, without changing new intent.
        try {
            if (synchronized(listeningIntentLock) { pendingKnownCaptureStop != null }) {
                sealActiveChunks()
                synchronized(listeningIntentLock) {
                    if (serviceDestroying || generation != listeningCommandGeneration.get() || !durableListeningIntentEnabled) return
                    check(pendingKnownCaptureStop == null) { "Capture restart overtook pending Stop drain" }
                }
            }
            releaseAudioRecord()
            if (!retireKnownStopDrainBeforeRestart(generation)) return
        } catch (error: Exception) {
            reportPendingKnownCaptureStopDrainFailure(error)
            pauseListeningAfterPersistenceFailure("seal pending Stop before capture restart", error)
            return
        }
        if (serviceDestroying || generation != listeningCommandGeneration.get() || state != STATE_LISTENING || !isListeningEnabled()) return
        // Binding the paused UI should not probe microphone hardware. Resolve the
        // requested configuration only when capture is actually about to start.
        val hasActiveTarget = try {
            loadConfiguration()
            configurePersistentBuffer()
            if (serviceDestroying || generation != listeningCommandGeneration.get() || !isListeningEnabled()) return
            val activeTarget = ensureActiveCaptureTargetOnAudioThread()
            if (activeTarget && hasWritableCaptureTarget()) prepareCaptureReadBuffersOnAudioThread()
            activeTarget
        } catch (error: Exception) {
            pauseListeningAfterPersistenceFailure("configure before capture", error)
            return
        }

        if (serviceDestroying) return
        // A same-Service foreground retry can recover the initializer's failed configuration.
        // Publish that completed storage transition before a native microphone owner can exist.
        captureStoresReady = true
        if (!hasActiveTarget || !hasWritableCaptureTarget()) {
            pauseListeningForNoWritableBufferOnAudioThread(generation)
            return
        }
        val currentGeneration = listeningCommandGeneration.get()
        if (serviceDestroying) return
        if (generation != currentGeneration) {
            if (!serviceDestroying && state == STATE_LISTENING && isListeningEnabled()) {
                postCaptureWork(pauseInput = true) post@ { startAudioInputOnAudioThread(currentGeneration) }
            }
            return
        }
        val record = createAudioRecord()
        audioRecord = record
        audioRecordGeneration = generation
        if (serviceDestroying || generation != listeningCommandGeneration.get() || !isListeningEnabled()) {
            releaseAudioRecord()
            return
        }
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            failListeningOnAudioThread(getString(R.string.audio_input_init_failed), null, generation)
            return
        }

        try {
            registerCapturePolicyObservation(record)
            record.startRecording()
        } catch (error: RuntimeException) {
            Log.e(TAG, "AudioRecord.startRecording failed", error)
            failListeningOnAudioThread(getString(R.string.audio_input_init_failed), error, generation)
            return
        }
        if (serviceDestroying || generation != listeningCommandGeneration.get() || !isListeningEnabled()) {
            releaseAudioRecord()
            return
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            failListeningOnAudioThread(getString(R.string.audio_input_init_failed), null, generation)
            return
        }
        if (!armCaptureIncidentTrackingOnAudioThread(continuousRestart = continuousRestart)) return
        if (serviceDestroying || generation != listeningCommandGeneration.get() || state != STATE_LISTENING || !isListeningEnabled()) return
        lastDurabilitySyncRequestNanos = System.nanoTime()
        publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
        if (!startQueuedCapture()) return
        activateCapturePolicyObservation(record)
    }

    // The writer binds the first accepted packet to its armed native input. Automatic Stop
    // uses the same session even when a fresh on-disk Stop reservation cannot be read.
    private var armedCaptureSession: KnownCaptureStopToken? = null
    private var awaitingCaptureReleaseGeneration = Long.MIN_VALUE

    private fun armCaptureIncidentTrackingOnAudioThread(continuousRestart: Boolean = false): Boolean {
        check(audioHandler.looper == Looper.myLooper())
        return synchronized(listeningIntentLock) {
            if (serviceDestroying) return@synchronized false
            try {
                check(pendingKnownCaptureStop == null) { "Capture arm overtook pending Stop durability" }
                armedCaptureSession = RecordingIncidentStore.recordCaptureStarted(this, continuousRestart)
                awaitingCaptureReleaseGeneration = audioRecordReleaseGeneration.get()
                true
            } catch (error: Exception) {
                pauseListeningAfterPersistenceFailure("arm capture incident tracking", error)
                false
            }
        }
    }

    private data class PendingKnownCaptureStop(
        val token: KnownCaptureStopToken,
        val input: CaptureIoCoordinator.Input?,
    ) {
        var readUnblock: ScheduledFuture<*>? = null // Guarded by listeningIntentLock.
        var drainPosted = false // Guarded by listeningIntentLock.
    }
    // Protected by listeningIntentLock. It also retains an old input's drain proof through release.
    private var pendingKnownCaptureStop: PendingKnownCaptureStop? = null
    // Main reads only this publication; it must never wait on the durability-held intent lock.
    @Volatile private var knownStopDrainOwner: PendingKnownCaptureStop? = null

    private fun reserveKnownCaptureStopForDrain() {
        synchronized(listeningIntentLock) {
            if (pendingKnownCaptureStop != null || knownStopDrainOwner != null) return
            // A concurrent duplicate Stop can arrive after seal but before native release.
            // The existing drain still owns that exact input and its lifetime.
            val token = RecordingIncidentStore.beginKnownCaptureStop(this)
            val input = if (::captureIo.isInitialized) captureIo.currentInput() else null
            val status = input?.storage?.ring?.status()
            val pendingPcm = status != null && (status.terminal == null ||
                (status.occupiedPackets > 0 && !persistenceFailureBlocked))
            val pendingGate = silenceGateStream != null &&
                captureGateOutputMayCommit(silenceGateEpoch, persistenceInterruptedCaptureEpoch)
            if ((pendingPcm || pendingGate) && !token.armed) {
                throw IOException("Accepted capture PCM has no armed session evidence")
            }
            pendingKnownCaptureStop = PendingKnownCaptureStop(token, input)
        }
    }

    private fun completePendingKnownCaptureStopAfterSeal() {
        synchronized(listeningIntentLock) {
            val pending = pendingKnownCaptureStop ?: return
            // A Save or gate seal may precede later accepted packets. Only the entire old
            // input's completed prefix/native acknowledgement can retire this Stop marker.
            if (pending.input?.storage?.ring?.isDrained() == false) return
            when (RecordingIncidentStore.completeKnownCaptureStop(this, pending.token)) {
                DeferredKnownCaptureStopResult.DURABLE,
                DeferredKnownCaptureStopResult.SUPERSEDED -> {
                    pending.readUnblock?.cancel(false)
                    pending.readUnblock = null
                    pendingKnownCaptureStop = null
                }
                DeferredKnownCaptureStopResult.FAILED_REARMED,
                DeferredKnownCaptureStopResult.FAILED_UNCERTAIN ->
                    throw IOException("Stopped capture PCM was sealed but session retirement was not durable")
            }
        }
    }

    private fun reportPendingKnownCaptureStopDrainFailure(error: Throwable) {
        synchronized(listeningIntentLock) {
            val pending = pendingKnownCaptureStop ?: return
            runCatching { RecordingIncidentStore.recordKnownCaptureStopDrainFailure(this, pending.token) }
                .onFailure { if (it !== error) error.addSuppressed(it) }
        }
    }

    private fun scheduleKnownStopReadUnblock() {
        synchronized(listeningIntentLock) {
            val pending = pendingKnownCaptureStop
            if (pending != null && pending.readUnblock == null && pending.input?.storage?.ring?.status()?.reading == true) {
                pending.readUnblock = stopReadWatchdog.schedule({ forceReleaseAudioRecordAfterDrainTimeout(pending) },
                    STOP_NATIVE_READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun innerStopListening(stoppedState: Int = STATE_READY): Unit = synchronized(listeningIntentLock) {
        scheduleKnownStopReadUnblock()
        val owner = knownStopDrainOwner ?: pendingKnownCaptureStop?.also { knownStopDrainOwner = it } ?: return@synchronized
        if (owner.drainPosted) return@synchronized
        owner.drainPosted = true
        postCaptureWork(pauseInput = true, stopDrainOwner = owner,
            onFinished = { if (!serviceDestroying) finishKnownStopDrain(owner) },
            onDeclined = { admission ->
                // CLOSED transfers to teardown; DISPATCH_FAILED transfers to writer-failure
                // cleanup. Neither is permission to drop lifetime before that cleanup runs.
                if (admission == CaptureControlMailbox.Admission.FULL) {
                    reportPendingKnownCaptureStopDrainFailure(IOException("Stop drain reservation was already owned"))
                } else if (admission == CaptureControlMailbox.Admission.DISPATCH_FAILED) {
                    captureIo.afterDispatchFailure { finishKnownStopDrain(owner) }
                }
            }) drain@ {
            if (serviceDestroying) return@drain // The accepted terminal task owns seal/release.
            if (knownStopDrainOwner !== owner) return@drain
            val current = captureIo.currentInput()
            // A failed seal can leave evidence after its input was detached. Retry that
            // seal with no current input, but never seal or release a replacement input.
            if (current != null && current !== owner.input) return@drain
            if (!durableListeningIntentEnabled) state = stoppedState
            try {
                if (captureStoresAdmitted) sealActiveChunks() else completePendingKnownCaptureStopAfterSeal()
            } catch (error: Exception) {
                reportPendingKnownCaptureStopDrainFailure(error)
                reportTerminalCaptureStoreFailure("seal while stopping", error)
            } finally {
                if (current === owner.input) releaseAudioRecord()
                if (captureStoresReady) {
                    publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
                }
            }
        }
        Unit
    }

    private fun finishKnownStopDrain(owner: PendingKnownCaptureStop) {
        synchronized(listeningIntentLock) {
            if (knownStopDrainOwner !== owner) return
            // The evidence may survive a failed seal, but this attempt no longer owns a
            // ticket. A later explicit Stop must be able to schedule a fresh attempt.
            owner.drainPosted = false
            knownStopDrainOwner = null
        }
        mainHandler.post {
            releaseCaptureCommandStartedLifetimeIfIdle()
            requestServiceStopWhenExportIdle()
        }
    }

    private fun retireKnownStopDrainBeforeRestart(generation: Long): Boolean {
        check(Looper.myLooper() == audioHandler.looper)
        return synchronized(listeningIntentLock) {
            // A public Stop can win while the writer seals/releases the previous input.
            // That is supersession, not a persistence failure, and its new drain stays owned.
            if (serviceDestroying || generation != listeningCommandGeneration.get() || !durableListeningIntentEnabled) return@synchronized false
            val owner = knownStopDrainOwner ?: return@synchronized true
            check(pendingKnownCaptureStop == null) { "Capture restart overtook Stop evidence" }
            check(captureIo.retireQueuedStopDrain(owner)) { "Capture restart overtook Stop drain ownership" }
            true
        }
    }

    @SuppressLint("MissingPermission")
    internal open fun createAudioRecord(): CaptureAudioInput? {
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            channelMode.inputChannelMask,
            pcmSampleFormat.audioEncoding,
        )
        if (minBuffer <= 0) {
            Log.e(TAG, "AudioRecord min buffer invalid for $sampleRate Hz")
            return null
        }

        return try {
            val record = AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(pcmSampleFormat.audioEncoding)
                        .setChannelMask(channelMode.inputChannelMask)
                        .setSampleRate(sampleRate)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer * 2, MIN_AUDIO_RECORD_BUFFER_SIZE))
                .build()
            val configured = configureOwnedResourceOrRelease(
                owner = record,
                release = { acquired ->
                    releaseAudioInputWithReporting(
                        release = acquired::release,
                        onFailure = ::reportAudioRecordReleaseFailure,
                    )
                },
            ) { configured ->
                check(configured.state == AudioRecord.STATE_INITIALIZED) {
                    "AudioRecord failed to initialize"
                }
                if (inputRouteMode == InputRouteMode.BUILTIN_MIC) {
                    val builtInMic = findBuiltInMicrophone(this)
                        ?: error("Built-in microphone unavailable")
                    check(configured.setPreferredDevice(builtInMic)) {
                        "Unable to select built-in microphone"
                    }
                }
            }
            AndroidCaptureAudioInput(configured, channelMode.channelCount * pcmSampleFormat.bytesPerSample)
        } catch (error: Exception) {
            Log.e(TAG, "Unable to create AudioRecord", error)
            null
        }
    }

    private fun releaseAudioRecord() {
        releaseAudioRecordIfOwned(null)
    }

    private fun captureInputOwnerMatches(owner: CaptureInputOperationOwner): Boolean =
        audioRecord === owner.input && audioRecordReleaseGeneration.get() == owner.releaseGeneration

    private fun continuingCaptureGeneration(owner: CaptureInputOperationOwner): Long? =
        synchronized(listeningIntentLock) {
            if (serviceDestroying || !captureInputOwnerMatches(owner) ||
                captureContinuityGeneration.get() != owner.continuityGeneration ||
                state != STATE_LISTENING || !isListeningEnabled()
            ) null else listeningCommandGeneration.get()
        }

    private fun releaseAudioRecordIfOwned(owner: CaptureInputOperationOwner?): Boolean {
        val sampled = audioRecord
        if (owner != null && !captureInputOwnerMatches(owner)) return false
        if (::captureIo.isInitialized && !captureIo.detach(sampled)) return false
        val record = synchronized(listeningIntentLock) {
            if (owner != null && !captureInputOwnerMatches(owner)) return false
            lastDurabilitySyncRequestNanos = 0L
            val record = audioRecord
            if (awaitingCaptureReleaseGeneration != Long.MIN_VALUE) {
                armedCaptureSession?.let(RecordingIncidentStore::discardUnadmittedCapture)
                awaitingCaptureReleaseGeneration = Long.MIN_VALUE
            }
            // This guarded release owns the borrowed sample too. Retire it before native
            // callbacks can install a replacement; completed PCM remains a valid result.
            silenceSampleRequest?.failIfRunning(getString(R.string.silence_sample_failed))
            silenceSampleRequest = null
            audioRecord = null
            // A failed native creation/start never transfers this allocation to CaptureIo.
            // Retire it with its input attempt; installed PCM remains owned by the drained input.
            preparedCaptureStorage = null
            audioRecordGeneration = Long.MIN_VALUE
            val releasedGeneration = audioRecordReleaseGeneration.incrementAndGet()
            owner?.apply {
                input = null
                releaseGeneration = releasedGeneration
            }
            publishCaptureIngress()
            record
        }
        // Native cleanup stays outside the intent lock. The operation retains the exact
        // vacancy revision even if Stop, teardown or a replacement wins during cleanup.
        record?.let(::releaseDetachedAudioRecord)
        return true
    }

    private val capturePolicySubscriptions = java.util.IdentityHashMap<CaptureAudioInput, CapturePolicySubscription>()
    private class CapturePolicyOwner(
        val owner: CaptureInputOperationOwner,
        val subscription: CapturePolicySubscription,
    ) {
        // Guarded by listeningIntentLock. Witnesses update their own end independently.
        var activated = false
        var dropout: OwnedCapturePolicyDropout? = null
    }

    private class OwnedCapturePolicyDropout(
        val witness: CapturePolicyDropout,
        val duration: CaptureObservationDuration,
    )
    @Volatile private var capturePolicyOwner: CapturePolicyOwner? = null

    private fun capturePolicyOwnerIsCurrent(owner: CaptureInputOperationOwner): Boolean =
        !serviceDestroying && state == STATE_LISTENING && durableCaptureIntentAuthorityValid &&
            durableListeningIntentEnabled && !persistenceFailureBlocked &&
            captureInputOwnerMatches(owner) && captureContinuityGeneration.get() == owner.continuityGeneration

    private fun registerCapturePolicyObservation(record: CaptureAudioInput) {
        val owner = CaptureInputOperationOwner(record, captureContinuityGeneration.get(), audioRecordReleaseGeneration.get())
        val subscription = try {
            record.observeClientSilencing(
                onState = { silenced, observedAt ->
                    synchronized(listeningIntentLock) {
                        currentCapturePolicyOwner(owner) ?: return@synchronized
                        val generation = continuingCaptureGeneration(owner) ?: return@synchronized
                        if (silenced == true) {
                            RecordingIncidentStore.recordCaptureInputObservation(this, observedAt,
                                CaptureInputObservationReason.POLICY_SILENCED)
                        } else if (silenced == false && BootResumeNotification.needsCaptureProof) {
                            audioHandler.post {
                                if (continuingCaptureGeneration(owner) == generation && bootNoticeInputEpoch == owner.releaseGeneration) {
                                    bootNoticeConfirmation?.requestPolicyRecheck()
                                }
                            }
                        }
                    }
                },
                onFailure = { error ->
                    synchronized(listeningIntentLock) {
                        val policy = currentCapturePolicyOwner(owner) ?: return@synchronized
                        drainCapturePolicyDropouts(policy)
                        reportCapturePolicyObservationFailure(error)
                    }
                },
                onCallbackStateChanged = {
                    if (capturePolicyOwner?.owner === owner) requestCapturePolicyNotificationRefresh()
                },
                onDropoutsAvailable = {
                    synchronized(listeningIntentLock) {
                        val policy = capturePolicyOwner?.takeIf { it.owner === owner } ?: return@synchronized
                        if (policy.activated && capturePolicyOwnerIsCurrent(owner)) {
                            drainCapturePolicyDropouts(policy)
                        } else {
                            while (policy.subscription.pollDropout() != null) Unit
                        }
                    }
                },
            )
        } catch (error: Exception) {
            synchronized(listeningIntentLock) {
                if (continuingCaptureGeneration(owner) != null) reportCapturePolicyObservationFailure(error)
            }
            null
        }
        if (subscription != null) {
            val installed = synchronized(listeningIntentLock) {
                if (!captureInputOwnerMatches(owner) || serviceDestroying) false else {
                    capturePolicySubscriptions[record] = subscription
                    capturePolicyOwner = CapturePolicyOwner(owner, subscription)
                    true
                }
            }
            if (!installed) try { subscription.close() } catch (error: Exception) {
                reportCapturePolicyObservationFailure(error)
            }
        }
    }

    private fun activateCapturePolicyObservation(record: CaptureAudioInput) {
        synchronized(listeningIntentLock) {
            val policy = capturePolicyOwner ?: return
            if (policy.owner.input !== record || !capturePolicyOwnerIsCurrent(policy.owner)) return
            policy.activated = true
            try { policy.subscription.activate() }
            catch (error: Exception) { reportCapturePolicyObservationFailure(error) }
        }
    }

    // Admission and Stop take the intent lock before polling the witness. The witness signals
    // after releasing its own lock so neither path waits for a callback holding that lock.
    private fun currentCapturePolicyOwner(owner: CaptureInputOperationOwner): CapturePolicyOwner? =
        capturePolicyOwner?.takeIf { it.owner === owner && it.activated && capturePolicyOwnerIsCurrent(owner) }

    private fun drainCapturePolicyDropouts(policy: CapturePolicyOwner) {
        while (true) {
            val next = policy.subscription.pollDropout()
            policy.dropout?.let { open ->
                open.witness.endedAtElapsedMillis?.let { end ->
                    open.duration.finish(end)
                    policy.dropout = null
                }
            }
            if (next == null) return
            val duration = CaptureObservationDuration(next.elapsedMillis)
            next.endedAtElapsedMillis?.let(duration::finish)
            if (RecordingIncidentStore.recordCaptureInputObservation(this, next.wallMillis,
                    CaptureInputObservationReason.POLICY_SILENCED, duration) && duration.isOngoing
            ) {
                policy.dropout = OwnedCapturePolicyDropout(next, duration)
            }
        }
    }

    private fun finishCapturePolicyAtKnownStop() {
        val policy = capturePolicyOwner ?: return
        if (!policy.activated || !capturePolicyOwnerIsCurrent(policy.owner)) return
        policy.subscription.sealDropouts(android.os.SystemClock::elapsedRealtime)
        drainCapturePolicyDropouts(policy)
    }

    private fun reportCapturePolicyObservationFailure(error: Exception) {
        Log.w(TAG, "Unable to observe Android microphone policy", error)
        runCatching { AppFeedbackCenter.post(actionableErrorMessage(this,
            "Unable to observe Android microphone policy", error), FeedbackTone.ERROR) }
    }

    private fun releaseDetachedAudioRecord(record: CaptureAudioInput) {
        val policy = synchronized(listeningIntentLock) { capturePolicySubscriptions.remove(record) }
        try { policy?.close() } catch (error: Exception) { reportCapturePolicyObservationFailure(error) }

        runCatching { record.stop() }
        runCatching { record.release() }
            .onFailure(::reportAudioRecordReleaseFailure)
    }

    private fun reportAudioRecordReleaseFailure(error: Throwable) {
        reportAudioInputReleaseFailure(
            this,
            "AudioRecord terminal release",
            error,
        )
    }

    fun quickSave(bufferSlot: BufferSlot = durableCaptureBufferSlot ?: activeBufferSlot,
                  seconds: Int = getConfiguredQuickSaveSeconds(this)) {
        if (!validQuickSaveSeconds(seconds)) {
            rejectQuickSaveRequest(getString(R.string.tile_duration_invalid))
            return
        }
        // Snapshot the tile/notification duration before queuing any audio work.
        queueBufferedExport(bufferSlot, QuickSaveFileReceiver(applicationContext, seconds), "", "prepare quick save") { end ->
            quickSaveRange(end, seconds)
        }
    }

    private fun rejectQuickSaveRequest(message: String) {
        val receiver = NotifyFileReceiver(applicationContext)
        // An existing foreground lifetime already satisfies this action's start deadline.
        if (foregroundServiceTypes != 0) {
            notifyReceiverFailure(receiver, message)
            return
        }
        val token = beginExport(receiver)
        if (token == null) {
            // Cold-start recovery can own the export slot before the notification action arrives.
            // Honor the foreground start without replacing that owner or an existing notification.
            if (!serviceDestroying && !foregroundServiceTimedOut && foregroundServiceTypes == 0) {
                try {
                    promoteForeground(foregroundServiceTypesForWork(listening = false, exporting = true), exporting = true)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Unable to foreground rejected Quick Save", error)
                    // The rejected action owns no work. Existing exports and recovery still
                    // protect and settle their own lifetimes.
                    refreshForegroundAfterExport()
                }
            }
            notifyReceiverFailure(receiver, message)
            return
        }
        // A stale notification PendingIntent can start a stopped foreground Service. Meet its
        // foreground deadline even when the action has since been disabled, then retire this work.
        if (ensureExportForegroundLifetime(token, receiver)) {
            clearExportState(token)
            finishExportFailure(token, receiver, message)
        }
    }

    private fun recompressRecording(id: String, identity: String, level: Int) {
        val receiver = NotifyFileReceiver(applicationContext)
        val token = beginExport(receiver)
        if (token == null) {
            notifyReceiverFailure(receiver, getString(R.string.export_in_progress))
            return
        }
        if (!ensureExportForegroundLifetime(token, receiver)) return
        val operation = if (id.isNotBlank() && identity.isNotBlank() && validFlacCompression(level)) {
            recordingMutations.tryBegin(id)
        } else null
        if (operation == null) {
            clearExportState(token)
            finishExportFailure(token, receiver, getString(R.string.recording_unavailable))
            return
        }
        val released = AtomicBoolean(false)
        fun releaseOperation() {
            if (released.compareAndSet(false, true)) recordingMutations.finish(operation)
        }
        val task = object : FutureTask<Unit>(Callable {
            token.started.set(true)
            try {
                ensureExportNotCancelled(token)
                val source = runBlocking { RecordingDatabase.getInstance(this@ReverbService).recordingDao().findById(id) }
                    ?: throw IOException("Original recording is no longer in the Library")
                if (source.fileIdentity != identity) throw IOException("Original recording changed before recompression")
                val created = writeConvertedRecordingCopy(
                    this@ReverbService, source, ExportFormat.FLAC, level,
                    checkCancelled = { ensureExportNotCancelled(token) },
                    beforePublish = {
                        if (!claimExportPublication(token)) throw InterruptedIOException("Recompression cancelled")
                    },
                )
                check(markExportCommitted(token)) { "Recompression lost its publication owner" }
                val registered = try {
                    runBlocking { RecordingRepository.registerFromAcceptedOperation(this@ReverbService, created) }
                } catch (error: Exception) {
                    if (!catalogRegistrationFailureAllowsVerifiedSaveSuccess(error)) throw error
                    reportUnexpectedRecordingOperationFailure(this@ReverbService, "Export recording catalog", error)
                    Log.w(TAG, "FLAC copy saved; catalog refresh is pending", error)
                    created
                }
                deliverExportTerminal(token, receiver) { fileReady(registered) }
            } catch (error: Exception) {
                finishExportFailure(token, receiver, userFacingError(getString(R.string.save_failed), error), error)
            } finally {
                releaseOperation()
                RecompressionEvents.changed()
                clearExportState(token)
                Thread.interrupted()
            }
            Unit
        }) {
            override fun done() {
                if (!token.started.get()) releaseOperation()
            }
        }
        queueExportTask(task, token, receiver)
    }

    fun dumpRecording(
        memorySeconds: Float,
        receiver: AudioFileReceiver,
        newFileName: String,
        bufferSlot: BufferSlot = BufferSlot.LOOPING,
    ) = queueBufferedExport(
        bufferSlot = bufferSlot,
        receiver = receiver,
        newFileName = newFileName,
        failureOperation = "prepare export",
    ) { totalDuration ->
        val end = totalDuration
        maxOf(0.0, end - memorySeconds.toDouble().coerceAtLeast(0.0)) to end
    }

    fun dumpRecordingRange(
        startOffsetSeconds: Float,
        endOffsetSeconds: Float,
        receiver: AudioFileReceiver,
        newFileName: String,
        bufferSlot: BufferSlot = BufferSlot.LOOPING,
    ) = queueBufferedExport(
        bufferSlot = bufferSlot,
        receiver = receiver,
        newFileName = newFileName,
        failureOperation = "prepare range export",
    ) { totalDuration ->
        val start = startOffsetSeconds.toDouble().coerceIn(0.0, totalDuration)
        start to endOffsetSeconds.toDouble().coerceIn(start, totalDuration)
    }

    private fun queueBufferedExport(
        bufferSlot: BufferSlot,
        receiver: AudioFileReceiver,
        newFileName: String,
        failureOperation: String,
        selectRange: (totalDuration: Double) -> Pair<Double, Double>,
    ) {
        val owner = beginDurableSave(receiver) ?: run {
            notifyReceiverFailure(
                receiver,
                getString(if (serviceDestroying) R.string.save_failed else R.string.export_in_progress),
            )
            return
        }
        val lifetimeFailure = protectDurableSaveLifetime(owner.generation).failure
        if (lifetimeFailure != null) {
            failDurableSaveOwner(owner, lifetimeFailure)
            return
        }

        val work = createBufferedExportWork(
            started = owner.started,
            beforeAcquire = { ensureDurableSaveActive(owner) },
            acquire = {
                // Readiness is an expected admission outcome, not a persistent-store incident.
                if (!captureStoresReady) throw IOException("Audio history is not ready")
                prepareBufferedSave(failureOperation) {
                    flushAudioRecord()
                    ensureDurableSaveActive(owner)
                    val store = chunkStore(bufferSlot)
                    store.acquireRangeFromCurrentDuration { duration ->
                        val (start, end) = selectRange(duration)
                        acquireExportRange(store, start, end)
                    }?.let { lease ->
                        PreparedBufferedExport(lease, getConfigurationSnapshot())
                    }
                }
            },
            releaseUnclaimed = { prepared ->
                releaseTimelineSnapshotOffMain(prepared) { error ->
                    reportSaveCleanupFailure("release unclaimed export range", error)
                }
            },
            onReleaseFailure = { error -> reportSaveCleanupFailure("release export range", error) },
            onEmpty = {
                finishDurableSaveFailure(owner, getString(R.string.nothing_to_export), null)
            },
            onFailure = { error ->
                failDurableSaveOwner(owner, error)
            },
            export = { prepared, closeLeaseOnce ->
                admitDurableRange(owner, prepared.lease, prepared.configuration, newFileName, closeLeaseOnce)
            },
        )
        queueDurableSaveAdmission(owner, work.task) {
            work.queuePreparation { preparation ->
                // A full capture mailbox rejects this bounded Save admission; main must not
                // enter capture's emergency failure path or its durable intent lock.
                postCaptureWork(failCaptureOnFull = false, rejectIfDeferredPause = true,
                    onDeclined = { throw capturePreparationAdmissionFailure(it) }, onRejected = {
                    work.rejectQueuedPreparation(RejectedExecutionException("Capture export fence was rejected"))
                }) { preparation.run() }
            }
        }
    }

    private fun prepareBufferedSave(operation: String, acquire: () -> PreparedBufferedExport?): PreparedBufferedExport? =
        try { acquire() } catch (error: Exception) {
            // The terminal Save owner records this same exception after the worker receives it.
            if (!serviceDestroying && !foregroundServiceTimedOut) reportSaveFailureFeedback(operation, error)
            throw error
        }

    private class PreparedBufferedExport(
        val lease: PersistentAudioChunkStore.RangeLease,
        val configuration: RecorderConfigurationSnapshot,
    ) : java.io.Closeable {
        override fun close() = lease.close()
    }

    private fun beginDurableSave(receiver: AudioFileReceiver): DurableSaveOwner? = synchronized(exportStateLock) {
        allowDurableForegroundRetryLocked()
        if (exportAdmissionClosed || serviceDestroying || foregroundServiceTimedOut || activeExportToken != null ||
            durableSaveOwners.size >= DurableSaveJournal.MAX_JOBS ||
            durableSaveOwners.values.count { it.jobId == null } >= MAX_PENDING_DURABLE_SAVE_ADMISSIONS) {
            return@synchronized null
        }
        DurableSaveOwner(nextExportTokenId.getAndIncrement(), receiver, durableWorkGeneration.get()).also {
            durableSaveOwners[it.id] = it
            exportUiGeneration.incrementAndGet()
        }
    }

    private fun allowDurableForegroundRetryLocked() {
        if (foregroundServiceTimedOut && appUiForeground && !serviceDestroying && !exportAdmissionClosed &&
            durableSaveOwners.isEmpty() && activeExportToken == null && !durableRecoveryQueued) {
            foregroundServiceTimedOut = false
        }
    }

    private fun protectDurableSaveLifetime(generation: Long): DurableSaveLifetimeAttempt {
        check(Looper.myLooper() == Looper.getMainLooper())
        val rejection = synchronized(exportStateLock) {
            when {
                exportAdmissionClosed || serviceDestroying -> DurableSaveLifetimeRejection.SERVICE_STOPPING
                foregroundServiceTimedOut -> DurableSaveLifetimeRejection.FOREGROUND_TIMED_OUT
                generation != durableWorkGeneration.get() -> DurableSaveLifetimeRejection.SUPERSEDED_GENERATION
                else -> null
            }
        }
        // Teardown, timeout, and foreground promotion share main-thread ordering. Clear can
        // hold the recorder intent lock across its disk transaction while this handoff runs.
        return attemptDurableSaveLifetimeProtection(rejection,
            start = {
                startForegroundService(Intent(this, javaClass).setAction(ACTION_EXPORT_KEEPALIVE))
            },
            promote = {
                // Refresh Saving even when microphone ownership supplies the foreground lifetime.
                promoteForeground(
                    foregroundServiceTypes.takeIf { it != 0 }
                        ?: foregroundServiceTypesForWork(listening = false, exporting = true),
                    exporting = true,
                )
            },
        ).also { attempt ->
            val error = attempt.failure
            if (error != null && error !is DurableSaveLifetimeRejectedException)
                Log.w(TAG, "Unable to protect durable save work", error)
        }
    }

    private fun ensureDurableSaveActive(owner: DurableSaveOwner) {
        synchronized(exportStateLock) {
            val rejection = when {
                exportAdmissionClosed || serviceDestroying -> DurableSaveLifetimeRejection.SERVICE_STOPPING
                foregroundServiceTimedOut -> DurableSaveLifetimeRejection.FOREGROUND_TIMED_OUT
                owner.generation != durableWorkGeneration.get() || durableSaveOwners[owner.id] !== owner ->
                    DurableSaveLifetimeRejection.SUPERSEDED_GENERATION
                else -> null
            }
            if (rejection != null) throw DurableSaveLifetimeRejectedException(rejection)
        }
    }

    private fun finishDurableSaveOwner(owner: DurableSaveOwner) {
        val removed = synchronized(exportStateLock) {
            if (durableSaveOwners[owner.id] !== owner) false else {
                durableSaveOwners.remove(owner.id)
                exportUiGeneration.incrementAndGet()
                true
            }
        }
        if (removed) refreshForegroundAfterExport()
    }

    private fun failDurableSaveOwner(owner: DurableSaveOwner, error: Exception) {
        finishDurableSaveFailure(owner, userFacingError(getString(R.string.save_failed), error), error)
    }

    private fun finishDurableSaveFailure(owner: DurableSaveOwner, message: String, error: Exception?) {
        val publication = owner.failurePublication ?: owner.initialPublication?.let { initial ->
            DurableSaveJobs.failIfCurrent(initial, message)
        }
        val beforeAdmission = owner.jobId == null
        finishDurableSaveOwner(owner)
        if (owner.terminalDelivered.compareAndSet(false, true)) {
            error?.let { reportUnexpectedRecordingOperationFailure(this, "Save recording", it) }
            mainHandler.post {
                // A newer recovery/progress/completion supersedes this attempt's failure.
                // The claim is the delivery ordering point; receiver code runs outside the lock.
                if (beforeAdmission || (!serviceDestroying && !foregroundServiceTimedOut &&
                        owner.generation == durableWorkGeneration.get() && publication != null &&
                        DurableSaveJobs.claimFailureDelivery(publication))) {
                    owner.receiver.fileFailed(message, error)
                } else {
                    // Even if a lease-close error preceded the original queued callback,
                    // accepted work must release the UI's admission ownership. This is
                    // idempotent for SaveResultReceiver and does not announce stale failure.
                    owner.jobId?.let(owner.receiver::saveQueued)
                }
            }
        }
    }

    private fun queueDurableSaveAdmission(
        owner: DurableSaveOwner,
        task: FutureTask<Unit>,
        afterSubmission: () -> Unit = {},
    ) {
        var failure: Exception? = null
        synchronized(exportStateLock) {
            try {
                ensureDurableSaveActive(owner)
                durableSaveAdmissionExecutor.execute(task)
                afterSubmission()
            } catch (error: DurableSaveLifetimeRejectedException) {
                failure = error
            } catch (error: RejectedExecutionException) {
                failure = error
            }
        }
        failure?.let { error ->
            try { task.cancel(false) } finally { failDurableSaveOwner(owner, error) }
        }
    }

    private fun admitDurableRange(
        owner: DurableSaveOwner,
        lease: PersistentAudioChunkStore.RangeLease,
        configuration: RecorderConfigurationSnapshot,
        requestedName: String,
        closeLeaseOnce: () -> Unit,
    ) {
        ensureDurableSaveActive(owner)
        val request = DurableSaveRequest(requestedName, getConfiguredOutputDirectoryId(applicationContext),
            configuration.format, configuration.codec, configuration.sampleRate, configuration.channelMode.channelCount,
            configuration.sampleFormat, configuration.flacCompression)
        val handle = try {
            durableSaveCoordinator.admit(lease, request)
        } catch (error: PersistentAudioChunkStore.SaveSealFailure) {
            error.dispatchCaptureFailure(
                loopingStore = if (::loopingAudioChunkStore.isInitialized) loopingAudioChunkStore else null,
                oneShotStore = if (::oneShotAudioChunkStore.isInitialized) oneShotAudioChunkStore else null,
                pauseCapture = { pauseListeningAfterPersistenceFailure("seal source for Save", error) },
                // The terminal save owner records this exception once after capture handling.
                recordIncident = {},
            )
            throw error
        }
        synchronized(exportStateLock) {
            owner.jobId = handle.id
            owner.initialPublication = handle.publication
            exportUiGeneration.incrementAndGet()
        }
        closeLeaseOnce()
        // Main observes the new generation before queued delivery, so older busy snapshots resample.
        mainHandler.post { owner.receiver.saveQueued(handle.id) }
        queueDurableMaterialization(owner)
    }

    private fun queueDurableMaterialization(owner: DurableSaveOwner) {
        val jobId = owner.jobId ?: throw IllegalStateException("Save job was not durably admitted")
        try {
            synchronized(exportStateLock) {
                ensureDurableSaveActive(owner)
                exportWorkExecutor.execute {
                    try {
                        durableSaveCoordinator.materialize(jobId,
                            onFailurePublished = { owner.failurePublication = it },
                            onReady = { recording ->
                                if (owner.terminalDelivered.compareAndSet(false, true)) {
                                    mainHandler.post { owner.receiver.fileReady(recording) }
                                }
                            },
                        ) { ensureDurableSaveActive(owner) }
                    } catch (error: Exception) {
                        failDurableSaveOwner(owner, error)
                    } finally {
                        finishDurableSaveOwner(owner)
                        Thread.interrupted()
                    }
                }
            }
        } catch (error: DurableSaveLifetimeRejectedException) {
            failDurableSaveOwner(owner, error)
        } catch (error: RejectedExecutionException) {
            failDurableSaveOwner(owner, error)
        }
    }

    private fun scheduleDurableSaveRecovery(allowForegroundRetry: Boolean = false) {
        val accepted = synchronized(exportStateLock) {
            if (allowForegroundRetry) allowDurableForegroundRetryLocked()
            if (exportAdmissionClosed || serviceDestroying || foregroundServiceTimedOut || durableRecoveryQueued) false
            else { durableRecoveryQueued = true; true }
        }
        if (!accepted) return
        val generation = durableWorkGeneration.get()
        fun finishRecovery() {
            synchronized(exportStateLock) { durableRecoveryQueued = false }
            refreshForegroundAfterExport()
        }
        try {
            durableSaveAdmissionExecutor.execute {
                try {
                    // Admission and recovery share this executor, so no new job ID from
                    // this Service can appear between the snapshot and the journal scan.
                    val ownedJobIds = synchronized(exportStateLock) {
                        durableSaveOwners.values.mapNotNull { it.jobId }.toSet()
                    }
                    val scan = durableSaveCoordinator.scanForRecovery(ownedJobIds)
                    mainHandler.post {
                        try {
                            if (serviceDestroying || foregroundServiceTimedOut || generation != durableWorkGeneration.get()) {
                                DurableSaveJobs.recoveryHandoffDropped(scan)
                                return@post
                            }
                            val owners = synchronized(exportStateLock) {
                                val currentIds = durableSaveOwners.values.mapNotNull { it.jobId }.toSet()
                                DurableSaveJobs.adoptRecovery(scan, currentIds).map { handle ->
                                    DurableSaveOwner(nextExportTokenId.getAndIncrement(), NotifyFileReceiver(applicationContext), generation, handle.id, handle.publication)
                                        .also { durableSaveOwners[it.id] = it }
                                }
                            }
                            if (owners.isEmpty()) return@post
                            val lifetimeFailure = protectDurableSaveLifetime(generation).failure
                            if (lifetimeFailure != null) {
                                owners.forEach { failDurableSaveOwner(it, lifetimeFailure) }
                            } else owners.forEach(::queueDurableMaterialization)
                        } finally {
                            finishRecovery()
                        }
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Unable to recover durable saves", error)
                    mainHandler.post { finishRecovery() }
                }
            }
        } catch (error: RejectedExecutionException) {
            finishRecovery()
            Log.w(TAG, "Save recovery admission closed", error)
        }
    }

    fun acquireTimelineSnapshot(
        bufferSlot: BufferSlot = BufferSlot.LOOPING,
        callback: (TimelineSnapshot?) -> Unit,
    ) {
        if (serviceDestroying) {
            postTimelineSnapshot(callback, null)
            return
        }
        if (!postCaptureWork(failCaptureOnFull = false, rejectIfDeferredPause = true,
                onRejected = { postTimelineSnapshot(callback, null) }) post@ {
            if (serviceDestroying) {
                postTimelineSnapshot(callback, null)
                return@post
            }
            val snapshot = try {
                flushAudioRecord()
                val duration = availableBufferedDurationSeconds(bufferSlot)
                if (duration > 0.0) {
                    chunkStore(bufferSlot).acquireRange(0.0, duration)?.let { lease ->
                        TimelineSnapshot(
                            lease = lease,
                            onChildReleaseFailure = { error ->
                                reportPersistentStoreFailure("release timeline range", error)
                                RecordingIncidentStore.recordUnexpectedErrorInBackground(
                                    this,
                                    "Timeline child range terminal close",
                                    error,
                                )
                            },
                        )
                    }
                } else {
                    null
                }
            } catch (error: Exception) {
                reportPersistentStoreFailure("acquire timeline snapshot", error)
                null
            }
            postTimelineSnapshot(callback, snapshot)
        }) {
            postTimelineSnapshot(callback, null)
        }
    }

    private fun postTimelineSnapshot(
        callback: (TimelineSnapshot?) -> Unit,
        snapshot: TimelineSnapshot?,
    ) {
        val onReleaseFailure: (Exception) -> Unit = { error ->
            reportPersistentStoreFailure("release timeline snapshot", error)
            RecordingIncidentStore.recordUnexpectedErrorInBackground(
                this,
                "Timeline snapshot terminal close",
                error,
            )
        }
        val posted = mainHandler.post {
            deliverTimelineSnapshotAtServiceBoundary(
                serviceDestroying = serviceDestroying,
                snapshot = snapshot,
                callback = callback,
                onReleaseFailure = onReleaseFailure,
                releaseSnapshot = { owned, primary ->
                    releaseTimelineSnapshotOffMain(owned) { error ->
                        if (primary != null && error !== primary) primary.addSuppressed(error)
                        onReleaseFailure(error)
                    }
                },
            )
        }
        if (!posted) {
            runCleanupReportingException(
                cleanup = { snapshot?.let { releaseTimelineSnapshotOffMain(it, onReleaseFailure) } },
                onFailure = onReleaseFailure,
            )
        }
    }

    fun dumpRecordingRange(
        snapshot: TimelineSnapshot,
        startOffsetSeconds: Float,
        endOffsetSeconds: Float,
        receiver: AudioFileReceiver,
        newFileName: String,
    ) {
        val exportConfig = getConfigurationSnapshot()
        val onReleaseFailure: (Exception) -> Unit = { error ->
            reportSaveCleanupFailure("release export-range snapshot", error)
        }
        fun releaseRejectedSnapshot(owned: TimelineSnapshot) {
            releaseTimelineSnapshotOffMain(owned, onReleaseFailure)
        }
        val owner = beginDurableSave(receiver)
        if (owner == null) {
            runCleanupReportingException({ releaseRejectedSnapshot(snapshot) }, onReleaseFailure)
            notifyReceiverFailure(
                receiver,
                getString(if (serviceDestroying) R.string.save_failed else R.string.export_in_progress),
            )
            return
        }
        val lifetimeFailure = protectDurableSaveLifetime(owner.generation).failure
        if (lifetimeFailure != null) {
            runCleanupReportingException({ releaseRejectedSnapshot(snapshot) }, onReleaseFailure)
            failDurableSaveOwner(owner, lifetimeFailure)
            return
        }

        // Submit the actual export once before returning to the UI. Its callable owns parent
        // preparation as well as output work, so executor.shutdown() can drain accepted saves.
        val exportTask = createTimelineSnapshotExportTask(
            snapshot = snapshot,
            started = owner.started,
            releaseUnstarted = ::releaseRejectedSnapshot,
            onParentReleaseFailure = onReleaseFailure,
            onChildReleaseFailure = { error ->
                reportSaveCleanupFailure("release export range", error)
            },
            beforeAcquire = { ensureDurableSaveActive(owner) },
            acquire = { owned ->
                val totalDuration = owned.durationSeconds
                val boundedStart = rangeSnapshotStartSeconds(totalDuration, startOffsetSeconds, endOffsetSeconds)
                val boundedEnd = rangeSnapshotEndSeconds(totalDuration, startOffsetSeconds, endOffsetSeconds)
                val maxDuration = exportDurationLimitExactSeconds(
                    format = exportConfig.format,
                    codec = exportConfig.codec,
                    sampleRate = exportConfig.sampleRate,
                    channelCount = exportConfig.channelMode.channelCount,
                    sampleFormat = exportConfig.sampleFormat,
                )
                val clampedStart = maxOf(boundedStart, boundedEnd - maxDuration)
                owned.acquireRange(clampedStart, boundedEnd)
            },
            onEmpty = {
                finishDurableSaveFailure(owner, getString(R.string.nothing_to_export), null)
            },
            onFailure = { error ->
                failDurableSaveOwner(owner, error)
            },
            export = { lease, closeLeaseOnce ->
                admitDurableRange(owner, lease, exportConfig, newFileName, closeLeaseOnce)
            },
        )
        queueDurableSaveAdmission(owner, exportTask)
    }

    private fun acquireExportRange(
        store: PersistentAudioChunkStore,
        requestedStartSeconds: Double,
        requestedEndSeconds: Double,
    ): PersistentAudioChunkStore.RangeLease? {
        val maxDuration = exportDurationLimitExactSeconds(
            format = outputFormat,
            codec = outputCodec,
            sampleRate = sampleRate,
            channelCount = channelMode.channelCount,
            sampleFormat = pcmSampleFormat,
        )
        val end = requestedEndSeconds.coerceAtLeast(requestedStartSeconds)
        val start = maxOf(requestedStartSeconds, end - maxDuration)
        return store.acquireRange(start, end)
    }

    private fun ensureExportForegroundLifetime(
        token: ExportCancellationToken,
        receiver: AudioFileReceiver,
    ): Boolean {
        if (serviceDestroying || !isExportPending(token)) {
            clearExportState(token)
            finishExportFailure(token, receiver, getString(R.string.save_failed))
            return false
        }
        foregroundServiceTimedOut = false
        return try {
            if (foregroundServiceTypes == 0) {
                requireServiceStarted {
                    startForegroundService(
                        Intent(this, javaClass).setAction(ACTION_EXPORT_KEEPALIVE),
                    )
                }
            }
            if (exportShouldRefreshDataSyncNotification(foregroundServiceTypes)) {
                promoteForeground(
                    foregroundServiceTypesForWork(listening = false, exporting = true),
                    exporting = true,
                )
            }
            true
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to protect export with a foreground service", error)
            clearExportState(token)
            val message = userFacingError(getString(R.string.save_failed), error)
            finishExportFailure(token, receiver, message, error)
            false
        }
    }

    private fun hasActiveExport(): Boolean = synchronized(exportStateLock) {
        activeExportToken != null || durableSaveOwners.isNotEmpty() || durableRecoveryQueued
    }

    private fun hasUiBlockingExport(): Boolean = synchronized(exportStateLock) {
        activeExportToken != null || durableSaveOwners.values.any { it.jobId == null }
    }

    private fun requestServiceStopWhenExportIdle() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { requestServiceStopWhenExportIdle() }
            return
        }
        if (serviceDestroying || captureCommands.isActive() || knownStopDrainOwner != null) return
        // Durable mutations publish this volatile cache only at their accepted boundary.
        // Idle observation must not acquire the filesystem-held intent monitor on main.
        // A cold recompression can finish before audio initialization posts capture restoration.
        // Its terminal cleanup must not release the started lifetime owned by that pending restore.
        if (serviceHasPendingCaptureInitializationLifetime(
                captureInitializationPending, durableListeningIntentEnabled, foregroundStartBlocked,
                foregroundServiceTimedOut, persistenceFailureBlocked,
            )
        ) return
        if (serviceHasHealthyListeningLifetime(
                recorderState = state,
                listeningIntentEnabled = durableListeningIntentEnabled,
                foregroundStartBlocked = foregroundStartBlocked,
                foregroundServiceTimedOut = foregroundServiceTimedOut,
                persistenceFailureBlocked = persistenceFailureBlocked,
            )
        ) {
            return
        }
        if (hasActiveExport()) {
            ensureExportOnlyForegroundIfNeeded()
            return
        }
        if (hasActiveBufferClear()) {
            ensureBufferClearOnlyForegroundIfNeeded()
            return
        }
        settleIdleServiceLifetime(
            retention = retentionMaintenanceState,
            protectRetention = ::ensureRetentionMaintenanceOnlyForegroundIfNeeded,
            settingsActive = settingsRuntimeLifetime::isActive,
            stopForeground = ::stopForegroundTracked,
            stopService = { stopSelf() },
        )
    }

    private fun ensureExportOnlyForegroundIfNeeded() {
        if (serviceDestroying || !hasActiveExport()) return
        if ((foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0) return
        try {
            promoteForeground(
                foregroundServiceTypesForWork(listening = false, exporting = true),
                exporting = true,
            )
        } catch (error: RuntimeException) {
            // Keep the existing foreground state if Android refuses a type transition.
            // The export remains protected rather than being destroyed with the service.
            Log.e(TAG, "Unable to switch foreground service to export mode", error)
            reportError(userFacingError(getString(R.string.save_failed), error))
        }
    }

    private fun ensureBufferClearOnlyForegroundIfNeeded() {
        if (serviceDestroying || !hasActiveBufferClear()) return
        if (
            state == STATE_LISTENING &&
            durableListeningIntentEnabled &&
            foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
        ) {
            return
        }
        val hasDataSyncLifetime = (foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0
        if (foregroundPublication.hasPublishedBufferClear(foregroundServiceTypes)) return
        try {
            promoteForeground(
                foregroundServiceTypesForWork(
                    listening = false,
                    exporting = false,
                    clearing = true,
                ),
                exporting = false,
                clearing = true,
            )
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to switch foreground service to buffer-clear mode", error)
            if (hasDataSyncLifetime) return
            reportError(userFacingError(getString(R.string.clear_buffer_failed), error))
            if (requestBufferClearCancellation(reportFailure = true) && !appUiForeground) {
                AppFeedbackCenter.post(actionableErrorMessage(this@ReverbService, getString(R.string.clear_buffer_failed), error), FeedbackTone.ERROR)
            }
        }
    }

    private fun ensureRetentionMaintenanceOnlyForegroundIfNeeded(): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (
            !retentionMaintenanceMayRun(
                serviceDestroying = serviceDestroying,
                foregroundServiceTimedOut = foregroundServiceTimedOut,
            ) ||
            !retentionMaintenanceState.isActive()
        ) {
            return false
        }

        val higherPriorityDataSyncOwner = hasActiveExport() || hasActiveBufferClear()
        val healthyListeningLifetime = serviceHasHealthyListeningLifetime(
            recorderState = state,
            listeningIntentEnabled = durableListeningIntentEnabled,
            foregroundStartBlocked = foregroundStartBlocked,
            foregroundServiceTimedOut = foregroundServiceTimedOut,
            persistenceFailureBlocked = persistenceFailureBlocked,
        )
        if (retentionMaintenanceHasProtectedLifetime(
                healthyListeningLifetime = healthyListeningLifetime,
                higherPriorityWorkActive = higherPriorityDataSyncOwner,
                foregroundServiceTypes = foregroundServiceTypes,
            )
        ) {
            return true
        }

        return try {
            foregroundPublication.publishRetentionIfNeeded(
                retentionOnly = !healthyListeningLifetime && !higherPriorityDataSyncOwner,
                foregroundServiceTypes = foregroundServiceTypes,
                content = foregroundNotificationContent(
                    exporting = false, clearing = false, retaining = !healthyListeningLifetime,
                ),
            ) {
                if ((foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) == 0) {
                    requireServiceStarted {
                        startForegroundService(
                            Intent(this, javaClass).setAction(ACTION_RETENTION_MAINTENANCE_KEEPALIVE),
                        )
                    }
                }
                // Owner changes still replace stale Saving/Clearing text; unchanged retention
                // passes reuse only a confirmed exact notification/type publication.
                promoteForeground(
                    foregroundServiceTypesForWork(
                        listening = healthyListeningLifetime,
                        exporting = false,
                        retaining = true,
                    ),
                    exporting = false,
                    retaining = !healthyListeningLifetime,
                )
            }
            true
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to protect retention maintenance with a foreground service", error)
            AppFeedbackCenter.post(
                actionableErrorMessage(this@ReverbService, getString(R.string.retention_update_failed), error),
                FeedbackTone.ERROR,
            )
            false
        }
    }

    private fun refreshForegroundAfterExport() {
        mainHandler.post {
            if (serviceDestroying || hasActiveExport()) return@post
            if (foregroundServiceTimedOut) {
                stopForegroundTracked()
                return@post
            }
            if (state == STATE_LISTENING && durableListeningIntentEnabled && !foregroundStartBlocked) {
                try {
                    promoteForeground(
                        foregroundServiceTypesForWork(listening = true, exporting = false),
                        exporting = false,
                    )
                } catch (error: RuntimeException) {
                    Log.e(TAG, "Unable to restore microphone foreground state after export", error)
                }
                return@post
            }
            // Re-converge through the shared arbiter so overlapping Clear, Settings,
            // or retention work keeps its own started/foreground lifetime.
            requestServiceStopWhenExportIdle()
        }
    }

    private fun refreshForegroundAfterBufferClear() {
        mainHandler.post {
            if (serviceDestroying || hasActiveBufferClear()) return@post
            if (state == STATE_LISTENING && durableListeningIntentEnabled && !foregroundStartBlocked) {
                val exporting = hasActiveExport()
                try {
                    promoteForeground(
                        foregroundServiceTypesForWork(listening = true, exporting = exporting),
                        exporting = exporting,
                    )
                } catch (error: RuntimeException) {
                    Log.e(TAG, "Unable to restore microphone foreground state after buffer Clear", error)
                }
                return@post
            }
            // Re-converge through the shared arbiter so overlapping Export, Settings,
            // or retention work keeps its own started/foreground lifetime.
            requestServiceStopWhenExportIdle()
        }
    }

    fun cancelCurrentExport(): Boolean = requestExportCancellation(
        reportFailure = false,
        requireOpenAdmission = true,
    )

    fun currentExportCancellable(): Boolean = synchronized(exportStateLock) {
        val token = activeExportToken
        !exportAdmissionClosed && !serviceDestroying && token != null && !token.cancelled.get() &&
            exportCancellationAllowed(token.publicationStarted.get(), token.committed.get())
    }

    private fun requestExportCancellation(
        reportFailure: Boolean,
        requireOpenAdmission: Boolean = false,
    ): Boolean {
        var receiverToNotify: AudioFileReceiver? = null
        var tokenToNotify: ExportCancellationToken? = null
        var clearedImmediately = false
        val cancelled = synchronized(exportStateLock) {
            // Claim the current token at this call, using the same short boundary as teardown.
            // Publication still wins atomically; no delayed lookup can cancel a newer export.
            if (requireOpenAdmission && (exportAdmissionClosed || serviceDestroying)) return@synchronized false
            val token = activeExportToken ?: return@synchronized false
            if (token.cancelled.get() ||
                !exportCancellationAllowed(token.publicationStarted.get(), token.committed.get())
            ) {
                return@synchronized false
            }

            if (reportFailure) token.cancellationReportsFailure.set(true)
            token.cancelled.set(true)
            val future = activeExportFuture
            if (!token.started.get() && (future == null || future.cancel(true))) {
                receiverToNotify = activeExportReceiver
                tokenToNotify = token
                clearedImmediately = clearExportStateLocked(token)
            } else {
                future?.cancel(true)
            }
            true
        }
        if (clearedImmediately) refreshForegroundAfterExport()
        if (cancelled && receiverToNotify != null) {
            finishExportCancellation(tokenToNotify ?: return cancelled, receiverToNotify)
        }
        return cancelled
    }

    private fun queueExportTask(
        exportTask: FutureTask<Unit>,
        exportToken: ExportCancellationToken,
        receiver: AudioFileReceiver,
    ) {
        var rejection: RejectedExecutionException? = null
        val accepted = synchronized(exportStateLock) {
            if (activeExportToken !== exportToken || exportToken.cancelled.get()) {
                false
            } else if (exportAdmissionClosed) {
                rejection = RejectedExecutionException("Export admission is closed")
                false
            } else {
                activeExportFuture = exportTask
                // No I/O or waits here. Task submission shares teardown's admission boundary.
                try {
                    exportWorkExecutor.execute(exportTask)
                    true
                } catch (error: RejectedExecutionException) {
                    rejection = error
                    false
                }
            }
        }
        if (!accepted) {
            // done() may release an unstarted owner. Keep all cleanup outside admission.
            try {
                exportTask.cancel(true)
            } catch (cleanup: Exception) {
                val primary = rejection
                if (primary == null) throw cleanup
                if (primary !== cleanup) primary.addSuppressed(cleanup)
            }
            rejection?.let { error ->
                clearExportState(exportToken)
                Log.w(TAG, "Export rejected because the service is shutting down", error)
                finishExportFailure(exportToken, receiver, getString(R.string.save_failed), error)
            }
        }
    }

    private fun beginExport(receiver: AudioFileReceiver): ExportCancellationToken? =
        synchronized(exportStateLock) {
            // This is a provisional token; synchronous task submission below is the admission
            // boundary shared with teardown. Clear's durable intent monitor is never taken here.
            if (exportAdmissionClosed || !serviceCommandMayQueue(serviceDestroying) ||
                activeExportToken != null || durableSaveOwners.isNotEmpty() || durableRecoveryQueued) {
                null
            } else {
                ExportCancellationToken(nextExportTokenId.getAndIncrement()).also { token ->
                    activeExportToken = token
                    activeExportFuture = null
                    activeExportReceiver = receiver
                    exportUiGeneration.incrementAndGet()
                }
            }
        }

    private fun isExportPending(token: ExportCancellationToken): Boolean =
        synchronized(exportStateLock) {
            activeExportToken === token && !token.cancelled.get()
        }

    private fun claimExportPublication(token: ExportCancellationToken): Boolean =
        synchronized(exportStateLock) {
            activeExportToken === token &&
                !token.cancelled.get() &&
                !token.committed.get() &&
                token.publicationStarted.compareAndSet(false, true)
        }

    private fun markExportCommitted(token: ExportCancellationToken): Boolean =
        synchronized(exportStateLock) {
            activeExportToken === token &&
                token.publicationStarted.get() &&
                !token.cancelled.get() &&
                token.committed.compareAndSet(false, true)
        }

    private fun clearExportState(token: ExportCancellationToken) {
        val cleared = synchronized(exportStateLock) {
            clearExportStateLocked(token)
        }
        if (cleared) refreshForegroundAfterExport()
    }

    private fun clearExportStateLocked(token: ExportCancellationToken): Boolean {
        if (activeExportToken !== token) return false
        activeExportToken = null
        activeExportFuture = null
        activeExportReceiver = null
        exportUiGeneration.incrementAndGet()
        return true
    }

    private fun finishSettingsRuntimeLifetime() {
        if (!settingsRuntimeLifetime.finish()) return
        mainHandler.post {
            if (!serviceDestroying && state != STATE_LISTENING) {
                requestServiceStopWhenExportIdle()
            }
        }
    }

    fun applyUpdatedPreferences(): Boolean =
        applyUpdatedPreferences(retentionPublication = null)

    internal fun applyUpdatedPreferences(retentionPublication: RetentionRecoveryPublication?): Boolean =
        queueUpdatedPreferences(startedLifetimeAlreadyOwned = false, retentionPublication = retentionPublication)

    private fun queueUpdatedPreferences(
        startedLifetimeAlreadyOwned: Boolean,
        retentionPublication: RetentionRecoveryPublication? = null,
    ): Boolean =
        synchronized(settingsAdmissionLock) {
            // Returning true transfers this committed Settings reload out of the UI/bind lifetime.
            // A bound-only stopped recorder must become started before Activity teardown can unbind it.
            if (settingsAdmissionClosed || !serviceCommandMayQueue(serviceDestroying)) return@synchronized false
            settingsRuntimeLifetime.begin()
            if (!startedLifetimeAlreadyOwned) {
                val started = try {
                    startService(
                        Intent(this, javaClass).setAction(ACTION_SETTINGS_RUNTIME_KEEPALIVE),
                    ) != null
                } catch (error: RuntimeException) {
                    Log.e(TAG, "Unable to retain Settings runtime-apply service lifetime", error)
                    false
                }
                if (!started) {
                    settingsRuntimeLifetime.finish()
                    return@synchronized false
                }
            }

            // Drain the older prefix before pausing; a later control freezes this boundary early.
            val posted = postCaptureWork(pauseInput = true, deferPauseUntilPrefixDrained = true,
                onRejected = { finishSettingsRuntimeLifetime() }) post@ {
                try {
                    applyConfiguredPreferencesOnAudioThread(retentionPublication)
                } catch (error: Exception) {
                    pauseListeningAfterPersistenceFailure("apply recorder settings", error)
                } finally {
                    finishSettingsRuntimeLifetime()
                }
            }
            if (!posted) finishSettingsRuntimeLifetime()
            posted
        }

    private fun applyConfiguredPreferencesOnAudioThread(
        retentionPublication: RetentionRecoveryPublication? = null,
    ) {
        check(audioHandler.looper == Looper.myLooper())
        if (serviceDestroying || !captureStoresAdmitted) return
        val previousGateConfig = silenceGateConfig
        loadSilenceGatePreferences()
        val configured = readConfiguredCaptureSnapshot()
        val captureConfigChanged = captureInputConfigurationChanged(configuredCaptureSnapshot, configured)
        if (captureConfigChanged) {
            silenceSampleRequest?.fail(getString(R.string.silence_input_changed))
            silenceSampleRequest = null
        }
        val restartInput = state == STATE_LISTENING && isListeningEnabled() && captureConfigChanged

        if (restartInput) {

            sealActiveChunks()
            releaseAudioRecord()
            startAudioInputOnAudioThread(continuousRestart = true)
        } else {
            // While capture is active, the fields above describe the operational
            // AudioRecord configuration, which may be a hardware fallback from the
            // user's requested configuration. Reloading requested values here would
            // relabel the existing PCM stream without reopening AudioRecord.
            if (state != STATE_LISTENING) {
                loadConfiguredPreferences()
            } else {
                configuredCaptureSnapshot = configured
                outputFormat = configured.format
                outputCodec = configured.codec
                publishConfigurationSnapshot()
            }
            configurePersistentBuffer(retentionPublication) { retention ->
                if (state == STATE_LISTENING && !serviceDestroying && !persistenceFailureBlocked &&
                    durableCaptureIntentAuthorityValid && durableListeningIntentEnabled &&
                    captureSettingsMayResumeLoopingInput(retention, loopingBufferEnabled, oneShotBufferEnabled,
                        channelMode.channelCount * pcmSampleFormat.bytesPerSample,
                        inputConfigurationChanged = captureConfigChanged,
                        silenceGateChanged = previousGateConfig != silenceGateConfig,
                        recordingLooping = activeBufferSlot == BufferSlot.LOOPING,
                        oneShotRetentionUnchanged = oneShotAudioChunkStore.retentionConfigurationMatches(
                            retention.mode, when (retention.mode) {
                                RetentionMode.SIZE -> retention.oneShotSizeBytes
                                RetentionMode.TIME -> retention.oneShotSeconds
                            }))) {
                    // No input or destination boundary changes. Keep this control's FIFO position,
                    // but drain native PCM while retention publication/configuration performs IO.
                    captureIo.releaseExecutingControlPause()
                }
            }
            val hasActiveTarget = ensureActiveCaptureTargetOnAudioThread()
            if (state == STATE_LISTENING && (!hasActiveTarget || !hasWritableCaptureTarget())) {
                pauseListeningForNoWritableBufferOnAudioThread()
            }
        }
        syncOneShotFullQuickTileOnAudioThread()
        captureStoresReady = true
        refreshForegroundNotificationAfterSettings()
    }

    private fun refreshForegroundNotificationAfterSettings() {
        mainHandler.post {
            if (serviceDestroying || foregroundServiceTimedOut || foregroundServiceTypes == 0) return@post
            try {
                // Update an existing notification without acquiring or dropping any work owner.
                promoteForeground(
                    types = foregroundServiceTypes,
                    exporting = hasActiveExport(),
                    clearing = hasActiveBufferClear(),
                    retaining = state != STATE_LISTENING && retentionMaintenanceState.isActive(),
                )
            } catch (error: RuntimeException) {
                Log.w(TAG, "Unable to refresh notification settings", error)
                AppFeedbackCenter.post(actionableErrorMessage(this@ReverbService, getString(R.string.notification_settings_update_failed), error), FeedbackTone.ERROR)
            }
        }
    }

    private fun notifyReceiverFailure(
        receiver: AudioFileReceiver?,
        message: String,
        error: Throwable? = null,
    ) {
        receiver ?: return
        mainHandler.post { receiver.fileFailed(message, error) }
    }

    private inline fun deliverExportTerminal(
        token: ExportCancellationToken,
        receiver: AudioFileReceiver?,
        onClaim: () -> Unit = {},
        crossinline delivery: AudioFileReceiver.() -> Unit,
    ) {
        if (!token.terminalDelivered.compareAndSet(false, true)) return
        onClaim()
        if (receiver != null) mainHandler.post { receiver.delivery() }
    }

    // The terminal receiver owns user feedback, including detached/throwing-UI fallback.
    // Do not also put this export failure in the recorder polling error slot.
    private fun finishExportFailure(
        token: ExportCancellationToken,
        receiver: AudioFileReceiver?,
        message: String,
        error: Throwable? = null,
    ) {
        if (token.cancelled.get()) {
            finishExportCancellation(token, receiver)
        } else {
            deliverExportTerminal(token, receiver, onClaim = {
                error?.let { reportUnexpectedRecordingOperationFailure(this@ReverbService, "Export recording", it) }
            }) { fileFailed(message, error) }
        }
    }

    private fun finishExportCancellation(
        token: ExportCancellationToken,
        receiver: AudioFileReceiver?,
    ) = deliverExportTerminal(token, receiver) {
        when (exportCancellationTerminal(token.cancellationReportsFailure.get())) {
            ExportCancellationTerminal.FAILED -> fileFailed(getString(R.string.save_failed))
            ExportCancellationTerminal.CANCELLED -> fileCancelled()
        }
    }

    @Throws(InterruptedIOException::class)
    private fun ensureExportNotCancelled(token: ExportCancellationToken) {
        if (token.cancelled.get()) {
            throw InterruptedIOException("Export cancelled")
        }
    }

    private fun alignDown(value: Long, alignment: Long): Long {
        if (value <= 0L || alignment <= 1L) return value.coerceAtLeast(0L)
        return value - value % alignment
    }

    private fun chunkStore(bufferSlot: BufferSlot): PersistentAudioChunkStore {
        return when (bufferSlot) {
            BufferSlot.ONE_SHOT -> oneShotAudioChunkStore
            BufferSlot.LOOPING -> loopingAudioChunkStore
        }
    }

    private fun availableBufferedSampleBytes(bufferSlot: BufferSlot = BufferSlot.LOOPING): Long {
        if (!::loopingAudioChunkStore.isInitialized || !::oneShotAudioChunkStore.isInitialized) return 0L
        return chunkStore(bufferSlot).countFilledBytes()
    }

    private fun availableBufferedDurationSeconds(bufferSlot: BufferSlot = BufferSlot.LOOPING): Double {
        if (!::loopingAudioChunkStore.isInitialized || !::oneShotAudioChunkStore.isInitialized) return 0.0
        return chunkStore(bufferSlot).durationSeconds()
    }

    private fun canExportBufferedAudio(): Boolean {
        return availableBufferedDurationSeconds(BufferSlot.ONE_SHOT) > 0.0 ||
            availableBufferedDurationSeconds(BufferSlot.LOOPING) > 0.0 ||
            state == STATE_LISTENING ||
            state == STATE_PAUSED
    }

    private fun loadSilenceGatePreferences() {
        val next = try { SilenceGatePreferences.read(this).config }
        catch (error: Exception) {
            Log.w(TAG, "Invalid silence curve; retaining audio without filtering", error)
            AppFeedbackCenter.post(actionableErrorMessage(this@ReverbService, getString(R.string.silence_invalid_settings), error), FeedbackTone.ERROR)
            SilenceGateConfig()
        }
        if (next != silenceGateConfig) {
            finishSilenceGate()
            silenceGateConfig = next
        }
    }

    private fun finishSilenceGate() {
        // An automatic One-shot stop may be called by the PCM sink itself. Its outer
        // delivery owns the remaining window; recursively flushing would duplicate it.
        if (silenceGateDelivering) return
        val previous = silenceGateStream
        silenceGateStream = null
        silenceGateSlot = null
        if (previous != null) {
            silenceGateDelivering = true
            try { previous.finish() } finally {
                silenceGateDelivering = false
                silenceGateDrainOwner = null
            }
        } else {
            silenceGateDrainOwner = null
        }
    }

    private fun processCapturedAudio(
        bytes: ByteArray, offset: Int, count: Int, slot: BufferSlot, epoch: Long,
        readEndedAtNanos: Long, captureStartedAtNanos: Long?,
        drainOwner: AcceptedCaptureReadOwner?,
        batchStartedAtMillis: Long,
    ) {
        silenceSampleRequest?.let { request ->
            if (request.running()) try {
                if (!calibrationMicrophoneAvailable(request, audioRecord)) Unit
                else if (request.remainingTimeoutMillis() == 0L) request.failSamplingTimeout(
                    getString(R.string.silence_sample_failed))
                else request.acceptCaptured(bytes, offset, count, sampleRate, channelMode.channelCount, pcmSampleFormat,
                        captureStartedAtNanos, readEndedAtNanos)
            } catch (error: Exception) { request.fail(getString(R.string.silence_sample_failed), error) }
            if (!request.running()) silenceSampleRequest = null
        }
        val rate = sampleRate
        val channels = channelMode.channelCount
        val format = pcmSampleFormat
        if (!silenceGateConfig.enabled) {
            finishSilenceGate()
            appendCapturedAudio(bytes, offset, count, slot, batchStartedAtMillis, drainOwner)
            return
        }
        val previous = silenceGateStream
        if (silenceGateSlot != slot || silenceGateEpoch != epoch || previous?.sampleRate != rate ||
            previous.channels != channels || previous.format != format) {
            finishSilenceGate()
            silenceGateSlot = slot
            silenceGateEpoch = epoch
            silenceGateStream = SilenceGateStream(rate, channels, format, silenceGateConfig, object : SilenceGateOutput {
                override fun audio(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long) {
                    if (!captureGateOutputMayCommit(epoch, persistenceInterruptedCaptureEpoch)) return
                    appendCapturedAudio(bytes, offset, count, slot,
                        recordingTimestampWithOffset(batchStartedAtMillis, sourceFrame * 1000L / rate), silenceGateDrainOwner)
                }
                override fun audioRun(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long, hopFrames: Int) {
                    if (!captureGateOutputMayCommit(epoch, persistenceInterruptedCaptureEpoch)) return
                    val timestamps = KeptHopTimestamps(batchStartedAtMillis, sourceFrame, rate, hopFrames)
                    appendCapturedAudio(bytes, offset, count, slot, timestamps.atFrame(0), silenceGateDrainOwner, timestamps)
                }
                override fun gap() {
                    if (!captureGateOutputMayCommit(epoch, persistenceInterruptedCaptureEpoch)) return
                    forEachAudioStore(PersistentAudioChunkStore::sealCaptureGap)
                    scheduleRetentionMaintenanceIfNeeded()
                }
            })
        }
        // The gate may span several reads. Use its latest actually admitted owner, not the
        // first read's stale command version after a harmless destination change.
        silenceGateDrainOwner = drainOwner
        silenceGateDelivering = true
        try { requireNotNull(silenceGateStream).accept(bytes, offset, count, coalesceKeptHops = true) }
        finally { silenceGateDelivering = false }
        if (state != STATE_LISTENING || epoch != captureContinuityGeneration.get()) finishSilenceGate()
    }

    /** Reuse capture when active; otherwise sample only in memory, without changing capture intent. */
    internal fun sampleSilence(
        request: SilenceSampleRequest = SilenceSampleRequest(),
        expectedInput: SilenceCalibrationInput? = null,
    ): SilenceSampleRequest {
        val timeoutCheck = object : Runnable {
            override fun run() {
                if (!request.awaitingResult()) return
                // First PCM can extend the deadline concurrently with this timer. Observe
                // expiry and publish failure under the request's admission lock.
                val remaining = request.failSamplingTimeout(getString(R.string.silence_sample_failed))
                if (remaining > 0L && request.awaitingResult()) mainHandler.postDelayed(this, remaining)
            }
        }
        val rearmTimeout = Runnable {
            mainHandler.removeCallbacks(timeoutCheck)
            if (request.awaitingResult()) timeoutCheck.run()
        }
        val rejectSampling = { request.failIfRunning(getString(R.string.silence_sample_failed)) }
        request.setControlWakeup {
            // Serialize re-arming with timeout dispatch so a short tap replaces the
            // already-running held deadline, including a stalled audio queue.
            mainHandler.post(rearmTimeout)
            // Terminal cleanup still removes its timer, but needs no capture control ticket.
            if (!request.running()) return@setControlWakeup
            if (!postCaptureWork(failCaptureOnFull = false, rejectIfDeferredPause = true, onRejected = rejectSampling) post@ {
                // The idle loop may have completed sampling before this queued wakeup runs.
                if (!request.running()) return@post
                try {
                    if (calibrationMicrophoneAvailable(request, audioRecord)) request.processPendingControl()
                }
                catch (error: Exception) { request.fail(getString(R.string.silence_sample_failed), error) }
            }) rejectSampling()
        }
        mainHandler.post(rearmTimeout)
        if (!request.running()) return request
        if (serviceDestroying || !postCaptureWork(failCaptureOnFull = false, rejectIfDeferredPause = true, onRejected = rejectSampling) post@ {
                // onCreate posts initialization first. Admission must stay on this queue: a
                // main-thread bind may observe invented defaults or a valid operational fallback.
                if (!request.running()) return@post
                if (serviceDestroying || request.remainingTimeoutMillis() == 0L ||
                    !captureStoresAdmitted || !captureStoresReady) {
                    rejectSampling()
                    return@post
                }
                if (!silenceSampleInputIsCurrent(expectedInput)) {
                    request.fail(getString(R.string.silence_input_changed))
                    return@post
                }
                silenceSampleRequest?.cancel()
                if (!calibrationMicrophoneAvailable(request, audioRecord)) return@post
                if (audioRecord != null && state == STATE_LISTENING) {
                    silenceSampleRequest = request
                } else sampleSilenceWhileIdle(request, expectedInput)
            }) rejectSampling()
        return request
    }

    private fun silenceSampleInputIsCurrent(expectedInput: SilenceCalibrationInput?): Boolean {
        check(audioHandler.looper == Looper.myLooper())
        val applied = configuredCaptureSnapshot ?: return false
        if (expectedInput == null) return true
        return try {
            // Compare requested identities, not the effective recorder fields. A 96kHz request
            // legitimately resolved to 48kHz still belongs to the same applied configuration.
            expectedInput.matches(applied) && expectedInput.matches(readConfiguredCaptureSnapshot())
        } catch (_: Exception) { false }
    }

    private fun calibrationMicrophoneAvailable(request: SilenceSampleRequest, record: CaptureAudioInput?): Boolean = try {
        val permissionGranted = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val appOp = getSystemService(android.app.AppOpsManager::class.java)?.checkOpNoThrow(
            android.app.AppOpsManager.OPSTR_RECORD_AUDIO, Process.myUid(), packageName)
        if (calibrationMicrophoneBlocked(permissionGranted, appOp, record?.isClientSilenced() == true)) {
            request.fail(getString(R.string.silence_microphone_blocked))
            false
        } else true
    } catch (_: SecurityException) {
        request.fail(getString(R.string.silence_microphone_blocked))
        false
    } catch (error: Exception) {
        request.fail(getString(R.string.silence_sample_failed), error)
        false
    }

    private fun sampleSilenceWhileIdle(request: SilenceSampleRequest, expectedInput: SilenceCalibrationInput?) {
        val generation = listeningCommandGeneration.get()
        var temporary: CaptureAudioInput? = null
        var failure: Throwable? = null
        try {
            if (isListeningEnabled() || audioRecord != null) throw IOException(getString(R.string.silence_sample_busy))
            // An idle Service initially has requested fields only. Resolve their supported input
            // before constructing the temporary recorder, just as the capture-start path does.
            loadConfiguration()
            if (!silenceSampleInputIsCurrent(expectedInput)) throw IOException(getString(R.string.silence_input_changed))
            val record = createAudioRecord() ?: throw IOException(getString(R.string.failure_microphone_unavailable))
            temporary = record
            request.deferCompletionUntilRecorderCleanup()
            if (!request.running() || serviceDestroying) return
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val frameBytes = channelMode.channelCount * pcmSampleFormat.bytesPerSample
            val bytes = ByteArray(maxOf(frameBytes, sampleRate / 25 * frameBytes))
            val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            while (request.running() && !serviceDestroying && generation == listeningCommandGeneration.get()) {
                if (!calibrationMicrophoneAvailable(request, record)) break
                request.processPendingControl()
                if (!request.running()) break
                if (request.remainingTimeoutMillis() == 0L) throw IOException(
                    request.timeoutFailureMessage(getString(R.string.silence_sample_failed)))
                buffer.clear()
                val read = record.read(buffer, bytes.size, AudioRecord.READ_NON_BLOCKING)
                val readEndedAtNanos = System.nanoTime()
                if (!calibrationMicrophoneAvailable(request, record)) break
                if (read < 0) throw IOException(getString(R.string.failure_audio_read_code, read))
                if (read > 0) {
                    buffer.position(0); buffer.get(bytes, 0, read)
                    request.acceptCaptured(bytes, 0, read - read % frameBytes, sampleRate, channelMode.channelCount,
                        pcmSampleFormat, record.lastReadStartedAtNanos(readEndedAtNanos), readEndedAtNanos)
                } else Thread.sleep(8L)
            }
            if (request.running()) request.fail(getString(R.string.silence_sample_busy))
        } catch (error: Exception) { failure = error }
        finally {
            temporary?.let { record ->
                failure = releaseSilenceSampleRecorder(
                    primaryFailure = failure,
                    stop = record::stop,
                    release = record::release,
                    onReleaseFailure = ::reportAudioRecordReleaseFailure,
                )
            }
            if (failure != null) request.fail(getString(R.string.silence_sample_failed), failure)
            else request.completeRecorderCleanup()
        }
    }

    private fun appendCapturedAudio(
        array: ByteArray,
        offset: Int,
        count: Int,
        captureBufferSlot: BufferSlot = activeBufferSlot,
        startedAtMillis: Long? = null,
        drainOwner: AcceptedCaptureReadOwner? = null,
        keptHopTimestamps: KeptHopTimestamps? = null,
    ) {
        val chunkStartMillisAtFrame = keptHopTimestamps?.let { it::atFrame }
        when (captureBufferSlot) {
            BufferSlot.LOOPING -> {
                if (loopingBufferEnabled) {
                    appendToCaptureSink(array, offset, count, BufferSlot.LOOPING, startedAtMillis, chunkStartMillisAtFrame)
                }
            }

            BufferSlot.ONE_SHOT -> {
                val writtenToOneShot = if (oneShotBufferEnabled && !oneShotAudioChunkStore.isFull()) {
                    appendToCaptureSink(array, offset, count, BufferSlot.ONE_SHOT, startedAtMillis, chunkStartMillisAtFrame)
                } else {
                    0
                }
                val oneShotFull = oneShotBufferEnabled && oneShotAudioChunkStore.isFull()
                if (oneShotFull) {
                    syncOneShotFullQuickTileOnAudioThread(refreshTiles = false)
                    if (loopingBufferEnabled) {
                        val alreadyOnLooping = activeBufferSlot == BufferSlot.LOOPING
                        val handoffAccepted = !alreadyOnLooping &&
                            switchResolvedCaptureBufferOnAudioThread(notifyTiles = true, drainOwner = drainOwner) {
                                BufferSlot.LOOPING
                            }
                        val overflow = count - writtenToOneShot
                        if (overflow > 0 && (oneShotOverflowMayUseLoopingFallback(alreadyOnLooping, handoffAccepted) ||
                                queuedOverflowMayDrainWithoutHandoff(drainOwner))) {
                            val firstOverflowFrame = writtenToOneShot / (channelMode.channelCount * pcmSampleFormat.bytesPerSample)
                            val overflowChunkStart = keptHopTimestamps?.let { timestamps ->
                                { frame: Int -> timestamps.atOverflowFrame(firstOverflowFrame, frame) }
                            }
                            val overflowStartMillis = keptHopTimestamps?.atFrame(firstOverflowFrame)
                                ?: startedAtMillis?.let { recordingTimestampWithOffset(it, firstOverflowFrame * 1000L / sampleRate) }
                            appendToCaptureSink(array, offset + writtenToOneShot, overflow, BufferSlot.LOOPING,
                                overflowStartMillis, overflowChunkStart)
                        }
                    } else {
                        publishQuickTileSnapshotOnAudioThread(refreshTiles = true)
                    }
                }
            }
        }
        if (state == STATE_LISTENING && !hasWritableCaptureTarget()) {
            // Old completed data cannot turn a newer explicit Start into an automatic Stop.
            pauseListeningForNoWritableBufferOnAudioThread(
                if (drainOwner?.queued == true) drainOwner.commandGeneration else listeningCommandGeneration.get())
        }
    }

    private fun queuedOverflowMayDrainWithoutHandoff(owner: AcceptedCaptureReadOwner?): Boolean =
        synchronized(listeningIntentLock) {
            owner?.queued == true && durableCaptureIntentAuthorityValid &&
                captureIo.currentInput()?.record === owner.input &&
                captureGateOutputMayCommit(owner.continuityGeneration, persistenceInterruptedCaptureEpoch) &&
                (owner.commandGeneration != listeningCommandGeneration.get() ||
                    owner.releaseGeneration != audioRecordReleaseGeneration.get() || !durableListeningIntentEnabled)
        }

    private fun appendToCaptureSink(
        array: ByteArray,
        offset: Int,
        count: Int,
        slot: BufferSlot,
        startedAtMillis: Long?,
        chunkStartMillisAtFrame: ((Int) -> Long)? = null,
    ): Int {
        check(audioHandler.looper == Looper.myLooper())
        if (count <= 0) return 0
        val sinkChanged = lastCaptureSinkSlot != slot
        if (sinkChanged) {
            // processCapturedAudio finishes the preceding gate before delivering a new
            // destination. Overflow can move sinks within that ordered gate delivery, so
            // never recursively finish the gate here. Seal even if rollover left no active
            // payload: the store may still have a pending continuation marker.
            lastCaptureSinkSlot?.let { chunkStore(it).sealActiveChunk() }
            chunkStore(slot).sealActiveChunk()
            lastCaptureSinkSlot = slot
        }
        val written = chunkStore(slot).appendCapturedAt(array, offset, count, startedAtMillis, chunkStartMillisAtFrame)
        if (sinkChanged) scheduleRetentionMaintenanceIfNeeded()
        return written
    }

    private fun hasWritableCaptureTarget(): Boolean {
        return when (activeBufferSlot) {
            BufferSlot.ONE_SHOT -> oneShotBufferEnabled && !oneShotAudioChunkStore.isFull()
            BufferSlot.LOOPING -> loopingBufferEnabled
        }
    }

    private fun pauseListeningForNoWritableBufferOnAudioThread(
        generation: Long = listeningCommandGeneration.get(),
    ) {
        check(audioHandler.looper == Looper.myLooper())
        val disposition = synchronized(listeningIntentLock) {
            if (!automaticCaptureStopMayBegin(
                    serviceDestroying = serviceDestroying,
                    requestedGeneration = generation,
                    currentGeneration = listeningCommandGeneration.get(),
                    recorderListening = state == STATE_LISTENING,
                )
            ) return
            val prefs = getRecorderPreferences(this)
            val previousPreferences = snapshotCaptureIntentPreferences(prefs)
            val committed = commitRecorderPreferenceMutation(
                commit = { prefs.edit().putBoolean(PrefKey.AUDIO_MEMORY_ENABLED, false).commit() },
                onException = { error ->
                    Log.e(TAG, "Automatic Stop commit threw", error)
                    RecordingIncidentStore.recordUnexpectedErrorInBackground(
                        this,
                        "Automatic Stop preference commit",
                        error,
                    )
                },
            )
            if (!committed) {
                // commit() already changed this process' in-memory preferences. Restore the
                // previous intent as well as we can so a failed planned stop cannot silently
                // become a durable Stop or masquerade as one in this process.
                val rollbackPersisted = restoreCaptureIntentAfterFailedMutation(
                    prefs = prefs,
                    snapshot = previousPreferences,
                    authorityWasValid = durableCaptureIntentAuthorityValid,
                )
                if (!rollbackPersisted) {
                    Log.e(TAG, "Unable to restore listening intent after failed automatic stop")
                }
                persistenceFailureBlocked = true
            }
            // Keep known-Stop incident state in the same lifetime transaction as the intent.
            // onDestroy takes this lock before it can classify an armed marker as interrupted.
            val incidentStopPersisted = committed && try {
                reserveKnownCaptureStopForDrain()
                true
            } catch (error: Exception) {
                Log.e(TAG, "Unable to reserve automatic Stop evidence", error)
                false
            }
            if (committed) {
                if (incidentStopPersisted) {
                    if (knownStopDrainOwner == null) knownStopDrainOwner = pendingKnownCaptureStop
                    finishCapturePolicyAtKnownStop()
                }
                durableListeningIntentEnabled = false
            }
            if (!BootResumeNotification.captureFailed(BootResumeFailure.NO_WRITABLE_BUFFER, intentCleared = committed) && committed)
                BootResumeNotification.dismiss(this)
            listeningCommandGeneration.incrementAndGet()
            captureContinuityGeneration.incrementAndGet()
            state = STATE_PAUSED
            publishCaptureIngress()
            val result = automaticCaptureStopDisposition(committed, incidentStopPersisted)
            val description = when (result) {
                AutomaticCaptureStopDisposition.KNOWN_STOP -> null
                AutomaticCaptureStopDisposition.PERSISTENCE_FAILURE -> "Capture stopped because automatic-stop persistence failed"
                AutomaticCaptureStopDisposition.INCIDENT_STATE_FAILURE -> "Capture stopped because known-Stop incident state could not be persisted"
            }
            if (description != null) armedCaptureSession?.let { token ->
                RecordingIncidentStore.recordAutomaticStopFailure(this, token, description)
                RecordingIncidentStore.discardUnadmittedCapture(token)
                armedCaptureSession = null
            }
            result
        }
        when (disposition) {
            AutomaticCaptureStopDisposition.KNOWN_STOP -> {
                innerStopListening(stoppedState = STATE_PAUSED)
                return
            }
            AutomaticCaptureStopDisposition.PERSISTENCE_FAILURE -> {
                val error = IOException("Unable to persist automatic capture stop")
                reportTerminalCaptureStoreFailure("persist automatic stop", error)
            }
            AutomaticCaptureStopDisposition.INCIDENT_STATE_FAILURE -> {
                val error = IOException("Unable to persist automatic known-Stop incident state")
                reportTerminalCaptureStoreFailure("persist automatic Stop incident state", error)
            }
        }
        postCaptureWork(pauseInput = true) post@ {

            try {
                sealActiveChunks()
            } catch (error: Exception) {
                reportPendingKnownCaptureStopDrainFailure(error)
                reportTerminalCaptureStoreFailure("seal while auto-pausing", error)
            } finally {
                releaseAudioRecord()
            }
            publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
            mainHandler.post {
                if (state == STATE_LISTENING) return@post
                requestServiceStopWhenExportIdle()
            }
        }
    }

    private fun sealActiveChunks() {
        finishSilenceGate()
        forEachAudioStore(PersistentAudioChunkStore::sealActiveChunk)
        completePendingKnownCaptureStopAfterSeal()
        scheduleRetentionMaintenanceIfNeeded()
    }

    private fun requestDurabilitySyncIfDue(nowNanos: Long = System.nanoTime()) {
        check(audioHandler.looper == Looper.myLooper())
        if (serviceDestroying || state != STATE_LISTENING || audioRecord == null) return
        val previous = lastDurabilitySyncRequestNanos
        if (previous != 0L && nowNanos - previous < ACTIVE_PAYLOAD_SYNC_INTERVAL_NANOS) return
        if (!durabilitySyncInFlight.compareAndSet(false, true)) return
        lastDurabilitySyncRequestNanos = nowNanos
        try {
            durabilitySyncExecutor.execute {
                try {
                    syncDirtyAudioPayloads()
                } finally {
                    durabilitySyncInFlight.set(false)
                }
            }
        } catch (error: RejectedExecutionException) {
            durabilitySyncInFlight.set(false)
            if (state == STATE_LISTENING) {
                Log.w(TAG, "Durability sync rejected while capture is active", error)
            }
        }
    }

    private fun syncDirtyAudioPayloads() {
        try {
            forEachAudioStore { store ->
                store.syncActivePayloadToDisk()
            }
        } catch (error: Exception) {
            pauseListeningAfterPersistenceFailure("payload sync", error)
            return
        }
        // Both stores were synced. A clean hint only suppresses this tick. Later writes
        // have the next sync or seal, and parked maintenance still needs its wake.
        if (retentionMaintenanceState.isActive() || loopingAudioChunkStore.hasLoadedRetentionBacklog() ||
            oneShotAudioChunkStore.hasLoadedRetentionBacklog()
        ) scheduleRetentionMaintenanceIfNeeded()
        if (RecordingQuickTiles.hasListeningServices()) {
            audioHandler.post {
                if (state == STATE_LISTENING) {
                    publishQuickTileSnapshotOnAudioThread(
                        refreshTiles = false,
                        persistDurations = false,
                        periodicRefresh = true,
                    )
                }
            }
        }
    }

    private fun pauseListeningAfterPersistenceFailure(operation: String, error: Exception) {
        val generation = synchronized(listeningIntentLock) {
            persistenceFailureBlocked = true
            persistenceInterruptedCaptureEpoch = captureContinuityGeneration.get()
            captureContinuityGeneration.incrementAndGet()
            // A failed terminal handoff must retire later callbacks from this same gate batch.
            // Recheck shutdown here: it can win after the failed transaction releases the lock.
            if (serviceDestroying) null else {
                val nextGeneration = listeningCommandGeneration.incrementAndGet()
                if (state == STATE_LISTENING) state = STATE_PAUSED
                nextGeneration
            }
        }
        publishCaptureIngress()
        if (::captureIo.isInitialized) captureIo.stopInput(preserveInFlight = false, writerFailed = true)
        reportTerminalCaptureStoreFailure(operation, error)
        if (generation == null) return // Terminal close owns release; never enqueue pause/restart/UI work.
        RecordingIncidentStore.recordCaptureInterrupted(
            this,
            "Capture stopped after persistence failure: $operation",
        )
        postCaptureWork(pauseInput = true) post@ {
            if (serviceDestroying || generation != listeningCommandGeneration.get() || state == STATE_LISTENING) {
                return@post
            }

            runCatching { sealActiveChunks() }
                .onFailure { sealError -> reportTerminalCaptureStoreFailure("seal after persistence failure", sealError) }
            releaseAudioRecord()
            publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
            mainHandler.post {
                if (state != STATE_LISTENING) requestServiceStopWhenExportIdle()
            }
        }
    }

    private fun checkpointAudioStores(operation: String) {
        try {
            forEachAudioStore(PersistentAudioChunkStore::checkpoint)
        } catch (error: Exception) {
            reportPersistentStoreFailure(operation, error)
        }
    }

    private inline fun forEachAudioStore(action: (PersistentAudioChunkStore) -> Unit) {
        var firstFailure: Exception? = null

        try {
            action(loopingAudioChunkStore)
        } catch (error: Exception) {
            firstFailure = error
        }
        try {
            action(oneShotAudioChunkStore)
        } catch (error: Exception) {
            firstFailure?.addSuppressed(error) ?: run { firstFailure = error }
        }

        firstFailure?.let { throw it }
    }

    private lateinit var captureIo: CaptureIoCoordinator
    private var preparedCaptureStorage: CaptureIoCoordinator.Storage? = null
    private val captureCommandAdmissionFailed = AtomicBoolean()
    private val captureIngressLock = Any()
    private data class CaptureIngressSnapshot(
        val input: CaptureAudioInput, val release: Long, val continuity: Long, val command: Long,
        val destination: BufferSlot, val sampleRate: Int, val channels: Int,
        val sampleFormat: PcmSampleFormat, val mayStart: Boolean, val mayCommit: Boolean,
    )
    private var captureIngress: CaptureIngressSnapshot? = null

    private fun publishCaptureIngress() = synchronized(listeningIntentLock) {
        captureRestartChain?.let { chain ->
            // Stop/forced native release revoke future reads, not already-completed PCM.
            // Keep its exact queued-input proof until consumption or terminal detach.
            if (chain.input != null && captureIo.currentInput() !== chain.input) chain.input = null
            if (chain.input == null && (serviceDestroying || chain.continuityGeneration != captureContinuityGeneration.get() ||
                state != STATE_LISTENING || !durableCaptureIntentAuthorityValid ||
                !durableListeningIntentEnabled || persistenceFailureBlocked)) {
                // Known Stop owns disarm; other terminal paths own interruption reporting.
                captureRestartChain = null
            }
        }
        val policy = capturePolicyOwner
        if (policy != null && !capturePolicyOwnerIsCurrent(policy.owner)) {
            policy.subscription.sealDropouts { -1L }
            // The witness can precede its Service callback. Once sealed, drain those facts
            // under this owner before close() clears the queue and late callbacks lose it.
            if (policy.activated) drainCapturePolicyDropouts(policy)
            policy.dropout?.let { it.duration.finish(it.witness.endedAtElapsedMillis ?: -1L) }
            policy.dropout = null
            capturePolicyOwner = null
            requestCapturePolicyNotificationRefresh()
        }
        if (!::captureIo.isInitialized) return@synchronized
        val current = captureIo.currentInput()
        val record = audioRecord
        val enabled = record != null && current?.record === record && durableCaptureIntentAuthorityValid &&
            durableListeningIntentEnabled && state == STATE_LISTENING && !persistenceFailureBlocked
        synchronized(captureIngressLock) {
            captureIngress = if (record == null || current?.record !== record) null else CaptureIngressSnapshot(
                record, audioRecordReleaseGeneration.get(), captureContinuityGeneration.get(),
                listeningCommandGeneration.get(), activeBufferSlot, sampleRate, channelMode.channelCount,
                pcmSampleFormat, enabled && !serviceDestroying, enabled,
            )
            if (current != null && !enabled) captureIo.stopInput(preserveInFlight = false)
            else if (current != null && serviceDestroying) captureIo.stopInput(preserveInFlight = true)
        }
    }

    private fun postCaptureWork(
        pauseInput: Boolean = false,
        terminalClose: Boolean = false,
        stop: CaptureIoCoordinator.StopFence? = null,
        stopCommand: Boolean = false,
        stopDrainOwner: Any? = null,
        onFinished: (() -> Unit)? = null,
        failCaptureOnFull: Boolean = true,
        onRejected: () -> Unit = {},
        deferPauseUntilPrefixDrained: Boolean = false,
        rejectIfDeferredPause: Boolean = false,
        onDeclined: (CaptureControlMailbox.Admission) -> Unit = {},
        work: () -> Unit,
    ): Boolean {
        if (!::captureIo.isInitialized) {
            val posted = audioHandler.post(work)
            if (!posted) onDeclined(CaptureControlMailbox.Admission.DISPATCH_FAILED)
            return posted
        }
        val admission = captureIo.post(pauseInput, allowTerminal = true,
            terminalClose = terminalClose, stop = stop,
            stopCommand = stopCommand, stopDrainOwner = stopDrainOwner, onFinished = onFinished,
            deferPauseUntilPrefixDrained = deferPauseUntilPrefixDrained,
            rejectIfDeferredPause = rejectIfDeferredPause,
            rejected = onRejected, work = work)
        if (admission == CaptureControlMailbox.Admission.DISPATCH_FAILED && terminalClose) {
            return captureIo.postTerminalAfterDispatchFailure(onRejected)
        }
        if (admission == CaptureControlMailbox.Admission.FULL && failCaptureOnFull) failCaptureCommandAdmission()
        // Synchronous refusal owns no rejection callback; accepted dispatch failures retain onRejected.
        if (admission != CaptureControlMailbox.Admission.ACCEPTED) onDeclined(admission)
        // Ordinary closed admission must not revoke a generic teardown's accepted native read.
        return admission == CaptureControlMailbox.Admission.ACCEPTED
    }

    /** Runs after the failed dispatcher has relinquished its current writer callback. */
    private fun failCaptureWriterDispatch(error: Throwable) {
        captureCommandAdmissionFailed.set(true)
        persistenceFailureBlocked = true
        persistenceInterruptedCaptureEpoch = maxOf(persistenceInterruptedCaptureEpoch, captureContinuityGeneration.get())
        captureContinuityGeneration.incrementAndGet()
        state = STATE_PAUSED
        forceReleaseAudioRecordAfterShutdownTimeout()
        RecordingIncidentStore.recordUnexpectedErrorInBackground(this, "Capture writer dispatch", error)
        AppFeedbackCenter.post(userFacingError(getString(R.string.audio_input_init_failed), error), FeedbackTone.ERROR)
        runTerminalStoreCleanup(seal = ::sealActiveChunks, releaseInput = ::releaseAudioRecord,
            onFailure = {
                reportPendingKnownCaptureStopDrainFailure(it)
                reportTerminalCaptureStoreFailure("capture dispatch failure cleanup", it)
            })
        mainHandler.post { requestServiceStopWhenExportIdle() }
    }

    private fun failCaptureCommandAdmission() {
        if (!captureCommandAdmissionFailed.compareAndSet(false, true)) return
        val error = IOException("Capture control queue rejected work")
        captureIo.stopInput(preserveInFlight = false)
        persistenceFailureBlocked = true
        captureContinuityGeneration.incrementAndGet()
        state = STATE_PAUSED
        publishCaptureIngress()
        RecordingIncidentStore.recordUnexpectedErrorInBackground(this, "Capture command admission", error)
        AppFeedbackCenter.post(userFacingError(getString(R.string.audio_input_init_failed), error), FeedbackTone.ERROR)
        captureIo.post(pauseInput = true, allowTerminal = true, emergency = true, rejected = {
            RecordingIncidentStore.recordUnexpectedErrorInBackground(this, "Capture terminal command rejected", error)
        }) {
            RecordingIncidentStore.recordCaptureInterrupted(this, "Capture stopped after command queue failure")
            runTerminalStoreCleanup(seal = ::sealActiveChunks, releaseInput = ::releaseAudioRecord,
                onFailure = { reportTerminalCaptureStoreFailure("capture command failure cleanup", it) })
        }
    }

    private fun startQueuedCapture(): Boolean {
        val record = audioRecord ?: return false
        if (captureIo.currentInput()?.record === record) { captureIo.resumeInput(); return true }
        val storage = checkNotNull(preparedCaptureStorage)
        preparedCaptureStorage = null
        val release = audioRecordReleaseGeneration.get()
        val continuity = captureContinuityGeneration.get()
        try { captureIo.install(record, release, continuity, storage,
            admit = { ring -> synchronized(captureIngressLock) {
                val accepted = captureIngress
                if (accepted == null || accepted.input !== record || accepted.release != release || !accepted.mayStart) {
                    ring.stop(preserveInFlight = accepted?.mayCommit == true)
                    null
                } else {
                    val visualizationEpoch = visualizationCallbacks.currentEpoch()
                    val requested = captureReadByteCount(accepted.sampleRate, storage.budget.frameBytes,
                        storage.budget.maxReadBytes, visualizationEpoch != null,
                        appUiForeground || silenceSampleRequest?.running() == true)
                    ring.reserve(CaptureReadIdentity(accepted.release, accepted.continuity, accepted.command,
                        accepted.destination.storageCode, accepted.sampleRate, accepted.channels,
                        accepted.sampleFormat.bytesPerSample, accepted.sampleFormat.storageCode.toInt(),
                        System.nanoTime(), visualizationEpoch), requested)
                }
            } },
            mayComplete = { lease -> synchronized(captureIngressLock) {
                val current = captureIngress
                current != null && current.input === record && current.release == release && current.mayCommit &&
                    current.continuity == lease.identity.continuityGeneration
            } },
            captureClockRequested = { silenceSampleRequest?.running() == true },
        ) } catch (error: Exception) {
            failListeningOnAudioThread(getString(R.string.audio_input_init_failed), error,
                listeningCommandGeneration.get())
            return false
        }
        synchronized(listeningIntentLock) {
            captureRestartChain?.takeIf { it.continuityGeneration == continuity }?.input = captureIo.currentInput()
            publishCaptureIngress()
        }
        captureCommandAdmissionFailed.set(false)
        captureIo.resumeInput()
        return true
    }

    private fun consumeQueuedCapture(input: CaptureIoCoordinator.Input, packet: CapturePcmRing.Packet, bytes: ByteArray) {
        check(audioHandler.looper == Looper.myLooper())
        val id = packet.lease.identity
        check(id.sampleRate == sampleRate && id.channels == channelMode.channelCount &&
            id.bytesPerSample == pcmSampleFormat.bytesPerSample && id.encodingCode == pcmSampleFormat.storageCode.toInt()) {
            "Queued PCM crossed an un-drained format boundary"
        }
        // Persistence failure poisons later PCM; Stop/teardown retain the already-completed prefix.
        if (!captureGateOutputMayCommit(id.continuityGeneration, persistenceInterruptedCaptureEpoch)) return
        val slot = checkNotNull(BufferSlot.fromStorageCode(id.destinationCode.toInt()))
        val owner = AcceptedCaptureReadOwner(input.record,
            id.continuityGeneration, input.releaseGeneration, id.commandGeneration, queued = true)
        val startedMillis = captureBatchStartedAtMillis(packet.endedAtMillis, packet.byteCount,
            id.frameBytes, id.sampleRate)
        if (awaitingCaptureReleaseGeneration == input.releaseGeneration) {
            awaitingCaptureReleaseGeneration = Long.MIN_VALUE
            armedCaptureSession?.let { token ->
                val armedAt = requireNotNull(token.marker).armedAtMillis
                RecordingIncidentStore.recordCaptureAdmitted(this, token, startedMillis.coerceAtLeast(armedAt))
            }
        }
        processCapturedAudio(bytes, 0, packet.byteCount, slot, id.continuityGeneration,
            packet.endedAtNanos, packet.captureStartedAtNanos, owner, startedMillis)
        completeCaptureRestartFromPacket(input, packet)
        if (bootCaptureConfirmation != null || BootResumeNotification.needsCaptureProof) confirmBootCaptureFromPacket(input, packet)
        if (!serviceDestroying && state == STATE_LISTENING &&
            id.continuityGeneration == captureContinuityGeneration.get()) {
            publishVisualization(bytes, 0, packet.byteCount, slot, id)
        }
        requestDurabilitySyncIfDue()
    }

    private fun completeCaptureRestartFromPacket(input: CaptureIoCoordinator.Input, packet: CapturePcmRing.Packet) {
        if (captureRestartChain == null) return
        synchronized(listeningIntentLock) {
            val chain = captureRestartChain ?: return
            val id = packet.lease.identity
            if (packet.byteCount <= 0 || chain.input !== input || id.inputEpoch != input.releaseGeneration ||
                chain.continuityGeneration != id.continuityGeneration ||
                !captureGateOutputMayCommit(id.continuityGeneration, persistenceInterruptedCaptureEpoch)) return
            // The complete packet survived normal consumption. Old drained PCM, zero reads,
            // and worker/native startup alone must never reset the no-progress budget. A
            // concurrent or automatic Stop may already have revoked live capture authority.
            captureRestartChain = null
            RecordingIncidentStore.recordCaptureInputObservation(this, chain.observedAtMillis,
                CaptureInputObservationReason.INPUT_RESTARTED)
        }
    }

    private fun finishQueuedInputFailure(input: CaptureIoCoordinator.Input, error: Throwable) {
        if (captureIo.currentInput() !== input) return
        val owner = CaptureInputOperationOwner(input.record, input.continuityGeneration, input.releaseGeneration)
        if (error is NativeReadFailure && error.status == AudioRecord.ERROR_DEAD_OBJECT) {
            val mayRetry = synchronized(listeningIntentLock) {
                if (continuingCaptureGeneration(owner) == null) return
                val chain = captureRestartChain?.takeIf { it.continuityGeneration == owner.continuityGeneration }
                    ?: CaptureRestartChain(owner.continuityGeneration, error.observedAtMillis).also { captureRestartChain = it }
                if (chain.attempts >= MAX_CAPTURE_RESTARTS_WITHOUT_PROGRESS) false
                else { chain.attempts++; true }
            }
            if (mayRetry) {
                recoverAudioRecordOnAudioThread(owner)
            } else {
                failListeningOnAudioThread(getString(R.string.audio_input_init_failed),
                    IOException("Audio input made no PCM progress after $MAX_CAPTURE_RESTARTS_WITHOUT_PROGRESS restarts", error),
                    captureOwner = owner)
            }
        } else if (input.storage.ring.status().terminal == CapturePcmRing.Terminal.EXHAUSTED) {
            // This event remains visible even if a racing Stop already disarmed the listening marker.
            RecordingIncidentStore.recordUnexpectedErrorInBackground(this, "Capture PCM backlog exhausted", error)
            // The completed prefix has drained before this interruption revokes continuity.
            pauseListeningAfterPersistenceFailure("capture backlog exhausted", IOException(error.message, error))
        } else {
            failListeningOnAudioThread(getString(R.string.audio_input_init_failed), error,
                listeningCommandGeneration.get(), captureOwner = owner)
        }
    }

    private fun postCaptureRunnable(work: Runnable, onRejected: () -> Unit = {}): Boolean =
        postCaptureWork(onRejected = onRejected) { work.run() }

    private fun forceReleaseAudioRecordAfterShutdownTimeout() = forceReleaseAudioRecordAfterDrainTimeout(null)

    private fun forceReleaseAudioRecordAfterDrainTimeout(expectedStop: PendingKnownCaptureStop?) {
        var record: CaptureAudioInput? = null
        var stopInput: CaptureIoCoordinator.Input? = null
        try {
            synchronized(listeningIntentLock) {
                val current = audioRecord
                if (expectedStop != null) {
                    val input = expectedStop.input ?: return
                    if (pendingKnownCaptureStop !== expectedStop || captureIo.currentInput() !== input ||
                        current !== input.record || input.releaseGeneration != audioRecordReleaseGeneration.get() ||
                        !captureIo.beginForcedStopRelease(input)
                    ) return
                    stopInput = input
                } else {
                    captureIo.revokeAfterForcedNativeRelease(current)
                }
                record = current
                audioRecord = null
                audioRecordGeneration = Long.MIN_VALUE
                audioRecordReleaseGeneration.incrementAndGet()
                publishCaptureIngress()
            }
        } finally {
            try {
                record?.let(::releaseDetachedAudioRecord)
            } finally {
                stopInput?.let(captureIo::finishForcedStopRelease)
            }
        }
    }

    private fun prepareCaptureReadBuffersOnAudioThread() {
        check(audioHandler.looper == Looper.myLooper())
        val budget = CapturePcmBudget.forFormat(sampleRate, channelMode.channelCount, pcmSampleFormat.bytesPerSample)
        preparedCaptureStorage = CaptureIoCoordinator.Storage(budget)
    }

    private fun flushAudioRecord() {
        check(audioHandler.looper == Looper.myLooper())
        // Save/snapshot preparation owns a completed nonpausing capture fence.
        // Its held PCM belongs in the snapshot, but capture keeps the same release history.
        if (silenceGateDelivering) return
        val stream = silenceGateStream ?: return
        silenceGateDelivering = true
        try { stream.flush() } finally { silenceGateDelivering = false }
        // Flushing can fill One-shot and synchronously stop/invalidate capture at the sink.
        if (state != STATE_LISTENING || silenceGateEpoch != captureContinuityGeneration.get()) finishSilenceGate()
    }

    private fun recoverAudioRecordOnAudioThread(owner: CaptureInputOperationOwner): Boolean {
        check(audioHandler.looper == Looper.myLooper())
        val generation = continuingCaptureGeneration(owner) ?: return false

        return try {
            // Finishing a held gate can automatically hand One-shot overflow to Looping.
            // That changes the command, but this exact continuous input still owns recovery.
            sealActiveChunks()
            if (continuingCaptureGeneration(owner) == null) return false
            if (!releaseAudioRecordIfOwned(owner)) return false
            if (continuingCaptureGeneration(owner) == null) return false

            prepareCaptureReadBuffersOnAudioThread()
            val record = createAudioRecord() ?: throw IOException("Audio input disconnected")
            val installed = synchronized(listeningIntentLock) {
                val currentGeneration = continuingCaptureGeneration(owner)
                if (currentGeneration == null) false else {
                    audioRecord = record
                    audioRecordGeneration = currentGeneration
                    owner.input = record
                    true
                }
            }
            if (!installed) {
                // This newly constructed input never acquired the Service slot. Releasing
                // it must not clear a replacement installed by another operation.
                releaseDetachedAudioRecord(record)
                return false
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) throw IOException("Audio input disconnected")
            if (continuingCaptureGeneration(owner) == null) {
                releaseAudioRecordIfOwned(owner)
                return false
            }
            registerCapturePolicyObservation(record)
            record.startRecording()
            if (continuingCaptureGeneration(owner) == null) {
                releaseAudioRecordIfOwned(owner)
                return false
            }
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IOException("Audio input disconnected")
            }
            val armed = synchronized(listeningIntentLock) {
                continuingCaptureGeneration(owner) != null &&
                    armCaptureIncidentTrackingOnAudioThread(continuousRestart = true)
            }
            if (!armed) {
                releaseAudioRecordIfOwned(owner)
                return false
            }
            val ready = synchronized(listeningIntentLock) {
                val currentGeneration = continuingCaptureGeneration(owner)
                if (currentGeneration == null) false else {
                    audioRecordGeneration = currentGeneration
                    true
                }
            }
            if (!ready) {
                releaseAudioRecordIfOwned(owner)
                return false
            }
            lastDurabilitySyncRequestNanos = System.nanoTime()
            if (!startQueuedCapture()) return false
            activateCapturePolicyObservation(record)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Unable to recover AudioRecord", error)
            failListeningOnAudioThread(
                getString(R.string.audio_input_init_failed),
                error,
                generation,
                captureOwner = owner,
            )
            false
        }
    }

    private fun failListeningOnAudioThread(
        message: String,
        error: Throwable?,
        generation: Long = listeningCommandGeneration.get(),
        captureOwner: CaptureInputOperationOwner? = null,
    ) {
        check(audioHandler.looper == Looper.myLooper())
        val intentFailures = ArrayList<Throwable>(2)
        val persisted = synchronized(listeningIntentLock) {
            if (serviceDestroying) return
            if (captureOwner != null) {
                // Owner and continuity are checked atomically with terminal intent. Recovery
                // retains an exact vacancy after its own release; a later release/replacement
                // cannot make an old null owner current again. Destination changes remain valid.
                if (continuingCaptureGeneration(captureOwner) == null) return
            } else if (generation != listeningCommandGeneration.get()) return
            val prefs = getRecorderPreferences(this)
            val previousPreferences = snapshotCaptureIntentPreferences(prefs)
            val committed = commitRecorderPreferenceMutation(
                commit = { prefs.edit().putBoolean(PrefKey.AUDIO_MEMORY_ENABLED, false).commit() },
                onException = { commitError ->
                    intentFailures.add(commitError)
                    Log.e(TAG, "Fatal recorder-stop commit threw", commitError)
                    RecordingIncidentStore.recordUnexpectedErrorInBackground(
                        this,
                        "Fatal recorder-stop preference commit",
                        commitError,
                    )
                },
            )
            if (!committed) {
                val rollbackPersisted = restoreCaptureIntentPreferences(
                    prefs = prefs,
                    snapshot = previousPreferences,
                    onException = { rollbackError ->
                        intentFailures.add(rollbackError)
                        RecordingIncidentStore.recordUnexpectedErrorInBackground(
                            this,
                            "Fatal recorder intent rollback commit",
                            rollbackError,
                        )
                    },
                )
                if (!rollbackPersisted) {
                    Log.e(TAG, "Unable to restore recorder intent after failed fatal stop")
                }
                // This failed Service instance must not act on recorder authority again. Restoring
                // the exact raw preference pair only prevents the failed commit's process-local
                // mutation from masquerading as durable state if a later Service is created in
                // the same process.
                durableCaptureIntentAuthorityValid = false
            }
            durableListeningIntentEnabled = false
            // Runtime capture has failed regardless of preference persistence. Keep this Service's
            // in-memory intent disabled and authority invalid on commit failure; a later Service
            // may retry the prior durable intent only after decoding the restored/disk state.
            if (!BootResumeNotification.captureFailed(BootResumeFailure.AUDIO_INPUT, committed, message, error) && committed)
                BootResumeNotification.dismiss(this)
            listeningCommandGeneration.incrementAndGet()
            captureContinuityGeneration.incrementAndGet()
            state = STATE_READY
            publishCaptureIngress()
            committed
        }
        RecordingIncidentStore.recordCaptureInterrupted(
            this,
            "Capture stopped after audio input failure",
        )

        val sealFailure = runCatching { sealActiveChunks() }.exceptionOrNull()
        if (sealFailure != null) {
            // The final terminal message below includes this failure. Keep diagnostics without
            // leaving a second copy in the ordinary pending-error slot.
            recordPersistentStoreFailure("seal after audio input failure", sealFailure)
        }
        releaseAudioRecord()
        publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
        val primaryFailure = if (error == null) message else userFacingError(message, error)
        reportTerminalCaptureFailure(combineRecorderTerminalPersistenceFailures(
            primary = primaryFailure,
            intentPersisted = persisted,
            persistenceSummary = getString(R.string.recorder_state_persist_failed),
            intentFailureDetails = intentFailures.map { userFacingError("", it) },
            sealFailureDetail = sealFailure?.let { userFacingError("", it) },
        ))
        mainHandler.post {
            if (state == STATE_LISTENING) return@post
            requestServiceStopWhenExportIdle()
        }
    }

    private fun runtimeCaptureStateOnAudioThread(commandGeneration: Long): RecordingTileCaptureState {
        check(audioHandler.looper == Looper.myLooper())
        val record = audioRecord ?: return RecordingTileCaptureState.UNAVAILABLE
        val captureAllowed = !serviceDestroying && serviceHasHealthyListeningLifetime(
            recorderState = state,
            listeningIntentEnabled = durableListeningIntentEnabled,
            foregroundStartBlocked = foregroundStartBlocked,
            foregroundServiceTimedOut = foregroundServiceTimedOut,
            persistenceFailureBlocked = persistenceFailureBlocked,
        )
        if (!captureAllowed) return RecordingTileCaptureState.UNAVAILABLE
        val nativeInputRecording = runCatching {
            record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        return recordingTileCaptureState(captureAllowed, nativeInputRecording, audioRecordGeneration, commandGeneration)
    }

    private fun buildRecordingTileSnapshotOnAudioThread(): RecordingTileSnapshot {
        check(audioHandler.looper == Looper.myLooper())
        // Read store counters before taking the intent lock. Input, destination and command
        // must form one sample so a queued generation adoption cannot masquerade as Stop.
        val durationsKnown = ::loopingAudioChunkStore.isInitialized && ::oneShotAudioChunkStore.isInitialized
        val oneShotFull = oneShotBufferEnabled && oneShotAudioChunkStore.isFull()
        val oneShotSeconds = availableBufferedDurationSeconds(BufferSlot.ONE_SHOT).toFloat()
        val loopingSeconds = availableBufferedDurationSeconds(BufferSlot.LOOPING).toFloat()
        return synchronized(listeningIntentLock) {
            val commandGeneration = listeningCommandGeneration.get()
            val captureState = runtimeCaptureStateOnAudioThread(commandGeneration)
            recordingTileSnapshot(
                listeningIntentEnabled = durableListeningIntentEnabled,
                runtimeCaptureActive = captureState == RecordingTileCaptureState.RECORDING,
                activeBuffer = activeBufferSlot,
                oneShotEnabled = oneShotBufferEnabled,
                oneShotFull = oneShotFull,
                loopingEnabled = loopingBufferEnabled,
                oneShotSeconds = oneShotSeconds,
                loopingSeconds = loopingSeconds,
                commandGeneration = commandGeneration,
                captureGenerationPending = captureState == RecordingTileCaptureState.GENERATION_PENDING,
                durationCountersKnown = durationsKnown,
            )
        }
    }

    private fun publishQuickTileSnapshotOnAudioThread(
        refreshTiles: Boolean,
        persistDurations: Boolean = false,
        periodicRefresh: Boolean = false,
    ): RecordingTileSnapshot {
        check(audioHandler.looper == Looper.myLooper())
        if (serviceDestroying) {
            return runtimeRecordingTileFallbackSnapshot(
                cached = RecordingQuickTileStateCache.readCachedOrNull(),
                activeBuffer = activeBufferSlot,
                oneShotEnabled = oneShotBufferEnabled,
                loopingEnabled = loopingBufferEnabled,
            )
        }
        val cacheGeneration = RecordingQuickTileStateCache.observationGeneration()
        var durationsObserved = false
        val snapshot = try {
            buildRecordingTileSnapshotOnAudioThread().also { durationsObserved = it.durationCountersKnown }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to refresh quick tile snapshot", error)
            synchronized(listeningIntentLock) {
                runtimeRecordingTileFallbackSnapshot(
                    cached = RecordingQuickTileStateCache.readCachedOrNull(),
                    activeBuffer = activeBufferSlot,
                    oneShotEnabled = oneShotBufferEnabled,
                    loopingEnabled = loopingBufferEnabled,
                ).copy(commandGeneration = listeningCommandGeneration.get())
            }
        }
        val published = synchronized(listeningIntentLock) {
            recordingTileSnapshotMayPublish(serviceDestroying, snapshot.commandGeneration,
                listeningCommandGeneration.get()) &&
                RecordingQuickTileStateCache.publish(quickTileStateOwner, snapshot, cacheGeneration, durationsObserved)
        }
        if (published) {
            // A newer command owns its replacement publication. Dispatch is a current-cache
            // wake-up outside the intent lock, never permission to replay this local sample.
            RecordingQuickTiles.refreshCachedSnapshot(
                this, requestSystemRefresh = refreshTiles, periodicRefresh = periodicRefresh,
            )
            if (persistDurations) RecordingQuickTileStateCache.persistCurrentDurations(this, quickTileStateOwner)
        }
        return snapshot
    }

    private fun acceptQuickTileCommand(
        bufferSlot: BufferSlot,
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (serviceDestroying) return false
        val control = captureControlFence.snapshot()
        val tap = ++nextCaptureTap
        val stop = sampleCaptureStopTarget(bufferSlot)
        return try {
            captureCommands.submit(
                // onStartCommand already transferred the started lifetime to this exact Service.
                retainLifetime = {
                    if (quickTileCommandNeedsMicrophoneForeground(foregroundServiceTypes)) {
                        foregroundServiceTimedOut = false
                        val exporting = hasActiveExport()
                        promoteForeground(
                            foregroundServiceTypesForWork(listening = true, exporting = exporting),
                            exporting = exporting,
                        )
                    }
                    true
                },
                enqueue = { postCaptureCommandCompletion(it) },
                enqueueCommand = { postCaptureCommand(it, stop) },
                onIdle = { mainHandler.post { releaseCaptureCommandStartedLifetimeIfIdle() } },
                onRejected = {
                    RecordingQuickTileStateCache.markRuntimeUnavailable(this)
                    RecordingQuickTiles.refreshCachedSnapshot(this, requestSystemRefresh = true)
                },
            ) {
                recorderErrors.captureProcessCommand(::reportTerminalCaptureFailure) {
                    try {
                        when {
                            tap < latestAcceptedStopTap ->
                                publishQuickTileSnapshotOnAudioThread(refreshTiles = true)
                            stop == null || !stop.usesExactStop -> executeQuickTileCommandOnAudioThread(bufferSlot, control)
                            else -> {
                                executeCaptureStop(stop, bufferSlot, control, tap)
                                publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
                            }
                        }
                    } catch (error: Exception) {
                        Log.e(TAG, "Quick Settings capture command failed", error)
                        reportError(userFacingError(getString(R.string.recorder_state_persist_failed), error))
                        publishQuickTileSnapshotOnAudioThread(refreshTiles = true)
                    }
                }
            }
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to accept Quick Settings capture command", error)
            RecordingQuickTileStateCache.markRuntimeUnavailable(this)
            RecordingQuickTiles.refreshCachedSnapshot(this, requestSystemRefresh = true)
            false
        }
    }

    private fun executeQuickTileCommandOnAudioThread(
        bufferSlot: BufferSlot,
        control: Long,
    ) {
        check(audioHandler.looper == Looper.myLooper())
        synchronized(listeningIntentLock) {
            if (serviceDestroying || !captureStoresReady || !captureControlFence.mayApply(control)) return
            // Resolve and dispatch one action under the same durable authority. A failure can
            // advance the generation while pausing capture; it must never become a new toggle.
            val snapshot = buildRecordingTileSnapshotOnAudioThread()
            val acceptedCaptureBuffer = activeBufferSlot.takeIf {
                snapshot.commandGeneration == listeningCommandGeneration.get() &&
                    serviceHasHealthyListeningLifetime(
                        recorderState = state,
                        listeningIntentEnabled = durableListeningIntentEnabled,
                        foregroundStartBlocked = foregroundStartBlocked,
                        foregroundServiceTimedOut = foregroundServiceTimedOut,
                        persistenceFailureBlocked = persistenceFailureBlocked,
                    )
            }
            when (recordingTileQueuedClickAction(bufferSlot, snapshot, acceptedCaptureBuffer)) {
                RecordingTileClickAction.START -> enableListening(
                    bufferSlot, snapshot.commandGeneration, control,
                )
                RecordingTileClickAction.SWITCH -> selectCaptureBuffer(
                    bufferSlot, snapshot.commandGeneration, control,
                )
                RecordingTileClickAction.STOP -> disableListening(snapshot.commandGeneration, control)
                RecordingTileClickAction.NONE -> Unit
            }
        }
        publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
    }

    private fun releaseCaptureCommandStartedLifetimeIfIdle() {
        check(Looper.myLooper() == Looper.getMainLooper())
        // The last FIFO ticket need not belong to the newest delivered start. A keepalive that
        // arrives after this callback retries settlement below; an unrelated newer start is
        // still protected by stopSelfResult rather than being stopped with an unscoped stopSelf.
        releaseQuickTileStartedLifetimeIfIdle(captureCommandStartId)
    }

    private fun releaseQuickTileStartedLifetimeIfIdle(startId: Int) {
        // Pending UI and Quick Settings commands own lifetime until their FIFO tail completes.
        // Observe already-published intent; this main-thread arbiter must not wait for Clear I/O.
        if (captureCommands.isActive() || knownStopDrainOwner != null) return
        if (!quickTileStartedLifetimeMayStop(
                serviceDestroying = serviceDestroying,
                listeningIntentEnabled = durableListeningIntentEnabled,
                recorderState = state,
                captureInitializationPending = captureInitializationPending,
                foregroundStartBlocked = foregroundStartBlocked,
                foregroundServiceTimedOut = foregroundServiceTimedOut,
                persistenceFailureBlocked = persistenceFailureBlocked,
                exportActive = hasActiveExport(),
                bufferClearActive = hasActiveBufferClear(),
                settingsRuntimeActive = settingsRuntimeLifetime.isActive(),
                retentionActive = retentionMaintenanceState.isActive(),
            )
        ) {
            return
        }
        releaseStartedServiceIfCurrent(
            startId = startId,
            stopSelfResult = { stopSelfResult(it) },
            stopForeground = { stopForegroundTracked() },
        )
    }

    private fun confirmBootCaptureFromPacket(input: CaptureIoCoordinator.Input, packet: CapturePcmRing.Packet) {
        val id = packet.lease.identity
        if (packet.byteCount <= 0 || !bootCaptureIsCurrent(id.commandGeneration, id.continuityGeneration, input)) return
        val helper = bootCaptureConfirmation?.takeIf { it.active }
        val reminderOnly = helper == null
        val confirmation = helper ?: noticeConfirmationFor(id, packet.endedAtNanos) ?: return
        if (!confirmation.accepts(id.commandGeneration, id.continuityGeneration, packet.endedAtNanos, packet.byteCount) ||
            !bootProofOwnerIsCurrent(confirmation, reminderOnly)) return

        if (input.record.supportsClientSilencing) {
            confirmation.checkMicrophonePolicy(
                inputEpoch = id.inputEpoch,
                readStartedAtNanos = id.startedAtNanos,
                postToWriter = { audioHandler.post(it) },
                sample = {
                    if (!bootProofOwnerIsCurrent(confirmation, reminderOnly) ||
                        !bootCaptureIsCurrent(id.commandGeneration, id.continuityGeneration, input)) null
                    else try { input.record.isClientSilenced() }
                    catch (error: Exception) {
                        Log.w(TAG, "Unable to query microphone policy for boot confirmation", error)
                        null
                    }
                },
                confirmed = { finishBootCaptureConfirmation(confirmation, reminderOnly, input, id) },
            )
        } else finishBootCaptureConfirmation(confirmation, reminderOnly, input, id)
    }

    private fun noticeConfirmationFor(id: CaptureReadIdentity, readEndedAtNanos: Long): BootCaptureConfirmation? {
        if (!BootResumeNotification.needsCaptureProof) return null
        val current = bootNoticeConfirmation
        if (current != null && bootNoticeInputEpoch == id.inputEpoch &&
            current.commandGeneration == id.commandGeneration && current.continuityGeneration == id.continuityGeneration) return current
        retireBootNoticeConfirmation()
        // The reminder has no UI deadline. Use a bounded attempt until another exact
        // capture owner or an ordered restoration callback provides new evidence.
        return BootCaptureConfirmation(readEndedAtNanos, remainingPolicyOpenings = 4) {}.also {
            it.arm(id.commandGeneration, id.continuityGeneration)
            bootNoticeInputEpoch = id.inputEpoch
            bootNoticeConfirmation = it
        }
    }

    private fun retireBootNoticeConfirmation() {
        bootNoticeConfirmation?.close()
        bootNoticeConfirmation = null
    }

    private fun bootProofOwnerIsCurrent(confirmation: BootCaptureConfirmation, reminderOnly: Boolean): Boolean =
        confirmation.active && if (reminderOnly) {
            bootNoticeConfirmation === confirmation && bootCaptureConfirmation?.active != true &&
                BootResumeNotification.needsCaptureProof
        } else bootCaptureConfirmation === confirmation && appUiForeground

    private fun finishBootCaptureConfirmation(
        confirmation: BootCaptureConfirmation,
        reminderOnly: Boolean,
        input: CaptureIoCoordinator.Input,
        id: CaptureReadIdentity,
    ) {
        if (!bootCaptureIsCurrent(id.commandGeneration, id.continuityGeneration, input) ||
            !bootProofOwnerIsCurrent(confirmation, reminderOnly)) return
        BootResumeNotification.dismiss(this)
        if (reminderOnly) {
            retireBootNoticeConfirmation()
            return
        }
        bootCaptureConfirmation = null
        if (!mainHandler.post {
            val current = appUiForeground && bootCaptureIsCurrent(id.commandGeneration, id.continuityGeneration, input)
            if (current && confirmation.active) Log.i("BootResumeActivity",
                "pcm-confirmed generation=${id.commandGeneration} continuity=${id.continuityGeneration}")
            confirmation.deliver(current)
        }) confirmation.close()
    }

    private fun bootCaptureIsCurrent(command: Long, continuity: Long, input: CaptureIoCoordinator.Input): Boolean =
        // Main-thread acknowledgement must never wait for a recorder preference commit/rollback.
        // These runtime fields are volatile; monotonic generations reject a superseded snapshot.
        !serviceDestroying && !persistenceFailureBlocked && !foregroundStartBlocked && state == STATE_LISTENING &&
            durableCaptureIntentAuthorityValid && durableListeningIntentEnabled &&
            captureIo.currentInput() === input && audioRecord === input.record &&
            foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0 &&
            command == listeningCommandGeneration.get() && continuity == captureContinuityGeneration.get()

    internal fun confirmBootResumeCapture(afterNanos: Long,
        confirmed: () -> Unit): java.io.Closeable {
        val admissionGeneration = foregroundAdmissionGeneration.get()
        val confirmation = BootCaptureConfirmation(afterNanos) {
            if (admissionGeneration == foregroundAdmissionGeneration.get()) confirmed()
        }
        if (serviceDestroying || !audioHandler.post {
            val mayConfirm = synchronized(listeningIntentLock) {
                val allowed = confirmation.active && !serviceDestroying && appUiForeground &&
                    durableCaptureIntentAuthorityValid && durableListeningIntentEnabled &&
                    admissionGeneration == foregroundAdmissionGeneration.get()
                if (allowed) confirmation.arm(listeningCommandGeneration.get(), captureContinuityGeneration.get())
                allowed
            }
            if (!mayConfirm) {
                confirmation.close()
                return@post
            }
            retireBootNoticeConfirmation()
            bootCaptureConfirmation?.close()
            bootCaptureConfirmation = confirmation
        }) confirmation.close()
        return java.io.Closeable {
            confirmation.close()
            audioHandler.post {
                if (bootCaptureConfirmation === confirmation) bootCaptureConfirmation = null
            }
        }
    }

    fun getState(callback: StateCallback) {
        if (!captureStoresReady && captureInitializationPending && !serviceDestroying) {
            mainHandler.post {
                when {
                    serviceDestroying -> deliverUnavailableState(callback)
                    captureStoresReady -> getState(callback)
                    captureInitializationPending -> callback.awaitingStorage()
                    else -> deliverUnavailableState(callback)
                }
            }
            return
        }
        if (!captureStoresReady || !serviceRuntimeReadMayExecute(serviceDestroying)) {
            postUnavailableState(callback)
            return
        }
        if (!audioHandler.post {
            // A binder caller can pass the pre-post check immediately before onDestroy()
            // queues terminal store close. Recheck on the serialized audio thread so a stale
            // state request cannot touch closed stores or report normal teardown as corruption.
            if (!serviceRuntimeReadMayExecute(serviceDestroying)) {
                postUnavailableState(callback)
                return@post
            }
            val commandGeneration = listeningCommandGeneration.get()
            try {
                val oneShotSeconds = availableBufferedDurationSeconds(BufferSlot.ONE_SHOT).toFloat()
                val oneShotBytes = availableBufferedSampleBytes(BufferSlot.ONE_SHOT)
                val loopingSeconds = availableBufferedDurationSeconds(BufferSlot.LOOPING).toFloat()
                val loopingBytes = availableBufferedSampleBytes(BufferSlot.LOOPING)
                val oneShotFull = oneShotBufferEnabled && oneShotAudioChunkStore.isFull()
                val listening = isLogicalListeningState(state, isListeningEnabled())
                val exporting = hasUiBlockingExport()
                val sampledExportGeneration = exportUiGeneration.get()
                val activeBuffer = activeBufferSlot
                val sampledOneShotEnabled = oneShotBufferEnabled
                val sampledLoopingEnabled = loopingBufferEnabled
                val sampledRetentionMode = configuredRetentionMode
                recorderStateReadErrorGate.readSucceeded()
                mainHandler.post {
                    if (!serviceRuntimeReadMayExecute(serviceDestroying)) {
                        deliverUnavailableState(callback)
                        return@post
                    }
                    if (commandGeneration != listeningCommandGeneration.get() ||
                        sampledExportGeneration != exportUiGeneration.get() || exporting != hasUiBlockingExport()) {
                        // Start/Stop and export acceptance/terminal can win while this snapshot
                        // is queued on main. Resample instead of replaying stale control state.
                        getState(callback)
                        return@post
                    }
                    callback.state(
                        commandGeneration,
                        listening,
                        activeBuffer,
                        oneShotSeconds,
                        oneShotBytes,
                        loopingSeconds,
                        loopingBytes,
                        sampledOneShotEnabled,
                        oneShotFull,
                        sampledLoopingEnabled,
                        sampledRetentionMode,
                        exporting,
                    )
                }
            } catch (error: Exception) {
                if (recorderStateReadErrorGate.shouldReportFailure(error)) {
                    reportPersistentStoreFailure("read recorder state", error)
                }
                postUnavailableState(callback)
            }
        }) {
            postUnavailableState(callback)
        }
    }

    private fun postUnavailableState(callback: StateCallback) {
        mainHandler.post { deliverUnavailableState(callback) }
    }

    private fun deliverUnavailableState(callback: StateCallback) {
        callback.state(
            listeningCommandGeneration.get(),
            false,
            activeBufferSlot,
            0f,
            0L,
            0f,
            0L,
            false,
            false,
            false,
            null,
            hasUiBlockingExport(),
        )
    }

    fun setAppUiForeground(owner: Any, foreground: Boolean) {
        val shouldRetry = synchronized(appUiForegroundOwners) {
            if (!serviceOwnerRegistrationMayApply(serviceDestroying, foreground)) return
            val wasForeground = appUiForeground
            val nowForeground = appUiForegroundOwners.update(owner, foreground)
            !wasForeground && nowForeground && !serviceDestroying
        }
        if (shouldRetry) {
            // A bind may have been created while keyguard/occlusion prevented microphone-FGS
            // eligibility. The existing binding survives that transition, so foregrounding the
            // actual app UI must retry the durable listening intent without requiring a rebind.
            retrySuspendedListeningIfUiForeground()
        }
    }

    fun setVisualizationCallback(callback: VisualizationCallback) {
        if (!serviceOwnerRegistrationMayApply(serviceDestroying, registering = true)) return
        val epoch = visualizationCallbacks.register(callback)?.epoch ?: return
        // Teardown can win between the pre-check and registry mutation. Revoke this exact stale
        // owner rather than repopulating a registry on a dying Service.
        if (serviceDestroying) {
            visualizationCallbacks.unregister(callback)
            return
        }
        if (!::audioHandler.isInitialized) return
        val accepted = postVisualizationReset(epoch, createAnalyzer = true)
        if (!accepted) {
            visualizationCallbacks.unregister(callback)
        }
    }

    fun clearVisualizationCallback(callback: VisualizationCallback) {
        if (!visualizationCallbacks.unregister(callback)) return
        val epoch = visualizationCallbacks.currentEpoch()
        if (serviceDestroying || !::audioHandler.isInitialized) return
        postVisualizationReset(epoch)
    }

    private fun clearAllVisualizationCallbacks() {
        visualizationCallbacks.clearAll()
        if (serviceDestroying || !::audioHandler.isInitialized) return
        postVisualizationReset(epoch = null)
    }

    // A stalled audio queue may outlive a UI lease. Carry only the epoch, since a
    // Registration holds the callback (and its UI owner) even after it is retired.
    private fun postVisualizationReset(epoch: Long?, createAnalyzer: Boolean = false): Boolean =
        audioHandler.post {
            if (!serviceDestroying && visualizationCallbacks.currentEpoch() == epoch) {
                resetVisualizationForEpoch(epoch, createAnalyzer)
            }
        }

    private fun resetVisualizationForEpoch(epoch: Long?, createAnalyzer: Boolean = false) {
        // A packet for this registration may have reached the audio owner before this reset was posted.
        if (epoch != null && visualizationAnalyzerEpoch == epoch) return
        val analyzer = if (createAnalyzer) visualizationAnalyzerForAudioOwner() else visualizationAnalyzer
        if (BuildConfig.RUST_VISUALIZATION && epoch == null && analyzer is RustVisualization) {
            // Drop both private direct buffers when the final lease goes away.
            visualizationAnalyzer = null
        } else {
            analyzer?.reset()
        }
        visualizationFaulted = false
        visualizationAnalyzerEpoch = epoch
    }

    private fun visualizationAnalyzerForAudioOwner(): VisualizationEngine =
        visualizationAnalyzer ?: (if (BuildConfig.RUST_VISUALIZATION) {
            try {
                RustVisualization()
            } catch (_: UnsatisfiedLinkError) {
                AudioVisualizationAnalyzer()
            }
        } else AudioVisualizationAnalyzer()).also { visualizationAnalyzer = it }

    private fun publishVisualization(array: ByteArray, offset: Int, count: Int,
        slot: BufferSlot, read: CaptureReadIdentity) {
        val registration = visualizationCallbacks.currentRegistration() ?: return
        if (!read.belongsToVisualizationEpoch(registration.epoch)) return
        resetVisualizationForEpoch(read.visualizationEpoch)
        if (visualizationFaulted) return
        // The capture read itself is display-rate while the visualizer is attached. Analyze every
        // completed read: a second coarse throttle only adds input-to-pixel latency and can skip
        // short transients entirely.
        val frame = try {
            visualizationAnalyzerForAudioOwner().analyze(
                array = array,
                offset = offset,
                count = count,
                sampleFormat = pcmSampleFormat,
                channelCount = channelMode.channelCount,
                sampleRate = sampleRate,
                silenceSuppressed = silenceGateConfig.enabled && silenceGateSlot == slot &&
                    silenceGateEpoch == read.continuityGeneration && silenceGateStream?.suppressingSilence == true,
                bufferSlot = slot,
                captureCommandGeneration = read.commandGeneration,
                captureContinuityGeneration = read.continuityGeneration,
            )
        } catch (error: Exception) {
            visualizationFaulted = true
            Log.w(TAG, "Audio visualization disabled until the UI reconnects", error)
            RecordingIncidentStore.recordUnexpectedErrorInBackground(
                this,
                "Audio visualization analysis",
                error,
            )
            return
        }
        if (!visualizationCallbacks.publish(registration, frame)) return
        if (visualizationDispatchScheduled.compareAndSet(false, true)) {
            mainHandler.post(visualizationDispatcher)
        }
    }

    private val visualizationDispatcher = object : Runnable {
        override fun run() {
            visualizationCallbacks.dispatchPending(deliverVisualizationFrame)

            visualizationDispatchScheduled.set(false)
            if (
                visualizationCallbacks.hasPending() &&
                visualizationDispatchScheduled.compareAndSet(false, true)
            ) {
                mainHandler.post(this)
            }
        }
    }

    fun getConfigurationSnapshot(): RecorderConfigurationSnapshot {
        return cachedConfigSnapshot ?: RecorderConfigurationSnapshot(
            format = ExportFormat.WAV,
            codec = ExportCodec.PCM_16,
            sampleFormat = PcmSampleFormat.PCM_16,
            sampleRate = PREFERRED_DEFAULT_SAMPLE_RATE,
            sourceMode = AudioSourceMode.defaultMode(),
            channelMode = ChannelMode.MONO,
            routeMode = InputRouteMode.AUTO,
        )
    }

    internal fun currentBufferClearStatus(): BufferClearStatus? = bufferClearStatus

    private fun hasActiveBufferClear(): Boolean = synchronized(bufferClearLock) {
        activeBufferClearOperation != null
    }

    private fun bufferClearOperationIsCurrent(operation: BufferClearOperation): Boolean =
        synchronized(bufferClearLock) { activeBufferClearOperation === operation }

    private fun ensureBufferClearForegroundLifetime(operation: BufferClearOperation): Boolean {
        if (serviceDestroying || !bufferClearOperationIsCurrent(operation)) return false
        foregroundServiceTimedOut = false
        return try {
            if (foregroundServiceTypes == 0) {
                requireServiceStarted {
                    startForegroundService(
                        Intent(this, javaClass).setAction(ACTION_BUFFER_CLEAR_KEEPALIVE),
                    )
                }
            }
            if (clearShouldRefreshDataSyncNotification(
                    foregroundServiceTypes = foregroundServiceTypes,
                    exportActive = hasActiveExport(),
                )
            ) {
                promoteForeground(
                    foregroundServiceTypesForWork(
                        listening = false,
                        exporting = false,
                        clearing = true,
                    ),
                    exporting = false,
                    clearing = true,
                )
            }
            true
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to protect buffer Clear with a foreground service", error)
            reportError(userFacingError(getString(R.string.clear_buffer_failed), error))
            false
        }
    }

    fun startClearBuffer(bufferSlot: BufferSlot = BufferSlot.LOOPING): Long? {
        val control = captureControlFence.snapshot()
        val operation = synchronized(bufferClearLock) {
            if (bufferClearAdmissionClosed || !captureStoresReady || serviceDestroying ||
                !::bufferClearExecutor.isInitialized || activeBufferClearOperation != null
            ) {
                return@synchronized null
            }
            // Published state can conservatively reject the currently recording target. The
            // ordered audio preparation below owns authoritative eligibility and generation.
            if (durableListeningIntentEnabled && activeBufferSlot == bufferSlot) {
                return@synchronized null
            }
            BufferClearOperation(
                id = nextBufferClearOperationId.getAndIncrement(),
                bufferSlot = bufferSlot,
                tileClearToken = RecordingQuickTileStateCache.beginBufferClear(quickTileStateOwner, bufferSlot)
                    ?: return@synchronized null,
            ).also { accepted ->
                activeBufferClearOperation = accepted
                bufferClearStatus = BufferClearStatus(
                    operationId = accepted.id,
                    bufferSlot = bufferSlot,
                    phase = BufferClearPhase.STARTING,
                )
            }
        } ?: return null

        if (!ensureBufferClearForegroundLifetime(operation)) {
            finishBufferClearOperation(
                operation = operation,
                phase = BufferClearPhase.FAILED,
                totalBytes = 0L,
                remainingBytes = 0L,
                totalChunks = 0,
                remainingChunks = 0,
            )
            return null
        }

        val preparation = FutureTask<Long?> {
            synchronized(listeningIntentLock) {
                if (operation.cancelRequested.get() || serviceDestroying || !captureStoresReady ||
                    !bufferClearOperationIsCurrent(operation) || !captureControlFence.mayApply(control)
                ) return@synchronized null
                val generation = listeningCommandGeneration.get()
                fun stillEligible(): Boolean = !operation.cancelRequested.get() && !serviceDestroying &&
                    captureStoresReady && bufferClearOperationIsCurrent(operation) &&
                    captureControlFence.mayApply(control) && clearBufferCommandMayExecute(
                        requestedBuffer = bufferSlot,
                        activeBuffer = activeBufferSlot,
                        listeningIntentEnabled = isListeningEnabled(),
                        acceptedGeneration = generation,
                        currentGeneration = listeningCommandGeneration.get(),
                    )
                if (!stillEligible()) return@synchronized null
                if (silenceGateSlot == bufferSlot) {
                    // The capture fence drains native packets, but their partial gate window
                    // still owns this destination. Deliver it before destructive retirement.
                    if (persistenceFailureBlocked || !durableCaptureIntentAuthorityValid) {
                        throw IOException("Held capture audio has no healthy authority for buffer Clear")
                    }
                    val interruptedEpoch = persistenceInterruptedCaptureEpoch
                    try { finishSilenceGate() }
                    catch (error: Exception) {
                        try { pauseListeningAfterPersistenceFailure("settle held audio before buffer Clear", error) }
                        catch (reportingError: Throwable) {
                            if (reportingError !== error) error.addSuppressed(reportingError)
                        }
                        throw error
                    }
                    if (persistenceFailureBlocked || persistenceInterruptedCaptureEpoch != interruptedEpoch ||
                        !durableCaptureIntentAuthorityValid) {
                        throw IOException("Unable to settle held capture audio before buffer Clear")
                    }
                }
                generation.takeIf { stillEligible() }
            }
        }
        return try {
            synchronized(bufferClearLock) {
                if (bufferClearAdmissionClosed || activeBufferClearOperation !== operation) {
                    throw RejectedExecutionException("Buffer Clear admission is closed")
                }
                // Admit the actual worker and its ordered preparation together. Earlier Stop
                // persistence settles first; later queued capture commands cannot be absorbed
                // into Clear's generation. No nested executor submission can fail at teardown.
                bufferClearExecutor.execute { runBufferClear(operation, preparation) }
                if (!postCaptureRunnable(preparation, onRejected = {
                    preparation.cancel(false)
                    finishBufferClearOperation(operation, BufferClearPhase.FAILED, 0L, 0L, 0, 0)
                })) {
                    throw RejectedExecutionException("Buffer Clear preparation was rejected")
                }
            }
            operation.id
        } catch (error: RejectedExecutionException) {
            preparation.cancel(false)
            finishBufferClearOperation(
                operation = operation,
                phase = BufferClearPhase.FAILED,
                totalBytes = 0L,
                remainingBytes = 0L,
                totalChunks = 0,
                remainingChunks = 0,
            )
            if (!serviceDestroying) {
                reportPersistentStoreFailure("start clear history", error)
                if (!appUiForeground) {
                    AppFeedbackCenter.post(actionableErrorMessage(this@ReverbService, getString(R.string.clear_buffer_failed), error), FeedbackTone.ERROR)
                }
            }
            null
        }
    }

    fun cancelBufferClear(operationId: Long): Boolean = requestBufferClearCancellation(
        operationId = operationId,
        reportFailure = false,
        requireOpenAdmission = true,
    )

    private fun requestBufferClearCancellation(
        operationId: Long? = null,
        reportFailure: Boolean,
        requireOpenAdmission: Boolean = false,
    ): Boolean = requestCurrentBufferClearCancellation(
        admissionLock = bufferClearLock,
        // onDestroy closes this short owner before waiting for the durability-held intent lock.
        // Accepted user Cancel is neutral; a stale request after that boundary cannot relabel it.
        admissionClosed = {
            requireOpenAdmission && (bufferClearAdmissionClosed || !serviceCommandMayQueue(serviceDestroying))
        },
        currentOperation = { activeBufferClearOperation },
        matches = { operation -> operationId == null || operation.id == operationId },
        request = { operation ->
            if (reportFailure) operation.cancellationReportsFailure.set(true)
            operation.cancelRequested.set(true)
            bufferClearStatus = bufferClearStatus
                ?.takeIf { it.operationId == operation.id }
                ?.copy(phase = BufferClearPhase.CANCELLING)
        },
    )

    private fun cancelActiveBufferClearForTeardown(): Boolean = synchronized(bufferClearLock) {
        val operation = activeBufferClearOperation ?: return@synchronized false
        val reportFailure = bufferClearTeardownBeginsFailure(
            cancelRequested = operation.cancelRequested.get(),
            failureAlreadyRequested = operation.cancellationReportsFailure.get(),
        )
        if (reportFailure) operation.cancellationReportsFailure.set(true)
        operation.cancelRequested.set(true)
        bufferClearStatus = bufferClearStatus
            ?.takeIf { it.operationId == operation.id }
            ?.copy(phase = BufferClearPhase.CANCELLING)
        reportFailure
    }

    private fun bufferClearCancellationPhase(operation: BufferClearOperation): BufferClearPhase {
        // onDestroy publishes serviceDestroying before it can acquire bufferClearLock to mark
        // this operation as a failed cancellation. Read the user-cancel bit first: observing
        // teardown in that gap must still fail, while an already-requested user Cancel stays neutral.
        val cancelRequested = operation.cancelRequested.get()
        val reportFailure = operation.cancellationReportsFailure.get()
        return bufferClearCancellationTerminal(
            reportFailure = reportFailure,
            cancelRequested = cancelRequested,
            serviceDestroying = serviceDestroying,
        )
    }

    private fun runBufferClear(operation: BufferClearOperation, preparation: FutureTask<Long?>) {
        val store = chunkStore(operation.bufferSlot)
        var totalBytes = 0L
        var totalChunks = 0
        try {
            if (operation.cancelRequested.get() || serviceDestroying) {
                finishBufferClearOperation(
                    operation = operation,
                    phase = bufferClearCancellationPhase(operation),
                    totalBytes = 0L,
                    remainingBytes = 0L,
                    totalChunks = 0,
                    remainingChunks = 0,
                )
                return
            }
            val acceptedGeneration = try {
                preparation.get()
            } catch (_: java.util.concurrent.CancellationException) {
                // The rejecting admission owns FAILED publication and releases this waiter.
                return
            }
            if (acceptedGeneration == null) {
                finishCancelledBufferClear(operation, totalBytes, totalChunks)
                return
            }
            val initial = synchronized(store) {
                store.peekSnapshot().also {
                    if (it == null) RecordingQuickTileStateCache.recordBufferCleared(this, operation.tileClearToken)
                }
            }
            totalBytes = initial?.filledBytes ?: 0L
            totalChunks = initial?.chunkCount ?: 0
            updateBufferClearStatus(
                operation = operation,
                phase = if (operation.cancelRequested.get()) {
                    BufferClearPhase.CANCELLING
                } else {
                    BufferClearPhase.RUNNING
                },
                totalBytes = totalBytes,
                remainingBytes = totalBytes,
                totalChunks = totalChunks,
                remainingChunks = totalChunks,
            )
            if (initial == null) {
                finishBufferClearOperation(
                    operation = operation,
                    phase = BufferClearPhase.COMPLETED,
                    totalBytes = 0L,
                    remainingBytes = 0L,
                    totalChunks = 0,
                    remainingChunks = 0,
                )
                return
            }

            while (true) {
                if (operation.cancelRequested.get() || serviceDestroying) {
                    finishCancelledBufferClear(operation, totalBytes, totalChunks)
                    return
                }

                val step = synchronized(listeningIntentLock) {
                    if (!bufferClearCanContinue(
                            cancelRequested = operation.cancelRequested.get(),
                            serviceDestroying = serviceDestroying,
                            requestedBuffer = operation.bufferSlot,
                            activeBuffer = activeBufferSlot,
                            listeningIntentEnabled = isListeningEnabled(),
                            acceptedGeneration = acceptedGeneration,
                            currentGeneration = listeningCommandGeneration.get(),
                        )
                    ) {
                        null
                    } else {
                        // Keep physical completion and its cache fence ahead of store close/handoff.
                        synchronized(store) {
                            store.clearOneChunk().also {
                                if (it.complete) RecordingQuickTileStateCache.recordBufferCleared(this, operation.tileClearToken)
                            }
                        }
                    }
                }

                if (step == null) {
                    finishCancelledBufferClear(operation, totalBytes, totalChunks)
                    return
                }

                val phase = if (operation.cancelRequested.get()) {
                    BufferClearPhase.CANCELLING
                } else {
                    BufferClearPhase.RUNNING
                }
                updateBufferClearStatus(
                    operation = operation,
                    phase = phase,
                    totalBytes = totalBytes,
                    remainingBytes = step.remainingPayloadBytes,
                    totalChunks = totalChunks,
                    remainingChunks = step.remainingChunkCount,
                )
                if (step.complete) {
                    finishBufferClearOperation(
                        operation = operation,
                        phase = BufferClearPhase.COMPLETED,
                        totalBytes = totalBytes,
                        remainingBytes = 0L,
                        totalChunks = totalChunks,
                        remainingChunks = 0,
                    )
                    return
                }
            }
        } catch (error: Exception) {
            // Cancel/teardown flags are observed between retirement steps. Once a step has
            // started, an exception from that step is a storage failure even if cancellation
            // arrived while it was in flight; never relabel a failed destructive step as neutral.
            finishBufferClearOperation(
                operation = operation,
                phase = bufferClearTerminalAfterStepFailure(),
                totalBytes = totalBytes,
                remainingBytes = currentBufferClearRemainingBytes(operation, totalBytes),
                totalChunks = totalChunks,
                remainingChunks = currentBufferClearRemainingChunks(operation, totalChunks),
            )
            reportPersistentStoreFailure("clear history", error)
            if (!appUiForeground) {
                AppFeedbackCenter.post(actionableErrorMessage(this@ReverbService, getString(R.string.clear_buffer_failed), error), FeedbackTone.ERROR)
            }
        }
    }

    private fun scheduleRetentionMaintenanceIfNeeded() {
        if (serviceDestroying || !::audioHandler.isInitialized) return
        if (Looper.myLooper() != audioHandler.looper) {
            // This is a hint to inspect current stores on their owner. It has no PCM
            // prefix to fence and must remain deliverable when all control tickets are in use.
            if (retentionObservationPosted.compareAndSet(false, true) && !audioHandler.post(retentionObservation)) {
                retentionObservationPosted.set(false)
                // Preserve the capture coordinator's writer-dispatch failure handling.
                if (!serviceDestroying) postCaptureWork { scheduleRetentionMaintenanceIfNeeded() }
            }
            return
        }
        if (!captureStoresAdmitted || !retentionMaintenanceMayRun(serviceDestroying, foregroundServiceTimedOut) ||
            !::bufferClearExecutor.isInitialized
        ) {
            return
        }
        val passId = observeRetentionMaintenancePass(
            state = retentionMaintenanceState,
            observe = {
                loopingAudioChunkStore.retentionMaintenanceNeeded() ||
                    oneShotAudioChunkStore.retentionMaintenanceNeeded()
            },
            onFailure = { error ->
                pauseListeningAfterPersistenceFailure("inspect retention maintenance", error)
            },
        ) ?: return
        admitRetentionMaintenancePass(passId)
    }

    private fun enqueueRetentionMaintenancePass() {
        if (!retentionMaintenanceMayRun(serviceDestroying, foregroundServiceTimedOut)) {
            retentionMaintenanceState.clear()
            return
        }
        val passId = retentionMaintenanceState.claimActiveRetry() ?: return
        admitRetentionMaintenancePass(passId)
    }

    private fun admitRetentionMaintenancePass(passId: Long) {
        admitRetentionPassOnMain(
            state = retentionMaintenanceState,
            passId = passId,
            post = { mainHandler.post(it) },
            mayRun = { retentionMaintenanceMayRun(serviceDestroying, foregroundServiceTimedOut) },
            protect = ::ensureRetentionMaintenanceOnlyForegroundIfNeeded,
            submit = ::submitClaimedRetentionMaintenancePass,
            rejected = {
                mainHandler.post { if (!serviceDestroying) requestServiceStopWhenExportIdle() }
            },
        )
    }

    private fun submitClaimedRetentionMaintenancePass(passId: Long) {
        try {
            bufferClearExecutor.execute { runRetentionMaintenancePass(passId) }
        } catch (error: RejectedExecutionException) {
            failRetentionMaintenancePass(passId, "schedule retention maintenance", error)
        }
    }

    private fun failRetentionMaintenancePass(passId: Long, operation: String, error: Exception) {
        // Configuration/rearm and the resulting capture pause share the audio owner. Do not let
        // a worker latch an old failure, then pause capture after a newer configuration succeeds.
        if (Looper.myLooper() != audioHandler.looper) {
            val retireRejectedPass = {
                if (retentionMaintenanceState.cancelPass(passId)) {
                    mainHandler.post { if (!serviceDestroying) requestServiceStopWhenExportIdle() }
                }
                Unit
            }
            if (!postCaptureWork(pauseInput = true, onRejected = retireRejectedPass) post@ {
                    failRetentionMaintenancePass(passId, operation, error)
                }) {
                // Teardown owns a closed audio queue; retire only this terminal worker ticket.
                if (retentionMaintenanceState.cancelPass(passId)) {
                    mainHandler.post { if (!serviceDestroying) requestServiceStopWhenExportIdle() }
                }
            }
            return
        }
        settleFailedRetentionPass(
            state = retentionMaintenanceState,
            passId = passId,
            onFailure = {
                if (!serviceDestroying) pauseListeningAfterPersistenceFailure(operation, error)
            },
            onSuperseded = {
                // A successful configuration overtook this old pass's terminal callback.
                // Its fresh pass rechecks the stores without pausing newer capture intent.
                Log.w(TAG, "Retention failure superseded by successful configuration: $operation", error)
                enqueueRetentionMaintenancePass()
            },
            onAlreadyBlocked = {
                mainHandler.post { if (!serviceDestroying) requestServiceStopWhenExportIdle() }
            },
        )
    }

    private fun runRetentionMaintenancePass(passId: Long) {
        if (!retentionMaintenanceState.ownsPass(passId)) return
        if (!retentionMaintenanceMayRun(serviceDestroying, foregroundServiceTimedOut)) {
            retentionMaintenanceState.cancelPass(passId)
            return
        }
        var needsMore = false
        var blocked = false
        var waitsOnlyForLeases = false
        try {
            val loopingStep = loopingAudioChunkStore.performRetentionMaintenanceStep()
            val oneShotStep = oneShotAudioChunkStore.performRetentionMaintenanceStep()
            needsMore = loopingStep.needsMore || oneShotStep.needsMore
            blocked = loopingStep.blocked || oneShotStep.blocked
            waitsOnlyForLeases = retentionPassWaitsOnlyForLeases(loopingStep, oneShotStep)
        } catch (error: Exception) {
            failRetentionMaintenancePass(passId, "apply retention maintenance", error)
            return
        }

        if (!retentionMaintenanceMayRun(serviceDestroying, foregroundServiceTimedOut)) {
            retentionMaintenanceState.cancelPass(passId)
            return
        }
        val completion = retentionMaintenanceState.settlePass(passId, needsMore) {
            // Read capture state at settlement. Start configures and wakes maintenance before
            // opening the microphone; ongoing capture retains its existing retry cadence.
            waitsOnlyForLeases && state != STATE_LISTENING
        }
        if (completion == RetentionPassCompletion.STALE) {
            // Terminal clear or a newer claim superseded this worker while its durability step
            // was in flight. Never let this stale result reschedule work or revoke newer ownership.
            mainHandler.post {
                if (!serviceDestroying) requestServiceStopWhenExportIdle()
            }
            return
        }
        if (completion == RetentionPassCompletion.WAIT_FOR_LEASE) return
        if (needsMore && retentionMaintenanceState.isActive()) {
            if (blocked) {
                mainHandler.postDelayed(
                    { enqueueRetentionMaintenancePass() },
                    RETENTION_MAINTENANCE_BLOCKED_RETRY_MILLIS,
                )
            } else {
                enqueueRetentionMaintenancePass()
            }
            return
        }

        if (serviceDestroying) return

        // A capture append can cross the limit after the pass releases scheduler ownership.
        // Re-observe both stores so that exact completion boundary cannot lose a wake-up.
        scheduleRetentionMaintenanceIfNeeded()
        if (!retentionMaintenanceState.isActive()) {
            mainHandler.post {
                if (!serviceDestroying && state != STATE_LISTENING) {
                    requestServiceStopWhenExportIdle()
                }
            }
        }
    }

    private fun currentBufferClearRemainingBytes(operation: BufferClearOperation, fallback: Long): Long =
        bufferClearStatus
            ?.takeIf { it.operationId == operation.id }
            ?.remainingBytes
            ?: fallback

    private fun currentBufferClearRemainingChunks(operation: BufferClearOperation, fallback: Int): Int =
        bufferClearStatus
            ?.takeIf { it.operationId == operation.id }
            ?.remainingChunks
            ?: fallback

    private fun BufferClearOperation.status(
        phase: BufferClearPhase,
        totalBytes: Long,
        remainingBytes: Long,
        totalChunks: Int,
        remainingChunks: Int,
    ) = BufferClearStatus(
        operationId = id,
        bufferSlot = bufferSlot,
        phase = phase,
        totalBytes = totalBytes.coerceAtLeast(0L),
        remainingBytes = remainingBytes.coerceAtLeast(0L),
        totalChunks = totalChunks.coerceAtLeast(0),
        remainingChunks = remainingChunks.coerceAtLeast(0),
    )

    private fun finishCancelledBufferClear(
        operation: BufferClearOperation,
        totalBytes: Long,
        totalChunks: Int,
    ) = finishBufferClearOperation(
        operation = operation,
        phase = bufferClearCancellationPhase(operation),
        totalBytes = totalBytes,
        remainingBytes = currentBufferClearRemainingBytes(operation, totalBytes),
        totalChunks = totalChunks,
        remainingChunks = currentBufferClearRemainingChunks(operation, totalChunks),
    )

    private fun updateBufferClearStatus(
        operation: BufferClearOperation,
        phase: BufferClearPhase,
        totalBytes: Long,
        remainingBytes: Long,
        totalChunks: Int,
        remainingChunks: Int,
    ) {
        synchronized(bufferClearLock) {
            if (activeBufferClearOperation !== operation) return
            bufferClearStatus = operation.status(
                bufferClearProgressPhase(phase, operation.cancelRequested.get()),
                totalBytes, remainingBytes, totalChunks, remainingChunks,
            )
        }
    }

    private fun finishBufferClearOperation(
        operation: BufferClearOperation,
        phase: BufferClearPhase,
        totalBytes: Long,
        remainingBytes: Long,
        totalChunks: Int,
        remainingChunks: Int,
    ) {
        val finished = synchronized(bufferClearLock) {
            if (activeBufferClearOperation !== operation) return@synchronized false
            bufferClearStatus = operation.status(
                phase, totalBytes, remainingBytes, totalChunks, remainingChunks,
            )
            activeBufferClearOperation = null
            true
        }
        if (!finished) return
        if (phase != BufferClearPhase.COMPLETED) RecordingQuickTileStateCache.cancelBufferClear(operation.tileClearToken)
        // Completed or partially cancelled Clear can remove a parked lease boundary. Recheck
        // even when no storage work remains so that its retention lifetime can settle.
        scheduleRetentionMaintenanceIfNeeded()
        publishBufferClearTerminalState(operation, phase)
        refreshForegroundAfterBufferClear()
    }

    private fun publishBufferClearTerminalState(
        operation: BufferClearOperation,
        phase: BufferClearPhase,
    ) {
        if (serviceDestroying) {
            return
        }
        if (!::audioHandler.isInitialized) return
        audioHandler.post {
            if (serviceDestroying) {
                return@post
            }
            if (operation.bufferSlot == BufferSlot.ONE_SHOT) {
                syncOneShotFullQuickTileOnAudioThread()
                RecordingQuickTileStateCache.persistCurrentDurations(this, quickTileStateOwner)
            } else {
                publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
            }
        }
    }

    inner class BackgroundRecorderBinder : Binder() {
        val service: ReverbService
            get() = this@ReverbService
    }

    // Start callbacks only observe published intent; Clear may own its mutation lock during fsync.
    // Command commits and the shutdown durability barrier retain their existing lock ownership.
    private fun retainedCaptureStartMode(): Int = retainedCaptureServiceStartMode(
        durableListeningIntentEnabled, foregroundStartBlocked, foregroundServiceTimedOut, persistenceFailureBlocked,
    )

    @SuppressLint("InlinedApi")
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        BootResumeNotification.discoverExistingNotice(this)
        if (intent?.action == ACTION_QUICK_SAVE) {
            // Custom Quick Settings tiles carry their own buffer and remain independent of
            // the notification switch, including notification intents issued before an edit.
            if (!intent.hasExtra(EXTRA_QUICK_TILE_BUFFER_SLOT) && !getConfiguredQuickSaveEnabled(this)) {
                rejectQuickSaveRequest(getString(R.string.notification_save_disabled))
                return retainedCaptureStartMode()
            }
            val slot = if (intent.hasExtra(EXTRA_QUICK_TILE_BUFFER_SLOT)) {
                BufferSlot.fromStorageCode(intent.getIntExtra(EXTRA_QUICK_TILE_BUFFER_SLOT, -1))
            } else durableCaptureBufferSlot ?: activeBufferSlot
            if (slot != null) quickSave(slot, if (intent.hasExtra(EXTRA_QUICK_SAVE_SECONDS))
                intent.getIntExtra(EXTRA_QUICK_SAVE_SECONDS, -1) else getConfiguredQuickSaveSeconds(this))
            else rejectQuickSaveRequest(getString(R.string.recording_unavailable))
            return retainedCaptureStartMode()
        }
        if (intent?.action == ACTION_RECOMPRESS) {
            recompressRecording(intent.getStringExtra(EXTRA_RECORDING_ID).orEmpty(),
                intent.getStringExtra(EXTRA_RECORDING_IDENTITY).orEmpty(),
                intent.getIntExtra(EXTRA_FLAC_COMPRESSION, -1))
            return retainedCaptureStartMode()
        }
        if (intent?.action == ACTION_UI_CAPTURE_KEEPALIVE) {
            captureCommandStartId = startId
            // This intent carries no command, including after an instance replacement. Settle
            // both late matching and stale keepalives against all current owners; a shared last
            // ticket may already have completed before this started lifetime was delivered.
            releaseCaptureCommandStartedLifetimeIfIdle()
            // This may arrive while the worker owns a durable commit. Read the existing
            // volatile intent cache, never take its storage lock from this main callback.
            // A stale keepalive only preserves this instance's existing restart policy.
            return retainedCaptureServiceStartMode(
                durableListeningIntentEnabled,
                foregroundStartBlocked,
                foregroundServiceTimedOut,
                persistenceFailureBlocked,
            )
        }
        if (intent?.action == ACTION_APPLY_SETTINGS) {
            if (!queueUpdatedPreferences(startedLifetimeAlreadyOwned = true)) {
                requestServiceStopWhenExportIdle()
            }
            // This is a committed configuration reload, not a second capture-start command.
            // Cold capture restoration already belongs to onCreate's initialization continuation.
            // Stay off the durable intent monitor even when the Settings UI had no bound Service.
            return retainedCaptureStartMode()
        }
        // Every delivered start result updates Android's restart policy for this Service.
        // Short-lived work must preserve an existing healthy capture's sticky ownership.
        if (intent?.action == ACTION_SETTINGS_RUNTIME_KEEPALIVE) {
            if (!settingsRuntimeLifetime.isActive()) requestServiceStopWhenExportIdle()
            return retainedCaptureStartMode()
        }
        if (intent?.action == ACTION_EXPORT_KEEPALIVE) {
            if (!serviceDestroying && !foregroundServiceTimedOut && foregroundServiceTypes == 0) {
                try {
                    // Cold recovery owns its lifetime before asynchronous journal hydration.
                    promoteForeground(foregroundServiceTypesForWork(listening = false, exporting = true), exporting = true)
                } catch (error: RuntimeException) {
                    durableWorkGeneration.incrementAndGet()
                    foregroundServiceTimedOut = true
                    Log.w(TAG, "Unable to foreground recovered saves", error)
                    stopSelf()
                }
            }
            if (!hasActiveExport()) requestServiceStopWhenExportIdle()
            return retainedCaptureStartMode()
        }
        if (intent?.action == ACTION_BUFFER_CLEAR_KEEPALIVE) {
            if (!hasActiveBufferClear()) requestServiceStopWhenExportIdle()
            return retainedCaptureStartMode()
        }
        if (intent?.action == ACTION_RETENTION_MAINTENANCE_KEEPALIVE) {
            if (!retentionMaintenanceState.isActive()) requestServiceStopWhenExportIdle()
            return retainedCaptureStartMode()
        }
        if (intent?.action == ACTION_QUICK_TILE_COMMAND) {
            captureCommandStartId = startId
            val storageCode = if (intent.hasExtra(EXTRA_QUICK_TILE_BUFFER_SLOT)) {
                intent.getIntExtra(EXTRA_QUICK_TILE_BUFFER_SLOT, -1)
            } else {
                null
            }
            val bufferSlot = quickTileCommandBufferSlot(intent.action, storageCode)
            if (bufferSlot == null || !acceptQuickTileCommand(bufferSlot)) {
                releaseCaptureCommandStartedLifetimeIfIdle()
            }
            return retainedCaptureStartMode()
        }
        val debugActionRunsStopped = debugCommandRunsWithoutListening(
            action = intent?.action,
            debuggable = isDebuggableBuild(),
        )
        if (debugActionRunsStopped) {
            // Debug QA commands are intentionally usable against a stopped recorder. They queue
            // behind onCreate's audio-thread initialization and retain this started lifetime until
            // the command starts any export work or reaches terminal.
            handleDebugCommand(intent)
            return START_NOT_STICKY
        }
        if (isDebuggableBuild() && intent?.action == ACTION_DEBUG_ENABLE_LISTENING && !isListeningEnabled()) {
            setListeningEnabled(true)
        }
        // A normal capture start may arrive after a later tap has begun a durable Stop.
        // Observe published intent without its filesystem-held monitor; platform foreground
        // admission stays synchronous, while logical capture adoption stays on the audio owner.
        captureCommandStartId = startId
        val listeningEnabled = durableListeningIntentEnabled
        val generation = listeningCommandGeneration.get()
        if (listeningEnabled && (foregroundServiceTimedOut || foregroundStartBlocked || persistenceFailureBlocked)) {
            requestServiceStopWhenExportIdle()
            return START_NOT_STICKY
        }
        if (listeningEnabled) {
            val attempt = newForegroundCaptureAttempt(generation)
            try {
                val exporting = hasActiveExport()
                promoteForeground(
                    foregroundServiceTypesForWork(listening = true, exporting = exporting),
                    exporting = exporting,
                )
            } catch (error: RuntimeException) {
                Log.e(TAG, "Unable to enter microphone foreground state", error)
                postCaptureWork post@ {
                    pauseListeningAfterForegroundStartFailure(attempt, error)
                }
                return START_NOT_STICKY
            }
            if (!postCaptureWork(pauseInput = true) post@ { startCaptureAfterForegroundAdmissionOnAudioThread(attempt) }) {
                requestServiceStopWhenExportIdle()
                return START_NOT_STICKY
            }
        } else {
            requestServiceStopWhenExportIdle()
            return START_NOT_STICKY
        }
        handleDebugCommand(intent)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        postCaptureWork(failCaptureOnFull = false, rejectIfDeferredPause = true) {
            if (!serviceDestroying && captureStoresAdmitted) checkpointAudioStores("task-removed checkpoint")
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        durableWorkGeneration.incrementAndGet()
        foregroundServiceTimedOut = true
        // Stop accepting in-flight PCM before any incident/journal I/O. A type transition can
        // race this callback; preserve durable user intent so a foreground bind can retry.
        synchronized(listeningIntentLock) {
            if (state == STATE_LISTENING && durableListeningIntentEnabled) {
                listeningCommandGeneration.incrementAndGet()
                captureContinuityGeneration.incrementAndGet()
                state = STATE_PAUSED
                publishCaptureIngress()
            }
            // The pending Stop reserves the marker through its accepted PCM prefix.
            if (pendingKnownCaptureStop == null) {
                RecordingIncidentStore.recordCaptureInterrupted(
                    this,
                    "Foreground service timed out while capture was running",
                )
            }
        }
        val retentionMaintenanceWasActive = retentionMaintenanceState.isActive()
        if (retentionMaintenanceWasActive) retentionMaintenanceState.clear()
        if ((fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0) {
            Log.e(TAG, "Data-sync foreground-service timeout; preserving source audio and verified output")
            requestExportCancellation(
                reportFailure = true,
            )
            if (requestBufferClearCancellation(reportFailure = true) && !appUiForeground) {
                AppFeedbackCenter.post(getString(R.string.clear_buffer_failed) + " " + getString(R.string.failure_background_timeout), FeedbackTone.ERROR)
            }
            if (retentionMaintenanceWasActive) {
                AppFeedbackCenter.post(
                    getString(R.string.retention_update_failed) + " " + getString(R.string.failure_background_timeout),
                    FeedbackTone.ERROR,
                )
            }
        }
        // A newer Start may have superseded the Stop callback before this timeout revoked
        // the Start. Keep the drain fence even if stopSelf leaves this Service bound.
        postCaptureWork(pauseInput = true) {
            runTerminalStoreCleanup(
                seal = {
                    try {
                        sealActiveChunks()
                    } catch (error: Throwable) {
                        reportPendingKnownCaptureStopDrainFailure(error)
                        throw error
                    }
                },
                releaseInput = ::releaseAudioRecord,
                onFailure = { error ->
                    reportTerminalCaptureStoreFailure("seal after foreground timeout", error)
                },
            )
            publishQuickTileSnapshotOnAudioThread(refreshTiles = true, persistDurations = true)
        }
        stopForegroundTracked()
        stopSelf()
    }

    private fun foregroundNotificationContent(
        exporting: Boolean,
        clearing: Boolean,
        retaining: Boolean,
        recordingText: Int = R.string.quick_tile_recording,
    ): ForegroundNotificationContent {
        val contentText = when {
            clearing -> R.string.clearing_buffer
            retaining -> R.string.updating_buffer_retention
            exporting -> R.string.saving
            else -> recordingText
        }
        return ForegroundNotificationContent(getString(R.string.app_name), getString(contentText))
    }

    private fun recordingNotificationText(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return R.string.quick_tile_recording
        val policy = capturePolicyOwner ?: return R.string.recording_microphone_status_unavailable
        val silenced = policy.subscription.callbackSilenced
        if (capturePolicyOwner !== policy || !capturePolicyOwnerIsCurrent(policy.owner)) {
            return R.string.recording_microphone_status_unavailable
        }
        return when (silenced) {
            true -> R.string.recording_microphone_unavailable
            false -> R.string.quick_tile_recording
            null -> R.string.recording_microphone_status_unavailable
        }
    }

    private fun requestCapturePolicyNotificationRefresh() {
        if (serviceDestroying || !capturePolicyNotificationRefreshQueued.compareAndSet(false, true)) return
        if (!mainHandler.post(capturePolicyNotificationRefresh)) capturePolicyNotificationRefreshQueued.set(false)
    }

    @SuppressLint("MissingPermission") // The existing foreground notification retains the platform's visibility policy.
    private fun refreshCapturePolicyNotificationOnMain() {
        val publishedText = publishedRecordingNotificationText ?: return
        if (serviceDestroying || foregroundServiceTimedOut ||
            foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0
        ) return
        val recordingText = recordingNotificationText()
        if (publishedText == recordingText) return
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val content = foregroundNotificationContent(false, false, false, recordingText)
            manager.notify(
                FOREGROUND_NOTIFICATION_ID,
                buildNotification(false, false, false, content, onlyAlertOnce = true),
            )
            publishedRecordingNotificationText = recordingText
        } catch (error: RuntimeException) {
            Log.w(TAG, "Unable to update microphone status notification", error)
        }
    }

    private fun buildNotification(
        exporting: Boolean,
        clearing: Boolean,
        retaining: Boolean,
        content: ForegroundNotificationContent,
        onlyAlertOnce: Boolean = false,
    ): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, BACKGROUND_NOTIFICATION_CHANNEL_ID)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setSmallIcon(R.drawable.ic_notification_recording)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(onlyAlertOnce)
            .apply {
                if (!exporting && !clearing && !retaining && getConfiguredQuickSaveEnabled(this@ReverbService)) {
                    val saveIntent = Intent(this@ReverbService, ReverbService::class.java).setAction(ACTION_QUICK_SAVE)
                    val saveAction = PendingIntent.getForegroundService(this@ReverbService, 472, saveIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    addAction(R.drawable.ic_qs_quick_save, getString(R.string.quick_save), saveAction)
                }
            }
            .build()
    }

    private fun promoteForeground(
        types: Int,
        exporting: Boolean,
        clearing: Boolean = false,
        retaining: Boolean = false,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Foreground transitions belong to main" }
        check(!serviceDestroying) { "Recorder foreground owner was destroyed" }
        require(types != 0) { "Foreground service requires at least one active type" }
        val recordingText = if (exporting || clearing || retaining ||
            types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE == 0
        ) {
            null
        } else {
            recordingNotificationText()
        }
        publishedRecordingNotificationText = null
        foregroundPublication.publish(
            types = types,
            exporting = exporting,
            clearing = clearing,
            retaining = retaining,
            content = { foregroundNotificationContent(exporting, clearing, retaining,
                recordingText ?: R.string.quick_tile_recording) },
        ) { content ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    FOREGROUND_NOTIFICATION_ID,
                    buildNotification(exporting, clearing, retaining, content),
                    types,
                )
            } else {
                startForeground(
                    FOREGROUND_NOTIFICATION_ID,
                    buildNotification(exporting, clearing, retaining, content),
                )
            }
            foregroundServiceTypes = types
            publishedRecordingNotificationText = recordingText
        }
    }

    private fun stopForegroundTracked() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Foreground transitions belong to main" }
        foregroundPublication.invalidate()
        publishedRecordingNotificationText = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundServiceTypes = 0
    }

    fun consumePendingError(): String? = recorderErrors.consumePending()

    private fun reportError(message: String) {
        recorderErrors.report(message)
    }

    private fun reportTerminalCaptureFailure(message: String) {
        recorderErrors.reportTerminalCaptureFailure(message) {
            AppFeedbackCenter.post(it, FeedbackTone.ERROR)
        }
    }

    private fun reportPersistentStoreFailure(operation: String, error: Throwable) {
        recordPersistentStoreFailure(operation, error)
        reportError(userFacingError(getString(R.string.recorder_state_persist_failed), error))
    }

    private fun reportSaveFailureFeedback(operation: String, error: Throwable) {
        Log.e(TAG, "Persistent audio store $operation failed", error)
        reportError(userFacingError(getString(R.string.recorder_state_persist_failed), error))
    }

    private fun reportSaveCleanupFailure(operation: String, error: Throwable) {
        // Cleanup is independently owned and may fail after a verified Save has succeeded.
        reportUnexpectedRecordingOperationFailure(this, "Save cleanup: $operation", error)
        reportSaveFailureFeedback(operation, error)
    }

    private fun reportTerminalCaptureStoreFailure(operation: String, error: Throwable) {
        recordPersistentStoreFailure(operation, error)
        reportTerminalCaptureFailure(userFacingError(getString(R.string.recorder_state_persist_failed), error))
    }

    private fun recordPersistentStoreFailure(operation: String, error: Throwable) {
        Log.e(TAG, "Persistent audio store $operation failed", error)
        if (error !is IOException && error !is SecurityException) {
            RecordingIncidentStore.recordUnexpectedErrorInBackground(
                this,
                "Persistent audio store $operation",
                error,
            )
        }
    }

    private fun checkpointPersistentStore(operation: String) {
        checkpointAudioStores(operation)
    }

    private fun userFacingError(message: String, error: Throwable): String =
        actionableErrorMessage(this@ReverbService, message, error)

    internal open fun configurePersistentBuffer() = configurePersistentBuffer(onResolved = {})

    private fun configurePersistentBuffer(
        retentionPublication: RetentionRecoveryPublication? = null,
        onResolved: (RetentionConfiguration) -> Unit,
    ) {
        // A failed reconfiguration must not leave the previous mode looking authoritative to
        // Capture. This runs on the serialized audio thread; publish a mode again only after
        // both stores accept the resolved durable configuration below.
        configuredRetentionMode = null
        // hasData() below can be the first load. Keep abandoned retirements for the
        // existing maintenance worker while recovery restores the live timeline.
        loopingAudioChunkStore.enableDeferredRetentionCleanup()
        oneShotAudioChunkStore.enableDeferredRetentionCleanup()
        val configuration = withRetentionPersistenceLock {
            val historyExists = loopingAudioChunkStore.hasData() || oneShotAudioChunkStore.hasData()
            val prefs = getRecorderPreferences(this)
            val preferenceValues = readRetentionPreferenceValues(prefs)
            val recoveryRead = readRetentionRecovery(this, retentionPublication)
            val recovery = recoveryRead.configuration
            val primary = retentionConfigurationFromPreferences(
                values = preferenceValues,
                recoveryFallback = recovery,
                // Legacy installs predate the checksum. Trust digest-less preferences only when
                // the recovery journal is positively absent, never when it is corrupt/unreadable.
                allowLegacyWithoutDigest = legacyRetentionPreferencesAllowed(recoveryRead.state),
            )
            val resolved = resolveRetentionConfiguration(
                primary = primary,
                recovery = recovery,
                historyExists = historyExists,
            ) ?: throw IOException(
                "Retention configuration is unavailable; preserving existing buffered audio",
            )
            val resolvedConfiguration = resolved.configuration

            onResolved(resolvedConfiguration)

            val preferencesMatch = resolved.source == RetentionConfigurationSource.PREFERENCES &&
                retentionPreferenceDigestMatches(preferenceValues, resolvedConfiguration)
            val alreadyPublished = recoveryRead.matchesPublication && recovery == resolvedConfiguration &&
                preferencesMatch && preferenceValues.hasAllRetentionFields()
            // This is a write-ahead durability barrier. No retention limit that can retire audio
            // reaches either chunk store until its exact configuration is independently recoverable.
            if (!alreadyPublished && !writeRetentionRecoveryConfiguration(this, resolvedConfiguration)) {
                throw IOException("Unable to persist retention recovery configuration")
            }
            if (!preferencesMatch && !restoreRetentionConfigurationToPreferences(prefs, resolvedConfiguration)) {
                // The recovery journal is already durable, so this is not grounds to mutate or
                // discard history. Keep using the journal and surface the preference failure.
                reportError(getString(R.string.recorder_state_persist_failed))
            }
            resolvedConfiguration
        }

        val mode = configuration.mode
        val frameBytes = channelMode.channelCount * pcmSampleFormat.bytesPerSample
        val retentionValue = normalizeRetentionValue(
            mode,
            when (mode) {
                RetentionMode.SIZE -> configuration.loopingSizeBytes
                RetentionMode.TIME -> configuration.loopingSeconds
            },
            frameBytes,
        )
        loopingBufferEnabled = retentionValue > 0L
        loopingAudioChunkStore.configure(
            requestedRetentionMode = mode,
            requestedRetentionValue = retentionValue,
            requestedSampleRate = sampleRate,
            requestedChannelCount = channelMode.channelCount,
            sampleFormat = pcmSampleFormat,
            deferRetentionCleanup = true,
        )
        val oneShotRetentionValue = normalizeRetentionValue(
            mode,
            when (mode) {
                RetentionMode.SIZE -> configuration.oneShotSizeBytes
                RetentionMode.TIME -> configuration.oneShotSeconds
            },
            frameBytes,
        )
        oneShotBufferEnabled = oneShotRetentionValue > 0L
        oneShotAudioChunkStore.configure(
            requestedRetentionMode = mode,
            requestedRetentionValue = oneShotRetentionValue,
            requestedSampleRate = sampleRate,
            requestedChannelCount = channelMode.channelCount,
            sampleFormat = pcmSampleFormat,
            deferRetentionCleanup = true,
        )
        configuredRetentionMode = mode
        // Both stores accepted this complete configuration. Explicit Start reaches this same
        // boundary before microphone creation; failure cleanup never rearms maintenance.
        retentionMaintenanceState.rearmAfterConfiguration()
        scheduleRetentionMaintenanceIfNeeded()
        if (
            (loopingAudioChunkStore.hasData() || oneShotAudioChunkStore.hasData()) &&
            !isListeningEnabled() &&
            state == STATE_READY
        ) {
            state = STATE_PAUSED
        }
    }

    private fun flushAndPersistBeforeShutdown() {
        if (!::audioHandler.isInitialized) {
            runTerminalStoreCleanup(
                closeLoopingStore = loopingAudioChunkStore::close,
                closeOneShotStore = oneShotAudioChunkStore::close,
                onFailure = { error ->
                    reportTerminalCaptureStoreFailure("close stores during early shutdown", error)
                },
            )
            return
        }
        val waitForCompletion = captureStoresReady && shouldWaitForAudioThreadShutdown(
            recorderState = state,
            audioRecordPresent = audioRecord != null,
        )
        val waitResult = runOnAudioThreadAndWait(
            waitForCompletion = waitForCompletion,
            unblockAfterTimeout = {
                state = STATE_READY

                forceReleaseAudioRecordAfterShutdownTimeout()
            },
        ) {

            try { runTerminalStoreCleanup(
                // Keep the accepted gate tail's input/state owner until it has drained. New
                // reads and every public admission are already closed by serviceDestroying.
                seal = {
                    if (captureStoresAdmitted) sealActiveChunks() else completePendingKnownCaptureStopAfterSeal()
                },
                releaseInput = {
                    state = STATE_READY
                    releaseAudioRecord()
                },
                closeLoopingStore = loopingAudioChunkStore::close,
                closeOneShotStore = oneShotAudioChunkStore::close,
                onFailure = { error ->
                    reportPendingKnownCaptureStopDrainFailure(error)
                    reportTerminalCaptureStoreFailure("seal/close stores during shutdown", error)
                },
            ) } finally { knownStopDrainOwner?.let(::finishKnownStopDrain) }
        }
        if (shouldCloseAudioStoresOffThread(waitResult)) {
            // Rejection means store-close ownership never transferred to the audio thread.
            state = STATE_READY

            releaseAudioRecord()
            runTerminalStoreCleanup(
                closeLoopingStore = loopingAudioChunkStore::close,
                closeOneShotStore = oneShotAudioChunkStore::close,
                onFailure = { error ->
                    reportTerminalCaptureStoreFailure("close stores after rejected shutdown", error)
                },
            )
            knownStopDrainOwner?.let(::finishKnownStopDrain)
        }
    }

    private fun runOnAudioThreadAndWait(
        waitForCompletion: Boolean,
        unblockAfterTimeout: () -> Unit,
        block: () -> Unit,
    ): AudioThreadShutdownWaitResult {
        if (!::audioHandler.isInitialized) {
            block()
            return AudioThreadShutdownWaitResult.COMPLETED
        }
        if (Looper.myLooper() == audioHandler.looper) {
            return if (postCaptureWork(pauseInput = true, terminalClose = true, onRejected = block, work = block))
                AudioThreadShutdownWaitResult.QUEUED_PENDING else AudioThreadShutdownWaitResult.REJECTED
        }

        val latch = CountDownLatch(1)
        val terminalWork = {
            try { block() } finally { latch.countDown() }
        }
        val posted = postCaptureWork(pauseInput = true, terminalClose = true,
            onRejected = terminalWork, work = terminalWork)
        if (!posted) {
            Log.w(TAG, "Audio thread rejected shutdown work")
            return AudioThreadShutdownWaitResult.REJECTED
        }
        if (!waitForCompletion) return AudioThreadShutdownWaitResult.QUEUED_PENDING
        return try {
            if (latch.await(3, TimeUnit.SECONDS)) {
                AudioThreadShutdownWaitResult.COMPLETED
            } else {
                Log.w(TAG, "Timed out waiting for audio-thread shutdown work; unblocking capture")
                unblockAfterTimeout()
                if (latch.await(1, TimeUnit.SECONDS)) {
                    AudioThreadShutdownWaitResult.COMPLETED
                } else {
                    Log.w(TAG, "Audio-thread shutdown work is still pending after capture release")
                    AudioThreadShutdownWaitResult.QUEUED_PENDING
                }
            }
        } catch (_: InterruptedException) {
            unblockAfterTimeout()
            Thread.currentThread().interrupt()
            Log.w(TAG, "Interrupted while waiting for audio-thread shutdown work")
            AudioThreadShutdownWaitResult.QUEUED_PENDING
        }
    }

    private fun handleDebugCommand(intent: Intent?) {
        if (!isDebuggableBuild()) {
            return
        }
        val action = intent?.action ?: return
        if (!action.startsWith(DEBUG_ACTION_PREFIX)) {
            return
        }
        Log.d(TAG, "handleDebugCommand action=$action")

        val seconds = intent.getFloatExtra(EXTRA_DEBUG_SECONDS, 0f)
        postCaptureWork(pauseInput = true) post@ {
            if (serviceDestroying || !captureStoresReady) return@post
            try {
                when (action) {
                    ACTION_DEBUG_ENABLE_LISTENING -> Unit
                    ACTION_DEBUG_DISABLE_LISTENING -> mainHandler.post { disableListening() }
                    ACTION_DEBUG_CLEAR_BUFFER -> loopingAudioChunkStore.clear()
                    ACTION_DEBUG_INJECT_BUFFER -> injectDebugBuffer(seconds)
                    ACTION_DEBUG_FORCE_APP_STORAGE_EXPORTS -> {
                        check(setConfiguredExportTreeUri(this@ReverbService, null)) {
                            "Unable to persist app-storage export directory"
                        }
                        writeDebugReport("force-app-storage-exports")
                    }
                    ACTION_DEBUG_EXPORT_FULL -> exportDebug(FULL_BUFFER_SECONDS)
                    ACTION_DEBUG_EXPORT_SECONDS -> exportDebug(seconds)
                    ACTION_DEBUG_APPLY_SETTINGS -> applyConfiguredPreferencesOnAudioThread()
                    ACTION_DEBUG_CHECKPOINT -> checkpointAudioStores("debug checkpoint")
                    ACTION_DEBUG_LOG_STATE -> logDebugState()
                    ACTION_DEBUG_DUMP_REPORT -> writeDebugReport("manual-dump")
                }
                if (action == ACTION_DEBUG_APPLY_SETTINGS) {
                    writeDebugReport("apply-settings")
                }
            } catch (error: Exception) {
                Log.w(TAG, "Debug action failed: $action", error)
                reportPersistentStoreFailure("debug action $action", error)
                runCatching { writeDebugReport("debug-action:error:${error.javaClass.simpleName}") }
            } finally {
                if (action != ACTION_DEBUG_ENABLE_LISTENING && action != ACTION_DEBUG_DISABLE_LISTENING) {
                    mainHandler.post {
                        if (!isListeningEnabled()) requestServiceStopWhenExportIdle()
                    }
                }
            }
        }
    }

    private fun exportDebug(seconds: Float) {
        if (seconds <= 0f) {
            Log.w(TAG, "Debug export ignored; seconds=$seconds")
            return
        }
        if (!canExportBufferedAudio()) {
            Log.w(TAG, "Debug export ignored; state=$state")
            return
        }
        val bufferSlot = when {
            availableBufferedSampleBytes(BufferSlot.LOOPING) > 0L -> BufferSlot.LOOPING
            availableBufferedSampleBytes(BufferSlot.ONE_SHOT) > 0L -> BufferSlot.ONE_SHOT
            loopingBufferEnabled -> BufferSlot.LOOPING
            else -> BufferSlot.ONE_SHOT
        }
        Log.d(TAG, "exportDebug seconds=$seconds slot=$bufferSlot available=${availableBufferedSampleBytes(bufferSlot)}")
        mainHandler.post { dumpRecording(seconds, NotifyFileReceiver(applicationContext), "", bufferSlot) }
    }

    private fun injectDebugBuffer(seconds: Float) {
        if (!isDebuggableBuild() || seconds <= 0f) {
            Log.w(TAG, "injectDebugBuffer ignored seconds=$seconds state=$state")
            return
        }
        if (!hasWritableCaptureTarget()) {
            Log.w(TAG, "injectDebugBuffer ignored; no writable buffer")
            return
        }
        val logicalRetentionBytes = cachedRetentionSampleBytes
        val frameBytes = (channelMode.channelCount * pcmSampleFormat.bytesPerSample).coerceAtLeast(1).toLong()
        val totalBytes = alignDown((seconds * fillRate).toLong().coerceAtLeast(0L), frameBytes)
        val chunk = ByteArray(64 * 1024)
        var remaining = totalBytes
        while (remaining > 0L) {
            val count = alignDown(minOf(chunk.size.toLong(), remaining), frameBytes).toInt()
            if (count <= 0) break
            appendCapturedAudio(chunk, 0, count)
            remaining -= count.toLong()
            if (!hasWritableCaptureTarget()) break
        }
        if (state != STATE_LISTENING) {
            state = STATE_PAUSED
        }
        checkpointAudioStores("debug inject checkpoint")
        Log.d(
            TAG,
            "injectDebugBuffer seconds=$seconds logical=$logicalRetentionBytes " +
                "available=${availableBufferedSampleBytes()}",
        )
        writeDebugReport("inject-buffer-${seconds}s")
    }

    private fun logDebugState() {
        val persisted = loopingAudioChunkStore.peekSnapshot()
        val oneShot = oneShotAudioChunkStore.peekSnapshot()
        Log.d(
            TAG,
            "debug-state state=$state " +
                "sampleRate=$sampleRate channels=${channelMode.channelCount} codec=${outputCodec.legacyPrefValue} " +
                "format=${outputFormat.legacyPrefValue} logicalRetention=${cachedRetentionSampleBytes} " +
                "persistedFilled=${persisted?.filledBytes ?: 0} persistedDuration=${persisted?.durationSeconds ?: 0.0} " +
                "chunks=${persisted?.chunkCount ?: 0} oneShotFilled=${oneShot?.filledBytes ?: 0} " +
                "oneShotDuration=${oneShot?.durationSeconds ?: 0.0}",
        )
    }

    private fun writeDebugReport(reason: String) {
        val reportFile = resolveDebugReportFile()
        val persisted = loopingAudioChunkStore.peekSnapshot()
        val oneShot = oneShotAudioChunkStore.peekSnapshot()
        val status =
            buildString {
                append("reason=").append(reason)
                append(" state=").append(state)
                append(" sampleRate=").append(sampleRate)
                append(" channelCount=").append(channelMode.channelCount)
                append(" format=").append(outputFormat.legacyPrefValue)
                append(" codec=").append(outputCodec.legacyPrefValue)
                append(" persistedFilled=").append(persisted?.filledBytes ?: 0)
                append(" persistedDuration=").append(persisted?.durationSeconds ?: 0.0)
                append(" persistedChunks=").append(persisted?.chunkCount ?: 0)
                append(" persistedLastWrite=").append(persisted?.lastWriteAtMillis ?: 0)
                append(" oneShotFilled=").append(oneShot?.filledBytes ?: 0)
                append(" oneShotDuration=").append(oneShot?.durationSeconds ?: 0.0)
                append(" oneShotChunks=").append(oneShot?.chunkCount ?: 0)
                append(" exportDir=").append(describeConfiguredOutputDirectory(this@ReverbService))
            }
        reportFile.appendText(status + "\n---\n")
        Log.d(TAG, "writeDebugReport $status path=${reportFile.absolutePath}")
    }

    private fun resolveDebugReportFile(): File {
        val directory = getSavedRecordingsDirectory(this)
        ensureDirectoryEntryNoFollow(directory)
        return File(directory, DEBUG_REPORT_FILE_NAME)
    }

    private fun isDebuggableBuild(): Boolean = BuildConfig.DEBUG

    private fun createNotificationChannel() {
        ReverbNotificationChannels.ensure(this, ReverbNotificationChannel.BACKGROUND)
    }

    interface AudioFileReceiver {
        /** The selected PCM and save request have crossed their durable admission barrier. */
        fun saveQueued(jobId: String) = Unit

        fun fileReady(recording: RecordingEntity)

        fun fileFailed(message: String, error: Throwable? = null) = Unit

        fun fileCancelled() = Unit
    }

    enum class BufferSlot(val storageCode: Byte) {
        ONE_SHOT(0),
        LOOPING(1),
        ;

        companion object {
            fun fromStorageCode(value: Int): BufferSlot? =
                entries.firstOrNull { it.storageCode.toInt() == value }

            fun fromLegacyName(value: String?): BufferSlot? = entries.firstOrNull { it.name == value }
        }
    }

    class TimelineSnapshot internal constructor(
        private val lease: PersistentAudioChunkStore.RangeLease,
        private val onChildReleaseFailure: (Exception) -> Unit = {},
    ) : java.io.Closeable {
        val durationSeconds: Double
            get() = lease.durationSeconds

        internal val channelCount: Int
            get() = lease.maximumChannelCount()

        internal fun acquireRange(startSeconds: Double, endSeconds: Double): PersistentAudioChunkStore.RangeLease? =
            lease.acquireSubRange(startSeconds, endSeconds)

        internal fun <T> readShuttleSegments(
            start: Double, end: Double, read: (List<PersistentAudioChunkStore.Segment>) -> T,
        ): T? = lease.readShuttleSegments(start, end, read)

        internal fun releaseChildRangeBestEffort(child: PersistentAudioChunkStore.RangeLease?) {
            runCleanupReportingException(
                cleanup = { child?.close() },
                onFailure = onChildReleaseFailure,
            )
        }

        internal fun releaseBestEffort() {
            runCleanupReportingException(
                cleanup = lease::close,
                onFailure = onChildReleaseFailure,
            )
        }

        internal fun sampleWaveformEnvelopeProgressive(
            bucketCount: Int,
            probesPerBucket: Int,
            framesPerProbe: Int,
            onBucket: (bucketIndex: Int, magnitude: Float) -> Boolean,
        ): FloatArray = lease.sampleWaveformEnvelopeProgressive(
            bucketCount = bucketCount,
            probesPerBucket = probesPerBucket,
            framesPerProbe = framesPerProbe,
            onBucket = onBucket,
        )

        override fun close() {
            lease.close()
        }
    }

    interface StateCallback {
        /** Storage is still owned by initialization or accepted work from an earlier Service. */
        fun awaitingStorage() = Unit
        fun state(
            commandGeneration: Long,
            listeningEnabled: Boolean,
            activeBufferSlot: BufferSlot?,
            oneShotSeconds: Float,
            oneShotBytes: Long,
            loopingSeconds: Float,
            loopingBytes: Long,
            oneShotIsEnabled: Boolean,
            oneShotIsFull: Boolean,
            loopingIsEnabled: Boolean,
            retentionMode: RetentionMode?,
            exporting: Boolean,
        )
    }

    internal data class UiCaptureCommandResult(
        val bufferSlot: BufferSlot,
        val action: CaptureBlobTapAction,
        val command: ListeningCommandResult,
        val errorMessage: String? = null,
    )

    data class ListeningCommandResult(
        val accepted: Boolean,
        val generation: Long,
    )

    fun interface VisualizationCallback {
        fun frame(frame: VisualizationFrame)
    }

    data class VisualizationFrame(
        val activity: Float,
        val bins: FloatArray,
        val silenceSuppressed: Boolean = false,
        val bufferSlot: BufferSlot? = null,
        val captureCommandGeneration: Long = Long.MIN_VALUE,
        val captureContinuityGeneration: Long = Long.MIN_VALUE,
    ) {
        companion object {
            val EMPTY = VisualizationFrame(
                activity = 0f,
                bins = FloatArray(AudioVisualizationAnalyzer.OUTPUT_BINS),
            )
        }
    }

    data class RecorderConfigurationSnapshot(
        val format: ExportFormat,
        val codec: ExportCodec,
        val sampleFormat: PcmSampleFormat,
        val sampleRate: Int,
        val sourceMode: AudioSourceMode,
        val channelMode: ChannelMode,
        val routeMode: InputRouteMode,
        val flacCompression: Int = DEFAULT_FLAC_COMPRESSION,
    )

    private data class BufferClearOperation(
        val id: Long,
        val bufferSlot: BufferSlot,
        val tileClearToken: RecordingTileClearToken,
        val cancelRequested: AtomicBoolean = AtomicBoolean(false),
        val cancellationReportsFailure: AtomicBoolean = AtomicBoolean(false),
    )

    private data class OperationalConfig(
        val sourceMode: AudioSourceMode,
        val channelMode: ChannelMode,
        val routeMode: InputRouteMode,
        val sampleFormat: PcmSampleFormat,
        val sampleRate: Int,
    )

    private class DurableSaveOwner(
        val id: Long,
        val receiver: AudioFileReceiver,
        val generation: Long,
        var jobId: String? = null,
        var initialPublication: DurableSavePublicationReceipt? = null,
    ) {
        var failurePublication: DurableSavePublicationReceipt? = null
        val started = AtomicBoolean()
        val terminalDelivered = AtomicBoolean()
    }

    private data class ExportCancellationToken(
        val id: Long,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        // `started` flips as the callable begins. Until then, queued cancellation owns
        // lease cleanup; after that point the callable owns it.
        val started: AtomicBoolean = AtomicBoolean(false),
        // Cancellation owns the token only until verified final-name publication begins.
        // Once this flips, publication/final metadata owns completion and Cancel loses the race.
        val publicationStarted: AtomicBoolean = AtomicBoolean(false),
        val committed: AtomicBoolean = AtomicBoolean(false),
        // User Cancel is a neutral terminal state. Platform/system cancellation is a failed save
        // and must remain visible through the receiver's UI/notification fallback.
        val cancellationReportsFailure: AtomicBoolean = AtomicBoolean(false),
        val terminalDelivered: AtomicBoolean = AtomicBoolean(false),
    )

    companion object {
        val TAG: String = ReverbService::class.java.simpleName
        const val NOTIFICATION_CHANNEL_ID = "ReverbRecorderChannel"
        const val BACKGROUND_NOTIFICATION_CHANNEL_ID = "ReverbBackgroundRecorderChannel"
        const val FOREGROUND_NOTIFICATION_ID = 458
        const val MIN_AUDIO_RECORD_BUFFER_SIZE = 16 * 1024
        const val CAPTURE_SCRATCH_BYTES = 768 * 1024
        const val ACTIVE_PAYLOAD_SYNC_INTERVAL_NANOS = 1_000_000_000L
        private const val STOP_NATIVE_READ_TIMEOUT_MILLIS = 3_000L
        // Allow three native replacements to produce PCM before taking the normal fatal path.
        private const val MAX_CAPTURE_RESTARTS_WITHOUT_PROGRESS = 3
        private val stopReadWatchdog by lazy {
            ScheduledThreadPoolExecutor(1) { work ->
                Thread(work, "reverb-stop-read-watchdog").apply { isDaemon = true }
            }.apply { removeOnCancelPolicy = true }
        }
        const val VISUALIZATION_CAPTURE_READ_TARGET_MILLIS = 8L
        const val INTERACTIVE_CAPTURE_READ_TARGET_MILLIS = 40L
        const val BACKGROUND_CAPTURE_READ_TARGET_MILLIS = 1_000L
        const val EMPTY_READ_RETRY_MILLIS = 20L
        const val RETENTION_MAINTENANCE_BLOCKED_RETRY_MILLIS = 50L
        const val FULL_BUFFER_SECONDS = 60f * 60f * 24f * 365f
        const val DEBUG_ACTION_PREFIX = "app.smallthingz.reverb.debug."
        val nextExportTokenId = AtomicLong(1L)
        const val EXTRA_QUICK_SAVE_SECONDS = "quickSaveSeconds"
        const val ACTION_QUICK_SAVE = "app.smallthingz.reverb.QUICK_SAVE"
        const val ACTION_RECOMPRESS = "app.smallthingz.reverb.RECOMPRESS"
        const val EXTRA_RECORDING_ID = "recordingId"
        const val EXTRA_RECORDING_IDENTITY = "recordingIdentity"
        const val EXTRA_FLAC_COMPRESSION = "flacCompression"
        const val ACTION_APPLY_SETTINGS = "app.smallthingz.reverb.APPLY_SETTINGS"
        private const val ACTION_UI_CAPTURE_KEEPALIVE = "app.smallthingz.reverb.UI_CAPTURE_KEEPALIVE"
        const val ACTION_SETTINGS_RUNTIME_KEEPALIVE = "app.smallthingz.reverb.SETTINGS_RUNTIME_KEEPALIVE"
        const val ACTION_EXPORT_KEEPALIVE = "app.smallthingz.reverb.EXPORT_KEEPALIVE"
        const val ACTION_BUFFER_CLEAR_KEEPALIVE = "app.smallthingz.reverb.BUFFER_CLEAR_KEEPALIVE"
        const val ACTION_RETENTION_MAINTENANCE_KEEPALIVE =
            "app.smallthingz.reverb.RETENTION_MAINTENANCE_KEEPALIVE"
        const val ACTION_QUICK_TILE_COMMAND = "app.smallthingz.reverb.QUICK_TILE_COMMAND"
        const val EXTRA_QUICK_TILE_BUFFER_SLOT = "bufferSlot"
        const val ACTION_DEBUG_ENABLE_LISTENING = "${DEBUG_ACTION_PREFIX}ENABLE_LISTENING"
        const val ACTION_DEBUG_DISABLE_LISTENING = "${DEBUG_ACTION_PREFIX}DISABLE_LISTENING"
        const val ACTION_DEBUG_CLEAR_BUFFER = "${DEBUG_ACTION_PREFIX}CLEAR_BUFFER"
        const val ACTION_DEBUG_INJECT_BUFFER = "${DEBUG_ACTION_PREFIX}INJECT_BUFFER"
        const val ACTION_DEBUG_FORCE_APP_STORAGE_EXPORTS = "${DEBUG_ACTION_PREFIX}FORCE_APP_STORAGE_EXPORTS"
        const val ACTION_DEBUG_EXPORT_FULL = "${DEBUG_ACTION_PREFIX}EXPORT_FULL"
        const val ACTION_DEBUG_EXPORT_SECONDS = "${DEBUG_ACTION_PREFIX}EXPORT_SECONDS"
        const val ACTION_DEBUG_APPLY_SETTINGS = "${DEBUG_ACTION_PREFIX}APPLY_SETTINGS"
        const val ACTION_DEBUG_CHECKPOINT = "${DEBUG_ACTION_PREFIX}CHECKPOINT"
        const val ACTION_DEBUG_LOG_STATE = "${DEBUG_ACTION_PREFIX}LOG_STATE"
        const val ACTION_DEBUG_DUMP_REPORT = "${DEBUG_ACTION_PREFIX}DUMP_REPORT"
        const val EXTRA_DEBUG_SECONDS = "seconds"
        const val DEBUG_REPORT_FILE_NAME = "debug-report.txt"

        const val STATE_READY = 0
        const val STATE_LISTENING = 1
        const val STATE_PAUSED = 2
    }

}

/** Native release failure remains observable even after the sampling UI cancels its result. */
internal inline fun releaseSilenceSampleRecorder(
    primaryFailure: Throwable?,
    stop: () -> Unit,
    release: () -> Unit,
    onReleaseFailure: (Throwable) -> Unit,
): Throwable? {
    val failure = closePreservingPrimaryFailure(primaryFailure, stop)
    return closePreservingPrimaryFailure(failure) {
        try {
            release()
        } catch (error: Throwable) {
            closePreservingPrimaryFailure(error) { onReleaseFailure(error) }
            throw error
        }
    }
}

/** Maximum existing capture batch for the operational input, with unchanged cap/alignment. */
internal fun captureScratchCapacityBytes(sampleRate: Int, frameBytes: Int): Int = captureReadByteCount(
    sampleRate = sampleRate,
    frameBytes = frameBytes,
    capacityBytes = ReverbService.CAPTURE_SCRATCH_BYTES,
    visualizationActive = false,
    appUiForeground = false,
)

internal fun captureReadByteCount(
    sampleRate: Int,
    frameBytes: Int,
    capacityBytes: Int,
    visualizationActive: Boolean,
    appUiForeground: Boolean,
): Int {
    val alignedFrameBytes = frameBytes.coerceAtLeast(1)
    val targetMillis = when {
        visualizationActive -> ReverbService.VISUALIZATION_CAPTURE_READ_TARGET_MILLIS
        appUiForeground -> ReverbService.INTERACTIVE_CAPTURE_READ_TARGET_MILLIS
        else -> ReverbService.BACKGROUND_CAPTURE_READ_TARGET_MILLIS
    }
    val targetFrames = maxOf(1L, sampleRate.coerceAtLeast(1).toLong() * targetMillis / 1000L)
    val boundedBytes = minOf(
        capacityBytes.coerceAtLeast(alignedFrameBytes).toLong(),
        targetFrames * alignedFrameBytes.toLong(),
    ).toInt()
    return boundedBytes - boundedBytes % alignedFrameBytes
}

internal fun serviceHasHealthyListeningLifetime(
    recorderState: Int,
    listeningIntentEnabled: Boolean,
    foregroundStartBlocked: Boolean,
    foregroundServiceTimedOut: Boolean,
    persistenceFailureBlocked: Boolean,
): Boolean =
    recorderState == ReverbService.STATE_LISTENING &&
        listeningIntentEnabled &&
        !foregroundStartBlocked &&
        !foregroundServiceTimedOut &&
        !persistenceFailureBlocked

internal fun serviceHasPendingCaptureInitializationLifetime(
    initializationPending: Boolean,
    listeningIntentEnabled: Boolean,
    foregroundStartBlocked: Boolean,
    foregroundServiceTimedOut: Boolean,
    persistenceFailureBlocked: Boolean,
): Boolean = initializationPending && listeningIntentEnabled &&
    !foregroundStartBlocked && !foregroundServiceTimedOut && !persistenceFailureBlocked

internal fun retentionMaintenanceMayRun(
    serviceDestroying: Boolean,
    foregroundServiceTimedOut: Boolean,
): Boolean = !serviceDestroying && !foregroundServiceTimedOut

internal fun retentionMaintenanceHasProtectedLifetime(
    healthyListeningLifetime: Boolean,
    higherPriorityWorkActive: Boolean,
    foregroundServiceTypes: Int,
): Boolean = (healthyListeningLifetime &&
    foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) ||
    (higherPriorityWorkActive && foregroundServiceTypes != 0)

internal fun exportShouldRefreshDataSyncNotification(foregroundServiceTypes: Int): Boolean =
    foregroundServiceTypes == 0 ||
        (foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0

internal fun clearShouldRefreshDataSyncNotification(
    foregroundServiceTypes: Int,
    exportActive: Boolean,
): Boolean = foregroundServiceTypes == 0 ||
    (
        (foregroundServiceTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0 &&
            !exportActive
    )

internal fun foregroundServiceTypesForWork(
    listening: Boolean,
    exporting: Boolean,
    clearing: Boolean = false,
    retaining: Boolean = false,
): Int = when {
    // Never combine the limited dataSync type with long-lived microphone capture.
    // The microphone FGS already owns the service lifetime while recording; if capture
    // stops during data-sync work we switch to dataSync at that boundary.
    listening -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    exporting || clearing || retaining -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    else -> 0
}

internal fun captureCommandRollbackRequiresFailClosed(
    rollbackPersisted: Boolean,
): Boolean = !rollbackPersisted

internal fun captureIntentAuthorityAfterRollback(
    authorityWasValid: Boolean,
    rollbackPersisted: Boolean,
): Boolean = authorityWasValid && rollbackPersisted

internal fun captureIntentRepairClearsPersistenceBlock(
    authorityWasValid: Boolean,
    stopReservationAccepted: Boolean,
): Boolean = !authorityWasValid && stopReservationAccepted

internal enum class AutomaticCaptureStopDisposition {
    KNOWN_STOP,
    PERSISTENCE_FAILURE,
    INCIDENT_STATE_FAILURE,
}

internal fun automaticCaptureStopMayBegin(
    serviceDestroying: Boolean,
    requestedGeneration: Long,
    currentGeneration: Long,
    recorderListening: Boolean,
): Boolean = !serviceDestroying && requestedGeneration == currentGeneration && recorderListening

internal fun automaticCaptureStopDisposition(
    stopIntentPersisted: Boolean,
    incidentStopPersisted: Boolean,
): AutomaticCaptureStopDisposition = when {
    !stopIntentPersisted -> AutomaticCaptureStopDisposition.PERSISTENCE_FAILURE
    !incidentStopPersisted -> AutomaticCaptureStopDisposition.INCIDENT_STATE_FAILURE
    else -> AutomaticCaptureStopDisposition.KNOWN_STOP
}

internal fun debugCommandRunsWithoutListening(
    action: String?,
    debuggable: Boolean,
): Boolean = debuggable &&
    action?.startsWith(ReverbService.DEBUG_ACTION_PREFIX) == true &&
    action != ReverbService.ACTION_DEBUG_ENABLE_LISTENING

internal fun captureSlotNeedsPersistence(
    previousStoredSlot: ReverbService.BufferSlot?,
    requestedSlot: ReverbService.BufferSlot,
): Boolean = previousStoredSlot != requestedSlot

internal fun captureIntentNeedsPersistence(
    previousEnabled: Boolean,
    requestedEnabled: Boolean,
    previousStoredSlot: ReverbService.BufferSlot?,
    requestedSlot: ReverbService.BufferSlot,
): Boolean = previousEnabled != requestedEnabled ||
    (requestedEnabled && captureSlotNeedsPersistence(previousStoredSlot, requestedSlot))

internal fun shouldAttemptAutomaticListeningStart(
    listeningIntentEnabled: Boolean,
    serviceDestroying: Boolean,
    foregroundStartBlocked: Boolean,
    persistenceFailureBlocked: Boolean,
): Boolean = listeningIntentEnabled && !serviceDestroying &&
    !foregroundStartBlocked && !persistenceFailureBlocked

internal fun shouldEnsureRuntimeCaptureAfterInitialization(
    listeningIntentEnabled: Boolean,
    recorderState: Int,
    serviceDestroying: Boolean,
    foregroundStartBlocked: Boolean,
    persistenceFailureBlocked: Boolean,
): Boolean = recorderState == ReverbService.STATE_LISTENING &&
    shouldAttemptAutomaticListeningStart(
        listeningIntentEnabled = listeningIntentEnabled,
        serviceDestroying = serviceDestroying,
        foregroundStartBlocked = foregroundStartBlocked,
        persistenceFailureBlocked = persistenceFailureBlocked,
    )

internal data class ForegroundCaptureAttempt(
    val commandGeneration: Long,
    val admissionGeneration: Long,
    val foregroundAtAttempt: Boolean,
) {
    fun isCurrent(currentCommandGeneration: Long, currentAdmissionGeneration: Long): Boolean =
        commandGeneration == currentCommandGeneration && admissionGeneration == currentAdmissionGeneration
}

/** One automatic eligibility retry per capture intent; explicit Start/Stop begins a new intent. */
internal class ForegroundCaptureRetryGate {
    var retryAvailable = false
        private set
    private var foregroundAttemptSpent = false

    fun startFailed(foregroundAtAttempt: Boolean) {
        foregroundAttemptSpent = foregroundAttemptSpent || foregroundAtAttempt
        retryAvailable = !foregroundAttemptSpent
    }

    fun retryAccepted() {
        foregroundAttemptSpent = true
        retryAvailable = false
    }

    fun resetForExplicitIntent() {
        foregroundAttemptSpent = false
        retryAvailable = false
    }
}

internal fun shouldRetrySuspendedListeningWithForegroundUi(
    listeningIntentEnabled: Boolean,
    serviceDestroying: Boolean,
    appUiForeground: Boolean,
    foregroundStartBlocked: Boolean,
    foregroundServiceTimedOut: Boolean,
    persistenceFailureBlocked: Boolean,
    foregroundStartRetryAvailable: Boolean,
): Boolean = listeningIntentEnabled && !serviceDestroying && appUiForeground &&
    // Dismissing our error sheet restores window focus. That is eligibility evidence for a
    // microphone-FGS retry, not evidence that failed storage is healthy. Explicit Start owns
    // retrying persistence; otherwise the error sheet itself would repeatedly restart capture.
    !persistenceFailureBlocked &&
    ((foregroundStartBlocked && foregroundStartRetryAvailable) || foregroundServiceTimedOut)

internal enum class AudioThreadShutdownWaitResult {
    COMPLETED,
    QUEUED_PENDING,
    REJECTED,
}

internal fun shouldWaitForAudioThreadShutdown(
    recorderState: Int,
    audioRecordPresent: Boolean,
): Boolean = audioRecordPresent || recorderState == ReverbService.STATE_LISTENING

internal fun shouldCloseAudioStoresOffThread(result: AudioThreadShutdownWaitResult): Boolean =
    result == AudioThreadShutdownWaitResult.REJECTED

internal fun captureReadMayStart(serviceDestroying: Boolean): Boolean = !serviceDestroying

internal fun serviceCommandMayQueue(serviceDestroying: Boolean): Boolean = !serviceDestroying

internal fun clearBufferCommandMayExecute(
    requestedBuffer: ReverbService.BufferSlot,
    activeBuffer: ReverbService.BufferSlot,
    listeningIntentEnabled: Boolean,
    acceptedGeneration: Long,
    currentGeneration: Long,
): Boolean = acceptedGeneration == currentGeneration &&
    !(listeningIntentEnabled && activeBuffer == requestedBuffer)

internal fun serviceRuntimeReadMayExecute(serviceDestroying: Boolean): Boolean = !serviceDestroying

internal fun <T : java.io.Closeable> deliverTimelineSnapshotAtServiceBoundary(
    serviceDestroying: Boolean,
    snapshot: T?,
    onReleaseFailure: (Exception) -> Unit = {},
    releaseSnapshot: (T, Throwable?) -> Unit = { owned, _ -> owned.close() },
    callback: (T?) -> Unit,
) {
    if (serviceDestroying) {
        runCleanupReportingException(
            cleanup = { snapshot?.let { releaseSnapshot(it, null) } },
            onFailure = onReleaseFailure,
        )
        callback(null)
    } else {
        try {
            callback(snapshot)
        } catch (error: Throwable) {
            var releaseFailure: Exception? = null
            runCleanupReportingException(
                cleanup = { snapshot?.let { releaseSnapshot(it, error) } },
                onFailure = { closeError ->
                    releaseFailure = closeError
                    onReleaseFailure(closeError)
                },
            )
            releaseFailure?.let { closeError ->
                if (closeError !== error) error.addSuppressed(closeError)
            }
            throw error
        }
    }
}

internal fun captureReadShouldReschedule(
    commandGenerationUnchanged: Boolean,
    serviceDestroying: Boolean,
    recorderListening: Boolean,
    recordStillOwned: Boolean,
): Boolean = commandGenerationUnchanged && !serviceDestroying && recorderListening && recordStillOwned

internal fun oneShotOverflowMayUseLoopingFallback(
    alreadyOnLooping: Boolean,
    handoffAccepted: Boolean,
): Boolean = alreadyOnLooping || handoffAccepted

internal fun captureReadMayCommit(
    readContinuityGeneration: Long,
    currentContinuityGeneration: Long,
    listeningIntentEnabled: Boolean,
    recorderListening: Boolean,
    recordStillOwned: Boolean,
): Boolean = recordStillOwned && recorderListening && listeningIntentEnabled &&
    readContinuityGeneration == currentContinuityGeneration

internal enum class CaptureReaderTransition {
    IGNORE,
    ADOPT,
    RESTART,
}

internal fun captureReaderTransition(
    requestedGeneration: Long,
    currentGeneration: Long,
    listening: Boolean,
    recordRunning: Boolean,
): CaptureReaderTransition = when {
    requestedGeneration != currentGeneration || !listening -> CaptureReaderTransition.IGNORE
    recordRunning -> CaptureReaderTransition.ADOPT
    else -> CaptureReaderTransition.RESTART
}

internal fun exportCancellationAllowed(
    publicationStarted: Boolean,
    committed: Boolean,
): Boolean = !publicationStarted && !committed

internal enum class ExportCancellationTerminal { CANCELLED, FAILED }

internal fun exportCancellationTerminal(reportFailure: Boolean): ExportCancellationTerminal =
    if (reportFailure) ExportCancellationTerminal.FAILED else ExportCancellationTerminal.CANCELLED

internal fun isLogicalListeningState(
    recorderState: Int,
    listeningIntentEnabled: Boolean,
): Boolean = listeningIntentEnabled && recorderState == ReverbService.STATE_LISTENING

internal fun canActivateCaptureBuffer(
    requested: ReverbService.BufferSlot,
    oneShotEnabled: Boolean,
    oneShotFull: Boolean,
    loopingEnabled: Boolean,
): Boolean = resolveCaptureBufferSlot(
    requested = requested,
    oneShotEnabled = oneShotEnabled,
    oneShotFull = oneShotFull,
    loopingEnabled = loopingEnabled,
) == requested

internal fun resolveAvailableCaptureBufferSlot(
    preferred: ReverbService.BufferSlot,
    oneShotEnabled: Boolean,
    oneShotFull: Boolean,
    loopingEnabled: Boolean,
): ReverbService.BufferSlot? = when (preferred) {
    ReverbService.BufferSlot.ONE_SHOT -> when {
        oneShotEnabled && !oneShotFull -> ReverbService.BufferSlot.ONE_SHOT
        loopingEnabled -> ReverbService.BufferSlot.LOOPING
        else -> null
    }
    ReverbService.BufferSlot.LOOPING -> when {
        loopingEnabled -> ReverbService.BufferSlot.LOOPING
        oneShotEnabled && !oneShotFull -> ReverbService.BufferSlot.ONE_SHOT
        else -> null
    }
}

internal fun resolveCaptureBufferSlot(
    requested: ReverbService.BufferSlot,
    oneShotEnabled: Boolean,
    oneShotFull: Boolean,
    loopingEnabled: Boolean,
): ReverbService.BufferSlot? {
    return when (requested) {
        ReverbService.BufferSlot.ONE_SHOT -> when {
            oneShotEnabled && !oneShotFull -> ReverbService.BufferSlot.ONE_SHOT
            oneShotEnabled && oneShotFull && loopingEnabled -> ReverbService.BufferSlot.LOOPING
            else -> null
        }
        ReverbService.BufferSlot.LOOPING -> when {
            loopingEnabled -> ReverbService.BufferSlot.LOOPING
            else -> null
        }
    }
}

internal fun defaultStartupBufferSlot(
    oneShotEnabled: Boolean,
    oneShotFull: Boolean,
    loopingEnabled: Boolean,
): ReverbService.BufferSlot {
    return when {
        oneShotEnabled && (!oneShotFull || !loopingEnabled) -> ReverbService.BufferSlot.ONE_SHOT
        loopingEnabled -> ReverbService.BufferSlot.LOOPING
        else -> ReverbService.BufferSlot.ONE_SHOT
    }
}

internal fun captureInputConfigurationChanged(
    previous: ReverbService.RecorderConfigurationSnapshot?,
    current: ReverbService.RecorderConfigurationSnapshot,
): Boolean = previous == null || previous.sampleFormat != current.sampleFormat ||
    previous.sampleRate != current.sampleRate || previous.sourceMode != current.sourceMode ||
    previous.channelMode != current.channelMode || previous.routeMode != current.routeMode

internal fun quickSaveRange(availableSeconds: Double, requestedSeconds: Int): Pair<Double, Double> {
    require(validQuickSaveSeconds(requestedSeconds))
    val end = availableSeconds.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    return maxOf(0.0, end - requestedSeconds) to end
}

internal fun retainedCaptureServiceStartMode(
    listeningIntentEnabled: Boolean,
    foregroundStartBlocked: Boolean,
    foregroundServiceTimedOut: Boolean,
    persistenceFailureBlocked: Boolean,
): Int = if (settingsRuntimeKeepaliveShouldBeSticky(
    listeningIntentEnabled, foregroundStartBlocked, foregroundServiceTimedOut, persistenceFailureBlocked,
)) android.app.Service.START_STICKY else android.app.Service.START_NOT_STICKY

/** Exact positive-read ownership required for a terminal One-shot overflow transaction. */
internal fun acceptedCaptureDrainIsCurrent(
    readContinuity: Long,
    currentContinuity: Long,
    readCommand: Long,
    currentCommand: Long,
    readRelease: Long,
    currentRelease: Long,
    inputStillOwned: Boolean,
    recorderListening: Boolean,
    listeningIntentEnabled: Boolean,
): Boolean = readContinuity == currentContinuity && readCommand == currentCommand &&
    readRelease == currentRelease && inputStillOwned && recorderListening && listeningIntentEnabled

/** A persistence failure retires every remaining output callback from its accepted gate epoch. */
internal fun captureGateOutputMayCommit(epoch: Long, persistenceInterruptedEpoch: Long): Boolean =
    epoch > persistenceInterruptedEpoch
