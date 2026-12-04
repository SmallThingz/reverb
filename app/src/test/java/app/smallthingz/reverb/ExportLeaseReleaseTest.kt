package app.smallthingz.reverb

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportLeaseReleaseTest {
    @Test
    fun releaseFailure_isCapturedAndDoesNotRetryOwnedLease() {
        val expected = IOException("release failed")
        var attempts = 0
        val failures = exportAndCloseTwice(Closeable {
            attempts++
            throw expected
        })
        assertSame(expected, failures.single())
        assertEquals(1, attempts)
    }

    @Test
    fun successfulRelease_runsOnlyOnce() {
        var attempts = 0
        val failures = exportAndCloseTwice(Closeable { attempts++ })
        assertTrue(failures.isEmpty())
        assertEquals(1, attempts)
    }

    private fun exportAndCloseTwice(lease: Closeable): List<Exception> {
        val failures = mutableListOf<Exception>()
        val work = createBufferedExportWork(
            started = AtomicBoolean(),
            beforeAcquire = {},
            acquire = { lease },
            releaseUnclaimed = { throw AssertionError("The lease should reach export") },
            onReleaseFailure = { failures.add(it) },
            onEmpty = { throw AssertionError("A lease was prepared") },
            onFailure = { throw AssertionError("Export failed", it) },
            export = { claimed, close ->
                assertSame(lease, claimed)
                close()
                close()
            },
        )
        work.queuePreparation { preparation ->
            preparation.run()
            true
        }
        work.task.run()
        work.task.get()
        return failures
    }
}
