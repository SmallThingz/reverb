package app.smallthingz.reverb

import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference

/** One boot helper or reminder attempt owns this proof. Close revokes queued delivery. */
internal class BootCaptureConfirmation(
    private val afterNanos: Long,
    remainingPolicyOpenings: Int? = null,
    callback: () -> Unit,
) : Closeable {
    private val callback = AtomicReference<(() -> Unit)?>(callback)
    // The PCM writer owns policy proof and query admission. The worker only samples Android.
    private val proof = longArrayOf(Long.MIN_VALUE, 0, 0, 0, remainingPolicyOpenings?.toLong() ?: -1L)
    var commandGeneration = Long.MIN_VALUE
        private set
    var continuityGeneration = Long.MIN_VALUE
        private set

    val active: Boolean get() = callback.get() != null

    fun arm(command: Long, continuity: Long) {
        commandGeneration = command
        continuityGeneration = continuity
    }

    fun accepts(command: Long, continuity: Long, readEndedAtNanos: Long, byteCount: Int): Boolean =
        active && CapturePolicy.bootPacket(command, commandGeneration, continuity, continuityGeneration,
            readEndedAtNanos, afterNanos, byteCount)

    fun requestPolicyRecheck() {
        CapturePolicy.bootQuery(proof, RECHECK, 0, 0, 0)
    }

    fun checkMicrophonePolicy(
        inputEpoch: Long,
        readStartedAtNanos: Long,
        postToWriter: (() -> Unit) -> Boolean,
        sample: () -> Boolean?,
        confirmed: () -> Unit,
    ) {
        if (!active || !CapturePolicy.bootQuery(proof, OPEN, inputEpoch, readStartedAtNanos, System.nanoTime())) return
        try {
            executeCaptureInputPolicyQuery {
                if (!active) return@executeCaptureInputPolicyQuery
                val unsilenced = sample() == false
                val observedAtNanos = System.nanoTime()
                if (!active) return@executeCaptureInputPolicyQuery
                if (!postToWriter {
                    val answer = if (unsilenced) UNSILENCED else FAILED
                    if (active && CapturePolicy.bootQuery(proof, answer, 0, 0, observedAtNanos)) confirmed()
                }) close()
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            CapturePolicy.bootQuery(proof, FAILED, 0, 0, 0)
        }
    }

    fun deliver(current: Boolean) {
        val receiver = callback.getAndSet(null)
        if (current) receiver?.invoke()
    }

    override fun close() { callback.set(null) }

    private companion object {
        const val OPEN = 0
        const val UNSILENCED = 1
        const val FAILED = 2
        const val RECHECK = 3
    }
}
