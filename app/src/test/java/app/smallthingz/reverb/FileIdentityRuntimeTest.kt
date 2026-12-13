package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class FileIdentityRuntimeTest {
    @Test fun knownCtimeAndUnknownBirthMustNotSubstituteForDescriptorProof() {
        val path = "stat:1:2:3:4:9"
        assertTrue(fileIdentityMatches(path, "stat:1:2:3:4:0"))
        assertFalse(fileIdentityMatches(path, "stat:1:2:3:5:0"))
        assertFalse(fileIdentityMatches(path, "stat:1:2:3:4:00"))
        assertTrue(sameFileObjectAcrossRename(path, "stat:1:2:7:2:+09"))
        assertFalse(sameFileObjectAcrossRename(path, "stat:1:2:7:2:10"))
        assertTrue(fileDescriptorIdentityMatches(path, "statfd:1:2:3:4"))
        for (candidate in listOf("statfd:1:2:3:4:", "statfd:1:2:3:5", "statfd:1:02:3:4", "stat:1:2:3:4")) {
            assertFalse(fileDescriptorIdentityMatches(path, candidate))
        }
    }

    @Test fun catalogAndPathRetainDifferentLegacyNumericRequirements() {
        for (nonNumeric in listOf("", "bad", "9223372036854775808", "١a")) {
            val a = "stat:1:$nonNumeric:3:4:77"
            val b = "stat:1:$nonNumeric:3:4:0"
            assertFalse(recordingFileCatalogIdentityMatches(a, b))
            assertTrue(fileIdentityMatches(a, b))
            assertTrue(sameFileObjectAcrossRename(a, "stat:1:$nonNumeric:9:8:bad"))
        }
        assertTrue(fileIdentityMatches("stat:1:2:3:4:５", "stat:1:2:3:4:0"))
        assertFalse(fileIdentityMatches("stat:1:2:3:4:５x", "stat:1:2:3:4:0"))
        assertTrue(sameFileObjectAcrossRename("stat:1:2:3:4:۵", "stat:1:2:5:7:5"))
        assertFalse(sameFileObjectAcrossRename("stat:1:2:3:4:۵", "stat:1:2:5:7:6"))
        assertTrue(sameFileObjectAcrossRename("nio:key:3", "nio:key:3"))
        assertFalse(sameFileObjectAcrossRename("nio:key:3", "nio:key:4"))
        assertFalse(sameFileObjectAcrossRename("nio:key:3:", "nio:key:3:"))
        assertTrue(fileIdentityMatches("opaque", "opaque"))
        assertFalse(sameFileObjectAcrossRename("opaque", "opaque"))
        assertFalse(fileIdentityMatches(" ", " "))
    }
}
