package app.smallthingz.reverb

internal object ConsentWire {
    init { System.loadLibrary("reverb_file_move") }
    external fun advance(phase: Int, event: Int, matches: Boolean): Int
}

/** Process-only requests never restore destructive authority after process death. */
internal class RecordingDeletionConsentState<T>(private val token: (T) -> String) {
    private val queued = linkedMapOf<String, T>()
    private var active: String? = null
    private var phase = 0
    private var prompt: String? = null

    private fun advance(event: Int, matches: Boolean): Boolean {
        val next = ConsentWire.advance(phase, event, matches)
        if (next < 0) return false
        phase = next
        return true
    }

    @Synchronized fun offer(value: T) { queued.putIfAbsent(token(value), value) }

    @Synchronized fun anyRequest(matches: (T) -> Boolean): Boolean = queued.values.any(matches)

    @Synchronized fun findRequest(matches: (T) -> Boolean): T? = queued.values.firstOrNull(matches)

    /** A queued request owns no factory, prompt or retry yet. */
    @Synchronized fun removeQueued(expectedToken: String): T? =
        if (active == expectedToken) null else queued.remove(expectedToken)

    @Synchronized fun claim(): T? {
        if (active != null) return null
        val slot = queued.values.firstOrNull() ?: return null
        val key = token(slot)
        if (!advance(0, active == null)) return null
        active = key
        return slot
    }

    /** Only the active batch may call this factory; queued API30 batches have no sender yet. */
    fun <R : Any> createRequest(batchToken: String, factory: () -> R): R? {
        synchronized(this) { if (!advance(1, active == batchToken)) return null }
        return factory()
    }

    @Synchronized fun publishPrompt(batchToken: String, promptToken: String): Boolean {
        if (!advance(2, active == batchToken)) return false
        prompt = promptToken
        return true
    }

    @Synchronized fun claimPrompt(): String? = if (advance(3, prompt != null)) prompt else null

    @Synchronized fun finish(expectedToken: String): T? =
        if (advance(4, prompt == expectedToken)) active?.let { queued[it] } else null

    @Synchronized fun continueBatch(batchToken: String): Boolean {
        if (!advance(5, active == batchToken)) return false
        prompt = null
        return true
    }

    /** Keep playback held and later senders blocked until the journal and feedback settle. */
    @Synchronized fun beginSettlement(batchToken: String): Boolean = advance(6, active == batchToken)

    @Synchronized fun complete(batchToken: String): T? {
        if (!advance(7, active == batchToken)) return null
        active = null
        prompt = null
        return queued.remove(batchToken)
    }

    @Synchronized fun contains(expectedToken: String): Boolean = advance(8, prompt == expectedToken)
}
