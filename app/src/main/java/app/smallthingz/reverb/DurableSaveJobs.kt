package app.smallthingz.reverb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Pending jobs are not finished recording assets and never grant playback/delete authority. */
internal enum class SavePhase { QUEUED, SAVING, RECOVERING, FAILED }

internal data class PendingSave(
    val id: String,
    val displayName: String,
    val startedAtMillis: Long,
    val durationMillis: Long,
    val phase: SavePhase,
    val progress: Float? = null,
    val error: String? = null,
    val publishedRecordingId: String? = null,
    val codecSummary: String = "",
    val publishedRecordingIdentity: String? = null,
    val terminallyRetired: Boolean = false,
    val startupDiscovered: Boolean = false,
)

internal val PendingSave.presentation: Int
    get() = SavePolicy.presentation(phase.ordinal, terminallyRetired, startupDiscovered)

internal val PendingSave.catalogHandoff: Boolean get() = presentation and SavePolicy.HANDOFF != 0

internal fun PendingSave.matchesPublishedRecording(recordings: Map<String, String>): Boolean =
    catalogHandoff && matchesPublishedIdentity(recordings)

internal fun PendingSave.matchesPublishedIdentity(recordings: Map<String, String>): Boolean {
    val id = publishedRecordingId ?: return false
    val identity = publishedRecordingIdentity?.takeIf { it.isNotBlank() } ?: return false
    val observed = recordings[id]?.takeIf { it.isNotBlank() } ?: return false
    return fileIdentityMatches(identity, observed)
}

internal fun retryDurableSavesForLibraryRefresh(
    readiness: DurableSaveJobs.Readiness,
    pending: List<PendingSave>,
    userInitiated: Boolean,
): Boolean = when (SavePolicy.refresh(readiness.loaded, readiness.recoveryFailure != null, userInitiated)) {
    1 -> true
    2 -> pending.any { it.presentation and SavePolicy.RETRYABLE != 0 }
    else -> false
}

internal fun durableSaveCompletionNeedsCatalogRefresh(
    previous: List<PendingSave>,
    current: List<PendingSave>,
    visibleRecordings: Map<String, String>,
): Boolean {
    // Stable progress ticks reuse all unchanged rows. Test aligned IDs first
    // so a tick needs no temporary maps or quadratic membership scan.
    for (i in current.indices) {
        val job = current[i]
        if (previous.getOrNull(i) === job || !job.catalogHandoff || job.publishedRecordingId.isNullOrBlank() ||
            job.publishedRecordingIdentity.isNullOrBlank() || job.matchesPublishedIdentity(visibleRecordings)) continue
        if (previous.none { old -> old.id == job.id && old.catalogHandoff &&
                old.publishedRecordingId == job.publishedRecordingId &&
                old.publishedRecordingIdentity == job.publishedRecordingIdentity }) return true
    }
    for (i in previous.indices) {
        val old = previous[i]
        if (current.getOrNull(i)?.id != old.id && current.none { it.id == old.id } &&
            !old.matchesPublishedRecording(visibleRecordings)) return true
    }
    return false
}

/** Process-local publication ownership; never grants disk or recording authority. */
internal class DurableSavePublicationReceipt internal constructor(
    internal val id: String,
    internal val fromHydration: Boolean = false,
) {
    // Read and written only by the issuing presentation monitor.
    internal var failureClaimed = false
}

internal class DurableSaveRecoveryScan(val observed: Map<String, DurableSavePublicationReceipt>) {
    val rows = ArrayList<PendingSave>()
    val retiredIds = ArrayList<String>()
    var presentOrOwnedIds: Set<String> = emptySet()
}

internal object DurableSaveJobs {
    data class Readiness(val loaded: Boolean = false, val recoveryFailure: String? = null)
    private val mutableReadiness = MutableStateFlow(Readiness())
    val readiness: StateFlow<Readiness> = mutableReadiness.asStateFlow()
    private val presentation = DurableSavePresentationState()
    val state: StateFlow<List<PendingSave>> = presentation.state
    private var recoveryOwner: Any? = null
    private var recoveryRequest: (() -> Unit)? = null

    internal fun recovered(error: String? = null) {
        mutableReadiness.value = Readiness(loaded = error == null, recoveryFailure = error)
    }

