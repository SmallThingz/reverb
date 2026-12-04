package app.smallthingz.reverb

import android.content.Context
import android.graphics.Picture
import androidx.activity.BackEventCompat
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
            press()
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
}
