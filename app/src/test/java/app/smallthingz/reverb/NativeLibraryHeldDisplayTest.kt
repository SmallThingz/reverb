package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.PlaybackPositionAnchor
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import androidx.activity.ComponentActivity
import java.nio.ByteBuffer
import java.time.Duration
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryHeldDisplayTest {
    // Real range owner + real renderer output. Read line geometry, not shadow Canvas pixels.
    @Test fun forcedDrawUsesHeldDisplayWithoutStoppingTheTransport() {
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val scope = MainScope()
        val row = RecordingEntity("fixture:A", "A.wav", "audio/wav", 1, 1000, 80, "PCM",
            RecordingStorageType.FILE, "fixture", fileIdentity = "fixture-inode")
        val range = NativeLibraryRange(owner.get(), row, "held.range", scope, {}, { throw it })
        val view = range.view
        val image = Bitmap.createBitmap(1000, 64, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        try {
            view.layout(0, 0, image.width, image.height)
            view.samples(floatArrayOf(.3f), floatArrayOf(.6f))
            val output = ReflectionHelpers.getField<ByteBuffer>(view, "geometry")
            fun x(): Float {
                output.putFloat(0, Float.NaN)
                view.draw(canvas)
                return output.getFloat(0)
            }
            fun advance(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
            val start = SystemClock.elapsedRealtime()
            val anchor = PlaybackPositionAnchor(100, start, true, 1000, 4, "A")
            val live = RecordingPlaybackState(row, prepared = true, playing = true, positionMillis = 100,
                durationMillis = 1000, playbackAnchor = anchor)
            range.playback(live)
            advance(50)
            assertEquals(150f, x(), .001f)
            range.setResumed(false)
            advance(100)
            assertEquals(150f, x(), .001f)
            val next = anchor.copy(positionMillis = 550, sampledAtElapsedRealtimeMillis = SystemClock.elapsedRealtime())
            range.playback(live.copy(positionMillis = 550, playbackAnchor = next))
            assertEquals(550, range.cursor) // The service delivery is not a physical presentation.
            assertEquals(150f, x(), .001f)
            advance(100)
            assertEquals(650, next.positionAt(SystemClock.elapsedRealtime()))
            assertEquals(150f, x(), .001f)
            range.setResumed(true)
            range.playback(live.copy(positionMillis = 550, playbackAnchor = next))
            assertEquals(650f, x(), .001f)
            range.setResumed(false)
            view.bindLibrary(1000, 0, 1000, null, false)
            assertTrue(x().isNaN())
            val stale = next.copy(epoch = 1, positionMillis = 300, playing = false)
            view.bindLibrary(1000, 0, 1000, stale, false)
            assertTrue(x().isNaN())
            view.bindLibrary(1000, 0, 1000, stale, true) // mode is a different ordering domain
            assertEquals(300f, x(), .001f)
        } finally {
            try { range.close() } finally { scope.cancel(); image.recycle(); owner.pause().stop().destroy() }
        }
    }
}
