package app.smallthingz.reverb

import android.animation.ValueAnimator
import android.app.Application
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.reverb.ReverbService.BufferSlot.ONE_SHOT
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
import java.lang.reflect.Modifier
import java.time.Duration
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class, shadows = [ServiceStateOsShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeCaptureRangeHandoffTest : HomeRecorderFixture() {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun heldVisualizationResetsDoNotRetainRetiredCallbacksAndOnlyApplyToCurrentEpoch() {
        val recorder = Robolectric.buildService(ReverbService::class.java).get()
        val mailbox = read<IdentityFrameMailbox<ReverbService.VisualizationCallback,
            ReverbService.VisualizationFrame>>(recorder, "visualizationCallbacks")
        val held = mutableListOf<Runnable>()
        var acceptsPosts = true
        write(recorder, "audioHandler", object : Handler(Looper.getMainLooper()) {
            override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
                if (!acceptsPosts) return false
                held += checkNotNull(msg.callback)
                return true
            }
        })
        val home = ReverbService.VisualizationCallback { error("No frames expected") }
        val replacement = ReverbService.VisualizationCallback { error("No replacement frames expected") }

        recorder.setVisualizationCallback(home)
        recorder.setVisualizationCallback(replacement)
        recorder.clearVisualizationCallback(replacement) // Queues a reset for fallback Home.
        recorder.clearVisualizationCallback(home) // Retires both held Home epochs.
        recorder.setVisualizationCallback(home) // Same callback, fresh epoch.
        assertSame(home, mailbox.current())
        assertEquals(5, held.size)

        // Inspect the actual Handler payload while held. A stale no-op can still retain
        // a Registration and its callback before dispatch. Avoid a GC-dependent assertion.
        held.forEach { reset ->
            reset.javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.forEach { field ->
                field.isAccessible = true
                val value = field.get(reset)
                assertTrue("Unexpected reference in queued reset: ${field.type.name}",
                    value == null || value === recorder || value is Long || value is Boolean)
            }
        }

        write(recorder, "visualizationFaulted", true)
        repeat(4) {
            held.removeAt(0).run()
            assertTrue(read<Boolean>(recorder, "visualizationFaulted"))
            assertNull(read<AudioVisualizationAnalyzer?>(recorder, "visualizationAnalyzer"))
        }
        held.removeAt(0).run()
        val analyzer = checkNotNull(read<AudioVisualizationAnalyzer?>(recorder, "visualizationAnalyzer"))
        assertFalse(read<Boolean>(recorder, "visualizationFaulted"))

        acceptsPosts = false
        recorder.setVisualizationCallback(replacement)
        assertSame(home, mailbox.current())
        assertEquals(1, mailbox.size())
        assertTrue(held.isEmpty())

        acceptsPosts = true
        recorder.clearVisualizationCallback(home)
        assertNull(mailbox.current())
        write(recorder, "visualizationFaulted", true)
        write(analyzer, "smoothedActivity", .55f)
        held.single().run()
        assertFalse(read<Boolean>(recorder, "visualizationFaulted"))
        assertSame(analyzer, read<AudioVisualizationAnalyzer?>(recorder, "visualizationAnalyzer"))
        assertEquals(0f, read<Float>(analyzer, "smoothedActivity"), 0f)
    }

    @Test fun rangeHandoffReleasesOnlyTheVisualizationLeaseAndHomeReacquiresItOnce() = withScene {
        val connection = activity.connections.single()
        val first = requireNotNull(mailbox.currentRegistration())
        val source = liveSource()
        val pending = frame(.9f)
        assertTrue(mailbox.publish(first, pending))
        assertEquals(1, foreground.size())

        val before = audioPosts
        prepare()
        assertEquals(source, screen.rangeOpeningSource)
        assertNull(mailbox.currentRegistration())
        assertEquals(0, mailbox.size())
        // One reset and one real acquisition. Neither has run on the paused audio looper.
        assertEquals(before + 2, audioPosts)
        mailbox.dispatchPending { _, _ -> fail("Retired Home received a pending frame") }
        assertFalse(mailbox.publish(first, pending))
        repeat(3) { screen.themeChanged() }
        assertEquals(before + 2, audioPosts)
        assertSame(connection, activity.connections.single())
        assertEquals(1, foreground.size())
        assertTrue(screen.back())
        val returned = requireNotNull(mailbox.currentRegistration())
        assertEquals(first.epoch + 1, returned.epoch)
        assertEquals(before + 3, audioPosts)
        repeat(3) { screen.themeChanged() }
        assertSame(returned, mailbox.currentRegistration())
        assertEquals(before + 3, audioPosts)

        main.idle() // The now-stale, successful acquisition must not reopen the editor.
        assertTrue(item("home.capture.one").checked)
        assertNull(screen.rangeOpeningSource)
        assertSame(returned, mailbox.currentRegistration())
        assertEquals(1, mailbox.size())
        assertSame(connection, activity.connections.single())
        assertEquals(1, foreground.size())
        assertEquals(ReverbService.STATE_LISTENING, read<Int>(service, "state"))
        assertTrue(read<Boolean>(service, "durableListeningIntentEnabled"))
    }

    @Test fun snapshotArrivalAndPredictiveCloseKeepThePreDetachSource() = withScene {
        val expected = liveSource()
        var atDetach: NativeHomeRangeSource? = null
        measuredBlob().addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { atDetach = screen.rangeOpeningSource }
        })
        prepare()
        val frozen = requireNotNull(atDetach)
        assertEquals(expected, frozen)
        assertSame(frozen, screen.rangeOpeningSource)
        assertNull(blob.captureOpeningSource())
        val (id, view) = awaitMountedRange()
        val content = read<NativeHomeRangeContent>(read<Any>(screen, "draft"), "content")
        val snapshot = read<ReverbService.TimelineSnapshot>(content, "source")
        assertEquals(4.0, snapshot.durationSeconds, .0001)
        assertSame(frozen, content.openingSource)
        val opening = read<NativeHomeRangeOpening>(content, "opening")
        val shape = requireNotNull(read<Drawable?>(opening, "body"))
        assertSame(frozen, read<NativeHomeRangeSource>(shape, "source"))
        assertEquals(0f, view.alpha, 0f)
        advanceFrames(12)
        assertTrue(read<Float>(shape, "progress") in 0.01f..0.95f)

        screen.action("range.end", "3")
        screen.action("range.start", "1")
        activity.setTheme(R.style.Theme_Reverb_Dark)
        screen.themeChanged()
        assertSame(view, requireNotNull(mounted()).second)
        assertSame(frozen, screen.rangeOpeningSource)
        assertEquals(1f, requireNotNull(view.createAccessibilityNodeInfo().rangeInfo).current, 0f)

        assertTrue(back.start(0f))
        back.progress(.9f)
        assertBackPose(view, frozen, .9f)
        back.cancel()
        advanceFrames(16)
        assertEquals(1f, view.alpha, 0f)
        assertFalse(screen.commitRangeBack(id))
        assertEquals(id to view, mounted())
        assertSame(content, read<NativeHomeRangeContent>(read<Any>(screen, "draft"), "content"))
        assertSame(snapshot, read<ReverbService.TimelineSnapshot>(content, "source"))
        assertEquals(1, snapshot.channelCount)
        assertEquals("1", item("range.start").value)
        assertEquals("3", item("range.end").value)
        assertEquals(activity.getString(R.string.player_play), item("range.preview").label)
        assertEquals(1f, requireNotNull(view.createAccessibilityNodeInfo().rangeInfo).current, 0f)
        assertTrue(item("range.duration").enabled)
        assertTrue(content.admitsInput())

        assertTrue(back.start(0f))
        back.progress(1f)
        assertBackPose(view, frozen, 1f)
        assertEquals("1", item("range.start").value)
        assertEquals("3", item("range.end").value)
        assertEquals(1, snapshot.channelCount)
        assertTrue(back.pressed(tracked = true))
        assertNull(mounted())
        assertNull(view.parent)
        assertFalse(screen.commitRangeBack(id))

        blobSize = 168
        mountPage()
        val next = liveSource()
        assertTrue(next.radius < frozen.radius)
        prepare()
        val (nextId, nextView) = awaitMountedRange()
        assertNotEquals(id, nextId)
        assertNotSame(view, nextView)
        assertEquals(next, screen.rangeOpeningSource)
        assertSame(screen.rangeOpeningSource, screen.beginRangeBack(nextId))
        assertFalse(screen.commitRangeBack(id))
        assertTrue(screen.commitRangeBack(nextId))
    }

    private inner class Scene(val service: ReverbService) {
        val host = FrameLayout(activity)
        val mailbox = read<IdentityFrameMailbox<ReverbService.VisualizationCallback, ReverbService.VisualizationFrame>>(
            service, "visualizationCallbacks")
        val foreground = read<UiForegroundOwnerTracker>(service, "appUiForegroundOwners")
        val back = NativeHomeRangeBack(host, ::mounted, screen::beginRangeBack, screen::cancelRangeBack,
            screen::commitRangeBack, screen::closeRangeWithoutMotion)
        var audioPosts = 0
        var blobSize = 240
        private var wave: NativeLibraryRangeView? = null
        private var inspectPost: (() -> Unit)? = null

        fun start() {
            write(service, "audioHandler", object : Handler(Looper.getMainLooper()) {
                override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
                    audioPosts++
                    inspectPost?.invoke()
                    return super.sendMessageAtTime(msg, uptimeMillis)
                }
            })
            activity.setContentView(host)
            onInvalidated = ::mountPage
            connect(service)
            main.idle()
            assertTrue(item("home.capture.one").checked)
            assertTrue(host.hasWindowFocus())
            assertEquals(1, mailbox.size())
        }

        fun advanceFrames(count: Int) {
            repeat(count) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(16))
                main.idle()
            }
        }

        fun item(id: String) = screen.page().items.single { it.id == id }
        fun measuredBlob() = host.getChildAt(0) as NativeMeasuredBlob
        fun mounted(): Pair<String, NativeLibraryRangeView>? =
            wave?.takeIf { it.parent === host && it.isAttachedToWindow }?.let { (it.tag as String) to it }

        fun awaitMountedRange(): Pair<String, NativeLibraryRangeView> {
            // Removing the blob can queue a traversal ahead of the audio work and its main-thread reply.
            // Stop at the first mounted frame so the test still observes the opening animation.
            val observations = mutableListOf<String>()
            main.idle()
            for (frame in 0..12) {
                val page = screen.page()
                val rangeId = page.items.singleOrNull { it.kind == "library-range" }?.id
                val draft = read<Any?>(screen, "draft")
                val snapshot = draft?.let { read<ReverbService.TimelineSnapshot>(it, "snapshot") }
                val attached = host.isAttachedToWindow
                val pair = mounted()
                observations += "frame=$frame page=${page.title} preparing=${page.items.any { it.id == "range.preparing" }} " +
                    "snapshotSeconds=${snapshot?.durationSeconds} range=$rangeId wave=${wave?.tag} " +
                    "parentMatches=${wave?.parent === host} waveAttached=${wave?.isAttachedToWindow} " +
                    "hostAttached=$attached reserved=${screen.rangeOpeningSource != null}"
                assertTrue(observations.last(), attached)
                if (pair != null) {
                    assertNotNull(observations.last(), snapshot)
                    assertEquals(observations.last(), rangeId, pair.first)
                    return pair
                }
                if (frame < 12) advanceFrames(1)
            }
            throw AssertionError("Range did not mount: ${observations.joinToString("\n")}\n" +
                "notice=${read<String?>(screen, "notice")} feedback=${newEvents.map { it.message }}")
        }

        // Use the same two slot entry points as NativeReverbWindow. Keep the scene measured
        // while the real service posts its state, acquisition and visualization callbacks.
        fun mountPage() {
            val items = screen.page().items
            val capture = items.singleOrNull { it.kind == "blob" }
            if (capture == null) blob.unmount() else
                blob.mount(host, capture, 12, 40, 12 + blobSize, 40 + blobSize, false, screen::action)
            val range = items.singleOrNull { it.kind == "library-range" }
            if (wave?.tag != range?.id) {
                wave?.let { host.removeView(it) }
                wave = null
            }
            if (range != null) {
                RangeViewSlots.mount(host, range.id, 32, 300, 320, 100)
                wave = requireNotNull(host.findViewWithTag<NativeLibraryRangeView>(range.id))
            }
            fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            host.measure(exact(420), exact(640))
            host.layout(0, 0, 420, 640)
        }

        fun frame(level: Float) = ReverbService.VisualizationFrame(level, FloatArray(8) { level },
            bufferSlot = ONE_SHOT, captureCommandGeneration = 0)

        fun liveSource(): NativeHomeRangeSource {
            val registration = requireNotNull(mailbox.currentRegistration())
            val control = measuredBlob()
            val resting = control.measuredBaseRadius()
            assertTrue(mailbox.publish(registration, frame(.75f)))
            mailbox.dispatchPending { callback, value -> callback.frame(value) }
            val radius = control.measuredBaseRadius()
            assertTrue(radius > resting)
            val origin = IntArray(2).also(control::getLocationInWindow)
            val expected = NativeHomeRangeSource(origin[0] + control.width * .5f,
                origin[1] + control.height * .5f, radius, control.windowToken)
            assertEquals(expected, blob.captureOpeningSource())
            return expected
        }

        fun prepare() {
            // The acquisition is the last audio post made synchronously by this action.
            // Inspect publication at admission, before the service can deliver the snapshot.
            var preparingAtPost = false
            inspectPost = {
                preparingAtPost = screen.page().items.any { it.id == "range.preparing" } &&
                    screen.rangeOpeningSource != null && mailbox.currentRegistration() == null
            }
            try { screen.action("home.range.one", "") } finally { inspectPost = null }
            assertTrue("The preparing editor must own the handoff before acquisition", preparingAtPost)
            assertEquals(activity.getString(R.string.export_range_title), screen.page().title)
            assertEquals(activity.getString(R.string.preparing_audio_selection), item("range.preparing").label)
            assertTrue(item("draft.cancel").enabled)
            assertFalse(item("range.submit").enabled)
            assertFalse(screen.page().items.any { it.kind == "blob" || it.kind == "library-range" })
        }

        fun assertBackPose(view: View, source: NativeHomeRangeSource, progress: Float) {
            val motion = read<NativeHomeRangeBackMotion>(back, "motion")
            val overlay = read<Drawable>(motion, "frame")
            assertSame(source, read<NativeHomeRangeSource>(overlay, "source"))
            assertEquals(progress, read<Float>(overlay, "progress"), .0001f)
            overlay.draw(Canvas())
            val rect = read<RectF>(overlay, "rect")
            val origin = IntArray(2).also(host::getLocationInWindow)
            val target = IntArray(2).also(view::getLocationInWindow)
            fun mix(a: Float, b: Float) = a + (b - a) * progress
            assertEquals(mix(target[0] + view.width * .5f, source.cx) - origin[0], rect.centerX(), .001f)
            assertEquals(mix(target[1] + view.height * .5f, source.cy) - origin[1], rect.centerY(), .001f)
            assertEquals(mix(view.width.toFloat(), 2 * source.radius), rect.width(), .001f)
            assertEquals(mix(view.height.toFloat(), 2 * source.radius), rect.height(), .001f)
            assertSame(host, view.parent)
            assertEquals(0f, view.alpha, 0f)
        }
    }

    private fun withScene(block: Scene.() -> Unit) {
        val previousScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val previousDelay = ShadowChoreographer.getFrameDelay()
        val previousPaused = ShadowChoreographer.isPaused()
        try {
            setScale.invoke(null, 1f)
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            ShadowChoreographer.setPaused(true)
            withHomeCaptureStores(temporary.newFolder()) { service, one ->
                val pcm = ByteArray(8000 * 4 * 2)
                assertEquals(pcm.size, one.append(pcm, 0, pcm.size))
                one.sealActiveChunk()
                write(service, "state", ReverbService.STATE_LISTENING)
                write(service, "durableListeningIntentEnabled", true)
                val scene = Scene(service)
                try {
                    scene.start()
                    scene.block()
                } finally {
                    onInvalidated = {}
                    scene.back.clear()
                    screen.stop()
                    blob.unmount()
                }
                // Home releases both a cancelled reply and a committed draft on its IO worker.
                // Keep the store and its filesystem fixture alive through that release.
                fun activeLeases() = synchronized(one) { read<Int>(one, "activeRangeLeases") }
                val deadline = System.nanoTime() + 5_000_000_000L
                while (activeLeases() > 0 && System.nanoTime() < deadline) Thread.sleep(10)
                assertEquals("A retired timeline still pins capture audio", 0, activeLeases())
                assertFalse(one.hasRangeLeaseCloseFailure())
            }
        } finally {
            ShadowChoreographer.setFrameDelay(previousDelay)
            ShadowChoreographer.setPaused(previousPaused)
            setScale.invoke(null, previousScale)
        }
    }

    companion object {
        private fun write(owner: Any, name: String, value: Any) =
            owner.javaClass.getDeclaredField(name).run { isAccessible = true; set(owner, value) }

        @Suppress("UNCHECKED_CAST")
        private fun <T> read(owner: Any, name: String): T = owner.javaClass.getDeclaredField(name).run {
            isAccessible = true
            get(owner) as T
        }
    }
}
