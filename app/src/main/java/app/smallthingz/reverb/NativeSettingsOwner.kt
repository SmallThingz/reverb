package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone
import app.smallthingz.nativecomponents.reverb.runSettingsSaveContinuation
import app.smallthingz.nativecomponents.reverb.NotificationDurationInteractionState
import app.smallthingz.nativecomponents.reverb.SettingsBackConfirmation
import app.smallthingz.nativecomponents.reverb.hasAllFilesAccess
import app.smallthingz.nativecomponents.reverb.hasRecordingAudioReadPermission
import app.smallthingz.nativecomponents.reverb.isIgnoringBatteryOptimizations
import app.smallthingz.nativecomponents.reverb.openAllFilesAccessReview
import app.smallthingz.nativecomponents.reverb.openBatteryOptimizationReview
import app.smallthingz.nativecomponents.reverb.openRecordingAudioAccessReview
import app.smallthingz.nativecomponents.reverb.recordingAudioReadPermission
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

/** Only the still-visible submitted owner may leave after releasing focus. */
internal inline fun finishSettingsSaveHandoff(
    submittedOwner: Any,
    currentVisibleOwner: () -> Any?,
    releaseInputFocus: () -> Unit,
    onBack: () -> Unit,
) {
    releaseInputFocus()
    if (currentVisibleOwner() === submittedOwner) onBack()
}

/**
 * Released Settings effects/actions owned by one retained native panel. The existing draft,
 * transaction, calibration, directory request and tile editor remain their respective authorities.
 * The host owns the registered directory launcher, keyboard/focus release and screen navigation.
 */
