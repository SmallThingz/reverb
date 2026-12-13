package app.smallthingz.reverb

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [ServiceCompatibleTileShadow::class])
class TileAbiTest {
    @Test fun requiredComponentsRetainNamesSlotsAndRestrictedSystemBinding() {
        val app = RuntimeEnvironment.getApplication()
        val names = listOf("LoopingQuickSaveTileService", "OneShotQuickSaveTileService") + (3..8).map { "QuickSaveTile$it" }
        names.forEachIndexed { slot, name ->
            val type = quickSaveTileClass(slot)
            assertEquals("app.smallthingz.reverb.$name", type.name)
            assertSame(QuickSaveTileService::class.java, type.superclass)
            val getter = type.getDeclaredMethod("getOptionSlot").apply { isAccessible = true }
            val instance = type.getConstructor().newInstance()
            try {
                assertEquals(slot, getter.invoke(instance))
                @Suppress("DEPRECATION")
                val info = app.packageManager.getServiceInfo(ComponentName(app, type), PackageManager.MATCH_DISABLED_COMPONENTS)
                assertFalse(info.enabled)
                assertTrue(info.exported)
                assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", info.permission)
            } finally { instance.onDestroy() }
        }
    }
}
