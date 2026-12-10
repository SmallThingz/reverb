package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class NativeInlinePlayerRevisionTest : InlineLibraryPlaybackFixture() {
    @Test fun sameRowRevisionComparisonMatchesReleasedKeyAcrossEveryDependency() {
        val uri = "content://recordings/item|with-separator"
        val original = RecordingEntity(
            id = uri, displayName = "clip.wav", mimeType = "audio/wav", startedAtMillis = 100L,
            durationMillis = 2000L, sizeBytes = 64044L, codecSummary = "WAV",
            storageType = RecordingStorageType.DOCUMENT, directoryId = "content://recordings/tree/root",
            fileIdentity = providerRecordingIdentity(RecordingStorageType.DOCUMENT, uri, 64044L, 17L),
            createdAtMillis = 200L, lastSeenAtMillis = 300L,
        )
        fun releasedKey(r: RecordingEntity) =
            "${r.id}|${r.fileIdentity}|${r.sizeBytes}|${r.durationMillis}|${r.lastSeenAtMillis}"

        val presentationOnly = original.copy(
            displayName = "renamed.wav", mimeType = "audio/x-wav", startedAtMillis = 400L,
            codecSummary = "updated", directoryId = "another directory", waveformData = "cached",
            waveformRevision = "cached revision", createdAtMillis = 500L, missingSinceMillis = 600L,
        )
        // Two raw identities can describe the same provider revision to the catalog.
        val compatible = original.copy(fileIdentity = original.fileIdentity.replace(":64044:", ":064044:"))
        assertNotEquals(original.fileIdentity, compatible.fileIdentity)
        assertTrue(sameRecordingActionTarget(original, compatible))

        for (next in listOf(
            original.copy(), presentationOnly, compatible,
            original.copy(fileIdentity = ""), original.copy(fileIdentity = original.fileIdentity + "|0"),
            original.copy(sizeBytes = 0L), original.copy(sizeBytes = Long.MAX_VALUE),
            original.copy(durationMillis = 0L), original.copy(durationMillis = Long.MAX_VALUE),
            original.copy(lastSeenAtMillis = Long.MIN_VALUE), original.copy(lastSeenAtMillis = Long.MAX_VALUE),
        )) {
            if (detail != null) action("collapse")
            refreshCatalog(original)
            val rowKey = rowId(original)
            val before = open(original)
            expectStart(original)
            assertTrue(before.view.isAttachedToWindow)
            val sameRevision = releasedKey(original) == releasedKey(next)
            val sameSlot = sameRevision || next == compatible || next.lastSeenAtMillis != original.lastSeenAtMillis
            if (sameSlot) publish(retained(next, position = 825))
            refreshCatalog(next)

            val after = detail
            assertEquals("Retained range for ${releasedKey(next)}", sameRevision, before === after)
            if (sameRevision) {
                assertTrue(before.view.isAttachedToWindow)
            } else {
                assertNull("Retired range is still mounted", before.view.parent)
            }
            // A catalog-compatible revision preserves expansion; the physical range gets a new slot.
            if (sameSlot) {
                val liveRange = requireNotNull(after)
                assertEquals(825, liveRange.cursor)
                val page = library.page()
                assertTrue(requireNotNull(page.libraryWindow).slots.any { it.id == rowKey })
                assertEquals(liveRange.id, page.items.single { it.kind == "library-range" }.id)
                if (!sameRevision) {
                    assertEquals(next, liveRange.row)
                    assertNotEquals(before.id, liveRange.id)
                    mount(liveRange)
                    assertTrue(liveRange.view.isAttachedToWindow)
                }
            }
            noStart()
        }
    }
}
