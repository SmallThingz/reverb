package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.hasAllFilesAccess
import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AllFilesAccessTest {
    @Test fun emptyVolumesAreUnavailableAndAVisibleVolumeUsesTheCurrentGrant() {
        val app = RuntimeEnvironment.getApplication()
        val appOps = shadowOf(checkNotNull(app.getSystemService(AppOpsManager::class.java)))
        val op = checkNotNull(AppOpsManager.permissionToOp(Manifest.permission.MANAGE_EXTERNAL_STORAGE))
        ShadowEnvironment.reset()
        appOps.setMode(op, app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED)
        assertFalse(hasAllFilesAccess())

        ShadowEnvironment.addExternalDir("all-files-primary")
        assertTrue(hasAllFilesAccess())

        appOps.setMode(op, app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_IGNORED)
        assertFalse(hasAllFilesAccess())
    }
}
