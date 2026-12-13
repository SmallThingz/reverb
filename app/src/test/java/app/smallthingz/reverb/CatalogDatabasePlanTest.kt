package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class CatalogDatabasePlanTest {
    @Test fun migrationPlanKeepsExactColumnOrderAndRejectsUnknownSchemas() {
        val levels = listOf(2, 2, 3, 4, 5)
        assertEquals(RecordingDatabase.DATABASE_VERSION, levels.last())
        for (old in -1..6) for (new in -1..6) {
            if (old <= 0 || new < old || new > levels.last()) {
                assertThrows(IllegalArgumentException::class.java) { recordingDatabaseMigrationSteps(old, new) }
            } else {
                assertEquals(RecordingDatabaseMigrationStep.entries.filterIndexed { i, _ ->
                    levels[i] in (old + 1)..new
                }, recordingDatabaseMigrationSteps(old, new))
            }
        }
    }

    @Test fun everyLegalDirectoryCountHasExactlyTheOriginalSqlAndNoValues() {
        for (count in 1..MAX_RECORDING_CATALOG_DIRECTORY_QUERY_ARGS) {
            assertEquals(RecordingDatabase.COLUMN_DIRECTORY_ID + " NOT IN (" + "?, ".repeat(count - 1) + "?)",
                recordingCatalogOutsideDirectoriesSelection(count))
        }
        for (count in intArrayOf(Int.MIN_VALUE, -1, 0, 901, Int.MAX_VALUE))
            assertThrows(IllegalArgumentException::class.java) { recordingCatalogOutsideDirectoriesSelection(count) }
    }

    @Test fun legacyAndNumericAuthoritiesRemainExactAcrossOldSqliteRows() {
        val spellings = listOf(null, "", " ", "\u00a0", "FILE", "DOCUMENT", "MEDIASTORE", "file", "DOCUMENT ",
            "+02", "-3", "٠١", "１２", "３", "2\u0000", "３.０", " 1", "garbage", "2147483648", "000".repeat(9000) + "3")
        for (code in listOf(Int.MIN_VALUE, -1, 0, 1, 2, 3, 4, 127, Int.MAX_VALUE)) for (text in spellings) {
            val expected = RecordingStorageType.fromStorageCode(code)
            val legacy = text?.let { value ->
                RecordingStorageType.fromLegacyName(value) ?: value.toIntOrNull()?.let(RecordingStorageType::fromStorageCode)
            }
            assertEquals(when {
                text.isNullOrBlank() -> expected
                expected == null || expected == legacy -> legacy
                else -> null
            }, resolveRecordingCatalogStorageType(code, text))
        }
    }

    @Test fun nonnegativeGeometryCannotBeRescuedByAnotherValidField() {
        for (i in 0..6) for (value in longArrayOf(Long.MIN_VALUE, -1, 0, Long.MAX_VALUE)) {
            val a = LongArray(6) { if (it == i) value else Long.MAX_VALUE }
            assertEquals(i == 6 || value >= 0, recordingCatalogCoreFieldsAreValid(
                "id", "file", "dir", a[0], a[1], a[2], a[3], a[4], a[5]))
        }
    }
}
