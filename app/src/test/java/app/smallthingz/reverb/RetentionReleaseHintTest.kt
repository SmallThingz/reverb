package app.smallthingz.reverb

import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class RetentionReleaseHintTest {
    @Test fun releaseOnOwnerAlwaysQueuesAndAReleaseDuringInspectionSurvives() {
        val audio = ArrayDeque<Runnable>()
        var inspections = 0
        lateinit var hint: RetentionReleaseHint
        hint = RetentionReleaseHint(audio::add, {
            if (++inspections == 1) hint()
        }, { error("unexpected main dispatch") })
        repeat(1000) { hint() }
        assertTrue(hint.enqueue())
        assertEquals(0, inspections)
        assertEquals(1, audio.size)
        audio.remove().run()
        assertEquals(1, inspections)
        audio.remove().run()
        assertEquals(2, inspections)
        assertTrue(audio.isEmpty())
    }

    @Test fun rejectedReleasesCoalesceOnMainButOrdinaryPostFailureCannotLoop() {
        val main = ArrayDeque<Runnable>()
        var failures = 0
        lateinit var hint: RetentionReleaseHint
        hint = RetentionReleaseHint({ false }, { if (!hint.enqueue()) failures++ }, main::add)
        repeat(1000) { hint() }
        assertEquals(0, failures)
        assertEquals(1, main.size)
        main.remove().run()
        assertEquals(1, failures)
        assertTrue(main.isEmpty())
    }

    @Test fun rejectionOrThrowReleasesQueueOwnership() {
        var attempts = 0
        val audio = ArrayDeque<Runnable>()
        val hint = RetentionReleaseHint({
            when (++attempts) {
                1 -> false
                2 -> error("post failed")
                else -> audio.add(it)
            }
        }, {}, { false })
        hint()
        assertThrows(IllegalStateException::class.java) { hint() }
        hint()
        assertEquals(1, audio.size)
    }
}
