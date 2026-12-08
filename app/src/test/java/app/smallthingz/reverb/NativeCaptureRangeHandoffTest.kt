package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.IdentityFrameMailbox
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeBack
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeBackMotion
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeOpening
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeSource
import android.animation.ValueAnimator
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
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

    @Test fun snapshotArrivalAndPredictiveCloseKeepThePreDetachSource() = rangeBackDuringOpening(0f)

    @Test fun partialBackCanMoveTowardOpenWithoutLeavingTheHeldOpeningPhase() = rangeBackDuringOpening(.4f)

    private fun rangeBackDuringOpening(initialBack: Float) = withScene {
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
        assertTrue(read<Float>(shape, "visual") in 0.01f..0.95f)

        screen.action("range.end", "3")
        screen.action("range.start", "1")
        activity.setTheme(R.style.Theme_Reverb_Dark)
        screen.themeChanged()
        assertSame(view, requireNotNull(mounted()).second)
        assertSame(frozen, screen.rangeOpeningSource)
        assertEquals(1f, requireNotNull(view.createAccessibilityNodeInfo().rangeInfo).current, 0f)

        val openVisual = read<Float>(shape, "visual")
        val forwardMorph = ((openVisual - .07f) / .93f).coerceIn(0f, 1f)
        val forward = framePixels(shape, read(opening, "layer"))
        assertTrue(forward.any { it ushr 24 != 0 })
        assertTrue(back.start(initialBack))
        assertSame(null, read<Drawable?>(opening, "body"))
        assertBackPose(view, frozen, initialBack, openVisual, forwardMorph)
        if (initialBack != 0f) {
            back.progress(.2f)
            assertBackPose(view, frozen, .2f, openVisual, forwardMorph)
            back.progress(0f)
        }
        assertArrayEquals(forward, assertBackPose(view, frozen, 0f, openVisual, forwardMorph))
        back.progress(.9f)
        assertBackPose(view, frozen, .9f, openVisual, forwardMorph)
        back.progress(.95f)
        val disk = assertBackPose(view, frozen, .95f, openVisual, forwardMorph)
        back.progress(.99f)
        assertArrayEquals(disk, assertBackPose(view, frozen, .99f, openVisual, forwardMorph))
        back.cancel()
        advanceFrames(3)
        val returnedAlpha = view.alpha
        assertTrue(returnedAlpha > 0f && returnedAlpha < 1f)
        val returning = backFrame()
        val returnedPixels = framePixels(returning, host)
        assertTrue(back.start(.5f))
        assertSame(returning, backFrame())
        assertEquals(returnedAlpha, view.alpha, 0f)
        assertArrayEquals(returnedPixels, framePixels(backFrame(), host))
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
        assertFrozenDisk(view, frozen)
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
        val nextContent = read<NativeHomeRangeContent>(read<Any>(screen, "draft"), "content")
        val nextOpening = read<NativeHomeRangeOpening>(nextContent, "opening")
        val nextAnimator = requireNotNull(read<ValueAnimator?>(nextOpening, "animation"))
        assertTrue(nextAnimator.isStarted)
        assertTrue(screen.commitRangeBack(nextId))
        assertFalse(nextAnimator.isStarted)
        assertNull(read<ValueAnimator?>(nextOpening, "animation"))
        assertNull(read<Drawable?>(nextOpening, "body"))
    }

    @Test fun settledWaveformBackHoldsTheReleasedSourceDisk() = withScene(patterned = true) {
        val expected = liveSource()
        prepare()
        val (id, view) = awaitMountedRange()
        val source = requireNotNull(screen.rangeOpeningSource)
        assertEquals(expected, source)
        val draft = read<Any>(screen, "draft")
        val content = read<NativeHomeRangeContent>(draft, "content")
        val opening = read<NativeHomeRangeOpening>(content, "opening")
        fun settled() = read<Boolean>(content, "finished") && read<Drawable?>(opening, "body") == null &&
            view.alpha == 1f && content.admitsInput()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!settled() && System.nanoTime() < deadline) {
            advanceFrames(1)
            Thread.sleep(1) // the real snapshot reader also needs its IO thread
        }
        assertTrue("opening, read and reveal must finish before Back", settled())
        val signal = requireNotNull(read<FloatArray?>(view, "lastDetail"))
        assertTrue("actual snapshot must yield a nonflat waveform", signal.maxOrNull()!! > signal.minOrNull()!!)
        // Exercise the actual frozen lease from this admitted reader-backed range, not a fake contour.
        val body = requireNotNull(view.acquireHomeRangeBackBody(1f))
        var allocatedPixels: Bitmap? = null
        try {
            val bodyPixels = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            allocatedPixels = bodyPixels
            val bounds = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
            var paths = 0
            val painted = object : Canvas(bodyPixels) {
                override fun drawPath(path: Path, paint: Paint) {
                    ++paths
                    assertTrue(paint.isAntiAlias)
                    assertTrue(paint.isDither)
                    assertTrue(paint.isFilterBitmap)
                    super.drawPath(path, paint)
                }
            }
            val saved = painted.saveCount
            assertTrue(body.draw(painted, bounds, 1f))
            assertEquals(5, paths) // built fill/edge, selected fill/light/edge; no bitmap transport.
            assertEquals(saved, painted.saveCount)
            val primary = IllegalStateException("selected path")
            val cleanup = IllegalStateException("restoration")
            var attemptedPaths = 0
            var failedRestore = false
            val throwing = object : Canvas(bodyPixels) {
                override fun drawPath(path: Path, paint: Paint) {
                    if (++attemptedPaths == 3) throw primary
                    super.drawPath(path, paint)
                }
                override fun restoreToCount(saveCount: Int) {
                    super.restoreToCount(saveCount)
                    if (!failedRestore) {
                        failedRestore = true
                        throw cleanup
                    }
                }
            }
            val originalSave = throwing.saveCount
            try {
                body.draw(throwing, bounds, 1f)
                fail("Actual selected-path failure must escape")
            } catch (failure: IllegalStateException) {
                assertSame(primary, failure)
                assertArrayEquals(arrayOf(cleanup), failure.suppressed)
            }
            assertEquals(originalSave, throwing.saveCount)
            assertTrue(body.draw(painted, bounds, 1f)) // cleanup failure is not a native/physical rollback claim.
        } finally {
            try { body.close() } finally { allocatedPixels?.recycle() }
        }
        assertEquals(activity.getString(R.string.player_play), item("range.preview").label)
        val origin = IntArray(2).also(host::getLocationInWindow)
        val cx = source.cx - origin[0]
        val cy = source.cy - origin[1]
        val r = source.radius
        val w = host.width
        val h = host.height
        assertTrue(r > 4 && cx-r > 2 && cy-r > 2 && cx+r < w-2 && cy+r < h-2)
        assertTrue(view.top > cy+r && view.right <= w && view.bottom <= h)
        assertTrue(back.start(0f))
        val motion = read<NativeHomeRangeBackMotion>(back, "motion")
        val overlay = read<Drawable>(motion, "frame")
        fun capture(p: Float): IntArray {
            back.progress(p)
            assertSame(overlay, read<Drawable>(motion, "frame"))
            assertSame(draft, read<Any>(screen, "draft"))
            assertSame(source, screen.rangeOpeningSource)
            assertEquals(id to view, mounted())
            assertSame(host, view.parent)
            assertEquals(0f, view.alpha, 0f)
            // The production overlay subtracts host.getLocationInWindow itself.
            // Transparent full-host canvas: no crop, chrome, manually applied transform or fake waveform.
            val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            return try {
                overlay.draw(Canvas(bitmap))
                IntArray(w*h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
            } finally { bitmap.recycle() }
        }
        val beforeStart = item("range.start").value
        val beforeEnd = item("range.end").value
        try {
            // Released timeline scales about its center. For positive morph, the
            // path and center track span local x=0..width. Measure the drawn
            // horizontal envelope and axis, not the Drawable's destination Rect.
            fun checkIntermediate(pixels: IntArray, raw: Float) {
                val m = ((1f - raw - .07f) / .93f).coerceIn(0f, 1f)
                val target = IntArray(2).also(view::getLocationInWindow)
                val x = cx + m * (target[0] - origin[0] + view.width / 2f - cx)
                val y = cy + m * (target[1] - origin[1] + view.height / 2f - cy)
                val halfWidth = r + m * (view.width / 2f - r)
                var left = w
                var right = -1
                var top = h
                var bottom = -1
                for (i in pixels.indices) if (pixels[i] ushr 24 != 0) {
                    left = minOf(left, i % w); right = maxOf(right, i % w)
                    top = minOf(top, i / w); bottom = maxOf(bottom, i / w)
                }
                assertTrue(right > left && bottom > top)
                assertEquals(x - halfWidth, left.toFloat(), 2f)
                assertEquals(x + halfWidth, right + 1f, 2f)
                assertEquals(y, (top + bottom + 1) / 2f, 2f)
            }
            checkIntermediate(capture(.50f), .50f)
            val early = capture(.25f)
            val late = capture(.95f)
            val terminal = capture(.99f)
            assertTrue("early waveform must be painted below the source disk",
                early.indices.any { it / w > cy+r+2 && early[it] ushr 24 != 0 })
            assertFalse(early.contentEquals(late))
            assertArrayEquals("released layer is stationary throughout the last 7%", late, terminal)
            val center = late[cy.toInt()*w + cx.toInt()]
            assertTrue("empty layer is not a disk", center ushr 24 != 0)
            for (y in 0 until h) for (x in 0 until w) {
                val dx = x + .5f - cx
                val dy = y + .5f - cy
                val d2 = dx*dx + dy*dy
                val pixel = late[y*w+x]
                if (d2 < (r-2)*(r-2)) assertEquals(center, pixel)
                if (d2 > (r+2)*(r+2)) assertEquals(0, pixel ushr 24)
            }
            // Same Looper turn: cancel queues a return but receives no advanced frame.
            // Retake anchors .50 to the still-held RAW .99, not inverseMorph(disk)=.93.
            back.cancel()
            assertTrue(back.start(.50f))
            assertArrayEquals(terminal, capture(.48f)) // held * .48/.50 = .9504
            val out = capture(.40f)
            checkIntermediate(out, .99f * .40f / .50f)
            assertFalse(terminal.contentEquals(out))
            // Deliver frames to any superseded return; it cannot reveal/release this mount.
            advanceFrames(20)
            val after = capture(.40f)
            checkIntermediate(after, .99f * .40f / .50f)
            assertEquals(beforeStart, item("range.start").value)
            assertEquals(beforeEnd, item("range.end").value)
        } finally {
            back.cancel()
            var frames = 0
            while (view.alpha != 1f && frames++ < 120) advanceFrames(1)
        }
        assertEquals(beforeStart, item("range.start").value)
        assertEquals(beforeEnd, item("range.end").value)
        assertEquals(id to view, mounted())
        assertSame(draft, read<Any>(screen, "draft"))
        assertEquals(1f, view.alpha, 0f)
    }

    private inner class Scene(val service: ReverbService) {
        val host = FrameLayout(activity)
        val mailbox = read<IdentityFrameMailbox<ReverbService.VisualizationCallback, ReverbService.VisualizationFrame>>(
            service, "visualizationCallbacks")
        val foreground = read<UiForegroundOwnerTracker>(service, "appUiForegroundOwners")
        val back = NativeHomeRangeBack(host, ::mounted, screen::beginRangeBack, screen::cancelRangeBack,
            screen::commitRangeBack, screen::closeRangeWithoutMotion, screen::acquireRangeBackBody)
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
            val captured = requireNotNull(blob.captureOpeningSource())
            assertEquals(expected, captured.copy(rootGeometry = null))
            val geometry = requireNotNull(captured.rootGeometry)
            assertSame(host, geometry.root)
            assertEquals(control.left + control.width * .5f, geometry.x, 0f)
            assertEquals(control.top + control.height * .5f, geometry.y, 0f)
            assertEquals(minOf(control.width, control.height) * 2f * control.measuredBaseRadiusFraction(),
                geometry.diameter, 0f)
            return captured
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

        fun backFrame(): Drawable = read(read<NativeHomeRangeBackMotion>(back, "motion"), "frame")

        fun framePixels(overlay: Drawable, plane: View): IntArray {
            val image = Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)
            try {
                val origin = IntArray(2).also(host::getLocationInWindow)
                val location = IntArray(2).also(plane::getLocationInWindow)
                val canvas = Canvas(image)
                canvas.translate((location[0] - origin[0]).toFloat(), (location[1] - origin[1]).toFloat())
                overlay.draw(canvas)
                return IntArray(image.width * image.height).also {
                    image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
                }
            } finally {
                image.recycle()
            }
        }

        fun assertFrozenDisk(view: View, source: NativeHomeRangeSource) {
            val overlay = backFrame()
            assertSame(source, read<NativeHomeRangeSource>(overlay, "source"))
            assertEquals(0f, read<Float>(overlay, "visual"), 0f)
            val geometry = requireNotNull(source.rootGeometry)
            assertSame(host, geometry.root)
            val radius = geometry.diameter * .5f
            val pixels = framePixels(overlay, host)
            assertTrue(pixels.any { it ushr 24 != 0 })
            // Exclude only the antialiased/resampled edge, not a guessed mixed destination rect.
            for (y in 0 until host.height) for (x in 0 until host.width) {
                val dx = x + .5f - geometry.x
                val dy = y + .5f - geometry.y
                val distance = kotlin.math.sqrt(dx * dx + dy * dy)
                val alpha = pixels[y * host.width + x] ushr 24
                if (distance < radius - 2f) assertTrue("inside ($x,$y)", alpha != 0)
                if (distance > radius + 2f) assertEquals("outside ($x,$y)", 0, alpha)
            }
            assertSame(host, view.parent)
            assertEquals(0f, view.alpha, 0f)
        }

        fun assertBackPose(view: View, source: NativeHomeRangeSource, progress: Float,
                           openVisual: Float = 1f, forwardMorph: Float? = null): IntArray {
            val overlay = backFrame()
            assertSame(source, read<NativeHomeRangeSource>(overlay, "source"))
            val visual = openVisual * (1f - progress)
            assertEquals(visual, read<Float>(overlay, "visual"), .0001f)
            val pixels = framePixels(overlay, host)
            assertTrue(pixels.any { it ushr 24 != 0 })
            val geometry = requireNotNull(source.rootGeometry)
            assertSame(host, geometry.root)
            val rootPose = read<app.smallthingz.nativecomponents.reverb.HomeRangeRootGeometry.Pose>(overlay, "frozenPose")
            val pose = read<FloatArray>(rootPose, "pose")
            val morph = if (progress == 0f && forwardMorph != null) forwardMorph
                else ((visual - .07f) / .93f).coerceIn(0f, 1f)
            fun mix(a: Float, b: Float) = a + (b - a) * morph
            assertEquals(mix(geometry.diameter / view.width, 1f), pose[0], .001f)
            assertEquals(mix(geometry.diameter / view.height, 1f), pose[1], .001f)
            assertEquals((geometry.x - (view.left + view.width * .5f)) * (1f - morph), pose[2], .001f)
            assertEquals((geometry.y - (view.top + view.height * .5f)) * (1f - morph), pose[3], .001f)
            assertEquals(RectF(0f, 0f, view.width.toFloat(), view.height.toFloat()), rootPose.localBounds)
            assertSame(host, view.parent)
            assertEquals(0f, view.alpha, 0f)
            return pixels
        }
    }

    private fun withScene(patterned: Boolean = false, block: Scene.() -> Unit) {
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
                if (patterned) for (i in 0 until pcm.size / 2) {
                    val magnitude = if (i / 2000 % 4 == 0) 23000 else 1000
                    val sample = if (i % 2 == 0) magnitude else -magnitude
                    pcm[2*i] = sample.toByte()
                    pcm[2*i+1] = (sample shr 8).toByte()
                }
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
