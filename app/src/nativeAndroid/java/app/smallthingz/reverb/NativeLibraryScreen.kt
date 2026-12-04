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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

internal class NativeLibraryScreen(
    private val host: NativeScreenHost,
    private val knownRecordings: suspend (Context) -> List<RecordingEntity> = RecordingRepository::listKnownMetadata,
    private val refreshRecordings: suspend (Context) -> List<RecordingEntity> = RecordingRepository::refresh,
    private val planDeletion: suspend (Context, List<RecordingEntity>) -> RecordingDeletionPlan = RecordingDeletionConsent::planDeletion,
    private val submitDeletion: (Context, List<RecordingEntity>) -> Deferred<RecordingDeletionBatchResult> = RecordingRepository::deleteInBackground,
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
    private val position = NativeLibraryPagePosition()
    private var catalogVerified = false
    private val viewport = NativeLibraryViewport(host)
    private var menuKey: String? = null
    private val marked = linkedSetOf<String>()
    private var selected: Row? = null
    private var editorOwner: String? = null
    private var range: NativeLibraryRange? = null
    private var mode = ""
    private var draft = ""
    private val timeDrafts = mutableMapOf<String, String>()
    private var location = ""
    private var notice = ""
    private var failureSheet: Pair<Long, String>? = null
    private var confirmationRevision = 0L
    private var active = false
    private var closed = false
    private var busy = false
    private var clockObserver: java.io.Closeable? = null
    private var catalogFailure: String? = null
    private var loaded = false
    private var loading = false
    private var pageIndex: Int
        get() = position.current
        set(value) { position.current = value }
    private var scan: Job? = null
    private var watch: Job? = null
    private var infoJob: Job? = null
    private var shareJob: Job? = null
    private val deletion = LibraryDeletionState()
    private var undo = emptyList<Row>()
    private var undoRevision: Long? = null
    private var physicalCommit: CompletableDeferred<Unit>? = null
    private var stopGeneration = 0L
    private var deadline: Job? = null
    private var restore: Bundle? = null
    private val playbackRoute = RecordingPlaybackRoute()
    private var consumed: (() -> Unit)? = null
    private var actions = emptyMap<String, (String) -> Unit>()
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) deliverRequest()
    }

    private fun string(id: Int) = activity.getString(id)
    private fun changed() { if (active && !closed) host.invalidate() }
    private fun message(text: String) { notice = text; changed() }
    private fun error(id: Int, cause: Throwable) {
        val description = actionableErrorMessage(app, string(id), cause)
        if (closed) AppFeedbackCenter.post(description, FeedbackTone.ERROR)
        else { failureSheet = ++serial to description; changed() }
    }
    private fun confirm(next: String) { confirmationRevision++; mode = next; changed() }
    private fun foreground() = active && !closed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    private fun elapsed(ms: Long) = DateUtils.formatElapsedTime(ms.coerceAtLeast(0) / 1000)
    private fun unavailable() = message(string(R.string.recording_unavailable))
    private fun held(row: RecordingEntity) = recordingMutations.isActive(row.id) ||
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
        val request = playbackRoute.request
        val proof = playbackRoute.proofGeneration
        loading = true
        changed()
        scan = scope.launch {
            try {
                if (!loaded && rows.isEmpty()) {
                    try { install(knownRecordings(app), authoritative = false) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { /* A successful storage reconciliation can still recover the catalog. */ }
                }
                val refreshed = refreshRecordings(app)
                catalogFailure = null
                install(refreshed, authoritative = true)
                loaded = true
                loading = false
                playbackRoute.verified(request?.token, proof)
                deliverRequest()
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) {
                loading = false
                catalogFailure = actionableErrorMessage(app, string(R.string.recordings_refresh_failed), failure)
                rebuildSections()
                if (request != null && request.token == playbackRoute.request?.token) finishRequest()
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
            val migrated = viewport.authoritativePage(sections.size, PAGE_SIZE) { sections[it] is LibraryListItem.Header }
            position.catalog(lastPage(), authoritative, migrated)
            catalogVerified = true
            DurableSaveJobs.acknowledgePublished(records.associate { it.id to it.fileIdentity })
        }
        selected?.let { old ->
            val current = rows.firstOrNull { it.key == old.key }
            if (current == null) collapse() else selected = current
        }
        if (authoritative) {
            val saved = restore
            val target = rows.firstOrNull { saved != null && matchesSaved(it.recording, saved) }
            if (target != null && saved != null && !held(target.recording)) {
                expand(target, saved.getString("editor_owner"))
                saved.getBundle("times")?.let { times ->
                    for (key in listOf("seek", "start", "end")) times.getString(key)?.let { timeDrafts[key] = it.take(16) }
                }
                when (saved.getString("mode")) {
                    "rename" -> { mode = "rename"; draft = saved.getString("draft").orEmpty() }
                    "trim" -> range?.trim(saved.getInt("start"), saved.getInt("end"))
                    "info" -> info(target)
                }
            }
            restore = null
        }
        changed()
    }

    private fun lastPage() = (sections.size - 1).coerceAtLeast(0) / PAGE_SIZE

    private fun sectionId(section: LibraryListItem): String = when (section) {
        is LibraryListItem.Recording -> byId.getValue(section.recording.id).key + ".open"
        else -> libraryListItemKey(section)
    }

    private fun rebuildSections() {
        val jobs = DurableSaveJobs.state.value
        val outputs = pendingSaveOutputIdentities(jobs)
        val visible = rows.filter { row -> undo.none { it.key == row.key } }.map(Row::recording)
        val recordings = visible.filterNot { recordingOwnedByPendingSave(it, outputs) }
        sections = buildPendingSaveSection(jobs, visible.associate { it.id to it.fileIdentity }, DurableSaveJobs.readiness.value, catalogFailure) +
            buildLibraryListItems(activity, recordings)
        if (marked.isNotEmpty() || menuKey != null) {
            val selectableKeys = recordings.mapTo(hashSetOf()) { byId.getValue(it.id).key }
            if (marked.retainAll(selectableKeys) && mode == "delete-selection") mode = ""
            if (menuKey !in selectableKeys) menuKey = null
        }
        selected?.let { expanded ->
            val index = sections.indexOfFirst { it is LibraryListItem.Recording && byId[it.recording.id]?.key == expanded.key }
            if (index < 0) collapse() else pageIndex = index / PAGE_SIZE
        }
    }

    fun openSavedRecording(request: RecordingPlaybackRequest, consumed: () -> Unit) {
        if (closed) return
        val fresh = playbackRoute.submit(request)
        this.consumed = consumed
        RecordingDeletionConsent.watchPlayback(playbackRoute)
        if (fresh || !loading) refresh()
    }

    private fun finishRequest() {
        RecordingDeletionConsent.retirePlayback(playbackRoute)
        playbackRoute.clear()
        val done = consumed
        consumed = null
        done?.invoke()
    }

    private fun deliverRequest() {
        val pending = playbackRoute.request ?: return
        if (busy || mode == "rename" || undo.any { pending.matches(it.recording) } || marked.isNotEmpty()) return
        val request = RecordingDeletionConsent.takePlaybackIfReady(playbackRoute, foreground()) ?: return
        val target = rows.firstOrNull { request.matches(it.recording) && !held(it.recording) }
        if (target == null) unavailable() else {
            expand(target)
            if (!RecordingPlayback.play(app, target.recording)) message(string(R.string.recording_playback_failed))
        }
        finishRequest()
    }

    private fun expand(row: Row, restoredEditorOwner: String? = null) {
        collapse()
        menuKey = null
        selected = row
        editorOwner = restoredEditorOwner ?: UUID.randomUUID().toString()
        pageIndex = sections.indexOfFirst { it is LibraryListItem.Recording && it.recording.id == row.recording.id }.coerceAtLeast(0) / PAGE_SIZE
        range = NativeLibraryRange(activity, row.recording, row.key + ".range", scope, ::changed) {
            error(R.string.audio_preview_failed, it)
        }.also { it.playback(RecordingPlayback.state.value) }
        RecordingPlayback.observePosition(this, active)
        changed()
    }

    private fun collapse() {
        infoJob?.cancel()
        shareJob?.cancel()
        selected = null
        editorOwner = null
        mode = ""
        draft = ""
        timeDrafts.clear()
        range?.close()
        range = null
        RecordingPlayback.observePosition(this, false)
        changed()
    }

    override fun start() {
        if (active || closed) return
        active = true
        activity.lifecycle.addObserver(lifecycleObserver)
        clockObserver = observeNativeLibraryClock(activity) {
            if (active && !closed) { rebuildSections(); changed() }
        }
        watch = scope.launch {
            launch {
                var previous = Pair(false, false)
                RecordingPlayback.state.collect { state ->
                    range?.playback(state)
                    val now = (state.playing || state.wantsPlayback) to (selected?.let { state.matches(it.recording) } == true)
                    if (previous != now) { previous = now; changed() }
                }
            }
            launch { RecordingDeletionConsent.completions.drop(1).collect { refresh() } }
            launch {
                DurableSaveJobs.state.drop(1).collect { rebuildSections(); changed() }
            }
            launch { DurableSaveJobs.readiness.drop(1).collect { rebuildSections(); changed() } }
            launch { recordingMutations.activeIds.drop(1).collect { changed() } }
            launch {
                DurableSaveJobs.state.map { jobs -> jobs.map { Triple(it.id, it.publishedRecordingId, it.terminallyRetired) } }
                    .distinctUntilChanged().drop(1).collect { refresh() }
            }
        }
        RecordingPlayback.observePosition(this, selected != null)
        refresh()
    }

    override fun stop() {
        if (!active) return
        viewport.stop()
        active = false
        clockObserver?.close()
        clockObserver = null
        activity.lifecycle.removeObserver(lifecycleObserver)
        actions = emptyMap()
        menuKey = null
        marked.clear()
        if (mode == "delete-selection") mode = ""
        scan?.cancel()
        loading = false
        watch?.cancel()
        shareJob?.cancel()
        range?.stopPreview()
        range?.view?.visibility = View.GONE
        RecordingPlayback.observePosition(this, false)
        playbackRoute.invalidateProof()
        stopGeneration++
        handoffDeletions()
    }

    private fun info(row: Row) {
        mode = "info"
        location = string(R.string.recording_details_loading)
        infoJob?.cancel()
        infoJob = scope.launch {
            try {
                val value = withContext(Dispatchers.IO) { describeRecordingLocation(app, row.recording) }
                if (selected?.key == row.key && mode == "info") { location = value; changed() }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { if (selected?.key == row.key) error(R.string.recording_unavailable, failure) }
        }
        changed()
    }

    private fun share(targets: List<Row>, current: () -> Boolean) {
        shareJob?.cancel()
        shareJob = scope.launch {
            try {
                val intent = withContext(Dispatchers.IO) { buildShareRecordingsIntent(app, targets.map(Row::recording)) }
                if (!foreground() || !current() || targets.any { held(it.recording) }) return@launch
                activity.startActivity(Intent.createChooser(intent, string(if (targets.size == 1) R.string.share_recording_title else R.string.share_recordings_title)))
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error(R.string.share_recording_failed, failure) }
        }
    }

    private fun commit(row: Row, failureText: Int, operation: suspend () -> Unit) {
        if (busy || !foreground() || held(row.recording)) return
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

    private fun rename(row: Row) {
        val name = draft.trim()
        if (name.isBlank()) { message(string(R.string.rename_recording_invalid)); return }
        if (hasIllegalRecordingNameCharacters(name)) { message(string(R.string.rename_recording_illegal_chars)); return }
        commit(row, R.string.rename_recording_failed) {
            val renamed = RecordingRepository.rename(app, row.recording, name)
            if (renamed == null) message(string(R.string.rename_recording_rejected)) else {
                RecordingPlayback.renamed(row.recording, renamed)
                if (selected?.key == row.key) collapse()
                message(renamed.displayName)
            }
        }
    }

    private fun applyTimes(editor: NativeLibraryRange): Boolean {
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

    private fun saveTrim(row: Row, editor: NativeLibraryRange) {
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

    private fun delete(targets: List<Row>) {
        if (busy || !foreground() || !deletion.acceptsDeletions || targets.isEmpty() ||
            targets.any { held(it.recording) || it in undo }) return
        val acceptedGeneration = stopGeneration
        commit(targets.first(), R.string.recording_delete_failed) {
            mode = ""
            // Planning does not reserve, extend, or suspend the previous Undo deadline.
            val plan = planDeletion(app, targets.map(Row::recording))
            marked.clear()
            if (plan.prompt.isNotEmpty()) RecordingDeletionConsent.enqueueImmediate(plan.prompt)
            if (targets.any { it.key == selected?.key }) collapse()
            val additions = targets.filter { it.recording in plan.undo }
            if (additions.isNotEmpty()) {
                // Expiry or stop may already own the earlier batch. Its exact receipt releases
                // that phase; the new assets then start an independent revision.
                while (!deletion.acceptsDeletions) checkNotNull(physicalCommit).await()
                val revision = checkNotNull(deletion.extendUndoWindow())
                deadline?.cancel()
                additions.forEach { RecordingPlayback.stop(it.recording) }
                undo = (undo + additions).distinctBy(Row::key)
                undoRevision = revision
                rebuildSections()
                if (active && stopGeneration == acceptedGeneration) scheduleUndo(revision) else handoffDeletions()
            }
        }
    }

    private fun scheduleUndo(revision: Long) {
        deadline = scope.launch {
            var settlement: CompletableDeferred<Unit>? = null
            try {
                runLibraryUndoDeadline(deletion, revision, NativeActivityAccessibilityManager(activity)) {
                    val completed = CompletableDeferred<Unit>()
                    physicalCommit = completed
                    settlement = completed
                    undoRevision = null
                    submitAndSettle(undo)
                }
            } finally {
                settlement?.let { completed ->
                    physicalCommit = null
                    completed.complete(Unit)
                    if (active) refresh()
                }
            }
        }
    }

    private fun handoffDeletions() {
        val targets = undo
        val revision = deletion.handoffToBackground(targets.isNotEmpty()) ?: return
        deadline?.cancel()
        undoRevision = null
        val completed = CompletableDeferred<Unit>()
        physicalCommit = completed
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                submitAndSettle(targets)
            } finally {
                deletion.completeBackgroundCommit(revision) {}
                physicalCommit = null
                completed.complete(Unit)
                if (active) refresh()
            }
        }
    }

    private suspend fun submitAndSettle(targets: List<Row>) = withContext(NonCancellable) {
        try {
            settleDeletions(targets, submitDeletion(app, targets.map(Row::recording)).await())
        } catch (failure: Exception) {
            error(R.string.recording_delete_failed, failure)
        } finally {
            undo = emptyList()
            rebuildSections()
        }
    }

    private fun settleDeletions(targets: List<Row>, result: RecordingDeletionBatchResult) {
        val deleted = targets.filterIndexed { index, _ -> result.outcomes.getOrNull(index) == true }.mapTo(hashSetOf(), Row::key)
        rows = rows.filterNot { it.key in deleted }
        byId = rows.associateBy { it.recording.id }
    }

    override fun page(): NativePage {
        val items = mutableListOf<NativeItem>()
        var sheet: NativeConfirmationSheet? = null
        val handlers = mutableMapOf<String, (String) -> Unit>()
        val bindings = NativeLibraryEditors.forPage(selected?.editorRevision, editorOwner, catalogVerified && restore == null,
            range?.let { it.loadingWaveform || (it.trimming && !it.prepared) } == true)
        fun add(id: String, label: String, value: String = "", kind: String = "button", enabled: Boolean = true,
                editorField: String? = null, run: ((String) -> Unit)? = null) {
            val restoreKey = editorField?.let(bindings::key)
            items += NativeItem(id, label, value, kind, enabled, editorRestoreKey = restoreKey)
            if (run != null && enabled) handlers[id] = run
        }
        fun deleteSheet(subject: String, enabled: Boolean, accept: () -> Unit) {
            val prefix = "$instance.confirm.$confirmationRevision"
            val cancel = NativeItem("$prefix.cancel", string(R.string.common_cancel))
            val remove = NativeItem("$prefix.delete", string(R.string.delete_recording), enabled = enabled)
            handlers[cancel.id] = { mode = ""; changed() }
            if (enabled) handlers[remove.id] = { accept() }
            sheet = NativeConfirmationSheet(string(R.string.delete_recording),
                activity.getString(R.string.native_library_delete_question, subject), listOf(cancel, remove), cancel.id, destructiveId = remove.id)
        }
        fun text(id: String, label: String, value: String = "") = add(id, label, value, kind = "text")
        if (notice.isNotEmpty()) text("library.notice", notice)
        undoRevision?.let { revision ->
            val description = activity.getString(R.string.native_library_pending_delete, undo.joinToString { it.recording.displayName })
            add("library.$instance.$revision.undo", string(R.string.undo), description) {
                if (deletion.undo(revision)) {
                    deadline?.cancel()
                    undoRevision = null
                    undo = emptyList()
                    rebuildSections()
                    changed()
                    deliverRequest()
                }
            }
        }
        val renderedPage = pageIndex.coerceIn(0, lastPage())
        val offset = renderedPage * PAGE_SIZE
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
                    text(id, job.displayName, job.error ?: state)
                }
                is LibraryListItem.Recording -> {
                    val item = byId.getValue(entry.recording.id)
                    val record = item.recording
                    fun current(): Row? {
                        val current = byId[record.id] ?: return null
                        if (current.key != item.key || selected?.key == item.key || busy || mode.isNotEmpty() ||
                            range?.trimming == true || held(current.recording)) return null
                        val offsetNow = pageIndex.coerceIn(0, lastPage()) * PAGE_SIZE
                        return current.takeIf {
                            sections.subList(offsetNow, minOf(offsetNow + PAGE_SIZE, sections.size)).any {
                                it is LibraryListItem.Recording && it.recording.id == record.id
                            }
                        }
                    }
                    fun toggle() {
                        shareJob?.cancel()
                        restore = null
                        menuKey = null
                        if (selected != null) collapse()
                        if (playbackRoute.request != null) finishRequest()
                        if (!marked.remove(item.key)) marked.add(item.key)
                        changed()
                    }
                    add(id, record.displayName, nativeLibraryRowMetadata(activity, record),
                        kind = if (item.key in marked) "library-recording-selected" else "library-recording",
                        enabled = !busy && mode.isEmpty() && range?.trimming != true && !held(record)) { gesture ->
                        val live = current() ?: return@add
                        when (nativeLibraryRowGesture(gesture, marked.isNotEmpty())) {
                            LibraryRowGesture.Toggle -> toggle()
                            LibraryRowGesture.Menu -> { menuKey = live.key; changed() }
                            LibraryRowGesture.Open -> {
                                expand(live)
                                if (!RecordingPlayback.state.value.let { it.matches(record) && (it.playing || it.wantsPlayback) } &&
                                    !RecordingPlayback.play(app, live.recording)) message(string(R.string.recording_playback_failed))
                            }
                            null -> Unit
                        }
                    }
                    if (menuKey == item.key) {
                        fun option(key: String, res: Int, enabled: Boolean = true, run: (Row) -> Unit) {
                            add(id + "." + key, string(res), enabled = enabled && current() != null) {
                                val live = current() ?: return@add
                                if (menuKey != live.key) return@add
                                menuKey = null
                                run(live)
                                changed()
                            }
                        }
                        option("select", R.string.multi_select) { toggle() }
                        option("rename", R.string.rename_recording) { expand(it); draft = record.displayName.substringBeforeLast('.', record.displayName); mode = "rename" }
                        option("info", R.string.recording_info) { expand(it); info(it) }
                        option("share", R.string.share_recording) { share(listOf(it)) { current() != null } }
                        option("trim", R.string.trim_recording, recordingHasStableTrimIdentity(record) &&
                            canEnterInlineTrim(record.durationMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())) {
                            expand(it); range?.trim()
                        }
                        option("delete", R.string.delete_recording, deletion.acceptsDeletions) { expand(it); confirm("delete") }
                        option("cancel", R.string.common_cancel) {}
                    }
                }
            }
        }
        val end = minOf(offset + PAGE_SIZE, sections.size)
        val bodyEnd = if (end < sections.size && sections[end - 1] is LibraryListItem.Header) end - 1 else end
        val segment = buildList {
            if (sections.getOrNull(offset) is LibraryListItem.Recording) {
                val previousHeader = sections.subList(0, offset).findLast { it is LibraryListItem.Header }
                if (previousHeader != null) add(previousHeader)
            }
            addAll(sections.subList(offset, bodyEnd))
        }
        val row = selected
        val editor = range
        if (row == null || editor == null) {
            if (marked.isNotEmpty()) {
                val targets = rows.filter { it.key in marked }
                val keys = targets.map(Row::key).toSet()
                fun current() = keys == marked && targets.all { byId[it.recording.id]?.key == it.key && !held(it.recording) }
                val count = activity.resources.getQuantityString(R.plurals.recordings_selected, marked.size, marked.size)
                text("library.selection.count", count)
                if (mode == "delete-selection") {
                    deleteSheet(count, !busy && current()) {
                        if (mode == "delete-selection" && current()) delete(targets)
                    }
                }
                run {
                    add("library.selection.share", string(R.string.share_recording), enabled = !busy && current()) {
                        if (!busy && mode.isEmpty() && current()) share(targets, ::current)
                    }
                    add("library.selection.delete", string(R.string.delete_recording), enabled = !busy && current() && deletion.acceptsDeletions) {
                        if (!busy && mode.isEmpty() && current() && deletion.acceptsDeletions) { confirm("delete-selection") }
                    }
                    add("library.selection.clear", string(R.string.clear_selection), enabled = !busy) {
                        if (!busy && mode.isEmpty() && keys == marked) { marked.clear(); changed(); deliverRequest() }
                    }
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
            if (renderedPage > 0) add("library.previous.$renderedPage", string(R.string.native_library_previous)) {
                if (selected == null && pageIndex == renderedPage) { menuKey = null; pageIndex--; changed() }
            }
            segment.forEach(::section)
            if (offset + PAGE_SIZE < sections.size) add("library.next.$renderedPage", string(R.string.native_library_next)) {
                if (selected == null && pageIndex == renderedPage && renderedPage < lastPage()) {
                    menuKey = null; pageIndex++; changed()
                }
            }
        } else {
            val recording = row.recording
            val index = segment.indexOfFirst { it is LibraryListItem.Recording && it.recording.id == recording.id }
            if (index >= 0) segment.take(index).forEach(::section)
            val available = !busy && !held(recording)
            fun button(key: String, res: Int, enabled: Boolean = available, block: () -> Unit) =
                add(row.key + "." + key, string(res), enabled = enabled) { if (selected?.key == row.key) block() }
            add(row.key + ".name", recording.displayName, kind = "heading")
            if (mode.isNotEmpty()) editor.view.visibility = View.GONE
            if (mode == "delete") deleteSheet(recording.displayName, available) {
                if (selected?.key == row.key && mode == "delete") delete(listOf(row))
            }
            when (mode) {
                "rename" -> {
                    add(row.key + ".name-edit", string(R.string.native_library_name), draft, "edit", available, editorField = "rename") { draft = it.take(255) }
                    button("save", R.string.done) { rename(row) }
                    button("cancel", R.string.common_cancel) { mode = ""; changed() }
                }

                "info" -> {
                    text(row.key + ".date", string(R.string.recording_details_started), formatRecordingStartTimestamp(app, recording.startedAtMillis))
                    text(row.key + ".length", string(R.string.recording_details_duration), elapsed(recording.durationMillis))
                    text(row.key + ".size", string(R.string.recording_details_size), Formatter.formatFileSize(app, recording.sizeBytes))
                    text(row.key + ".codec", string(R.string.recording_details_codec), recording.codecSummary)
                    text(row.key + ".mime", string(R.string.recording_details_mime), recording.mimeType)
                    text(row.key + ".location", string(R.string.recording_details_location), location)
                    button("cancel", R.string.close, true) { mode = ""; changed() }
                }
                else -> {
                    add(editor.id, string(R.string.range_export_duration), kind = "library-range", enabled = available)
                    editor.view.isEnabled = available
                    editor.view.visibility = View.VISIBLE
                    val state = RecordingPlayback.state.value
                    val playing = if (editor.trimming) editor.previewPlaying else state.matches(recording) && (state.playing || state.wantsPlayback)
                    button("play", if (playing) R.string.player_pause else R.string.player_play, available && (!editor.trimming || editor.prepared)) {
                        if (editor.trimming) {
                            if (editor.previewPlaying || applyTimes(editor)) editor.togglePreview()
                        } else if (RecordingPlayback.state.value.let { it.matches(recording) && (it.playing || it.wantsPlayback) }) RecordingPlayback.pause(recording)
                        else if (!RecordingPlayback.play(app, recording, editor.cursor.takeIf { editor.touchedPosition })) {
                            message(string(R.string.recording_playback_failed))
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
                        button("rename", R.string.rename_recording) {
                            draft = recording.displayName.substringBeforeLast('.', recording.displayName); mode = "rename"; changed()
                        }
                        button("share", R.string.share_recording) { share(listOf(row)) { selected?.key == row.key } }
                        button("info", R.string.recording_info) { info(row) }
                        button("delete", R.string.delete_recording, available && deletion.acceptsDeletions) { confirm("delete") }
                        button("collapse", R.string.close, !busy) { collapse() }
                    }
                }
            }
            if (index >= 0) segment.drop(index + 1).forEach(::section)
        }
        if (segment.isEmpty()) {
            viewport.bind(listOf("library.status"), emptyList(), sections.size)
        } else {
            val firstIndex = if (segment.first() === sections.getOrNull(offset)) offset
                else sections.subList(0, offset).indexOfLast { it === segment.first() }
            val indices = segment.indices.map { local ->
                if (local == 0) firstIndex else if (firstIndex == offset) offset + local else offset + local - 1
            }
            val ids = segment.map { entry ->
                if (row != null && entry is LibraryListItem.Recording && entry.recording.id == row.recording.id)
                    row.key + ".name" else sectionId(entry)
            }
            viewport.bind(ids, indices, sections.size)
        }
        failureSheet?.let { (generation, description) ->
            val dismiss = NativeItem("$instance.error.$generation.close", string(R.string.close))
            handlers[dismiss.id] = { if (failureSheet?.first == generation) { failureSheet = null; changed() } }
            sheet = NativeConfirmationSheet(string(R.string.error), description, listOf(dismiss), dismiss.id)
        }
        val modal = sheet
        actions = if (modal == null) handlers else handlers.filterKeys { key -> modal.actions.any { it.id == key } }
        return NativePage(string(R.string.files_tab), items, editorsReady = bindings.ready, sheet = modal)
    }

    override fun action(id: String, value: String) {
        if (foreground()) actions[id]?.invoke(value)
    }

    override val previewsRouteBack: Boolean
        get() = failureSheet == null && !busy && menuKey == null && mode.isEmpty() &&
            range?.trimming != true && marked.isEmpty() && selected == null

    override fun back(): Boolean {
        if (failureSheet != null) { failureSheet = null; changed(); return true }
        if (busy) return true
        if (menuKey != null) { menuKey = null; changed(); return true }
        if (mode.isNotEmpty()) { mode = ""; changed(); deliverRequest(); return true }
        if (range?.trimming == true) { timeDrafts.clear(); range?.leaveTrim(); return true }
        if (marked.isNotEmpty()) { marked.clear(); changed(); deliverRequest(); return true }
        if (selected != null) { collapse(); return true }
        return false
    }

    override fun saveState() = Bundle().apply {
        putInt("page", position.saved)
        viewport.save(this)
        val row = selected?.recording
        if (row == null) restore?.let(::putAll) else {
            putString("editor_owner", editorOwner)
            putString("id", row.id)
            putString("identity", row.fileIdentity)
            putInt("type", row.storageType.storageCode.toInt())
            putLong("size", row.sizeBytes)
            putLong("duration", row.durationMillis)
            putString("mode", if (range?.trimming == true) "trim" else mode.takeUnless { it == "delete" })
            putString("draft", draft)
            putBundle("times", Bundle().apply { for ((key, value) in timeDrafts) putString(key, value) })
            putInt("start", range?.start ?: 0)
            putInt("end", range?.end ?: 0)
        }
    }

    override fun restoreState(state: Bundle) {
        position.restore(state.getInt("page"))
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
        collapse()
        RecordingDeletionConsent.retirePlayback(playbackRoute)
        consumed = null
        scope.cancel()
    }

    private companion object { const val PAGE_SIZE = 40 }
}
