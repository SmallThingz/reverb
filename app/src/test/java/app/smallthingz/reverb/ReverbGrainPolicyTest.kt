package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.app.Application
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReverbGrainPolicyTest {
    @Test fun recipeReuseRequiresMatchingMaterialFillEdgeAndDensity() {
        val view = View(RuntimeEnvironment.getApplication())
        val fill = 0xfffcfcfc.toInt()
        val edge = 0x241d1b20
        val key = (1 shl 8) or 51
        view.background = ReverbMaterialBinding(arrayOf<Drawable>(ColorDrawable(fill)), fill, edge, key, 2f)
        assertTrue(ReverbMaterialBinding.matches(view, fill, edge, key, 2f))
        assertFalse(ReverbMaterialBinding.matches(view, Color.WHITE, edge, key, 2f))
        assertFalse(ReverbMaterialBinding.matches(view, fill, Color.BLACK, key, 2f))
        assertFalse(ReverbMaterialBinding.matches(view, fill, edge, key xor (1 shl 8), 2f))
        assertFalse(ReverbMaterialBinding.matches(view, fill, edge, (1 shl 8) or 128, 2f))
        assertFalse(ReverbMaterialBinding.matches(view, fill, edge, key, 1f))
        view.clipToOutline = true
        ReverbMaterialBinding.release(view)
        assertNull(view.background)
        assertFalse(view.clipToOutline)
    }

    @Test fun genericFlatBackgroundKeepsItsIdentityAndClipPolicy() {
        val view = View(RuntimeEnvironment.getApplication())
        val plain = ColorDrawable(Color.WHITE)
        view.background = plain
        view.clipToOutline = true
        assertFalse(ReverbMaterialBinding.matches(view, Color.WHITE, 0, 0, 1f))
        ReverbMaterialBinding.release(view)
        assertSame(plain, view.background)
        assertTrue(view.clipToOutline)
    }
}
