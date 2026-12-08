package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import android.content.Context
import android.content.res.Configuration
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NativeIncidentTranslationTest {
    private fun frenchContext(): Context {
        val app = RuntimeEnvironment.getApplication()
        return app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocale(Locale.FRENCH)
        })
    }

    @Test fun selectedConfirmationUsesIncidentCountAndFrenchActions() {
        val context = frenchContext()
        for (count in listOf(1, 2)) {
            val form = NativeFormEntries("", NativePage)
            form.incidentDeleteConfirmation(context, count, false, true, {}, {})
            val sheet = requireNotNull(form.page().sheet)
            val actions = sheet.actions.associateBy { it.id }
            assertEquals(context.resources.getQuantityString(R.plurals.incidents_selected, count, count),
                sheet.message)
            assertEquals("Annuler", actions.getValue("cancel").label)
            assertEquals("Supprimer", actions.getValue("confirm.delete").label)
        }
    }

    @Test fun clearAllKeepsItsOwnPrompt() {
        val context = frenchContext()
        val form = NativeFormEntries("", NativePage)
        form.incidentDeleteConfirmation(context, 2, true, false, {}, {})
        val sheet = requireNotNull(form.page().sheet)
        assertEquals(context.getString(R.string.incidents_clear_all_detail), sheet.message)
        assertEquals(false, sheet.actions.single { it.id == "confirm.delete" }.enabled)
    }
}
