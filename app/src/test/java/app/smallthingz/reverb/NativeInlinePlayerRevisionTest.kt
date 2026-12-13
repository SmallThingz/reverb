package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeInlinePlayerRevisionTest {
    @Test
    fun bindingPreservesChromeNodeMembershipAndGestureHistory() {
        val playhead = InlineFineSeekTarget.PLAYHEAD
        for (facts in 0..8191) {
            val chrome = inlinePlayerChrome(facts)
            val prepared = facts and 1 != 0
            val trim = facts and 2 != 0
            val enabled = (prepared || !trim) && facts and 4 == 0
            for (raw in InlineFineSeekTarget.entries) for (error in 0..1) {
                val input = facts or (error shl 13) or (raw.ordinal shl 14)
                val target = if (trim) raw else playhead
                val nodes = (if (enabled) 1 else 0) or (if (trim) 2 else 0) or (error shl 2)
                for (old in InlineFineSeekTarget.entries) for (ready in 0..1) {
                    val history = (old.ordinal shl 16) or (ready shl 18)
                    val changed = old != target || !trim && (ready != 0) != prepared
                    val action = if (!changed) 0 else if (trim) 1 else 2
                    val next = if (!changed) history else
                        (target.ordinal shl 16) or (if (prepared) 1 shl 18 else 0)
                    assertEquals(chrome or (nodes shl 8) or (action shl 11) or next,
                        inlinePlayerBinding(input, history or 0xffff))
                }
            }
        }
    }

    @Test
    fun sameRowRevisionComparisonMatchesReleasedKeyAcrossEveryDependency() {
        val original = RecordingEntity(
            id = "content://recordings/item|with-separator",
            displayName = "clip.wav",
            mimeType = "audio/wav",
            startedAtMillis = 100L,
            durationMillis = 2000L,
            sizeBytes = 64044L,
            codecSummary = "WAV",
            storageType = RecordingStorageType.DOCUMENT,
            directoryId = "content://recordings/tree/root",
            fileIdentity = "provider:identity|with|separators",
            createdAtMillis = 200L,
            lastSeenAtMillis = 300L,
        )
        fun releasedKey(recording: RecordingEntity) =
            "${recording.id}|${recording.fileIdentity}|${recording.sizeBytes}|${recording.durationMillis}|${recording.lastSeenAtMillis}"

        val changed = listOf(
            original.copy(fileIdentity = ""), original.copy(fileIdentity = original.fileIdentity + "|0"),
            original.copy(sizeBytes = 0L), original.copy(sizeBytes = Long.MAX_VALUE),
            original.copy(durationMillis = 0L), original.copy(durationMillis = Long.MAX_VALUE),
            original.copy(lastSeenAtMillis = Long.MIN_VALUE), original.copy(lastSeenAtMillis = Long.MAX_VALUE),
        )
        for (next in changed) {
            assertEquals(releasedKey(original) == releasedKey(next), sameNativeInlinePlayerRevision(original, next))
            assertFalse(sameNativeInlinePlayerRevision(original, next))
        }
        val presentationOnly = original.copy(
            displayName = "renamed.wav", mimeType = "audio/x-wav", startedAtMillis = 400L,
            codecSummary = "updated", directoryId = "another directory", waveformData = "cached",
            waveformRevision = "cached revision", createdAtMillis = 500L, missingSinceMillis = 600L,
        )
        assertTrue(sameNativeInlinePlayerRevision(original, original.copy()))
        assertEquals(releasedKey(original), releasedKey(presentationOnly))
        assertTrue(sameNativeInlinePlayerRevision(original, presentationOnly))
    }
}
