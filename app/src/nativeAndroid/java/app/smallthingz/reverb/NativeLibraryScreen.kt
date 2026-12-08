package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone
import app.smallthingz.nativecomponents.reverb.RecordingOpenResultDelivery
import app.smallthingz.nativecomponents.reverb.InlineTrimResultReceiver
import app.smallthingz.nativecomponents.reverb.NativeInlineTrimSave
import app.smallthingz.nativecomponents.reverb.deliverTerminalResult
import app.smallthingz.nativecomponents.reverb.NativeLibrarySegments
import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindow
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowState

import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeLibraryEditors
import app.smallthingz.nativecomponents.reverb.NativeLibraryRenameMount
import app.smallthingz.nativecomponents.reverb.NativeLibraryInfoPresentation
import app.smallthingz.nativecomponents.reverb.composeLibraryRowMetadata
import app.smallthingz.nativecomponents.reverb.RecordingSummaryMetadata
import app.smallthingz.nativecomponents.reverb.observeNativeLibraryClock
import app.smallthingz.nativecomponents.reverb.NativeLibraryViewport
import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import app.smallthingz.nativecomponents.reverb.runCleanupReportingThrowable
import app.smallthingz.nativecomponents.reverb.LibraryDetailVisualTarget
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuModel
import app.smallthingz.nativecomponents.reverb.LibrarySelectionToolbarTarget
import app.smallthingz.nativecomponents.reverb.LibraryRowGesture
import app.smallthingz.nativecomponents.reverb.LibraryDetailMode
import app.smallthingz.nativecomponents.reverb.LibraryDetailTarget
import app.smallthingz.nativecomponents.reverb.NativeFineSeekModel
import app.smallthingz.nativecomponents.reverb.LibraryAttachPlayback

import app.smallthingz.nativecomponents.reverb.FeedbackDeadlines.runLibraryUndoDeadline
import app.smallthingz.nativecomponents.reverb.FeedbackTimeout
import app.smallthingz.nativecomponents.reverb.TrimAccessibility
import app.smallthingz.nativecomponents.reverb.PlayerTime.formatRangeTimeInput
import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryPlayerTimeText
import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryPlayerTimeUnit
import app.smallthingz.nativecomponents.reverb.LibraryTimeReadout
import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryTimeInput
import app.smallthingz.nativecomponents.reverb.PlayerTime.parseNativeLibraryTimeInput
import app.smallthingz.nativecomponents.reverb.PlayerTime.parseTrimBoundaryEdit

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** The range instance distinguishes separate expansions of the same catalog row. */
internal class NativeLibraryDetailBackTarget(override val rowKey: String, internal val detail: NativeLibraryDetail) :
    LibraryDetailVisualTarget {
    override val view: View get() = detail.view
    override val trimming: Boolean get() = detail.trimming
}

internal class NativeLibrarySelectionBackTarget(override val normalToolbar: List<NativeItem>) :
    LibrarySelectionToolbarTarget<NativeItem>

internal class NativeLibraryRenameFocus(val fieldId: String, val tryAcquire: (acquire: () -> Boolean) -> Boolean)

private inline fun <T> withLibraryRowFields(
    context: Context, recording: RecordingEntity, use: (Boolean, String, String, String) -> T,
): T {
    val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
    return use(
        rtl,
        formatRecordingStartTimestamp(context, recording.startedAtMillis),
        formatSavedRecordingDuration(context, recording.durationMillis),
        formatShortFileSize(recording.sizeBytes),
    )
}

internal fun nativeLibraryRowMetadata(context: Context, recording: RecordingEntity): String =
    withLibraryRowFields(context, recording, ::composeLibraryRowMetadata)

/** Keep the provider continuation independent of both the Activity and the expanded view. */
private fun launchAcceptedNativeTrim(
    scope: CoroutineScope,
    context: Context,
    row: RecordingEntity,
    from: Int,
    until: Int,
    receiver: InlineTrimResultReceiver<RecordingEntity>,
) {
    val app = context.applicationContext
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        runCommittedInlineTrim(
            save = { saveTrimmedRecordingCopy(app, row, from, until) },
            onTerminal = receiver::terminal,
        )
    }
}

private fun sameLibraryInfoRevision(previous: RecordingEntity, next: RecordingEntity): Boolean =
    previous.id == next.id && previous.displayName == next.displayName &&
        previous.directoryId == next.directoryId && previous.storageType == next.storageType &&
        previous.mimeType == next.mimeType && previous.codecSummary == next.codecSummary

internal object ReverbLibraryViewportDomain : NativeLibraryViewport.Domain<LibraryListItem> {
    override fun key(entry: LibraryListItem): String = libraryListItemKey(entry)

    override fun recordingId(entry: LibraryListItem): String? =
        (entry as? LibraryListItem.Recording)?.recording?.id

    override fun revision(entry: LibraryListItem): String? = (entry as? LibraryListItem.Recording)?.recording?.let {
        NativeLibraryEditors.verifiedRevision(it.id, it.storageType.storageCode, it.fileIdentity, it.sizeBytes, it.durationMillis)
    }
}

