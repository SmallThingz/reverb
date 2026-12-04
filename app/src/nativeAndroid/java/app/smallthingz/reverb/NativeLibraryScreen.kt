package app.smallthingz.reverb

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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** The range instance distinguishes separate expansions of the same catalog row. */
internal class NativeLibraryDetailBackTarget(val rowKey: String, internal val detail: NativeLibraryDetail) {
    val view: View get() = detail.view
}

internal class NativeLibraryRenameFocus(val fieldId: String, val consume: () -> Boolean)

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
) : NativeScreen {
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
    private var pendingPercent = emptyMap<String, Int>()
    private val catalogWindow = NativeLibraryWindowState()
    private val requestWindow: (Long, Int, Int) -> Unit = { revision, first, end ->
        if (active && !closed && host.isCurrentRoute && catalogWindow.request(revision, first, end)) {
            changed()
        }
    }
    private var catalogVerified = false
    private val viewport = NativeLibraryViewport(host)
    private var menuKey: String? = null
    private val marked = linkedSetOf<String>()
    private var selected: Row? = null
    private var editorOwner: String? = null
    private var renameFocus: NativeLibraryRenameFocus? = null
    private var range: NativeLibraryDetail? = null
    private var detailBackTarget: NativeLibraryDetailBackTarget? = null
    private var mode = ""
    private var renameValidation: String? = null
    private var draft = ""
    private val timeDrafts = mutableMapOf<String, String>()
    private var location = ""
    private var notice = ""
    private var failureSheet: Pair<Long, String>? = null
    private var active = false
    private var closed = false
    private var busy = false
    private var clockObserver: java.io.Closeable? = null
    private var catalogFailure: String? = null
    private var loaded = false
    private var loading = false
    private var scan: Job? = null
    private var watch: Job? = null
    private var infoJob: Job? = null
    private var shareJob: Job? = null
    private var shareDelivery: RecordingOpenResultDelivery<Intent>? = null
    private val deletion = LibraryDeletionState()
    private var undo = emptyList<Row>()
    // A malformed/failed physical receipt cannot settle any prefix. Only a scan begun after it
    // finished can replace this catalog. Keep the exact targets protected in the meantime.
    private var unknownDeletion: List<Row>? = null
    private var undoRevision: Long? = null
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
    private var waveformAwaitingVerification: String? = null
    private var hydrateOnOpen = false
    private val cancelOpening: () -> Unit = { openingPlayback = null; openingReveal = null }
    private var consumed: (() -> Unit)? = null
    private var verifiedPlayback: Pair<String, Long>? = null
    private var scanningPlayback: Pair<String, Long>? = null
    private var focusObserver: android.view.ViewTreeObserver? = null
    private val windowFocus = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused) { shareDelivery?.foregroundChanged(); retryPlayback() } else detailBackTarget = null
    }
    private var actions = emptyMap<String, (String) -> Unit>()
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_PAUSE -> {
                detailBackTarget = null
                renameFocus = null
                playbackRoute.invalidateProof()
                retireShare()
            }
            Lifecycle.Event.ON_RESUME -> { resumePromptIfReady(); shareDelivery?.foregroundChanged(); retryPlayback() }
            else -> Unit
        }
    }

    private fun string(id: Int) = activity.getString(id)
    private fun changed() { if (active && !closed) host.invalidate() }
    private fun message(text: String) { notice = text; changed() }
    private fun error(id: Int, cause: Throwable) {
        val description = actionableErrorMessage(app, string(id), cause)
        if (closed) AppFeedbackCenter.post(description, FeedbackTone.ERROR)
        else {
            detailBackTarget = null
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

    private fun refresh(userInitiated: Boolean = false) {
        if (!active || closed) return
        if (retryDurableSavesForLibraryRefresh(DurableSaveJobs.readiness.value, DurableSaveJobs.state.value, userInitiated)) {
            DurableSaveJobs.retryRecovery()
        }
        scan?.cancel()
        catalogVerified = false
        val request = playbackRoute.request?.takeUnless { pending ->
            RecordingDeletionConsent.holdsPlayback(pending) || playbackHolds.any(pending::matches)
        }
        val proof = playbackRoute.proofGeneration
        val reconcile = unknownDeletion
        scanningPlayback = request?.let { it.token to proof }
        loading = true
        changed()
        scan = scope.launch {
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
    }

    private fun install(records: List<RecordingEntity>, authoritative: Boolean) {
        val previous = rows.associateBy { it.recording.id }
        rows = records.map { recording ->
            val old = previous[recording.id]?.takeIf { same(it.recording, recording) }
            Row(old?.key ?: "$instance.${++serial}", recording, authoritative)
        }
        byId = rows.associateBy { it.recording.id }
        rebuildSections()
        if (authoritative) {
            catalogVerified = true
            DurableSaveJobs.acknowledgePublished(records.associate { it.id to it.fileIdentity })
        }
        selected?.let { old ->
            val current = rows.firstOrNull { it.key == old.key }
            if (current == null) collapse() else selected = current
        }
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
            selected?.takeIf { waveformAwaitingVerification == it.key }?.let {
                waveformAwaitingVerification = null
                if (!held(it.recording)) range?.loadWaveform(it.recording)
            }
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
            loadWaveform = authoritative)
        openingReveal = opening
        changed()
    }

    private fun sectionId(section: LibraryListItem): String = when (section) {
        is LibraryListItem.Recording -> byId.getValue(section.recording.id).key + ".open"
        else -> libraryListItemKey(section)
    }

    private fun updatePendingPercent(jobs: List<PendingSave>): Boolean {
        val next = buildMap<String, Int> {
            for (job in jobs) {
                if (job.phase == SavePhase.FAILED) continue
                val sample = job.progress?.takeIf { it.isFinite() && it >= 0f }
                val prior = pendingPercent[job.id]
                if (sample != null) put(job.id, maxOf(prior ?: 0, (sample.coerceAtMost(.99f) * 100).toInt()))
                else if (prior != null) put(job.id, prior)
            }
        }
        if (next == pendingPercent) return false
        pendingPercent = next
        return true
    }

    private fun rebuildSections(jobs: List<PendingSave> = DurableSaveJobs.state.value) {
        sectionJobs = jobs
        updatePendingPercent(jobs)
        val outputs = pendingSaveOutputIdentities(jobs)
        val visible = rows.filter { row -> unknownDeletion != null || undo.none { it.key == row.key } }.map(Row::recording)
        val recordings = visible.filterNot { recordingOwnedByPendingSave(it, outputs) }
        sections = buildPendingSaveSection(jobs, visible.associate { it.id to it.fileIdentity }, DurableSaveJobs.readiness.value, catalogFailure) +
            buildLibraryListItems(activity, recordings)
        if (marked.isNotEmpty() || menuKey != null) {
            val selectableKeys = recordings.mapTo(hashSetOf()) { byId.getValue(it.id).key }
            marked.retainAll(selectableKeys)
            if (menuKey !in selectableKeys) menuKey = null
        }
        catalogWindow.replace(sections.map { entry ->
            val kind = when (entry) {
                is LibraryListItem.Header -> "heading"
                is LibraryListItem.Recording -> "library-recording"
                is LibraryListItem.RetryFailedSaves -> "button"
                else -> "text"
            }
            NativeLibrarySlot(sectionId(entry), kind)
        })
        selected?.let { if (catalogWindow.indexOf(it.key + ".open") == null) collapse() }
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
        if (!callerCanNavigate() || busy || mode == "rename" || playbackHolds.any(request::matches)) return
        val wanted = request.token to playbackRoute.proofGeneration
        if (verifiedPlayback == wanted) deliverRequest()
        else if (!loading || scanningPlayback != wanted) refresh()
    }

    private fun deliverRequest() {
        val pending = playbackRoute.request ?: return
        if (busy || mode == "rename" || playbackHolds.any(pending::matches)) return
        val request = RecordingDeletionConsent.takePlaybackIfReady(playbackRoute, callerCanNavigate()) ?: return
        val target = rows.firstOrNull { row ->
            request.matches(row.recording) && !held(row.recording) && undo.none { it.key == row.key }
        }
        if (target == null) AppFeedbackCenter.post(string(R.string.recording_unavailable), FeedbackTone.ERROR) else {
            marked.clear()
            menuKey = null
            if (selected?.key != target.key || range == null || mode.isNotEmpty() || range?.trimming == true) expand(target)
            viewport.reveal(target.key + ".open", catalogWindow.ids)
            playSaved(app, target.recording)
        }
        finishRequest()
    }

    private fun expand(row: Row, restoredEditorOwner: String? = null, initialMode: String = "", loadWaveform: Boolean = true) {
        collapse()
        menuKey = null
        selected = row
        editorOwner = restoredEditorOwner ?: UUID.randomUUID().toString()
        mode = initialMode
        if (initialMode.isEmpty()) range = openDetail(activity, row.recording, row.key + ".range", scope, ::changed) {
            error(R.string.audio_preview_failed, it)
        }.also {
            it.playback(playbackState.value)
            if (loadWaveform) it.loadWaveform(row.recording) else waveformAwaitingVerification = row.key
        }
        RecordingPlayback.observePosition(this, active)
        changed()
    }

    private fun closeRange() {
        detailBackTarget = null
        val old = range
        range = null
        old?.close()
    }

    private fun collapse() {
        renameFocus = null
        renameValidation = null
        waveformAwaitingVerification = null
        infoJob?.cancel()
        retireShare()
        selected = null
        editorOwner = null
        mode = ""
        draft = ""
        timeDrafts.clear()
        closeRange()
        RecordingPlayback.observePosition(this, false)
        changed()
    }

    override fun start() {
        if (active || closed) return
        active = true
        hydrateOnOpen = true
        openingPlayback = playbackState.value.takeIf { it.playing && playbackRoute.request == null }
        focusObserver = activity.window.decorView.viewTreeObserver.also { it.addOnWindowFocusChangeListener(windowFocus) }
        activity.lifecycle.addObserver(lifecycleObserver)
        clockObserver = observeNativeLibraryClock(activity) {
            if (active && !closed) { rebuildSections(); changed() }
        }
        watch = scope.launch {
            launch {
                var previous = Pair(false, false)
                var playingRow: RecordingEntity? = null
                playbackState.collect { state ->
                    openingPlayback?.let { if (!stillPlaying(it, state)) cancelOpening() }
                    range?.playback(state)
                    val now = (state.playing || state.wantsPlayback) to (selected?.let { state.matches(it.recording) } == true)
                    val playing = state.recording?.takeIf { state.playing && it.fileIdentity.isNotBlank() }
                    val sourceChanged = if (playing == null || playingRow == null) playing !== playingRow
                        else !state.matches(checkNotNull(playingRow))
                    playingRow = playing
                    if (previous != now || sourceChanged) { previous = now; changed() }
                }
            }
            launch { RecordingDeletionConsent.completions.drop(1).collect { refresh() } }
            launch {
                DurableSaveJobs.state.collect { jobs ->
                    // A percentage changes the pending row caption, not the catalog's slots.
                    val sameRows = jobs.size == sectionJobs.size && jobs.indices.all { i ->
                        val job = jobs[i]
                        sectionJobs[i] === job || sectionJobs[i].copy(progress = job.progress) == job
                    }
                    if (!sameRows) { rebuildSections(jobs); changed() }
                    else if (updatePendingPercent(jobs)) changed()
                }
            }
            launch { DurableSaveJobs.readiness.drop(1).collect { rebuildSections(); changed() } }
            launch { recordingMutations.activeIds.drop(1).collect { ids ->
                if (selected?.recording?.id in ids) {
                    detailBackTarget = null
                    renameFocus = null
                }
                changed()
            } }
            launch {
                DurableSaveJobs.state.map { jobs -> jobs.map { Triple(it.id, it.publishedRecordingId, it.terminallyRetired) } }
                    .distinctUntilChanged().drop(1).collect { refresh() }
            }
        }
        RecordingPlayback.observePosition(this, selected != null)
        resumePromptIfReady()
        refresh()
    }

    override fun stop() {
        if (!active) return
        cancelOpening()
        viewport.stop()
        active = false
        pendingPercent = emptyMap()
        focusObserver?.let { observer ->
            (if (observer.isAlive) observer else activity.window.decorView.viewTreeObserver)
                .removeOnWindowFocusChangeListener(windowFocus)
        }
        focusObserver = null
        if (selected != null) {
            val saved = saveState()
            collapse()
            restore = saved
            catalogVerified = false
        }
        clockObserver?.close()
        clockObserver = null
        activity.lifecycle.removeObserver(lifecycleObserver)
        actions = emptyMap()
        menuKey = null
        marked.clear()
        scan?.cancel()
        loading = false
        watch?.cancel()
        retireShare()
        RecordingPlayback.observePosition(this, false)
        playbackRoute.invalidateProof()
        if (!host.isCurrentRoute && playbackRoute.request != null) finishRequest()
        if (promptReceipt == null || !host.isCurrentRoute || activity.isFinishing) retireDeletionOwner()
    }

    private fun info(row: Row) {
        mode = "info"
        location = string(R.string.recording_details_loading)
        infoJob?.cancel()
        infoJob = scope.launch {
            val value = try {
                withContext(rowIo) { describeLocation(app, row.recording) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                android.util.Log.w("RecordingInfo", "Could not describe recording location", failure)
                row.recording.id
            }
            ensureActive()
            if (selected?.key == row.key && mode == "info") { location = value; changed() }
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
        renameFocus = null
        busy = true
        changed()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try { operation() }
                catch (failure: Exception) { error(failureText, failure) }
                finally { busy = false; if (!closed) { refresh(); changed() } }
            }
        }
    }

    private fun beginRename(row: Row, fromMenu: Boolean = false) {
        if (busy || held(row.recording) || byId[row.recording.id]?.key != row.key) return
        retireShare(reportFailure = false)
        if (selected?.key == row.key) {
            closeRange()
            mode = "rename"
        } else expand(row, initialMode = "rename")
        draft = row.recording.displayName.substringBeforeLast('.', row.recording.displayName)
        if (fromMenu) {
            val session = checkNotNull(editorOwner)
            lateinit var request: NativeLibraryRenameFocus
            request = NativeLibraryRenameFocus(row.key + ".name-edit") {
                val admitted = renameFocus === request && selected?.key == row.key && editorOwner == session &&
                    mode == "rename" && !busy && menuKey == null && restore == null && catalogVerified &&
                    byId[row.recording.id]?.key == row.key && !held(row.recording) && callerCanNavigate() &&
                    !activity.isFinishing && !activity.isDestroyed
                if (admitted) renameFocus = null
                admitted
            }
            renameFocus = request
        }
        changed()
    }

    private fun rename(row: Row) {
        val name = draft.trim()
        renameValidation = when {
            name.isBlank() -> string(R.string.rename_recording_invalid)
            hasIllegalRecordingNameCharacters(name) -> string(R.string.rename_recording_illegal_chars)
            else -> null
        }
        if (renameValidation != null) { changed(); return }
        val acceptedEditor = editorOwner
        commit(row, R.string.rename_recording_failed) {
            val renamed = renameRecording(app, row.recording, name)
            if (renamed == null) {
                if (selected?.key == row.key && editorOwner == acceptedEditor && mode == "rename") {
                    renameValidation = string(R.string.rename_recording_rejected)
                    changed()
                } else message(string(R.string.rename_recording_rejected))
            } else {
                playbackRoute.invalidateProof()
                RecordingPlayback.renamed(row.recording, renamed)
                if (selected?.key == row.key && editorOwner == acceptedEditor) collapse()
                val original = byId[row.recording.id]
                if (original?.key == row.key && (renamed.id == row.recording.id || renamed.id !in byId)) {
                    val key = if (same(original.recording, renamed)) original.key else "$instance.${++serial}"
                    val replacement = Row(key, renamed, original.verified)
                    rows = rows.map { if (it === original) replacement else it }
                    byId = rows.associateBy { it.recording.id }
                    if (selected?.key == replacement.key) selected = replacement
                    rebuildSections()
                }
                message(renamed.displayName)
            }
        }
    }

    private fun applyTimes(editor: NativeLibraryDetail): Boolean {
        if (timeDrafts.isEmpty()) return true
        if (editor.trimming) {
            val start = timeDrafts["start"]?.let(::parseNativeLibraryTimeInput) ?: editor.start.takeIf { "start" !in timeDrafts }
            val end = timeDrafts["end"]?.let(::parseNativeLibraryTimeInput) ?: editor.end.takeIf { "end" !in timeDrafts }
            if (start != null && end != null && start >= 0 && end <= editor.duration && end > start) {
                timeDrafts.clear()
                editor.interval(start, end)
                return true
            }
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
        if (!editor.prepared || !editor.trimming) return
        val from = editor.start
        val until = editor.end
        editor.stopPreview()
        commit(row, R.string.trim_failed) {
            val copy = saveTrimmedRecordingCopy(app, row.recording, from, until)
            if (!closed && range === editor) editor.leaveTrim()
            message(copy.displayName)
        }
    }

    private fun canDelete() = deletion.acceptsDeletions && unknownDeletion == null && !classifyingDeletion && promptReceipt == null

    private fun delete(targets: List<Row>) {
        if (busy || !foreground() || !canDelete() || targets.isEmpty() ||
            targets.any { byId[it.recording.id]?.key != it.key || held(it.recording) || it in undo }) return
        val recordings = targets.map(Row::recording)
        commit(targets.first(), R.string.recording_delete_failed) {
            val originalDeadline = deadlineUptime
            var restartAt: Long? = null
            classifyingDeletion = true
            retiredDuringCheck = false
            deadline?.cancel()
            deadline = null
            playbackHolds = recordings
            playbackRoute.request?.takeIf { recordings.any(it::matches) }?.let { playbackRoute.invalidateProof() }
            try {
                recordings.forEach(stopPlayback)
                if (recordings.any { row -> restore?.let { matchesSaved(row, it) } == true }) restore = null
                if (targets.any { it.key == selected?.key }) collapse()
                marked.clear()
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
        deadline = scope.launch {
            runLibraryUndoDeadline(deletion, revision, NativeActivityAccessibilityManager(activity), waitForDuration = { timeout ->
                val now = android.os.SystemClock.uptimeMillis()
                val wait = originalDeadline?.let { (it - now).coerceIn(0, timeout) } ?: timeout
                deadlineUptime = now + wait.coerceAtMost(Long.MAX_VALUE - now)
                kotlinx.coroutines.delay(wait)
            }) {
                undoRevision = null
                submitAndSettle(undo)
            }
            if (active) refresh()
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

    private suspend fun submitAndSettle(targets: List<Row>): Boolean = withContext(NonCancellable) {
        val result = try { submitDeletion(app, targets.map(Row::recording)).await() }
        catch (_: Exception) { null } // The process owner reports physical failures.
        val complete = result != null && result.outcomes.size == targets.size
        if (complete) {
            settleDeletions(targets, checkNotNull(result))
            undo = emptyList()
        } else unknownDeletion = targets
        rebuildSections()
        changed()
        complete
    }

    private fun settleDeletions(targets: List<Row>, result: RecordingDeletionBatchResult) {
        val deleted = targets.filterIndexed { index, _ -> result.outcomes.getOrNull(index) == true }.mapTo(hashSetOf(), Row::key)
        rows = rows.filterNot { it.key in deleted }
        byId = rows.associateBy { it.recording.id }
    }

    override fun page(): NativePage {
        val items = mutableListOf<NativeItem>()
        if (previewsRouteBack) {
            items += NativeItem("nav:back", string(R.string.back))
            items += NativeItem("nav:about", string(R.string.app_name))
            items += NativeItem("nav:settings", string(R.string.open_settings))
        }
        var sheet: NativeConfirmationSheet? = null
        var anchoredMenu: NativeAnchoredMenuModel? = null
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val bindings = NativeLibraryEditors.forPage(selected?.editorRevision, editorOwner, catalogVerified && restore == null,
            range?.let { it.loadingWaveform || (it.trimming && !it.prepared) } == true)
        fun add(id: String, label: String, value: String = "", kind: String = "button", enabled: Boolean = true,
                editorField: String? = null, run: ((String) -> Unit)? = null) {
            val restoreKey = editorField?.let(bindings::key)
            items += NativeItem(id, label, value, kind, enabled, editorRestoreKey = restoreKey,
                validationError = renameValidation.takeIf { editorField == "rename" })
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
                    text(id, job.displayName, value)
                }
                is LibraryListItem.Recording -> {
                    val item = byId.getValue(entry.recording.id)
                    val record = item.recording
                    fun current(requireMounted: Boolean = true): Row? {
                        val current = byId[record.id] ?: return null
                        if (current.key != item.key || selected?.key == item.key || busy || mode.isNotEmpty() ||
                            range?.trimming == true || held(current.recording)) return null
                        val index = catalogWindow.indexOf(id) ?: return null
                        return current.takeIf { !requireMounted || index in catalogWindow.first until catalogWindow.endExclusive || menuKey == item.key }
                    }
                    fun toggle() {
                        retireShare()
                        restore = null
                        menuKey = null
                        if (selected != null) collapse()
                        if (!marked.remove(item.key)) marked.add(item.key)
                        changed()
                    }
                    val metadata = nativeLibraryRowMetadata(activity, record)
                    val caption = if (playbackState.value.let { it.playing && it.matches(record) })
                        string(R.string.recording_playback_playing) + " · " + metadata else metadata
                    add(id, record.displayName, caption,
                        kind = if (item.key in marked) "library-recording-selected" else "library-recording",
                        enabled = !busy && mode.isEmpty() && range?.trimming != true && !held(record)) { gesture ->
                        val live = current() ?: return@add
                        when (nativeLibraryRowGesture(gesture, marked.isNotEmpty())) {
                            LibraryRowGesture.Toggle -> toggle()
                            LibraryRowGesture.Menu -> { detailBackTarget = null; menuKey = live.key; changed() }
                            LibraryRowGesture.Open -> {
                                expand(live)
                                if (!playbackState.value.let { it.matches(record) && (it.playing || it.wantsPlayback) }) {
                                    RecordingPlayback.play(app, live.recording)
                                }
                            }
                            null -> Unit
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
                        option("rename", R.string.rename_recording) { beginRename(it, fromMenu = true) }
                        option("info", R.string.recording_info) { expand(it, initialMode = "info"); info(it) }
                        option("share", R.string.share_recording) {
                            // Menu admission requires a mounted row. The accepted revision can finish off-screen.
                            share(listOf(it)) { current(requireMounted = false) != null }
                        }
                        option("trim", R.string.trim_recording, recordingHasStableTrimIdentity(record) &&
                            canEnterInlineTrim(record.durationMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())) {
                            expand(it); range?.trim()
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
        if (row == null) {
            if (marked.isNotEmpty()) {
                val targets = marked.mapNotNull { catalogWindow.indexOf(it + ".open") }.sorted().map { index ->
                    val entry = sections[index] as LibraryListItem.Recording
                    byId.getValue(entry.recording.id)
                }
                val keys = targets.map(Row::key).toSet()
                fun current() = keys == marked && targets.all { byId[it.recording.id]?.key == it.key && !held(it.recording) }
                val count = activity.resources.getQuantityString(R.plurals.recordings_selected, marked.size, marked.size)
                add("library.selection.clear", string(R.string.clear_selection), enabled = !busy) {
                    if (!busy && mode.isEmpty() && keys == marked) { marked.clear(); changed(); deliverRequest() }
                }
                text("library.selection.count", count)
                add("library.selection.share", string(R.string.share_recording), enabled = !busy && current()) {
                    if (!busy && mode.isEmpty() && current()) share(targets, ::current)
                }
                add("library.selection.delete", string(R.string.delete_recording), enabled = !busy && current() && canDelete()) {
                    if (mode.isEmpty() && current()) delete(targets)
                }
            }
            add("library.refresh", string(R.string.native_library_refresh), enabled = !loading) { notice = ""; refresh(userInitiated = true) }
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
            val available = !busy && !held(recording)
            fun button(key: String, res: Int, enabled: Boolean = available, block: () -> Unit) =
                add(row.key + "." + key, string(res), enabled = enabled) { if (selected?.key == row.key) block() }
            add(row.key + ".name", recording.displayName, kind = "heading")
            if (mode.isNotEmpty()) editor?.view?.visibility = View.GONE
            when (mode) {
                "rename" -> {
                    add(row.key + ".name-edit", string(R.string.native_library_name), draft, "edit", available, editorField = "rename") {
                        val next = it.take(255)
                        if (draft != next) {
                            draft = next
                            renameValidation = null
                            changed()
                        }
                    }
                    renameValidation?.let { text(row.key + ".name-error", it) }
                    button("save", R.string.done) { rename(row) }
                    button("cancel", R.string.common_cancel) { collapse(); retryPlayback() }
                }

                "info" -> {
                    text(row.key + ".date", string(R.string.recording_details_started), formatRecordingStartTimestamp(app, recording.startedAtMillis))
                    text(row.key + ".length", string(R.string.recording_details_duration), elapsed(recording.durationMillis))
                    text(row.key + ".size", string(R.string.recording_details_size), Formatter.formatFileSize(app, recording.sizeBytes))
                    text(row.key + ".codec", string(R.string.recording_details_codec), recording.codecSummary)
                    text(row.key + ".mime", string(R.string.recording_details_mime), recording.mimeType)
                    text(row.key + ".location", string(R.string.recording_details_location), location)
                    button("cancel", R.string.close, true) { collapse(); retryPlayback() }
                }
                else -> {
                    if (editor == null) return
                    add(editor.id, string(R.string.range_export_duration), kind = "library-range", enabled = available)
                    editor.view.isEnabled = available
                    editor.view.visibility = View.VISIBLE
                    val state = playbackState.value
                    val playing = if (editor.trimming) editor.previewPlaying else state.matches(recording) && (state.playing || state.wantsPlayback)
                    button("play", if (playing) R.string.player_pause else R.string.player_play, available && (!editor.trimming || editor.prepared)) {
                        if (editor.trimming) {
                            if (editor.previewPlaying || applyTimes(editor)) editor.togglePreview()
                        } else if (playbackState.value.let { it.matches(recording) && (it.playing || it.wantsPlayback) }) RecordingPlayback.pause(recording)
                        else {
                            RecordingPlayback.play(app, recording, editor.cursor.takeIf { editor.touchedPosition })
                        }
                    }
                    fun edit(key: String, res: Int, current: Int) {
                        add(row.key + "." + key, string(res), timeDrafts[key] ?: nativeLibraryTimeInput(current), "edit",
                            available && (!editor.trimming || editor.prepared), editorField = key) { value ->
                            timeDrafts[key] = value.take(16)
                        }
                    }
                    if (editor.trimming) {
                        edit("start", R.string.trim_start_accessibility, editor.start)
                        edit("end", R.string.trim_end_accessibility, editor.end)
                        button("apply", R.string.done, available && editor.prepared) { applyTimes(editor) }
                        button("save", R.string.trim_save_copy, available && editor.prepared) {
                            if (applyTimes(editor)) saveTrim(row, editor)
                        }
                        button("cancel", R.string.common_cancel, !busy) { timeDrafts.clear(); editor.leaveTrim() }
                    } else {
                        button("trim", R.string.trim_recording, available && canEnterInlineTrim(editor.duration) &&
                            recordingHasStableTrimIdentity(recording)) {
                            timeDrafts.clear(); editor.trim()
                        }
                        edit("seek", R.string.native_library_seek_time, editor.cursor)
                        button("apply", R.string.done) { applyTimes(editor) }
                        button("rename", R.string.rename_recording) { beginRename(row) }
                        button("share", R.string.share_recording) { share(listOf(row)) { selected?.key == row.key } }
                        button("info", R.string.recording_info) { closeRange(); info(row) }
                        button("delete", R.string.delete_recording, available && canDelete()) { delete(listOf(row)) }
                        button("collapse", R.string.close, !busy) { collapse() }
                    }
                }
            }
        }
        val expandedIndex = row?.let { catalogWindow.indexOf(it.key + ".open") }
        val menuIndex = menuKey?.let { catalogWindow.indexOf(it + ".open") }
        val itemRows = mutableMapOf<String, Int>()
        for (index in catalogWindow.indices(expandedIndex, menuIndex)) {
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
            libraryRenameFocus = renameFocus,
            detailTarget = row?.takeUnless { waveformAwaitingVerification == it.key }?.let { LibraryDetailTarget(it.key, when (mode) {
                "rename" -> LibraryDetailMode.RENAME
                "info" -> LibraryDetailMode.INFO
                else -> LibraryDetailMode.PLAYBACK
            }) }, libraryWindow = NativeLibraryWindow(catalogWindow.revision, catalogWindow.slots, catalogWindow.first,
                catalogWindow.endExclusive, itemRows, requestWindow, cancelOpening))
    }

    override fun action(id: String, value: String) {
        if (foreground()) actions[id]?.let { handle -> cancelOpening(); handle(value) }
    }

    override val previewsRouteBack: Boolean
        get() = failureSheet == null && !busy && menuKey == null && mode.isEmpty() &&
            range?.trimming != true && marked.isEmpty() && selected == null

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

    fun commitDetailBack(target: NativeLibraryDetailBackTarget) {
        if (detailBackTarget !== target || currentDetailBack() !== target) return
        detailBackTarget = null
        cancelOpening()
        if (target.detail.trimming) {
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
        if (busy) return true
        if (menuKey != null) { menuKey = null; changed(); return true }
        if (mode.isNotEmpty()) { collapse(); retryPlayback(); return true }
        if (range?.trimming == true) { timeDrafts.clear(); range?.leaveTrim(); return true }
        if (marked.isNotEmpty()) { marked.clear(); changed(); deliverRequest(); return true }
        if (selected != null) { collapse(); return true }
        return false
    }

    override fun saveState() = Bundle().apply {
        val row = selected?.recording
        if (row == null) restore?.let(::putAll) else {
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
        viewport.save(this)
    }

    override fun restoreState(state: Bundle) {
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
        stop()
        closed = true
        retireDeletionOwner()
        collapse()
        RecordingDeletionConsent.retirePlayback(playbackRoute)
        consumed = null
        scope.cancel()
    }

}
