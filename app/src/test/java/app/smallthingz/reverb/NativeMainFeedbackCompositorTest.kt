package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.smallthingz.reverb.nativeui.CatalogApplicationShadow
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ReverbApplication::class, qualifiers = "en-w400dp-h800dp-mdpi",
    shadows = [CatalogApplicationShadow::class], instrumentedPackages = ["app.smallthingz.reverb.ReverbApplication"])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeMainFeedbackCompositorTest {
    private lateinit var activity: MainActivity
    private val motion: NativeScreenMotion get() = ReflectionHelpers.getField(activity, "motion")
    private val shell: FrameLayout get() = activity.findViewById(android.R.id.content)
    private val animator: ValueAnimator get() = requireNotNull(ReflectionHelpers.getField<ValueAnimator?>(motion, "animator"))
    private val main = shadowOf(Looper.getMainLooper())
    private val message = "Compositor feedback"
    private val row = RecordingEntity("/fixture/a.wav", "A.wav", "audio/wav", 1, 2000, 32044,
        "PCM", RecordingStorageType.FILE, "/fixture", "a")

    private val frameInterval = Duration.ofMillis(16)

    private fun frames(count: Int = 1) = repeat(count) {
        if (ShadowChoreographer.isPaused()) {
            ShadowSystemClock.advanceBy(frameInterval)
            main.idle()
        } else {
            main.idleFor(frameInterval)
        }
    }

    private fun withMain(route: String, exercise: (ActivityController<MainActivity>) -> Unit) {
        val prefs = getRecorderPreferences(RuntimeEnvironment.getApplication())
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val scale = ValueAnimator.getDurationScale()
        val previousPaused = ShadowChoreographer.isPaused()
        val previousDelay = ShadowChoreographer.getFrameDelay()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        try {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app).declareComponentUnbindable(ComponentName(app, ReverbService::class.java))
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            setScale.invoke(null, 1f)
            ShadowChoreographer.setPaused(false)
            val stack = if (route == "home") arrayListOf("home") else arrayListOf("home", route)
            controller.create(Bundle().apply { putStringArrayList(NATIVE_ROUTES, stack) })
            activity = controller.get()
            if (route == "library") {
                val library = ReflectionHelpers.callInstanceMethod<NativeLibraryScreen>(activity, "owner",
                    ReflectionHelpers.ClassParameter.from(String::class.java, "library"))
                val catalog: suspend (Context) -> List<RecordingEntity> = { listOf(row) }
                val submit: (Context, List<RecordingEntity>) -> Deferred<RecordingDeletionBatchResult> = { _, rows ->
                    CompletableDeferred(RecordingDeletionBatchResult(rows.map { true }, false))
                }
                ReflectionHelpers.setField(library, "knownRecordings", catalog)
                ReflectionHelpers.setField(library, "refreshRecordings", catalog)
                ReflectionHelpers.setField(library, "submitDeletion", submit)
            }
            controller.start().resume().visible()
            val decor = activity.window.decorView
            fun placed() = decor.isAttachedToWindow && decor.windowToken != null &&
                decor.isLaidOut && decor.width > 0 && decor.height > 0
            for (frame in 1..10) {
                if (placed()) break
                frames()
            }
            assertTrue("Missing attached, measured $route decor before window focus", placed())
            controller.windowFocusChanged(true)
            frames(3)
            assertEquals(route, activity.nativeScreenRoute())
            assertTrue(motion.isAttachedToWindow && motion.hasWindowFocus() && motion.width > 0 && motion.height > 0)
            assertTrue(AppFeedbackCenter.events.value.isEmpty())
            ShadowChoreographer.setFrameDelay(frameInterval)
            ShadowChoreographer.setPaused(true)
            exercise(controller)
        } finally {
            try { controller.close() } finally {
                ShadowChoreographer.setFrameDelay(previousDelay)
                ShadowChoreographer.setPaused(previousPaused)
                AppFeedbackCenter.events.value.filter { it.message == message }.forEach(AppFeedbackCenter::acknowledgeDisplayed)
                setScale.invoke(null, scale)
                assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
            }
        }
    }

    private fun mountedCard(): FrameLayout? {
        val views = ArrayList<View>()
        shell.findViewsWithText(views, message, View.FIND_VIEWS_WITH_TEXT)
        val labels = views.filterIsInstance<TextView>().filter { it.text.toString() == message }
        assertTrue("Multiple live announcements for one queued event", labels.size <= 1)
        return labels.firstOrNull()?.parent as? FrameLayout
    }

    private fun postVisible(): FrameLayout {
        AppFeedbackCenter.post(message, FeedbackTone.INFO)
        repeat(60) {
            frames()
            mountedCard()?.let { if (it.alpha == 1f && it.height > 0) return it }
        }
        error("Queued feedback did not finish entering the focused ${activity.nativeScreenRoute()} shell")
    }

    private fun navigationInset(value: Int) {
        val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.navigationBars(),
            Insets.of(0, 0, 0, value)).setVisible(WindowInsetsCompat.Type.navigationBars(), true).build()
        ViewCompat.dispatchApplyWindowInsets(shell, insets)
        frames()
    }

    private fun location(view: View) = Rect(0, 0, view.width, view.height).also {
        shell.offsetDescendantRectToMyCoords(view, it)
    }

    private fun checkPlacement(card: FrameLayout, bottom: Int) {
        assertSame("A moving page must retain the live feedback card", card, mountedCard())
        val params = card.layoutParams as FrameLayout.LayoutParams
        assertEquals(18, params.leftMargin)
        assertEquals(18, params.rightMargin)
        assertEquals(bottom, params.bottomMargin)
        val bounds = location(card)
        assertEquals("Physical distance from the full shell bottom", bottom, shell.height - bounds.bottom)
        assertTrue(bounds.left >= 18 && bounds.right <= shell.width - 18 && bounds.height() > 0)
    }

    // Paint the actual card twice. A stale picture or an overlying opaque page cannot
    // reproduce the second color at the same shell pixel, even if it retained the text.
    private fun assertPaintedAboveMotion(card: FrameLayout) {
        val area = location(card)
        val pagePlane = motion.parent as View
        val overlay = card.parent as FrameLayout
        val compositor = pagePlane.parent as FrameLayout
        assertSame(compositor, overlay.parent)
        assertTrue(compositor.indexOfChild(overlay) > compositor.indexOfChild(pagePlane))
        val previous = card.foreground
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        fun sample(color: Int): Int {
            card.foreground = ColorDrawable(color)
            pixel.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(pixel)
            canvas.translate(-area.centerX().toFloat(), -area.centerY().toFloat())
            shell.draw(canvas)
            return pixel.getPixel(0, 0)
        }
        try {
            val red = sample(Color.RED)
            val blue = sample(Color.BLUE)
            assertTrue("Feedback covered at $area, red=$red blue=$blue",
                Color.red(red) > Color.red(blue) && Color.blue(blue) > Color.blue(red))
        } finally { card.foreground = previous; pixel.recycle() }
    }

    private fun startBack() {
        val back = activity.onBackPressedDispatcher
        back.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
        back.dispatchOnBackProgressed(BackEventCompat(0f, 0f, .4f, BackEventCompat.EDGE_LEFT))
        assertTrue(motion.ownsPanelBack && !motion.closingToHome)
    }

    @Test fun systemBackKeepsSettingsPaddingUntilTerminalNavigation() = withMain("settings") {
        val shown = postVisible()
        navigationInset(31)
        checkPlacement(shown, 20)
        val marker = Color.rgb(213, 37, 179)
        shown.foreground = ColorDrawable(marker)
        startBack()
        val picture = ReflectionHelpers.getField<Picture>(motion, "source")
        val source = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(source).drawPicture(picture)
            val cardArea = location(shown)
            val pageArea = location(motion)
            assertNotEquals("Feedback was baked into the outgoing Settings picture", marker,
                source.getPixel(cardArea.centerX() - pageArea.left, cardArea.centerY() - pageArea.top))
        } finally { source.recycle(); shown.foreground = null }
        frames()
        checkPlacement(shown, 20)
        assertPaintedAboveMotion(shown)
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        animator.end()
        assertEquals("settings", activity.nativeScreenRoute())
        checkPlacement(shown, 20)

        startBack()
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(motion.closingToHome)
        assertEquals("System Back still owns Settings before its terminal frame", 20,
            (shown.layoutParams as FrameLayout.LayoutParams).bottomMargin)
        frames()
        assertTrue(motion.closingToHome)
        checkPlacement(shown, 20)
        assertPaintedAboveMotion(shown)
        animator.end()
        frames()
        assertEquals("home", activity.nativeScreenRoute())
        checkPlacement(shown, 104)
    }

    @Test fun feedbackReturnsToHomePaddingImmediatelyOnSettingsClose() = withMain("settings") {
        val shown = postVisible()
        checkPlacement(shown, 20)
        val back = requireNotNull(motion.content.findViewWithTag<View>("nav:back"))
        assertTrue(back.isShown && back.isEnabled)
        assertTrue(back.performClick())
        assertEquals("home", activity.nativeNavigationObservation()?.first)
        assertEquals(104, (shown.layoutParams as FrameLayout.LayoutParams).bottomMargin)
        frames()
        checkPlacement(shown, 104)
    }

    @Test fun acceptedLibraryAndIncidentsToolbarBackSurvivesFocusLossBeforeTheNextFrame() {
        for ((route, tag) in listOf("library" to "nav:back", "incidents" to "back")) {
            withMain(route) { controller ->
                val back = requireNotNull(motion.content.findViewWithTag<View>(tag))
                assertTrue(back.isShown && back.isEnabled)
                controller.windowFocusChanged(false)
                back.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null)
                assertEquals("A new click after focus loss must leave $route current", route,
                    activity.nativeNavigationObservation()?.first)
                controller.windowFocusChanged(true)
                controller.pause()
                back.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null)
                assertEquals("A new click while paused must leave $route current", route,
                    activity.nativeNavigationObservation()?.first)
                controller.resume().windowFocusChanged(true)
                assertSame(back, motion.content.findViewWithTag<View>(tag))
                assertTrue(back.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals("Accepted toolbar Back from $route", "home", activity.nativeNavigationObservation()?.first)
                controller.windowFocusChanged(false)
                frames()
                controller.windowFocusChanged(true)
                frames(16)
                assertEquals("home", activity.nativeScreenRoute())
                val saved = Bundle()
                controller.pause().saveInstanceState(saved)
                assertEquals(listOf("home"), saved.getStringArrayList(NATIVE_ROUTES))
            }
        }
    }

    @Test fun undoDeliveryGateUsesLibraryFlagButLibraryExitStillKeepsPanelPaddingAndZ() = withMain("library") {
        navigationInset(29)
        val recording = requireNotNull(activity.nativeScreenPage()).items.single { it.label == row.displayName }
        assertTrue(activity.dispatchNativeAction(recording.id, "select"))
        frames()
        assertTrue(activity.dispatchNativeAction("library.selection.delete", ""))
        frames(2)
        assertTrue(requireNotNull(activity.nativeScreenPage()).items.any { it.id.endsWith(".undo") })
        AppFeedbackCenter.post(message, FeedbackTone.SUCCESS)
        frames(2)
        assertNull(mountedCard())
        startBack()
        frames()
        assertNull(mountedCard())
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        animator.end()
        frames()
        assertNull(mountedCard())
        assertEquals(message, AppFeedbackCenter.events.value.first().message)

        startBack()
        activity.onBackPressedDispatcher.onBackPressed()
        val acceptedAt = android.os.SystemClock.uptimeMillis()
        val close = animator
        fun assertClosing(stage: String) {
            val active = ReflectionHelpers.getField<ValueAnimator?>(motion, "animator")
            val pose = ReflectionHelpers.getField<Float>(motion, "pose")
            val elapsed = android.os.SystemClock.uptimeMillis() - acceptedAt
            val state = "$stage elapsed=${elapsed}ms playTime=${close.currentPlayTime}/${close.duration} " +
                "route=${activity.nativeNavigationObservation()?.first} pose=$pose sameAnimator=${active === close}"
            assertTrue(state, motion.closingToHome && active === close && pose > 0f)
        }
        assertClosing("Library Back accepted")
        frames(3)
        val shown = requireNotNull(mountedCard()) { "Accepted Library close did not release queued feedback" }
        assertClosing("Feedback mounted before inset dispatch")
        navigationInset(29)
        assertClosing("Inset applied to outgoing Library")
        checkPlacement(shown, 49)
        assertPaintedAboveMotion(shown)
        close.setCurrentFraction(.85f)
        val remaining = ReflectionHelpers.getField<Float>(motion, "pose")
        assertTrue("Expected a positive last portion of Library, observed $remaining", remaining > 0f && remaining < .1f)
        checkPlacement(shown, 49)
        close.end()
        frames()
        checkPlacement(shown, 104)
        assertEquals("home", activity.nativeScreenRoute())
    }

    @Test fun librarySettingsHeaderOpensWithoutABufferTarget() = runBlocking {
        // A hydrated Settings page consumes its buffer target when it reveals Retention.
        // Capture the new owner's target while that read is still behind the real save barrier.
        processSettingsCommitBarrier.runAcceptedSave {
            withMain("library") { controller ->
                val header = requireNotNull(motion.content.findViewWithTag<View>("nav:settings"))
                assertTrue(header.isShown && header.isEnabled)
                assertTrue(header.performClick())
                repeat(30) { if (activity.nativeScreenRoute() != "settings") frames() }
                assertEquals("settings", activity.nativeScreenRoute())
                val page = requireNotNull(activity.nativeScreenPage())
                assertFalse(page.editorsReady)
                assertTrue(page.items.any { it.id == "loading" })

                val saved = Bundle()
                controller.pause().saveInstanceState(saved)
                assertEquals(listOf("home", "settings"), saved.getStringArrayList(NATIVE_ROUTES))
                val settings = requireNotNull(saved.getBundle(NATIVE_SCREEN_STATES)?.getBundle("settings"))
                assertEquals("Library's Settings header must not target either buffer",
                    -1, settings.getInt("buffer_target", Int.MIN_VALUE))
            }
        }
    }

    @Test fun shellLayerOrderRetainsEveryPresentLayerAcrossOverlayStates() = withMain("home") {
        val shown = postVisible()
        navigationInset(23)
        checkPlacement(shown, 104)
        fun open(route: String, during: Int, settled: Int) {
            // Mark the actual two route planes. Their uncovered and covered edges distinguish
            // the Library slide over Home, the Library slide off Settings, and Incidents over Home.
            val old = Color.rgb(29, 74, 133)
            val next = Color.rgb(44, 135, 65)
            val glyphSlot = if (route == "library") {
                val button = requireNotNull(motion.content.findViewWithTag<View>("nav:incidents"))
                Rect(0, 0, button.width, button.height).also { motion.offsetDescendantRectToMyCoords(button, it) }
            } else null
            val previous = motion.content.foreground
            val pixels = Bitmap.createBitmap(motion.width, motion.height, Bitmap.Config.ARGB_8888)
            var firstLibraryAnimator: ValueAnimator? = null
            val firstLibraryDraw = ViewTreeObserver.OnPreDrawListener {
                if (route == "library" && firstLibraryAnimator == null && motion.moving &&
                    ReflectionHelpers.getField<Boolean>(motion, "destinationPresented")) {
                    val back = requireNotNull(motion.content.findViewWithTag<View>("nav:back")) {
                        "The first Library pre-draw has no mounted Back button"
                    }
                    val bounds = Rect()
                    assertTrue("Library Back at first pre-draw: ${back.width}x${back.height}",
                        back.isAttachedToWindow && back.isLaidOut && back.width > 0 && back.height > 0 &&
                            back.getGlobalVisibleRect(bounds))
                    firstLibraryAnimator = animator
                }
                true
            }
            try {
                if (route == "library") motion.viewTreeObserver.addOnPreDrawListener(firstLibraryDraw)
                motion.content.foreground = ColorDrawable(old)
                assertTrue(activity.dispatchNativeAction("nav:$route", ""))
                frames(2)
                if (route == "library") {
                    repeat(3) { if (firstLibraryAnimator == null && motion.moving) frames() }
                    assertNotNull("The incoming Library did not reach pre-draw during entry", firstLibraryAnimator)
                    assertSame(firstLibraryAnimator, animator)
                }
                assertTrue(motion.moving)
                animator.setCurrentFraction(.5f)
                motion.content.foreground = ColorDrawable(next)
                motion.draw(Canvas(pixels))
                val w = pixels.width
                val h = pixels.height
                if (route == "incidents") {
                    assertEquals(old, pixels.getPixel(2, h / 2))
                    // Halfway in time, FastOutSlowIn is ~0.776 open: (.82 + .18 * .776) gives 245/255.
                    val reference = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                    try {
                        reference.eraseColor(old)
                        Canvas(reference).apply {
                            saveLayerAlpha(0f, 0f, 1f, 1f, 245)
                            drawColor(next)
                            restore()
                        }
                        assertEquals(reference.getPixel(0, 0), pixels.getPixel(w - 3, h / 2))
                    } finally {
                        reference.recycle()
                    }
                } else {
                    assertEquals(if (route == "settings") next else old, pixels.getPixel(w / 2, 2))
                    assertEquals(if (route == "settings") old else next, pixels.getPixel(w / 2, h - 3))
                }
                if (glyphSlot != null) {
                    assertTrue("The stationary Library toolbar glyph must paint above the page planes",
                        (glyphSlot.top until glyphSlot.bottom).any { y ->
                            (glyphSlot.left until glyphSlot.right).any { x -> pixels.getPixel(x, y) != old }
                        })
                }
                checkPlacement(shown, during)
                assertPaintedAboveMotion(shown)
            } finally {
                if (route == "library") motion.viewTreeObserver.removeOnPreDrawListener(firstLibraryDraw)
                motion.content.foreground = previous
                pixels.recycle()
            }
            animator.end()
            frames()
            assertEquals(route, activity.nativeScreenRoute())
            checkPlacement(shown, settled)
        }
        open("library", 43, 43)
        navigationInset(35)
        checkPlacement(shown, 55)
        open("settings", 55, 20)
        activity.onBackPressedDispatcher.onBackPressed()
        animator.end()
        frames()
        checkPlacement(shown, 104)
        open("incidents", 55, 55)
        startBack()
        frames()
        checkPlacement(shown, 55)
        assertPaintedAboveMotion(shown)
        activity.onBackPressedDispatcher.onBackPressed()
        animator.end()
        frames()
        checkPlacement(shown, 104)
    }
}
