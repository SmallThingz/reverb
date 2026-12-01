package app.smallthingz.reverb

import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

/** Platform encoder boundary for one 256-frame, mono 8 kHz silence block. The real
 * writer emits the container, compression comment, provisional/final length and MD5.
 * STREAMINFO and the constant subframe below are ffmpeg FLAC output for those samples.
 */
@Implements(MediaCodec::class)
class InterruptedFlacCodecShadow {
    companion object {
        val frame = "fff884080082000000c468".hexToByteArray()
        private val streamInfo = "0240024000000000049501f400f00000000000000000000000000000000000000000".hexToByteArray()

        @JvmStatic @Implementation fun createEncoderByType(type: String): MediaCodec {
            check(type == MediaFormat.MIMETYPE_AUDIO_FLAC)
            return Shadow.newInstanceOf(MediaCodec::class.java)
        }
    }

    private val input = ByteBuffer.allocate(512)
    private var submittedBytes = 0
    private val pending = ArrayDeque<Pair<ByteArray, Int>>()
    private var active: Pair<ByteArray, Int>? = null

    @Implementation fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        check(surface == null && crypto == null && flags == MediaCodec.CONFIGURE_FLAG_ENCODE)
        check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == 8000 && format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
    }
    @Implementation fun start() { pending.add(streamInfo to MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
    @Implementation fun dequeueInputBuffer(timeoutUs: Long): Int = 0
    @Implementation fun getInputBuffer(index: Int): ByteBuffer = input
    @Implementation fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        check(index == 0 && offset == 0)
        if (flags == MediaCodec.BUFFER_FLAG_END_OF_STREAM) {
            check(size == 0 && submittedBytes == 512)
            pending.add(byteArrayOf() to flags)
        } else {
            check(size in 1..(512 - submittedBytes))
            check((0 until size).all { input.get(it) == 0.toByte() })
            submittedBytes += size
            if (submittedBytes == 512) pending.add(frame to 0)
        }
    }
    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        check(active == null)
        val next = pending.removeFirstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
        active = next
        info.set(0, next.first.size, 0L, next.second)
        return 0
    }
    @Implementation fun getOutputBuffer(index: Int): ByteBuffer = ByteBuffer.wrap(requireNotNull(active).first)
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) { active = null }
    @Implementation fun release() = Unit
}
