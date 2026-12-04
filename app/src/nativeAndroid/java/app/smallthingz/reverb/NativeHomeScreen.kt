package app.smallthingz.reverb

import android.Manifest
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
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
) : NativeScreen {
    private val activity get() = host.activity
    private val main = Handler(Looper.getMainLooper())
    private val serviceOwner = CaptureServiceUiOwner()
    private var binding: Closeable? = null
    private var foreground: Closeable? = null
    private var service: ReverbService? = null
    private var commands = CaptureCommandUiOwner<ReverbService.UiCaptureCommandResult>()
    private var started = false
    private var closed = false
    private var selected: BufferSlot? = null
    private var lastGeneration = Long.MIN_VALUE
    private var pollInFlight: ReverbService.StateCallback? = null
    private var nextRead = 0L
    private var lastAppliedRead = 0L
    private val requested = mutableSetOf<String>()
    private var pendingPermission: String? = null
    private var reviewingPermission = false
    private var commandPending = false
    // Keep the comparison baseline across rebinds. Only a hydrated connection can display it.
    private var lastSnapshot: State? = null
    private var stateHydrated = false
    private val state get() = if (stateHydrated) lastSnapshot else null
    private var clearDraft: BufferSlot? = null
    private var clearStatus: BufferClearStatus? = null
    private var detachedClear: DetachedClear? = null
    private var saveReceiver: SaveResultReceiver? = null
    private var savingHere = false
    private val saving get() = savingHere || state?.exporting == true
    private var incidentAlert = false
    private var alertObserver: Job? = null
    private var saved: CaptureSaveStatus.Saved? = null
    private var savedDeadline: Job? = null
    private var savedObserver: ViewTreeObserver? = null
    private val timeouts by lazy { NativeActivityAccessibilityManager(activity) }
    private val savedPreDraw = ViewTreeObserver.OnPreDrawListener { updateSavedDeadline(); true }
    private val savedFocus = ViewTreeObserver.OnWindowFocusChangeListener { updateSavedDeadline() }
    private var notice: String? = null
    private var exportPending = false
    private var exportEpoch = 0L
    private var preparingRange: BufferSlot? = null
    private var draft: ExportDraft? = null
    internal val rangeOpeningSource: NativeHomeRangeSource? get() = draft?.openingSource
    private var lastPage: NativePage? = null
    private val readouts = NativeHomeReadouts()

    private data class DetachedClear(val owner: WeakReference<ReverbService>, val operation: BufferClearStatus)
    private data class Buffer(val seconds: Float, val bytes: Long, val enabled: Boolean, val full: Boolean = false)
    private data class State(val listening: Boolean, val active: BufferSlot?, val one: Buffer, val loop: Buffer,
        val retention: RetentionMode?, val exporting: Boolean) {
        fun buffer(slot: BufferSlot) = if (slot == BufferSlot.ONE_SHOT) one else loop
    }
    private class ExportDraft(val slot: BufferSlot, val snapshot: ReverbService.TimelineSnapshot,
        val config: ExportUiConfig, var start: String, var end: String, val full: Boolean,
        val openingSource: NativeHomeRangeSource?, var warning: ExportRange? = null) {
        var content: NativeHomeRangeContent? = null
        var preview: NativeHomeRangePreview? = null
        var playbackWatch: Job? = null
        var editingEnd = false
        var closingInteractively = false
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
        putString("pendingPermission", pendingPermission)
        putBoolean("reviewingPermission", reviewingPermission)
    }
    override fun restoreState(state: Bundle) {
        if (state.containsKey("buffer")) selected = BufferSlot.entries.firstOrNull { it.storageCode == state.getByte("buffer") }
        requested.clear()
        state.getStringArrayList("requested")?.let(requested::addAll)
        pendingPermission = state.getString("pendingPermission")
        reviewingPermission = state.getBoolean("reviewingPermission")
        lastPage = null
    }

    private fun needsSettings(permission: String) =
        permission in requested && !activity.shouldShowRequestPermissionRationale(permission)

    private fun requestMissingPermission() {
        val permission = permissionMissing() ?: return bindIfPermitted()
        if (pendingPermission != null || reviewingPermission) return
        if (needsSettings(permission)) {
            reviewingPermission = true
            try {
                host.launchPicker(REVIEW_PERMISSION, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", activity.packageName, null)))
            } catch (failure: RuntimeException) {
                reviewingPermission = false
                notice = actionableErrorMessage(activity, text(R.string.no_app_available), failure)
            }
        } else {
            pendingPermission = permission
            try {
                host.requestPermissions(REQUEST_PERMISSION, arrayOf(permission))
            } catch (failure: RuntimeException) {
                pendingPermission = null
                notice = actionableErrorMessage(activity, text(R.string.no_app_available), failure)
            }
        }
    }

    override fun permissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray): Boolean {
        if (closed || requestCode != REQUEST_PERMISSION) return false
        val pending = pendingPermission ?: return false
        pendingPermission = null
        if (permissions.indices.any { permissions[it] == pending && it < results.size }) requested.add(pending)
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
        if (closed || started) return
        started = true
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
        if (service !== recorder || !started || closed || (periodic && pollInFlight != null)) return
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
                if (service !== recorder || !shouldApplyRecorderStateSnapshot(connection, serviceOwner.connectionGeneration,
                        commandGeneration, lastGeneration)) return
                if (commandGeneration == lastGeneration && request <= lastAppliedRead) return
                lastAppliedRead = request
                lastGeneration = commandGeneration
                val previous = lastSnapshot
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

    private fun canReadFeedback(recorder: ReverbService) = started && !closed && service === recorder &&
        host.isCurrentRoute && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun pollServiceFeedback(recorder: ReverbService) {
        val status = recorder.currentBufferClearStatus()
        val active = status?.takeIf { it.phase.isActive }
        val terminal = status?.takeIf { it.phase.isTerminal && it.operationId == clearStatus?.operationId }
        // The service's pending-error slot also covers failures that happened while Home was unbound.
        // Read it independently of recorder hydration, which can wait indefinitely for storage.
        val error = recorder.consumePendingError() ?: if (terminal?.phase == BufferClearPhase.FAILED && notice == null)
            text(R.string.clear_buffer_failed) else null
        val changed = active != clearStatus || error != null && error != notice
        clearStatus = active
        if (error != null) {
            notice = error
            suspendRangeInput()
        }
        if (terminal?.phase == BufferClearPhase.CANCELLED)
            AppFeedbackCenter.post(text(R.string.clear_buffer_cancelled), FeedbackTone.INFO)
        if (changed) publish()
    }

    private fun disconnect() {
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
    }

    override fun stop() {
        if (!started) return
        started = false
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
        if (!started || closed) return
        if (preparingRange != null && preparingRange != slot) abandonDraft()
        val next = buildPage()
        val active = state?.takeIf { draft?.content == null && it.listening && it.active == slot }?.active
        val displayed = state?.buffer(slot)
        blob.source(service, active, lastGeneration, displayed?.full == true, displayed?.enabled == true,
            slot.takeIf { hasAudio(state, displayed) })
        if (next != lastPage) { lastPage = next; host.invalidate() }
    }
    override fun page() = lastPage ?: buildPage().also { lastPage = it }

    override fun themeChanged() {
        readouts.invalidate()
        lastPage = null
        publish()
    }
    private fun busy() = saving || saveReceiver != null || exportPending || clearStatus != null
    private fun hasAudio(s: State?, b: Buffer?) =
        s?.retention != null && b?.enabled == true && b.seconds > 0f && !busy()

    private fun captureEnabled(s: State?, slot: BufferSlot): Boolean {
        if (s == null || commandPending || busy()) return false
        val action = captureBlobTapAction(slot, s.listening, s.active, s.one.enabled, s.one.full, s.loop.enabled)
        return action != CaptureBlobTapAction.NONE || service?.canRetryCaptureConfiguration() == true
    }

    private fun buildPage(): NativePage {
        val missing = permissionMissing()
        val sheet = confirmation(missing == null)
        val nav = NativeItem("nav:library", text(R.string.files_tab), enabled = missing != null || !saving)
        val toolbar = listOf(
            NativeItem("nav:incidents", text(R.string.open_incidents), checked = incidentAlert),
            NativeItem("nav:about", text(R.string.app_name)),
            NativeItem("nav:settings", text(R.string.open_settings)),
        )
        if (missing != null) return NativePage(text(R.string.permission_required), toolbar + listOf(
            NativeItem("permission.detail", text(if (missing == Manifest.permission.RECORD_AUDIO) R.string.permission_required_message
                else R.string.storage_permission_required_message), kind = "text"),
            NativeItem("permission.allow", text(if (needsSettings(missing)) R.string.open_settings else R.string.allow),
                enabled = pendingPermission == null && !reviewingPermission), nav), sheet = sheet)
        draft?.takeUnless { it.full }?.let { d ->
            val content = checkNotNull(d.content)
            val valid = validRange(d)
            return NativePage(text(R.string.export_range_title), listOf(
                NativeItem("range.heading", text(R.string.export_range_title), kind = "heading"),
                NativeItem("range.duration", text(R.string.range_export_duration),
                    if (valid) formatShortTimer((d.end.toDouble() - d.start.toDouble()).toFloat()) else "—", "text"),
                NativeItem(content.id, text(R.string.export_range_title), kind = "library-range"),
                NativeItem("range.start", text(R.string.range_start_accessibility), d.start, "edit", editorRestoreKey = content.id + ".start"),
                NativeItem("range.end", text(R.string.range_end_accessibility), d.end, "edit", editorRestoreKey = content.id + ".end"),
                NativeItem("range.preview", text(if (d.preview?.playing == true) R.string.player_pause else R.string.player_play), enabled = valid),
                NativeItem("draft.cancel", text(R.string.common_cancel)), NativeItem("range.submit", text(R.string.export),
                    enabled = valid)), sheet = sheet)
        }
        val s = state
        val displayed = slot
        val suffix = key(displayed)
        val b = s?.buffer(displayed)
        val recording = s?.listening == true && s.active == displayed
        val status = when {
            s == null -> R.string.loading_audio_history
            recording -> R.string.quick_tile_recording
            b?.enabled == false -> R.string.buffer_disabled
            b?.full == true -> R.string.buffer_filled
            else -> R.string.quick_tile_stopped
        }
        val canTap = captureEnabled(s, displayed)
        val hasAudio = hasAudio(s, b)
        return NativePage(text(R.string.app_name), buildList {
            addAll(toolbar)
            for (buffer in listOf(BufferSlot.ONE_SHOT, BufferSlot.LOOPING)) {
                add(NativeItem("home.select.${key(buffer)}", label(buffer), kind = "choice", checked = buffer == displayed))
            }
            add(NativeItem("home.capture.$suffix", text(status),
                if (canTap) text(if (recording) R.string.tap_to_pause_buffer else R.string.tap_to_start_buffer) else "",
                kind = "blob", enabled = canTap, checked = recording))
            addAll(readouts.items(s?.retention, b?.enabled == false, b?.seconds ?: 0f,
                b?.bytes ?: 0L, text(R.string.buffer_disabled)))
            add(NativeItem("home.full.$suffix", text(R.string.record_all_memory), enabled = hasAudio))
            add(NativeItem("home.range.$suffix", text(R.string.export_range_title), enabled = hasAudio))
            add(NativeItem("home.clear.$suffix", text(R.string.clear_buffer), enabled = hasAudio && !recording))
            add(nav)
            val operation = clearStatus
            if (operation != null) {
                add(NativeItem("home.status", text(if (operation.bufferSlot == BufferSlot.ONE_SHOT)
                    R.string.clear_one_shot_progress_title else R.string.clear_loop_progress_title), kind = "text"))
                add(NativeItem("clear.cancel.${operation.operationId}", text(R.string.common_cancel),
                    enabled = operation.phase != BufferClearPhase.CANCELLING))
            } else if (saved != null) {
                add(NativeItem("home.status", text(R.string.recording_saved), kind = "text"))
            } else if (saving || saveReceiver != null) {
                add(NativeItem("home.status", text(R.string.saving), kind = "text"))
                add(NativeItem("export.cancel", text(R.string.common_cancel), enabled = service?.currentExportCancellable() == true))
            }
        }, sheet = sheet)
    }

    private fun confirmation(capturePermitted: Boolean): NativeConfirmationSheet? {
        notice?.let { message ->
            val close = NativeItem("error.close", text(R.string.close))
            return NativeConfirmationSheet(text(R.string.error), message, listOf(close), close.id)
        }
        if (!capturePermitted) return null
        val cancel = NativeItem("draft.cancel", text(R.string.cancel))
        clearDraft?.let { target ->
            val confirm = NativeItem("clear.confirm.${key(target)}", text(R.string.clear_buffer),
                enabled = service != null && !busy() && !(state?.listening == true && state?.active == target))
            return NativeConfirmationSheet(text(if (target == BufferSlot.ONE_SHOT) R.string.clear_one_shot_title
                else R.string.clear_loop_title), text(R.string.clear_buffer_confirmation), listOf(cancel, confirm),
                cancel.id, destructiveId = confirm.id, animateDismiss = true)
        }
        val warning = draft?.warning?.warningDurationSeconds ?: return null
        return NativeConfirmationSheet(text(R.string.export_limit_dialog_title),
            activity.getString(R.string.export_limit_dialog_message, formatShortTimer(warning)),
            listOf(cancel, NativeItem("export.confirm", text(R.string.export))), cancel.id)
    }

    override fun action(id: String, value: String) {
        if (draft?.closingInteractively == true) return
        val page = lastPage ?: return
        val actions = page.sheet?.actions ?: page.items
        if (!started || closed || actions.none { it.id == id && it.enabled && it.kind != "text" && it.kind != "heading" }) return
        val recorder = service
        when (id) {
            "nav:incidents", "nav:about", "nav:settings", "nav:library" -> { host.navigate(id.substringAfter(':')); return }
            "permission.allow" -> requestMissingPermission()
            "home.select.one" -> selected = BufferSlot.ONE_SHOT
            "home.select.loop" -> selected = BufferSlot.LOOPING
            "home.capture.${key(slot)}" -> if (recorder != null) tap(recorder, slot)
            "home.full.${key(slot)}", "home.range.${key(slot)}" ->
                if (recorder != null) prepareExport(recorder, slot, id.startsWith("home.full."))
            "home.clear.${key(slot)}" -> clearDraft = slot
            "clear.confirm.${clearDraft?.let(::key)}" -> {
                val target = clearDraft ?: return
                clearDraft = null
                val op = recorder?.startClearBuffer(target)
                if (recorder == null || op == null) notice = text(R.string.clear_buffer_failed)
                else clearStatus = recorder.currentBufferClearStatus()?.takeIf { it.operationId == op && it.phase.isActive }
                    ?: BufferClearStatus(op, target, BufferClearPhase.STARTING)
            }
            "clear.cancel.${clearStatus?.operationId}" -> clearStatus?.let { if (recorder?.cancelBufferClear(it.operationId) == true)
                clearStatus = it.copy(phase = BufferClearPhase.CANCELLING) }
            "export.cancel" -> recorder?.cancelCurrentExport()
            "error.close" -> notice = null
            "draft.cancel" -> { clearDraft = null; abandonDraft() }
            "range.start", "range.end" -> draft?.let { d ->
                d.content?.cancelInput()
                d.preview?.resetCursor()
                d.editingEnd = id == "range.end"
                if (d.editingEnd) d.end = value else d.start = value
                if (validRange(d)) d.content?.bind(d.start.toDouble(), d.end.toDouble())
            }
            "range.preview" -> draft?.let { d ->
                if (canPlayRange(d) && validRange(d)) {
                    d.content?.cancelInput()
                    d.preview?.toggle(d.start.toDouble(), d.end.toDouble(), d.editingEnd)
                }
            }
            "range.submit" -> draft?.let { submitRange(it) }
            "export.confirm" -> draft?.let { d -> d.warning?.let { sendExport(d, it) } }
        }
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
        preparingRange = target.takeUnless { full }
        recorder.acquireTimelineSnapshot(target) { snapshot ->
            if (exportEpoch != epoch || !started || service !== recorder || (!full && slot != target)) {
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

    private fun canPlayRange(d: ExportDraft) = draft === d && started && !closed && host.isCurrentRoute &&
        !d.closingInteractively && permissionMissing() == null && notice == null && d.warning == null &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && activity.window.decorView.hasWindowFocus()

    internal fun beginRangeBack(id: String): NativeHomeRangeSource? {
        val d = draft ?: return null
        val content = d.content ?: return null
        if (content.id != id || d.openingSource == null) return null
        if (d.closingInteractively) return d.openingSource
        if (!canPlayRange(d)) return null
        d.closingInteractively = true
        d.preview?.pause()
        return content.takeOverOpening()
    }

    internal fun cancelRangeBack(id: String) {
        draft?.takeIf { it.content?.id == id }?.closingInteractively = false
    }

    internal fun commitRangeBack(id: String): Boolean {
        val d = draft ?: return false
        if (d.content?.id != id || !d.closingInteractively) return false
        abandonDraft()
        publish()
        return true
    }

    private fun openRangeContent(d: ExportDraft) {
        val content = NativeHomeRangeContent(activity, d.snapshot) { start, end ->
            if (canPlayRange(d) && start >= 0 && start < end && end <= d.snapshot.durationSeconds) {
                d.editingEnd = end != d.end.toDoubleOrNull()
                d.start = start.toString()
                d.end = end.toString()
                d.preview?.resetCursor()
                publish()
            }
        }
        d.content = content
        content.admitsInput = { canPlayRange(d) }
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
        content.onGestureStart = {
            preview.pause()
            if (canPlayRange(d)) RecordingPlayback.pauseCurrent()
        }
        activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(rangeFocus)
        d.playbackWatch = activity.lifecycleScope.launch {
            RecordingPlayback.state.collect { playback ->
                if (draft === d && playback.wantsPlayback) suspendRangeInput()
            }
        }
    }

    private fun suspendRangeInput() {
        draft?.content?.cancelInput()
        draft?.preview?.pause()
    }

    private fun retireRangeContent(d: ExportDraft) {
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
        if (notice != null) {
            notice = null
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
