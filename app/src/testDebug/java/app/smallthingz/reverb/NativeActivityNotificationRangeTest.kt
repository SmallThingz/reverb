package app.smallthingz.reverb

import android.Manifest.permission.RECORD_AUDIO
import android.animation.ValueAnimator
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import androidx.activity.BackEventCompat
import androidx.lifecycle.Lifecycle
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
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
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
        val targetHeight = (256 * host.resources.displayMetrics.density).toInt().coerceAtMost(motion.height)
        motion.layoutParams = motion.layoutParams.apply { height = targetHeight }
        val viewport = host.getChildAt(0) as ScrollView
        val submit = requireNotNull(host.findViewWithTag<View>("range.submit"))
        val footer = requireNotNull(host.findViewWithTag<View>("range.footer"))
        await("settled, scrollable Home range before notification") {
            motion.height == targetHeight && viewport.canScrollVertically(1) &&
                !host.isLayoutRequested && !viewport.isLayoutRequested && submit.isLaidOut
        }
        fun bounds(view: View) = Rect(0, 0, view.width, view.height).also { host.offsetDescendantRectToMyCoords(view, it) }
        val action = bounds(submit)
        val wave = requireNotNull(host.findViewWithTag<View>(slot))
        val waveTop = bounds(wave).top
        val initialScroll = viewport.scrollY
        viewport.scrollBy(0, 12)
        assertTrue(viewport.scrollY > initialScroll)
        assertEquals(waveTop - (viewport.scrollY - initialScroll), bounds(wave).top)
        assertEquals(action, bounds(submit))
        assertTrue(!action.isEmpty && Rect(0, 0, host.width, host.height).contains(action))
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
                val owners = ReflectionHelpers.getField<Map<String, NativeScreen>>(activity, "owners")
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
                    disconnectDuringEntry(controller, motion, renderer, home, requireNotNull(homeConnection), slot)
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

    private fun disconnectDuringEntry(controller: ActivityController<MainActivity>, motion: NativeScreenMotion,
                                      renderer: NativeReverbWindow, home: NativeHomeScreen,
                                      connection: ServiceConnection, slot: String) {
        val activity = controller.get()
        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        val owners = ReflectionHelpers.getField<Map<String, NativeScreen>>(activity, "owners")
        val marker = ColorDrawable(Color.CYAN).apply { setBounds(4, 4, 12, 12) }
        try {
            tapNotification(controller) {
                assertTrue(requireNotNull(motion.content.findViewWithTag<View>(slot)).isShown)
                motion.content.overlay.add(marker)
            }
        } finally {
            motion.content.overlay.remove(marker)
        }
        // nativeScreenRoute() is deliberately null during motion. Waiting for "library" there
        // would miss the period when real Library content and the captured Range are both drawn.
        await("first presented Library page with an unfinished forward entry") {
            val pose = ReflectionHelpers.getField<Float>(motion, "pose")
            motion.moving && ReflectionHelpers.getField<Boolean>(motion, "destinationPresented") &&
                motion.height * pose > 12f && motion.height * (1f - pose) > 12f
        }
        assertTrue(ReflectionHelpers.getField<Boolean>(motion, "entering"))
        assertTrue(ReflectionHelpers.getField<Boolean>(motion, "committed"))
        assertEquals("library", ReflectionHelpers.getField<String>(motion, "panel"))
        val library = owners.getValue("library")
        val filesTitle = activity.getString(R.string.files_tab)
        assertEquals(filesTitle, ReflectionHelpers.getField<NativePage>(activity, "presented").title)
        assertEquals(listOf("home", "library"), routes.snapshot())
        assertEquals(slot, requireNotNull(home.coveredRangePreviewPage()).items.single { it.kind == "library-range" }.id)

        val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        fun pixel(y: Float = 8f, draw: (Canvas) -> Unit): Int {
            sample.eraseColor(Color.TRANSPARENT)
            draw(Canvas(sample).apply { translate(-8f, -y) })
            return sample.getPixel(0, 0)
        }
        val libraryMarker = ColorDrawable(Color.MAGENTA).apply { setBounds(4, 4, 12, 12) }
        motion.content.overlay.add(libraryMarker)
        try {
            val source = requireNotNull(ReflectionHelpers.getField<Picture?>(motion, "source"))
            assertEquals("The recorded source is the range that was on screen", Color.CYAN, pixel { it.drawPicture(source) })
            val libraryTop = motion.height * (1f - ReflectionHelpers.getField<Float>(motion, "pose"))
            assertEquals("The entry still exposes the outgoing range", Color.CYAN, pixel { motion.draw(it) })
            assertEquals("Live Library is already visible below the range", Color.MAGENTA, pixel(libraryTop + 8f, motion::draw))
            connection.onServiceDisconnected(ComponentName(activity, ReverbService::class.java))
            assertEquals("The first draw after disconnect uses live Library", Color.MAGENTA, pixel { motion.draw(it) })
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
            assertNull(NativeLibraryRangeSlots.published(slot))
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            assertSameLibrary()
        } finally {
            motion.content.overlay.remove(libraryMarker)
            sample.recycle()
        }
    }

    private fun disconnectDuringBack(scenario: CoverCase, activity: MainActivity, motion: NativeScreenMotion,
                                     renderer: NativeReverbWindow, home: NativeHomeScreen,
                                     connection: ServiceConnection, slot: String) {
        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        val owners = ReflectionHelpers.getField<Map<String, NativeScreen>>(activity, "owners")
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

        // Add a pixel to the live child only after Motion has recorded both pictures.
        val marker = ColorDrawable(Color.MAGENTA).apply { setBounds(4, 4, 12, 12) }
        val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        fun displayedPixel(): Int {
            sample.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(sample)
            canvas.translate(-(motion.content.left + 8f), -(motion.content.top + 8f))
            motion.draw(canvas)
            return sample.getPixel(0, 0)
        }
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
        motion.content.overlay.add(marker)
        try {
            assertNotEquals("The drag draws the acquired pictures", Color.MAGENTA, displayedPixel())
            var completions = 0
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
            assertEquals("Disconnect exposes the live child on the first draw", Color.MAGENTA, displayedPixel())
            assertFalse(motion.moving)
            assertFalse(motion.ownsPanelBack)
            assertNull(ReflectionHelpers.getField<Picture?>(motion, "destination"))
            assertNull(ReflectionHelpers.getField<Picture?>(motion, "home"))
            assertNull(ReflectionHelpers.getField<Any?>(renderer, "coveredHomeRange"))
            assertNull(home.coveredRangePreviewPage())
            assertNull(NativeLibraryRangeSlots.published(slot))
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
        } finally {
            motion.content.overlay.remove(marker)
            sample.recycle()
        }
    }
}
