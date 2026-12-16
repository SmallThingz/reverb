package app.smallthingz.reverb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * UI-owned destination observations: one admitted scan and one latest pending target.
 * The volatile request stamp is read only for admission on the repository IO dispatcher.
 * Once admitted, recovery keeps its original target and runs to completion.
 */
internal class SettingsMoveAvailabilityOwner(
    private val scope: CoroutineScope,
    private val scan: suspend (target: String, mayStart: () -> Boolean) -> Boolean,
    private val publish: (Boolean) -> Unit,
) {
    @Volatile private var generation = 0L
    @Volatile private var phase = 0
    private var lastTarget: String? = null
    private var lastRevision = 0
    private val queue = LibraryRefreshQueue(scope) { phase == CatalogRefreshPolicy.ACTIVE }

    fun request(target: String, revision: Int) {
        val facts = phase or CatalogRefreshPolicy.bit(lastTarget == target && lastRevision == revision, 4)
        val plan = CatalogRefreshPolicy.plan(CatalogRefreshPolicy.MOVE_REQUEST, facts)
        if (plan == 0) return
        phase = plan and 3
        lastTarget = target
        lastRevision = revision
        val submitted = ++generation
        publish(false)
        // The UI callback may synchronously replace or retire this target.
        // Do not let an outer request overwrite the nested owner's pending slot.
        if (!isCurrent(submitted)) return
        queue.request {
            val result = try {
                // Disposal may retire UI/pending ownership, but cannot interrupt an admitted
                // repository recovery or strand its exact-target catalog transaction.
                withContext(NonCancellable) {
                    scan(target) { isCurrent(submitted) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (isCurrent(submitted)) publish(result)
        }
    }

    fun hide() = stop(close = false)
    fun close() = stop(close = true)

    private fun stop(close: Boolean) {
        val next = CatalogRefreshPolicy.plan(CatalogRefreshPolicy.MOVE_STOP, phase or CatalogRefreshPolicy.bit(close, 4))
        phase = next and 3
        generation++
        lastTarget = null
        lastRevision = 0
        queue.dropPending()
        if (next and CatalogRefreshPolicy.EFFECT != 0) publish(false)
    }

    private fun isCurrent(submitted: Long): Boolean =
        CatalogRefreshPolicy.plan(CatalogRefreshPolicy.MOVE_CURRENT,
            phase or CatalogRefreshPolicy.bit(scope.isActive && generation == submitted, 4)) != 0
}

/** Check after acquiring the shared mutex; a request can become stale while waiting for it. */
internal suspend fun withMoveAvailabilityAdmission(
    mutex: Mutex,
    mayStart: () -> Boolean,
    scan: suspend () -> Boolean,
): Boolean = mutex.withLock {
    if (!mayStart()) false else scan()
}
