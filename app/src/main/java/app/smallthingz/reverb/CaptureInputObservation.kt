package app.smallthingz.reverb

import java.io.Closeable
import java.io.File
import kotlinx.coroutines.launch

internal interface CapturePolicySubscription : Closeable {
    /** Latest explicit callback state for the active subscription, or unknown. */
    val callbackSilenced: Boolean? get() = null
    fun pollDropout(): CapturePolicyDropout? = null
    /** Retire new evidence and end any still-open callback witness at the supplied boundary. */
    fun sealDropouts(endedAtElapsedMillis: () -> Long) = Unit
    /** Called only after native start and session admission succeed. */
    fun activate()
}

internal class CapturePolicyDropout(val wallMillis: Long, val elapsedMillis: Long) {
    // Null is still open. -1 records an unproven boundary, such as a missing configuration.
    @Volatile var endedAtElapsedMillis: Long? = null
}

internal class CaptureObservationDuration(val startedAtElapsedMillis: Long) {
    private val end = kotlinx.coroutines.CompletableDeferred<Long>()
    val isOngoing: Boolean get() = !end.isCompleted
    init { require(startedAtElapsedMillis >= 0L) }

    fun finish(endedAtElapsedMillis: Long) { end.complete(endedAtElapsedMillis) }

    suspend fun historyEndAtMillis(startWallMillis: Long): Long =
        CapturePolicy.observationEnd(startWallMillis, startedAtElapsedMillis, end.await())
}

// Rust owns the transition word. The visible callback bits are the only fields
// read outside the subscription lock, including by notification refreshes.
private const val ACCEPT = 1
private const val NOTIFY = 2
private const val OPEN = 4
private const val END = 8
private const val UNKNOWN_END = 16
private const val OVERFLOW = 32
private const val PUBLISH = 64
private const val HINT = 128

internal class CapturePolicyEpisode {
    @Volatile private var state = 0
    val active: Boolean get() = state and 4 != 0
    val silenced: Boolean? get() = when (state and 3) { 1 -> false; 2 -> true; else -> null }

    fun observe(value: Boolean?): Boolean = transition(CALLBACK, value) and OPEN != 0

    fun transition(event: Int, value: Boolean? = null, pending: Int = 0, open: Boolean = false): Int {
        val signal = when (value) { null -> 0; false -> 1; true -> 2 }
        val plan = CapturePolicy.inputWitness(state, event, signal, pending, open)
        state = plan.toInt()
        return (plan ushr 32).toInt()
    }
}

private const val CALLBACK = 0
private const val ACTIVATE = 1
private const val BEGIN_SNAPSHOT = 2
private const val SNAPSHOT = 3
private const val SEAL = 4
private const val FAIL = 5
private const val REPORT = 6
private const val CLOSE = 7

internal enum class CaptureInputObservationReason(val description: String) {
    POLICY_SILENCED("Microphone input silenced by Android"),
    INPUT_RESTARTED("Audio input disconnected and was restarted"),
}

/** Retry the identical fact, including after a visible write whose directory barrier failed. */
internal suspend fun persistCaptureInputObservation(
    persist: () -> Unit,
    waitBeforeRetry: suspend (Long) -> Unit,
    onFailure: (Exception) -> Unit,
) {
    var failed = 0
    while (true) {
        try { persist(); return } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            val delay = CapturePolicy.observationRetry(++failed)
            if (delay == 0L) { runCatching { onFailure(error) }; return }
            waitBeforeRetry(delay)
        }
    }
}

