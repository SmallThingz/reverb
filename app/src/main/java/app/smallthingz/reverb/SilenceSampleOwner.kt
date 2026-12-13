package app.smallthingz.reverb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder

/** Explicit sampling owns a short bind even when the ordinary Settings bind found no stopped service. */
internal class SilenceSampleOwner(
    context: Context,
    private val expectedInput: SilenceCalibrationInput? = null,
    override val request: SilenceSampleRequest = SilenceSampleRequest(),
) : SilenceSampler, ServiceConnection {
    private val context = context.applicationContext
    private var phase = 0

    // sample_window::BINDING owns the lease. Commit it before any reentrant Android effect.
    private fun step(event: Int): Boolean {
        val plan = request.bindingPlan(event, phase)
        phase = plan and 3
        if (plan and 8 != 0) request.failIfRunning(context.getString(R.string.failure_sampling_connection))
        if (plan and 16 != 0) {
            try { context.unbindService(this) }
            catch (error: RuntimeException) {
                AppFeedbackCenter.post(actionableErrorMessage(context, context.getString(R.string.silence_sample_failed), error), FeedbackTone.ERROR)
                android.util.Log.w("SilenceSample", "Unable to release sampling binding", error)
            }
        }
        return plan and 4 != 0
    }

    override fun start() {
        check(step(0))
        val bound = try {
            context.bindService(Intent(context, ReverbService::class.java), this, Context.BIND_AUTO_CREATE)
        } catch (error: RuntimeException) {
            step(2)
            request.fail(context.getString(R.string.silence_sample_failed), error)
            return
        }
        step(if (bound) 1 else 2)
        if (!bound) request.fail(context.getString(R.string.failure_sampling_connection))
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (!step(3) || !request.running()) return
        val service = (binder as? ReverbService.BackgroundRecorderBinder)?.service ?: return onServiceDisconnected(name)
        // The audio queue owns initialization and requested/operational configuration.
        service.sampleSilence(request, expectedInput)
    }

    override fun onServiceDisconnected(name: ComponentName) { step(4) }
    override fun onNullBinding(name: ComponentName) { step(5) }
    override fun onBindingDied(name: ComponentName) { step(5) }
    fun release() { step(6) }
    override fun close() { request.cancel(); release() }
}
