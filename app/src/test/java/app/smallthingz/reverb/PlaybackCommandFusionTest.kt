package app.smallthingz.reverb

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PlaybackCommandFusionTest {
    @Test fun commandsPreserveAllTransportWordsIncludingQueuedSeeksAndWrappingClocks() {
        val baseline = RecordingPlaybackOwnership()
        val current = RecordingPlaybackOwnership()
        for (flags in 0L..8191L) {
            for (command in 0..2) {
                val seed = baseline.seeks.transport
                seed[0] = flags
                seed[1] = 17L
                seed[2] = Long.MAX_VALUE
                seed[3] = -1L
                seed[4] = Long.MAX_VALUE
                seed[5] = 300L
                seed[6] = 1000L
                seed.copyInto(current.seeks.transport)
                if (command == 0) {
                    baseline.discontinuity()
                    baseline.pause()
                    current.pauseCurrent()
                } else {
                    val resume = command == 1
                    val target = if (resume) Int.MAX_VALUE else Int.MIN_VALUE
                    if (resume) baseline.resume() else baseline.pause()
                    baseline.seekTo(target)
                    current.seekWithIntent(target, resume)
                }
                assertArrayEquals(seed, current.seeks.transport)
            }
        }
    }
}

// Keep the original primitive controls available to transport tests and the
// differential oracle, not as alternative production command paths.
internal fun RecordingPlaybackOwnership.pause() {
    PlaybackWire.step(seeks.transport, PlaybackWire.PAUSE)
}

internal fun RecordingPlaybackOwnership.suspendForGesture() {
    PlaybackWire.step(seeks.transport, PlaybackWire.SUSPEND)
}

internal fun RecordingPlaybackOwnership.seekTo(position: Int) =
    PlaybackWire.step(seeks.transport, 23, position.toLong())