internal class NativeSettingsOwner(
    private val context: Context,
    private val view: View,
    private val lifecycle: Lifecycle,
    parentScope: CoroutineScope,
    initiallyActive: Boolean,
    savedDraft: List<Any> = emptyList(),
    savedDirectoryPicker: List<Any>? = null,
    savedTileEditor: List<Any>? = null,
    private val isPanelActive: () -> Boolean,
    onThemePreview: (AppThemeMode?) -> Unit,
    private val releaseInputFocus: () -> Unit,
    private val launchDirectory: (Uri?) -> Unit,
    private val onBack: () -> Unit,
) : AutoCloseable {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    val scope = CoroutineScope(parentScope.coroutineContext + job)
    private var closed = false
    private var started = false
    private var changed: () -> Unit = {}
    var resetRawBackOnPause: (() -> Unit)? = null
    private var draftReconciliationDepth = 0
    private var previousPresentation: SettingsDraftPresentation? = null
    private val backConfirmation = SettingsBackConfirmation()
    var backHint: Any? = null
        private set
    private var hydrationEffectInitialized = false
    private var hydrationActive = false
    private var hydrationPersisting = false
    private var hydrationJob: Job? = null
    // An unrelated successful save does not change this baseline, even after its UI tail.
    private var malformedSilence: DurablePreferenceValueSnapshot? = null
    private var moveRevision = 0
    private var batteryObserverInstalled = false
    private var routes = supportedInputRouteModes(context)
    var audioOptions = NativeSettingsAudioOptions(
        routes, AudioSourceMode.availableModes(), ChannelMode.entries, standardSampleRates(),
    )
        private set
    var errors = NativeSettingsRetentionErrors()
        private set
    var exportPathText = ""
        private set
    var canMove = false
        private set
    var batteryOptimizationRestricted = !isIgnoringBatteryOptimizations(context)
        private set
    var resumeNotificationBlocked = !BootResumeNotification.deliveryAvailable(context)
        private set
    var restartAccessMissing = !BootResumeActivity.overlayAvailable(context)
        private set
    val autoStartPermissionPending get() = autoStartPermissionRequest != null
    val autoStartChoice get(): AutoStartChoice {
        val current = state
        return AutoStartChoice(loaded = current.hydrated && current.interactionReady,
            enabled = current.displayed.snapshot.autoStartAfterRestart, saving = current.persisting,
            permissionPending = autoStartPermissionPending,
            unavailable = AutoStartAfterRestart.policy.state.value.unavailable)
    }
    private var autoStartPermissionRequest: Any? = null
    var allFilesAllowed = hasAllFilesAccess()
        private set
    var audioReadAllowed = hasRecordingAudioReadPermission(context)
        private set
    val notificationDurationInteraction = NotificationDurationInteractionState()
    val quickTileEditorState = savedTileEditor?.let(QuickSettingsTilesEditorState::restore)
        ?: QuickSettingsTilesEditorState()
    val draft = SettingsDraftController(
        initiallyActive = initiallyActive,
        savedDraft = savedDraft,
        savedDirectoryPicker = savedDirectoryPicker,
        isPanelActive = isPanelActive,
        onChanged = ::draftChanged,
        onThemePreview = onThemePreview,
        onChildEditorReadiness = { active, ready ->
            if (!active) quickTileEditorState.closeEditor()
            else quickTileEditorState.restorePendingDraft(ready)
            // The controller calls this after draftChanged; publish once with child state settled.
            notifyChanged()
        },
    )
    val state get() = draft.state
    val snapshot get() = draft.snapshot
    val estimates get() = nativeSettingsRetentionEstimates(snapshot)
    private val serviceBinding = NativeSettingsServiceBinding(context, lifecycle)
    private val persistence = NativeSettingsPersistence(context) { serviceBinding.service }
    private val moveAvailability = SettingsMoveAvailabilityOwner(
        scope,
        scan = { target, mayStart ->
            RecordingRepository.hasMovableKnownRecordings(context.applicationContext, target, mayStart)
        },
        publish = { canMove = it; notifyChanged() },
    )
    private val calibrationBinding = NativeSettingsCalibrationBinding(
        context, scope, view, lifecycle,
        readOwner = { config, input ->
            val current = state
            if (isPanelActive() && current.interactionReady && !current.persisting &&
                config.enabled && decodeSilenceGate(current.displayed.snapshot.silenceGate) == config &&
                current.displayed.snapshot.silenceCalibrationInput() == input &&
                current.baseline.silenceCalibrationInput() == input
            ) current.editRevision to current.calibrationResetRevision else null
        },
        onCalibrated = { config, histogram ->
            editSnapshot(snapshot.copy(
                silenceGate = encodeSilenceGate(config),
                silenceHistogram = encodeSilenceCalibrationHistogram(histogram),
            ))
        },
        onChanged = ::notifyChanged,
    )
    val calibration get() = calibrationBinding.controller

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_PAUSE -> {
                resetBackConfirmation()
                resetRawBackOnPause?.invoke()
                notifyChanged()
            }
            Lifecycle.Event.ON_START -> refreshMoveAvailability()
            Lifecycle.Event.ON_STOP -> moveAvailability.hide()
            Lifecycle.Event.ON_RESUME -> if (batteryObserverInstalled) {
                refreshBattery()
                val request = autoStartPermissionRequest
                autoStartPermissionRequest = null
                if (request != null && featureOwnerReady(request) && !restartAccessMissing) {
                    editSnapshot(snapshot.copy(autoStartAfterRestart = true))
                }
                notifyChanged()
                AutoStartAfterRestart.refresh(context)
            }
            else -> Unit
        }
    }

    /** Called after the renderer and registered Activity Result callback exist. */
    fun start(onChanged: () -> Unit) {
        check(!closed)
        changed = onChanged
        if (!started) {
            started = true
            lifecycle.addObserver(lifecycleObserver)
            batteryObserverInstalled = true
            scope.launch { AutoStartAfterRestart.policy.state.collect { notifyChanged() } }
            AutoStartAfterRestart.refresh(context)
            draftChanged(state)
        }
        notifyChanged()
    }

    fun setActive(active: Boolean) {
        if (closed) return
        if (!active) cancelAutoStartPermissionRequest()
        if (active && !state.active) {
            allFilesAllowed = hasAllFilesAccess()
            audioReadAllowed = hasRecordingAudioReadPermission(context)
        }
        draft.setActive(active)
    }

    fun acceptsInput(renderedActivation: Any = state.activation): Boolean =
        scope.isActive && draft.acceptsInput(renderedActivation, isPanelActive())

    val ownsHydrationBack: Boolean
        get() = scope.isActive && state.hydrationPending && isPanelActive()

    fun canNavigateWhileHydrating(renderedActivation: Any): Boolean {
        val current = state
        // Saved drafts and directory results may still be waiting behind the durable read.
        return ownsHydrationBack && current.activation === renderedActivation &&
            !current.persisting && !current.hasUnsavedChanges && !quickTileEditorState.editorOpen &&
            !notificationDurationInteraction.pending && !calibration.running &&
            !draft.directoryPicker.hasPendingSelection && (current.hydrated || draft.saveDraft().isEmpty())
    }

    fun canUseHydrationToolbarBack(renderedActivation: Any = state.activation): Boolean =
        view.isAttachedToWindow && view.hasWindowFocus() && canNavigateWhileHydrating(renderedActivation)

    fun featureOwnerReady(renderedActivation: Any = state.activation): Boolean = acceptsInput(renderedActivation) && !state.persisting &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && view.isAttachedToWindow

    fun featureInputReady(renderedActivation: Any = state.activation): Boolean = featureOwnerReady(renderedActivation) && view.hasWindowFocus()

    fun tileCapacityDraftReady(): Boolean {
        val current = state
        val values = current.displayed
        return !settingsTileCapacityDraftChanged(current.baseline, values.snapshot,
            values.oneShotTimeText, values.loopingTimeText, values.oneShotSizeText, values.loopingSizeText)
    }

    fun tileActionRevision(): Long? {
        val current = state
        return current.editRevision.takeIf { featureOwnerReady(current.activation) }
    }
    fun tileActionAdmission(): Long? = tileActionRevision()?.takeIf { view.hasWindowFocus() }
    fun tileDraftRevision(): Long? = tileActionRevision()?.let {
        settingsTileDurationRevision(it, tileCapacityDraftReady())
    }
    fun tileDraftAdmission(): Long? = tileDraftRevision()?.takeIf { view.hasWindowFocus() }
    fun notificationEditRevision(): Long? {
        val current = state
        return current.editRevision.takeIf { featureInputReady(current.activation) && snapshot.quickSaveEnabled }
    }

    /** Wheel/tile owners call this after their complete state transition, not on every draw. */
    fun childInteractionChanged() {
        if (closed) return
        resetBackConfirmation()
        val current = state
        if (!current.active) quickTileEditorState.closeEditor()
        else quickTileEditorState.restorePendingDraft(current.hydrated && current.interactionReady)
        notifyChanged()
    }

    private fun currentSaveAdmission(): SettingsSaveAdmission? {
        if (!acceptsInput() || quickTileEditorState.editorOpen || notificationDurationInteraction.pending) return null
        val current = state
        return settingsSaveAdmission(
            active = isPanelActive() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                view.isAttachedToWindow && view.hasWindowFocus(),
            ownerActive = scope.isActive,
            restorationConflict = false,
            panelOwner = current.activation,
            editRevision = current.editRevision,
        )
    }

    val settingsCommitBlocked: Boolean
        get() = state.persisting || calibration.running || quickTileEditorState.editorOpen ||
            notificationDurationInteraction.pending || autoStartPermissionRequest != null

    suspend fun persistSettings(): Boolean {
        if (settingsCommitBlocked) return false
        val admission = currentSaveAdmission() ?: return false
        val attempt = draft.beginPersistence() ?: return false
        try {
            errors = NativeSettingsRetentionErrors()
            notifyChanged()
            val preflight = runDurableUiAttempt {
                readSettingsRetentionPreflight(admission, { retentionMutationIsSafe(context) }, ::currentSaveAdmission) ==
                    SettingsRetentionPreflightResult.READY
            }
            if (!preflight.succeeded) {
                if (currentSaveAdmission() == admission) feedback(R.string.recorder_state_persist_failed, preflight.failure)
                return false
            }
            val current = state
            val validated = validateNativeSettingsSave(current.baseline, current.displayed)
            errors = validated.errors
            validated.feedback?.let(::feedback)
            val submittedDraft = validated.draft ?: run { notifyChanged(); return false }
            val submission = draft.submission(attempt, submittedDraft)
            val committed = persistence.persist(current.baseline, submission, malformedSilence) ?: return false
            val committedFormat = committed.format
            if (submission.snapshot.silenceGate != current.baseline.silenceGate) malformedSilence = null
            val mayContinue = draft.committed(submission, committedFormat, committed.autoStartAfterRestart)
            val saved = submission.snapshot
            val outputLimit = exportDurationLimitExactSeconds(
                committedFormat, ExportCodec.PCM_16, saved.sampleRate,
                requireNotNull(saved.channelMode).channelCount, saved.sampleFormat,
            ).toInt().coerceAtMost(86_400)
            if (saved.quickSaveEnabled && saved.quickSaveSeconds > outputLimit) {
                AppFeedbackCenter.post(context.getString(R.string.feature_duration_shortened,
                    committedFormat.name, formatRetentionTimeInput(outputLimit.toLong())))
            }
            return mayContinue
        } finally {
            draft.finishPersistence(attempt)
        }
    }

    fun done(renderedActivation: Any) {
        val current = state
        if (!acceptsInput(renderedActivation) || !current.hasUnsavedChanges || settingsCommitBlocked) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val currentVisibleOwner: () -> Any? = {
                val visible = state
                visible.activation.takeIf { visible.active && isPanelActive() && scope.isActive }
            }
            runSettingsSaveContinuation(
                submittedOwner = renderedActivation,
                persistSettings = ::persistSettings,
                currentVisibleOwner = currentVisibleOwner,
                onSaved = {
                    finishSettingsSaveHandoff(renderedActivation, currentVisibleOwner, releaseInputFocus, onBack)
                },
            )
        }
    }

    fun navigateBack(renderedActivation: Any) {
        if (!acceptsInput(renderedActivation)) {
            if (ownsHydrationBack && state.activation === renderedActivation && !state.persisting &&
                !notificationDurationInteraction.pending && quickTileEditorState.editorOpen) {
                if (quickTileEditorState.closeEditor()) {
                    resetBackConfirmation()
                    notifyChanged()
                }
            } else if (canNavigateWhileHydrating(renderedActivation)) leaveSettings()
            return
        }
        when {
            state.persisting || notificationDurationInteraction.pending -> resetBackConfirmation()
            quickTileEditorState.editorOpen -> {
                resetBackConfirmation(); quickTileEditorState.closeEditor(); notifyChanged()
            }
            calibration.running -> { resetBackConfirmation(); calibration.cancel() }
            state.hasUnsavedChanges -> {
                if (backConfirmation.confirm(SystemClock.uptimeMillis(), state.editRevision)) {
                    undo()
                    leaveSettings()
                } else {
                    backHint = Any()
                    notifyChanged()
                    view.announceForAccessibility(context.getString(R.string.settings_back_discard_hint))
                }
            }
            else -> leaveSettings()
        }
    }

    private fun leaveSettings() {
        releaseInputFocus()
        onBack()
    }

    /** The visible Undo action is explicit; it never arms the system-Back confirmation. */
    fun navigationAction(renderedActivation: Any) {
        if (!acceptsInput(renderedActivation)) {
            if (canUseHydrationToolbarBack(renderedActivation)) leaveSettings()
            return
        }
        if (state.hasUnsavedChanges && !state.persisting &&
            !quickTileEditorState.editorOpen && !calibration.running && !notificationDurationInteraction.pending
        ) undo() else navigateBack(renderedActivation)
    }

    private fun resetBackConfirmation() {
        backConfirmation.reset()
        backHint = null
    }

    private fun undo() {
        cancelAutoStartPermissionRequest()
        resetBackConfirmation()
        val current = state
        if (!current.hasUnsavedChanges) return
        errors = NativeSettingsRetentionErrors()
        audioOptions = nativeSettingsAudioOptions(current.baseline, routes)
        draft.undo()
        refreshBattery()
        refreshMoveAvailability()
    }

    fun themeChanged(owner: Any, value: AppThemeMode): Boolean {
        if (!acceptsInput(owner)) return false
        val current = snapshot
        if (value == current.themeMode) return true
        // Publish the edit with its preview palette so the retained rows need one visual bind.
        draftReconciliationDepth++
        try {
            editSnapshot(current.copy(themeMode = value))
            draft.previewTheme(value)
        } finally {
            draftReconciliationDepth--
        }
        notifyChanged()
        return true
    }

    fun retentionModeChanged(owner: Any, mode: RetentionMode): Boolean {
        if (!acceptsInput(owner)) return false
        val current = snapshot
        val change = settingsRetentionModeChange(current.retentionMode, mode) ?: return false
        editSnapshot(current.copy(retentionMode = change.mode))
        return true
    }

    fun oneShotTimeChanged(owner: Any, raw: String) {
        if (!acceptsInput(owner)) return
        errors = errors.copy(oneShotTime = null)
        val values = state.displayed
        draft.edited(values.copy(oneShotTimeText = raw, snapshot = values.snapshot.copy(
            oneShotRetentionTime = parseRetentionTimeSeconds(raw) ?: values.snapshot.oneShotRetentionTime)))
    }

    fun loopingTimeChanged(owner: Any, raw: String) {
        if (!acceptsInput(owner)) return
        errors = errors.copy(loopingTime = null)
        val values = state.displayed
        draft.edited(values.copy(loopingTimeText = raw, snapshot = values.snapshot.copy(
            loopingRetentionTime = parseRetentionTimeSeconds(raw) ?: values.snapshot.loopingRetentionTime)))
    }

    fun oneShotSizeChanged(owner: Any, raw: String) {
        if (!acceptsInput(owner)) return
        errors = errors.copy(oneShotSize = null)
        val values = state.displayed
        val bytes = parseRetentionSizeMib(raw)?.takeIf { it >= 0.0 }?.let(::rawMegabytesToBytes)
        draft.edited(values.copy(oneShotSizeText = raw, snapshot = values.snapshot.copy(
            oneShotRetentionSizeBytes = bytes ?: values.snapshot.oneShotRetentionSizeBytes)))
    }

    fun loopingSizeChanged(owner: Any, raw: String) {
        if (!acceptsInput(owner)) return
        errors = errors.copy(loopingSize = null)
        val values = state.displayed
        val bytes = parseRetentionSizeMib(raw)?.takeIf { it >= 0.0 }?.let(::rawMegabytesToBytes)
        draft.edited(values.copy(loopingSizeText = raw, snapshot = values.snapshot.copy(
            loopingRetentionSizeBytes = bytes ?: values.snapshot.loopingRetentionSizeBytes)))
    }

    fun channelChanged(owner: Any, value: ChannelMode) {
        if (!acceptsInput(owner)) return
        val next = snapshot.copy(channelMode = value)
        audioOptions = nativeSettingsAudioOptions(next, routes)
        editSnapshot(next)
    }

    fun sampleFormatChanged(owner: Any, value: PcmSampleFormat) {
        if (!acceptsInput(owner)) return
        editResolvedAudio(snapshot.copy(sampleFormat = value))
    }

    fun sampleRateChanged(owner: Any, value: Int) {
        if (acceptsInput(owner)) editSnapshot(snapshot.copy(sampleRate = value))
    }

    fun sourceChanged(owner: Any, value: AudioSourceMode) {
        if (!acceptsInput(owner)) return
        editResolvedAudio(snapshot.copy(source = value))
    }

    fun routeChanged(owner: Any, value: InputRouteMode) {
        if (!acceptsInput(owner)) return
        editResolvedAudio(snapshot.copy(route = value))
    }

    fun outputCompressionChanged(owner: Any, enabled: Boolean) {
        if (featureInputReady(owner)) editSnapshot(
            snapshot.copy(format = if (enabled) ExportFormat.FLAC else ExportFormat.WAV),
            explicitOutputChoice = true,
        )
    }

    fun compressionLevelChanged(owner: Any, level: Int) {
        if (featureInputReady(owner)) editSnapshot(snapshot.copy(flacCompression = level))
    }

    fun silenceChanged(owner: Any, rendered: SilenceGateConfig, revision: Long, next: SilenceGateConfig) {
        if (!featureInputReady(owner)) return
        val current = state
        val value = current.displayed.snapshot
        if (decodeSilenceGate(value.silenceGate) == rendered && current.editRevision == revision)
            editSnapshot(value.copy(silenceGate = encodeSilenceGate(next)))
    }

    fun beginTimedCalibration() {
        val current = state
        calibration.beginTimed(decodeSilenceGate(current.displayed.snapshot.silenceGate),
            current.baseline.silenceCalibrationInput())
    }
    fun beginHeldCalibration(): Boolean {
        if (calibration.running) return false
        val current = state
        calibration.beginHeld(decodeSilenceGate(current.displayed.snapshot.silenceGate), current.baseline.silenceCalibrationInput())
        return calibration.running && calibration.holding
    }

    fun notificationEnabledChanged(owner: Any, enabled: Boolean) {
        if (featureInputReady(owner)) editSnapshot(snapshot.copy(quickSaveEnabled = enabled))
    }

    /** The wheel publishes after its binding accepts the receipt, including terminal/error paths. */
    fun notificationSecondsChanged(seconds: Int) {
        // Rebinding this wheel synchronously would invalidate its own admitted commit.
        // Keep the draft/revision current, then let childInteractionChanged publish the result.
        draftReconciliationDepth++
        try {
            editSnapshot(snapshot.copy(quickSaveSeconds = seconds))
        } finally {
            draftReconciliationDepth--
        }
    }

    private fun editSnapshot(next: SettingsSnapshot, explicitOutputChoice: Boolean = false) {
        draft.edited(state.displayed.copy(snapshot = next), explicitOutputChoice)
    }

    private fun editResolvedAudio(next: SettingsSnapshot) {
        val current = state.displayed
        val resolved = resolveNativeSettingsRestoredDraft(current.copy(snapshot = next), routes,
            fallbackRate = current.snapshot.sampleRate)
        audioOptions = nativeSettingsAudioOptions(resolved.snapshot, routes)
        draft.edited(resolved)
    }

    fun useDefaultDirectory(owner: Any) {
        if (!acceptsInput(owner)) return
        draft.directoryPicker.retire()
        editSnapshot(snapshot.copy(exportDirectoryUri = null))
    }

    fun chooseDirectory(owner: Any) {
        if (!acceptsInput(owner) || state.persisting || !draft.directoryPicker.beginRequest()) return
        try {
            // The picker expects a document location; its returned/stored authority remains a tree.
            val initial = snapshot.exportDirectoryUri?.let { value ->
                val tree = Uri.parse(value)
                DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            } ?: DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                "primary:${Environment.DIRECTORY_MUSIC}/${APP_STORAGE_FOLDER_NAME}")
            launchDirectory(initial)
        } catch (error: RuntimeException) {
            draft.directoryPicker.receiveResult(null)
            feedback(R.string.cant_access_folder, error)
        }
    }

    /** Registered launcher calls this even when its originating activation has retired. */
    fun receiveDirectoryResult(treeUri: Uri?) {
        if (!isPanelActive()) draft.directoryPicker.setPanelActive(false)
        if (treeUri == null || !draft.directoryPicker.acceptsResult) {
            applyDirectoryResult(null)
            return
        }
        val canonicalTree = canonicalDocumentTreeId(treeUri.toString())?.let(Uri::parse)
        if (canonicalTree == null) {
            applyDirectoryResult(null)
            feedback(R.string.failure_folder_result)
            return
        }
        val permissionTaken = runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        if (permissionTaken.isFailure) {
            applyDirectoryResult(null)
            feedback(R.string.cant_access_folder, permissionTaken.exceptionOrNull())
            return
        }
        applyDirectoryResult(canonicalTree.toString())
    }

    private fun applyDirectoryResult(canonicalTree: String?) {
        draft.receiveDirectoryResult(canonicalTree)
        if (ownsHydrationBack) notifyChanged()
    }

    fun reviewAllFilesAccess(owner: Any) {
        if (!featureInputReady(owner)) return
        if (!openAllFilesAccessReview(context)) feedback(R.string.no_app_available)
    }

    fun reviewAudioReadAccess(owner: Any) {
        if (!featureInputReady(owner) || recordingAudioReadPermission() == null) return
        if (!openRecordingAudioAccessReview(context)) feedback(R.string.no_app_available)
    }

    fun reviewBattery(owner: Any) {
        if (!acceptsInput(owner)) return
        if (!openBatteryOptimizationReview(context)) feedback(R.string.no_app_available)
    }

    fun reviewResumeNotifications(owner: Any) {
        if (!acceptsInput(owner)) return
        try {
            context.startActivity(BootResumeNotification.reviewIntent(context))
        } catch (error: ActivityNotFoundException) {
            feedback(R.string.settings_notification_access_failed, error)
        } catch (error: SecurityException) {
            feedback(R.string.settings_notification_access_failed, error)
        }
    }

    fun reviewRestartAccess(owner: Any) {
        if (!acceptsInput(owner)) return
        try {
            context.startActivity(BootResumeActivity.overlayReviewIntent(context))
        } catch (error: ActivityNotFoundException) {
            feedback(R.string.settings_restart_access_failed, error)
        } catch (error: SecurityException) {
            feedback(R.string.settings_restart_access_failed, error)
        }
    }

    fun autoStartChanged(owner: Any, enabled: Boolean) {
        if (!featureInputReady(owner) || !autoStartChoice.loaded) return
        if (enabled && (autoStartChoice.saving || autoStartPermissionPending)) return
        cancelAutoStartPermissionRequest()
        if (!enabled || BootResumeActivity.overlayAvailable(context)) {
            editSnapshot(snapshot.copy(autoStartAfterRestart = enabled))
            return
        }
        autoStartPermissionRequest = owner
        notifyChanged()
        try {
            context.startActivity(BootResumeActivity.overlayReviewIntent(context))
        } catch (error: ActivityNotFoundException) {
            cancelAutoStartPermissionRequest()
            feedback(R.string.settings_restart_access_failed, error)
        } catch (error: SecurityException) {
            cancelAutoStartPermissionRequest()
            feedback(R.string.settings_restart_access_failed, error)
        }
    }

    private fun cancelAutoStartPermissionRequest() {
        if (autoStartPermissionRequest == null) return
        autoStartPermissionRequest = null
        notifyChanged()
    }

    fun moveExistingRecordings(renderedActivation: Any) {
        if (!acceptsInput(renderedActivation) || !canMove || settingsCommitBlocked) return
        val current = state
        val moveTargetTreeUri = current.displayed.snapshot.exportDirectoryUri?.let(Uri::parse)
        val appContext = context.applicationContext
        val appResources = appContext.resources
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // A Move action first commits the exact Settings snapshot that selected this target.
            // Once that commit succeeds, the physical batch and its process-level terminal result
            // outlive Activity/Compose cancellation. The repository already pins moveTargetTreeUri
            // for the full batch, so newer Settings edits cannot retarget work already accepted.
            val moveStarted = runCommittedSettingsMove(
                persistSettings = ::persistSettings,
                move = {
                    canMove = false
                    notifyChanged()
                    RecordingRepository.moveAllToDirectory(appContext, moveTargetTreeUri)
                },
                onTerminal = { outcome ->
                    outcome.fold(
                        onSuccess = { result ->
                            val messageParts = buildList {
                                if (result.moved > 0) {
                                    add(
                                        appResources.getQuantityString(
                                            R.plurals.move_recordings_done, result.moved, result.moved,
                                        ),
                                    )
                                }
                                if (result.failed > 0) {
                                    add(
                                        appResources.getQuantityString(
                                            R.plurals.move_recordings_failed_count, result.failed, result.failed,
                                        ),
                                    )
                                }
                                if (result.cleanupFailed > 0) {
                                    add(
                                        appResources.getQuantityString(
                                            R.plurals.move_recordings_cleanup_failed,
                                            result.cleanupFailed, result.cleanupFailed,
                                        ),
                                    )
                                }
                                if (result.hasFailures) add(appResources.getString(R.string.failure_reason_unknown))
                            }
                            val message = messageParts.joinToString(" ").ifBlank {
                                appResources.getString(R.string.move_recordings_none)
                            }
                            AppFeedbackCenter.post(
                                message,
                                if (result.hasFailures) FeedbackTone.ERROR else FeedbackTone.SUCCESS,
                            )
                        },
                        onFailure = { error ->
                            AppFeedbackCenter.post(
                                actionableErrorMessage(context, appResources.getString(R.string.move_recordings_failed), error),
                                FeedbackTone.ERROR,
                            )
                        },
                    )
                },
            )
            if (!moveStarted) return@launch
            refreshMoveAvailability(forceRefresh = true)
        }
    }

    private fun refreshBattery() {
        batteryOptimizationRestricted = !isIgnoringBatteryOptimizations(context)
        resumeNotificationBlocked = !BootResumeNotification.deliveryAvailable(context)
        restartAccessMissing = !BootResumeActivity.overlayAvailable(context)
        allFilesAllowed = hasAllFilesAccess()
        audioReadAllowed = hasRecordingAudioReadPermission(context)
        notifyChanged()
    }

    private fun refreshMoveAvailability(forceRefresh: Boolean = false) {
        val current = state
        if (!current.active || !current.interactionReady ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            moveAvailability.hide()
            return
        }
        val target = getOutputDirectoryId(context.applicationContext, current.displayed.snapshot.exportDirectoryUri?.let(Uri::parse))
        if (forceRefresh) moveRevision++
        moveAvailability.request(target, moveRevision)
    }

    private fun draftChanged(current: SettingsDraftPresentation) {
        if (!started || closed) return
        draftReconciliationDepth++
        try {
            val old = previousPresentation
            previousPresentation = current
            if (old == null || old.activation !== current.activation || old.editRevision != current.editRevision ||
                old.persisting != current.persisting || !current.hasUnsavedChanges || !current.active)
                resetBackConfirmation()
            if (old == null || old.active != current.active || old.interactionReady != current.interactionReady ||
                old.persisting != current.persisting || old.editRevision != current.editRevision ||
                old.calibrationResetRevision != current.calibrationResetRevision) calibration.cancel()
            if (old == null || old.displayed.snapshot.silenceCalibrationInput() !=
                current.displayed.snapshot.silenceCalibrationInput() ||
                old.calibrationResetRevision != current.calibrationResetRevision) calibration.cancel(clearMeasurement = true)
            if (old == null || old.active != current.active || old.interactionReady != current.interactionReady) {
                if (!current.active || !current.interactionReady) releaseInputFocus()
            }
            if (current.hydrated && (old == null ||
                old.displayed.snapshot.exportDirectoryUri != current.displayed.snapshot.exportDirectoryUri ||
                old.hydrated != current.hydrated)) {
                exportPathText = describeOutputDirectory(context, current.displayed.snapshot.exportDirectoryUri?.let(Uri::parse))
            }
            if (old != null && old.hasUnsavedChanges && !current.hasUnsavedChanges &&
                old.calibrationResetRevision != current.calibrationResetRevision) errors = NativeSettingsRetentionErrors()
            serviceBinding.bind(current.active, current.persisting)
            if (old == null || old.active != current.active || old.interactionReady != current.interactionReady ||
                old.displayed.snapshot.exportDirectoryUri != current.displayed.snapshot.exportDirectoryUri) {
                refreshMoveAvailability()
            }
            restartHydrationEffect(current.active, current.persisting)
        } finally {
            draftReconciliationDepth--
        }
        // The controller's following child-readiness callback publishes the reconciled state.
        // start() is the only direct caller and publishes after this method returns as well.
    }

    private fun restartHydrationEffect(active: Boolean, persisting: Boolean) {
        if (hydrationEffectInitialized && hydrationActive == active && hydrationPersisting == persisting) return
        hydrationEffectInitialized = true
        hydrationActive = active
        hydrationPersisting = persisting
        hydrationJob?.cancel()
        val next = scope.launch(start = CoroutineStart.LAZY) {
            var retryDelayMillis = DURABLE_UI_RETRY_INITIAL_MILLIS
            var failureReported = false
            while (draft.needsHydration) {
                val revision = state.editRevision
                val hydrated = runDurableUiAttempt {
                    var readMalformedSilence: DurablePreferenceValueSnapshot? = null
                    val result = draft.hydrate(
                        readDurable = {
                            val stored = persistence.readStoredConfiguration()
                            readMalformedSilence = stored.malformedSilence
                            routes = supportedInputRouteModes(context)
                            val resolved = resolveNativeSettingsBaseline(stored, routes,
                                fallbackRate = snapshot.sampleRate.takeIf { it > 0 } ?: 48_000)
                            audioOptions = nativeSettingsAudioOptions(resolved.normalized.snapshot, routes)
                            resolved
                        },
                        restoreFields = {
                            val resolved = resolveNativeSettingsRestoredDraft(it, routes,
                                fallbackRate = audioOptions.rates.first())
                            audioOptions = nativeSettingsAudioOptions(resolved.snapshot, routes)
                            resolved
                        },
                    )
                    if (result == SettingsDraftHydrationResult.APPLIED) {
                        if (readMalformedSilence != null && readMalformedSilence != malformedSilence) {
                            feedback(R.string.silence_invalid_settings)
                        }
                        malformedSilence = readMalformedSilence
                        refreshBattery()
                    }
                    result == SettingsDraftHydrationResult.APPLIED
                }
                if (hydrated.succeeded) break
                if (!settingsHydrationMayApply(revision, state.editRevision)) {
                    if (draft.needsHydration) {
                        retryDelayMillis = DURABLE_UI_RETRY_INITIAL_MILLIS
                        continue
                    }
                    break
                }
                if (!failureReported) {
                    feedback(R.string.recorder_state_persist_failed, hydrated.failure)
                    failureReported = true
                }
                delay(retryDelayMillis)
                retryDelayMillis = nextDurableUiRetryDelayMillis(retryDelayMillis)
            }
        }
        hydrationJob = next
        next.start()
    }

    private fun feedback(resource: Int, failure: Throwable? = null) {
        val operation = context.getString(resource)
        AppFeedbackCenter.post(if (failure != null || resource == R.string.recorder_state_persist_failed)
            actionableErrorMessage(context, operation, failure) else operation, FeedbackTone.ERROR)
    }

    private fun notifyChanged() {
        if (started && !closed && draftReconciliationDepth == 0) changed()
    }

    fun saveDraft(): List<Any> = draft.saveDraft()
    fun saveDirectoryPicker(): List<Any> = draft.saveDirectoryPicker()
    fun saveTileEditor(): List<Any> = quickTileEditorState.save(state.active && isPanelActive())

    override fun close() {
        if (closed) return
        closed = true
        resetRawBackOnPause = null
        cancelAutoStartPermissionRequest()
        draft.directoryPicker.setPanelActive(false)
        draft.dispose()
        lifecycle.removeObserver(lifecycleObserver)
        calibrationBinding.close()
        moveAvailability.close()
        serviceBinding.close()
        hydrationJob?.cancel()
        scope.cancel()
        changed = {}
    }
}
