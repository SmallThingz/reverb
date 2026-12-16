package app.smallthingz.reverb

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Rust decisions indexed locally: no per-scan JNI, allocation, or native handle. */
internal object CatalogRefreshPolicy {
    const val ENQUEUE = 0
    const val TAKE = 1
    const val SPINNER_REQUEST = 2
    const val SPINNER_INVALIDATE = 3
    const val SPINNER_COMPLETE = 4
    const val MOVE_REQUEST = 5
    const val MOVE_STOP = 6
    const val MOVE_CURRENT = 7

    const val ACTIVE = 1
    const val EFFECT = 4
    private val plans = LibraryRouter.refreshPlans().also { check(it.size == 64) }

    fun plan(event: Int, facts: Int): Int = plans[event * 8 + facts].toInt()
    fun bit(value: Boolean, mask: Int = 1): Int = if (value) mask else 0
}

/**
 * Serializes Library refresh requests on their UI owner: one running scan and one latest request.
 * Calls and callbacks stay on the owner's dispatcher. Each action owns its normal failure reporting.
 * Dropping pending work never cancels a running scan, which may be completing durable recovery.
 */
internal class LibraryRefreshQueue(
    private val scope: CoroutineScope,
    private val canRefresh: () -> Boolean,
) {
    private var running = false
    private var pending: (suspend () -> Unit)? = null

    fun request(refresh: suspend () -> Unit) {
        val facts = CatalogRefreshPolicy.bit(scope.isActive && canRefresh()) or CatalogRefreshPolicy.bit(running, 2)
        val action = CatalogRefreshPolicy.plan(CatalogRefreshPolicy.ENQUEUE, facts)
        if (action == 0) return
        pending = refresh
        if (action == 1) return
        running = true
        // Enter the finally owner immediately, including when cancellation races admission.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (true) {
                    coroutineContext.ensureActive()
                    val open = CatalogRefreshPolicy.bit(canRefresh())
                    val next = pending
                    if (CatalogRefreshPolicy.plan(CatalogRefreshPolicy.TAKE,
                            open or CatalogRefreshPolicy.bit(next != null, 2)) == 0) break
                    pending = null
                    checkNotNull(next)()
                }
            } finally {
                val next = pending
                pending = null
                running = false
                // A cancelled attempt must not discard a newer request while its UI owner lives.
                // Owner cancellation or a hidden panel still rejects admission in request().
                if (next != null) request(next)
            }
        }
    }

    fun dropPending() {
        pending = null
    }
}

/** A newer refresh inherits the spinner; a non-refresh owner explicitly retires it. */
internal class LibraryRefreshGeneration(private val setRefreshing: (Boolean) -> Unit) {
    private var current = 0L

    private fun apply(event: Int, fact: Boolean = false): Long {
        val effects = CatalogRefreshPolicy.plan(event, CatalogRefreshPolicy.bit(fact))
        if (effects and 1 != 0) current++
        if (effects and 6 != 0) setRefreshing(effects and 2 != 0)
        return current
    }

    fun request(showSpinner: Boolean): Long = apply(CatalogRefreshPolicy.SPINNER_REQUEST, showSpinner)
    fun invalidate(): Long = apply(CatalogRefreshPolicy.SPINNER_INVALIDATE)
    fun isCurrent(generation: Long): Boolean = generation == current
    fun complete(generation: Long) { apply(CatalogRefreshPolicy.SPINNER_COMPLETE, isCurrent(generation)) }
}
