package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRuntimeLifetimeTest {
    @Test
    fun sealRejectsNewAdmissionsButPreservesTheOutstandingTerminal() {
        val lifetime = SettingsRuntimeLifetime()
        assertEquals(SETTINGS_POST, lifetime.begin(alreadyStarted = true))
        assertEquals(SETTINGS_RETAIN, lifetime.begin(alreadyStarted = false))
        lifetime.closeAdmission()
        lifetime.cancelStart()
        lifetime.closeAdmission()
        assertEquals(SETTINGS_REFUSED, lifetime.begin(alreadyStarted = false))
        assertEquals(SETTINGS_REFUSED, lifetime.begin(alreadyStarted = true))
        assertTrue(lifetime.isActive())
        assertTrue(lifetime.finish())
        assertFalse(lifetime.isActive())
        assertThrows(IllegalStateException::class.java) { lifetime.cancelStart() }
        assertEquals(SETTINGS_REFUSED, lifetime.begin(alreadyStarted = false))
    }

    @Test
    fun overlappingAcceptedAppliesReleaseOnlyAfterLastTerminal() {
        val lifetime = SettingsRuntimeLifetime()

        lifetime.begin(alreadyStarted = false)
        lifetime.begin(alreadyStarted = false)
        assertTrue(lifetime.isActive())

        assertFalse(lifetime.finish())
        assertTrue(lifetime.isActive())

        assertTrue(lifetime.finish())
        assertFalse(lifetime.isActive())
    }

    @Test
    fun terminalWithoutAcceptedApplyFailsFast() {
        val lifetime = SettingsRuntimeLifetime()

        assertThrows(IllegalStateException::class.java) {
            lifetime.finish()
        }
        assertFalse(lifetime.isActive())
    }

    @Test
    fun keepalivePreservesStickyRestartOnlyForHealthyCaptureIntent() {
        assertTrue(
            settingsRuntimeKeepaliveShouldBeSticky(
                listeningIntentEnabled = true,
                foregroundStartBlocked = false,
                foregroundServiceTimedOut = false,
                persistenceFailureBlocked = false,
            ),
        )
        assertFalse(
            settingsRuntimeKeepaliveShouldBeSticky(
                listeningIntentEnabled = false,
                foregroundStartBlocked = false,
                foregroundServiceTimedOut = false,
                persistenceFailureBlocked = false,
            ),
        )
        assertFalse(
            settingsRuntimeKeepaliveShouldBeSticky(
                listeningIntentEnabled = true,
                foregroundStartBlocked = true,
                foregroundServiceTimedOut = false,
                persistenceFailureBlocked = false,
            ),
        )
        assertFalse(
            settingsRuntimeKeepaliveShouldBeSticky(
                listeningIntentEnabled = true,
                foregroundStartBlocked = false,
                foregroundServiceTimedOut = true,
                persistenceFailureBlocked = false,
            ),
        )
        assertFalse(
            settingsRuntimeKeepaliveShouldBeSticky(
                listeningIntentEnabled = true,
                foregroundStartBlocked = false,
                foregroundServiceTimedOut = false,
                persistenceFailureBlocked = true,
            ),
        )
    }
}
