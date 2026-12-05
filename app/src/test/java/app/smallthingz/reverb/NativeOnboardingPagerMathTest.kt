package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.OnboardingViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeOnboardingPagerMathTest {
    @Test
    fun currentPageKeepsEarlierPageAtHalfButClosestSnapUsesLaterBound() {
        assertEquals(0, page(500, 1000))
        assertEquals(1, page(501, 1000))
        assertEquals(1, page(1500, 1000))
        assertEquals(2, page(1501, 1000))
        assertEquals(500f, snap(500L), 0f)
    }

    @Test
    fun lowVelocityUsesStrictHalfPageOverflowAndInclusive56DpThreshold() {
        val offset = 600L
        assertEquals(400f, snap(offset, downX = -55f), 0f)
        assertEquals(-600f, snap(offset, downX = -56f), 0f)
        assertEquals(-600f, snap(offset, downX = -500f), 0f)
        assertEquals(400f, snap(offset, downX = -501f), 0f)
        assertEquals(-600f, snap(offset, downX = -1056f), 0f)
        assertEquals(400f, snap(offset, downX = -1501f), 0f)
    }

    @Test
    fun flingThresholdIsDensityScaledAndOverridesGestureDirection() {
        val offset = 600L
        assertEquals(-600f, snap(offset, velocity = 399f, downX = -56f), 0f)
        assertEquals(400f, snap(offset, velocity = 400f, downX = 56f), 0f)
        assertEquals(-600f, snap(offset, velocity = -400f, downX = -56f), 0f)
        assertEquals(-600f, snap(offset, velocity = 799f, downX = -112f, density = 2f), 0f)
        assertEquals(400f, snap(offset, velocity = 800f, downX = 112f, density = 2f), 0f)
    }

    @Test
    fun rtlReversesGestureSnapDirectionButNotLogicalVelocityDirection() {
        val offset = 600L
        assertEquals(400f, snap(offset, downX = 501f, rtl = true), 0f)
        assertEquals(-600f, snap(offset, downX = -501f, rtl = true), 0f)
        assertEquals(400f, snap(offset, velocity = 400f, downX = -501f, rtl = true), 0f)
    }

    @Test
    fun snapBoundsUseVisiblePagesAndClampAtEitherEnd() {
        assertEquals(packed(-250f, 750f),
            OnboardingViewport.snapBounds(1250, 1000, true, true, true))
        assertEquals(packed(0f, 0f),
            OnboardingViewport.snapBounds(1000, 1000, true, true, true))
        assertEquals(packed(0f, 0f),
            OnboardingViewport.snapBounds(0, 1000, true, false, false))
        assertEquals(packed(0f, 0f),
            OnboardingViewport.snapBounds(2000, 1000, false, true, true))
    }

    @Test
    fun smallPagesCapPositionThresholdAndMeasuredZeroWidthSelectsFinalPage() {
        assertEquals(0.5f, OnboardingViewport.positionThresholdFraction(50, 1f), 0f)
        assertEquals(0.112f, OnboardingViewport.positionThresholdFraction(1000, 2f), 0f)
        assertTrue(OnboardingViewport.positionThresholdFraction(0, 1f).isNaN())
        assertEquals(2, page(0, 0))
    }

    @Test
    fun animationClampsOnlyTowardTargetAsReleasedSnapDoes() {
        assertEquals(50f, OnboardingViewport.coerceAnimationValue(75f, 50f), 0f)
        assertEquals(-25f, OnboardingViewport.coerceAnimationValue(-25f, 50f), 0f)
        assertEquals(-50f, OnboardingViewport.coerceAnimationValue(-75f, -50f), 0f)
        assertEquals(25f, OnboardingViewport.coerceAnimationValue(25f, -50f), 0f)
        assertEquals(0f, OnboardingViewport.coerceAnimationValue(25f, 0f), 0f)
    }

    private fun page(offset: Long, width: Int) = OnboardingViewport.viewportPage(OnboardingViewport.geometry(offset, width))

    private fun packed(lower: Float, upper: Float) =
        (upper.toRawBits().toLong() shl 32) or (lower.toRawBits().toLong() and 0xffffffffL)

    private fun snap(
        offset: Long,
        velocity: Float = 0f,
        downX: Float = 0f,
        density: Float = 1f,
        rtl: Boolean = false,
    ) = OnboardingViewport.snapDistance(offset, 1000, true, true, velocity, downX, 0f, density, rtl)
}
