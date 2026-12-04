package app.smallthingz.reverb

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeIncidentSelectionTest {
    private val legacy = RecordingIncident(occurredAtMillis = 10_000L, pid = 42, captureArmedAtMillis = 9_000L)
    private val enriched = legacy.copy(processStartedAtMillis = 5_000L)
    private val reusedPid = enriched.copy(processStartedAtMillis = 6_000L)

    private fun rows(vararg incidents: RecordingIncident) = prepareIncidentHistory(incidents.toList()).rows

    @Test fun restoredLegacySelectionFollowsUniqueEnrichmentAndRejectsPidReuse() {
        val original = rows(legacy).single()
        val saved = Bundle()
        NativeIncidentSelection().apply { toggle(original); save(saved) }
        val selection = NativeIncidentSelection().apply { restore(saved) }
        val mounted = rows(enriched).single()
        assertNotEquals(original.key, mounted.key)
        selection.reconcile(listOf(mounted))
        assertFalse(original.key in selection)
        assertTrue(mounted.key in selection)
        assertEquals(listOf(enriched), selection.targets())

        val afterEnrichment = Bundle()
        selection.save(afterEnrichment)
        val recreated = NativeIncidentSelection().apply { restore(afterEnrichment) }
        recreated.reconcile(rows(reusedPid))
        assertEquals(0, recreated.size)
        assertTrue(recreated.targets().isEmpty())
    }

    @Test fun ambiguousEnrichmentClearsOnlyThatSelectionInEitherOrder() {
        val unrelated = legacy.copy(pid = 56, occurredAtMillis = 20_000L)
        val candidates = rows(enriched, reusedPid, unrelated)
        for (order in listOf(candidates, candidates.reversed())) {
            val selection = NativeIncidentSelection()
            selection.add(rows(legacy, unrelated))
            selection.reconcile(order)
            assertEquals(listOf(unrelated), selection.targets())
            selection.reconcile(rows(enriched, unrelated))
            assertEquals(listOf(unrelated), selection.targets())
        }
    }

    @Test fun twoSelectedLifetimesCannotCollapseOntoOneUnknownProcess() {
        val selection = NativeIncidentSelection()
        selection.add(rows(enriched, reusedPid))
        selection.reconcile(rows(legacy))
        assertTrue(selection.targets().isEmpty())
    }

    @Test fun timestampFallbackCannotRetargetAKnownLifetimeAfterAReadLosesProcessEvidence() {
        val known = enriched.copy(captureArmedAtMillis = -1L)
        val selection = NativeIncidentSelection()
        selection.add(rows(known))
        selection.reconcile(rows(known.copy(processStartedAtMillis = -1L)))
        assertEquals(listOf(known), selection.targets())
        val state = Bundle()
        selection.save(state)
        val restored = NativeIncidentSelection().apply { restore(state) }
        restored.reconcile(rows(known.copy(processStartedAtMillis = reusedPid.processStartedAtMillis)))
        assertTrue(restored.targets().isEmpty())
    }

    @Test fun oldKeyOnlyStateCapturesItsExactRowOnTheFirstReadyHistory() {
        val original = rows(legacy).single()
        val selection = NativeIncidentSelection()
        selection.restore(Bundle().apply { putStringArrayList("selection", arrayListOf(original.key)) })
        selection.reconcile(listOf(original))
        assertEquals(listOf(legacy), selection.targets())
        selection.reconcile(rows(enriched))
        assertEquals(listOf(enriched), selection.targets())
    }
}
