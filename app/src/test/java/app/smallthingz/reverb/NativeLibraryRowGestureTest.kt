package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.LibraryRowGesture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeLibraryRowGestureTest {
    @Test fun rendererValuesChooseMenuSelectionOrPlayback() {
        assertEquals(LibraryRowGesture.Open, LibraryRowGesture.resolve("", false))
        assertEquals(LibraryRowGesture.Menu, LibraryRowGesture.resolve("long-press", false))
        assertEquals(LibraryRowGesture.Toggle, LibraryRowGesture.resolve("select", false))
        for (value in listOf("", "select", "long-press")) {
            assertEquals(LibraryRowGesture.Toggle, LibraryRowGesture.resolve(value, true))
        }
        val collisions = listOf("tFlect" to "select", "mPng-press" to "long-press", "\u0000" to "")
        for ((unknown, known) in collisions) {
            assertEquals(known.hashCode(), unknown.hashCode())
        }
        val unknownValues = listOf("display metadata", "Select", "SELECT", "Long-press", "LONG-PRESS",
            " select", "select ", "\tlong-press", "long-press\n", " ", "\t") + collisions.map { it.first }
        for (selecting in listOf(false, true)) {
            for (value in unknownValues) assertNull(LibraryRowGesture.resolve(value, selecting))
        }
    }
}
