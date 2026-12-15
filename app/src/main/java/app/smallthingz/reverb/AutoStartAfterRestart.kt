package app.smallthingz.reverb

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal data class AutoStartChoice(
    val loaded: Boolean = false,
    val enabled: Boolean = false,
    val saving: Boolean = false,
    val permissionPending: Boolean = false,
    val unavailable: Boolean = false,
)
internal data class AutoStartChange(val revision: Long, val enabled: Boolean)
internal data class AutoStartWriteResult(val storedEnabled: Boolean?, val failure: Exception?)

internal fun writeAutoStartChoice(previousEnabled: Boolean, enabled: Boolean,
    commit: () -> Boolean, restore: () -> Boolean): AutoStartWriteResult {
    var restored = false
    return try {
        check(commitDurablePreferenceOrRestoreInMemory(commit, restoreInMemory = {
            check(restore()) { "Could not restore auto-start preference" }
            restored = true
        })) { "Could not save auto-start preference" }
        AutoStartWriteResult(enabled, null)
    } catch (error: Exception) {
        AutoStartWriteResult(if (restored) previousEnabled else null, error)
    }
}

/** Short control monitor only; preference IO never holds this admission boundary. */
internal class AutoStartPolicy {
    private var revision = 0L
    private val mutable = MutableStateFlow(AutoStartChoice())
    val state: StateFlow<AutoStartChoice> get() = mutable
    @Synchronized fun revision(): Long = revision
    private val AutoStartChoice.word get() = (if (loaded) 1 else 0) or (if (enabled) 2 else 0) or
        (if (saving) 4 else 0) or (if (permissionPending) 8 else 0) or (if (unavailable) 16 else 0)

    // Capture the receipt before publishing: a StateFlow observer can reenter.
    private fun transition(op: Int, enabled: Boolean? = false, expected: Long = revision): AutoStartChange? {
        val word = mutable.value.word or (if (revision == expected) 32 else 0) or
            when (enabled) { true -> 64; false -> 0; null -> 128 }
        val plan = LibraryRouter.route(0x53550000 + op, word)
        if (plan and 32 != 0) revision++
        val receipt = if (plan and 64 != 0) AutoStartChange(revision, plan and 2 != 0) else null
        if ((plan and 31) != (word and 31)) mutable.value = AutoStartChoice(
            plan and 1 != 0, plan and 2 != 0, plan and 4 != 0, plan and 8 != 0, plan and 16 != 0)
        return receipt
    }

    @Synchronized fun load(expected: Long, enabled: Boolean) { transition(0, enabled, expected) }
    @Synchronized fun request(enabled: Boolean) = checkNotNull(transition(1, enabled))
    @Synchronized fun requestPermission(): Long { transition(2); return revision }
    @Synchronized fun cancelPermission(expected: Long) { transition(3, expected = expected) }
    @Synchronized fun permissionReturned(expected: Long, granted: Boolean): AutoStartChange? =
        transition(if (granted) 4 else 3, expected = expected)
    @Synchronized fun current(change: AutoStartChange): Boolean = change.revision == revision
    @Synchronized fun complete(change: AutoStartChange, storedEnabled: Boolean?) {
        transition(5, storedEnabled, change.revision)
    }
    @Synchronized fun publishCommitted(enabled: Boolean) { transition(6, enabled) }
    @Synchronized fun markUnavailable() { transition(7) }
    @Synchronized fun admission(): Long? = revision.takeIf {
        LibraryRouter.route(0x53550008, mutable.value.word) != 0
    }
    @Synchronized fun currentAdmission(expected: Long): Boolean = admission() == expected
}

/** Explicit opt-in, absent/invalid defaults OFF; no capture intent is written here. */
internal object AutoStartAfterRestart {
    val policy = AutoStartPolicy()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun read(context: Context): Boolean =
        getRecorderPreferences(context).safeBoolean(PrefKey.AUTO_START_AFTER_RESTART, false)

    fun refresh(context: Context) {
        val app = context.applicationContext
        val revision = policy.revision()
        scope.launch {
            try { withRetentionPersistenceLock { policy.load(revision, read(app)) } }
            catch (error: Exception) { report(app, error) }
        }
    }

    /** Called on the boot worker, before any Activity launch is queued. */
    fun admission(context: Context): Long? = withRetentionPersistenceLock {
        val revision = policy.revision()
        policy.load(revision, read(context))
        policy.admission()
    }

    private fun report(context: Context, error: Exception) {
        AppFeedbackCenter.post(actionableErrorMessage(context,
            context.getString(R.string.auto_start_save_failed), error), FeedbackTone.ERROR)
    }
}
