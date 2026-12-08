package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test

class SettingsFocusHandoffTest {
    private data class Activation(val panel: Int)

    @Test fun focusWithdrawalMustNotCloseHiddenOrReplacementPanel() {
        val submitted = Activation(1)
        val replacement = Activation(1)
        assertEquals(submitted, replacement)
        assertNotSame(submitted, replacement)
        for (afterFocus in listOf(null, replacement, submitted)) {
            var visible: Any? = submitted
            val order = mutableListOf<String>()
            // Entry is the successful continuation's already-admitted onSaved callback.
            finishSettingsSaveHandoff(
                submittedOwner = submitted,
                currentVisibleOwner = { order += "read"; visible },
                releaseInputFocus = { order += "focus"; visible = afterFocus },
                onBack = { order += "back" },
            )
            val expected = if (afterFocus === submitted) listOf("focus", "read", "back")
                else listOf("focus", "read")
            assertEquals(expected, order)
        }
    }
}
