package app.smallthingz.reverb

import android.view.View
import androidx.lifecycle.LifecycleOwner

// Only the frozen renderer independently mounts this receipt through DisposableEffect.
internal fun CaptureServiceUiOwner.visualizationLease(
    recorderService: ReverbService?, lifecycleOwner: LifecycleOwner, view: View,
    visualizationCallback: ReverbService.VisualizationCallback, visualizerVisible: Boolean, clearFrames: () -> Unit,
) = CaptureUiReceipt(recorderService.takeIf { visualizerVisible }, lifecycleOwner.lifecycle, view,
    callback = visualizationCallback, clearFrames = clearFrames).also { it.install() }
