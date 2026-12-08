package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Picture
import androidx.activity.BackEventCompat
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.util.ReflectionHelpers

class NativeActivityPanelBackRevocationTest : InlineLibraryPlaybackFixture() {
    private fun startLibraryBack(): NativeScreenMotion {
        assertEquals("library", activity.nativeScreenRoute())
        assertTrue(library.previewsRouteBack)
        val motion = ReflectionHelpers.getField<NativeScreenMotion>(activity, "motion")
        assertTrue(motion.isAttachedToWindow && motion.hasWindowFocus())
        // The fixture keeps JNI painting headless. Supply only the inert destination picture.
        motion.preview = { Picture() }
        gesture(.4f)
        assertTrue(motion.ownsPanelBack)
        assertFalse(motion.closingToHome)
        return motion
    }

    private fun deliverLateInvoke() {
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(
            BackEventCompat(0f, 0f, .9f, BackEventCompat.EDGE_LEFT))
        press()
    }

    @Test fun sameLibraryNotificationRevokesBackBeforeReplacementCatalogProof() {
        val motion = startLibraryBack()
        val proof = CompletableDeferred<List<RecordingEntity>>()
        var awaitingProof = false
        val refresh: suspend (Context) -> List<RecordingEntity> = {
            awaitingProof = true
            proof.await()
        }
        ReflectionHelpers.setField(library, "refreshRecordings", refresh)
        try {
            openFromNotification(b)
            idle()
            assertTrue(awaitingProof)
            assertNull(detail)
            assertTrue("Only the incoming intent can revoke Back before proof", library.previewsRouteBack)
            assertFalse(motion.moving)
            deliverLateInvoke()
            assertEquals("library", activity.nativeScreenRoute())
            assertFalse(motion.moving)
            noStart()

            proof.complete(listOf(a, b))
            idle()
            val replacement = checkNotNull(detail)
            assertEquals(b, replacement.row)
            expectStart(b)
            mount(replacement)
            frame()
            pressAttachedDetailBack()
            frame()
            assertNull(detail)
            assertEquals("library", activity.nativeScreenRoute())
            noStart()
        } finally {
            proof.cancel()
        }
    }

    @Test fun pauseRevokesTrackedPanelBackAndResumeAcceptsAFreshGesture() {
        val motion = startLibraryBack()
        controller.pause()
        assertEquals(Lifecycle.State.STARTED, activity.lifecycle.currentState)
        assertTrue("Exercise pause before any window-focus loss", motion.hasWindowFocus())
        assertFalse(motion.moving)
        deliverLateInvoke()
        assertEquals("library", activity.nativeScreenRoute())
        assertFalse(motion.moving)

        controller.resume()
        assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
        gesture(1f)
        assertTrue(motion.ownsPanelBack)
        press()
        assertFalse(motion.moving)
        assertEquals("home", activity.nativeScreenRoute())
        assertFalse(activity.isFinishing)
    }

    @Test fun backStartedBeforeFirstLibraryFrameCannotCollapseTheNotificationDetail() {
        val motion = startLibraryBack()
        val dispatcher = activity.onBackPressedDispatcher
        dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 1f, BackEventCompat.EDGE_LEFT))
        press()
        assertEquals("home", activity.nativeScreenRoute())

        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        val previous = library
        val proof = CompletableDeferred<List<RecordingEntity>>()
        val refresh: suspend (Context) -> List<RecordingEntity> = { proof.await() }
        // Route acceptance precedes start() of the new Library. Install the fixture's catalog
        // and range IO boundaries there, while this notification still owns the first scan.
        val movementChanged = motion.movementChanged
        motion.movementChanged = {
            movementChanged()
            if (routes.current == "library" && library === previous) {
                library = ReflectionHelpers.callInstanceMethod(activity, "owner",
                    ReflectionHelpers.ClassParameter.from(String::class.java, "library"))
                for (field in listOf("knownRecordings", "openDetail")) {
                    ReflectionHelpers.setField(library, field, ReflectionHelpers.getField<Any>(previous, field))
                }
                ReflectionHelpers.setField(library, "refreshRecordings", refresh)
            }
        }
        try {
            try { openFromNotification(b) } finally { motion.movementChanged = movementChanged }
            assertEquals(listOf("home", "library"), routes.snapshot())
            assertNull("The Activity has not presented Library's first frame",
                ReflectionHelpers.getField<NativePage?>(activity, "presented"))
            assertTrue(library !== previous && library.previewsRouteBack)
            assertNull(detail)
            gesture(.4f)
            val ownerAtStart = ReflectionHelpers.getField<NativeScreen<NativePage>?>(activity, "trackedPanel")

            proof.complete(listOf(a, b))
            idle()
            val replacement = checkNotNull(detail)
            assertEquals(b, replacement.row)
            expectStart(b)
            assertFalse(library.previewsRouteBack)
            deliverLateInvoke()
            assertSame("The earlier panel Back reached the notification detail", replacement, detail)
            assertSame("Library accepted the gesture before its first frame", library, ownerAtStart)
            assertEquals(listOf("home", "library"), routes.snapshot())

            frame()
            ReflectionHelpers.getField<ValueAnimator?>(motion, "animator")?.end()
            assertEquals("library", activity.nativeScreenRoute())
            press()
            assertNull("Fresh Back must dismiss the same detail", detail)
            assertEquals(listOf("home", "library"), routes.snapshot())
            noStart()
        } finally {
            proof.cancel()
        }
    }
}
