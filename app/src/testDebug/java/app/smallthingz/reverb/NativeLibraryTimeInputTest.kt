package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryTimeInput
import app.smallthingz.nativecomponents.reverb.PlayerTime.parseNativeLibraryTimeInput

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeLibraryTimeInputTest {
    @Test fun displayedPositionsRoundTripAtMillisecondPrecision() {
        for (position in listOf(0, 1, 99, 120, 1_000, 59_999, 60_000, 3_600_020, Int.MAX_VALUE)) {
            assertEquals(position, parseNativeLibraryTimeInput(nativeLibraryTimeInput(position)))
        }
        assertEquals("1:02.003", nativeLibraryTimeInput(62_003))
    }

    @Test fun acceptsLocalizedDigitsAndLegacyDrafts() {
        assertEquals(62_500, parseNativeLibraryTimeInput("١:٠٢٫٥"))
        assertEquals(62_500, parseNativeLibraryTimeInput("1:02,5"))
        assertEquals(62_500, parseNativeLibraryTimeInput("62500"))
    }

    @Test fun rejectsInvalidFieldsAndOverflow() {
        // Supplementary-plane digits used to match the clock pattern, then throw in toInt().
        // They are invalid edits, not an exception in the playback or trim editor.
        assertNull(parseNativeLibraryTimeInput("1:𝟘𝟚"))
        assertNull(parseNativeLibraryTimeInput("0:00.𝟙"))
        for (input in listOf("", "-1", "1:60", "1:60:00", "0:02.9999", "999:00:00", "2147483648")) {
            assertNull(input, parseNativeLibraryTimeInput(input))
        }
    }
}
