package app.smallthingz.reverb

/** One drag owns one immutable buffer snapshot. Late acquisitions release their own snapshot. */
internal class NativeBlobAudition {
    private var token: Any? = null
    private var snapshot: ReverbService.TimelineSnapshot? = null
    private var transport: TimelineAudioPreviewController? = null
    private var latest = 0f
    private var lastTime = 0L
    private var speed = 0f

    fun seek(service: ReverbService, slot: ReverbService.BufferSlot, position: Float, time: Long) {
        val elapsed = time - lastTime
        speed = if (token != null && elapsed > 0) (position - latest) * 1000f / elapsed else 0f
        latest = position
        lastTime = time
        if (token != null) {
            snapshot?.let { transport?.updateShuttle(position * it.durationSeconds,
                (speed * it.durationSeconds).toFloat(), untilSeconds = it.durationSeconds) }
            return
        }
        val request = Any()
        token = request
        service.acquireTimelineSnapshot(slot) { result ->
            if (request !== token || result == null || result.durationSeconds <= 0.0) {
                closeCaptureSnapshotsBestEffort(result)
                return@acquireTimelineSnapshot
            }
            snapshot = result
            transport = TimelineAudioPreviewController().also {
                it.startShuttle(result, latest * result.durationSeconds, (speed * result.durationSeconds).toFloat())
            }
        }
    }

    fun cancel() {
        token = null
        transport?.close()
        transport = null
        closeCaptureSnapshotsBestEffort(snapshot)
        snapshot = null
    }
}
