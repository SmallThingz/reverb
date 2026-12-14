package app.smallthingz.reverb

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PlaybackCommandFusionTest {
    @Test fun externalCommandFreezesTheOriginalSeekAndIntentBeforePublishing() {
        val old = RecordingPlaybackOwnership()
        val next = RecordingPlaybackOwnership()
        for (flags in 0L..8191L) {
            for (kind in 0..2) for (value in longArrayOf(Long.MIN_VALUE, Int.MIN_VALUE.toLong(),
                -1, 0, 1, Int.MAX_VALUE.toLong(), Long.MAX_VALUE)) {
                val session = kind != 0
                if (!session && value == Long.MIN_VALUE) continue
                val restart = kind != 1
                val seed = old.seeks.transport
                seed[0] = flags
                seed[2] = Long.MAX_VALUE
                seed.copyInto(next.seeks.transport)
                old.beginExternalCommand()
                val command = next.beginExternalCommand(value, restart, session)
                assertArrayEquals(seed, next.seeks.transport)
                if (!session && value == Long.MAX_VALUE) {
                    org.junit.Assert.assertEquals(1L shl 32, command)
                } else {
                    val target = if (session) value.coerceIn(0L, Int.MAX_VALUE.toLong()) else value
                    org.junit.Assert.assertEquals(target.toInt(), command.toInt())
                    org.junit.Assert.assertEquals(if (restart) 3L else 2L, command ushr 32)
                }
            }
        }
    }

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

internal fun RecordingPlaybackOwnership.beginExternalCommand(): Long {
    PlaybackWire.step(seeks.transport, 3)
    return transportIntentRevision
}
