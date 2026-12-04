package app.smallthingz.reverb

import android.content.Context
import android.os.CancellationSignal
import androidx.core.net.toUri
import java.io.Closeable
import java.io.FileDescriptor

internal data class InlinePlayerMediaSource(
    val descriptor: FileDescriptor,
    val owner: Closeable,
) : Closeable {
    override fun close() = owner.close()
}

internal fun openInlinePlayerMediaSource(
    context: Context,
    recording: RecordingEntity,
    cleanup: RecordingReadCleanup,
    cancellationSignal: CancellationSignal? = null,
): InlinePlayerMediaSource = when (recording.storageType) {
    RecordingStorageType.FILE -> {
        val stream = openVerifiedFileInputStream(recording, cleanup)
            ?: throw IllegalStateException("Recording changed on disk")
        InlinePlayerMediaSource(stream.fd, stream)
    }
    RecordingStorageType.DOCUMENT,
    RecordingStorageType.MEDIASTORE,
    -> {
        if (!recordingReadIdentityIsStable(recording) ||
            !recordingContentIdentityMatches(context, recording, cancellationSignal)
        ) {
            throw IllegalStateException("Recording changed in provider")
        }
        val descriptor = context.contentResolver.openFileDescriptor(recording.id.toUri(), "r", cancellationSignal)
            ?: throw IllegalStateException("Recording unavailable in provider")
        cleanup.open(descriptor) { opened ->
            cancellationSignal?.throwIfCanceled()
            if (!recordingContentIdentityMatches(context, recording, cancellationSignal) ||
                !providerDescriptorMatchesIdentity(recording.fileIdentity, opened.fileDescriptor)
            ) {
                throw IllegalStateException("Recording changed in provider while opening")
            }
            cancellationSignal?.throwIfCanceled()
            InlinePlayerMediaSource(opened.fileDescriptor, opened)
        }
    }
}

internal fun inlineShuttleFailureShouldResume(
    shuttleActive: Boolean,
    resumeAfterScrub: Boolean,
    lifecycleResumed: Boolean,
): Boolean = shuttleActive && resumeAfterScrub && lifecycleResumed

internal inline fun handleInlinePlaybackError(
    ownsPlaybackResources: Boolean,
    shouldReportFailure: Boolean,
    releaseResources: () -> Unit,
    reportFailure: () -> Unit,
) {
    if (!ownsPlaybackResources) return
    releaseResources()
    if (shouldReportFailure) reportFailure()
}

// MediaPlayer seeks are asynchronous. Serialize them so an older completion cannot
// start playback or expose its stale position to the trim-end monitor.
internal class InlinePlaybackSeekQueue {
    var pending: Boolean = false
        private set
    var resume: Boolean = false
    private var queuedPosition: Int? = null

    fun request(position: Int, resumePlayback: Boolean): Int? {
        resume = resumePlayback
        if (pending) {
            queuedPosition = position
            return null
        }
        pending = true
        return position
    }

    fun completed(): Int? {
        val next = queuedPosition
        queuedPosition = null
        if (next == null) pending = false
        return next
    }

    fun cancel() {
        pending = false
        queuedPosition = null
        resume = false
    }
}
