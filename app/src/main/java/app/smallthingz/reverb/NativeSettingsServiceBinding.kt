package app.smallthingz.reverb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/** The released Settings read-style service lease. It never starts capture or creates a Service. */
internal class NativeSettingsServiceBinding(
    private val context: Context,
    private val lifecycle: Lifecycle,
) : AutoCloseable {
    var service: ReverbService? = null
        private set
    // settings_subscriptions: active | saving << 1, or terminal 4.
    private var key = 0
    private var readEffect = 0
    private var boundConnection: ServiceConnection? = null
    private val observer = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> step(5)
            Lifecycle.Event.ON_STOP -> step(6)
            else -> Unit
        }
    }

    init { lifecycle.addObserver(observer) }

    /** Run the service effect now; the owner applies the read effect after Move refresh. */
    fun bind(active: Boolean, persisting: Boolean) {
        val next = (if (active) 1 else 0) or (if (persisting) 2 else 0)
        if (next != key) step(next)
    }

    // The newest effect wins if Android synchronously reenters the draft during bind.
    fun takeReadEffect() = readEffect.also { if (it != 0) readEffect = 0 }

    private fun step(event: Int) {
        val plan = LibraryRouter.route(0x53540005, key or (event shl 3) or
            (if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) 64 else 0) or
            (if (boundConnection != null) 128 else 0))
        key = plan and 7
        if (plan >= 32) readEffect = plan ushr 5
        if (event == 4) lifecycle.removeObserver(observer)
        if (plan and 8 != 0) {
            val current = checkNotNull(boundConnection)
            boundConnection = null
            service = null
            runCatching { context.unbindService(current) }
        }
        if (plan and 16 != 0) connect()
    }

    private fun connect() {
        // A fresh object per attempt is the generation token. Retire it before unbind.
        val candidate = object : ServiceConnection {
            override fun onServiceConnected(className: ComponentName, binder: IBinder) {
                if (boundConnection !== this) return
                service = (binder as? ReverbService.BackgroundRecorderBinder)?.service
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (boundConnection !== this) return
                service = null
            }
        }
        boundConnection = candidate
        val bound = runCatching {
            context.bindService(Intent(context, ReverbService::class.java), candidate, 0)
        }.getOrDefault(false)
        if (!bound && boundConnection === candidate) {
            boundConnection = null
            service = null
        }
    }

    override fun close() {
        if (key != 4) step(4)
    }
}
