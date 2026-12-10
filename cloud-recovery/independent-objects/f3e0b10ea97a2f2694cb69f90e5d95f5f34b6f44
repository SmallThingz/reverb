package app.smallthingz.reverb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Read each missing pass off the UI thread. A cancelled draft cannot publish samples or report storage failure. */
internal suspend fun readHomeRangeWaveform(
    initialCoarse: FloatArray?,
    readPass: (RangeWaveformPass, (Int, Float) -> Boolean) -> FloatArray,
    onSamples: (FloatArray, FloatArray) -> Unit,
    onFailure: (Exception) -> Unit,
) {
    var coarse = initialCoarse
    try {
        for (pass in RangeWaveformPass.entries) {
            if (pass == RangeWaveformPass.COARSE && coarse != null) continue
            val samples = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                context.ensureActive()
                readPass(pass) { _, _ -> context.ensureActive(); true }
            }
            currentCoroutineContext().ensureActive()
            if (pass == RangeWaveformPass.COARSE) coarse = samples
            onSamples(checkNotNull(coarse), samples)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // A blocking read or close may throw an IOException after the owning draft was retired.
        currentCoroutineContext().ensureActive()
        onFailure(failure)
    }
}
