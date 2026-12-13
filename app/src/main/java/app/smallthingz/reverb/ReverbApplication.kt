package app.smallthingz.reverb

import android.app.Application
import android.content.res.Configuration
import android.os.LocaleList
import android.os.Process
import android.util.Log
import kotlin.system.exitProcess
import smallthingz.ui.graphics.NoiseUiLifecycle

class ReverbApplication : Application() {
    private var notificationChannelLocales: LocaleList? = null

    // One main-thread-created token for this Application/process; never an Activity owner.
    internal var displayNightObserver: smallthingz.ui.components.NativeDisplayNightObserver? = null
        private set

    override fun onCreate() {
        super.onCreate()
        installUnexpectedErrorHandler()
        NoiseUiLifecycle.install(this) { it is MainActivity }
        try {
            displayNightObserver = smallthingz.ui.components.NativeDisplayNightObserver.create(this)
        } catch (error: RuntimeException) {
            // Reconciliation clears any old forced mirror when independence is unavailable.
            Log.w("ReverbTheme", "Independent display night observation unavailable", error)
        }
        notificationChannelLocales = resources.configuration.locales
        ReverbNotificationChannels.refreshExisting(this)
        QuickSaveTileOptions.refresh(this)
        Thread({
            setRecoveryPriority()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S_V2) {
                // Serialize startup repair with accepted saves so an older read cannot win.
                try {
                    withRetentionPersistenceLock { applyLaunchThemeMode(this, getConfiguredThemeMode(this)) }
                } catch (failure: Throwable) {
                    Log.w("ReverbTheme", "Unable to reconcile starting-window theme", failure)
                }
            }
            try {
                DurableSaveCoordinator.get(this).hydrateStartup()
            } catch (failure: Throwable) {
                Log.e("ReverbApplication", "Unable to recover pending saves", failure)
            }
        }, "reverb-save-recovery").apply { isDaemon = true }.start()
        Thread(
            {
                setRecoveryPriority()
                var capture = startupCapture(this, RecordingMarkerWire.PROVE)
                var pending = false
                var pass = 0
                while (true) {
                    val plan = try {
                        RecordingMarkerWire.startupPass(pass++, capture, pending)
                    } catch (failure: LinkageError) {
                        Log.e("ReverbApplication", "Incident retry planner unavailable", failure)
                        break
                    }
                    if (plan == 0) break
                    val delay = plan ushr 8
                    if (delay != 0) Thread.sleep(delay.toLong())
                    capture = startupCapture(this, plan)
                    pending = try {
                        RecordingIncidentStore.recoverUnexpectedProcessExitAndMarkCurrent(this)
                    } catch (failure: Throwable) {
                        if (plan and RecordingMarkerWire.FINAL != 0) {
                            Log.e("ReverbApplication", "Unable to recover prior app-process incident", failure)
                        }
                        true
                    }
                }
            },
            "reverb-incident-recovery",
        ).apply { isDaemon = true }.start()
    }

    private fun setRecoveryPriority() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
        catch (_: Throwable) { /* Priority is advisory; always run recovery. */ }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        DurablePcmPins.trimSourcePathCache()
        PersistentAudioChunkStore.trimChunkHeaderCache()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        DurablePcmPins.trimSourcePathCache()
        PersistentAudioChunkStore.trimChunkHeaderCache()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val locales = resources.configuration.locales
        if (locales == notificationChannelLocales) return
        notificationChannelLocales = locales
        ReverbNotificationChannels.refreshExisting(this)
    }

    private fun installUnexpectedErrorHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                RecordingIncidentStore.recordUnexpectedError(
                    context = this,
                    source = "Uncaught exception on ${thread.name}",
                    error = error,
                )
            } catch (recordingFailure: Throwable) {
                Log.e("ReverbApplication", "Unable to persist uncaught-exception incident", recordingFailure)
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, error)
                } else {
                    Process.killProcess(Process.myPid())
                    exitProcess(10)
                }
            }
        }
    }
}
