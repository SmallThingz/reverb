package app.smallthingz.reverb

import android.Manifest
import android.content.pm.PackageManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.MainThread
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.smallthingz.reverb.nativeui.OnboardingPageActions
import app.smallthingz.reverb.nativeui.OnboardingPageContentState
import app.smallthingz.reverb.nativeui.OnboardingPermission
import app.smallthingz.reverb.nativeui.OnboardingPermissionStatus
import app.smallthingz.reverb.nativeui.SettingsSilenceActions
import app.smallthingz.reverb.nativeui.SettingsSilenceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** Existing Activity registers these four RequestPermission contracts in the released order. */
internal data class NativeOnboardingPermissionLaunchers(
    val microphone: ActivityResultLauncher<String>,
    val storage: ActivityResultLauncher<String>,
    val recovery: ActivityResultLauncher<String>,
    val notifications: ActivityResultLauncher<String>,
)

/**
 * Direct screen publication, not another app-state framework. A null page while showing onboarding
 * is the released loading state. The native host owns the single pager/navigation/scroll engines.
 */
internal data class NativeOnboardingScreenSnapshot(
    val showingOnboarding: Boolean,
    val page: OnboardingPageContentState?,
    val finishing: Boolean,
    val requiredPermissionsGranted: Boolean,
    val showPermissionDenied: Boolean,
    val showRestartAccessInvitation: Boolean = false,
)

/**
 * Source-derived owner for released MainActivity:134–193,223–297,346–483 and OnboardingScreen:558–564.
 *
 * Construct after super.onCreate with the existing permission launchers, then call attach once at
 * the released onboarding setup point. Activity forwards onStart, the four result callbacks and
 * onSaveInstanceState; close at Activity disposal/onDestroy, NOT merely on onboarding completion:
 * the existing permission flow continues on Home using the same result/requested-flag owner.
 * No runtime launcher registration order changes or additional runtime permission contract.
 * Overlay access uses the existing visible first-page special-access request/return lifecycle.
 *
 * Permission prompts advance automatically on the first page. Only the atomic Finish transaction
 * publishes the buffer and audio choices.
 */
