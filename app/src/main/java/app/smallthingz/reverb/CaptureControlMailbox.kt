package app.smallthingz.reverb

import java.nio.ByteBuffer

/** The monitor binds VM callbacks to Rust slots. No callback is run by native code. */
internal class CaptureControlMailbox<B> {
    enum class Admission { ACCEPTED, CLOSED, FULL, DISPATCH_FAILED, BUSY }
    enum class Wake { FAILED, PENDING, POST }
    enum class Kind { NORMAL, STOP_COMMAND, STOP_DRAIN, EMERGENCY, TERMINAL }
    companion object {
        const val NORMAL_CAPACITY = 64
        const val MAX_CAPACITY = NORMAL_CAPACITY + 4
        private const val PROBE = 1
        private const val COMMIT = 2
        private const val CLOSE = 3
        private const val FALLBACK = 4
        private const val CLAIM = 5
        private const val BEGIN = 6
        private const val CANDIDATE = 7
        private const val START_WAITING = 8
        private const val FINISH = 9
        private const val FAIL = 10
        private const val REJECT = 11
        private const val REQUEST_WRITER = 12
        private const val ENTER_WRITER = 13
        private const val CLAIM_CLEANUP = 14
        init { System.loadLibrary("reverb_file_move") }
    }
    internal enum class Phase { WAITING, CLAIMED, RUNNING, REJECT_READY, REJECT_RUNNING, FINISHED }
    class Ticket<B> internal constructor(
        val boundary: B, val kind: Kind, val work: () -> Unit, val rejected: () -> Unit,
        internal val slot: Int, private var state: ByteBuffer?,
    ) {
        internal val phase: Phase
            get() = state?.let { Phase.entries[it.get(3 + slot).toInt() - 1] } ?: Phase.FINISHED
        internal fun release() { state = null }
    }

    private external fun nativeBytes(): Int
    private external fun nativeStep(storage: ByteBuffer, op: Int, a: Int, b: Int): Int
    private val state = ByteBuffer.allocateDirect(nativeBytes())
    private val tickets = arrayOfNulls<Ticket<B>>(MAX_CAPACITY)
    private fun step(op: Int, a: Int = 0, b: Int = 0) =
        nativeStep(state, op, a, b).also { check(it >= -1) }
    private fun ticket(slot: Int) = if (slot < 0) null else checkNotNull(tickets[slot])

    @Synchronized fun closeAdmission() { step(CLOSE) }
    @Synchronized fun claimTerminalAfterDispatchFailure() = step(FALLBACK) == 1

    /** The boundary factory only reserves a fence under the existing mailbox → ring lock order. */
    @Synchronized fun offer(kind: Kind, boundary: () -> B?, work: () -> Unit, rejected: () -> Unit): Admission {
        val admission = Admission.entries[step(PROBE, kind.ordinal)]
        if (admission != Admission.ACCEPTED) return admission
        val reserved = boundary() ?: return Admission.BUSY
        val slot = step(COMMIT, kind.ordinal)
        tickets[slot] = Ticket(reserved, kind, work, rejected, slot, state)
        return admission
    }

    // No JNI crossing on an ordinary PCM wake with an empty command mailbox.
    @Synchronized fun claim(): Ticket<B>? = if (state.get(1).toInt() == 0) null else ticket(step(CLAIM))
    @Synchronized fun begin(ticket: Ticket<B>) =
        tickets[ticket.slot] === ticket && step(BEGIN, ticket.slot) == 1

    private fun startMatching(filter: Int, matches: (B) -> Boolean): Ticket<B>? {
        var cursor = 0
        while (true) {
            val candidate = step(CANDIDATE, filter, cursor)
            if (candidate < 0) return null
            cursor = candidate ushr 8
            val ticket = checkNotNull(tickets[candidate and 255])
            if (matches(ticket.boundary)) {
                check(tickets[ticket.slot] === ticket && step(START_WAITING, ticket.slot) == 1)
                return ticket
            }
        }
    }

    @Synchronized fun beginStopBeforeBlockedRead(blocked: Ticket<B>, canUnblock: (B) -> Boolean): Ticket<B>? =
        if (tickets[blocked.slot] !== blocked) null else startMatching(-1 - blocked.slot, canUnblock)

    @Synchronized fun claimWaiting(kind: Kind, matches: (B) -> Boolean) = startMatching(kind.ordinal, matches)

    @Synchronized fun finish(ticket: Ticket<B>) {
        check(tickets[ticket.slot] === ticket && step(FINISH, ticket.slot) == 1)
        tickets[ticket.slot] = null
        ticket.release()
    }

    @Synchronized fun requestWriter() = Wake.entries[step(REQUEST_WRITER)]
    @Synchronized fun enterWriter() = step(ENTER_WRITER) == 1
    @Synchronized fun claimCleanup() = step(CLAIM_CLEANUP) == 1
    @Synchronized fun failDispatch() = step(FAIL) == 1
    @Synchronized fun claimRejection() = ticket(step(REJECT))

    /** Internal memory bookkeeping only; never execute command or receiver callbacks here. */
    @Synchronized fun retireWaitingBoundaries(retire: (B) -> Unit) {
        tickets.forEach { ticket ->
            when (ticket?.phase) {
                Phase.WAITING, Phase.CLAIMED -> retire(ticket.boundary)
                else -> Unit
            }
        }
    }

    @Synchronized fun hasFailed() = state.get(0).toInt() != 0
    @Synchronized fun hasPending() = state.get(1).toInt() != 0
    @Synchronized fun occupied() = state.get(2).toInt()
}
