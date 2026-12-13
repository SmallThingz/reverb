package app.smallthingz.reverb

internal object CapturePolicy {
    init { System.loadLibrary("reverb_file_move") }

    external fun readBytes(rate: Int, frame: Int, capacity: Int, visual: Boolean, foreground: Boolean): Int
    external fun bufferBytes(minimum: Int): Int
    external fun supports(flac: Boolean, pcm16: Boolean, rate: Int, channels: Int): Boolean
    const val MANUAL = 0
    const val AVAILABLE = 1
    const val STARTUP = 2
    external fun slot(mode: Int, preferred: Int, enabled: Boolean, full: Boolean, looping: Boolean): Int
    external fun tap(requested: Int, listening: Boolean, active: Int, enabled: Boolean, full: Boolean, looping: Boolean): Int
    external fun settingsPlan(
        known: Boolean, oldRate: Int, oldFormat: Int, oldSource: Int, oldChannels: Int, oldRoute: Int,
        rate: Int, format: Int, source: Int, channels: Int, route: Int,
    ): Int
    external fun resumeLoop(
        size: Boolean, loopSeconds: Long, loopBytes: Long, oneSeconds: Long, oneBytes: Long, frameBytes: Int,
        looping: Boolean, one: Boolean, hold: Boolean, gate: Boolean, recording: Boolean, unchanged: Boolean,
    ): Boolean
    const val LIVE = 2
    const val DRAIN = 1
    external fun ingress(destroying: Boolean, listening: Boolean, authority: Boolean, enabled: Boolean, blocked: Boolean): Int
    external fun adoptReader(requested: Long, current: Long, listening: Boolean, running: Boolean): Int
    external fun nextRestart(attempts: Int): Int
    external fun replacementConsumed(bytes: Int, sameInput: Boolean, epoch: Long, release: Long,
        continuity: Long, packet: Long, interrupted: Long): Boolean
    external fun drainCurrent(continuity: Long, currentContinuity: Long, command: Long, currentCommand: Long,
        release: Long, currentRelease: Long, owned: Boolean, listening: Boolean, enabled: Boolean): Boolean
    external fun drainOverflow(authority: Boolean, owned: Boolean, epoch: Long, interrupted: Long,
        command: Long, currentCommand: Long, release: Long, currentRelease: Long, enabled: Boolean): Boolean
    external fun syncDue(destroying: Boolean, listening: Boolean, attached: Boolean, previous: Long, now: Long): Boolean
    const val DROP_FOREGROUND = 1
    const val RESTORE_MIC = 2
    external fun restoreForeground(exportEnded: Boolean, timedOut: Boolean, listening: Boolean, enabled: Boolean, blocked: Boolean): Int
    external fun retryAfterFailure(state: Int, foreground: Boolean): Int
    external fun automaticStop(destroying: Boolean, requested: Long, current: Long, listening: Boolean): Boolean
    external fun stopDisposition(intent: Boolean, incident: Boolean): Int
    external fun lifetimeTable(): ByteArray
    external fun recordingTiles(): ByteArray
    external fun foregroundTable(): ByteArray
    external fun retentionTransition(state: LongArray, event: Int, id: Long, flag: Boolean): Int
    external fun order(rates: IntArray, preference: Int): Int
}

// One reader per installed input. Cache only policy inputs, never the visualization epoch
// or admission result: ownership is still checked afresh on every reservation.
internal class CaptureCadence(private val frame: Int, private val capacity: Int) {
    private var rate = 0
    private var visual = false
    private var foreground = false
    private var bytes = 0

    fun requested(sampleRate: Int, visualizationActive: Boolean, appUiForeground: Boolean): Int {
        if (bytes == 0 || rate != sampleRate || visual != visualizationActive || foreground != appUiForeground) {
            bytes = captureReadByteCount(sampleRate, frame, capacity, visualizationActive, appUiForeground)
            rate = sampleRate
            visual = visualizationActive
            foreground = appUiForeground
        }
        return bytes
    }
}

internal fun captureReadByteCount(
    sampleRate: Int,
    frameBytes: Int,
    capacityBytes: Int,
    visualizationActive: Boolean,
    appUiForeground: Boolean,
): Int = CapturePolicy.readBytes(sampleRate, frameBytes, capacityBytes, visualizationActive, appUiForeground)
