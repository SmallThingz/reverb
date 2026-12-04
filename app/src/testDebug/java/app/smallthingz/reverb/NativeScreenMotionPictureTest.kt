package app.smallthingz.reverb

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeScreenMotionPictureTest {
    @Test fun outgoingFrameRetainsContentSizeAndPixels() {
        val motion = NativeScreenMotion(RuntimeEnvironment.getApplication())
        motion.content.layout(0, 0, 83, 47)
        motion.content.setBackgroundColor(Color.RED)
        val frame = motion.recordContent()
        assertEquals(83, frame.width)
        assertEquals(47, frame.height)
        val bitmap = Bitmap.createBitmap(83, 47, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawPicture(frame)
            assertEquals(Color.RED, bitmap.getPixel(82, 46))
        } finally {
            bitmap.recycle()
        }
    }
}
