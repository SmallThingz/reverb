package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.readHomeRangeWaveform
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HomeWaveformReplacementTest {
    @Test fun cancelledDetailReturningAfterReplacementCannotOverwriteItsCachedCoarsePair() = runBlocking {
        val coarse = floatArrayOf(.25f)
        val obsolete = floatArrayOf(.5f)
        val latest = floatArrayOf(.75f)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val passes = CopyOnWriteArrayList<RangeWaveformPass>()
        val published = mutableListOf<Pair<FloatArray, FloatArray>>()
        val completed = mutableListOf<RangeWaveformPass>()
        val failures = mutableListOf<Exception>()
        fun publish(pass: RangeWaveformPass, first: FloatArray, data: FloatArray) {
            completed += pass
            published += first to data
        }
        val old = launch {
            readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, { it.bucketCount }, null,
                { pass, _ ->
                    passes += pass
                    if (pass == RangeWaveformPass.COARSE) coarse else {
                        entered.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS))
                        obsolete // A blocking reader can return normally after cancellation.
                    }
                }, ::publish, { failures += it })
        }
        try {
            withTimeout(5_000L) {
                entered.await()
                val cached = published.single()
                assertSame(coarse, cached.first)
                assertSame(coarse, cached.second)
                old.cancel()
                readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, { it.bucketCount }, cached.first,
                    { pass, _ -> passes += pass; latest }, ::publish, { failures += it })
                assertEquals(2, published.size)
                assertSame(latest, published.last().second)
            }
        } finally {
            release.countDown()
            old.cancel()
            withTimeout(5_000L) { old.join() }
        }
        assertEquals(listOf(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, RangeWaveformPass.DETAIL), passes)
        assertEquals(2, published.size)
        assertSame(coarse, published.last().first)
        assertSame(latest, published.last().second)
        assertEquals(listOf(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL), completed)
        assertTrue(failures.isEmpty())
    }

    @Test fun fullProgressSnapshotBeforeReadCloseFailureIsNotACompletedCoarseReceipt() = runBlocking {
        val seen = CountDownLatch(1)
        val failure = java.io.IOException("close after final bucket")
        val finished = mutableListOf<RangeWaveformPass>()
        val started = mutableListOf<RangeWaveformPass>()
        val progress = mutableListOf<Int>()
        val failures = mutableListOf<Exception>()
        val ok = readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, { 2 }, null,
            readPass = { _, bucket ->
                check(bucket(0, .25f)); check(bucket(1, .75f))
                check(seen.await(5, TimeUnit.SECONDS))
                throw failure
            }, onSamples = { pass, _, _ -> finished += pass }, onFailure = { failures += it },
            onPassStarted = { started += it }, onSnapshot = { _, snapshot ->
                progress += snapshot.builtCount
                if (snapshot.builtCount == 2) seen.countDown()
            })
        assertFalse(ok)
        assertEquals(listOf(RangeWaveformPass.COARSE), started)
        assertTrue(progress.contains(2))
        assertTrue(finished.isEmpty())
        val reported = failures.single()
        assertEquals(failure.javaClass, reported.javaClass)
        assertEquals(failure.message, reported.message)
        // Match the existing coroutine-failure fixture: stack-trace recovery may copy
        // the exception, but must retain this exact injected failure in its cause chain.
        val visited = java.util.IdentityHashMap<Throwable, Boolean>()
        var original: Throwable? = reported
        while (original != null && original !== failure && visited.put(original, true) == null) {
            assertEquals(failure.javaClass, original.javaClass)
            assertEquals(failure.message, original.message)
            original = original.cause
        }
        assertSame(failure, original)
    }

    @Test fun cachedCoarseResumesAtDetailStartBeforeItsFirstBucket() = runBlocking {
        val coarse = floatArrayOf(.25f, .5f)
        val detail = floatArrayOf(.2f, .6f)
        val events = mutableListOf<String>()
        val ownerThread = Thread.currentThread()
        val ok = readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL, { 2 }, coarse,
            readPass = { pass, bucket ->
                assertEquals(RangeWaveformPass.DETAIL, pass)
                bucket(0, detail[0]); bucket(1, detail[1]); detail
            }, onSamples = { pass, first, data ->
                assertSame(ownerThread, Thread.currentThread())
                assertEquals(RangeWaveformPass.DETAIL, pass)
                assertSame(coarse, first); assertSame(detail, data)
                events += "complete"
            }, onFailure = { throw AssertionError(it) },
            onPassStarted = { pass ->
                assertSame(ownerThread, Thread.currentThread())
                assertEquals(RangeWaveformPass.DETAIL, pass)
                events += "start"
            }, onSnapshot = { _, snapshot ->
                assertSame(ownerThread, Thread.currentThread())
                assertNotSame(detail, snapshot.values)
                events += "progress"
            })
        assertTrue(ok)
        assertEquals("start", events.first())
        assertEquals("complete", events.last())
        assertTrue(events.contains("progress"))
    }

}
