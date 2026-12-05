package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import java.util.UUID

/** Main-thread request ownership for a host that retains one screen per live route. */
internal class NativeScreenRequests(private val routes: NativeRouteStack, restored: List<String>? = null) {
    enum class Kind { PICKER, PERMISSION }

    class Caller internal constructor(val route: String)

    class Request internal constructor(val key: String, val route: String, val kind: Kind, val code: Int)

    private val callers = mutableMapOf<String, Caller>()
    private val pending = mutableMapOf<String, Request>()

    init {
        val live = routes.snapshot()
        for (key in restored.orEmpty()) {
            val fields = key.split('/')
            if (fields.size != 5 || fields[0] != "native-request-v1" || fields[1] !in live) continue
            val kind = Kind.entries.find { it.name == fields[2] } ?: continue
            val code = fields[3].toIntOrNull() ?: continue
            val token = runCatching { UUID.fromString(fields[4]) }.getOrNull() ?: continue
            if (token.toString() == fields[4]) pending[key] = Request(key, fields[1], kind, code)
        }
    }

    fun caller(route: String): Caller {
        require(route in routes.snapshot())
        return callers.getOrPut(route) { Caller(route) }
    }

    fun begin(caller: Caller, kind: Kind, code: Int): Request {
        check(callers[caller.route] === caller && caller.route in routes.snapshot())
        val key = "native-request-v1/${caller.route}/${kind.name}/$code/${UUID.randomUUID()}"
        return Request(key, caller.route, kind, code).also { pending[key] = it }
    }

    fun snapshot() = ArrayList(pending.keys)
    fun isPending(key: String) = key in pending
    fun registrations() = pending.values.toList()

    /** A restored registration may replay synchronously, including during register(). */
    fun deliver(key: String, kind: Kind, receive: (route: String, code: Int) -> Unit): Boolean {
        val request = pending[key] ?: return false
        if (request.kind != kind) return false
        pending.remove(key)
        if (request.route !in routes.snapshot()) return false
        receive(request.route, request.code)
        return true
    }

    fun cancel(key: String) {
        pending.remove(key)
    }

    /** Call after every successful stack mutation, before closing or starting screens. */
    fun retireRemoved(): List<String> {
        val live = routes.snapshot()
        callers.keys.retainAll(live.toSet())
        val removed = pending.values.filter { it.route !in live }.map { it.key }
        removed.forEach(::cancel)
        return removed
    }
}
