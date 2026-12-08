package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.readHomeRangeWaveform

import java.io.FileInputStream
import java.io.IOException
import java.io.Closeable
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RangeWaveformFailureTest {
    @get:Rule val temp = TemporaryFolder()

    private class ProbeReader(
        private val stream: FileInputStream,
        private val closeFailure: IOException?,
        private val closed: () -> Unit,
    ) : Closeable {
        val descriptor = stream.fd
        fun read() = stream.read()

        override fun close() {
            closed()
            stream.close()
            closeFailure?.let { throw it }
        }
    }

    private fun reader(closeFailure: IOException? = null, closed: () -> Unit): ProbeReader {
        val input = temp.newFile().apply { writeBytes(ByteArray(32) { it.toByte() }) }
        return ProbeReader(FileInputStream(input), closeFailure, closed)
    }

    @Test
    fun readFailureAfterPartialSampling_isReportedOnceAndFinishesLoading() = runBlocking {
        val expected = IOException("chunk read failed")
        val reports = mutableListOf<Exception>()
        var passes = 0
        var closes = 0
        var finishes = 0
        var publications = 0
        val input = reader { closes++ }
        val job = launch {
            readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, { it.bucketCount }, null, { pass, bucket ->
                assertEquals(RangeWaveformPass.COARSE, pass)
                passes++
                input.use {
                    repeat(32) { index ->
                        assertEquals(index, it.read())
                        assertTrue(bucket(index, .5f))
                    }
                    throw expected
                }
            }, { _, _, _ -> publications++ }, { reports.add(it) })
        }
        job.invokeOnCompletion { finishes++ }
        job.join()
        assertFalse(job.isActive)
        assertFalse(job.isCancelled)
        assertEquals(1, finishes)
        assertEquals(1, passes)
        assertEquals(1, closes)
        assertFalse(input.descriptor.valid())
        assertPropagated(expected, reports.single())
        kotlinx.coroutines.yield()
        assertEquals(0, publications)
    }

    @Test
    fun terminalReaderCloseFailure_remainsFailureRatherThanCompletedWaveform() = runBlocking {
        val expected = IOException("reader close failed")
        val reports = mutableListOf<Exception>()
        var passes = 0
        var closes = 0
        var finishes = 0
        val input = reader(expected) { closes++ }
        val job = launch {
            readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, { it.bucketCount }, null, { pass, bucket ->
                assertEquals(RangeWaveformPass.COARSE, pass)
                passes++
                input.use {
                    assertEquals(0, it.read())
                    assertTrue(bucket(0, .4f))
                    floatArrayOf(.4f)
                }
            }, { _, _, _ -> error("published data from a reader that failed to close") }, { reports.add(it) })
        }
        job.invokeOnCompletion { finishes++ }
        job.join()
        assertTrue(job.isCompleted)
        assertFalse(job.isCancelled)
        assertEquals(1, passes)
        assertEquals(1, closes)
        assertEquals(1, finishes)
        assertFalse(input.descriptor.valid())
        assertPropagated(expected, reports.single())
    }

    @Test
    fun cancelledBlockingRead_cleansUpWithoutFailureOrLatePublication() = runBlocking {
        // Cover a read that checks a bucket after cancellation and a blocking read
        // that throws before the next cancellation checkpoint.
        for (checkBucket in listOf(true, false)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            var closes = 0
            var finishes = 0
            var reports = 0
            var publications = 0
            val input = reader { closes++ }
            val job = launch {
                readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, { it.bucketCount }, null, { _, bucket ->
                    input.use {
                        assertEquals(0, it.read())
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        if (checkBucket) bucket(0, .5f)
                        throw IOException("read failed after owner cancellation")
                    }
                }, { _, _, _ -> publications++ }, { reports++ })
            }
            job.invokeOnCompletion { finishes++ }
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
                job.cancel()
            } finally {
                release.countDown()
                job.join()
            }
            assertTrue(job.isCancelled)
            assertEquals(1, closes)
            assertFalse(input.descriptor.valid())
            assertEquals(1, finishes)
            assertEquals(0, reports)
            assertEquals(0, publications)
        }
    }

    @Test
    fun explicitCancellationAndFatalErrorsAreNeverConvertedToVisualizationFailure() = runBlocking(Dispatchers.IO) {
        for (expected in listOf(CancellationException("cancelled"), AssertionError("fatal"))) {
            var closes = 0
            var reports = 0
            val input = reader { closes++ }
            val observed = try {
                readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, { it.bucketCount }, null, { _, _ -> input.use { throw expected } },
                    { _, _, _ -> error("unexpected publication") }, { reports++ })
                null
            } catch (error: Throwable) {
                error
            }
            assertPropagated(expected, observed)
            assertEquals(0, reports)
            assertEquals(1, closes)
            assertFalse(input.descriptor.valid())
        }
    }

    private fun assertPropagated(expected: Throwable, actual: Throwable?) {
        assertEquals(expected.javaClass, actual?.javaClass)
        assertEquals(expected.message, actual?.message)
        // Coroutine stack-trace recovery may copy an exception across a suspension
        // boundary. It must preserve the original instance as a cause, not replace it
        // with an unrelated exception that happens to have the same type and message.
        val visited = IdentityHashMap<Throwable, Boolean>()
        var original: Throwable? = actual
        while (original != null && original !== expected && visited.put(original, true) == null) {
            assertEquals(expected.javaClass, original.javaClass)
            assertEquals(expected.message, original.message)
            original = original.cause
        }
        assertSame("Failure must retain the injected exception in its cause chain", expected, original)
    }
}
