package app.smallthingz.reverb

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "fr")
class NativeSettingsTranslationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun themeChoicesUseTheFrenchComponentLabels() {
        assertEquals("Système", context.getString(settingsThemeLabel(AppThemeMode.SYSTEM)))
        assertEquals("Clair", context.getString(settingsThemeLabel(AppThemeMode.LIGHT)))
        assertEquals("Sombre", context.getString(settingsThemeLabel(AppThemeMode.DARK)))
    }

    @Test fun retentionUsesFrenchTimeAndDefaultSizeLabels() {
        assertEquals("Temps", context.getString(settingsRetentionLabel(RetentionMode.TIME)))
        assertEquals("Size", context.getString(settingsRetentionLabel(RetentionMode.SIZE)))
    }
}
