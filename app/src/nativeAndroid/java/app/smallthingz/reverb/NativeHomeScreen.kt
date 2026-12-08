package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeClearProgress
import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone
import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.NativeHomeReadouts
import app.smallthingz.nativecomponents.reverb.HomeCaptureSummary
import app.smallthingz.nativecomponents.reverb.HomeSavedSummary
import app.smallthingz.nativecomponents.reverb.HomeSavingSummary
import app.smallthingz.nativecomponents.reverb.RecordingSummaryMetadata

import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeHomeRangeSource
import app.smallthingz.nativecomponents.reverb.NativeHomeFineSeek
import app.smallthingz.nativecomponents.reverb.HomeRangeBackLease
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationEdit
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationModel
import app.smallthingz.nativecomponents.reverb.FeedbackDeadlines.dismissSavedFeedbackAfterTimeout
import app.smallthingz.nativecomponents.reverb.FeedbackTimeout
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotStartSeconds
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotEndSeconds

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.homeRangeEndpointsValid
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.DurationBounds
import app.smallthingz.reverb.ReverbService.BufferSlot
import java.io.Closeable
import java.lang.ref.WeakReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.launch

/** The recorder owns capture, durable buffers and accepted exports. Home owns only a binding,
 * the displayed buffer and any unsubmitted timeline selection for this screen lifetime. */
