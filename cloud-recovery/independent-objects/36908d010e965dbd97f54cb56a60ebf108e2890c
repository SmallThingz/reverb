package app.smallthingz.reverb

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import app.smallthingz.nativecomponents.reverb.AboutBrandView
import app.smallthingz.nativecomponents.reverb.AboutContentColumn
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ar-rEG-ldrtl-mdpi")
class AboutContentLayoutTest {
    @Test fun linkedSheetKeepsPhysicalCenterAndLocalizedTargetsInRtl() {
        val context: Context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.NativeAboutLight)
        val root = LayoutInflater.from(context).inflate(R.layout.native_about_sheet, null) as ScrollView
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL
        val column = root.getChildAt(0) as AboutContentColumn
        val mark = requireNotNull(root.findViewById<AboutBrandView>(R.id.about_brand))
        val name = requireNotNull(root.findViewById<TextView>(R.id.about_name))
        val handle = requireNotNull(root.findViewById<View>(R.id.about_handle))
        assertSame(column, mark.parent)
        assertSame(column, requireNotNull(root.findViewById<View>(R.id.about_repository)).parent)
        assertEquals(context.getString(R.string.app_name), mark.contentDescription)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, mark.importantForAccessibility)
        assertTrue(name.isAccessibilityHeading)
        assertEquals(context.getString(R.string.close), handle.contentDescription)
        assertTrue(handle.isClickable && handle.isFocusable)
        requireNotNull(root.findViewById<View>(R.id.about_version)).visibility = View.INVISIBLE
        column.setPadding(11, column.paddingTop, 18, column.paddingBottom)
        root.measure(View.MeasureSpec.makeMeasureSpec(206, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        assertEquals(View.LAYOUT_DIRECTION_RTL, column.layoutDirection)
        assertEquals(104, mark.width)
        assertEquals(104, mark.height)
        assertEquals(48, mark.left) // 11 + roundToInt((177 - 104) / 2f)
        for (index in 0 until column.childCount) {
            val child = column.getChildAt(index)
            if (child.visibility != View.GONE)
                assertEquals(11 + ((177 - child.width) / 2f).roundToInt(), child.left)
        }
    }
}
