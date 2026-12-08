package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ProgressiveWaveformSnapshot
import app.smallthingz.nativecomponents.reverb.buildProgressiveWaveform
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class LibraryWaveformPartialFailureTest {
    private class ReadFailure(val bucket: Int) : RuntimeException("synthetic failure at $bucket")

    @Test fun readFailureAfterDeliveredPrefixDoesNotFinishOrStartDetail() = runBlocking {
        val coarse = RangeWaveformPass.COARSE
        val stride = (coarse.bucketCount + 31) / 32
        val failure = ReadFailure(stride)
        val received = CountDownLatch(1)
        val started = mutableListOf<RangeWaveformPass>()
        val snapshots = mutableListOf<ProgressiveWaveformSnapshot>()
        val thrown = try {
            runCatching {
                withTimeout(5_000L) {
                    buildProgressiveWaveform(coarse, RangeWaveformPass.DETAIL, RangeWaveformPass::bucketCount,
                        readPass = { pass, emit ->
                            assertSame(coarse, pass)
                            repeat(stride) { check(emit(it, .25f)) }
                            check(received.await(3, TimeUnit.SECONDS)) { "Prefix never delivered" }
                            check(emit(stride, .75f)) // New unflushed value after the first publication.
                            throw failure
                        }, onPassStarted = started::add, ioDispatcher = Dispatchers.Default,
                        onSnapshot = { pass, snapshot ->
                            try {
                                assertSame(coarse, pass)
                                snapshots += snapshot
                            } finally {
                                received.countDown()
                            }
                        })
                }
            }.exceptionOrNull()
        } finally {
            received.countDown()
        }
        assertSame(failure, thrown)
        assertEquals(listOf(coarse), started)
        val only = snapshots.single()
        assertEquals(stride, only.builtCount)
        assertArrayEquals(FloatArray(coarse.bucketCount) { if (it < stride) .25f else 0f }, only.values, 0f)
    }
}
