package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import android.content.Context
import android.content.res.Configuration
import android.view.View
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NativeOnboardingTranslationTest {
    private fun localized(language: String): Context {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale(language)) }
        return app.createConfigurationContext(config)
    }

    @Test fun frenchRestartPermissionExplainsOverlayAndRequestsAccess() {
        val form = NativeFormEntries("", NativePage)
        var requested = false
        form.restartPermission(localized("fr"), granted = false, ready = true) { requested = true }
        val row = form.page().items.single()
        assertEquals("Reprendre l’enregistrement après un redémarrage", row.label)
        assertEquals("Autorisez l’affichage par-dessus les autres applications pour utiliser le démarrage automatique après redémarrage dans les paramètres.", row.value)
        assertTrue(row.enabled)
        form.action("permission.OVERLAY", "")
        assertTrue(requested)
    }

    @Test fun arabicRestartRowKeepsTheOverlayActionInRtl() {
        val context = localized("ar")
        assertEquals(View.LAYOUT_DIRECTION_RTL, context.resources.configuration.layoutDirection)
        val form = NativeFormEntries("", NativePage)
        var requested = false
        form.restartPermission(context, granted = false, ready = true) { requested = true }
        val row = form.page().items.single()
        assertEquals("استئناف التسجيل بعد إعادة تشغيل الجهاز", row.label)
        assertEquals("permission.OVERLAY", row.id)
        form.action(row.id, "")
        assertTrue(requested)
    }

    @Test fun germanRestartRowIsDisabledWithoutInteractionAndAbsentOnceGranted() {
        val context = localized("de")
        val denied = NativeFormEntries("", NativePage)
        denied.restartPermission(context, granted = false, ready = false) { error("Interaction disabled") }
        val row = denied.page().items.single()
        assertEquals("permission.OVERLAY", row.id)
        assertEquals("Aufnahme nach Geräteneustart fortsetzen", row.label)
        assertEquals(context.getString(R.string.onboarding_restart_resume_body), row.value)
        assertFalse(row.enabled)
        denied.action(row.id, "")

        val granted = NativeFormEntries("", NativePage)
        granted.restartPermission(context, granted = true, ready = true) { error("Already granted") }
        assertTrue(granted.page().items.isEmpty())
        granted.action("permission.OVERLAY", "")
    }
}
