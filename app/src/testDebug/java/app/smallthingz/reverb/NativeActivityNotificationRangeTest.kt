package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeHomeRangeFooter
import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.Manifest.permission.RECORD_AUDIO
import android.animation.ValueAnimator
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import androidx.activity.BackEventCompat
import androidx.lifecycle.Lifecycle
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Count the calls as well as the live leases. A close/reacquire cycle could otherwise
// return to the same count, and RangeLease.close() deliberately tolerates duplicate calls.
@Implements(PersistentAudioChunkStore::class, isInAndroidSdk = false)
internal class NotificationRangeStoreProbe {
    @RealObject private lateinit var store: PersistentAudioChunkStore
    val acquisitions = AtomicInteger()

    @Implementation
    fun acquireRange(start: Double, end: Double): PersistentAudioChunkStore.RangeLease? {
        val lease: PersistentAudioChunkStore.RangeLease? = Shadow.directlyOn(store, PersistentAudioChunkStore::class.java,
            "acquireRange", ClassParameter.from(Double::class.javaPrimitiveType!!, start),
            ClassParameter.from(Double::class.javaPrimitiveType!!, end))
        if (lease != null) acquisitions.incrementAndGet()
        return lease
    }
}

@Implements(PersistentAudioChunkStore.RangeLease::class, isInAndroidSdk = false)
internal class NotificationRangeLeaseProbe {
    @RealObject private lateinit var lease: PersistentAudioChunkStore.RangeLease
    val releases = AtomicInteger()