internal class NativeHomeScreen(
    private val host: NativeScreenHost,
    private val blob: NativeBlobBinding,
    private val incidents: NativeIncidentHistory = NativeIncidentHistory(host.activity),
) : NativeScreen<NativePage> {
    private val activity get() = host.activity
    private val main = Handler(Looper.getMainLooper())
    private val serviceOwner = CaptureServiceUiOwner()
    private var binding: Closeable? = null
    private var foreground: Closeable? = null
    private var service: ReverbService? = null
    private var commands = CaptureCommandUiOwner<ReverbService.UiCaptureCommandResult>()
    private var started = false
    private var closed = false
    private var coveredRangeEpoch: Long? = null
    private val coveredByLibrary get() = coveredRangeEpoch != null
    private var selected: BufferSlot? = null
    private var lastGeneration = Long.MIN_VALUE
    private var pollInFlight: ReverbService.StateCallback? = null
    private var nextRead = 0L
    private var lastAppliedRead = 0L
    private var retiredThroughRead = 0L
    private val requested = mutableSetOf<String>()
    private val releasedOutstanding = mutableSetOf<String>()
    private var pendingPermission: String? = null
    private var deniedPermission: String? = null
    private var reviewingPermission = false
    private var commandPending = false
    // Keep the comparison baseline across rebinds. Only a hydrated connection can display it.
    private var lastSnapshot: State? = null
    private var stateHydrated = false
    private val state get() = if (stateHydrated) lastSnapshot else null
    private var clearDraft: BufferSlot? = null
    private var clearStatus: BufferClearStatus? = null
    private var clearProgressOwner: ClearProgressOwner? = null
    private var detachedClear: DetachedClear? = null
    private var saveReceiver: SaveResultReceiver? = null
    private var savingHere = false
    private val saving get() = savingHere || state?.exporting == true
    private var incidentAlert = false
    private var alertObserver: Job? = null
    private var saved: CaptureSaveStatus.Saved? = null
    private var savedSummary: HomeSavedSummary? = null
    private var savedDeadline: Job? = null
    private var savedObserver: ViewTreeObserver? = null
    private val timeouts by lazy { FeedbackTimeout.bind(activity) }
    private val savedPreDraw = ViewTreeObserver.OnPreDrawListener { updateSavedDeadline(); true }
    private val savedFocus = ViewTreeObserver.OnWindowFocusChangeListener { updateSavedDeadline() }
    private var notice: String? = null
    private var exportPending = false
    private var exportEpoch = 0L
    private data class PreparingRange(val slot: BufferSlot, val selectedAtOpen: BufferSlot, val source: NativeHomeRangeSource?) {
        fun acceptsSelection(selected: BufferSlot) = selected == slot || selected == selectedAtOpen
    }
    private var preparingRange: PreparingRange? = null
    private var draft: ExportDraft? = null
    internal val rangeOpeningSource: NativeHomeRangeSource? get() = preparingRange?.source ?: draft?.openingSource
    private var lastPage: NativePage? = null
    private var capturePageSlot: BufferSlot? = null
    private var bindingSelection = false
    private enum class BlobAction { CAPTURE, BUFFER_SETTINGS, REVIEW_CONFIGURATION }
    private var capturePageTap: BlobAction? = null
    private var capturePageCancel: Boolean? = null
    private var publishedGeneration = Long.MIN_VALUE
    private val readouts = NativeHomeReadouts(ReverbBufferReadoutRows)

    private data class DetachedClear(val owner: WeakReference<ReverbService>, val operation: BufferClearStatus)
    private class ClearProgressOwner(val connection: Long, val operation: Long, val slot: BufferSlot) {
        fun matches(generation: Long, status: BufferClearStatus) =
            connection == generation && operation == status.operationId && slot == status.bufferSlot
    }
    private data class Buffer(val seconds: Float, val bytes: Long, val enabled: Boolean, val full: Boolean = false)
    private data class State(val listening: Boolean, val active: BufferSlot?, val one: Buffer, val loop: Buffer,
        val retention: RetentionMode?, val exporting: Boolean) {
        fun buffer(slot: BufferSlot) = if (slot == BufferSlot.ONE_SHOT) one else loop
        fun matches(listening: Boolean, active: BufferSlot?, oneSeconds: Float, oneBytes: Long,
            loopSeconds: Float, loopBytes: Long, oneEnabled: Boolean, oneFull: Boolean, loopEnabled: Boolean,
            mode: RetentionMode?, exporting: Boolean): Boolean =
            mode != null && retention == mode && this.listening == listening && this.active == active &&
            this.exporting == exporting && one.seconds.toBits() == oneSeconds.toBits() && one.bytes == oneBytes &&
            loop.seconds.toBits() == loopSeconds.toBits() && loop.bytes == loopBytes && one.enabled == oneEnabled &&
            one.full == (oneEnabled && oneFull) && loop.enabled == loopEnabled
    }
    private class ExportDraft(val slot: BufferSlot, val snapshot: ReverbService.TimelineSnapshot,
        val config: ExportUiConfig, var start: String, var end: String, val full: Boolean,
        val openingSource: NativeHomeRangeSource?, var warning: ExportRange? = null) {
        var content: NativeHomeRangeContent? = null
        var preview: NativeHomeRangePreview? = null
        var fine: NativeHomeFineSeek? = null
        var playbackWatch: Job? = null
        var editingEnd = false
        var closingInteractively = false
        val durationCap = exportDurationLimitExactSeconds(config.format, config.codec, config.sampleRate,
            config.channelCount, config.sampleFormat)
        lateinit var beginDuration: () -> NativeHomeDurationEdit?
        var durationEdit: NativeHomeDurationEdit? = null

        fun pinnedEndpoints(out: DoubleArray) {
            val available = snapshot.durationSeconds
            val first = start.toFloat()
            val last = end.toFloat()
            out[0] = rangeSnapshotStartSeconds(available, first, last)
            out[1] = rangeSnapshotEndSeconds(available, first, last)
        }

        fun durationBounds(): DurationBounds? {
            val available = snapshot.durationSeconds
            val first = start.toDoubleOrNull() ?: return null
            val last = end.toDoubleOrNull() ?: return null
            if (!(first >= 0 && first < last && last <= available) || first.toFloat() >= last.toFloat()) return null
            return DurationBounds(available, first.toFloat(), last.toFloat(), editingEnd, durationCap)
        }
    }
    private val rangeFocus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused) suspendRangeInput()
    }

    private val slot get() = selected ?: BufferSlot.ONE_SHOT
    private fun key(slot: BufferSlot) = if (slot == BufferSlot.ONE_SHOT) "one" else "loop"
    private fun label(slot: BufferSlot) = text(if (slot == BufferSlot.ONE_SHOT) R.string.buffer_one_shot else R.string.buffer_loop)
    private fun text(id: Int) = activity.getString(id)
    private fun permissionMissing(): String? = when {
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
            Manifest.permission.RECORD_AUDIO
        requiresLegacyPublicStoragePermission() &&
            activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED ->
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        else -> null
    }

    override fun saveState() = Bundle().apply {
        selected?.let { putByte("buffer", it.storageCode) }
        putStringArrayList("requested", ArrayList(requested))
        if (releasedOutstanding.isNotEmpty()) putStringArrayList("releasedOutstanding", ArrayList(releasedOutstanding))
        putString("pendingPermission", pendingPermission)
        putString("deniedPermission", deniedPermission)
        putBoolean("reviewingPermission", reviewingPermission)
    }
    override fun restoreState(state: Bundle) {
        if (state.containsKey("buffer")) selected = BufferSlot.entries.firstOrNull { it.storageCode == state.getByte("buffer") }
        requested.clear()
        state.getStringArrayList("requested")?.let(requested::addAll)
        releasedOutstanding.clear()
        state.getStringArrayList("releasedOutstanding")?.filterTo(releasedOutstanding, ::isRequiredPermission)
        pendingPermission = state.getString("pendingPermission")
        deniedPermission = state.getString("deniedPermission")
        reviewingPermission = state.getBoolean("reviewingPermission")
        lastPage = null
    }

    private fun needsSettings(permission: String) =
        permission in requested && !activity.shouldShowRequestPermissionRationale(permission)

    private fun isRequiredPermission(permission: String) = permission == Manifest.permission.RECORD_AUDIO ||
        permission == Manifest.permission.WRITE_EXTERNAL_STORAGE && requiresLegacyPublicStoragePermission()

    /** The Activity identifies launched or undelivered released keys before installing the replay callbacks. */
    internal fun restoreReleasedPermissionRequests(requested: Set<String>, outstanding: Set<String>) {
        if (closed) return
        releasedOutstanding.clear()
        outstanding.filterTo(releasedOutstanding, ::isRequiredPermission)
        // A released launcher sets its requested flag before the OS answers. An interrupted first
        // request must still be retryable, so only completed launches become denial history here.
        requested.filterTo(this.requested) { isRequiredPermission(it) && it !in releasedOutstanding }
        publish()
    }

    internal fun receiveReleasedPermissionResult(permission: String, resultCode: Int, data: Intent?): Boolean {
        if (closed || !releasedOutstanding.remove(permission)) return false
        if (resultCode == Activity.RESULT_OK && data != null) {
            val index = data.getStringArrayExtra(RequestMultiplePermissions.EXTRA_PERMISSIONS)?.indexOf(permission) ?: -1
            recordPermissionDecision(permission,
                data.getIntArrayExtra(RequestMultiplePermissions.EXTRA_PERMISSION_GRANT_RESULTS)?.getOrNull(index))
        }
        bindIfPermitted()
        publish()
        return true
    }

    private fun recordPermissionDecision(permission: String, decision: Int?) {
        if (decision != PackageManager.PERMISSION_GRANTED && decision != PackageManager.PERMISSION_DENIED) return
        requested.add(permission)
        if (decision == PackageManager.PERMISSION_DENIED &&
            activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) deniedPermission = permission
    }

    private fun permissionRequestPending() = pendingPermission != null || releasedOutstanding.isNotEmpty() || reviewingPermission

    private fun requestMissingPermission() {
        val permission = permissionMissing() ?: return bindIfPermitted()
        if (permissionRequestPending()) return
        if (needsSettings(permission)) reviewPermissionInSettings() else {
            pendingPermission = permission
            try {
                host.requestPermissions(REQUEST_PERMISSION, arrayOf(permission))
            } catch (failure: RuntimeException) {
                pendingPermission = null
                notice = actionableErrorMessage(activity, text(R.string.no_app_available), failure)
            }
        }
    }

    private fun reviewPermissionInSettings() {
        if (permissionRequestPending()) return
        deniedPermission = null
        if (permissionMissing() == null) return bindIfPermitted()
        reviewingPermission = true
        try {
            host.launchPicker(REVIEW_PERMISSION, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", activity.packageName, null)))
        } catch (failure: RuntimeException) {
            reviewingPermission = false
            notice = actionableErrorMessage(activity, text(R.string.no_app_available), failure)
        }
    }

    override fun permissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray): Boolean {
        if (closed || requestCode != REQUEST_PERMISSION) return false
        val pending = pendingPermission ?: return false
        val index = permissions.indexOf(pending)
        if (permissions.isNotEmpty() && index < 0) return false
        pendingPermission = null
        recordPermissionDecision(pending, results.getOrNull(index))
        bindIfPermitted()
        publish()
        return true
    }

    override fun activityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (closed || requestCode != REVIEW_PERMISSION || !reviewingPermission) return false
        reviewingPermission = false
        bindIfPermitted()
        publish()
        return true
    }

    override fun start() {
        if (closed) return
        if (started) {
            if (coveredByLibrary) revealCoveredRange()
            return
        }
        started = true
        blob.onRenderedBufferChanged = { if (!bindingSelection) publish() }
        blob.onBufferSelectionCommitted = ::commitBufferSelection
        activity.lifecycle.addObserver(pollLifecycle)
        incidents.controller.refreshDisplayTimeZone()
        incidentAlert = incidents.states.value.history.hasAlert
        alertObserver = activity.lifecycleScope.launch {
            incidents.states.collect { state ->
                if (incidentAlert != state.history.hasAlert) {
                    incidentAlert = state.history.hasAlert
                    publish()
                }
            }
        }
        bindIfPermitted()
        publish()
        observeSaved()
    }

    private fun bindIfPermitted() {
        if (!started || binding != null || permissionMissing() != null) return
        binding = serviceOwner.bind(activity, activity, activity.window.decorView, { started && !closed },
            object : CaptureServiceUiOwner.BindingCallbacks {
                override fun connected(connectedService: ReverbService) {
                    if (coveredByLibrary && service === connectedService) return
                    disconnect()
                    service = connectedService
                    clearStatus = detachedClear?.takeIf { it.owner.get() === connectedService }?.operation
                    detachedClear = null
                    foreground = serviceOwner.foregroundLease(connectedService, activity, activity.window.decorView, this@NativeHomeScreen)
                    publish()
                    if (canReadFeedback(connectedService)) {
                        main.postDelayed(poll, 500L)
                        pollServiceFeedback(connectedService)
                    }
                    read(connectedService)
                }
                override fun unavailable(markSavingAsCancelRequested: Boolean) { disconnect(); publish() }
                override fun stopped() { disconnect(); publish() }
            })
    }

    private val poll = object : Runnable {
        override fun run() {
            val recorder = service ?: return
            main.removeCallbacks(this)
            if (canReadFeedback(recorder)) {
                main.postDelayed(this, 500L)
                pollServiceFeedback(recorder)
                read(recorder, periodic = true)
            }
        }
    }

    private val pollLifecycle = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) = poll.run()
        override fun onPause(owner: LifecycleOwner) {
            main.removeCallbacks(poll)
            suspendRangeInput()
        }
    }

    private fun read(recorder: ReverbService, periodic: Boolean = false) {
        if (service !== recorder || !started || closed || coveredByLibrary || (periodic && pollInFlight != null)) return
        val connection = serviceOwner.connectionGeneration
        val request = ++nextRead
        val callback = object : ReverbService.StateCallback {
            override fun awaitingStorage() {
                if (pollInFlight === this) pollInFlight = null
            }
            override fun state(commandGeneration: Long, listeningEnabled: Boolean, activeBufferSlot: BufferSlot?,
                oneShotSeconds: Float, oneShotBytes: Long, loopingSeconds: Float, loopingBytes: Long,
                oneShotIsEnabled: Boolean, oneShotIsFull: Boolean, loopingIsEnabled: Boolean,
                retentionMode: RetentionMode?, exporting: Boolean) {
                if (periodic && pollInFlight !== this) return
                if (periodic) pollInFlight = null
                if (request <= retiredThroughRead || service !== recorder ||
                    !shouldApplyRecorderStateSnapshot(connection, serviceOwner.connectionGeneration,
                        commandGeneration, lastGeneration)) return
                if (commandGeneration == lastGeneration && request <= lastAppliedRead) return
                lastAppliedRead = request
                lastGeneration = commandGeneration
                val previous = lastSnapshot
                if (stateHydrated && previous != null && commandGeneration == publishedGeneration &&
                    previous.matches(listeningEnabled, activeBufferSlot, oneShotSeconds, oneShotBytes, loopingSeconds,
                        loopingBytes, oneShotIsEnabled, oneShotIsFull, loopingIsEnabled, retentionMode, exporting) &&
                    capturePageStillCurrent(previous, recorder)) return
                val resolved = captureResolvedBufferState(retentionMode, oneShotIsEnabled, oneShotIsFull, loopingIsEnabled)
                val next = State(listeningEnabled, activeBufferSlot,
                    Buffer(oneShotSeconds, oneShotBytes, resolved.oneShotEnabled, resolved.oneShotFull),
                    Buffer(loopingSeconds, loopingBytes, resolved.loopingEnabled), retentionMode, exporting)
                if (selected == null) selected = activeBufferSlot ?: defaultStartupBufferSlot(resolved.oneShotEnabled,
                    resolved.oneShotFull, resolved.loopingEnabled)
                else if (previous != null) selected = captureSelectedBufferAfterRecorderState(slot,
                    previous.listening, previous.active, listeningEnabled, activeBufferSlot)
                lastSnapshot = next
                stateHydrated = true
                publish()
            }
        }
        if (periodic) pollInFlight = callback
        recorder.getState(callback)
    }

    private fun canReadFeedback(recorder: ReverbService) = started && !closed && !coveredByLibrary && service === recorder &&
        host.isCurrentRoute && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun pollServiceFeedback(recorder: ReverbService) {
        val status = recorder.currentBufferClearStatus()
        val active = status?.takeIf { it.phase.isActive }
        val terminal = status?.takeIf { it.phase.isTerminal && it.operationId == clearStatus?.operationId }
        // The service's pending-error slot also covers failures that happened while Home was unbound.
        // Read it independently of recorder hydration, which can wait indefinitely for storage.
        val error = recorder.consumePendingError() ?: if (terminal?.phase == BufferClearPhase.FAILED && notice == null)
            text(R.string.clear_buffer_failed) else null
        val changed = updateClearProgress(active) || error != null && error != notice
        if (error != null) {
            notice = error
            suspendRangeInput()
        }
        if (terminal?.phase == BufferClearPhase.CANCELLED)
            AppFeedbackCenter.post(text(R.string.clear_buffer_cancelled), FeedbackTone.INFO)
        if (changed) publish()
    }

    private fun updateClearProgress(status: BufferClearStatus?): Boolean {
        val previous = clearProgressOwner
        val generation = serviceOwner.connectionGeneration
        val next = when {
            status == null -> null
            previous?.matches(generation, status) == true -> previous
            else -> ClearProgressOwner(generation, status.operationId, status.bufferSlot)
        }
        val changed = previous !== next || clearStatus != status
        clearProgressOwner = next
        clearStatus = status
        return changed
    }

    private fun disconnect() {
        clearProgressOwner = null
        val lostCoveredRange = liveCoveredRangeId() != null
        if (coveredByLibrary) lastPage = null
        service?.let { recorder ->
            detachedClear = clearStatus?.let { DetachedClear(WeakReference(recorder), it) }
        }
        blob.source(null, null, Long.MIN_VALUE, false, false, null)
        main.removeCallbacks(poll)
        pollInFlight = null
        commands.retire()
        commands = CaptureCommandUiOwner()
        foreground?.close()
        foreground = null
        service = null
        commandPending = false
        lastGeneration = Long.MIN_VALUE
        stateHydrated = false
        clearDraft = null
        clearStatus = null
        abandonDraft()
        saveReceiver?.detachUi()
        saveReceiver = null
        savingHere = false
        if (lostCoveredRange) host.invalidate()
    }

    /** A warm recording notification can cover a pinned editor until Home is revealed or the Activity stops. */
    internal fun coverRangeForLibrary(): Boolean {
        val d = draft ?: return false
        val content = d.content ?: return false
        if (!started || closed || coveredByLibrary || !host.isCurrentRoute || service == null || saving ||
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        coveredRangeEpoch = exportEpoch
        d.closingInteractively = false
        main.removeCallbacks(poll)
        retiredThroughRead = nextRead
        pollInFlight = null
        content.setCovered(true)
        suspendRangeInput()
        blob.source(null, null, Long.MIN_VALUE, false, false, null)
        stopSavedObservation()
        return true
    }

    private fun liveCoveredRangeId(): String? {
        // Both replacing the service and abandoning the draft retire its export epoch.
        if (!started || closed || service == null || coveredRangeEpoch != exportEpoch) return null
        return draft?.content?.id
    }

    internal fun coveredRangePreviewPage(): NativePage? {
        val id = liveCoveredRangeId() ?: return null
        return buildPage().takeIf { page ->
            page.sheet == null && page.items.any { it.kind == "library-range" && it.id == id }
        }
    }

    private fun revealCoveredRange() {
        coveredRangeEpoch = null
        draft?.content?.setCovered(false)
        bindIfPermitted()
        // The same connection may have finished a command or latched a service error while hidden.
        poll.run()
        publish()
        observeSaved()
    }

    override fun stop() {
        if (!started) return
        started = false
        coveredRangeEpoch = null
        blob.onRenderedBufferChanged = null
        blob.onBufferSelectionCommitted = null
        activity.lifecycle.removeObserver(pollLifecycle)
        alertObserver?.cancel()
        alertObserver = null
        stopSavedObservation()
        val old = binding
        binding = null
        if (old != null) old.close() else disconnect()
        lastPage = null
    }
    override fun close() {
        closed = true
        stop()
        detachedClear = null
        clearSaved()
    }

    private fun publish() {
        if (!started || closed || coveredByLibrary) return
        if (preparingRange?.acceptsSelection(slot) == false) abandonDraft()
        // bind may synchronously change the rendered face. This publication already includes it.
        bindingSelection = true
        try { blob.bindBufferSelection(slot, saving) } finally { bindingSelection = false }
        val next = buildPage()
        val face = blob.renderedBuffer
        val active = state?.takeIf { preparingRange == null && draft?.content == null && it.listening && it.active == face }?.active
        val displayed = state?.buffer(face)
        blob.source(service, active, lastGeneration, displayed?.full == true, displayed?.enabled == true,
            face.takeIf { hasAudio(state, displayed) })
        publishedGeneration = lastGeneration
        if (next != lastPage || next.homeCaptureSummary !== lastPage?.homeCaptureSummary) {
            lastPage = next
            host.invalidate()
        }
    }

    override fun page() = lastPage?.takeUnless {
        it.homeCaptureSummary != null && (!canPublishCaptureSummary() || permissionMissing() != null ||
            (it.homeCaptureSummary is HomeSavingSummary && service == null))
    } ?: buildPage().also { lastPage = it }

    override fun themeChanged() {
        readouts.invalidate()
        lastPage = null
        publish()
    }
    private fun busy() = saving || saveReceiver != null || exportPending || clearStatus != null
    private fun hasAudio(s: State?, b: Buffer?) =
        s?.retention != null && b?.enabled == true && b.seconds > 0f && !busy()

    private fun maySubmitCapture(s: State, slot: BufferSlot, recorder: ReverbService): Boolean {
        val action = captureBlobTapAction(slot, s.listening, s.active, s.one.enabled, s.one.full, s.loop.enabled)
        return action != CaptureBlobTapAction.NONE || recorder.canRetryCaptureConfiguration()
    }

    private fun blobAction(s: State?, slot: BufferSlot): BlobAction? {
        val recorder = service ?: return null
        if (s == null || commandPending || busy()) return null
        if (!s.buffer(slot).enabled) {
            return if (recorder.isCaptureConfigurationUnavailable()) BlobAction.REVIEW_CONFIGURATION
            else BlobAction.BUFFER_SETTINGS
        }
        return BlobAction.CAPTURE.takeIf { maySubmitCapture(s, slot, recorder) }
    }

    // A repeated recorder sample can still coincide with a changed grant, retry or cancel capability.
    private fun capturePageStillCurrent(s: State, recorder: ReverbService): Boolean =
        lastPage != null && capturePageSlot == blob.renderedBuffer && permissionMissing() == null &&
            capturePageTap == blobAction(s, blob.renderedBuffer) &&
            capturePageCancel?.let { it != recorder.currentExportCancellable() } != true

    private fun canPublishCaptureSummary(): Boolean =
        started && !closed && !coveredByLibrary && host.isCurrentRoute &&
            preparingRange == null && draft == null && clearDraft == null && clearStatus == null && notice == null

    private fun buildPage(): NativePage {
        capturePageSlot = null
        capturePageCancel = null
        val missing = permissionMissing()
        if (deniedPermission != null && (missing == null || missing != deniedPermission &&
                activity.checkSelfPermission(checkNotNull(deniedPermission)) == PackageManager.PERMISSION_GRANTED))
            deniedPermission = null
        val sheet = confirmation(missing)
        val nav = NativeItem("nav:library", text(R.string.files_tab), enabled = missing != null || !saving)
        val toolbar = listOf(
            NativeItem("nav:incidents", text(R.string.open_incidents), checked = incidentAlert),
            NativeItem("nav:about", text(R.string.app_name)),
            NativeItem("nav:settings", text(R.string.open_settings)),
        )
        if (missing != null) return NativePage(text(R.string.permission_required), toolbar + listOf(
            NativeItem("permission.detail", permissionMessage(missing), kind = "text"),
            NativeItem("permission.allow", text(if (needsSettings(missing)) R.string.open_settings else R.string.allow),
                enabled = !permissionRequestPending()), nav), sheet = sheet)
        preparingRange?.let { pending -> return NativePage(text(R.string.export_range_title), listOf(
            NativeItem("range.heading", text(R.string.export_range_title), kind = "heading"),
            NativeItem("range.preparing", text(R.string.preparing_audio_selection), kind = "text"),
            NativeItem("range.buffer", label(pending.slot), kind = "text"),
            NativeItem("draft.cancel", text(R.string.common_cancel)),
            NativeItem("range.submit", text(R.string.export), enabled = false)), sheet = sheet) }
        draft?.takeUnless { it.full }?.let { d ->
            val content = checkNotNull(d.content)
            val valid = validRange(d)
            val duration = d.durationBounds()
            val fine = checkNotNull(d.fine).model(valid && d.durationEdit == null)
            return NativePage(text(R.string.export_range_title), listOf(
                NativeItem("range.heading", text(R.string.export_range_title), kind = "heading"),
                NativeItem("range.duration", text(R.string.range_export_duration),
                    if (duration == null) "—" else formatShortTimer(duration.seconds.toFloat()),
                    kind = if (duration == null) "text" else "home-duration",
                    enabled = duration != null && duration.maximum > 0.0, durationWheel = duration?.let {
                        NativeHomeDurationModel(it.seconds, it.maximum, d.beginDuration)
                    }),
                NativeItem(content.id, text(R.string.export_range_title), kind = "library-range"),
                NativeItem("range.start", text(R.string.range_start_accessibility), d.start, "edit", editorRestoreKey = content.id + ".start"),
                NativeItem("range.end", text(R.string.range_end_accessibility), d.end, "edit", editorRestoreKey = content.id + ".end"),
                NativeItem(content.id + ".fine-seek", text(if (fine.playing) R.string.player_pause else R.string.player_play),
                    kind = "fine-seek", enabled = fine.enabled, fineSeek = fine),
                NativeItem("range.preview", text(if (d.preview?.playing == true) R.string.player_pause else R.string.player_play), enabled = valid),
                NativeItem("range.buffer", label(d.slot), kind = "text"),
                NativeItem("draft.cancel", text(R.string.common_cancel)), NativeItem("range.submit", text(R.string.export),
                    enabled = valid)), sheet = sheet)
        }
        val s = state
        val displayed = if (started) blob.renderedBuffer else slot
        val suffix = key(displayed)
        val b = s?.buffer(displayed)
        val recording = b?.enabled == true && s?.listening == true && s.active == displayed
        val status = when {
            s == null -> R.string.loading_audio_history
            recording -> R.string.quick_tile_recording
            b?.enabled == false -> R.string.buffer_disabled
            b?.full == true -> R.string.buffer_filled
            else -> R.string.quick_tile_stopped
        }
        val action = blobAction(s, displayed)
        capturePageSlot = displayed
        capturePageTap = action
        val hasAudio = hasAudio(s, b)
        val restingBlob = when {
            recording -> null
            b == null -> HomeRestingBlob.UNKNOWN
            b.full -> HomeRestingBlob.FILLED
            b.enabled -> HomeRestingBlob.ENABLED
            else -> HomeRestingBlob.DISABLED
        }
        // This icon slice is limited to the release's undimmed, non-saving filled face.
        val filledReadoutIcon = restingBlob == HomeRestingBlob.FILLED && displayed == BufferSlot.ONE_SHOT &&
            s != null && b?.enabled == true && !saving &&
            (!s.listening || s.active == null || s.active == displayed)
        val completed = saved
        val showSaving = clearStatus == null && completed == null && (saving || saveReceiver != null)
        val cancelSample = if (showSaving) service?.currentExportCancellable() else null
        if (showSaving) capturePageCancel = cancelSample == true
        val summary: HomeCaptureSummary? = if (sheet != null || (completed == null && cancelSample == null) ||
            !canPublishCaptureSummary()) null
        else if (completed != null) {
            // Freeze already formatted display data for this accepted result, not for a hidden page.
            savedSummary ?: completed.recording.let { recording ->
                val duration = formatSavedRecordingDuration(activity, recording.durationMillis)
                val size = formatShortFileSize(recording.sizeBytes)
                HomeSavedSummary(recording.displayName, RecordingSummaryMetadata(
                    "$duration • $size", formatRecordingStartTimestamp(activity, recording.startedAtMillis), null,
                )).also { savedSummary = it }
            }
        } else {
            lastPage?.homeCaptureSummary?.takeIf { it is HomeSavingSummary } ?:
                HomeSavingSummary(text(R.string.saving), text(R.string.app_name), text(R.string.in_progress))
        }
        return NativePage(text(R.string.app_name), buildList {
            addAll(toolbar)
            for (buffer in listOf(BufferSlot.ONE_SHOT, BufferSlot.LOOPING)) {
                add(NativeItem("home.select.${key(buffer)}", label(buffer), kind = "choice", checked = buffer == slot,
                    enabled = !saving))
            }
            val hint = when (action) {
                BlobAction.BUFFER_SETTINGS -> text(R.string.open_settings)
                BlobAction.REVIEW_CONFIGURATION -> text(R.string.background_review)
                BlobAction.CAPTURE -> text(if (recording) R.string.tap_to_pause_buffer else R.string.tap_to_start_buffer)
                null -> ""
            }
            add(NativeItem("home.capture.$suffix", text(status), hint,
                kind = "blob", enabled = action != null, checked = recording))
            if (s != null && b != null) {
                val readout = readouts.items(s.retention, !b.enabled, b.seconds, b.bytes, text(R.string.buffer_disabled))
                add(readout.primary)
                if (recording || b.full) readout.secondary?.let { add(it) }
            }
            add(NativeItem("home.full.$suffix", text(R.string.record_all_memory), enabled = hasAudio))
            add(NativeItem("home.range.$suffix", text(R.string.export_range_title), enabled = hasAudio))
            add(NativeItem("home.clear.$suffix", text(R.string.clear_buffer), enabled = hasAudio && !recording))
            add(nav)
            if (clearStatus == null) {
                if (completed != null) {
                    if (summary == null) add(NativeItem("home.status", text(R.string.recording_saved), kind = "text"))
                } else if (showSaving) {
                    if (summary == null || cancelSample == true) add(NativeItem("home.status", text(R.string.saving), kind = "text"))
                    if (cancelSample == true) add(NativeItem("export.cancel", text(R.string.common_cancel)))
                }
            }
        }, sheet = sheet, homeRestingBlob = restingBlob, homeFilledReadoutIcon = filledReadoutIcon,
            homeCaptureSummary = summary)
    }

    private fun permissionMessage(missing: String) = text(if (missing == Manifest.permission.RECORD_AUDIO)
        R.string.permission_required_message else R.string.storage_permission_required_message)

    private fun confirmation(missing: String?): NativeConfirmationSheet? {
        notice?.let { message ->
            val close = NativeItem("error.close", text(R.string.close))
            return NativeConfirmationSheet(text(R.string.error), message, listOf(close), close.id)
        }
        if (missing != null) {
            if (deniedPermission == null) return null
            val close = NativeItem("permission.close", text(R.string.close))
            return NativeConfirmationSheet(text(R.string.permission_required), permissionMessage(missing),
                listOf(close, NativeItem("permission.settings", text(R.string.allow))), close.id)
        }
        val warning = draft?.warning?.warningDurationSeconds
        val owner = clearProgressOwner
        val activeClear = if (owner == null) null else clearStatus?.takeIf {
            it.phase.isActive && owner.matches(serviceOwner.connectionGeneration, it)
        }
        if (warning == null && activeClear != null && owner != null)
            return activeClear.toHomeClearProgress(activity, owner)
        val cancel = NativeItem("draft.cancel", text(R.string.cancel))
        clearDraft?.takeIf { activeClear == null }?.let { target ->
            val confirm = NativeItem("clear.confirm.${key(target)}", text(R.string.clear_buffer),
                enabled = service != null && !busy() && !(state?.listening == true && state?.active == target))
            return NativeConfirmationSheet(text(if (target == BufferSlot.ONE_SHOT) R.string.clear_one_shot_title
                else R.string.clear_loop_title), text(R.string.clear_buffer_confirmation), listOf(cancel, confirm),
                cancel.id, destructiveId = confirm.id, animateDismiss = true)
        }
        if (warning == null) return null
        return NativeConfirmationSheet(text(R.string.export_limit_dialog_title),
            activity.getString(R.string.export_limit_dialog_message, formatShortTimer(warning)),
            listOf(cancel, NativeItem("export.confirm", text(R.string.export))), cancel.id)
    }

    /** A permit comes from the displayed modal, never from an ID in the latest body. */
    internal fun cancelClearProgress(presented: NativeClearProgress): Boolean {
        val owner = clearProgressOwner ?: return false
        val recorder = service ?: return false
        val current = lastPage?.sheet?.clearProgress ?: return false
        if (presented.owner !== owner || current.owner !== owner ||
            presented.operationId != owner.operation || current.operationId != owner.operation ||
            !canReadFeedback(recorder)) return false
        val status = recorder.currentBufferClearStatus() ?: return false
        if (!owner.matches(serviceOwner.connectionGeneration, status) ||
            !status.phase.isActive || status.phase == BufferClearPhase.CANCELLING ||
            !recorder.cancelBufferClear(status.operationId)) return false
        updateClearProgress(status.copy(phase = BufferClearPhase.CANCELLING))
        publish()
        return true
    }

    override fun action(id: String, value: String) {
        if (coveredByLibrary || draft?.closingInteractively == true) return
        val page = lastPage ?: return
        val actions = page.sheet?.actions ?: page.items
        if (!started || closed || actions.none { it.id == id && it.enabled && it.kind != "text" && it.kind != "heading" }) return
        val recorder = service
        val displayed = blob.renderedBuffer
        when (id) {
            "nav:incidents", "nav:about", "nav:settings", "nav:library" -> { host.navigate(id.substringAfter(':')); return }
            "permission.allow" -> requestMissingPermission()
            "permission.close" -> deniedPermission = null
            "permission.settings" -> reviewPermissionInSettings()
            "home.select.one", "home.select.loop" -> {
                val next = if (id == "home.select.one") BufferSlot.ONE_SHOT else BufferSlot.LOOPING
                if (blob.requestBufferSelection(next)) return
                selected = next
            }
            "home.capture.${key(displayed)}" -> {
                val current = state ?: return
                if (recorder == null || !host.isCurrentRoute) return
                when (blobAction(current, displayed)) {
                    BlobAction.BUFFER_SETTINGS -> { host.openBufferSettings(displayed); return }
                    BlobAction.REVIEW_CONFIGURATION -> if (maySubmitCapture(current, displayed, recorder)) tap(recorder, displayed)
                    BlobAction.CAPTURE -> tap(recorder, displayed)
                    null -> return
                }
            }
            "home.full.${key(displayed)}", "home.range.${key(displayed)}" ->
                if (recorder != null) prepareExport(recorder, displayed, id.startsWith("home.full."))
            "home.clear.${key(displayed)}" -> clearDraft = displayed
            "clear.confirm.${clearDraft?.let(::key)}" -> {
                val target = clearDraft ?: return
                clearDraft = null
                val op = recorder?.startClearBuffer(target)
                if (recorder == null || op == null) notice = text(R.string.clear_buffer_failed)
                else {
                    val active = recorder.currentBufferClearStatus()?.takeIf {
                        it.operationId == op && it.bufferSlot == target && it.phase.isActive
                    }
                    updateClearProgress(active)
                    // The accepted id still witnesses a terminal that won before this read.
                    // It does not authorize a progress sheet without a live status sample.
                    if (active == null) clearStatus = BufferClearStatus(op, target, BufferClearPhase.STARTING)
                }
            }
            "export.cancel" -> recorder?.cancelCurrentExport()
            "error.close" -> notice = null
            "draft.cancel" -> { clearDraft = null; abandonDraft() }
            "range.duration" -> {
                val seconds = value.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return
                draft?.beginDuration?.invoke()?.finish(seconds)
                return
            }
            "range.start", "range.end" -> draft?.let { d ->
                if (d.durationEdit != null) return
                d.fine?.revoke()
                d.content?.cancelInput()
                d.preview?.resetCursor()
                d.editingEnd = id == "range.end"
                d.content?.setEditingEnd(d.editingEnd)
                if (d.editingEnd) d.end = value else d.start = value
                val start = d.start.toDoubleOrNull()
                val end = d.end.toDoubleOrNull()
                if (start != null && end != null) d.content?.bind(start, end)
            }
            "range.preview" -> draft?.let { d ->
                if (d.durationEdit == null && canPlayRange(d) && validRange(d)) {
                    d.fine?.revoke()
                    d.content?.cancelInput()
                    d.preview?.toggle(d.start.toDouble(), d.end.toDouble(), d.editingEnd)
                }
            }
            "range.submit" -> draft?.takeIf { it.durationEdit == null }?.let { submitRange(it) }
            "export.confirm" -> draft?.let { d -> d.warning?.let { sendExport(d, it) } }
        }
        publish()
    }

    private fun commitBufferSelection(target: BufferSlot) {
        if (!started || closed || coveredByLibrary || !host.isCurrentRoute || saving || target == slot ||
            target != blob.renderedBuffer || lastPage?.sheet != null || capturePageSlot == null) return
        selected = target
        publish()
    }

    private fun tap(recorder: ReverbService, target: BufferSlot) {
        val generation = serviceOwner.connectionGeneration
        commandPending = true
        val accepted = commands.submit({ recorder.requestCaptureBlobTap(target, it) }) { result ->
            val current = started && !closed && service === recorder && serviceOwner.connectionGeneration == generation
            if (current) {
                commandPending = false
                if (result.command.accepted) {
                    lastGeneration = maxOf(lastGeneration, result.command.generation)
                    activity.window.decorView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                result.errorMessage?.let { notice = it }
                read(recorder)
                publish()
            }
            current
        }
        if (!accepted) {
            commandPending = false
            val error = if (canReadFeedback(recorder)) recorder.consumePendingError() else null
            notice = error ?: text(R.string.recording_unavailable)
        }
    }

    private fun prepareExport(recorder: ReverbService, target: BufferSlot, full: Boolean) {
        val openingSource = if (full) null else blob.captureOpeningSource()
        val epoch = ++exportEpoch
        exportPending = true
        if (!full) {
            preparingRange = PreparingRange(target, slot, openingSource)
            publish()
            // An immediate invalidation can synchronously cancel, leave Home or replace the service.
            if (exportEpoch != epoch || !started || service !== recorder) return
        }
        recorder.acquireTimelineSnapshot(target) { snapshot ->
            if (exportEpoch != epoch || !started || service !== recorder ||
                (!full && preparingRange?.acceptsSelection(slot) != true)) {
                closeCaptureSnapshotsBestEffort(snapshot)
                if (exportEpoch == epoch) { exportPending = false; publish() }
                return@acquireTimelineSnapshot
            }
            exportPending = false
            preparingRange = null
            if (snapshot == null || !snapshot.durationSeconds.isFinite() || snapshot.durationSeconds <= 0) {
                closeCaptureSnapshotsBestEffort(snapshot)
                AppFeedbackCenter.post(text(R.string.nothing_to_export), FeedbackTone.INFO)
            } else {
                val duration = snapshot.durationSeconds
                val initial = restoreRememberedRangeExport(duration.toFloat(),
                    if (full) null else getRememberedRangeExport(activity, target))
                val end = if (initial.endSeconds == duration.toFloat()) duration.toString() else initial.endSeconds.toString()
                val next = ExportDraft(target, snapshot, currentExportConfig(activity, recorder),
                    initial.startSeconds.toString(), end, full, openingSource)
                try { if (!full) openRangeContent(next) } catch (error: Exception) {
                    try { retireRangeContent(next) } finally { closeCaptureSnapshotsBestEffort(snapshot) }
                    notice = actionableErrorMessage(activity, text(R.string.save_failed), error)
                    publish()
                    return@acquireTimelineSnapshot
                }
                draft = next
                if (full) submitRange(next)
            }
            publish()
        }
    }

    private fun canEditRange(d: ExportDraft) = draft === d && started && !closed && !coveredByLibrary && host.isCurrentRoute &&
        !d.closingInteractively && permissionMissing() == null && notice == null && d.warning == null &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !activity.isFinishing && !activity.isDestroyed

    private fun canPlayRange(d: ExportDraft) = canEditRange(d) && activity.window.decorView.hasWindowFocus()

    internal fun beginRangeBack(id: String): NativeHomeRangeSource? {
        val d = draft ?: return null
        val content = d.content ?: return null
        if (content.id != id || d.openingSource == null) return null
        if (d.closingInteractively) return d.openingSource
        if (!canPlayRange(d)) return null
        d.closingInteractively = true
        d.fine?.revoke()
        d.durationEdit?.finish(null)
        d.preview?.pause()
        return content.prepareRangeBack()
    }

    internal fun acquireRangeBackBody(id: String, view: NativeLibraryRangeView,
                                      source: NativeHomeRangeSource, raw: Float): HomeRangeBackLease? {
        val d = draft ?: return null
        val content = d.content ?: return null
        if (content.id != id || !d.closingInteractively || d.openingSource !== source) return null
        return content.acquireRangeBackBody(view, source, raw) {
            draft === d && d.content === content && d.closingInteractively
        }
    }

    internal fun cancelRangeBack(id: String) {
        draft?.takeIf { it.content?.id == id && it.closingInteractively }?.let {
            it.closingInteractively = false
            publish()
        }
    }

    internal fun commitRangeBack(id: String): Boolean {
        val d = draft ?: return false
        if (d.content?.id != id || !d.closingInteractively) return false
        abandonDraft()
        publish()
        return true
    }

    /** Invocation of an eligible mounted pair whose visual reverse could not start. */
    internal fun closeRangeWithoutMotion(id: String): Boolean {
        val d = draft ?: return false
        if (d.content?.id != id || !canPlayRange(d) || busy() || clearDraft != null ||
            activity.isFinishing || activity.isDestroyed) return false
        abandonDraft()
        publish()
        return true
    }

    private fun openRangeContent(d: ExportDraft) {
        val content = NativeHomeRangeContent(activity, d.snapshot) { start, end ->
            if (canEditRange(d) && d.durationEdit == null && start >= 0 && start < end && end <= d.snapshot.durationSeconds &&
                (d.start.toDoubleOrNull() != start || d.end.toDoubleOrNull() != end)) {
                d.start = start.toString()
                d.end = end.toString()
                d.preview?.resetCursor()
                publish()
            }
        }
        d.content = content
        content.admitsInput = { canPlayRange(d) && d.durationEdit == null }
        content.admitsMenu = { d.content === content && canEditRange(d) && d.durationEdit == null &&
            clearDraft == null && !busy() && lastPage?.sheet == null }
        content.onTargetSelected = { editingEnd ->
            if (canEditRange(d) && d.durationEdit == null && d.editingEnd != editingEnd) {
                d.fine?.revoke()
                d.editingEnd = editingEnd
                publish()
            }
        }
        d.beginDuration = { beginDurationEdit(d) }
        content.openFrom(d.openingSource)
        content.bind(d.start.toDouble(), d.end.toDouble())
        val app = activity.applicationContext
        val preview = NativeHomeRangePreview(d.snapshot, content::bindPlayback,
            changed = { if (draft === d) publish() },
            failed = { error ->
                if (draft === d) {
                    notice = actionableErrorMessage(activity, text(R.string.audio_preview_failed), error)
                    content.cancelInput()
                    publish()
                }
            }, releaseFailed = { error ->
                RecordingIncidentStore.recordUnexpectedErrorInBackground(app, "Range preview resource cleanup", error)
                AppFeedbackCenter.post(actionableErrorMessage(app, app.getString(R.string.audio_preview_release_failed), error),
                    FeedbackTone.ERROR)
            })
        d.preview = preview
        d.fine = NativeHomeFineSeek(d.snapshot.durationSeconds, preview,
            ready = { content.fineInputReady && validRange(d) },
            editingEnd = { d.editingEnd },
            endpoints = d::pinnedEndpoints,
            onChange = { previousStart, previousEnd, start, end ->
                if (previousStart != start) d.start = start.toString()
                if (previousEnd != end) d.end = end.toString()
                content.bind(start, end)
                publish()
            },
            cancelMarker = content::cancelInput,
            pauseCurrent = { RecordingPlayback.pauseCurrent() },
        )
        content.onGestureStart = {
            d.fine?.revoke()
            preview.pause()
            if (canPlayRange(d)) RecordingPlayback.pauseCurrent()
            publish()
        }
        activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(rangeFocus)
        d.playbackWatch = activity.lifecycleScope.launch {
            RecordingPlayback.state.collect { playback ->
                if (draft === d && playback.wantsPlayback) suspendRangeInput()
            }
        }
    }

    private fun beginDurationEdit(d: ExportDraft): NativeHomeDurationEdit? {
        val content = d.content ?: return null
        val bounds = d.durationBounds() ?: return null
        if (d.durationEdit != null || !canPlayRange(d) || !content.admitsInput() || bounds.maximum <= 0.0) return null
        val edit = object : NativeHomeDurationEdit {
            private var finished = false
            override fun finish(seconds: Double?) {
                if (finished || d.durationEdit !== this) return
                finished = true
                try {
                    if (seconds == null || !canPlayRange(d)) return
                    val endpoint = bounds.resizedEndpoint(seconds) ?: return
                    if (bounds.editingEnd) d.end = endpoint.toString() else d.start = endpoint.toString()
                    content.bind(d.start.toDouble(), d.end.toDouble())
                    d.preview?.resetCursor()
                } finally {
                    if (d.durationEdit === this) {
                        d.durationEdit = null
                        publish()
                    }
                }
            }
        }
        d.durationEdit = edit
        try {
            d.fine?.revoke()
            content.cancelInput()
            content.onGestureStart?.invoke()
            return edit.takeIf { d.durationEdit === it && canPlayRange(d) }.also {
                if (it == null) edit.finish(null)
            }
        } catch (failure: Throwable) {
            edit.finish(null)
            throw failure
        }
    }

    private fun suspendRangeInput() {
        val d = draft ?: return
        d.fine?.revoke()
        d.durationEdit?.finish(null)
        d.content?.cancelInput()
        d.preview?.pause()
        publish()
    }

    private fun retireRangeContent(d: ExportDraft) {
        d.fine?.revoke()
        d.fine = null
        d.durationEdit?.finish(null)
        val content = d.content ?: return
        d.content = null
        d.playbackWatch?.cancel()
        activity.window.decorView.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(rangeFocus)
        try { d.preview?.close() } finally { content.close() }
    }

    private fun validRange(d: ExportDraft): Boolean {
        val start = d.start.toDoubleOrNull() ?: return false
        val end = d.end.toDoubleOrNull() ?: return false
        return homeRangeEndpointsValid(d.snapshot.durationSeconds, start, end)
    }
    private fun submitRange(d: ExportDraft) {
        if (!validRange(d)) return
        val available = d.snapshot.durationSeconds
        val range = buildCustomExportRange(available, d.start.toFloat(), d.end.toFloat(), d.config)
            .copy(rememberOnSave = ExportRangeMemory(d.slot, available))
        suspendRangeInput()
        if (range.warningDurationSeconds != null) d.warning = range else sendExport(d, range)
    }
    private fun sendExport(d: ExportDraft, range: ExportRange) {
        if (draft !== d) return
        draft = null
        try { retireRangeContent(d) } catch (error: Exception) {
            closeCaptureSnapshotsBestEffort(d.snapshot)
            notice = actionableErrorMessage(activity, text(R.string.save_failed), error)
            publish()
            return
        }
        submitPinnedExport(service, range, d.snapshot)
    }

    internal fun submitPinnedExport(recorder: ReverbService?, range: ExportRange, snapshot: ReverbService.TimelineSnapshot) {
        startExport(activity, recorder, range, snapshot, setSaving = ::setLocalSaving, onStatus = ::exportStatus,
            onError = { notice = it; publish() }, canDisplay = ::canDisplayExportResult,
            onReceiverCreated = { saveReceiver = it }, onReceiverTerminal = {
                if (saveReceiver === it) { saveReceiver = null; service?.let { recorder -> read(recorder) }; publish() }
            })
    }

    private fun setLocalSaving(value: Boolean) {
        if (value == savingHere) return
        savingHere = value
        publish()
    }

    private fun canDisplayExportResult(): Boolean {
        val view = activity.window.decorView
        return started && !closed && host.isCurrentRoute && !activity.isFinishing && !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && view.isShown &&
            view.windowVisibility == View.VISIBLE && view.hasWindowFocus() && view.width > 0 && view.height > 0 &&
            draft == null && clearDraft == null && clearStatus == null &&
            notice == null && lastPage?.items?.any { it.kind == "blob" } == true
    }

    private fun exportStatus(status: CaptureSaveStatus?) {
        clearSaved()
        if (status is CaptureSaveStatus.Saved && canDisplayExportResult()) {
            notice = null
            saved = status
            observeSaved()
        }
        publish()
    }

    private fun observeSaved() {
        if (saved == null || !started || savedObserver != null) return
        savedObserver = activity.window.decorView.viewTreeObserver.also {
            it.addOnPreDrawListener(savedPreDraw)
            it.addOnWindowFocusChangeListener(savedFocus)
        }
    }

    private fun updateSavedDeadline() {
        val expected = saved ?: return
        if (!canDisplayExportResult()) {
            savedDeadline?.cancel()
            savedDeadline = null
        } else if (savedDeadline?.isActive != true) {
            savedDeadline = activity.lifecycleScope.launch {
                dismissSavedFeedbackAfterTimeout(expected, timeouts, { saved },
                    dismiss = { clearSaved(); publish() }, canDisplay = ::canDisplayExportResult,
                    awaitVisibleFrame = { awaitFrame(); awaitFrame() })
            }
        }
    }

    private fun clearSaved() {
        stopSavedObservation()
        saved = null
        savedSummary = null
    }

    private fun stopSavedObservation() {
        savedDeadline?.cancel()
        savedDeadline = null
        savedObserver?.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(savedPreDraw)
            it.removeOnWindowFocusChangeListener(savedFocus)
        }
        savedObserver = null
    }
    private fun abandonDraft() {
        ++exportEpoch
        exportPending = false
        preparingRange = null
        val old = draft
        draft = null
        try { old?.let(::retireRangeContent) } finally { closeCaptureSnapshotsBestEffort(old?.snapshot) }
    }
    private companion object {
        const val REQUEST_PERMISSION = 1
        const val REVIEW_PERMISSION = 2
    }

    override fun back(): Boolean {
        if (coveredByLibrary) return false
        if (notice != null) {
            notice = null
            publish()
            return true
        }
        if (deniedPermission != null) {
            deniedPermission = null
            publish()
            return true
        }
        if (draft == null && clearDraft == null && !exportPending) return false
        clearDraft = null
        abandonDraft()
        publish()
        return true
    }
}
