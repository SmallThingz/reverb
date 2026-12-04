package app.smallthingz.reverb

import androidx.annotation.Keep
import java.nio.ByteBuffer

@Keep
internal object NativeLibraryRaster {
    external fun create(): Long
    external fun release(handle: Long)
    external fun waveform(handle: Long, coarse: FloatArray, detail: FloatArray)
    external fun bind(handle: Long, duration: Int, start: Int, end: Int, transport: Long, epoch: Long,
                      position: Int, sampledAt: Long, playing: Boolean, lower: Int, upper: Int)
    external fun draw(handle: Long, buffer: ByteBuffer, width: Int, height: Int, density: Float, now: Long,
                      ink: Int, accent: Int): Boolean
}
