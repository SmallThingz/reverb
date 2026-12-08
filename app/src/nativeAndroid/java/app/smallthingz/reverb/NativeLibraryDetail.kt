package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import android.view.View

/** One expanded row owns its view, cancellable waveform read and bounded audio preview. */
internal interface NativeLibraryDetail : AutoCloseable {
    val id: String
    val view: View
    val duration: Int
    val start: Int
    val end: Int
    val cursor: Int
    val trimming: Boolean
    /** True for Start, false for End, null when no trim endpoint is published. */
    val trimActiveStart: Boolean? get() = null
    val readoutPreparing: Boolean
    val previewPlaying: Boolean
    val prepared: Boolean
    val loadingWaveform: Boolean
    val touchedPosition: Boolean
    val selectedStart: Int
    val selectedEnd: Int
    val gestureActive: Boolean
    fun selectBoundary(isStart: Boolean): Boolean
    fun boundary(isStart: Boolean, millis: Int)
    val fineSeekKey: Any
    fun beginFineSeek(initialRate: Float, admitted: () -> Boolean = { true }): NativeFineSeekGesture?
    fun cancelFineSeek()
    fun loadWaveform(recording: RecordingEntity)
    fun loadWaveform(recording: RecordingEntity, automatic: Boolean) = loadWaveform(recording)
    fun revokeWaveform() {}
    /** Withdraw an automatic read only while the worker has yet to claim its decoder. */
    fun revokeQueuedWaveform(beforeRevoke: () -> Unit) {}
    fun setResumed(resumed: Boolean)
    fun playback(state: RecordingPlaybackState)
    fun trim()
    fun restoreTrim(from: Int, until: Int)
    fun leaveTrim()
    fun seek(millis: Int)
    fun interval(lower: Int, upper: Int)
    fun stopPreview()
    fun togglePreview()
}
