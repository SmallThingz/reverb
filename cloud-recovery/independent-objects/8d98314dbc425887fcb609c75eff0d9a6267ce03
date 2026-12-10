package app.smallthingz.reverb

import android.app.Application
import android.graphics.Rect
import android.view.FocusFinder
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeDirectionalFocusTest {
    private val context = RuntimeEnvironment.getApplication()
    private val root = FrameLayout(context).apply {
        isFocusable = false
        layout(0, 0, 13_100, 200)
    }

    private fun <T : View> place(control: T, bounds: Rect): T {
        root.addView(control)
        control.isFocusableInTouchMode = true
        control.layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
        return control
    }

    private val source = place(Button(context), Rect(0, 0, 10, 10))

    private fun next(direction: Int) = FocusFinder.getInstance().findNextFocus(root, source, direction)

    @Test fun horizontalBeamWinsEvenWhenFartherThanDiagonalCandidate() {
        place(EditText(context), Rect(11, 11, 21, 21))
        val inBeam = place(Button(context), Rect(100, 0, 110, 10))
        assertSame(inBeam, next(View.FOCUS_RIGHT))
    }

    @Test fun verticalBeamDoesNotDefeatCompletelyCloserDiagonalCandidate() {
        place(Button(context), Rect(0, 100, 10, 110))
        val diagonal = place(EditText(context), Rect(11, 11, 21, 21))
        assertSame(diagonal, next(View.FOCUS_DOWN))
    }

    @Test fun oppositeDirectionNeverBecomesNextFocus() {
        place(EditText(context), Rect(-20, 0, -10, 10))
        assertNull(next(View.FOCUS_RIGHT))
    }

    @Test fun equalDistanceRetainsPlacementOrder() {
        val first = place(EditText(context), Rect(11, 0, 21, 10))
        place(Button(context), Rect(11, 0, 21, 10))
        assertSame(first, next(View.FOCUS_RIGHT))
    }

    @Test fun integerPixelDistancesRetainTiesAndPreferTheNearerControlAtLargeOffsets() {
        // The 10.9px and 10.1px edges in the original case occupy the same integer layout pixel.
        val first = place(EditText(context), Rect(10, 0, 20, 10))
        val nearer = place(Button(context), Rect(10, 0, 20, 10))
        assertSame(first, next(View.FOCUS_RIGHT))

        // A single pixel breaks the tie. Move the first control one pixel farther away.
        first.offsetLeftAndRight(1)
        assertSame(nearer, next(View.FOCUS_RIGHT))

        // 13 * 13_000² exceeds Int.MAX_VALUE while 13 * 12_000² still fits.
        first.offsetLeftAndRight(12_999)
        nearer.offsetLeftAndRight(12_000)
        assertSame(nearer, next(View.FOCUS_RIGHT))
    }
}
