package app.smallthingz.reverb

import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

private const val QUIET = 0
private const val PENDING = 1
private const val UNSAFE = 2

/** Rust owns proof counts and waiter admission. Tickets need no coordinator-side registry. */
internal class PreviewQuietCoordinator {
    internal class Ticket(private val issuer: Any) {
        private var phase = -1

        // Only the issuing monitor can advance this proof.
        fun advance(key: Any, ledger: Long, proof: Int): Long {
            if (key !== issuer) return ledger
            val next = ShuttlePcmNative.retirement(ledger, phase, proof)
            if (next != ledger) phase = proof
            return next
        }
    }

    private val lock = Any()
    private var ledger = 0L
    private val waiters = LinkedHashSet<CancellableContinuation<Boolean>>()
    private val verdict get() = ledger.toInt() and 3

    fun register(): Ticket = synchronized(lock) {
        val ticket = Ticket(lock)
        val next = ticket.advance(lock, ledger, PENDING)
        check(next != ledger)
        ledger = next
        ticket
    }

    fun quiet(ticket: Ticket) = transition(ticket, QUIET)
    fun failed(ticket: Ticket) = transition(ticket, UNSAFE)

    private fun transition(ticket: Ticket, proof: Int) {
        val quiet: Boolean
        val delivery = synchronized(lock) {
            val next = ticket.advance(lock, ledger, proof)
            if (next == ledger) return
            ledger = next
            if (verdict == PENDING || waiters.isEmpty()) return
            quiet = verdict == QUIET
            waiters.toList().also { waiters.clear() }
        }
        delivery.forEach { it.resume(quiet) }
    }

    /** False is terminal for this waiter. A later proof only admits future waiters. */
    suspend fun awaitQuiet(): Boolean = suspendCancellableCoroutine { waiter ->
        val result = synchronized(lock) {
            verdict.also { if (it == PENDING) waiters.add(waiter) }
        }
        if (result == PENDING) waiter.invokeOnCancellation { synchronized(lock) { waiters.remove(waiter) } }
        else waiter.resume(result == QUIET)
    }

    internal fun retiringCount(): Int = synchronized(lock) { (ledger ushr 33).toInt() }
}

internal val previewQuietCoordinator = PreviewQuietCoordinator()
