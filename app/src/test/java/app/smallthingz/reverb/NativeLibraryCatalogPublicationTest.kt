package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeLibraryCatalogPublicationTest {
    private val a = RecordingEntity("/first.wav", "first.wav", "audio/wav", 1L, 1000L,
        100L, "PCM", RecordingStorageType.FILE, "/", "first")
    private val b = a.copy(id = "/second.wav", displayName = "second.wav", fileIdentity = "second")
    private val blank = b.copy(id = "/unversioned.wav", fileIdentity = "")

    @Test fun nativeTableMatchesLegacyProjectionForEveryWireValue() {
        for (facts in 0..63) {
            val before = facts and 1 != 0
            val after = facts and 2 != 0
            val same = when {
                facts and 16 == 0 -> false
                before && after -> facts and 4 != 0
                !before && !after -> facts and 8 != 0
                else -> false
            }
            val expected = if (facts and 32 == 0) 0 else if (same) 2 else 1
            assertEquals(expected, LibraryCatalogPlan.repair(facts))
        }
        for (state in 0..7) for (event in 0..6) for (fact in listOf(false, true)) {
            var result = state
            when (event) {
                0 -> result = state or 1
                1 -> result = state or 2
                2 -> result = state or 4
                3 -> if (!fact || state and 1 != 0) result = (state and 6) or 8
                4 -> if (fact) result = state or 2 or 8
                5 -> if (state and 2 != 0) result = (state and 5) or 8
                6 -> if (state and 4 != 0) result = (state and 3) or 8
            }
            assertEquals(result, LibraryCatalogPlan.frame(state, event, fact))
        }
        for (facts in 0..7) {
            val finished = facts and 1 != 0
            val equal = facts and 2 != 0
            val prefix = facts and 4 != 0
            val expected = if (!finished) 0 else if (equal) 1 else if (prefix) 6 else 2
            assertEquals(expected, LibraryCatalogPlan.identities(finished, equal, prefix))
        }
    }

    @Test fun lastDuplicateRefreshesSelectionAndReentryDoesNotMutatePreviousSnapshot() {
        val updates = mutableListOf<List<String>>()
        var reenter = false
        lateinit var selected: LibrarySelection
        selected = LibrarySelection {
            updates += selected.snapshot().toList()
            if (reenter) {
                reenter = false
                selected[b.id] = b
            }
        }
        selected[a.id] = a
        selected[blank.id] = blank
        val before = selected.snapshot()
        val renamed = a.copy(displayName = "renamed.wav")
        val wrongBlank = blank.copy(sizeBytes = blank.sizeBytes + 1)
        reenter = true
        selected.reconcile(LibraryTargets(listOf(a, wrongBlank, renamed), selected.keys))
        assertEquals(listOf(a.id, blank.id), before.toList())
        assertEquals(listOf(a.id), updates[2])
        assertEquals(listOf(a.id, b.id), updates[3])
        assertEquals(listOf(renamed, b), selected.values.toList())
        assertSame(renamed, selected.values.first())
    }

    @Test fun hiddenPendingOutputsRemainInAcknowledgementMapButDeletedRowsDoNot() {
        val projection = LibraryCatalogPublication()
        val visible = projection.display(listOf(a, b, blank), setOf(b.id), mapOf(a.id to setOf(a.fileIdentity)))
        assertEquals(listOf(blank), visible)
        assertEquals(mapOf(a.id to a.fileIdentity, blank.id to ""), projection.identities)
        assertTrue(projection.installVisible(visible))
        assertSame(visible, projection.display(emptyList(), emptySet(), emptyMap()))
        projection.markVisible()
        val rebuilt = projection.display(listOf(blank), emptySet(), emptyMap())
        assertEquals(visible, rebuilt)
        assertFalse(projection.installVisible(rebuilt))
        assertSame(visible, projection.visible)
        assertEquals(mapOf(blank.id to ""), projection.identities)
    }

    @Test fun immutablePrefixAndFinishedIdentitiesRetainTheirDifferentLifetimes() {
        val actual = listOf(LibraryListItem.Recording(a))
        val noPrefix = LibraryListSnapshot.publish(emptyList(), emptyList(), actual)
        assertSame(noPrefix, LibraryListSnapshot.publish(noPrefix, emptyList(), actual))
        val pending = listOf(LibraryListItem.SaveRecoveryStatus("one"))
        val withPrefix = LibraryListSnapshot.publish(noPrefix, pending, actual)
        assertSame(noPrefix.finishedIdentity, withPrefix.finishedIdentity)
        assertNotSame(noPrefix.structure, withPrefix.structure)
        assertSame(withPrefix, LibraryListSnapshot.publish(withPrefix, pending.toList(), actual))
        val structurallyNew = LibraryListSnapshot.publish(withPrefix, pending, ArrayList(actual))
        assertNotSame(withPrefix.finishedIdentity, structurallyNew.finishedIdentity)
        assertNotSame(withPrefix.structure, structurallyNew.structure)
    }
}
