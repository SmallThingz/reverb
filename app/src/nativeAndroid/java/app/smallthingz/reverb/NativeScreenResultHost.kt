package app.smallthingz.reverb

import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import app.smallthingz.reverb.NativeScreenRequests.Caller
import app.smallthingz.reverb.NativeScreenRequests.Kind
import app.smallthingz.reverb.NativeScreenRequests.Request

/** Assign this host before calling restoreRegistrations(): registration can synchronously replay. */
internal class NativeScreenResultHost(
    private val registry: ActivityResultRegistry,
    routes: NativeRouteStack,
    restored: List<String>?,
    private val owner: (String) -> NativeScreen,
) : AutoCloseable {
    private val requests = NativeScreenRequests(routes, restored)
    private val launchers = mutableMapOf<String, ActivityResultLauncher<*>>()
    private var closed = false

    fun caller(route: String) = requests.caller(route)
    fun snapshot() = requests.snapshot()

    fun restoreRegistrations() {
        for (request in requests.registrations()) {
            if (closed || !requests.isPending(request.key) || request.key in launchers) continue
            when (request.kind) {
                Kind.PICKER -> picker(request)
                Kind.PERMISSION -> permissions(request)
            }
        }
    }

    fun launchPicker(caller: Caller, code: Int, intent: Intent) =
        launch(caller, Kind.PICKER, code, intent, ::picker)

    fun requestPermissions(caller: Caller, code: Int, names: Array<String>) =
        launch(caller, Kind.PERMISSION, code, names, ::permissions)

    private fun <I> launch(caller: Caller, kind: Kind, code: Int, input: I,
                           register: (Request) -> ActivityResultLauncher<I>) {
        check(!closed)
        val request = requests.begin(caller, kind, code)
        try {
            register(request).launch(input)
        } catch (error: Exception) {
            requests.cancel(request.key)
            launchers.remove(request.key)?.unregister()
            throw error
        }
    }

    private fun picker(request: Request) =
        register(request, ActivityResultContracts.StartActivityForResult()) { screen, code, result ->
            screen.activityResult(code, result.resultCode, result.data)
        }

    private fun permissions(request: Request) =
        register(request, ActivityResultContracts.RequestMultiplePermissions()) { screen, code, result ->
            val names = result.keys.toTypedArray()
            val grants = IntArray(names.size) { index ->
                if (result.getValue(names[index])) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            }
            screen.permissionsResult(code, names, grants)
        }

    private fun <I, O> register(request: Request, contract: ActivityResultContract<I, O>,
                                receive: (NativeScreen, Int, O) -> Unit): ActivityResultLauncher<I> {
        val launcher = registry.register(request.key, contract) { result ->
            if (!closed) requests.deliver(request.key, request.kind) { route, code ->
                launchers.remove(request.key)?.unregister()
                receive(owner(route), code, result)
            }
        }
        if (!closed && requests.isPending(request.key)) launchers[request.key] = launcher
        else launcher.unregister()
        return launcher
    }

    fun retireRemoved() {
        requests.retireRemoved().forEach { launchers.remove(it)?.unregister() }
    }

    override fun close() {
        closed = true
        launchers.values.forEach { it.unregister() }
        launchers.clear()
    }
}