/** Callback facts transfer synchronously; only the initial snapshot uses the worker. */
internal class CapturePolicyWitnesses(
    private val execute: (() -> Unit) -> Unit,
    private val snapshot: () -> Pair<Boolean?, Long>,
    private val deliver: (Long) -> Unit,
    private val failed: (Exception) -> Unit,
    private val deliverUnsilenced: (Long) -> Unit = {},
    private val callbackStateChanged: () -> Unit = {},
    private val dropoutsAvailable: (() -> Unit)? = null,
) : CapturePolicySubscription {
    private val lock = Any()
    private val episode = CapturePolicyEpisode()
    private val pending = java.util.ArrayDeque<CapturePolicyDropout>()
    private var callbackDropout: CapturePolicyDropout? = null
    private var failure: Exception? = null
    override val callbackSilenced: Boolean? get() = episode.silenced

    fun observe(value: Boolean?, observedAtMillis: Long, elapsedMillis: Long = observedAtMillis) {
        val plan = synchronized(lock) {
            val effects = episode.transition(CALLBACK, value, pending.size, callbackDropout != null)
            if (effects and ACCEPT == 0) return
            when {
                effects and OPEN != 0 -> {
                    val dropout = CapturePolicyDropout(observedAtMillis, elapsedMillis)
                    callbackDropout = dropout
                    pending.addLast(dropout)
                }
                effects and END != 0 -> finishDropout(elapsedMillis)
                effects and UNKNOWN_END != 0 -> finishDropout(-1L)
                effects and OVERFLOW != 0 -> failure = IllegalStateException("Microphone policy observation queue exhausted")
            }
            effects
        }
        if (plan and NOTIFY != 0) callbackStateChanged()
        if (plan and PUBLISH != 0) publishDropouts()
        reportFailure()
        if (plan and HINT != 0) {
            try { deliverUnsilenced(observedAtMillis) } catch (error: Exception) { report(error) }
        }
    }

    private fun finishDropout(endedAt: Long) {
        callbackDropout?.endedAtElapsedMillis = endedAt
        callbackDropout = null
    }

    override fun pollDropout(): CapturePolicyDropout? = synchronized(lock) {
        if (episode.active) pending.pollFirst() else null
    }

    override fun sealDropouts(endedAtElapsedMillis: () -> Long) {
        synchronized(lock) {
            episode.transition(SEAL)
            if (callbackDropout != null) finishDropout(endedAtElapsedMillis())
        }
    }

    private fun publishDropouts() {
        try {
            if (dropoutsAvailable != null) dropoutsAvailable()
            else while (true) deliver((pollDropout() ?: return).wallMillis)
        } catch (error: Exception) { report(error) }
    }

    /** Service holds its owner-admission lock while adopting provisional start observations. */
    override fun activate() {
        val plan = synchronized(lock) { episode.transition(ACTIVATE) }
        if (plan and ACCEPT == 0) return
        if (plan and NOTIFY != 0) callbackStateChanged()
        publishDropouts()
        reportFailure()
        try { execute(::sampleInitial) } catch (error: Exception) { report(error) }
    }

    private fun sampleInitial() {
        if (synchronized(lock) { episode.transition(BEGIN_SNAPSHOT) } and ACCEPT == 0) return
        try {
            val (state, time) = snapshot()
            if (synchronized(lock) { episode.transition(SNAPSHOT, state) } and ACCEPT != 0) publish(time)
        } catch (error: Exception) { report(error) }
    }

    private fun publish(time: Long) {
        try { deliver(time) } catch (error: Exception) { report(error) }
    }

    fun report(error: Exception) {
        val effects = synchronized(lock) {
            if (failure == null) failure = error
            finishDropout(-1L)
            episode.transition(FAIL)
        }
        if (effects and NOTIFY != 0) callbackStateChanged()
        reportFailure()
    }

    private fun reportFailure() {
        val error = synchronized(lock) {
            failure?.takeIf { episode.transition(REPORT) and ACCEPT != 0 }
        }
        if (error != null) runCatching { failed(error) }
    }

    override fun close() {
        synchronized(lock) {
            episode.transition(CLOSE)
            pending.clear()
            finishDropout(-1L)
        }
    }
}

/** Bounded observation writes, including retry delays; no fact is allocated on saturation. */
internal class CaptureObservationAdmission(private val maximumInFlight: Int = 64) {
    private val lock = Any()
    private var balance = 0

    private fun reserve(release: Boolean): Int {
        val transition = CapturePolicy.observationSlot(balance, maximumInFlight, release)
        balance = transition.toInt()
        return (transition ushr 32).toInt()
    }

    private class Pending(val root: File, val incident: RecordingIncident, val duration: CaptureObservationDuration?)
    private val pending = mutableSetOf<Pending>()
    init { require(maximumInFlight > 0) }

    fun incidents(root: File): List<RecordingIncident> {
        val owner = root.absoluteFile
        return synchronized(lock) { pending.mapNotNull { if (it.root == owner) it.incident else null } }
    }

    fun ongoingDuration(root: File, incident: RecordingIncident): CaptureObservationDuration? = synchronized(lock) {
        pending.firstOrNull { it.root == root && recordingIncidentReferenceMatches(it.incident, incident) }
            ?.duration?.takeIf { it.isOngoing }
    }

    fun submit(
        scope: kotlinx.coroutines.CoroutineScope,
        root: File,
        create: () -> RecordingIncident,
        persist: suspend (RecordingIncident) -> Unit,
        onFailure: (Exception) -> Unit,
        duration: CaptureObservationDuration? = null,
    ): kotlinx.coroutines.Job? {
        fun report(error: Exception) { try { onFailure(error) } catch (_: Exception) {} }
        val plan = synchronized(lock) { reserve(release = false) }
        if (plan and ACCEPT == 0) {
            if (plan and NOTIFY != 0) report(IllegalStateException(
                "Microphone input observations could not be saved: pending-work limit reached"))
            return null
        }
        var released = false
        var registered: Pending? = null
        fun release() = synchronized(lock) {
            if (!released) {
                released = true
                registered?.let { pending.remove(it) }
                reserve(release = true)
            }
        }
        return try {
            val incident = create()
            val owner = Pending(root.absoluteFile, incident, duration)
            // Register before even an undispatched launch can persist; create never holds this lock.
            synchronized(lock) { registered = owner; pending.add(owner) }
            scope.launch {
                try { persist(incident) } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    report(error)
                }
            }.also { job -> job.invokeOnCompletion { release() } }
        } catch (error: Throwable) {
            release()
            if (error !is Exception) throw error
            if (error !is kotlinx.coroutines.CancellationException) report(error)
            null
        }
    }
}