internal class NativeLibraryScreen(
    private val host: NativeScreenHost,
    private val knownRecordings: suspend (Context) -> List<RecordingEntity> = RecordingRepository::listKnownMetadata,
    private val refreshRecordings: suspend (Context) -> List<RecordingEntity> = RecordingRepository::refresh,
    private val planDeletion: suspend (Context, List<RecordingEntity>) -> RecordingDeletionPlan = RecordingDeletionConsent::planDeletion,
    private val enqueuePrompt: (List<RecordingDeletionConsentTarget>) -> Deferred<Unit> = RecordingDeletionConsent::enqueueImmediate,
    private val stopPlayback: (RecordingEntity) -> Unit = RecordingPlayback::stop,
    private val playSaved: (Context, RecordingEntity) -> Unit = { context, recording -> RecordingPlayback.play(context, recording) },
    private val openDetail: (Context, RecordingEntity, String, CoroutineScope, () -> Unit, (Throwable) -> Unit) -> NativeLibraryDetail = ::NativeLibraryRange,
    private val submitDeletion: (Context, List<RecordingEntity>) -> Deferred<RecordingDeletionBatchResult> = RecordingRepository::deleteInBackground,
    private val playbackState: kotlinx.coroutines.flow.StateFlow<RecordingPlaybackState> = RecordingPlayback.state,
    private val rowIo: CoroutineDispatcher = Dispatchers.IO,
    private val describeLocation: (Context, RecordingEntity) -> String = ::describeRecordingLocation,
    private val renameRecording: suspend (Context, RecordingEntity, String) -> RecordingEntity? =
        { context, recording, name -> RecordingRepository.rename(context, recording, name) },
) : NativeScreen<NativePage> {
    private val activity = host.activity
    private val app = activity.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val instance = UUID.randomUUID().toString()
    private var serial = 0L
    private data class Row(val key: String, val recording: RecordingEntity, val verified: Boolean) {
        val editorRevision by lazy(LazyThreadSafetyMode.NONE) {
            if (verified) NativeLibraryEditors.verifiedRevision(recording.id, recording.storageType.storageCode,
                recording.fileIdentity, recording.sizeBytes, recording.durationMillis) else null
        }
    }
    private var rows = emptyList<Row>()
    private var byId = emptyMap<String, Row>()
    private var sections = emptyList<LibraryListItem>()
    private var sectionJobs = emptyList<PendingSave>()
    private var finishedSections = emptyList<LibraryListItem>()
    private var finishedSlots = emptyList<NativeLibrarySlot>()
    private var visibleIdentities = emptyMap<String, String>()
    private var pendingOutputs = emptyMap<String, Set<String>>()
    private val pendingPercent = mutableMapOf<String, Int>()
    private var publishedPage: NativePage? = null
    private var progressOnly = false
    private var pendingItemIndices = emptyList<Int>()
    private val catalogWindow = NativeLibraryWindowState()
    private val requestWindow: (Long, Int, Int) -> Unit = { revision, first, end ->
        if (active && !closed && host.isCurrentRoute && catalogWindow.request(revision, first, end)) {
            changed()
        }
    }
    private var catalogVerified = false
    private val viewport = NativeLibraryViewport(host, ReverbLibraryViewportDomain)
    private var menuKey: String? = null
    private val marked = linkedSetOf<String>()
    private var selectionBack: NativeLibrarySelectionBackTarget? = null
    private var selected: Row? = null
    private var editorOwner: String? = null
    private var renameFocus: NativeLibraryRenameFocus? = null
    private var renameLiveMount: NativeLibraryRenameMount? = null
    private var unverifiedRenameRow: Row? = null
    private class RenameAttempt(val rowKey: String, val editorOwner: String, val draft: String) {
        var stoppedDraft: Bundle? = null
    }
    private var pendingRename: RenameAttempt? = null
    private var range: NativeLibraryDetail? = null
    private val attachPlayback = LibraryAttachPlayback()
    private val trimSave = NativeInlineTrimSave<RecordingEntity>()
    private var rangeAttached = false
    private val rangeAttachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            val detail = range ?: return
            if (detail.view !== view) return
            rangeAttached = true
            updateRangeLifecycle(attached = true)
            if (range === detail && rangeAttached) loadVerifiedWaveform()
        }
        override fun onViewDetachedFromWindow(view: View) {
            val detail = range ?: return
            if (detail.view !== view) return
            rangeAttached = false
            detailBackTarget = null
            if (automaticWaveform) detail.revokeQueuedWaveform { waveformAwaitingVerification = selected?.key }
            if (range === detail && !rangeAttached) updateRangeLifecycle(attached = false)
        }
    }
    private var fineSeekModel: NativeFineSeekModel? = null
    private var detailRevision = 0L
    private var detailBackTarget: NativeLibraryDetailBackTarget? = null
    private var mode = ""
    private var renameValidation: String? = null
    private var draft = ""
    private val timeDrafts = mutableMapOf<String, String>()
    private val boundaryActions = mutableMapOf<String, TrimAccessibility.Apply>()
    private var trimReadoutBoundaries: LibraryTimeReadout.Boundaries? = null
    private var infoPresentation: NativeLibraryInfoPresentation<RecordingEntity>? = null
    private var notice = ""
    private var failureSheet: Pair<Long, String>? = null
    private var activation = 0L
    private var stopping = false
    private var active = false
    private var closed = false
    private var operationBusy = false
    private val busy get() = operationBusy || trimSave.active != null
    private var clockObserver: java.io.Closeable? = null
    private var catalogFailure: String? = null
    private var loaded = false
    private var loading = false
    private var refreshSpinner = false
    private var scan: Job? = null
    private var watch: Job? = null
    private var shareJob: Job? = null
    private var shareDelivery: RecordingOpenResultDelivery<Intent>? = null
    private val deletion = LibraryDeletionState()
    private var undo = emptyList<Row>()
    // A malformed/failed physical receipt cannot settle any prefix. Only a scan begun after it
    // finished can replace this catalog. Keep the exact targets protected in the meantime.
    private var unknownDeletion: List<Row>? = null
    private var undoRevision: Long? = null
    internal val showsUndo: Boolean get() = undoRevision != null
    private var classifyingDeletion = false
    private var retiredDuringCheck = false
    private var promptReceipt: Deferred<Unit>? = null
    private var promptWaiter: Job? = null
    private var playbackHolds = emptyList<RecordingEntity>()
    private var deadlineUptime: Long? = null
    private var deadline: Job? = null
    private var restore: Bundle? = null
    private val playbackRoute = RecordingPlaybackRoute()
    private var openingPlayback: RecordingPlaybackState? = null
    private var openingReveal: RecordingPlaybackState? = null
    private var automaticWaveform = false
    private var waveformAwaitingVerification: String? = null
    private var hydrateOnOpen = false
    private val cancelOpening: () -> Unit = { openingPlayback = null; openingReveal = null }
    private var consumed: (() -> Unit)? = null
    private var verifiedPlayback: Pair<String, Long>? = null
    private var scanningPlayback: Pair<String, Long>? = null
    private var focusObserver: android.view.ViewTreeObserver? = null
    private val windowFocus = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused) { shareDelivery?.foregroundChanged(); retryPlayback() } else { detailBackTarget = null; selectionBack = null }
    }
    private var actions = emptyMap<String, (String) -> Unit>()
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> loadVerifiedWaveform()
            Lifecycle.Event.ON_STOP -> revokeAutomaticWaveform()
            Lifecycle.Event.ON_PAUSE -> {
                selectionBack = null
                attachPlayback.retire()
                updateRangeLifecycle(false)
                detailBackTarget = null
                renameFocus = null
                playbackRoute.invalidateProof()
                retireShare()
            }
            Lifecycle.Event.ON_RESUME -> {
                updateRangeLifecycle()
                resumePromptIfReady()
                shareDelivery?.foregroundChanged()
                retryPlayback()
            }
            else -> Unit
        }
    }

    private fun string(id: Int) = activity.getString(id)
    private fun changed() {
        publishedPage = null
        progressOnly = false
        if (active && !closed) host.invalidate()
    }

    private fun publishProgress() {
        progressOnly = publishedPage != null && selected == null && menuKey == null && failureSheet == null
        if (active && !closed) host.invalidate()
    }
    private fun message(text: String) { notice = text; changed() }
    private fun error(id: Int, cause: Throwable) = showError(actionableErrorMessage(app, string(id), cause))

    private fun showError(description: String) {
        if (closed) AppFeedbackCenter.post(description, FeedbackTone.ERROR)
        else {
            detailBackTarget = null
            selectionBack = null
            renameFocus = null
            failureSheet = ++serial to description
            changed()
        }
    }
    private fun foreground() = active && !closed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    private fun elapsed(ms: Long) = DateUtils.formatElapsedTime(ms.coerceAtLeast(0) / 1000)
    private fun unavailable() = message(string(R.string.recording_unavailable))
    private fun held(row: RecordingEntity) = playbackHolds.any { same(it, row) } ||
        unknownDeletion?.any { same(it.recording, row) } == true ||
        recordingMutations.isActive(row.id) ||
        RecordingDeletionConsent.holdsPlayback(row) || DurableSaveJobs.state.value.any {
            !it.terminallyRetired && it.publishedRecordingId == row.id && row.fileIdentity.isNotBlank() &&
                it.publishedRecordingIdentity?.let { identity -> fileIdentityMatches(identity, row.fileIdentity) } == true
        }
    private fun same(a: RecordingEntity, b: RecordingEntity) =
        sameRecordingActionTarget(a, b) && a.sizeBytes == b.sizeBytes && a.durationMillis == b.durationMillis

    private fun refresh(userInitiated: Boolean = false) = refresh(userInitiated, showSpinner = true)

    private fun refresh(userInitiated: Boolean, showSpinner: Boolean) {
        if (!active || closed) return
        val previousScan = scan
        val generation = activation
        val request = playbackRoute.request?.takeUnless { pending ->
            RecordingDeletionConsent.holdsPlayback(pending) || playbackHolds.any(pending::matches)
        }
        val proof = playbackRoute.proofGeneration
        val reconcile = unknownDeletion
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (hydrateOnOpen) {
                    try { install(knownRecordings(app), authoritative = false) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* A successful storage reconciliation can still recover the catalog. */ }
                    hydrateOnOpen = false
                }
                val refreshed = refreshRecordings(app)
                if (reconcile != null && unknownDeletion === reconcile) {
                    deletion.backgroundCommitRevision?.let { deletion.completeBackgroundCommit(it) {} }
                    unknownDeletion = null
                    undo = emptyList()
                }
                catalogFailure = null
                install(refreshed, authoritative = true)
                loaded = true
                loading = false
                playbackRoute.verified(request?.token, proof)
                if (request != null && playbackRoute.request?.token == request.token && playbackRoute.proofGeneration == proof)
                    verifiedPlayback = request.token to proof
                deliverRequest()
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                loading = false
                cancelOpening()
                val description = actionableErrorMessage(app, string(R.string.recordings_refresh_failed), failure)
                catalogFailure = description
                AppFeedbackCenter.post(description, FeedbackTone.ERROR)
                rebuildSections()
                if (request != null && request.token == playbackRoute.request?.token &&
                    proof == playbackRoute.proofGeneration && !playbackHolds.any(request::matches)) {
                    finishRequest()
                }
            }
            changed()
        }
        fun ownsScan() = active && !closed && activation == generation && scan === task
        scan = task
        try {
            previousScan?.cancel()
            if (!ownsScan()) return
            catalogVerified = false
            scanningPlayback = request?.let { it.token to proof }
            refreshSpinner = showSpinner || (loading && refreshSpinner)
            loading = true
            revokeAutomaticWaveform()
            if (!ownsScan()) return
            if (retryDurableSavesForLibraryRefresh(DurableSaveJobs.readiness.value, DurableSaveJobs.state.value, userInitiated)) {
                DurableSaveJobs.retryRecovery()
                if (!ownsScan()) return
            }
            changed()
        } finally {
            if (ownsScan()) task.start() else task.cancel()
        }
    }

    private fun install(records: List<RecordingEntity>, authoritative: Boolean, afterDeletion: Boolean = false) {
        val previous = byId
        rows = records.map { recording ->
            val old = previous[recording.id]?.takeIf { same(it.recording, recording) }
            val retainProof = afterDeletion && old?.verified == true &&
                old.recording.fileIdentity == recording.fileIdentity && recording.missingSinceMillis == null
            Row(old?.key ?: "$instance.${++serial}", recording, authoritative || retainProof)
        }
        byId = rows.associateBy { it.recording.id }
        rebuildSections()
        if (authoritative) {
            catalogVerified = true
            DurableSaveJobs.acknowledgePublished(records.associate { it.id to it.fileIdentity })
        }
        selected?.let { old ->
            val current = byId[old.recording.id]?.takeIf { it.key == old.key }
            if (current == null) collapse() else {
                selected = current
                updateRenameLiveMount(current)
                // A retained row already matches size and duration. Its player also depends
                // on the exact identity spelling and last successful observation.
                if (mode.isEmpty() && range != null &&
                    (old.recording.fileIdentity != current.recording.fileIdentity ||
                        old.recording.lastSeenAtMillis != current.recording.lastSeenAtMillis)) {
                    closeRange(keepTrimReceiver = true)
                    timeDrafts.clear()
                    editorOwner = UUID.randomUUID().toString()
                    openRange(current, loadWaveform = false)
                }
            }
        }
        // A durable metadata projection after deletion cannot prove a notification or auto-open.
        if (afterDeletion) return
        val saved = restore
        val target = saved?.getString("id")?.let(byId::get)?.takeIf { matchesSaved(it.recording, checkNotNull(saved)) }
        val hasDetailDraft = saved != null && (saved.getString("mode").orEmpty().isNotEmpty() ||
            saved.getBundle("times")?.containsKey("seek") == true)
        if (authoritative) {
            if (target != null && saved != null && hasDetailDraft && !held(target.recording)) {
                cancelOpening()
                val restoredMode = saved.getString("mode").orEmpty()
                expand(target, saved.getString("editor_owner"), restoredMode.takeIf { it == "rename" || it == "info" }.orEmpty())
                saved.getBundle("times")?.let { times ->
                    for (key in listOf("seek", "start", "end")) times.getString(key)?.let { timeDrafts[key] = it.take(16) }
                }
                when (saved.getString("mode")) {
                    "rename" -> { mode = "rename"; draft = saved.getString("draft").orEmpty() }
                    "trim" -> range?.restoreTrim(saved.getInt("start"), saved.getInt("end"))
                    "info" -> info(target)
                }
            }
            restore = null
            loadVerifiedWaveform()
        }
        if (authoritative || !hasDetailDraft) restoreOpeningPlayer(target, saved, authoritative)
        changed()
    }

    private fun stillPlaying(opening: RecordingPlaybackState, live: RecordingPlaybackState): Boolean =
        live.playing && opening.recording?.let(live::matches) == true &&
            opening.generation == live.generation && opening.transportIntentRevision == live.transportIntentRevision

    private fun restoreOpeningPlayer(savedRow: Row?, saved: Bundle?, authoritative: Boolean) {
        val opening = openingPlayback ?: return
        // A metadata miss may be recovered by this activation's first storage scan.
        if (authoritative) openingPlayback = null
        if (!active || !host.isCurrentRoute || selected != null || marked.isNotEmpty() || menuKey != null ||
            busy || failureSheet != null || playbackRoute.request != null || !stillPlaying(opening, playbackState.value)) return
        val source = opening.recording ?: return
        val target = byId[source.id] ?: return
        if (!opening.matches(target.recording)) return
        openingPlayback = null
        if (held(target.recording) || catalogWindow.indexOf(target.key + ".open") == null) return
        // This is a controls-only admission. The service already owns playback and its position.
        expand(target, saved?.getString("editor_owner")?.takeIf { savedRow?.key == target.key },
            loadWaveform = authoritative, automatic = true)
        openingReveal = opening
        changed()
    }

    private fun sectionId(section: LibraryListItem): String = when (section) {
        is LibraryListItem.Recording -> byId.getValue(section.recording.id).key + ".open"
        else -> libraryListItemKey(section)
    }

    private fun samePendingRow(a: PendingSave, b: PendingSave) = a === b ||
        (a.id == b.id && a.phase == b.phase && a.startedAtMillis == b.startedAtMillis &&
            a.durationMillis == b.durationMillis && a.displayName == b.displayName && a.error == b.error &&
            a.codecSummary == b.codecSummary && a.publishedRecordingId == b.publishedRecordingId &&
            a.publishedRecordingIdentity == b.publishedRecordingIdentity && a.terminallyRetired == b.terminallyRetired &&
            a.startupDiscovered == b.startupDiscovered)

    private fun updatePendingPercent(jobs: List<PendingSave>): Boolean {
        var updated = false
        for (job in jobs) {
            if (job.phase == SavePhase.FAILED) {
                if (pendingPercent.remove(job.id) != null) updated = true
                continue
            }
            val sample = job.progress?.takeIf { it.isFinite() && it >= 0f } ?: continue
            val percent = (sample.coerceAtMost(.99f) * 100).toInt()
            if (percent > (pendingPercent[job.id] ?: -1)) {
                pendingPercent[job.id] = percent
                updated = true
            }
        }
        return updated
    }

    private fun slotKind(entry: LibraryListItem): String = when (entry) {
        is LibraryListItem.Header -> "heading"
        is LibraryListItem.Recording -> "library-recording"
        LibraryListItem.RetryFailedSaves -> "button"
        else -> "text"
    }

    private fun slot(entry: LibraryListItem) = NativeLibrarySlot(sectionId(entry), slotKind(entry))

    private fun pendingSlots(entries: List<LibraryListItem>): List<NativeLibrarySlot> {
        if (entries.isEmpty()) return emptyList()
        val prior = catalogWindow.prefix
        if (prior.size != entries.size) return entries.map(::slot)
        for (i in entries.indices) {
            val entry = entries[i]
            val id = sectionId(entry)
            val kind = slotKind(entry)
            val old = prior[i]
            if (old.id == id && old.kind == kind) continue
            return ArrayList<NativeLibrarySlot>(entries.size).apply {
                for (j in 0 until i) add(prior[j])
                add(NativeLibrarySlot(id, kind))
                for (j in i + 1 until entries.size) add(slot(entries[j]))
            }
        }
        return prior
    }

    private fun rebuildSections(jobs: List<PendingSave> = DurableSaveJobs.state.value) {
        pendingOutputs = pendingSaveOutputIdentities(jobs)
        // Unknown deletion outcomes must stay visible. Never use recording IDs here:
        // a replacement at the same ID is a different row and does not belong to the undo batch.
        val suppressUndo = unknownDeletion == null && undo.isNotEmpty()
        val hidden = if (suppressUndo && rows.size > 1 && undo.size > 1) undo.mapTo(HashSet(), Row::key) else null
        val n = rows.size
        val capacity = if (n < (1 shl 30)) n + n / 3 + 1 else Int.MAX_VALUE
        val identities = LinkedHashMap<String, String>(capacity)
        val recordings = ArrayList<RecordingEntity>(n)
        for (row in rows) {
            if (suppressUndo && (hidden?.contains(row.key) ?: undo.any { it.key == row.key })) continue
            val recording = row.recording
            identities[recording.id] = recording.fileIdentity
            if (!recordingOwnedByPendingSave(recording, pendingOutputs)) recordings.add(recording)
        }
        visibleIdentities = identities
        finishedSections = buildLibraryListItems(activity, recordings)
        finishedSlots = finishedSections.map(::slot)
        if (marked.isNotEmpty() || menuKey != null) {
            val selectableKeys = recordings.mapTo(hashSetOf()) { byId.getValue(it.id).key }
            marked.retainAll(selectableKeys)
            if (marked.isEmpty()) selectionBack = null
            if (menuKey !in selectableKeys) menuKey = null
        }
        publishPendingSection(jobs)
        selected?.let { if (catalogWindow.indexOf(it.key + ".open") == null) collapse() }
    }

    private fun publishPendingSection(jobs: List<PendingSave>) {
        sectionJobs = jobs
        if (pendingPercent.isNotEmpty()) pendingPercent.keys.retainAll(jobs.mapTo(hashSetOf()) { it.id })
        updatePendingPercent(jobs)
        val readiness = DurableSaveJobs.readiness.value
        val recovery = when {
            readiness.recoveryFailure != null -> string(R.string.save_jobs_recovery_failed)
            !readiness.loaded -> string(R.string.save_jobs_recovering)
            else -> null
        }
        val prefix = listOfNotNull(recovery?.let { LibraryListItem.SaveRecoveryStatus(it) }) +
            buildPendingSaveSection(jobs, visibleIdentities, readiness, catalogFailure)
        sections = NativeLibrarySegments(prefix, finishedSections)
        catalogWindow.replace(pendingSlots(prefix), finishedSlots)
        finishedSlots = catalogWindow.finishedSlots
    }

    fun openSavedRecording(request: RecordingPlaybackRequest, consumed: () -> Unit) {
        if (closed) return
        val fresh = playbackRoute.submit(request)
        if (fresh) { cancelOpening(); restore = null }
        this.consumed = consumed
        RecordingDeletionConsent.watchPlayback(playbackRoute)
        if (fresh) refresh() else retryPlayback()
    }

    private fun finishRequest() {
        RecordingDeletionConsent.retirePlayback(playbackRoute)
        playbackRoute.clear()
        val done = consumed
        consumed = null
        done?.invoke()
    }

    private fun callerCanNavigate() = foreground() && host.isCurrentRoute && failureSheet == null &&
        activity.window.decorView.let { it.isAttachedToWindow && it.isShown && it.hasWindowFocus() }

    private fun retryPlayback() {
        val request = playbackRoute.request ?: return
        if (!callerCanNavigate() || blocksNotification(request)) return
        val wanted = request.token to playbackRoute.proofGeneration
        if (verifiedPlayback == wanted) deliverRequest()
        else if (!loading || scanningPlayback != wanted) refresh()
    }

    private fun blocksNotification(request: RecordingPlaybackRequest) =
        (operationBusy && !classifyingDeletion) || trimSave.active != null || mode == "rename" ||
            playbackHolds.any(request::matches)

    private fun deliverRequest() {
        val pending = playbackRoute.request ?: return
        if (blocksNotification(pending)) return
        val request = RecordingDeletionConsent.takePlaybackIfReady(playbackRoute, callerCanNavigate()) ?: return
        val done = consumed
        consumed = null
        val generation = playbackRoute.proofGeneration
        try {
            val target = rows.firstOrNull { row ->
                request.matches(row.recording) && !held(row.recording) && undo.none { it.key == row.key }
            }
            if (target == null) AppFeedbackCenter.post(string(R.string.recording_unavailable), FeedbackTone.ERROR) else {
                clearSelection()
                menuKey = null
                if (selected?.key != target.key || range == null || mode.isNotEmpty() || range?.trimming == true) expand(target)
                if (generation != playbackRoute.proofGeneration || selected?.key != target.key) return
                viewport.reveal(target.key + ".open", catalogWindow.ids, target.recording.id)
                if (generation == playbackRoute.proofGeneration && selected?.key == target.key &&
                    callerCanNavigate() && !held(target.recording)) playSaved(app, target.recording)
            }
        } finally {
            done?.invoke()
        }
    }

    private fun openManually(row: Row) {
        val prior = playbackState.value
        val startRevision = RecordingPlayback.startRequestRevision
        val detail = expand(row) ?: return
        if (range !== detail || selected?.key != row.key || mode.isNotEmpty() || detail.trimming) return
        if (prior.matches(row.recording) && (prior.playing || prior.wantsPlayback)) return
        attachPlayback.arm(detail.view) {
            val live = playbackState.value
            if (range === detail && selected?.key == row.key && !detail.trimming && mode.isEmpty() &&
                foreground() && host.isCurrentRoute && !busy && !held(row.recording) &&
                live.generation == prior.generation && live.transportIntentRevision == prior.transportIntentRevision &&
                RecordingPlayback.startRequestRevision == startRevision &&
                !(live.matches(row.recording) && (live.playing || live.wantsPlayback))) {
                RecordingPlayback.play(app, row.recording)
            }
        }
    }

    private fun expand(row: Row, restoredEditorOwner: String? = null, initialMode: String = "", loadWaveform: Boolean = true, automatic: Boolean = false): NativeLibraryDetail? {
        collapse()
        if (!active || closed) return null
        menuKey = null
        selected = row
        editorOwner = restoredEditorOwner ?: UUID.randomUUID().toString()
        mode = initialMode
        updateRenameLiveMount(row)
        automaticWaveform = automatic
        val detail = if (initialMode.isEmpty()) openRange(row, loadWaveform) else null
        changed()
        return detail
    }

    private fun updateRangeLifecycle(resumed: Boolean = foreground() && host.isCurrentRoute,
                                     attached: Boolean = range?.view?.isAttachedToWindow == true) {
        trimSave.setVisible(resumed && attached)
        range?.let { detail ->
            detail.setResumed(resumed && attached)
            if (resumed) detail.playback(playbackState.value)
        }
        RecordingPlayback.observePosition(this, resumed && attached && range != null)
    }

    private fun openRange(row: Row, loadWaveform: Boolean): NativeLibraryDetail {
        val id = "${row.key}.${++serial}.range"
        val detail = openDetail(activity, row.recording, id, scope, ::changed) {
            error(R.string.audio_preview_failed, it)
        }
        range = detail
        rangeAttached = detail.view.isAttachedToWindow
        detail.view.addOnAttachStateChangeListener(rangeAttachment)
        updateRangeLifecycle()
        if (range !== detail || !active || closed) return detail
        if (loadWaveform && !automaticWaveform) detail.loadWaveform(row.recording)
        else {
            waveformAwaitingVerification = row.key
            if (loadWaveform) loadVerifiedWaveform()
        }
        return detail
    }

    private fun revokeAutomaticWaveform() {
        if (!automaticWaveform || range?.loadingWaveform != true) return
        waveformAwaitingVerification = selected?.key
        range?.revokeWaveform()
    }

    private fun loadVerifiedWaveform() {
        val row = selected ?: return
        if (!active || !host.isCurrentRoute || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (waveformAwaitingVerification != row.key || !catalogVerified || !row.verified || held(row.recording)) return
        val detail = range ?: return
        if (automaticWaveform && (!rangeAttached || !detail.view.isAttachedToWindow)) return
        waveformAwaitingVerification = null
        detail.loadWaveform(row.recording, automaticWaveform)
    }

    private fun closeRange(keepTrimReceiver: Boolean = false) {
        boundaryActions.clear()
        trimReadoutBoundaries = null
        detailRevision++
        fineSeekModel = null
        detailBackTarget = null
        waveformAwaitingVerification = null
        val old = range
        range = null
        rangeAttached = false
        attachPlayback.retire()
        if (keepTrimReceiver) trimSave.setVisible(false) else trimSave.detach()
        old?.view?.removeOnAttachStateChangeListener(rangeAttachment)
        RecordingPlayback.observePosition(this, false)
        old?.close()
    }

    private fun beginTrim(editor: NativeLibraryDetail) {
        boundaryActions.clear()
        trimReadoutBoundaries = null
        attachPlayback.retire()
        // A playback handler stays retired even if this same detail leaves trim before a frame.
        detailRevision++
        detailBackTarget = null
        timeDrafts.clear()
        editor.trim()
    }

    private fun collapse() {
        revokeRenameLiveMount()
        renameFocus = null
        renameValidation = null
        infoPresentation?.close()
        infoPresentation = null
        retireShare()
        selected = null
        editorOwner = null
        mode = ""
        draft = ""
        timeDrafts.clear()
        closeRange()
        changed()
    }

    override fun start() {
        if (active || stopping || closed) return
        val generation = ++activation
        active = true
        hydrateOnOpen = true
        openingPlayback = playbackState.value.takeIf { it.playing && playbackRoute.request == null }
        focusObserver = activity.window.decorView.viewTreeObserver.also { it.addOnWindowFocusChangeListener(windowFocus) }
        activity.lifecycle.addObserver(lifecycleObserver)
        if (!active || generation != activation) return
        val clock = observeNativeLibraryClock(activity) {
            if (active && !closed) { rebuildSections(); changed() }
        }
        if (!active || generation != activation) { clock.close(); return }
        clockObserver = clock
        val collector = scope.launch(start = CoroutineStart.LAZY) {
            launch {
                var previous = playbackState.value
                playbackState.collect { state ->
                    openingPlayback?.let { if (!stillPlaying(it, state)) cancelOpening() }
                    val selectedRecording = selected?.recording
                    fun showsPause(sample: RecordingPlaybackState) = selectedRecording != null &&
                        (sample.playing || sample.wantsPlayback) && sample.matches(selectedRecording)
                    val wasPlaying = previous.recording?.takeIf { previous.playing && it.fileIdentity.isNotBlank() }
                    val isPlaying = state.recording?.takeIf { state.playing && it.fileIdentity.isNotBlank() }
                    val sourceChanged = if (wasPlaying == null || isPlaying == null) wasPlaying !== isPlaying
                        else !state.matches(wasPlaying)
                    val controlsChanged = showsPause(previous) != showsPause(state)
                    previous = state
                    range?.playback(state)
                    if (controlsChanged || sourceChanged) changed()
                }
            }
            launch { RecordingDeletionConsent.completions.drop(1).collect { refresh() } }
            launch {
                var initial = true
                DurableSaveJobs.state.collect { jobs ->
                    val mayRefresh = !initial
                    initial = false
                    // A percentage changes the pending row caption, not the catalog's slots.
                    val previous = sectionJobs
                    val sameRows = jobs.size == previous.size && jobs.indices.all { i ->
                        samePendingRow(previous[i], jobs[i])
                    }
                    if (sameRows) {
                        sectionJobs = jobs
                        if (updatePendingPercent(jobs)) publishProgress()
                    } else {
                        // Pending identity/order alone has no bearing on the finished catalog.
                        // Only a published output can change membership or require a new scan.
                        val outputs = pendingSaveOutputIdentities(jobs)
                        val publicationsChanged = outputs != pendingOutputs
                        val completed = jobs.any { job ->
                            job.terminallyRetired && job.phase != SavePhase.FAILED &&
                                !job.publishedRecordingId.isNullOrBlank() && !job.publishedRecordingIdentity.isNullOrBlank() &&
                                !job.matchesPublishedRecording(visibleIdentities) && previous.none { old ->
                                    old.id == job.id && old.terminallyRetired && old.phase != SavePhase.FAILED &&
                                        old.publishedRecordingId == job.publishedRecordingId &&
                                        old.publishedRecordingIdentity == job.publishedRecordingIdentity
                                }
                        }
                        if (publicationsChanged) rebuildSections(jobs) else publishPendingSection(jobs)
                        changed()
                        if (mayRefresh && (publicationsChanged || completed) && active && !closed) refresh()
                    }
                }
            }
            launch { DurableSaveJobs.readiness.drop(1).collect { publishPendingSection(DurableSaveJobs.state.value); changed() } }
            launch { recordingMutations.activeIds.drop(1).collect { ids ->
                if (selected?.recording?.id in ids) {
                    revokeAutomaticWaveform()
                    detailBackTarget = null
                    renameFocus = null
                } else loadVerifiedWaveform()
                changed()
            } }

        }
        watch = collector
        collector.start()
        if (!active || generation != activation) return
        resumePromptIfReady()
        if (active && generation == activation) refresh()
    }

    override fun stop() {
        if (!active) return
        active = false
        revokeRenameLiveMount()
        activation++
        stopping = true
        var failure: Throwable? = null
        fun retire(block: () -> Unit) { failure = closePreservingPrimaryFailure(failure, block) }
        try {
            cancelOpening()
            retire(viewport::stop)
            val focus = focusObserver
            focusObserver = null
            if (focus != null) retire {
                (if (focus.isAlive) focus else activity.window.decorView.viewTreeObserver)
                    .removeOnWindowFocusChangeListener(windowFocus)
            }
            retire { activity.lifecycle.removeObserver(lifecycleObserver) }
            val priorScan = scan
            val priorWatch = watch
            scan = null
            watch = null
            retire { priorScan?.cancel() }
            retire { priorWatch?.cancel() }
            loading = false
            pendingPercent.clear()
            publishedPage = null
            progressOnly = false
            retire(attachPlayback::retire)
            if (selected != null) {
                retire {
                    val rename = pendingRename?.takeIf(::matchesRenameEditor)
                    val prior = restore
                    if (rename == null || prior == null || prior === rename.stoppedDraft) {
                        val saved = saveStopSnapshot()
                        if (rename == null || restore === prior) {
                            // Saving the viewport can reenter. Do not resurrect a rename that
                            // completed inside the snapshot, or replace a newer restore.
                            if (rename != null && !matchesRenameEditor(rename)) discardSavedRenameEditor(saved)
                            restore = saved
                            if (rename != null && pendingRename === rename) rename.stoppedDraft = saved
                        }
                    }
                }
                retire(::collapse)
                catalogVerified = false
            }
            val clock = clockObserver
            clockObserver = null
            retire { clock?.close() }
            actions = emptyMap()
            menuKey = null
            clearSelection()
            retire { retireShare() }
            playbackRoute.invalidateProof()
            if (!host.isCurrentRoute && playbackRoute.request != null) retire(::finishRequest)
            if (promptReceipt == null || !host.isCurrentRoute || activity.isFinishing) retire(::retireDeletionOwner)
        } finally {
            stopping = false
        }
        failure?.let { throw it }
    }

    private fun info(row: Row) {
        mode = "info"
        infoPresentation?.close()
        infoPresentation = NativeLibraryInfoPresentation(
            activity, scope, rowIo, R.string.recording_details_loading,
            sameRevision = ::sameLibraryInfoRevision, fallbackId = { it.id },
            describeLocation = describeLocation, changed = ::changed,
        ).also {
            it.bind(row.recording)
        }
        changed()
    }

    private fun retireShare(reportFailure: Boolean = true) {
        shareJob?.cancel()
        shareJob = null
        val retired = shareDelivery
        shareDelivery = null
        retired?.retire(reportFailure)
    }

    private fun share(targets: List<Row>, current: () -> Boolean) {
        retireShare()
        fun report(failure: Throwable?) {
            AppFeedbackCenter.post(actionableErrorMessage(app, string(R.string.share_recording_failed), failure), FeedbackTone.ERROR)
            if (callerCanNavigate()) refresh()
        }
        lateinit var delivery: RecordingOpenResultDelivery<Intent>
        delivery = RecordingOpenResultDelivery(
            navigationAllowed = ::callerCanNavigate,
            deliver = { intent ->
                if (intent != null && current() && targets.none { held(it.recording) }) {
                    val title = if (targets.size == 1) R.string.share_recording_title else R.string.share_recordings_title
                    try { activity.startActivity(Intent.createChooser(intent, string(title))) }
                    catch (failure: RuntimeException) { report(failure) }
                }
            },
            deliverFailure = ::report,
            reportUndeliveredFailure = { report(null) },
            reportUndeliveredFailureWithCause = ::report,
            finish = { if (shareDelivery === delivery) shareDelivery = null },
        )
        shareDelivery = delivery
        shareJob = scope.launch {
            val intent = try { withContext(rowIo) { buildShareRecordingsIntent(app, targets.map(Row::recording)) } }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { delivery.complete(null, failure); return@launch }
            delivery.complete(intent)
        }
    }

    private fun commit(row: Row, failureText: Int, operation: suspend () -> Unit) {
        if (busy || !foreground() || held(row.recording)) return
        detailBackTarget = null
        selectionBack = null
        renameFocus = null
        operationBusy = true
        changed()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try { operation() }
                catch (failure: Exception) { error(failureText, failure) }
                finally { operationBusy = false; if (!closed) { refresh(); changed() } }
            }
        }
    }

    private fun beginRename(row: Row) {
        if (busy || held(row.recording) || byId[row.recording.id]?.key != row.key) return
        revokeRenameLiveMount()
        retireShare(reportFailure = false)
        if (selected?.key == row.key) {
            closeRange()
            mode = "rename"
            selected?.let(::updateRenameLiveMount)
        } else expand(row, initialMode = "rename")
        draft = row.recording.displayName.substringBeforeLast('.', row.recording.displayName)
        val session = checkNotNull(editorOwner)
        lateinit var request: NativeLibraryRenameFocus
        var acquiring = false
        fun admitted() = renameFocus === request && selected?.key == row.key && editorOwner == session &&
            mode == "rename" && !busy && menuKey == null && restore == null && catalogVerified &&
            byId[row.recording.id]?.key == row.key && !held(row.recording) && callerCanNavigate() &&
            !activity.isFinishing && !activity.isDestroyed
        request = NativeLibraryRenameFocus(row.key + ".name-edit") attempt@{ acquire ->
            if (acquiring || !admitted()) return@attempt false
            acquiring = true
            try {
                if (!acquire() || !admitted()) return@attempt false
                renameFocus = null
                true
            } finally {
                acquiring = false
            }
        }
        renameFocus = request
        changed()
    }

    private fun revokeRenameLiveMount() {
        renameLiveMount = null
        unverifiedRenameRow = null
    }

    private fun updateRenameLiveMount(row: Row) {
        if (mode != "rename") return
        val session = editorOwner ?: return
        // The row's last verified revision is independent of in-flight catalog proof.
        // Without a revision, only the same live Row can establish continuity.
        val revision = row.editorRevision
        val fieldId = row.key + ".name-edit"
        val old = renameLiveMount
        if (old != null && old.fieldId == fieldId && old.session == session && old.revision == revision &&
            (revision != null || unverifiedRenameRow === row)) return
        unverifiedRenameRow = if (revision == null) row else null
        renameLiveMount = NativeLibraryRenameMount(fieldId, session, revision)
    }

    private fun renameMountForPage(row: Row?, fieldId: String?, session: String?, uncovered: Boolean): NativeLibraryRenameMount? {
        val mount = renameLiveMount ?: return null
        if (!uncovered || !active || closed || !host.isCurrentRoute || restore != null || mode != "rename" ||
            row == null || selected !== row || editorOwner != session || mount.session != session ||
            mount.fieldId != fieldId || mount.revision != row.editorRevision ||
            (mount.revision == null && unverifiedRenameRow !== row)) return null
        return mount
    }

    private fun matchesRenameEditor(rename: RenameAttempt): Boolean =
        selected?.key == rename.rowKey && editorOwner == rename.editorOwner &&
            mode == "rename" && draft == rename.draft

    private fun renameEditorVisible(rename: RenameAttempt): Boolean =
        restore == null && foreground() && host.isCurrentRoute && matchesRenameEditor(rename)

    private fun discardSavedRenameEditor(saved: Bundle) {
        for (key in listOf("editor_owner", "id", "identity", "type", "size", "duration",
            "mode", "draft", "times", "start", "end")) saved.remove(key)
    }

    private fun retireRenameEditor(rename: RenameAttempt) {
        if (closed) return
        val saved = restore
        if (saved != null && saved === rename.stoppedDraft) {
            // Keep viewport state and any non-editor entries, not a stale rename draft.
            restore = Bundle(saved).also(::discardSavedRenameEditor)
        }
        if ((saved == null || saved === rename.stoppedDraft) && matchesRenameEditor(rename)) collapse()
    }

    // AppFeedbackCenter can replay across routes. Unlike the historical named notice, a
    // detached rename queues only localized status, never a name or formatted exception.
    private fun postRenameStatus(resId: Int, tone: FeedbackTone = FeedbackTone.ERROR) {
        AppFeedbackCenter.post(app.getString(resId), tone)
    }

    private fun renameSubmissionRow(mount: NativeLibraryRenameMount, rawDraft: String): Row? {
        val row = selected ?: return null
        if (!foreground() || busy || draft != rawDraft || renameLiveMount !== mount ||
            byId[row.recording.id] !== row ||
            renameMountForPage(row, row.key + ".name-edit", editorOwner, menuKey == null && failureSheet == null) !== mount ||
            held(row.recording)) return null
        return row
    }

    internal fun submitRenameFromEditor(mount: NativeLibraryRenameMount, draft: String): Boolean {
        val row = renameSubmissionRow(mount, draft) ?: return false
        cancelOpening()
        rename(row)
        return true
    }

    private fun rename(row: Row) {
        val submittedDraft = draft
        val name = submittedDraft.trim()
        renameValidation = when {
            name.isBlank() -> string(R.string.rename_recording_invalid)
            hasIllegalRecordingNameCharacters(name) -> string(R.string.rename_recording_illegal_chars)
            else -> null
        }
        if (renameValidation != null) { changed(); return }
        if (busy || !foreground() || !host.isCurrentRoute || held(row.recording)) return
        val rename = RenameAttempt(row.key, editorOwner ?: return, submittedDraft)
        if (restore != null || !matchesRenameEditor(rename)) return
        detailBackTarget = null
        selectionBack = null
        renameFocus = null
        pendingRename = rename
        operationBusy = true
        changed()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                deliverTerminalResult(
                    deliver = {
                        // Classify only the accepted repository call, not terminal UI or cleanup.
                        val result = try {
                            Result.success(renameRecording(app, row.recording, name))
                        } catch (failure: Exception) {
                            Result.failure(failure)
                        }
                        finishRename(rename, row, result)
                    },
                    finish = {
                        if (pendingRename === rename) {
                            pendingRename = null
                            operationBusy = false
                            if (!closed) { refresh(); changed() }
                        }
                    },
                )
            }
        }
    }

    private fun finishRename(rename: RenameAttempt, row: Row, result: Result<RecordingEntity?>) {
        val failure = result.exceptionOrNull()
        val renamed = result.getOrNull()
        if (renamed == null) {
            when {
                failure == null || failure is RecordingRenameDefiniteFailure -> {
                    val text = if (failure == null) R.string.rename_recording_rejected else R.string.rename_recording_failed
                    if (renameEditorVisible(rename)) {
                        val reason = if (failure == null) string(text)
                            else actionableErrorMessage(app, string(text), failure)
                        if (renameEditorVisible(rename)) {
                            renameValidation = reason
                            changed()
                            return
                        }
                    }
                    postRenameStatus(text)
                }
                else -> {
                    if (!closed) playbackRoute.invalidateProof()
                    retireRenameEditor(rename)
                    postRenameStatus(R.string.rename_recording_uncertain)
                }
            }
            return
        }

        if (!closed) playbackRoute.invalidateProof()
        runCleanupReportingThrowable(
            cleanup = { RecordingPlayback.renamed(row.recording, renamed) },
            onFailure = { failure ->
                // Keep the playback diagnostic separate from the successful rename.
                android.util.Log.w("RecordingPlayback", "Saved recording playback failed", failure)
                AppFeedbackCenter.post(app.getString(R.string.recording_playback_failed), FeedbackTone.ERROR)
            },
        )
        val visible = renameEditorVisible(rename)
        retireRenameEditor(rename)
        if (!closed) {
            val original = byId[row.recording.id]
            if (original?.key == row.key && (renamed.id == row.recording.id || renamed.id !in byId)) {
                val key = if (same(original.recording, renamed)) original.key else "$instance.${++serial}"
                val replacement = Row(key, renamed, original.verified)
                rows = rows.map { if (it === original) replacement else it }
                byId = rows.associateBy { it.recording.id }
                if (selected === original && key == original.key) {
                    selected = replacement
                    updateRenameLiveMount(replacement)
                }
                rebuildSections()
            }
        }
        if (visible && foreground() && host.isCurrentRoute && selected == null && restore == null)
            message(renamed.displayName)
        else postRenameStatus(R.string.rename_recording_succeeded, FeedbackTone.SUCCESS)
    }

    private fun processTrimDraft(editor: NativeLibraryDetail, commit: Boolean = false): Boolean {
        val from = timeDrafts["start"]
        val until = timeDrafts["end"]
        if (from == null && until == null) return !commit && timeDrafts.isEmpty() && editor.end > editor.start
        if (from == null || until == null) {
            val start = from != null
            val millis = parseTrimBoundaryEdit((from ?: until)!!, editor.duration, start)
            if (millis < 0) return false
            if (commit) {
                timeDrafts.clear()
                editor.boundary(start, millis)
            }
        } else {
            val start = parseNativeLibraryTimeInput(from) ?: return false
            val end = parseNativeLibraryTimeInput(until) ?: return false
            if (start < 0 || end > editor.duration || start >= end) return false
            if (commit) {
                timeDrafts.clear()
                editor.interval(start, end)
            }
        }
        return true
    }

    private fun trimBoundaryInputAvailable(editor: NativeLibraryDetail) = editor.trimming && editor.prepared &&
        !editor.gestureActive && detailBackTarget?.detail !== editor && callerCanNavigate() && editor.view.let {
            it.isAttachedToWindow && it.isShown && it.windowVisibility == View.VISIBLE && it.isEnabled && it.hasWindowFocus()
        }

    private fun applyTimes(editor: NativeLibraryDetail): Boolean {
        if (timeDrafts.isEmpty()) return true
        if (editor.trimming) {
            if (!trimBoundaryInputAvailable(editor)) return false
            if (processTrimDraft(editor, commit = true)) return true
        } else {
            val position = timeDrafts["seek"]?.let(::parseNativeLibraryTimeInput)
            if (position != null && position in 0..editor.duration) {
                timeDrafts.clear()
                editor.seek(position)
                return true
            }
        }
        message(string(R.string.native_library_invalid_range))
        return false
    }

    private fun saveTrim(row: Row, editor: NativeLibraryDetail) {
        if (!editor.prepared || !editor.trimming || editor.gestureActive || busy || !foreground() ||
            held(row.recording) || range !== editor || !editor.view.isAttachedToWindow || !editor.view.isShown) return
        val context = app
        val notifications = NotifyFileReceiver(context)
        val from = editor.start
        val until = editor.end
        if (from >= until) return
        editor.stopPreview()
        detailBackTarget = null
        val acceptedKey = row.key
        fun visible() = foreground() && host.isCurrentRoute && selected?.key == acceptedKey &&
            range?.view?.let { it.isAttachedToWindow && it.isShown && it.windowVisibility == View.VISIBLE } == true
        var saved = false
        val receiver = trimSave.begin(visible = visible(),
            onSaved = {
                val handled = trimSave.active
                saved = true
                if (selected?.key == acceptedKey) range?.takeIf { it.trimming }?.leaveTrim()
                if (!visible()) handled?.setUiVisible(false)
            },
            onFailed = { failure ->
                val handled = trimSave.active
                if (visible()) showError(recordingTrimFailureMessage(context, failure))
                if (!visible()) handled?.setUiVisible(false)
            },
            onDetachedSuccess = notifications::fileReady,
            onDetachedFailure = { failure -> notifications.fileFailed(recordingTrimFailureMessage(context, failure), failure) },
            onFinished = { if (visible()) refresh(userInitiated = false, showSpinner = !saved) },
        ) ?: return
        launchAcceptedNativeTrim(scope, context, row.recording, from, until, receiver)
        changed()
    }

    private fun canDelete() = deletion.acceptsDeletions && unknownDeletion == null && !classifyingDeletion && promptReceipt == null

    private fun delete(targets: List<Row>) {
        if (busy || !foreground() || !canDelete() || targets.isEmpty() ||
            targets.any { byId[it.recording.id]?.key != it.key || held(it.recording) || it in undo }) return
        val recordings = targets.map(Row::recording)
        commit(targets.first(), R.string.recording_delete_failed) {
            val originalDeadline = deadlineUptime
            var restartAt: Long? = null
            playbackHolds = recordings
            playbackRoute.request?.takeIf { recordings.any(it::matches) }?.let { playbackRoute.invalidateProof() }
            retiredDuringCheck = false
            classifyingDeletion = true
            val oldDeadline = deadline
            deadline = null
            oldDeadline?.cancel()
            try {
                recordings.forEach(stopPlayback)
                if (recordings.any { row -> restore?.let { matchesSaved(row, it) } == true }) restore = null
                if (targets.any { it.key == selected?.key }) collapse()
                clearSelection()
                menuKey = null
                changed()
                val plan = if (android.os.Build.VERSION.SDK_INT >= 30 && recordings.any { it.storageType == RecordingStorageType.MEDIASTORE })
                    planDeletion(app, recordings) else RecordingDeletionPlan(recordings, emptyList())
                // The process owns the OS request even when Library retires. Only its exact receipt
                // can release our timer and playback hold, after the route is resumed.
                if (plan.prompt.isNotEmpty()) promptReceipt = enqueuePrompt(plan.prompt)
                val direct = targets.filter { it.recording in plan.undo }
                if (direct.isNotEmpty()) {
                    undoRevision = checkNotNull(deletion.extendUndoWindow())
                    undo = (undo + direct).distinctBy(Row::key)
                    rebuildSections()
                    try { changed() } catch (failure: Exception) {
                        RecordingIncidentStore.recordUnexpectedErrorInBackground(app, "Library Undo publication", failure)
                    }
                }
            } catch (failure: Exception) {
                restartAt = originalDeadline
                throw failure
            } finally {
                classifyingDeletion = false
                val receipt = promptReceipt
                when {
                    retiredDuringCheck || closed || !host.isCurrentRoute -> retireDeletionOwner()
                    receipt != null -> {
                        promptWaiter = scope.launch {
                            try { receipt.await() }
                            finally { if (promptReceipt === receipt) resumePromptIfReady() }
                        }
                    }
                    else -> {
                        releasePlaybackHolds()
                        undoRevision?.let { scheduleUndo(it, restartAt) }
                    }
                }
            }
        }
    }

    private fun releasePlaybackHolds() {
        val checkAgain = playbackRoute.request?.let { playbackHolds.any(it::matches) } == true
        playbackHolds = emptyList()
        if (checkAgain) { playbackRoute.invalidateProof(); refresh() }
    }

    private fun resumePromptIfReady() {
        if (classifyingDeletion || promptReceipt?.isCompleted != true || !foreground() || !host.isCurrentRoute) return
        promptReceipt = null
        promptWaiter = null
        releasePlaybackHolds()
        undoRevision?.let { scheduleUndo(it) }
        changed()
    }

    private fun retireDeletionOwner() {
        if (classifyingDeletion) { retiredDuringCheck = true; return }
        promptReceipt = null
        promptWaiter?.cancel()
        promptWaiter = null
        playbackRoute.invalidateProof()
        playbackHolds = emptyList()
        handoffDeletions()
    }

    private fun scheduleUndo(revision: Long, originalDeadline: Long? = null) {
        deadline?.cancel()
        val generation = activation
        deadline = scope.launch {
            runLibraryUndoDeadline(deletion, revision, FeedbackTimeout.bind(activity), waitForDuration = { timeout ->
                val now = android.os.SystemClock.uptimeMillis()
                val wait = originalDeadline?.let { (it - now).coerceIn(0, timeout) } ?: timeout
                deadlineUptime = now + wait.coerceAtMost(Long.MAX_VALUE - now)
                kotlinx.coroutines.delay(wait)
            }) {
                undoRevision = null
                submitAndSettle(undo, reconcileForeground = true)
            }
            if (active && activation == generation) refresh()
        }
    }

    private fun handoffDeletions() {
        if (unknownDeletion != null) return
        val targets = undo
        val revision = deletion.handoffToBackground(targets.isNotEmpty()) ?: return
        deadline?.cancel()
        undoRevision = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (submitAndSettle(targets)) deletion.completeBackgroundCommit(revision) {}
            if (active) refresh()
        }
    }

    private suspend fun submitAndSettle(targets: List<Row>, reconcileForeground: Boolean = false): Boolean = withContext(NonCancellable) {
        val generation = activation
        val result = try { submitDeletion(app, targets.map(Row::recording)).await() }
        catch (_: Exception) { null } // The process owner reports physical failures.
        val complete = result != null && result.outcomes.size == targets.size
        if (complete) {
            settleDeletions(targets, checkNotNull(result))
            undo = emptyList()
        } else unknownDeletion = targets
        rebuildSections()
        changed()
        if (reconcileForeground && complete && result != null && !result.cleanupFailed && result.outcomes.all { it } &&
            active && !closed && activation == generation) {
            reconcileDeleteSurvivors(targets, generation)
        }
        complete
    }

    private suspend fun reconcileDeleteSurvivors(deleted: List<Row>, generation: Long) {
        val survivors = byId
        val currentScan = scan
        val metadata = try { knownRecordings(app) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return } // The scheduled authoritative refresh can recover.
        if (!active || closed || activation != generation || scan !== currentScan || byId !== survivors) return
        val removed = deleted.associateBy { it.recording.id }
        val records = buildList {
            for (row in metadata) {
                if (removed[row.id]?.let { same(it.recording, row) } == true) continue
                val previous = survivors[row.id]?.takeIf { it.verified }?.recording
                if (previous != null && row.missingSinceMillis == null &&
                    previous.waveformRevision.isNotBlank() && previous.waveformRevision == recordingWaveformRevision(row) &&
                    isValidRecordingWaveformCache(previous, previous.waveformData, previous.waveformRevision)) {
                    add(row.copy(waveformData = previous.waveformData, waveformRevision = previous.waveformRevision))
                } else {
                    // The cheap read supplies metadata only, even if an adapter attached cached bytes.
                    add(if (row.waveformData.isEmpty() && row.waveformRevision.isEmpty()) row
                        else row.copy(waveformData = "", waveformRevision = ""))
                }
            }
        }
        install(records, authoritative = false, afterDeletion = true)
        changed()
    }

    private fun settleDeletions(targets: List<Row>, result: RecordingDeletionBatchResult) {
        val deleted = targets.filterIndexed { index, _ -> result.outcomes.getOrNull(index) == true }.mapTo(hashSetOf(), Row::key)
        rows = rows.filterNot { it.key in deleted }
        byId = rows.associateBy { it.recording.id }
    }

    override fun page(): NativePage {
        val prior = publishedPage
        if (progressOnly && prior != null) {
            // Reuse controls only for the publication caused by this progress event. A caller
            // asking again can observe transport, foreground and process state independently.
            progressOnly = false
            var revised: MutableList<NativeItem>? = null
            for (index in pendingItemIndices) {
                val item = prior.items[index]
                val percent = pendingPercent[item.id.removePrefix("save-job:")] ?: continue
                val value = activity.getString(R.string.save_job_progress, item.saveJobStatus, percent)
                if (value != item.value) {
                    val items = revised ?: prior.items.toMutableList().also { revised = it }
                    items[index] = item.copy(value = value)
                }
            }
            return revised?.let { prior.copy(items = it).also { page -> publishedPage = page } } ?: prior
        }
        val items = mutableListOf<NativeItem>()
        val recordingSelectionActive = marked.isNotEmpty()
        if (marked.isEmpty()) items += normalToolbar(enabled = admitsToolbarDismiss())
        var sheet: NativeConfirmationSheet? = null
        var anchoredMenu: NativeAnchoredMenuModel<NativeItem>? = null
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val bindings = NativeLibraryEditors.forPage(selected?.editorRevision, editorOwner, catalogVerified && restore == null,
            range?.let { it.loadingWaveform || (it.trimming && !it.prepared) } == true)
        fun add(id: String, label: String, value: String = "", kind: String = "button", enabled: Boolean = true,
                editorField: String? = null, trimProgress: TrimAccessibility? = null,
                recordingSummary: RecordingSummaryMetadata? = null, recordingSelectionActive: Boolean = false,
                trimReadoutBoundaries: LibraryTimeReadout.Boundaries? = null, run: ((String) -> Unit)? = null) {
            val restoreKey = editorField?.let(bindings::key)
            items += NativeItem(id, label, value, kind, enabled, editorRestoreKey = restoreKey,
                validationError = renameValidation.takeIf { editorField == "rename" }, trimBoundaryProgress = trimProgress,
                recordingSummary = recordingSummary, recordingSelectionActive = recordingSelectionActive,
                trimReadoutBoundaries = trimReadoutBoundaries)
            if (run != null && enabled) handlers[id] = run
        }
        fun text(id: String, label: String, value: String = "") = add(id, label, value, kind = "text")
        if (notice.isNotEmpty()) text("library.notice", notice)
        undoRevision?.let { revision ->
            val description = activity.getString(R.string.native_library_pending_delete, undo.joinToString { it.recording.displayName })
            add("library.$instance.$revision.undo", string(R.string.undo), description) {
                if (!(classifyingDeletion && retiredDuringCheck) && deletion.undo(revision)) {
                    deadline?.cancel()
                    undoRevision = null
                    undo = emptyList()
                    rebuildSections()
                    changed()
                    deliverRequest()
                }
            }
        }
        fun section(entry: LibraryListItem) {
            val id = sectionId(entry)
            when (entry) {
                is LibraryListItem.Header -> add(id, entry.dateLabel, kind = "heading")
                is LibraryListItem.SaveRecoveryStatus -> text(id, entry.message)
                LibraryListItem.RetryFailedSaves -> add(id, string(R.string.library_retry)) { refresh(true) }
                is LibraryListItem.Pending -> {
                    val job = entry.save
                    val state = string(when (job.phase) {
                        SavePhase.QUEUED -> R.string.save_job_queued
                        SavePhase.SAVING -> R.string.save_job_materializing
                        SavePhase.RECOVERING -> R.string.save_job_recovering
                        SavePhase.FAILED -> R.string.save_job_failed
                    })
                    val status = job.error ?: state
                    val value = pendingPercent[job.id]?.let { percent ->
                        activity.getString(R.string.save_job_progress, status, percent)
                    } ?: status
                    items += NativeItem(id, job.displayName, value, kind = "text",
                        saveJobPhase = job.phase, saveJobStatus = status)
                }
                is LibraryListItem.Recording -> {
                    val item = byId.getValue(entry.recording.id)
                    val record = item.recording
                    fun current(requireMounted: Boolean = true, menuDuringSave: Boolean = false): Row? {
                        val current = byId[record.id] ?: return null
                        if (current.key != item.key || selected?.key == item.key || mode.isNotEmpty() ||
                            held(current.recording)) return null
                        if ((busy || range?.trimming == true) && !(menuDuringSave && trimSave.active != null)) return null
                        val index = catalogWindow.indexOf(id) ?: return null
                        return current.takeIf { !requireMounted || index in catalogWindow.first until catalogWindow.endExclusive || menuKey == item.key }
                    }
                    fun toggle() {
                        retireShare()
                        restore = null
                        menuKey = null
                        if (selected != null) collapse()
                        if (!marked.remove(item.key)) marked.add(item.key)
                        if (marked.isEmpty()) selectionBack = null
                        changed()
                    }
                    withLibraryRowFields(activity, record) { rtl, timestamp, duration, size ->
                        val metadata = composeLibraryRowMetadata(rtl, timestamp, duration, size)
                        val playing = playbackState.value.let { it.playing && it.matches(record) }
                        val caption = if (playing) string(R.string.recording_playback_playing) + " · " + metadata else metadata
                        val subtitle = "$duration • $size"
                        val summary = RecordingSummaryMetadata(
                            if (playing) activity.getString(R.string.native_library_row_playing_details, subtitle) else subtitle,
                            timestamp, if (playing) string(R.string.native_library_row_playing) else null,
                        )
                        add(id, record.displayName, caption,
                            kind = if (item.key in marked) "library-recording-selected" else "library-recording",
                            enabled = mode.isEmpty() && !held(record) && ((!busy && range?.trimming != true) || trimSave.active != null),
                            recordingSummary = summary, recordingSelectionActive = recordingSelectionActive) { gesture ->
                            val intent = LibraryRowGesture.resolve(gesture, marked.isNotEmpty())
                            val live = current(menuDuringSave = intent == LibraryRowGesture.Menu) ?: return@add
                            when (intent) {
                                LibraryRowGesture.Toggle -> toggle()
                                LibraryRowGesture.Menu -> { detailBackTarget = null; menuKey = live.key; changed() }
                                LibraryRowGesture.Open -> {
                                    openManually(live)
                                }
                                null -> Unit
                            }
                        }
                    }
                    if (menuKey == item.key) {
                        val options = mutableListOf<NativeItem>()
                        val actionable = current() != null
                        fun option(key: String, res: Int, enabled: Boolean = true, run: (Row) -> Unit) {
                            val action = NativeItem("$id.$key", string(res), enabled = actionable && enabled)
                            options += action
                            if (action.enabled) handlers[action.id] = handle@{
                                val live = current() ?: return@handle
                                if (menuKey != live.key) return@handle
                                menuKey = null
                                run(live)
                                changed()
                            }
                        }
                        option("rename", R.string.rename_recording, run = ::beginRename)
                        option("info", R.string.recording_info) { expand(it, initialMode = "info"); info(it) }
                        option("share", R.string.share_recording) {
                            // Menu admission requires a mounted row. The accepted revision can finish off-screen.
                            share(listOf(it)) { current(requireMounted = false) != null }
                        }
                        option("trim", R.string.trim_recording, recordingHasStableTrimIdentity(record) &&
                            canEnterInlineTrim(record.durationMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())) {
                            expand(it); range?.let(::beginTrim)
                        }
                        option("delete", R.string.delete_recording, canDelete()) { delete(listOf(it)) }
                        option("select", R.string.multi_select) { toggle() }
                        val dismiss = "$id.cancel"
                        handlers[dismiss] = {
                            if (menuKey == item.key) { menuKey = null; changed() }
                        }
                        anchoredMenu = NativeAnchoredMenuModel(id, options, dismiss)
                    }
                }
            }
        }
        val row = selected
        val editor = range
        val renameSession = editorOwner
        var renameFieldId: String? = null
        val expandedKey = row?.key?.plus(".open")
        val menuId = menuKey?.plus(".open")
        val queryKeys = buildList {
            expandedKey?.let(::add); menuId?.let(::add)
            if (row == null) for (id in marked) add("$id.open")
        }
        val pinCount = (if (expandedKey == null) 0 else 1) + (if (menuId == null) 0 else 1)
        val projected = catalogWindow.project(queryKeys, pinCount)
        if (row == null) {
            if (marked.isNotEmpty()) {
                val targets = (pinCount until queryKeys.size).mapNotNull { projected[5 + it].takeIf { n -> n >= 0 } }.sorted().map { index ->
                    val entry = sections[index] as LibraryListItem.Recording
                    byId.getValue(entry.recording.id)
                }
                val keys = targets.map(Row::key).toSet()
                fun current() = keys == marked && targets.all { byId[it.recording.id]?.key == it.key && !held(it.recording) }
                val count = activity.resources.getQuantityString(R.plurals.recordings_selected, marked.size, marked.size)
                add("library.selection.clear", string(R.string.clear_selection), enabled = !busy) {
                    if (!busy && mode.isEmpty() && keys == marked) { clearSelection(); changed(); deliverRequest() }
                }
                text("library.selection.count", count)
                add("library.selection.share", string(R.string.share_recording), enabled = !busy && current()) {
                    if (!busy && mode.isEmpty() && current()) share(targets, ::current)
                }
                add("library.selection.delete", string(R.string.delete_recording), enabled = !busy && current() && canDelete()) {
                    if (mode.isEmpty() && current()) delete(targets)
                }
            }
            add("library.refresh", string(R.string.native_library_refresh), enabled = !loading || !refreshSpinner) { notice = ""; refresh(userInitiated = true) }
            if (sections.isEmpty()) {
                val failure = catalogFailure
                when {
                    failure != null -> {
                        text("library.status", failure)
                        add("library.retry", string(R.string.library_retry), enabled = !loading) { refresh(true) }
                    }
                    loading -> text("library.status", string(R.string.reverb_loading_recordings))
                    loaded -> text("library.status", string(R.string.reverb_library_empty))
                }
            }
        }
        fun expanded(row: Row, editor: NativeLibraryDetail?) {
            val recording = row.recording
            val revision = detailRevision
            val publishedMode = mode
            val trimming = editor?.trimming == true
            fun current() = detailRevision == revision && range === editor && selected?.key == row.key &&
                mode == publishedMode && (editor?.trimming == true) == trimming && host.isCurrentRoute &&
                menuKey == null && failureSheet == null
            fun available() = !busy && !held(recording)
            fun ready() = available() && (!trimming || editor?.prepared == true)
            fun button(key: String, res: Int, enabled: () -> Boolean = ::available, block: () -> Unit) {
                val trimButton = trimming && (key == "save" || key == "cancel")
                val id = if (trimButton) "${row.key}.$revision.$key" else "${row.key}.$key"
                add(id, string(res), kind = if (trimButton) "library-trim-button" else "button", enabled = enabled()) {
                    if (current() && enabled()) block()
                }
            }
            if (mode != "rename") add(row.key + ".name", recording.displayName, kind = "heading")
            if (mode.isNotEmpty()) editor?.view?.visibility = View.GONE
            when (mode) {
                "rename" -> {
                    val fieldId = row.key + ".name-edit"
                    renameFieldId = fieldId
                    add(fieldId, string(R.string.native_library_name), draft, "edit", available(), editorField = "rename") {
                        if (!current() || !available()) return@add
                        if (draft != it) {
                            draft = it
                            renameValidation = null
                            changed()
                        }
                    }
                    renameValidation?.let { text(row.key + ".name-error", it) }
                    button("cancel", R.string.common_cancel) { collapse(); retryPlayback() }
                    val mount = renameLiveMount
                    button("save", R.string.done, enabled = { available() && draft.isNotBlank() }) {
                        if (mount != null) renameSubmissionRow(mount, draft)?.let(::rename)
                    }
                }

                "info" -> {
                    text(row.key + ".date", string(R.string.recording_details_started), formatRecordingStartTimestamp(app, recording.startedAtMillis))
                    text(row.key + ".length", string(R.string.recording_details_duration), elapsed(recording.durationMillis))
                    text(row.key + ".size", string(R.string.recording_details_size), Formatter.formatFileSize(app, recording.sizeBytes))
                    text(row.key + ".codec", string(R.string.recording_details_codec), recording.codecSummary)
                    text(row.key + ".mime", string(R.string.recording_details_mime), recording.mimeType)
                    infoPresentation?.let { info ->
                        info.bind(recording)
                        text(row.key + ".location", string(R.string.recording_details_location), info.location)
                    }
                    button("cancel", R.string.close, { true }) { collapse(); retryPlayback() }
                }
                else -> {
                    if (editor == null) return
                    if (trimming) {
                        val heading = row.key + ".trim-heading"
                        add(heading, string(R.string.trim_recording), kind = "heading")
                        val intervalMillis = (editor.end - editor.start).coerceAtLeast(0)
                        text("$heading.interval", formatRangeTimeInput(intervalMillis / 1000.0))
                    }
                    fun admitsBoundary() = current() && ready() && trimBoundaryInputAvailable(editor)
                    fun adjustBoundary(start: Boolean, at: Int): Boolean {
                        if (!admitsBoundary()) return false
                        timeDrafts.remove(if (start) "start" else "end")
                        editor.boundary(start, at)
                        return true
                    }
                    val boundaries = if (trimming) {
                        trimReadoutBoundaries ?: object : LibraryTimeReadout.Boundaries {
                            override val durationMillis get() = if (current()) editor.duration else 0
                            override val inputEnabled get() = admitsBoundary()
                            override fun currentMillis(start: Boolean) = if (start) editor.start else editor.end
                            override fun selectBoundary(isStart: Boolean): Boolean =
                                admitsBoundary() && editor.selectBoundary(isStart)
                            override fun adjust(start: Boolean, millis: Int) = adjustBoundary(start, millis)
                        }.also { trimReadoutBoundaries = it }
                    } else null
                    val rangeEnabled = available()
                    add(editor.id, string(R.string.range_export_duration), kind = "library-range", enabled = rangeEnabled,
                        trimReadoutBoundaries = boundaries)
                    // Only these passive trim labels publish the current endpoint as an ink bit.
                    val activeStart = if (trimming) editor.trimActiveStart else null
                    items += NativeItem(editor.id + ".position", nativeLibraryReadoutText(activity,
                        nativeLibraryPlayerTimeUnit(editor.firstReadoutMillis, trimming), trimming, editor.readoutPreparing),
                        kind = "text", checked = activeStart == true)
                    items += NativeItem(editor.id + ".duration",
                        nativeLibraryPlayerTimeText(nativeLibraryPlayerTimeUnit(editor.lastReadoutMillis, trimming), trimming),
                        kind = "text", checked = activeStart == false)
                    editor.view.isEnabled = rangeEnabled
                    editor.view.visibility = View.VISIBLE
                    val state = playbackState.value
                    val playing = if (editor.trimming) editor.previewPlaying else state.matches(recording) && (state.playing || state.wantsPlayback)
                    fun togglePlayback() {
                        attachPlayback.retire()
                        editor.cancelFineSeek()
                        if (editor.trimming) {
                            if (editor.previewPlaying || applyTimes(editor)) editor.togglePreview()
                        } else if (playbackState.value.let { it.matches(recording) && (it.playing || it.wantsPlayback) }) RecordingPlayback.pause(recording)
                        else {
                            RecordingPlayback.play(app, recording, editor.cursor.takeIf { editor.touchedPosition })
                        }
                    }
                    button("play", if (playing) R.string.player_pause else R.string.player_play, ::ready, ::togglePlayback)
                    val key = editor.fineSeekKey
                    val old = fineSeekModel
                    val seconds = editor.duration / 1000f
                    val enabled = ready()
                    val puck = if (old != null && old.interactionKey === key) {
                        if (old.durationSeconds == seconds && old.playing == playing && old.enabled == enabled) old
                        else old.copy(durationSeconds = seconds, playing = playing, enabled = enabled)
                    } else {
                        fun admitted() = current() && ready() && editor.fineSeekKey === key && callerCanNavigate() &&
                            editor.view.isAttachedToWindow && editor.view.isShown && editor.view.hasWindowFocus()
                        NativeFineSeekModel(key, seconds, playing, enabled, compact = true,
                            begin = { rate -> if (admitted()) editor.beginFineSeek(rate, ::admitted) else null },
                            toggle = { if (admitted()) togglePlayback() })
                    }
                    fineSeekModel = puck
                    items += NativeItem(editor.id + ".fine-seek", string(R.string.native_library_seek_time),
                        kind = "fine-seek", enabled = enabled, fineSeek = puck)
                    fun edit(key: String, res: Int, millis: Int) {
                        val progress = if (trimming) {
                            val start = key == "start"
                            val apply = boundaryActions.getOrPut(key) {
                                TrimAccessibility.Apply { at -> adjustBoundary(start, at) }
                            }
                            TrimAccessibility(editor.duration, start, millis, apply)
                        } else null
                        add(row.key + "." + key, string(res), timeDrafts[key] ?: nativeLibraryTimeInput(millis), "edit",
                            ready(), editorField = key, trimProgress = progress) { value ->
                            val acceptsEdit = if (trimming) trimBoundaryInputAvailable(editor) else !editor.gestureActive
                            if (current() && ready() && acceptsEdit) {
                                val wasValid = !trimming || processTrimDraft(editor)
                                timeDrafts[key] = value.take(16)
                                if (trimming && wasValid != processTrimDraft(editor)) changed()
                            }
                        }
                    }
                    if (editor.trimming) {
                        edit("start", R.string.trim_start_accessibility, editor.start)
                        edit("end", R.string.trim_end_accessibility, editor.end)
                        button("apply", R.string.done, ::ready) { applyTimes(editor) }
                        button("cancel", R.string.common_cancel, { !busy }) {
                            detailBackTarget = null
                            timeDrafts.clear()
                            editor.leaveTrim()
                        }
                        button("save", if (trimSave.active != null) R.string.trim_saving else R.string.trim_save_copy,
                            { ready() && !editor.gestureActive && processTrimDraft(editor) }) {
                            if (applyTimes(editor)) saveTrim(row, editor)
                        }
                    } else {
                        button("trim", R.string.trim_recording, { available() && canEnterInlineTrim(editor.duration) &&
                            recordingHasStableTrimIdentity(recording) }) {
                            beginTrim(editor)
                        }
                        edit("seek", R.string.native_library_seek_time, editor.cursor)
                        button("apply", R.string.done) { applyTimes(editor) }
                        button("rename", R.string.rename_recording) { beginRename(row) }
                        button("share", R.string.share_recording) { share(listOf(row), ::current) }
                        button("info", R.string.recording_info, { available() || (classifyingDeletion && !held(recording)) }) {
                            closeRange(); info(row)
                        }
                        button("delete", R.string.delete_recording, { available() && canDelete() }) { delete(listOf(row)) }
                        button("collapse", R.string.close, { !busy }) { collapse() }
                    }
                }
            }
        }
        val expandedIndex = if (expandedKey == null) -1 else projected[5]
        val itemRows = mutableMapOf<String, Int>()
        for (at in 5 + queryKeys.size until projected.size) {
            val index = projected[at]
            val firstItem = items.size
            if (index == expandedIndex && row != null) expanded(row, editor)
            else section(sections[index])
            for (i in firstItem until items.size) itemRows[items[i].id] = index
        }
        val openingRowId = openingReveal?.takeIf { catalogVerified }?.let { opening ->
            openingReveal = null
            selected?.takeIf { opening.matches(it.recording) && stillPlaying(opening, playbackState.value) }?.key?.plus(".open")
        }
        viewport.bind(catalogWindow.ids, sections, catalogVerified, byId::containsKey, openingRowId)
        failureSheet?.let { (generation, description) ->
            val dismiss = NativeItem("$instance.error.$generation.close", string(R.string.close))
            handlers[dismiss.id] = { if (failureSheet?.first == generation) dismissFailure() }
            sheet = NativeConfirmationSheet(string(R.string.error), description, listOf(dismiss), dismiss.id)
        }
        val modal = sheet
        val menu = anchoredMenu.takeIf { modal == null }
        actions = when {
            modal != null -> handlers.filterKeys { key -> modal.actions.any { it.id == key } }
            menu != null -> handlers.filterKeys { key -> key == menu.dismissId || menu.actions.any { it.id == key } }
            else -> handlers
        }
        return NativePage(string(R.string.files_tab), items, editorsReady = bindings.ready, sheet = modal, anchoredMenu = menu,
            libraryRenameFocus = renameFocus, libraryInfo = infoPresentation,
            renameLiveMount = renameMountForPage(row, renameFieldId, renameSession, modal == null && menu == null),
            detailTarget = row?.takeUnless { waveformAwaitingVerification == it.key }?.let { LibraryDetailTarget(it.key, when (mode) {
                "rename" -> LibraryDetailMode.RENAME
                "info" -> LibraryDetailMode.INFO
                else -> LibraryDetailMode.PLAYBACK
            }) }, libraryWindow = NativeLibraryWindow(catalogWindow.revision, catalogWindow.slots, catalogWindow.first,
                catalogWindow.endExclusive, itemRows, requestWindow, cancelOpening, catalogWindow, catalogWindow.ids)).also { page ->
            publishedPage = page
            pendingItemIndices = items.indices.filter { items[it].saveJobPhase != null }
        }
    }

    override fun action(id: String, value: String) {
        if (foreground()) actions[id]?.let { handle -> cancelOpening(); handle(value) }
    }

    override val previewsRouteBack: Boolean
        get() = failureSheet == null && !busy && menuKey == null && mode.isEmpty() &&
            range?.trimming != true && marked.isEmpty() && selected == null

    fun admitsBodyDismiss(): Boolean = callerCanNavigate() && !activity.isFinishing &&
        !activity.isDestroyed && activity.window.decorView.windowVisibility == View.VISIBLE &&
        !busy && menuKey == null && mode.isEmpty()

    fun admitsToolbarDismiss(): Boolean =
        marked.isEmpty() && mode.isEmpty() && menuKey == null && failureSheet == null && !busy

    private fun normalToolbar(enabled: Boolean = true) = listOf(
        NativeItem("nav:back", string(R.string.back), enabled = enabled),
        NativeItem("nav:about", string(R.string.app_name), enabled = enabled),
        NativeItem("nav:settings", string(R.string.open_settings), enabled = enabled),
    )

    private fun clearSelection() {
        selectionBack = null
        marked.clear()
    }

    fun currentSelectionBack(): NativeLibrarySelectionBackTarget? {
        if (marked.isEmpty() || selected != null || menuKey != null || busy || !callerCanNavigate() ||
            activity.isFinishing || activity.isDestroyed) {
            selectionBack = null
            return null
        }
        return selectionBack ?: NativeLibrarySelectionBackTarget(normalToolbar()).also { selectionBack = it }
    }

    fun commitSelectionBack(target: NativeLibrarySelectionBackTarget) {
        if (selectionBack !== target || currentSelectionBack() !== target) return
        clearSelection()
        changed()
        deliverRequest()
    }

    fun cancelSelectionBack(target: NativeLibrarySelectionBackTarget) {
        if (selectionBack === target) selectionBack = null
    }

    fun hasAttachedDetailForBack(): Boolean = range?.view?.isAttachedToWindow == true

    fun currentDetailBack(): NativeLibraryDetailBackTarget? {
        val row = selected
        val detail = range
        if (row == null || detail == null || busy || mode.isNotEmpty() || menuKey != null ||
            marked.isNotEmpty() || !callerCanNavigate() || activity.isFinishing || activity.isDestroyed ||
            byId[row.recording.id]?.key != row.key || held(row.recording)) {
            detailBackTarget = null
            return null
        }
        val current = detailBackTarget
        if (current != null && current.detail === detail && current.rowKey == row.key) return current
        return NativeLibraryDetailBackTarget(row.key, detail).also { detailBackTarget = it }
    }

    fun cancelDetailBack(target: NativeLibraryDetailBackTarget) {
        if (detailBackTarget === target) detailBackTarget = null
    }

    fun isCurrentDetailBack(target: NativeLibraryDetailBackTarget): Boolean =
        detailBackTarget === target && currentDetailBack() === target

    fun commitDetailBack(target: NativeLibraryDetailBackTarget) {
        if (!isCurrentDetailBack(target)) return
        detailBackTarget = null
        cancelOpening()
        if (target.detail.trimming && target.detail.view.isAttachedToWindow) {
            timeDrafts.clear()
            target.detail.leaveTrim()
            changed()
        } else collapse()
    }

    private fun dismissFailure() {
        failureSheet = null
        changed()
        shareDelivery?.foregroundChanged()
        retryPlayback()
    }

    override fun back(): Boolean {
        cancelOpening()
        if (failureSheet != null) { dismissFailure(); return true }
        if (menuKey != null) { menuKey = null; changed(); return true }
        if (busy) return true
        if (range != null && mode.isEmpty() && selected?.recording?.let(::held) == true) return true
        if (mode.isNotEmpty()) { collapse(); retryPlayback(); return true }
        range?.let { if (it.trimming && it.view.isAttachedToWindow) { timeDrafts.clear(); it.leaveTrim(); return true } }
        if (marked.isNotEmpty()) { clearSelection(); changed(); deliverRequest(); return true }
        if (selected != null) { collapse(); return true }
        return false
    }

    override fun saveState(): Bundle {
        val pendingAtEntry = pendingRename
        return Bundle().apply {
            // A viewport capture can reenter the screen. Choose the editor payload after
            // that callback, but don't export an exact rename that was pending on entry.
            viewport.save(this)
            appendEditorSnapshot(this, pendingAtEntry, pendingRename)
        }
    }

    private fun saveStopSnapshot() = Bundle().apply {
        // This bundle stays with this owner so a known rejection can still retry the draft.
        appendEditorSnapshot(this)
        viewport.save(this)
    }

    private fun appendEditorSnapshot(
        into: Bundle,
        pendingAtEntry: RenameAttempt? = null,
        pendingAtCapture: RenameAttempt? = null,
    ) {
        val row = selected?.recording
        val omitEditor = (pendingAtEntry != null && matchesRenameEditor(pendingAtEntry)) ||
            (pendingAtCapture != null && matchesRenameEditor(pendingAtCapture))
        if (row == null || omitEditor) {
            val saved = restore ?: return
            val measuredViewport = into.getBundle("library_position")
            into.putAll(saved)
            if (saved === pendingAtEntry?.stoppedDraft || saved === pendingAtCapture?.stoppedDraft)
                discardSavedRenameEditor(into)
            if (measuredViewport != null) into.putBundle("library_position", measuredViewport)
            return
        }
        into.apply {
            putString("editor_owner", editorOwner)
            putString("id", row.id)
            putString("identity", row.fileIdentity)
            putInt("type", row.storageType.storageCode.toInt())
            putLong("size", row.sizeBytes)
            putLong("duration", row.durationMillis)
            putString("mode", if (range?.trimming == true) "trim" else mode)
            putString("draft", draft)
            putBundle("times", Bundle().apply { for ((key, value) in timeDrafts) putString(key, value) })
            putInt("start", range?.selectedStart ?: 0)
            putInt("end", range?.selectedEnd ?: 0)
        }
    }

    override fun restoreState(state: Bundle) {
        revokeRenameLiveMount()
        renameFocus = null
        catalogVerified = false
        viewport.restore(state)
        restore = Bundle(state)
        if (active) refresh()
    }

    private fun matchesSaved(row: RecordingEntity, saved: Bundle) = row.id == saved.getString("id") &&
        row.fileIdentity.isNotBlank() && row.fileIdentity == saved.getString("identity") &&
        row.storageType.storageCode.toInt() == saved.getInt("type") &&
        row.sizeBytes == saved.getLong("size") && row.durationMillis == saved.getLong("duration")

    override fun close() {
        if (closed) return
        closed = true
        var failure = closePreservingPrimaryFailure(null, ::stop)
        failure = closePreservingPrimaryFailure(failure, ::retireDeletionOwner)
        failure = closePreservingPrimaryFailure(failure, ::collapse)
        // A destroyed physical host may restore the same pending notification.
        if (!host.isCurrentRoute && !activity.isChangingConfigurations && playbackRoute.request != null) {
            failure = closePreservingPrimaryFailure(failure, ::finishRequest)
        } else {
            failure = closePreservingPrimaryFailure(failure) { RecordingDeletionConsent.retirePlayback(playbackRoute) }
            consumed = null
        }
        failure = closePreservingPrimaryFailure(failure, catalogWindow::close)
        failure = closePreservingPrimaryFailure(failure) { scope.cancel() }
        failure?.let { throw it }
    }

}