@MainThread
internal class NativeOnboardingScreenOwner(
    private val activity: ComponentActivity,
    savedInstanceState: Bundle?,
    private val launchers: NativeOnboardingPermissionLaunchers,
    publish: (NativeOnboardingScreenSnapshot) -> Unit,
) : AutoCloseable {
    private val appContext = activity.applicationContext
    private val ownerJob = SupervisorJob(activity.lifecycleScope.coroutineContext[Job])
    private val scope = CoroutineScope(activity.lifecycleScope.coroutineContext + ownerJob)
    private var publishTarget: ((NativeOnboardingScreenSnapshot) -> Unit)? = publish
    private fun flag(value: Boolean, mask: Int) = if (value) mask else 0
    private var session = LibraryRouter.firstRun(
        requestKeys.foldIndexed(0) { index, bits, key ->
            bits or flag(savedInstanceState?.getBoolean(key) == true, 1 shl index)
        } or flag(hasMicrophonePermission(), 32) or flag(hasLegacyStoragePermission(), 64) or
            flag(onboardingPendingForUi(processOnboardingFinish.state.value) { isOnboardingPending(activity) }, FIRST_RUN) or
            flag(processOnboardingFinish.state.value != OnboardingFinishState.IDLE, FINISHING), 0, 0).toInt()

    private fun has(mask: Int) = session and mask != 0
    private val showingOnboarding get() = has(FIRST_RUN)
    private val attached get() = has(1 shl 18)
    private val closed get() = has(1 shl 19)
    private val overlayAllowed get() = has(2048)
    private fun resumed() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    private fun allowed(bit: Int) = has(bit shl 20)

    // Store the state before invoking any callbacks. Nested results own the newer state.
    private fun send(event: Int, arg: Int = 0): Unit {
        val result = LibraryRouter.firstRun(session, event, arg)
        session = result.toInt()
        val plan = (result ushr 32).toInt()
        if (plan and DISPOSE_DRAFT != 0) {
            configuration = null
            draft = null
            histogramRaw = null
            histogram = null
            if (calibrationBindingDelegate.isInitialized()) calibrationBinding.close()
        }
        if (plan and OFFER != 0) persistRestartOffer(reviewAfterCommit = false)
        if (plan and CANCEL != 0 && calibration.running) calibration.cancel()
        if (plan and OPTIONAL != 0) refreshOptionalPermissionStatus()
        if (plan and AUDIO != 0) refreshAudioInput()
        if (plan and HOME != 0) {
            val mic = hasMicrophonePermission()
            send(REQUIRED_CHECK, flag(mic, 1) or flag(mic && hasLegacyStoragePermission(), 2) or
                flag(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU, 4))
        }
        if (plan and NOTIFICATION_CHECK != 0) send(NOTIFICATION_RESULT, flag(hasNotificationPermission(), 1))
        if (plan and LAUNCH != 0) launchContract(OnboardingPermission.entries[plan and 3])
        if (plan and INVITE != 0) refreshRestartInvitation()
        if (plan and RECOVERED != 0) AppFeedbackCenter.post(
            activity.getString(R.string.recording_recovery_enabled), FeedbackTone.SUCCESS)
        if (plan and BEFORE != 0) schedulePermissionPrompt()
        if (plan and PUBLISH != 0) publish()
        if (plan and SCHEDULE != 0) schedulePermissionPrompt()
    }

    private fun sampleRequired() = flag(hasMicrophonePermission(), 1) or flag(hasLegacyStoragePermission(), 2)
    private var restartInvitationLoaded = false
    private var restartInvitationLoad: Job? = null
    private val restoredDraft = savedInstanceState?.getBundle(STATE_DRAFT)?.let(::Bundle)
    private val permissionSequence = OnboardingPermissionRequestSequence(
        attempted = if (savedInstanceState?.containsKey(STATE_PERMISSION_ATTEMPTS) == true) {
            OnboardingPermissionRequestSequence.attemptedFromMask(savedInstanceState.getInt(STATE_PERMISSION_ATTEMPTS))
        } else OnboardingPermissionRequestSequence.attemptedFromMask(session and 15),
        pending = savedInstanceState?.getString(STATE_PERMISSION_PENDING)?.let { name ->
            OnboardingPermission.entries.firstOrNull { it.name == name }
        },
        batteryLeftForeground = savedInstanceState?.getBoolean(STATE_BATTERY_LEFT_FOREGROUND) ?: false,
        settingsReview = savedInstanceState?.getBoolean(STATE_PERMISSION_SETTINGS_REVIEW) ?: false,
        settingsLeftForeground = savedInstanceState?.getBoolean(STATE_PERMISSION_SETTINGS_LEFT_FOREGROUND) ?: false,
    )
    private var inputRefreshJob: Job? = null
    private var inputRefreshPending = false
    private var permissionPromptJob: Job? = null

    private var configuration: OnboardingConfiguration? = null
    private var draft: NativeOnboardingDraft? = null
    private var editRevision = 0L
    private var histogramRaw: String? = null
    private var histogram: SilenceCalibrationHistogram? = null
    private val calibrationBindingDelegate = lazy(LazyThreadSafetyMode.NONE) { NativeSettingsCalibrationBinding(
        activity, scope, activity.window.decorView, activity.lifecycle,
        readOwner = { config, input ->
            val current = draft
            if (current != null && allowed(64) &&
                config.enabled && current.displayedSilence == config &&
                configuration?.input == input) editRevision to 0 else null
        },
        onCalibrated = { config, measured ->
            draft?.let { current ->
                current.silenceConfig = config
                current.silenceHistogram = encodeSilenceCalibrationHistogram(measured)
                configuration = configuration?.copy(silenceValid = true)
                editRevision++
                publish()
            }
        },
        onChanged = ::publish,
    ) }
    private val calibrationBinding by calibrationBindingDelegate
    private val calibration get() = calibrationBinding.controller
    private val silenceActions = object : SettingsSilenceActions {
        override fun configChanged(config: SilenceGateConfig) {
            edit(EDIT_CURVE) {
                silenceConfig = config
                skipSilence = config.enabled
                configuration = configuration?.copy(silenceValid = true)
            }
        }
        override fun calibrate() = beginCalibration(held = false)
        override fun beginHeld(): Boolean {
            beginCalibration(held = true)
            return calibration.running && calibration.holding
        }
        override fun completeTap() = calibration.completeTap()
        override fun finishHeld() = calibration.finishHeld()
        override fun cancel() = calibration.cancel()
    }

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_PAUSE -> { permissionSequence.leftForeground(); publish() }
            Lifecycle.Event.ON_RESUME -> {
                permissionSequence.returnedToForeground()
                send(RESUME, sampleRequired())
            }
            else -> Unit
        }
    }

    init {
        if (showingOnboarding) refreshOptionalPermissionStatus()
    }

    /** Same callbacks used by every ordinary page; predictive-preview pages use empty callbacks. */
    val actions = OnboardingPageActions(
        requestPermission = ::requestPermission,
        oneShotChanged = { selected -> edit(EDIT_ONESHOT) { oneShotEnabled = selected } },
        loopingChanged = { selected -> edit(EDIT_LOOP) { loopingEnabled = selected } },
        compressionChanged = { selected -> edit(EDIT_OUTPUT, flag(selected, 1)) { outputCompression = selected } },
        skipSilenceChanged = { selected -> edit(EDIT_SILENCE) { skipSilence = selected } },
        pageChanged = ::pageChanged,
        compressionLevelChanged = { level -> edit(EDIT_LEVEL, level) { compressionLevel = level } },
        silenceActions = silenceActions,
    )

    val snapshot: NativeOnboardingScreenSnapshot
        get() {
            val loaded = configuration
            val current = draft
            val finishing = has(FINISHING)
            val page = if (showingOnboarding && loaded != null && current != null) {
                OnboardingPageContentState(
                    permissions = permissionStatus(!finishing),
                    oneShotEnabled = current.oneShotEnabled,
                    loopingEnabled = current.loopingEnabled,
                    outputCompression = current.outputCompression,
                    skipSilence = current.skipSilence,
                    compressionAvailable = loaded.compressionAvailable,
                    silenceValid = loaded.silenceValid,
                    controlsEnabled = !finishing,
                    interactionEnabled = !finishing,
                    compressionLevel = current.compressionLevel,
                    silenceState = silenceState(current, loaded, !finishing),
                )
            } else null
            return NativeOnboardingScreenSnapshot(showingOnboarding, page, finishing,
                has(4096), has(8192), restartInvitationVisible())
        }

    fun attach() {
        check(!closed && !attached)
        send(ATTACH)
        activity.lifecycle.addObserver(lifecycleObserver)
        if (showingOnboarding) {
            hydrateConfiguration()
            observeFinishSuccess()
        }
        // Equivalent to collectAsState in the lifetime of the released Activity content, without
        // adding a STARTED gate that would defer the source's finishing colors while paused.
        scope.launch {
            processOnboardingFinish.state.collect { state ->
                send(PHASE, flag(state != OnboardingFinishState.IDLE, 1))
            }
        }
        scope.launch {
            SilenceGatePreferences.revision.drop(1).collect { refreshAudioInput() }
        }
        publish()
    }

    /** Forward immediately after Activity.super.onStart, exactly as the released Activity does. */
    fun onStart() { if (!closed) send(START, sampleRequired()) }

    fun onMicrophonePermissionResult(granted: Boolean) = result(OnboardingPermission.MICROPHONE, granted)
    fun onStoragePermissionResult(granted: Boolean) = result(OnboardingPermission.STORAGE, granted)
    fun onRecoveryPermissionResult(granted: Boolean) = result(OnboardingPermission.RECOVERY, granted)
    fun onNotificationPermissionResult(granted: Boolean) = result(OnboardingPermission.NOTIFICATIONS, granted)

    private fun result(permission: OnboardingPermission, granted: Boolean) {
        if (closed) return
        permissionSequence.completed(permission)
        val allowed = granted || when (permission) {
            OnboardingPermission.MICROPHONE -> hasMicrophonePermission()
            OnboardingPermission.STORAGE -> hasLegacyStoragePermission()
            OnboardingPermission.RECOVERY -> hasMediaRecoveryPermission()
            else -> false
        }
        val required = permission.ordinal < 2 && hasMicrophonePermission() && hasLegacyStoragePermission()
        send(RESULT + permission.ordinal, flag(allowed, 1) or flag(required, 2))
    }

    fun dismissPermissionDenied() { send(DISMISS) }

    fun respondToRestartInvitation(review: Boolean) {
        if (closed || !restartInvitationVisible()) return
        persistRestartOffer(review)
    }

    private fun restartInvitationVisible(): Boolean = RestartAccessInvitation.state.shouldShow(
        restartInvitationLoaded,
        allowed(1) && activity.currentFocus?.onCheckIsTextEditor() != true && resumed(),
        overlayAllowed,
    )

    private fun refreshRestartInvitation() {
        if (closed || showingOnboarding) return
        send(OVERLAY_GRANT, flag(BootResumeActivity.overlayAvailable(activity), 1))
        if (restartInvitationLoaded || restartInvitationLoad != null) return
        restartInvitationLoad = scope.launch {
            try {
                withContext(Dispatchers.IO) { RestartAccessInvitation.readHandled(appContext) }
                restartInvitationLoaded = true
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                AppFeedbackCenter.post(actionableErrorMessage(appContext,
                    appContext.getString(R.string.restart_invitation_read_failed), error), FeedbackTone.ERROR)
            } finally {
                restartInvitationLoad = null
                if (!closed) publish()
            }
        }
    }

    private fun persistRestartOffer(reviewAfterCommit: Boolean) {
        if (!RestartAccessInvitation.state.acceptDecision()) return
        // Reserve synchronously before dispatch: a recreated owner cannot re-offer during this write.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                val failure = withContext(Dispatchers.IO) {
                    try {
                        check(RestartAccessInvitation.persistHandled(appContext)) { "Preference commit returned false" }
                        null
                    } catch (error: Exception) { error }
                }
                if (failure != null) AppFeedbackCenter.post(actionableErrorMessage(appContext,
                    appContext.getString(R.string.restart_invitation_save_failed), failure), FeedbackTone.ERROR)
                else if (reviewAfterCommit && !closed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    try { activity.startActivity(BootResumeActivity.overlayReviewIntent(activity)) }
                    catch (error: ActivityNotFoundException) {
                        AppFeedbackCenter.post(actionableErrorMessage(activity,
                            activity.getString(R.string.settings_restart_access_failed), error), FeedbackTone.ERROR)
                    } catch (error: SecurityException) {
                        AppFeedbackCenter.post(actionableErrorMessage(activity,
                            activity.getString(R.string.settings_restart_access_failed), error), FeedbackTone.ERROR)
                    }
                }
            }
        }
        publish()
    }

    /**
     * Called only after the Rust footer admission on settled page 2.
     * Permission readiness changes highlighting only: do not impose another permission gate here.
     * Accepted durable work stays owned by processOnboardingFinish after this owner is disposed.
     */
    fun finish() {
        if (!allowed(16)) return
        val current = draft ?: return
        if (calibration.running) calibration.cancel()
        val oneShot = current.oneShotEnabled
        val looping = current.loopingEnabled
        val originalAudio = current.originalAudio
        val selectedAudio = current.selectedAudio
        val application = appContext
        processOnboardingFinish.submit(
            block = {
                commitOnboardingAndReloadRuntime(
                    commit = { finishOnboarding(application, oneShot, looping, originalAudio, selectedAudio) },
                    reloadRuntime = { startCommittedSettingsRuntimeReload(application) },
                    onRuntimeFailure = {
                        AppFeedbackCenter.post(actionableErrorMessage(application, application.getString(R.string.settings_apply_failed), it), FeedbackTone.ERROR)
                    },
                )
            },
            onFailure = { failure ->
                AppFeedbackCenter.post(actionableErrorMessage(application, application.getString(R.string.recorder_state_persist_failed), failure), FeedbackTone.ERROR)
            },
        )
    }

    fun saveInstanceState(outState: Bundle) {
        requestKeys.forEachIndexed { i, key -> outState.putBoolean(key, has(1 shl i)) }
        outState.putInt(STATE_PERMISSION_ATTEMPTS, permissionSequence.attemptedMask)
        outState.putString(STATE_PERMISSION_PENDING, permissionSequence.pending?.name)
        outState.putBoolean(STATE_BATTERY_LEFT_FOREGROUND, permissionSequence.batteryLeftForeground)
        outState.putBoolean(STATE_PERMISSION_SETTINGS_REVIEW, permissionSequence.settingsReview)
        outState.putBoolean(STATE_PERMISSION_SETTINGS_LEFT_FOREGROUND, permissionSequence.settingsLeftForeground)
        // Unconsumed restoration survives hydration/loading, like SaveableStateRegistry restored data.
        if (showingOnboarding) {
            (draft?.save() ?: restoredDraft)?.let { outState.putBundle(STATE_DRAFT, Bundle(it)) }
        } else outState.remove(STATE_DRAFT)
    }

    private var lastPermissions: OnboardingPermissionStatus? = null
    private var lastGrants = -1

    private fun permissionStatus(enabled: Boolean = !has(FINISHING)): OnboardingPermissionStatus {
        val grants = session and 0xfe0 or flag(enabled, 1)
        if (grants == lastGrants) return checkNotNull(lastPermissions)
        return OnboardingPermissionStatus(
            has(32), requiresLegacyPublicStoragePermission(), has(64),
            recordingAudioReadPermission() != null, has(128),
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU, has(256), has(512), enabled,
            supportsAllFilesAccess(), has(1024), overlayAllowed,
        ).also { lastPermissions = it; lastGrants = grants }
    }

    private fun requestPermission(permission: OnboardingPermission) {
        if (!allowed(4) || configuration == null) return
        if (permissionSequence.claimManual(permission, permissionStatus(),
                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))) launchPermission(permission, manual = true)
    }

    private fun schedulePermissionPrompt() {
        if (!allowed(8) || configuration == null || permissionPromptJob != null) return
        permissionPromptJob = scope.launch {
            // Leave renderer/result callbacks before launching another system Activity.
            yield()
            permissionPromptJob = null
            if (!allowed(4)) return@launch
            permissionSequence.claimNext(permissionStatus(),
                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))?.let { launchPermission(it) }
        }
    }

    private fun contractName(permission: OnboardingPermission) = when (permission) {
        OnboardingPermission.MICROPHONE -> Manifest.permission.RECORD_AUDIO
        OnboardingPermission.STORAGE -> Manifest.permission.WRITE_EXTERNAL_STORAGE
        OnboardingPermission.RECOVERY -> recordingAudioReadPermission()
        OnboardingPermission.NOTIFICATIONS -> Manifest.permission.POST_NOTIFICATIONS
        else -> null
    }

    private fun launchContract(permission: OnboardingPermission) {
        val name = contractName(permission) ?: return permissionSequence.completed(permission)
        val launcher = when (permission) {
            OnboardingPermission.MICROPHONE -> launchers.microphone
            OnboardingPermission.STORAGE -> launchers.storage
            OnboardingPermission.RECOVERY -> launchers.recovery
            OnboardingPermission.NOTIFICATIONS -> launchers.notifications
            else -> error("Not an Android permission contract")
        }
        launcher.launch(name)
    }

    private fun launchPermission(permission: OnboardingPermission, manual: Boolean = false) {
        try {
            if (manual) {
                val name = contractName(permission)
                val requested = has(1 shl permission.ordinal)
                if (name != null && permissionSequence.beginSettingsReview(requested,
                        activity.shouldShowRequestPermissionRationale(name))) {
                    activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", activity.packageName, null)
                    })
                    return
                }
            }
            when (permission) {
                OnboardingPermission.MICROPHONE, OnboardingPermission.STORAGE,
                OnboardingPermission.RECOVERY, OnboardingPermission.NOTIFICATIONS -> {
                    send(REQUEST, permission.ordinal)
                    launchContract(permission)
                }
                OnboardingPermission.ALL_FILES -> {
                    permissionSequence.beginAllFilesReview()
                    if (!openAllFilesAccessReview(activity)) {
                        permissionSequence.completed(permission)
                        AppFeedbackCenter.post(activity.getString(R.string.no_app_available), FeedbackTone.ERROR)
                    }
                }
                OnboardingPermission.BATTERY -> if (!openBatteryOptimizationReview(activity)) {
                    permissionSequence.completed(permission)
                    AppFeedbackCenter.post(activity.getString(R.string.no_app_available), FeedbackTone.ERROR)
                }
                OnboardingPermission.OVERLAY -> {
                    persistRestartOffer(reviewAfterCommit = false)
                    permissionSequence.beginOverlayReview()
                    activity.startActivity(BootResumeActivity.overlayReviewIntent(activity))
                }
            }
        } catch (failure: Exception) {
            permissionSequence.completed(permission)
            val expected = failure is ActivityNotFoundException || failure is SecurityException ||
                (failure is IllegalStateException && (activity.isFinishing || activity.isDestroyed ||
                    !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)))
            if (!expected) RecordingIncidentStore.recordUnexpectedErrorInBackground(
                appContext, "onboarding permission request", failure)
            val message = if (permission == OnboardingPermission.OVERLAY) R.string.settings_restart_access_failed else R.string.no_app_available
            AppFeedbackCenter.post(actionableErrorMessage(activity, activity.getString(message), failure), FeedbackTone.ERROR)
        }
        if (permissionSequence.pending == null) schedulePermissionPrompt()
    }

    private fun pageChanged(page: Int) { send(PAGE, page + 1) }

    private fun beginCalibration(held: Boolean) {
        val current = draft ?: return
        val input = configuration?.input ?: return
        val config = current.displayedSilence
        if (held) calibration.beginHeld(config, input) else calibration.beginTimed(config, input)
    }

    private fun silenceState(current: NativeOnboardingDraft, loaded: OnboardingConfiguration,
        enabled: Boolean): SettingsSilenceState {
        if (histogramRaw != current.silenceHistogram) {
            histogramRaw = current.silenceHistogram
            histogram = decodeSilenceCalibrationHistogram(histogramRaw)
        }
        val input = loaded.input
        return SettingsSilenceState(
            config = current.displayedSilence,
            enabled = enabled,
            maximumHz = minOf(SILENCE_MAX_HZ, input?.sampleRate?.div(2) ?: SILENCE_MAX_HZ),
            sampledPeaks = input?.let { histogram?.peaksFor(it) },
            calibrationAllowed = input != null,
            calibrating = calibration.running,
            holdingCalibration = calibration.holding,
            calibrationProgress = calibration.progress,
            calibrationError = calibration.error,
        )
    }

    /** Event-driven IO refresh preserves untouched choices without reading preferences on UI frames. */
    private fun refreshAudioInput() {
        if (!allowed(2) || configuration == null) return
        inputRefreshPending = true
        if (inputRefreshJob?.isActive == true) return
        inputRefreshJob = scope.launch {
            try {
                do {
                    inputRefreshPending = false
                    try {
                        val fresh = withContext(Dispatchers.IO) { getOnboardingConfiguration(appContext) }
                        val loaded = configuration
                        val current = draft
                        if (!closed && showingOnboarding && loaded != null && current != null) {
                            val invalidateSample = current.refreshUntouchedAudio(fresh.audio, loaded.input != fresh.input)
                            configuration = loaded.copy(input = fresh.input, audio = fresh.audio,
                                compressionAvailable = fresh.compressionAvailable, silenceValid = fresh.silenceValid)
                            if (invalidateSample) {
                                editRevision++
                                calibration.cancel(clearMeasurement = true)
                            }
                            publish()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (!closed && showingOnboarding) {
                            AppFeedbackCenter.post(actionableErrorMessage(activity, activity.getString(R.string.recorder_state_persist_failed), error), FeedbackTone.ERROR)
                        }
                    }
                } while (inputRefreshPending && !closed && showingOnboarding)
            } finally {
                inputRefreshJob = null
            }
        }
    }

    private inline fun edit(kind: Int, value: Int = 0, update: NativeOnboardingDraft.() -> Unit) {
        val current = draft ?: return
        val facts = flag(allowed(32), 1) or flag(allowed(64), 2) or flag(configuration?.compressionAvailable == true, 4)
        if (LibraryRouter.firstRunDraft(2, kind, value, facts = facts) != 1L) return
        if (calibration.running) calibration.cancel()
        current.update()
        editRevision++
        publish()
    }

    private fun hydrateConfiguration() {
        scope.launch {
            hydrateRecordingPreferences(
                pending = { showingOnboarding && configuration == null },
                report = { AppFeedbackCenter.post(actionableErrorMessage(activity,
                    activity.getString(R.string.recorder_state_persist_failed), it), FeedbackTone.ERROR) },
            ) {
                val loaded = try {
                    withContext(Dispatchers.IO) { getOnboardingConfiguration(appContext) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    return@hydrateRecordingPreferences DurableUiAttemptResult(false, error)
                }
                if (showingOnboarding) {
                    configuration = loaded
                    draft = NativeOnboardingDraft.restore(loaded, restoredDraft)
                    publish()
                    schedulePermissionPrompt()
                }
                DurableUiAttemptResult(true)
            }
        }
    }

    private fun observeFinishSuccess() {
        scope.launch {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                processOnboardingFinish.state.collect { state ->
                    if (state == OnboardingFinishState.SUCCEEDED && !activity.isFinishing &&
                        !activity.isDestroyed && resumed()) send(COMMITTED, 1)
                }
            }
        }
    }

    private fun refreshOptionalPermissionStatus() {
        val notifications = hasNotificationPermission()
        val files = hasAllFilesAccess()
        send(OPTIONAL_GRANTS, flag(hasMediaRecoveryPermission(), 1) or flag(notifications, 2) or
            flag(isIgnoringBatteryOptimizations(activity), 4) or flag(files, 8) or
            flag(BootResumeActivity.overlayAvailable(activity), 16))
    }

    private fun hasMicrophonePermission(): Boolean =
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun hasLegacyStoragePermission(): Boolean =
        !requiresLegacyPublicStoragePermission() ||
            activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    private fun hasMediaRecoveryPermission(): Boolean =
        hasAllFilesAccess() || hasRecordingAudioReadPermission(activity)
    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun publish() {
        if (attached && !closed) publishTarget?.invoke(snapshot)
    }

    override fun close() {
        if (closed) return
        send(CLOSE)
        publishTarget = null
        if (calibrationBindingDelegate.isInitialized()) calibrationBinding.close()
        activity.lifecycle.removeObserver(lifecycleObserver)
        scope.cancel() // Only UI hydration/observation. Never cancels an accepted process commit.
    }

    private companion object {
        // First-run draft edit action codes, not pager or permission events.
        const val EDIT_ONESHOT = 0
        const val EDIT_LOOP = 1
        const val EDIT_OUTPUT = 2
        const val EDIT_SILENCE = 3
        const val EDIT_LEVEL = 4
        const val EDIT_CURVE = 5

        // ui/reverb-ui/src/onboarding.rs: owner transition ABI.
        const val FIRST_RUN = 1 shl 14
        const val FINISHING = 1 shl 15
        const val ATTACH = 1
        const val CLOSE = 2
        const val START = 3
        const val RESUME = 4
        const val DISMISS = 5
        const val PHASE = 6
        const val COMMITTED = 7
        const val PAGE = 8
        const val OPTIONAL_GRANTS = 9
        const val OVERLAY_GRANT = 10
        const val REQUEST = 11
        const val RESULT = 12
        const val REQUIRED_CHECK = 16
        const val NOTIFICATION_RESULT = 17
        const val DISPOSE_DRAFT = 1 shl 19
        const val OPTIONAL = 1 shl 20
        const val AUDIO = 1 shl 21
        const val HOME = 1 shl 22
        const val INVITE = 1 shl 23
        const val RECOVERED = 1 shl 24
        const val PUBLISH = 1 shl 25
        const val SCHEDULE = 1 shl 26
        const val CANCEL = 1 shl 27
        const val OFFER = 1 shl 28
        const val LAUNCH = 1 shl 29
        const val NOTIFICATION_CHECK = 1 shl 30
        const val BEFORE = Int.MIN_VALUE
        // Preserve the released Activity's four exact requested-flag keys.
        const val STATE_MICROPHONE_REQUESTED = "microphone_permission_requested"
        const val STATE_STORAGE_REQUESTED = "storage_permission_requested"
        const val STATE_RECOVERY_REQUESTED = "recovery_permission_requested"
        const val STATE_NOTIFICATIONS_REQUESTED = "notification_permission_requested"
        const val STATE_NOTIFICATION_PENDING = "notification_permission_pending"
        val requestKeys = arrayOf(STATE_MICROPHONE_REQUESTED, STATE_STORAGE_REQUESTED,
            STATE_RECOVERY_REQUESTED, STATE_NOTIFICATIONS_REQUESTED, STATE_NOTIFICATION_PENDING)
        const val STATE_DRAFT = "native_onboarding_draft"
        const val STATE_PERMISSION_ATTEMPTS = "native_onboarding_permission_attempts"
        const val STATE_PERMISSION_PENDING = "native_onboarding_permission_pending"
        const val STATE_BATTERY_LEFT_FOREGROUND = "native_onboarding_battery_left_foreground"
        const val STATE_PERMISSION_SETTINGS_REVIEW = "native_onboarding_permission_settings_review"
        const val STATE_PERMISSION_SETTINGS_LEFT_FOREGROUND = "native_onboarding_permission_settings_left_foreground"
    }
}
