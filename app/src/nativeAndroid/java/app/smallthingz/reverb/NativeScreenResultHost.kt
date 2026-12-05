package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.IntentSenderRequest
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
    private val main = Handler(Looper.getMainLooper())
    private val completed = mutableListOf<() -> Unit>()
    private val unregisterCompleted = Runnable {
        completed.forEach { it() }
        completed.clear()
    }
    private var closed = false

    fun caller(route: String) = requests.caller(route)
    fun snapshot(): ArrayList<String> {
        flushCompleted()
        return requests.snapshot()
    }

    private fun flushCompleted() {
        main.removeCallbacks(unregisterCompleted)
        unregisterCompleted.run()
    }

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
                                receive: (NativeScreen, Int, O) -> Unit): ActivityResultLauncher<I> =
        registerOnce(request.key, contract) { result ->
            if (!closed) requests.deliver(request.key, request.kind) { route, code ->
                receive(owner(route), code, result)
            }
        }

    fun registerDeletionConsent(token: String, receive: (ActivityResult) -> Unit): ActivityResultLauncher<IntentSenderRequest> =
        registerOnce("recording_delete_$token", ActivityResultContracts.StartIntentSenderForResult(), receive)

    fun abandonDeletionConsent(token: String) = abandon("recording_delete_$token")

    private fun <I, O> registerOnce(key: String, contract: ActivityResultContract<I, O>,
                                    deliver: (O) -> Unit): ActivityResultLauncher<I> {
        var registering = true
        var replay: (() -> Unit)? = null
        val launcher = registry.register(key, contract) { result ->
            if (registering) {
                replay = {
                    // AndroidX 1.13 removes a parked raw result during register(), but leaves
                    // its launch marker. Typed dispatch consumes that marker before callback.
                    val finished = launchers.remove(key)
                    launchedCode(key)?.let { registry.dispatchResult(it, result) }
                    finished?.unregister()
                    deliver(result)
                }
            } else {
                val finished = launchers.remove(key)
                if (finished != null) {
                    // Raw dispatch removes the launch marker only after returning from here.
                    var inCallback = true
                    completed.add {
                        // A screen may synchronously save or close its host during delivery.
                        if (inCallback) launchedCode(key)?.let { registry.dispatchResult(it, result) }
                        finished.unregister()
                    }
                    if (completed.size == 1) main.post(unregisterCompleted)
                    deliver(result)
                    inCallback = false
                }
            }
        }
        launchers[key] = launcher
        registering = false
        replay?.invoke()
        return launcher
    }

    private fun launchedCode(key: String): Int? {
        val state = Bundle().also(registry::onSaveInstanceState)
        if (key !in state.getStringArrayList("KEY_COMPONENT_ACTIVITY_LAUNCHED_KEYS").orEmpty()) return null
        val index = state.getStringArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS")?.indexOf(key) ?: return null
        return state.getIntegerArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_RCS")?.getOrNull(index)
    }

    private fun abandon(key: String) {
        val launcher = launchers.remove(key) ?: return
        // Unregister alone preserves an in-flight request code. A late result would then
        // be parked for a caller that no longer exists, including across recreation.
        launchedCode(key)?.let { registry.dispatchResult(it, Activity.RESULT_CANCELED, null) }
        launcher.unregister()
    }

    fun retireRemoved() {
        requests.retireRemoved().forEach(::abandon)
    }

    override fun close() {
        closed = true
        flushCompleted()
        launchers.keys.toList().forEach(::abandon)
    }
}
