package app.smallthingz.reverb.nativeui

import android.app.Application
import android.graphics.Paint
import android.graphics.Typeface
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReverbTextStyleTest {
    @Test
    fun freshAppOverridesDoNotAcquireMaterialTrackingOrUntrimmedLeading() {
        val title = ReverbAndroidTypography.Role.TITLE_MEDIUM
        assertEquals(0f, title.tracking, 0f)
        assertEquals(Typeface.DEFAULT, title.family)
        assertFalse(title.centered)
        assertTrue(title.trimEdges)

        val inherited = ReverbAndroidTypography.Role.TITLE_SMALL
        assertEquals(0.1f, inherited.tracking, 0f)
        assertEquals(Typeface.SANS_SERIF, inherited.family)
        assertTrue(inherited.centered)
        assertFalse(inherited.trimEdges)
        assertEquals(600, ReverbAndroidTypography.Role.LABEL_LARGE.weight)
    }

    @Test
    fun nonlinearScalingPreservesLineHeightRatioAndConvertsTrackingIndependently() {
        val requestedSp = mutableListOf<Float>()
        val scale = object : ReverbAndroidTypography.Scale {
            override fun fontScale() = 1.3f
            override fun spToPixels(sp: Float): Float {
                requestedSp += sp
                return when (sp) {
                    14f -> 36f
                    0.1f -> 0.4f
                    else -> error("Unexpected direct SP conversion: $sp")
                }
            }
            override fun pixelsToSp(px: Float): Float {
                assertEquals(36f, px, 0f)
                return 14f
            }
        }
        val actual = ReverbAndroidTypography.Role.LABEL_LARGE.resolve(scale)
        assertEquals(36f, actual.size, 0f)
        assertEquals(20f / 14f * 36f, actual.height, 0.00001f)
        assertEquals(0.4f / 36f, actual.tracking, 0.00001f)
        assertEquals(listOf(14f, 0.1f), requestedSp)
    }

    @Test
    fun nonScalingPathUsesTheExplicitLineHeightConversion() {
        val scale = object : ReverbAndroidTypography.Scale {
            override fun fontScale() = 1.05f
            override fun spToPixels(sp: Float) = sp * 2.5f
            override fun pixelsToSp(px: Float): Float = error("Nonlinear path must not run")
        }
        val actual = ReverbAndroidTypography.Role.BODY_MEDIUM.resolve(scale)
        assertEquals(35f, actual.size, 0f)
        assertEquals(50f, actual.height, 0f)
        assertEquals(0f, actual.tracking, 0f)
    }

    @Test
    fun proportionalLeadingKeepsOuterMetricsWhileChangingInteriorBaselines() {
        assertEquals(
            listOf(-13, -18, 6, 4),
            leading(24f, false, true),
        )
    }

    @Test
    fun centeredLeadingUsesCeilingForFractionalPhysicalHeight() {
        assertEquals(
            listOf(-17, -17, 8, 8),
            leading(24.01f, true, false),
        )
    }

    @Test
    fun fixedTrimmedHeightRetainsFirstAndLastGlyphExtentsWhenRequestedHeightIsSmaller() {
        assertEquals(
            listOf(-13, -9, 1, 4),
            leading(10f, true, true),
        )
    }
    private fun leading(height: Float, centered: Boolean, trim: Boolean): List<Int> {
        val span = ReverbAndroidTypography.Leading(height, centered, trim)
        val lines = (0..2).map { index ->
            Paint.FontMetricsInt().apply {
                ascent = -13
                descent = 4
                span.chooseHeight("abc", index, index + 1, 0, 0, this)
            }
        }
        return listOf(lines.first().ascent, lines[1].ascent, lines[1].descent, lines.last().descent)
    }
}