    internal fun publish(job: PendingSave) = presentation.publish(job)
    internal fun recoveryHandoffDropped(scan: DurableSaveRecoveryScan) {
        // Scanning may have cleared an earlier read error before a previously invisible
        // job could be adopted. Keep Library refresh eligible without creating a receipt.
        val visible = state.value
        if (scan.rows.any { row -> row.id !in scan.observed && visible.none { it.id == row.id } }) {
            mutableReadiness.compareAndSet(Readiness(loaded = true), Readiness())
        }
    }

    internal fun beginRecoveryScan() = presentation.beginRecoveryScan()
    internal fun adoptRecovery(scan: DurableSaveRecoveryScan, ownedIds: Set<String>) =
        presentation.adoptRecovery(scan, ownedIds)
    internal fun hydrateIfAbsent(job: PendingSave) = presentation.hydrateIfAbsent(job)
    internal fun failIfCurrent(receipt: DurableSavePublicationReceipt, error: String) = presentation.failIfCurrent(receipt, error)
    internal fun claimFailureDelivery(receipt: DurableSavePublicationReceipt) = presentation.claimFailureDelivery(receipt)
    internal fun remove(id: String) = presentation.remove(id)
    internal fun reconcileAuthoritativeJobs(presentIds: Set<String>) = presentation.reconcileAuthoritativeJobs(presentIds)
    internal fun acknowledgePublished(recordings: Map<String, String>) = presentation.acknowledgePublished(recordings)

    @Synchronized
    internal fun setRecoveryRequest(owner: Any, callback: () -> Unit) {
        recoveryOwner = owner
        recoveryRequest = callback
    }

    @Synchronized
    internal fun clearRecoveryRequest(owner: Any) {
        if (recoveryOwner !== owner) return
        recoveryOwner = null
        recoveryRequest = null
    }

    internal fun retryRecovery() {
        val request = synchronized(this) { recoveryRequest }
        request?.invoke()
    }
}

/** Keep the final ID observable until the catalog has supplied its row, despite StateFlow conflation. */
internal class DurableSavePresentationState {
    private val mutableState = MutableStateFlow<List<PendingSave>>(emptyList())
    val state: StateFlow<List<PendingSave>> = mutableState.asStateFlow()
    private val currentPublications = HashMap<String, DurableSavePublicationReceipt>()
    private var ordering = LongArray(0)
    private val staging = ArrayList<PendingSave>()
    private val retiredPublishedIds = LinkedHashSet<String>()

    @Synchronized
    fun publish(job: PendingSave, fromHydration: Boolean = false): DurableSavePublicationReceipt? {
        val receipt = replacePublication(job.id, fromHydration)
        // Only remove(), called after durable source/journal retirement, may grant terminal status.
        mutableState.value.filterNotTo(staging) { it.id == job.id }
        staging.add(if (job.terminallyRetired) job.copy(terminallyRetired = false) else job)
        publishStaged()
        return receipt
    }

    // Reuse scratch, never the published list. Release all staged references before
    // StateFlow observers can synchronously publish a newer generation.
    private fun publishStaged() {
        val count = staging.size
        val rows = try {
            if (count == 1) listOf(staging.single()) else {
                if (ordering.size / 2 < count) ordering = LongArray(count * 2)
                for (i in staging.indices) ordering[i] = staging[i].startedAtMillis
                check(CapturePolicy.orderSaves(ordering, count))
                List(count) { staging[ordering[count + it].toInt()] }
            }
        } finally { staging.clear() }
        mutableState.value = rows
    }

    @Synchronized
    fun hydrateIfAbsent(job: PendingSave) {
        if (mutableState.value.none { it.id == job.id }) publish(job, fromHydration = true)
    }

    @Synchronized
    fun beginRecoveryScan() = DurableSaveRecoveryScan(currentPublications.toMap())