    @Implementation
    fun close() {
        Shadow.directlyOn<Void?, PersistentAudioChunkStore.RangeLease>(lease, PersistentAudioChunkStore.RangeLease::class.java, "close")
        releases.incrementAndGet()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ServiceStateOsShadow::class, NotificationRangeStoreProbe::class, NotificationRangeLeaseProbe::class],
    instrumentedPackages = ["app.smallthingz.reverb.PersistentAudioChunkStore"])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeActivityNotificationRangeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val app: Application get() = RuntimeEnvironment.getApplication()

    private fun await(description: String, ready: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            main.idleFor(16, TimeUnit.MILLISECONDS)
            if (ready()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        fail("Timed out waiting for " + description)
    }

    private fun tapNotification(controller: ActivityController<MainActivity>, beforeDelivery: () -> Unit = {}) {
        // A saved-recording tap must go through the actual notification PendingIntent.
        val recording = RecordingEntity("content://provider/document/range-notice", "Range notice.wav",
            "audio/wav", 1, 1000, 2048, "PCM", RecordingStorageType.DOCUMENT,
            "content://provider/tree/root", "notice-revision", createdAtMillis = 1)
        requireNotNull(buildCaptureNotification(app, recording).contentIntent).send()
        val launch = requireNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(MainActivity::class.java.name, launch.component?.className)
        assertEquals(recording.fileIdentity, RecordingPlaybackRequest.consume(Intent(launch))?.fileIdentity)
        assertEquals(Lifecycle.State.RESUMED, controller.get().lifecycle.currentState)
        beforeDelivery()
        controller.newIntent(launch)
    }

    @Test fun warmNotificationAndLibraryBackPreserveTheEditedDraftAndOriginalPin() =
        exercise(CoverCase.RETURN)

    @Test fun stoppingActivityWhileLibraryCoversHomeReleasesTheOriginalPinOnce() =
        exercise(CoverCase.STOP)

    @Test
    fun libraryBackAfterNotificationAndWindowRefocusDrawsTheCoveredRange() =
        exercise(CoverCase.REFOCUS)

    @Test
    fun pendingHomeLayoutDeclinesCoveredPreviewAndBackImmediatelyRestoresThePinnedRange() =
        exercise(CoverCase.PENDING_LAYOUT)

    @Test
    fun serviceDisconnectRevokesPreviouslyCapturedRangeBeforeLibraryBackWithoutFocusLoss() =
        exercise(CoverCase.DISCONNECT)

    @Test
    fun disconnectDuringLibraryBackDragKeepsLibraryThroughCancelAndFreshBack() =
        exercise(CoverCase.DRAG_CANCEL)

    @Test
    fun disconnectDuringLibraryBackDragLetsTheCurrentInvocationReturnToLiveHome() =
        exercise(CoverCase.DRAG_INVOKE)

    @Test
    fun disconnectDuringAcceptedLibraryBackFinishesOnceToLiveHome() = exerciseWithAnimations(CoverCase.SETTLING)

    @Test
    fun disconnectDuringNotificationEntryDropsTheRangeSourceOnTheFirstLiveLibraryFrame() =
        exerciseWithAnimations(CoverCase.FORWARD_ENTRY)

    private fun exerciseWithAnimations(scenario: CoverCase) {
        val previousScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            setScale.invoke(null, 1f)
            exercise(scenario)
        } finally {
            setScale.invoke(null, previousScale)
        }
    }

    private enum class CoverCase(val disconnectDuringBack: Boolean = false) {
        RETURN, STOP, REFOCUS, PENDING_LAYOUT, DISCONNECT, FORWARD_ENTRY, DRAG_CANCEL(true), DRAG_INVOKE(true), SETTLING(true)
    }

    private fun frame(picture: Picture) = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888).also {
        Canvas(it).drawPicture(picture)
    }

    private class CoverFrame(val outgoing: Bitmap, val retained: Picture, val footerTop: Int)

    private fun assertCoverPixels(stage: String, cover: CoverFrame, picture: Picture) {
        val expected = cover.outgoing
        assertEquals("$stage width", expected.width, picture.width)
        assertEquals("$stage height", expected.height, picture.height)
        val actual = frame(picture)
        try {
            if (expected.sameAs(actual)) return
            val a = IntArray(actual.width)
            val b = IntArray(actual.width)
            var body = 0
            var footer = 0
            val bounds = Rect()
            var first = ""
            for (y in 0 until actual.height) {
                expected.getPixels(a, 0, a.size, 0, y, a.size, 1)
                actual.getPixels(b, 0, b.size, 0, y, b.size, 1)
                for (x in a.indices) if (a[x] != b[x]) {
                    if (first.isEmpty()) first = "($x,$y) expected=%08x actual=%08x".format(a[x], b[x])
                    bounds.union(x, y, x + 1, y + 1)
                    if (y < cover.footerTop) body++ else footer++
                }
            }
            fail("$stage: body=$body footer=$footer footerTop=${cover.footerTop} bounds=$bounds first=$first")
        } finally { actual.recycle() }
    }

    private fun captureNotificationCover(controller: ActivityController<MainActivity>, motion: NativeScreenMotion,
                                         renderer: NativeReverbWindow, page: NativePage, slot: String): CoverFrame {
        val host = motion.content
        val window = controller.get().window
        val viewport = host.getChildAt(0) as ScrollView
        val footer = requireNotNull(host.findViewWithTag<NativeHomeRangeFooter>("range.footer"))
        val submit = requireNotNull(footer.findViewWithTag<View>("range.submit"))
        val wave = requireNotNull(host.findViewWithTag<View>(slot))
        assertSame(host, footer.parent)
        assertSame(footer, submit.parent)

        // Resize the attached window so insets, motion content and the bottom-gravity
        // footer are measured by the same traversal as the scrollable body.
        val initialHostHeight = host.height
        val targetHeight = minOf(initialHostHeight, (256 * host.resources.displayMetrics.density).toInt())
        if (initialHostHeight > targetHeight) {
            val chrome = (window.decorView.height - initialHostHeight).coerceAtLeast(0)
            window.setLayout(window.attributes.width, chrome + targetHeight)
        }

        fun bounds(view: View): Rect {
            val origin = IntArray(2)
            val position = IntArray(2)
            host.getLocationInWindow(origin)
            view.getLocationInWindow(position)
            val left = position[0] - origin[0]
            val top = position[1] - origin[1]
            return Rect(left, top, left + view.width, top + view.height)
        }
        fun exportVisible(): Boolean {
            val visible = Rect()
            return submit.isAttachedToWindow && submit.isShown && submit.alpha > 0f &&
                submit.width > 0 && submit.height > 0 && submit.getGlobalVisibleRect(visible) &&
                visible.width() == submit.width && visible.height() == submit.height &&
                bounds(host).contains(bounds(submit))
        }
        fun geometry() = "initialHostHeight=$initialHostHeight targetHeight=$targetHeight window=${bounds(window.decorView)} motion=${bounds(motion)} host=${bounds(host)} " +
            "viewport=${bounds(viewport)} scrollY=${viewport.scrollY} footer=${bounds(footer)} " +
            "Export=${bounds(submit)} globalVisible=${Rect().also { submit.getGlobalVisibleRect(it) }} " +
            "footerHeightParam=${footer.layoutParams.height} exportMeasured=${submit.measuredWidth}x${submit.measuredHeight}"
        fun ready() = targetHeight > 0 && host.height == targetHeight && host.hasWindowFocus() && !motion.moving && !motion.isLayoutRequested &&
            !host.isLayoutRequested && !viewport.isLayoutRequested && !footer.isLayoutRequested && !submit.isLayoutRequested &&
            viewport.canScrollVertically(1) && viewport.bottom == footer.top &&
            footer.bottom == host.height - host.paddingBottom && exportVisible()
        val main = shadowOf(Looper.getMainLooper())
        for (frame in 1..60) {
            main.idleFor(16, TimeUnit.MILLISECONDS)
            if (ready()) break
        }
        assertTrue("Scrollable Range body and fully visible fixed Export: ${geometry()}", ready())
        assertSame(wave, host.findViewWithTag<View>(slot))
        val action = bounds(submit)
        val waveTop = bounds(wave).top
        val initialScroll = viewport.scrollY
        viewport.scrollBy(0, 12)
        assertTrue(geometry(), viewport.scrollY > initialScroll)
        assertEquals(geometry(), waveTop - (viewport.scrollY - initialScroll), bounds(wave).top)
        assertEquals(geometry(), action, bounds(submit))
        assertTrue(geometry(), exportVisible())
        fun capture() = frame(requireNotNull(renderer.motionPreview("home", page)))
        val visible = capture()
        val alpha = submit.alpha
        try {
            submit.alpha = 0f
            val hidden = capture()
            try {
                assertTrue("The recorded range contains the visible Export action", (action.top until action.bottom).any { y ->
                    (action.left until action.right).any { x -> visible.getPixel(x, y) != hidden.getPixel(x, y) }
                })
            } finally { hidden.recycle() }
        } finally { submit.alpha = alpha; visible.recycle() }

        val footerTop = bounds(footer).top
        tapNotification(controller)
        // Both pictures were recorded by the real Home -> Library delivery, after Home
        // suspended its preview and before Library's first publication. Rasterize before idling.
        val record = requireNotNull(ReflectionHelpers.getField<Any?>(renderer, "coveredHomeRange"))
        val typed = ReflectionHelpers.getField<Picture>(record, "picture")
        assertEquals("library", ReflectionHelpers.getField<String>(motion, "panel"))
        assertTrue(ReflectionHelpers.getField<Boolean>(motion, "entering"))
        val source = requireNotNull(ReflectionHelpers.getField<Picture?>(motion, "source"))
        assertNotSame(source, typed)
        return CoverFrame(frame(source), typed, footerTop)
    }

    private fun exercise(scenario: CoverCase) = withHomeCaptureStores(temporary.newFolder()) { service, store ->
        val pcm = ByteArray(8000 * 4 * 2)
        assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
        store.sealActiveChunk()
        val storeProbe = Shadow.extract<NotificationRangeStoreProbe>(store)
        val releaseScope = ReflectionHelpers.getStaticField<CoroutineScope>(
            Class.forName("app.smallthingz.reverb.RecordingSaveNotificationKt"), "backgroundRecordingResultScope")
        val releaseParent = requireNotNull(releaseScope.coroutineContext[Job])
        val existingJobs = releaseParent.children.toSet()
        fun awaitSubmittedReleases() {
            // The owner launches release off main. Drain already-submitted jobs before
            // asserting zero or exactly one call, including duplicate closes queued by destroy.
            val submitted = releaseParent.children.filterNot { it in existingJobs }.toList()
            if (submitted.isNotEmpty()) await("submitted recording result jobs") { submitted.all { it.isCompleted } }
        }
        fun livePins(): Int = synchronized(store) { ReflectionHelpers.getField(store, "activeRangeLeases") }
        assertEquals(0, livePins())
        val prefs = getRecorderPreferences(app)
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val application = shadowOf(app)
        val previousConnections = application.boundServiceConnections.toSet()
        val granted = app.checkSelfPermission(RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val intent = Intent(app, ReverbService::class.java)
        application.setComponentNameAndServiceForBindServiceForIntent(intent, ComponentName(app, ReverbService::class.java),
            service.onBind(intent))
        try {
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            application.grantPermissions(RECORD_AUDIO)
            val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
            val activity = controller.get()
            var stopped = false
            var cover: CoverFrame? = null
            lateinit var released: NotificationRangeLeaseProbe
            try {
                // The two lease-only cases drive the Activity without requiring native painting.
                val renderer = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
                val renderPreview = scenario != CoverCase.RETURN && scenario != CoverCase.STOP
                if (!renderPreview) {
                    renderer.setStarted(false)
                    ReflectionHelpers.getField<NativeWindowInsetsFrame>(activity, "insetHost").setMaterialTheme(null)
                }
                controller.visible().windowFocusChanged(true)
                fun item(id: String) = activity.nativeScreenPage()?.items?.singleOrNull { it.id == id }
                fun wave() = activity.nativeScreenPage()?.items?.singleOrNull { it.kind == "library-range" }
                await("bound Home recorder with four seconds of PCM") { item("home.range.one")?.enabled == true }
                assertTrue(activity.dispatchNativeAction("home.range.one", ""))
                await("acquired Home range") { wave() != null }
                val slot = requireNotNull(wave()).id
                assertTrue(activity.dispatchNativeAction("range.start", "1.25"))
                assertTrue(activity.dispatchNativeAction("range.end", "3.75"))
                fun edited() = item("range.start")?.value == "1.25" && item("range.end")?.value == "3.75"
                await("edited range endpoints") { edited() }
                val owners = ReflectionHelpers.getField<Map<String, NativeScreen<NativePage>>>(activity, "owners")
                val home = owners.getValue("home") as NativeHomeScreen
                fun currentDraft(): Any? = ReflectionHelpers.getField(home, "draft")
                val draft = requireNotNull(currentDraft())
                val snapshot = ReflectionHelpers.getField<ReverbService.TimelineSnapshot>(draft, "snapshot")
                val lease = ReflectionHelpers.getField<PersistentAudioChunkStore.RangeLease>(snapshot, "lease")
                released = Shadow.extract(lease)
                fun assertPinned() {
                    awaitSubmittedReleases()
                    assertSame(home, owners["home"])
                    assertSame(draft, currentDraft())
                    assertSame(snapshot, ReflectionHelpers.getField<ReverbService.TimelineSnapshot>(draft, "snapshot"))
                    assertEquals(4.0, snapshot.durationSeconds, .0001)
                    assertEquals(1, snapshot.channelCount)
                    assertEquals(1, livePins())
                    assertEquals(1, storeProbe.acquisitions.get())
                    assertEquals(0, released.releases.get())
                }
                assertPinned()
                val motion = ReflectionHelpers.getField<NativeScreenMotion>(activity, "motion")
                if (renderPreview) {
                    await("settled physical range and footer") {
                        val waveView = motion.content.findViewWithTag<View>(slot)
                        val footer = motion.content.findViewWithTag<View>("range.footer")
                        waveView != null && waveView.isLaidOut && waveView.alpha == 1f && footer?.isLaidOut == true &&
                            !motion.content.isLayoutRequested && !motion.moving
                    }
                }
                val page = requireNotNull(activity.nativeScreenPage())
                val entering = scenario == CoverCase.FORWARD_ENTRY
                val homeConnection = if (entering || scenario == CoverCase.DISCONNECT || scenario.disconnectDuringBack) {
                    application.boundServiceConnections.single {
                        it !in previousConnections && it.javaClass.name.substringBefore('$') == CaptureServiceUiOwner::class.java.name
                    }
                } else null
                if (entering) {
                    val previousDelay = ShadowChoreographer.getFrameDelay()
                    val previousPaused = ShadowChoreographer.isPaused()
                    try {
                        disconnectDuringEntry(controller, motion, renderer, home, requireNotNull(homeConnection), slot)
                    } finally {
                        ShadowChoreographer.setFrameDelay(previousDelay)
                        ShadowChoreographer.setPaused(previousPaused)
                    }
                } else {
                    if (scenario == CoverCase.REFOCUS) {
                        val sample = captureNotificationCover(controller, motion, renderer, page, slot)
                        cover = sample
                        assertCoverPixels("Typed capture versus simultaneous outgoing Home", sample, sample.retained)
                    } else tapNotification(controller) {
                        if (scenario == CoverCase.PENDING_LAYOUT) {
                            assertNotNull(renderer.motionPreview("home", page))
                            assertTrue(motion.hasWindowFocus())
                            motion.content.requestLayout()
                            assertTrue(motion.content.isLayoutRequested)
                        }
                    }
                    await("notification routed to Library") { activity.nativeScreenRoute() == "library" }
                    assertPinned()
                }
                assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
                if (scenario == CoverCase.STOP) {
                    controller.pause().stop()
                    stopped = true
                } else if (scenario.disconnectDuringBack) {
                    disconnectDuringBack(scenario, activity, motion, renderer, home, requireNotNull(homeConnection), slot)
                } else if (!entering) {
                    if (scenario == CoverCase.REFOCUS) {
                        val sample = requireNotNull(cover)
                        controller.windowFocusChanged(false)
                        controller.windowFocusChanged(true)
                        assertNull(motion.content.findViewWithTag<View>(slot))
                        val coveredPage = requireNotNull(home.coveredRangePreviewPage())
                        assertEquals(slot, coveredPage.items.single { it.kind == "library-range" }.id)
                        assertSame(sample.retained, renderer.motionPreview("home", coveredPage))
                        val event = BackEventCompat(1f, 10f, .25f, BackEventCompat.EDGE_LEFT)
                        activity.onBackPressedDispatcher.dispatchOnBackStarted(event)
                        activity.onBackPressedDispatcher.dispatchOnBackProgressed(event)
                        assertTrue("Back has the real covered destination after focus loss", motion.ownsPanelBack)
                        val destination = requireNotNull(ReflectionHelpers.getField<Picture?>(motion, "destination"))
                        assertSame("Back selected the typed cover picture", sample.retained, destination)
                        assertCoverPixels("Refocused Back versus frozen outgoing Home", sample, destination)
                        val savedPage = home.page()
                        val changed = savedPage.copy(items = savedPage.items.map { row ->
                            if (row.id == "range.end") row.copy(value = "2.00") else row
                        })
                        assertNull(renderer.motionPreview("home", changed))
                        assertNull(motion.content.findViewWithTag<View>(slot))
                        assertPinned()
                    }
                    val negative = scenario == CoverCase.PENDING_LAYOUT || scenario == CoverCase.DISCONNECT
                    if (negative) {
                        assertTrue(motion.hasWindowFocus())
                        assertTrue(owners.getValue("library").previewsRouteBack)
                        assertNull(motion.content.findViewWithTag<View>(slot))
                        assertEquals(slot, requireNotNull(home.coveredRangePreviewPage()).items.single { it.kind == "library-range" }.id)
                        if (homeConnection != null) {
                            assertNotNull("Typed preview exists before service loss", motion.preview("home"))
                            homeConnection.onServiceDisconnected(ComponentName(activity, ReverbService::class.java))
                            await("original lease retired while Library stays in front") {
                                released.releases.get() == 1 && livePins() == 0
                            }
                            assertNull(currentDraft())
                            assertNull(home.coveredRangePreviewPage())
                        } else {
                            assertNull("The pending layout rejected the typed picture", renderer.motionPreview("home", page))
                            assertPinned()
                        }
                        val dispatcher = activity.onBackPressedDispatcher
                        dispatcher.dispatchOnBackStarted(BackEventCompat(1f, 10f, 0f, BackEventCompat.EDGE_LEFT))
                        dispatcher.dispatchOnBackProgressed(BackEventCompat(24f, 10f, .4f, BackEventCompat.EDGE_LEFT))
                        assertFalse("A raw Home picture cannot start this transition", motion.ownsPanelBack)
                        assertNull(ReflectionHelpers.getField<Picture?>(motion, "destination"))
                        assertEquals("library", activity.nativeScreenRoute())
                        assertNull("Activity must decline the covered destination", motion.preview("home"))
                    }
                    activity.onBackPressedDispatcher.onBackPressed()
                    if (negative) {
                        assertFalse("Committed Back presents live Home immediately", motion.moving)
                        assertEquals("home", activity.nativeScreenRoute())
                    }
                    if (scenario == CoverCase.DISCONNECT) {
                        assertNull(wave())
                        assertNull(motion.content.findViewWithTag<View>(slot))
                    } else {
                        await("Back returned to the same Home range") { activity.nativeScreenRoute() == "home" && wave()?.id == slot }
                        assertTrue(edited())
                        assertPinned()
                        assertTrue(activity.dispatchNativeAction("draft.cancel", ""))
                    }
                    if (renderPreview) assertNull(ReflectionHelpers.getField<Any?>(renderer, "coveredHomeRange"))
                }
                await("original lease released") { released.releases.get() == 1 && livePins() == 0 }
                awaitSubmittedReleases()
                assertEquals(1, released.releases.get())
                assertNull(currentDraft())
                assertThrows(IllegalStateException::class.java) { snapshot.channelCount }
            } finally {
                cover?.outgoing?.recycle()
                if (!stopped) controller.pause().stop()
                controller.destroy()
            }
            awaitSubmittedReleases()
            assertEquals(1, storeProbe.acquisitions.get())
            assertEquals(1, released.releases.get())
            assertEquals(0, livePins())
        } finally {
            application.setComponentNameAndServiceForBindServiceForIntent(intent, null, null)
            if (!granted) application.denyPermissions(RECORD_AUDIO)
            assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
        }
    }

    // Draw the real compositor first. Compare against the same coordinates in an independently
    // drawn live subtree or an acquired Picture, including the shell background under transparent pixels.
    private fun readScene(motion: NativeScreenMotion, bounds: Rect, draw: (Canvas) -> Unit): Bitmap {
        require(!bounds.isEmpty && Rect(0, 0, motion.width, motion.height).contains(bounds))
        val bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
        motion.background?.draw(canvas)
        draw(canvas)
        return bitmap
    }

    private fun assertScenePixels(motion: NativeScreenMotion, bounds: Rect, stage: String,
                                  same: Boolean = true, actual: (Canvas) -> Unit = motion::draw,
                                  expected: (Canvas) -> Unit) {
        val displayed = readScene(motion, bounds, actual)
        try {
            val reference = readScene(motion, bounds, expected)
            try {
                if (displayed.sameAs(reference) != same) {
                    var difference = "identical"
                    for (y in 0 until bounds.height()) {
                        val x = (0 until bounds.width()).firstOrNull { displayed.getPixel(it, y) != reference.getPixel(it, y) }
                        if (x != null) {
                            difference = "(%d,%d) displayed=%08x reference=%08x".format(
                                bounds.left + x, bounds.top + y, displayed.getPixel(x, y), reference.getPixel(x, y))
                            break
                        }
                    }
                    fail("$stage bounds=$bounds $difference moving=${motion.moving} " +
                        "pose=${ReflectionHelpers.getField<Float>(motion, "pose")}")
                }
            } finally { reference.recycle() }
        } finally { displayed.recycle() }
    }

    private fun mountedFace(motion: NativeScreenMotion, view: View): Rect {
        val origin = IntArray(2)
        val position = IntArray(2)
        motion.getLocationInWindow(origin)
        view.getLocationInWindow(position)
        val left = position[0] - origin[0]
        val top = position[1] - origin[1]
        val face = Rect(left, top, left + view.width, top + view.height)
        val viewport = Rect(0, 0, motion.width, motion.height)
        val visible = Rect()
        val shown = view.getGlobalVisibleRect(visible)
        assertTrue("Whole ${view.tag}: face=$face motion=$viewport visible=$visible " +
            "window=(${position[0]},${position[1]}) scroll=(${view.scrollX},${view.scrollY})",
            view.isAttachedToWindow && view.isShown && view.alpha > 0f && !face.isEmpty &&
                viewport.contains(face) && shown && visible.width() == face.width() && visible.height() == face.height())
        return face
    }

    private fun disconnectDuringEntry(controller: ActivityController<MainActivity>, motion: NativeScreenMotion,
                                      renderer: NativeReverbWindow, home: NativeHomeScreen,
                                      connection: ServiceConnection, slot: String) {
        val activity = controller.get()
        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        val owners = ReflectionHelpers.getField<Map<String, NativeScreen<NativePage>>>(activity, "owners")
        val host = motion.content
        val wave = requireNotNull(host.findViewWithTag<View>(slot))
        val footer = requireNotNull(host.findViewWithTag<NativeHomeRangeFooter>("range.footer"))
        val export = requireNotNull(footer.findViewWithTag<View>("range.submit"))
        assertSame(host, footer.parent)
        assertSame(footer, export.parent)
        lateinit var exportBounds: Rect
        tapNotification(controller) {
            val decor = activity.window.decorView
            assertEquals("home", activity.nativeScreenRoute())
            assertTrue("Home window must be attached and focused", decor.isAttachedToWindow && decor.hasWindowFocus())
            for (view in listOf(wave, export)) {
                assertSame(decor, view.rootView)
                assertTrue("Home control ${view.tag} must be visible and measured", view.isAttachedToWindow &&
                    view.isShown && view.width > 0 && view.height > 0)
            }
            exportBounds = mountedFace(motion, export)
            // The next call delivers the notification intent. Activity attachment has completed.
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            ShadowChoreographer.setPaused(true)
        }
        val acquired = requireNotNull(ReflectionHelpers.getField<Picture?>(motion, "source"))
        assertSame(wave, host.findViewWithTag<View>(slot))
        assertSame(export, host.findViewWithTag<View>("range.submit"))
        assertSame(host, footer.parent)
        assertSame(footer, export.parent)
        assertEquals("Outgoing Export stayed at its capture coordinates", exportBounds, mountedFace(motion, export))
        assertEquals(motion.width, acquired.width)
        assertEquals(motion.height, acquired.height)
        assertScenePixels(motion, exportBounds, "Acquired Range contains its mounted Export action",
            actual = { it.drawPicture(acquired) }, expected = host::draw)

        val exportAlpha = export.alpha
        try {
            export.alpha = 0f
            assertScenePixels(motion, exportBounds, "Acquired Export differs from the hidden action",
                same = false, actual = { it.drawPicture(acquired) }, expected = host::draw)
        } finally { export.alpha = exportAlpha }

        // Unpaused shadow vsync can deliver the entire animator during one looper drain.
        // Advance the real frame callbacks singly until both owners have visible pixels.
        val observations = mutableListOf<String>()
        fun advance(millis: Long) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(millis))
            shadowOf(Looper.getMainLooper()).idle()
        }
        var pose = 0f
        for (i in 0..32) {
            pose = ReflectionHelpers.getField(motion, "pose")
            val presented = ReflectionHelpers.getField<Boolean>(motion, "destinationPresented")
            val about = host.findViewWithTag<View>("nav:about")
            observations += "$i moving=${motion.moving} presented=$presented pose=$pose header=${about?.width}x${about?.height}"
            if (motion.moving && presented && pose in 0.25f..0.75f && about?.isLaidOut == true) break
            if (i == 32 || !motion.moving) fail("Missed unfinished Library entry: " + observations.joinToString())
            advance(16)
        }
        assertTrue(ReflectionHelpers.getField<Boolean>(motion, "entering"))
        assertTrue(ReflectionHelpers.getField<Boolean>(motion, "committed"))
        assertEquals("library", ReflectionHelpers.getField<String>(motion, "panel"))
        assertSame(acquired, ReflectionHelpers.getField<Picture>(motion, "source"))
        val library = owners.getValue("library")
        val filesTitle = activity.getString(R.string.files_tab)
        assertEquals(filesTitle, ReflectionHelpers.getField<NativePage>(activity, "presented").title)
        assertEquals(listOf("home", "library"), routes.snapshot())
        assertEquals(slot, requireNotNull(home.coveredRangePreviewPage()).items.single { it.kind == "library-range" }.id)
        val about = requireNotNull(host.findViewWithTag<View>("nav:about"))
        assertTrue(about.isAttachedToWindow && about.width > 0 && about.height > 0)
        assertFalse(wave.isAttachedToWindow)

        // Exclude the separately composed edge glyph and the fractional pixel at the seam.
        val left = motion.width / 3
        val right = motion.width - left
        val libraryTop = motion.height * (1f - pose)
        val upper = Rect(left, 0, right, libraryTop.toInt())
        val lower = Rect(left, libraryTop.toInt() + 1, right, motion.height)
        assertScenePixels(motion, upper, "Visible acquired Range") { it.drawPicture(acquired) }
        assertScenePixels(motion, lower, "Translated live Library including its toolbar") {
            it.translate(0f, libraryTop)
            motion.background?.draw(it)
            host.draw(it)
        }
        assertScenePixels(motion, upper, "Acquired Range differs from stationary Library",
            same = false, expected = host::draw)
        connection.onServiceDisconnected(ComponentName(activity, ReverbService::class.java))
        assertScenePixels(motion, upper, "First draw after disconnect exposes stationary Library", expected = host::draw)
        assertSame(about, host.findViewWithTag<View>("nav:about"))
        fun assertSameLibrary() {
            assertFalse(motion.moving)
            assertEquals(listOf("home", "library"), routes.snapshot())
            assertEquals("library", activity.nativeScreenRoute())
            assertEquals(filesTitle, requireNotNull(activity.nativeScreenPage()).title)
            assertSame(library, owners.getValue("library"))
            assertSame(home, owners.getValue("home"))
        }
        assertSameLibrary()
        assertNull(ReflectionHelpers.getField<Picture?>(motion, "source"))
        assertNull(ReflectionHelpers.getField<Picture?>(motion, "home"))
        assertNull(ReflectionHelpers.getField<Any?>(renderer, "coveredHomeRange"))
        assertNull(home.coveredRangePreviewPage())
        assertNull(RangeViewSlots.published(slot))
        repeat(31) { advance(16) }
        advance(4)
        assertSameLibrary()
    }

    private fun disconnectDuringBack(scenario: CoverCase, activity: MainActivity, motion: NativeScreenMotion,
                                     renderer: NativeReverbWindow, home: NativeHomeScreen,
                                     connection: ServiceConnection, slot: String) {
        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        val owners = ReflectionHelpers.getField<Map<String, NativeScreen<NativePage>>>(activity, "owners")
        val library = owners.getValue("library")
        val dispatcher = activity.onBackPressedDispatcher
        val start = BackEventCompat(1f, 10f, 0f, BackEventCompat.EDGE_LEFT)
        val drag = BackEventCompat(24f, 10f, .4f, BackEventCompat.EDGE_LEFT)
        val covered = requireNotNull(home.coveredRangePreviewPage())
        assertEquals(slot, covered.items.single { it.kind == "library-range" }.id)
        val picture = requireNotNull(renderer.motionPreview("home", covered))
        dispatcher.dispatchOnBackStarted(start)
        dispatcher.dispatchOnBackProgressed(drag)
        assertTrue(motion.ownsPanelBack)
        assertEquals(.6f, ReflectionHelpers.getField<Float>(motion, "pose"), .0001f)
        assertSame(picture, ReflectionHelpers.getField<Picture?>(motion, "destination"))
        assertEquals(listOf("home", "library"), routes.snapshot())

        val host = motion.content
        val about = requireNotNull(host.findViewWithTag<View>("nav:about"))
        assertTrue(about.isAttachedToWindow && about.width > 0 && about.height > 0)
        // At .4 Back progress this upper region is entirely the acquired Home Range.
        val left = motion.width / 3
        val upper = Rect(left, 0, motion.width - left, (motion.height * .4f).toInt() - 1)
        fun assertLiveHome() {
            assertEquals(listOf("home"), routes.snapshot())
            assertEquals("home", activity.nativeScreenRoute())
            assertSame(home, owners.getValue("home"))
            assertFalse("library" in owners)
            val items = requireNotNull(activity.nativeScreenPage()).items
            assertTrue(items.any { it.id == "home.select.one" })
            assertFalse(items.any { it.kind == "library-range" })
            assertNull(motion.content.findViewWithTag<View>(slot))
            assertFalse(motion.moving)
            assertFalse(activity.isFinishing)
        }
        assertScenePixels(motion, upper, "Drag draws acquired Home Range") { it.drawPicture(picture) }
        assertScenePixels(motion, upper, "Acquired Range differs from live Library", same = false, expected = host::draw)
        val capturedLibrary = requireNotNull(ReflectionHelpers.getField<Picture?>(motion, "source"))
        val buttonBounds = Rect(0, 0, about.width, about.height)
        host.offsetDescendantRectToMyCoords(about, buttonBounds)
        var completions = 0
        val originalAlpha = about.alpha
        // Both pictures already exist. Change the real About face so even a replay of
        // the formerly identical Library picture is distinguishable from its current pixels.
        about.alpha = .5f
        try {
            assertScenePixels(motion, buttonBounds, "Captured and current Library About faces differ",
                same = false, actual = { it.drawPicture(capturedLibrary) }, expected = host::draw)
            if (scenario == CoverCase.SETTLING) {
                dispatcher.onBackPressed()
                assertTrue(motion.closingToHome)
                assertSame(picture, ReflectionHelpers.getField<Picture?>(motion, "destination"))
                assertEquals(listOf("home", "library"), routes.snapshot())
                // Count even a second callback whose Activity revision guard would suppress another pop.
                val finish = requireNotNull(ReflectionHelpers.getField<(() -> Unit)?>(motion, "terminalBack"))
                val counted = {
                    completions++
                    finish()
                }
                ReflectionHelpers.setField(motion, "terminalBack", counted)
            }

            connection.onServiceDisconnected(ComponentName(activity, ReverbService::class.java))
            // No looper advance or new Back event between disconnect and this draw.
            val first = readScene(motion, upper, motion::draw)
            try {
                val fromFirst: (Canvas) -> Unit = { it.drawBitmap(first, null, upper, null) }
                assertScenePixels(motion, upper, "Disconnect exposes the live child on the first draw",
                    actual = fromFirst, expected = host::draw)
                assertScenePixels(motion, upper, "First live draw retires the acquired Range",
                    same = false, actual = fromFirst) { it.drawPicture(picture) }
                assertScenePixels(motion, upper, "First live draw differs from the acquired Library",
                    same = false, actual = fromFirst) { it.drawPicture(capturedLibrary) }
                if (scenario == CoverCase.SETTLING) {
                    assertTrue(requireNotNull(host.findViewWithTag<View>("home.select.one")).isAttachedToWindow)
                    assertFalse(about.isAttachedToWindow)
                } else {
                    assertSame(about, host.findViewWithTag<View>("nav:about"))
                    val face = mountedFace(motion, about)
                    assertTrue("First-draw sample $upper includes the whole About face $face", upper.contains(face))
                    assertEquals("Retained About alpha", .5f, about.alpha, 0f)
                    // Give the half-alpha child and its ancestors the same raster extent as the
                    // first compositor draw. Sample the face from those finished pixels.
                    val live = readScene(motion, upper, host::draw)
                    try {
                        val captured = readScene(motion, upper) { it.drawPicture(capturedLibrary) }
                        try {
                            var differsFromCapture = false
                            for (y in face.top until face.bottom) {
                                for (x in face.left until face.right) {
                                    val px = x - upper.left
                                    val py = y - upper.top
                                    val displayed = first.getPixel(px, py)
                                    val reference = live.getPixel(px, py)
                                    if (displayed != reference) fail(
                                        "Retained live About at (%d,%d) displayed=%08x reference=%08x"
                                            .format(x, y, displayed, reference))
                                    if (displayed != captured.getPixel(px, py)) differsFromCapture = true
                                }
                            }
                            assertTrue("First About face differs from the pre-alpha Library picture", differsFromCapture)
                        } finally { captured.recycle() }
                    } finally { live.recycle() }
                }
            } finally { first.recycle() }
        } finally { about.alpha = originalAlpha }
        assertFalse(motion.moving)
        assertFalse(motion.ownsPanelBack)
        assertNull(ReflectionHelpers.getField<Picture?>(motion, "destination"))
        assertNull(ReflectionHelpers.getField<Picture?>(motion, "home"))
        assertNull(ReflectionHelpers.getField<Any?>(renderer, "coveredHomeRange"))
        assertNull(home.coveredRangePreviewPage())
        assertNull(RangeViewSlots.published(slot))
        if (scenario == CoverCase.SETTLING) {
            assertEquals(1, completions)
        } else {
            fun assertLibrary() {
                assertEquals(listOf("home", "library"), routes.snapshot())
                assertEquals("library", activity.nativeScreenRoute())
                assertSame(library, owners.getValue("library"))
                assertFalse(motion.moving)
            }
            assertLibrary()
            if (scenario == CoverCase.DRAG_CANCEL) {
                dispatcher.dispatchOnBackCancelled()
                assertLibrary()
                dispatcher.dispatchOnBackStarted(start)
                dispatcher.dispatchOnBackProgressed(drag)
                assertLibrary()
            }
            dispatcher.onBackPressed()
        }
        assertLiveHome()
        if (scenario == CoverCase.SETTLING) {
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals("The old settle cannot finish again", 1, completions)
            assertLiveHome()
        }
    }
}
