package app.smallthingz.reverb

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
    val previewPlaying: Boolean
    val prepared: Boolean
    val loadingWaveform: Boolean
    val touchedPosition: Boolean
    val selectedStart: Int
    val selectedEnd: Int
    fun loadWaveform(recording: RecordingEntity)
    fun playback(state: RecordingPlaybackState)
    fun trim()
    fun restoreTrim(from: Int, until: Int)
    fun leaveTrim()
    fun seek(millis: Int)
    fun interval(lower: Int, upper: Int)
    fun stopPreview()
    fun togglePreview()
}
