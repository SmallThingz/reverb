package app.smallthingz.reverb

import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException

/** Controller-local rendezvous for the separately packaged session experiment. */
internal class PrivateLibraryScrubPrewriteFence {
    internal class Stopped : CancellationException()

    private enum class Decision { CONTINUE, ABORT, INVALIDATED }

    data class Arrival(
        val epoch: Long,
        val requestedSessionId: Int?,
        val actualSessionId: Int,
        val sampleRate: Int,
        val enteredElapsedRealtimeNanos: Long,
    )

    data class Exit(val reason: String, val elapsedRealtimeNanos: Long)

    class Ticket internal constructor(
        internal val key: RecordingScrubKey,
        internal val requestedSessionId: Int?,
    ) {
        internal val armDeadline = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(8)
        private val arrivalLatch = CountDownLatch(1)
        private val decisionLatch = CountDownLatch(1)
        private val decision = AtomicReference<Decision?>()

        // The enclosing fence monitor owns attempt binding and invalidation.
        @Volatile internal var attempt: Attempt? = null
        val admittedEpoch: Long? get() = attempt?.epoch
        internal var invalidated = false
        @Volatile var successorEpoch: Long? = null
            internal set
        @Volatile var arrival: Arrival? = null
            private set
        @Volatile var exit: Exit? = null
            private set
        @Volatile var setupReleasedElapsedRealtimeNanos: Long? = null
            private set

        fun awaitArrival(timeoutMs: Long): Arrival? {
            if (!arrivalLatch.await(timeoutMs.coerceIn(0, 2_000), TimeUnit.MILLISECONDS)) return null
            return arrival
        }

        fun continueAfterObservation(): Boolean =
            arrival != null && exit == null && decide(Decision.CONTINUE)

        /** Abort only the observed unprimed attempt. */
        fun abortPreview(): Boolean = arrival != null && exit == null && decide(Decision.ABORT)

        private fun decide(next: Decision): Boolean {
            if (!decision.compareAndSet(null, next)) return false
            decisionLatch.countDown()
            return true
        }

        internal fun invalidate() {
            invalidated = true
            decide(Decision.INVALIDATED)
        }

        internal fun publishArrival(observation: Arrival) {
            arrival = observation
            arrivalLatch.countDown()
        }

        internal fun hold(checkAdmission: () -> Unit) {
            val entered = checkNotNull(arrival).enteredElapsedRealtimeNanos
            val deadline = minOf(armDeadline, entered + TimeUnit.SECONDS.toNanos(2))
            var reason = "admission-lost"
            try {
                while (true) {
                    checkAdmission()
                    val remaining = deadline - SystemClock.elapsedRealtimeNanos()
                    if (remaining <= 0L) {
                        reason = "timeout"
                        throw Stopped()
                    }
                    when (decision.get()) {
                        Decision.ABORT -> {
                            reason = "preview-aborted"
                            throw Stopped()
                        }
                        Decision.INVALIDATED -> throw Stopped()
                        Decision.CONTINUE -> {
                            reason = "continued"
                            return
                        }
                        null -> decisionLatch.await(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(16)), TimeUnit.NANOSECONDS)
                    }
                }
            } catch (_: InterruptedException) {
                reason = "interrupted"
                Thread.currentThread().interrupt()
                throw Stopped()
            } finally {
                exit = Exit(reason, SystemClock.elapsedRealtimeNanos())
            }
        }

        internal fun markReleased() {
            setupReleasedElapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }
    }

    internal class Attempt(val ticket: Ticket, val authority: RecordingScrubAuthority, val epoch: Long)

    private var pending: Ticket? = null

    @Synchronized
    fun arm(key: RecordingScrubKey, requestedSessionId: Int?): Ticket {
        require(!key.retainedIdle && (requestedSessionId == null || requestedSessionId > 0))
        check(pending == null)
        return Ticket(key, requestedSessionId).also { pending = it }
    }

    @Synchronized
    fun disarm(ticket: Ticket) {
        if (pending !== ticket) return
        ticket.invalidate()
        pending = null
    }

    // The controller changes its generation and admits an attempt under this same monitor.
    @Synchronized
    fun admit(authority: RecordingScrubAuthority?, epoch: Long, requestedSessionId: Int?): Attempt? {
        val ticket = pending ?: return null
        if (ticket.attempt != null) {
            ticket.invalidate()
            if (ticket.successorEpoch == null) ticket.successorEpoch = epoch
            return null
        }
        if (ticket.invalidated || authority == null || authority.key != ticket.key ||
            requestedSessionId != ticket.requestedSessionId ||
            SystemClock.elapsedRealtimeNanos() >= ticket.armDeadline
        ) return null
        return authority.whileActiveForPrivateFence {
            Attempt(ticket, authority, epoch).also { ticket.attempt = it }
        }
    }

    @Synchronized
    fun invalidate() {
        pending?.takeIf { it.attempt != null }?.invalidate()
    }

    fun enter(attempt: Attempt, requestedSessionId: Int?, track: AudioTrack, checkAdmission: () -> Unit): Ticket? {
        val ticket = attempt.ticket
        if (requestedSessionId != ticket.requestedSessionId) return null
        val actualSessionId = track.audioSessionId
        val sampleRate = track.sampleRate
        return synchronized(this) {
            if (pending !== ticket || ticket.attempt !== attempt || ticket.invalidated || ticket.arrival != null) return null
            attempt.authority.whileActiveForPrivateFence {
                checkAdmission()
                val entered = SystemClock.elapsedRealtimeNanos()
                if (entered >= ticket.armDeadline) return@whileActiveForPrivateFence null
                ticket.publishArrival(Arrival(attempt.epoch, requestedSessionId, actualSessionId, sampleRate, entered))
                ticket
            }
        }
    }
}
