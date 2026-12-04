package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeLibraryRowGestureTest {
    @Test fun rendererValuesChooseMenuSelectionOrPlayback() {
        assertEquals(LibraryRowGesture.Open, nativeLibraryRowGesture("", false))
        assertEquals(LibraryRowGesture.Menu, nativeLibraryRowGesture("long-press", false))
        assertEquals(LibraryRowGesture.Toggle, nativeLibraryRowGesture("select", false))
        for (value in listOf("", "select", "long-press")) {
            assertEquals(LibraryRowGesture.Toggle, nativeLibraryRowGesture(value, true))
        }
        for (selecting in listOf(false, true)) {
            assertNull(nativeLibraryRowGesture("display metadata", selecting))
        }
    }
}
