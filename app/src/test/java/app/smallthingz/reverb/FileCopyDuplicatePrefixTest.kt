package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class FileCopyDuplicatePrefixTest {
    private val token = "aba50000-1111-2222-3333-444444444444"
    private val reserved = FileCopyPublication(token, FileCopyPurpose.RENAME,
        "/owned/old.wav", "🎙.wav", "/owned/音.wav", "stat:1:2:3:4:0", Long.MAX_VALUE, "af".repeat(32))
    private val created = reserved.copy(phase = FileCopyPhase.CREATED, createdIdentity = "stat:1:2:3:4:0")
    private val verified = created.copy(phase = FileCopyPhase.VERIFIED, targetIdentity = "stat:1:2:4:4:0")
    private val cataloged = verified.copy(phase = FileCopyPhase.CATALOGED)

    private fun raw(record: FileCopyPublication) = encodeFileCopyPublication(record)
    private fun fields(record: FileCopyPublication, column: Int, value: String) =
        raw(record).split('|').toMutableList().apply { set(column, value) }.joinToString("|")

    private fun verify(entries: Set<String>, key: String = token) {
        val old = entries.any { decodeFileCopyPublication(it)?.token == key }
        assertEquals(entries.size.toString(), old, StorageReceipts.hasFileCopyToken(entries, key))
    }

    @Test fun samePrefixStillNeedsEveryPhaseAndFieldProof() {
        val malformed = listOf(
            "v1|$token|2|truncated", "v1|${token}x|2|truncated", "v2|$token|2|truncated",
            "v098765|$token|2", "v1|${token.uppercase()}|2|truncated",
            fields(verified, 6, "7aCA"), // Invalid UTF-8 as a canonical Base64 field.
            fields(verified, 7, "+01"), fields(verified, 8, "AB".repeat(32)),
            fields(created, 11, "YQ"), fields(reserved, 10, "YQ"), fields(verified, 9, "0"),
            raw(verified.copy(targetIdentity = "stat:1:3:4:4:0")),
            raw(verified.copy(targetId = "/other/音.wav")), raw(verified.copy(requestedName = "../outside.wav")),
            raw(verified.copy(targetId = verified.sourceId)),
            raw(verified) + "|".repeat(100_000),
        )
        assertTrue(malformed.all { decodeFileCopyPublication(it) == null })
        val different = raw(cataloged.copy(token = "a1111111-1111-2222-3333-444444444444"))
        verify(emptySet())
        verify(linkedSetOf(different).apply { addAll(malformed) })
        for (row in listOf(reserved, created, verified, cataloged)) {
            verify(linkedSetOf(raw(row)))
            verify(linkedSetOf(different).apply { addAll(malformed); add(raw(row)) })
            verify(linkedSetOf(raw(row)).apply { addAll(malformed); add(different) })
        }
        for (badQuery in listOf("", " ", "not-a-token", token.uppercase(), "$token-")) {
            verify(setOf(raw(reserved)), badQuery)
        }
    }

    @Test fun fullBoundedSetCanRejectNonmatchingRowsWithoutChangingPreimageOrder() {
        val entries = (1..MAX_DURABLE_JOURNAL_ENTRIES).mapTo(linkedSetOf()) {
            raw(reserved.copy(token = it.toString(16).padStart(8,'0') + "-1111-2222-3333-444444444444"))
        }
        val before = entries.toList()
        verify(entries)
        val valid = raw(cataloged)
        entries.remove(entries.last())
        entries += valid
        verify(entries)
        assertEquals(before.dropLast(1) + valid, entries.toList())
    }

    @Test fun firstFullMatchDoesNotReadLaterMalformedRows() {
        val valid = raw(verified)
        val entries = object : AbstractSet<String>() {
            override val size: Int = 2
            override fun iterator() = object : Iterator<String> {
                private var first = true
                override fun hasNext() = true
                override fun next(): String {
                    check(first) { "Past the first matching receipt" }
                    first = false
                    return valid
                }
            }
        }
        verify(entries)
    }
}
