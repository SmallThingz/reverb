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

    @Test fun restoredRefsRejectMalformedAndNarrowingAliasesWithoutLosingSiblings() {
        val bad = legacy.copy(occurredAtMillis = 20_000L, pid = 56)
        val keyOnly = legacy.copy(occurredAtMillis = 30_000L, pid = 78)
        val oldKey = rows(legacy).single().key
        val badKey = rows(bad).single().key
        val missingKey = rows(keyOnly).single().key
        val published = rows(enriched, bad, keyOnly)
        val enrichKey = rows(enriched).single().key
        val cases = listOf<Pair<String, (Bundle, LongArray) -> Unit>>(
            "wrong type" to { refs, _ -> refs.putString(badKey, "not a reference") },
            "explicit null" to { refs, _ -> refs.putLongArray(badKey, null) },
            "short" to { refs, f -> refs.putLongArray(badKey, f.copyOf(5)) },
            "long" to { refs, f -> refs.putLongArray(badKey, f.copyOf(7)) },
            "kind +256" to { _, f -> f[0] += 256L },
            "kind -256" to { _, f -> f[0] -= 256L },
            "pid +2^32" to { _, f -> f[2] += 1L shl 32 },
            "pid -2^32" to { _, f -> f[2] -= 1L shl 32 },
        )
        for ((case, corrupt) in cases) {
            val state = Bundle()
            NativeIncidentSelection().apply { add(rows(legacy, bad, keyOnly)); save(state) }
            val refs = requireNotNull(state.getBundle("incident_selection_refs"))
            refs.remove(missingKey) // Authentic pre-reference key among modern siblings.
            corrupt(refs, requireNotNull(refs.getLongArray(badKey)))
            val actual = NativeIncidentSelection().apply { restore(state) }
            assertTrue(case, oldKey in actual && missingKey in actual)
            assertFalse(case, badKey in actual)
            assertEquals(case, listOf(legacy), actual.targets())
            actual.reconcile(published)
            assertFalse(case, oldKey in actual || badKey in actual)
            assertTrue(case, enrichKey in actual && missingKey in actual)
            assertEquals(case, 2, actual.size)
            assertEquals(case, setOf(enriched, keyOnly), actual.targets().toSet())
        }
    }

    @Test fun onlyAbsentReferenceContainerCanRestoreAnOldKeyOnlySelection() {
        val ready = rows(legacy)
        val key = ready.single().key
        for (kind in listOf("absent", "null", "wrong")) {
            val state = Bundle().apply {
                putStringArrayList("selection", arrayListOf(key))
                when (kind) {
                    "null" -> putBundle("incident_selection_refs", null)
                    "wrong" -> putString("incident_selection_refs", "not a bundle")
                    else -> Unit
                }
            }
            val actual = NativeIncidentSelection().apply { add(ready); restore(state) }
            assertTrue(kind, actual.targets().isEmpty())
            assertEquals(kind, kind == "absent", key in actual)
            actual.reconcile(ready)
            assertEquals(kind, if (kind == "absent") listOf(legacy) else emptyList(), actual.targets())
            assertEquals(kind, kind == "absent", key in actual)
        }
    }

    @Test fun mixedSelectionKeysDenyTheWholeRestoreButNotTheNextLegacyRestore() {
        val ready = rows(legacy, enriched.copy(pid = 73, occurredAtMillis = 20_000L))
        val first = ready.first()
        val last = ready.last()
        val mixed = Bundle()
        val actual = NativeIncidentSelection().apply { add(ready); save(mixed) }
        // A real ArrayList with valid String keys on both sides of a non-String.
        mixed.putCharSequenceArrayList("selection", arrayListOf<CharSequence>(
            first.key, android.text.SpannableString("not a String"), last.key,
        ))
        actual.restore(mixed)
        assertEquals(0, actual.size)
        assertTrue(actual.targets().isEmpty())
        actual.reconcile(ready)
        assertEquals(0, actual.size)
        assertTrue(actual.targets().isEmpty())

        actual.restore(Bundle().apply { putStringArrayList("selection", arrayListOf(last.key)) })
        assertEquals(1, actual.size)
        assertTrue(last.key in actual)
        assertTrue(actual.targets().isEmpty())
        actual.reconcile(ready)
        assertEquals(listOf(last.incident), actual.targets())
    }

    @Test fun reconciliationReusesCurrentObservationUnlessItMustSupplyMissingEvidence() {
        val old = enriched.copy(kind = RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION, observationId = 7L,
            description = "old", ongoingPolicyDuration = CaptureObservationDuration(100))
        val selection = NativeIncidentSelection().apply { add(rows(old)) }
        val current = old.copy(description = "refreshed", acknowledgedAtMillis = 11_000L,
            ongoingPolicyDuration = CaptureObservationDuration(200))
        val currentRow = rows(current).single()
        selection.reconcile(listOf(currentRow))
        org.junit.Assert.assertSame(currentRow.incident, selection.targets().single())

        // Observation identity is pid/start/observationId. Only the missing armed time
        // needs enrichment; the refreshed occurrence and live duration are authoritative.
        val handle = CaptureObservationDuration(300)
        val lessComplete = current.copy(captureArmedAtMillis = -1L, description = "latest",
            pssKb = 37L, ongoingPolicyDuration = handle)
        selection.reconcile(rows(lessComplete))
        val target = selection.targets().single()
        assertEquals(lessComplete.copy(captureArmedAtMillis = old.captureArmedAtMillis), target)
        org.junit.Assert.assertSame(handle, target.ongoingPolicyDuration)
    }

    @Test fun legacyTimestampMatchRetainsAllMissingPositiveEvidenceFromReference() {
        val selection = NativeIncidentSelection().apply { add(rows(enriched)) }
        val mounted = enriched.copy(pid = 0, processStartedAtMillis = -1, captureArmedAtMillis = -1,
            description = "new description", acknowledgedAtMillis = 12_000L)
        selection.reconcile(rows(mounted))
        assertEquals(mounted.copy(pid = enriched.pid, processStartedAtMillis = enriched.processStartedAtMillis,
            captureArmedAtMillis = enriched.captureArmedAtMillis), selection.targets().single())
    }
}
