package app.smallthingz.reverb

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

/** Observe the arguments delivered to the audio transport without creating an AudioTrack. */
@Implements(TimelineAudioPreviewController::class, isInAndroidSdk = false)
class HomeFineShuttleProbe {
    var pinned: ReverbService.TimelineSnapshot? = null
    var position = Double.NaN
    var rate = Float.NaN
    var from = Double.NaN
    var until = Double.NaN
    var afterStart: (() -> Unit)? = null
    var afterStop: (() -> Unit)? = null
    var stops = 0

    @Implementation fun startShuttle(snapshot: ReverbService.TimelineSnapshot, atSeconds: Double,
                                     rate: Float, fromSeconds: Double, untilSeconds: Double) {
        pinned = snapshot
        updateShuttle(atSeconds, rate, fromSeconds, untilSeconds)
        afterStart.also { afterStart = null }?.invoke()
    }
    @Implementation fun updateShuttle(atSeconds: Double, rate: Float, fromSeconds: Double, untilSeconds: Double) {
        position = atSeconds
        this.rate = rate
        from = fromSeconds
        until = untilSeconds
    }
    @Implementation fun stopShuttle() {
        stops++
        afterStop.also { afterStop = null }?.invoke()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [HomeClearServiceShadow::class, HomeFineShuttleProbe::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService", "app.smallthingz.reverb.TimelineAudioPreviewController"])
class NativeHomeFineSeekOwnerTest : HomeDurationFixture() {
    private fun model() = requireNotNull(screen.page().items.single { it.kind == "fine-seek" }.fineSeek)

    @Test fun retiredGesturesCannotStopTheNewEndpointShuttleOnTheSamePin() {
        openRange(60.0)
        select(true, 50.00000001)
        select(false, 10.00000001)
        val draft = ReflectionHelpers.getField<Any>(screen, "draft")
        val snapshot = ReflectionHelpers.getField<ReverbService.TimelineSnapshot>(draft, "snapshot")
        val preview = ReflectionHelpers.getField<NativeHomeRangePreview>(draft, "preview")
        val audio = Shadow.extract<HomeFineShuttleProbe>(
            ReflectionHelpers.getField<TimelineAudioPreviewController>(preview, "player"))
        val original = model()
        val gesture = requireNotNull(original.begin(.5f))
        assertSame(snapshot, audio.pinned)
        assertEquals(10.0, audio.from, 0.0)
        assertEquals(50.0, audio.until, 0.0)
        assertTrue(gesture.commit(1f, .04f))
        assertEquals(50.00000001, endpoint(true), 0.0)
        assertTrue(gesture.shuttle(.75f, .25f))
        assertEquals(11.25, audio.position, 0.0)
        assertEquals(.75f, audio.rate, 0f)
        assertEquals(11.0, audio.from, 0.0)
        assertSame(original.interactionKey, model().interactionKey)

        select(true)
        assertEquals(1, audio.stops)
        assertNull(original.begin(1f))
        val replacement = requireNotNull(model().begin(-.25f))
        assertSame(snapshot, audio.pinned)
        assertEquals(50.0, audio.position, 0.0)
        assertFalse(gesture.commit(1f, .04f))
        assertFalse(gesture.finish())
        gesture.cancel()
        assertEquals(1, audio.stops)
        assertTrue(replacement.commit(-1f, .04f))
        assertEquals(49.0, endpoint(true), 0.0)

        val owned = model()
        val beforeWheel = owned.captureAdmission()
        assertTrue(beforeWheel())
        val wheel = requireNotNull(screen.page().items.single { it.id == "range.duration" }.durationWheel)
        val edit = requireNotNull(wheel.begin())
        assertFalse(beforeWheel())
        val wheelOwnedModel = model()
        val duringWheel = wheelOwnedModel.captureAdmission()
        assertFalse(duringWheel())
        edit.finish(null)
        assertSame(wheelOwnedModel.interactionKey, model().interactionKey)
        assertFalse(duringWheel())
        assertFalse(beforeWheel())
        assertTrue(model().captureAdmission()())
        assertEquals(2, audio.stops)
        assertFalse(replacement.shuttle(-1f, 0f))
        assertNull(owned.begin(1f))
        val last = requireNotNull(model().begin(-1f))
        screen.stop()
        assertEquals(3, audio.stops)
        assertFalse(last.finish())
        assertFalse(last.commit(.5f, 0f))
    }

    @Test fun failingHomeStartPreservesPrimaryAndDoesNotRetireReentrantReplacement() {
        openRange(60.0)
        select(true, 50.0)
        select(false, 10.0)
        val draft = ReflectionHelpers.getField<Any>(screen, "draft")
        val fine = ReflectionHelpers.getField<Any>(draft, "fine")
        val preview = ReflectionHelpers.getField<NativeHomeRangePreview>(draft, "preview")
        val audio = Shadow.extract<HomeFineShuttleProbe>(
            ReflectionHelpers.getField<TimelineAudioPreviewController>(preview, "player"))
        val binding = model()
        val primary = IllegalStateException("start")
        val secondary = IllegalArgumentException("cleanup")
        lateinit var failedOwner: app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
        lateinit var replacement: app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
        val stops = audio.stops
        audio.afterStart = {
            // begin never returns this resource to the caller. Retain it only to challenge
            // late delivery after the exception, without replacing the production controller.
            failedOwner = ReflectionHelpers.getField(fine, "active")
            throw primary
        }
        audio.afterStop = {
            replacement = requireNotNull(binding.begin(-.25f))
            throw secondary
        }
        val thrown = runCatching { binding.begin(.5f) }.exceptionOrNull()
        assertSame(primary, thrown)
        assertSame(secondary, primary.suppressed.single())
        assertNotSame(failedOwner, replacement)
        assertEquals(stops + 1, audio.stops)
        assertFalse(failedOwner.commit(1f, .04f))
        assertFalse(failedOwner.shuttle(.75f, 1f))
        assertFalse(failedOwner.finish())
        failedOwner.cancel()
        assertEquals(10.0, endpoint(false), 0.0)
        assertEquals(-.25f, audio.rate, 0f)
        assertEquals(stops + 1, audio.stops)
        assertTrue(replacement.commit(1f, .04f))
        assertTrue(replacement.shuttle(.75f, .25f))
        assertEquals(11.0, endpoint(false), 0.0)
        assertEquals(11.25, audio.position, 0.0)
        replacement.cancel()
        assertEquals(stops + 2, audio.stops)
    }
}