    /** Apply observations only after the Service accepts the generation on main. */
    @Synchronized
    fun adoptRecovery(scan: DurableSaveRecoveryScan, ownedIds: Set<String>): List<DurableSaveHandle> {
        fun decision(id: String, recovering: Boolean = false): Int {
            val current = currentPublications[id]
            val observed = scan.observed[id]
            return SavePolicy.receipt(id in ownedIds, id in retiredPublishedIds, current === observed,
                observed == null, current?.fromHydration == true, recovering)
        }
        fun unchanged(id: String): Boolean = decision(id) and SavePolicy.CAN_RETIRE != 0

        for (id in scan.retiredIds) {
            if (unchanged(id)) remove(id)
        }
        reconcileAuthoritativeJobs(scan.presentOrOwnedIds, ::unchanged)
        val handles = ArrayList<DurableSaveHandle>()
        val updates = LinkedHashMap<String, PendingSave>()
        for (job in scan.rows) {
            val plan = decision(job.id, job.phase == SavePhase.RECOVERING)
            if (plan and SavePolicy.ADOPT == 0) continue
            val receipt = replacePublication(job.id, fromHydration = false)
            updates[job.id] = job
            if (plan and SavePolicy.MATERIALIZE != 0) handles.add(DurableSaveHandle(job.id, receipt))
        }
        if (updates.isNotEmpty()) {
            mutableState.value.filterNotTo(staging) { it.id in updates }
            staging.addAll(updates.values)
            publishStaged()
        }
        return handles
    }

    @Synchronized
    fun failIfCurrent(receipt: DurableSavePublicationReceipt, error: String): DurableSavePublicationReceipt? {
        if (currentPublications[receipt.id] !== receipt) return null
        val job = mutableState.value.firstOrNull { it.id == receipt.id } ?: return null
        return publish(job.copy(phase = SavePhase.FAILED, progress = null, error = error))
    }

    /** Linearizes delivery without invoking arbitrary receiver code under this monitor. */
    @Synchronized
    fun claimFailureDelivery(receipt: DurableSavePublicationReceipt): Boolean {
        val current = currentPublications[receipt.id] === receipt
        // Never read a stale or foreign receipt's monitor-owned claim flag.
        if (!SavePolicy.canClaimFailure(current, current && receipt.failureClaimed) ||
            mutableState.value.none { it.id == receipt.id && it.presentation and SavePolicy.ALERT != 0 }) return false
        receipt.failureClaimed = true
        return true
    }

    private fun replacePublication(id: String, fromHydration: Boolean): DurableSavePublicationReceipt {
        retiredPublishedIds.remove(id)
        return DurableSavePublicationReceipt(id, fromHydration).also { currentPublications[id] = it }
    }

    private fun invalidatePublication(id: String) { currentPublications.remove(id) }

    @Synchronized
    fun remove(id: String) {
        invalidatePublication(id)
        val job = mutableState.value.firstOrNull { it.id == id }
        when (SavePolicy.retirement(job != null, job?.publishedRecordingId != null)) {
            SavePolicy.RETIRE_ABSENT -> return
            SavePolicy.RETIRE_REMOVE -> {
                mutableState.value = mutableState.value.filterNot { it.id == id }
                return
            }
            SavePolicy.RETIRE_HANDOFF -> Unit
        }
        retiredPublishedIds.add(id)
        mutableState.value = mutableState.value.map { if (it.id == id) it.copy(terminallyRetired = true) else it }
        // Completed outputs are already catalog-owned. Bound their presentation-only handoff;
        // active/failed jobs with retained sources are never evicted by this cache limit.
        while (retiredPublishedIds.size > SavePolicy.retainedHandoffLimit) {
            val oldest = retiredPublishedIds.first()
            retiredPublishedIds.remove(oldest)
            invalidatePublication(oldest)
            mutableState.value = mutableState.value.filterNot { it.id == oldest }
        }
    }

    @Synchronized
    fun acknowledgePublished(recordings: Map<String, String>) {
        val observed = mutableState.value.filter { it.matchesPublishedRecording(recordings) }
        if (observed.isEmpty()) return
        val observedIds = observed.mapTo(HashSet()) { it.id }
        for (id in observedIds) {
            invalidatePublication(id)
            retiredPublishedIds.remove(id)
        }
        mutableState.value = mutableState.value.filterNot { it.id in observedIds }
    }

    /** Call only after a complete journal membership observation crosses its durability barrier. */
    @Synchronized
    fun reconcileAuthoritativeJobs(presentIds: Set<String>, canRemove: (String) -> Boolean = { true }) {
        val absentFailures = mutableState.value.filter {
            it.presentation and SavePolicy.ALERT != 0 && it.id !in presentIds && canRemove(it.id)
        }.mapTo(HashSet()) { it.id }
        if (absentFailures.isEmpty()) return
        absentFailures.forEach(::invalidatePublication)
        retiredPublishedIds.removeAll(absentFailures)
        mutableState.value = mutableState.value.filterNot { it.id in absentFailures }
    }
}
