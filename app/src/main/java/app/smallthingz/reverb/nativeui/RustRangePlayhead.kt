package app.smallthingz.reverb.nativeui

import androidx.annotation.Keep
import smallthingz.ui.common.PlaybackPositionAnchor

@Keep
private object RangePlayheadJni {
    init { System.loadLibrary("reverb_range_playhead_jni") }
    @JvmStatic external fun open(): Long
    @JvmStatic external fun close(handle: Long)
    @JvmStatic external fun bind(handle: Long, duration: Float, snapshotReady: Boolean, interactionReady: Boolean,
        hasAnchor: Boolean, identity: Long, epoch: Long, position: Int, sampledAt: Long, playing: Boolean,
        start: Int, end: Int)
    @JvmStatic external fun lineAt(handle: Long, now: Long, width: Int, height: Int, density: Float,
        markerColor: Int, output: IntArray): Boolean
    @JvmStatic external fun needsFrameAt(handle: Long, now: Long, visible: Boolean): Boolean
}

/** Each screen owns one model. Synchronization covers every borrow of its opaque pointer and disposal. */
internal class RustRangePlayhead : AutoCloseable {
    private var handle = 0L
    private var closed = false
    private var lastIdentity: Any? = null
    private var sequence = 0L

    @Synchronized
    fun bind(duration: Float, snapshotReady: Boolean, interactionReady: Boolean, anchor: PlaybackPositionAnchor?) {
        if (closed) return
        val ready = snapshotReady && interactionReady && anchor != null
        if (handle == 0L) {
            if (!ready) return
            handle = RangePlayheadJni.open()
        }
        // The display clock compares immutable tokens by equality. An unready sample does not
        // change the identity against which the model orders the next ready sample.
        if (ready && lastIdentity != anchor.transportIdentity) {
            lastIdentity = anchor.transportIdentity
            sequence++
        }
        RangePlayheadJni.bind(handle, duration, snapshotReady, interactionReady, anchor != null, sequence,
            anchor?.epoch ?: 0, anchor?.positionMillis ?: 0, anchor?.sampledAtElapsedRealtimeMillis ?: 0,
            anchor?.playing == true, anchor?.startMillis ?: 0, anchor?.endMillis ?: 0)
    }

    @Synchronized
    fun lineAt(now: Long, width: Int, height: Int, density: Float, marker: Int, output: IntArray): Boolean =
        handle != 0L && RangePlayheadJni.lineAt(handle, now, width, height, density, marker, output)

    @Synchronized
    fun needsFrameAt(now: Long, visible: Boolean): Boolean =
        handle != 0L && RangePlayheadJni.needsFrameAt(handle, now, visible)

    @Synchronized
    override fun close() {
        closed = true
        if (handle != 0L) RangePlayheadJni.close(handle)
        handle = 0L
        lastIdentity = null
    }
}
