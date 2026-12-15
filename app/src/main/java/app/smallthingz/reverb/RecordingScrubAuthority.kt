package app.smallthingz.reverb

internal data class RecordingScrubKey(
    val generation: Long,
    val transportIntentRevision: Long,
    val retainedIdle: Boolean = false,
) {
    // The service sees this exact admission key before the registry installs its lease.
    private var registry: RecordingScrubAuthorities? = null

    fun bindRegistry(registry: RecordingScrubAuthorities) {
        this.registry = registry
    }

    val hasLiveLease: Boolean get() = registry?.ownsKey(this) == true
}

/** Implementations contain native quiet ownership only, never a row, controller or UI callback. */
internal interface RecordingScrubQuietHandle {
    fun retire()
    fun requestQuiet()
}

// Loaded once. The AudioTrack writer and playback tick never call JNI for
// gesture ownership; the selected native transition uses exact JVM identity.
private object ScrubLeasePolicy {
    private val table = PlaybackWire.scrubLeaseTable().also { check(it.size == 64) }
    const val ACTIVE = 1
    const val SUSPENDED = 2
    val initial get() = ACTIVE // initialize policy before this lease can reach a worker
    const val ATTACH = 0
    const val DETACH = 8
    const val ACK = 16
    const val REVOKE = 24
    const val INSTALL = 1
    const val REJECT = 2
    const val UNLINK = 3
    const val RETIRE = 4

    fun step(event: Int, phase: Int, matches: Boolean): Int =
        table[event or phase or matches.bit(4)].toInt()
    fun keepsPublishedKey(equal: Boolean): Boolean = table[32 + equal.bit(1)] != 0.toByte()
    fun keepsLiveKey(prepared: Boolean, retained: Boolean, generationMatches: Boolean, revisionMatches: Boolean): Boolean =
        table[40 + (prepared.bit(1) or retained.bit(2) or generationMatches.bit(4) or revisionMatches.bit(8))] != 0.toByte()
    fun keepsRetainedKey(retained: Boolean): Boolean = table[62 + retained.bit(1)] != 0.toByte()

    private fun Boolean.bit(mask: Int) = if (this) mask else 0
}

/** One ordinary gesture; its exact native registration may change during a bounded restart. */
internal class RecordingScrubAuthority internal constructor(
    val key: RecordingScrubKey,
    /** Preserve admission playback intent across gesture-induced suspension. */
    val resumePlayback: Boolean = false,
    val playbackAudioSessionId: Int? = null,
) {
    private val lock = Any()
    private var handle: RecordingScrubQuietHandle? = null
    @Volatile private var phase = ScrubLeasePolicy.initial

    val active get() = phase and ScrubLeasePolicy.ACTIVE != 0
    val playbackSuspended get() = phase and ScrubLeasePolicy.SUSPENDED != 0

    fun acknowledgePlaybackSuspended() { transition(ScrubLeasePolicy.ACK) }
    fun attach(next: RecordingScrubQuietHandle): Boolean = transition(ScrubLeasePolicy.ATTACH, next)
    fun detach(previous: RecordingScrubQuietHandle) { transition(ScrubLeasePolicy.DETACH, previous) }
    fun revoke() { transition(ScrubLeasePolicy.REVOKE) }

    private fun transition(event: Int, other: RecordingScrubQuietHandle? = null): Boolean {
        var quiet: RecordingScrubQuietHandle? = null
        val accepted = synchronized(lock) {
            val matches = handle === other || (event == ScrubLeasePolicy.ATTACH && handle == null)
            val previous = phase
            val plan = ScrubLeasePolicy.step(event, previous, matches)
            val next = plan and 3
            if (next != previous) phase = next
            when (plan ushr 2) {
                ScrubLeasePolicy.INSTALL -> handle = checkNotNull(other)
                ScrubLeasePolicy.REJECT -> {
                    quiet = checkNotNull(other).also(RecordingScrubQuietHandle::retire)
                    return@synchronized false
                }
                ScrubLeasePolicy.UNLINK -> handle = null
                ScrubLeasePolicy.RETIRE -> {
                    quiet = handle?.also(RecordingScrubQuietHandle::retire)
                    handle = null
                }
            }
            true
        }
        // The handle is retired under its monitor, but quiet may post/reenter.
        quiet?.requestQuiet()
        return accepted
    }
}

/** Main-owned registry. Worker-visible authority and registration synchronization live in the lease. */
internal class RecordingScrubAuthorities {
    private var current: RecordingScrubAuthority? = null

    fun acquire(
        key: RecordingScrubKey,
        resumePlayback: Boolean = false,
        playbackAudioSessionId: Int? = null,
    ): RecordingScrubAuthority {
        revoke()
        return RecordingScrubAuthority(key, resumePlayback, playbackAudioSessionId).also {
            current = it
            key.bindRegistry(this)
        }
    }

    fun published(key: RecordingScrubKey?) {
        if (!ScrubLeasePolicy.keepsPublishedKey(current?.key == key)) revoke()
    }

    /** The service publishes only live player keys, never retained-idle authority. */
    fun published(generation: Long, revision: Long, prepared: Boolean) {
        val key = current?.key ?: return
        if (!ScrubLeasePolicy.keepsLiveKey(prepared, key.retainedIdle, key.generation == generation,
                key.transportIntentRevision == revision)) revoke()
    }

    fun owns(authority: RecordingScrubAuthority): Boolean = current === authority && authority.active

    fun ownsKey(key: RecordingScrubKey): Boolean = current?.let { it.key === key && it.active } == true

    fun finish(authority: RecordingScrubAuthority) {
        if (current === authority) current = null
        authority.revoke()
    }

    /** Old service destruction must not revoke an independent retained-cursor reader. */
    fun retireServiceOwner() {
        if (!ScrubLeasePolicy.keepsRetainedKey(current?.key?.retainedIdle == true)) revoke()
    }

    fun revoke() {
        val retiring = current
        current = null
        retiring?.revoke()
    }
}
