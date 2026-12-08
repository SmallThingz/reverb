package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeRangePreviewClock
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeOpening
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeSource
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeInput
import app.smallthingz.nativecomponents.reverb.HomeRangeMath
import app.smallthingz.nativecomponents.reverb.NativeFineSeekRust
import app.smallthingz.nativecomponents.reverb.NativeFineSeekPosition

import android.view.MotionEvent
import android.view.View
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.DurationBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.robolectric.annotation.LooperMode(org.robolectric.annotation.LooperMode.Mode.PAUSED)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class,
    qualifiers = "mdpi", shadows = [HomeClearServiceShadow::class, OwnershipPreviewShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService", "app.smallthingz.reverb.TimelineAudioPreviewController"])
class RangeExportEditorMathTest : HomeEndpointFixture() {
    @Test
    fun blobMorphUsesMeasuredRendererGeometryExactly() {
        val root = android.widget.FrameLayout(activity)
        activity.setContentView(root)
        root.layout(10, 20, 1010, 2020)
        blob.mount(root, NativeItem("home.capture.one", "Capture"), 200, 300, 800, 900, false) { _, _ -> }
        val view = root.getChildAt(0) as app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
        view.layout(200, 300, 800, 900)

        fun checkRadius(compact: Boolean, enabled: Boolean, activityLevel: Float, fraction: Float) {
            view.setMaterial(-1, -1, -1, compact, enabled)
            view.submitFrame(activityLevel, FloatArray(8), false)
            assertEquals(fraction, view.measuredBaseRadius() / 600f, 0.000001f)
        }
        checkRadius(false, true, 0f, 0.330f)
        val origin = IntArray(2)
        root.getLocationInWindow(origin)
        val source = checkNotNull(blob.captureOpeningSource())
        assertEquals(396f, 2f * source.radius, 0.0001f)
        assertEquals(500f, source.cx - origin[0], 0.0001f)
        assertEquals(600f, source.cy - origin[1], 0.0001f)
        checkRadius(false, true, 1f, 0.348f)
        checkRadius(true, true, 1f, 0.1843f)
        checkRadius(true, false, 1f, 0.1796f)

        // Capture an actual renderer-derived source in the exact content root. A generic
        // View is not a body backend and must decline without hiding or requesting samples.
        root.layout(10, 20, 610, 820)
        view.layout(150, 200, 450, 500)
        val measured = checkNotNull(blob.captureOpeningSource())
        assertEquals(300f * 0.1796f, measured.radius, 0.0001f)
        val captured = checkNotNull(app.smallthingz.nativecomponents.reverb.HomeRangeRootGeometry.Capture.from(view, root))
        val openingSource = NativeHomeRangeSource(measured.cx, measured.cy, measured.radius, measured.window, captured)
        view.visibility = android.view.View.INVISIBLE
        val ordinary = View(activity)
        root.addView(ordinary)
        ordinary.layout(0, 177, 500, 323)
        var refusedRequests = 0
        val refused = NativeHomeRangeOpening(ordinary) { refusedRequests++ }
        refused.prepare(openingSource)
        assertTrue(refused.readyToSample())
        ordinary.alpha = .25f // It now belongs to another presentation owner.
        refused.cancel()
        assertEquals(.25f, ordinary.alpha, 0f)
        assertEquals(0, refusedRequests)
        root.removeView(ordinary)

        val target = app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView(activity,
            R.string.range_export_duration, R.id.native_home_timeline_controls, { _, _ -> }, {}, {})
        root.addView(target)
        target.layout(0, 177, 500, 323)
        target.bind(1000, 0, 1000, null)
        target.homeWaveformProgress(FloatArray(64), 0, FloatArray(512), 0, false, false)
        var requests = 0
        val motion = NativeHomeRangeOpening(target, { requests++ }, target::homeOpeningMorph)
        try {
            motion.prepare(openingSource)
            assertFalse(motion.readyToSample())
            val animator = NativeHomeRangeOpening::class.java.getDeclaredField("animation")
                .apply { isAccessible = true }.get(motion) as android.animation.ValueAnimator
            assertEquals(760L, animator.duration)
            assertTrue(animator.interpolator is android.view.animation.PathInterpolator)
            fun seekVisual(visual: Float) {
                var low = 0f
                var high = 1f
                repeat(24) {
                    val middle = (low + high) * .5f
                    if (animator.interpolator.getInterpolation(middle) < visual) low = middle else high = middle
                }
                animator.setCurrentFraction((low + high) * .5f)
            }
            val ink = openingInk(root)
            assertEquals(captured.x, ink.exactCenterX(), 1f)
            assertEquals(captured.y, ink.exactCenterY(), 1f)
            assertEquals(captured.diameter, ink.width().toFloat(), 2f)
            assertEquals(captured.diameter, ink.height().toFloat(), 2f)
            // Do not treat raw animator fractions as released eased progress.
            seekVisual(.959f)
            assertEquals(0, requests)
            seekVisual(.961f)
            assertEquals(1, requests)
            assertTrue(motion.blocking)
            seekVisual(.981f)
            assertFalse(motion.blocking)
            openingInk(root) // Commit this actual overlay paint, not the queued animator pose.
            val lease = checkNotNull(motion.takeBodyForBack(openingSource))
            try {
                assertEquals(.981f, lease.visual, .00001f)
                assertEquals((.981f - .07f) / .93f, lease.materialMorph, .00001f)
                assertTrue(lease.rootPose)
                target.alpha = 0f // Back now owns the target; late read failure cannot unhide it.
                motion.cancel()
                assertEquals(0f, target.alpha, 0f)
                assertEquals(1, requests)
            } finally { lease.layer.close() }
        } finally {
            motion.cancel()
            target.close()
            root.removeView(target)
        }
    }

    private fun openingInk(host: android.view.ViewGroup): android.graphics.Rect {
        val bitmap = android.graphics.Bitmap.createBitmap(host.width, host.height, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            host.draw(android.graphics.Canvas(bitmap))
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val bounds = android.graphics.Rect()
            for (y in 0 until bitmap.height) {
                for (x in 0 until bitmap.width) {
                    if (android.graphics.Color.alpha(pixels[y * bitmap.width + x]) >= 128) {
                        bounds.union(x, y, x + 1, y + 1)
                    }
                }
            }
            assertFalse("Opening material must be visible", bounds.isEmpty)
            return bounds
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun subMinimumTimelineNeverInventsAudioPastTheRealEnd() {
        openRange(.02f.toDouble())
        assertEquals(.02f, endpoint(true).toFloat(), 0f)
        assertTrue(moveTo(.01f))
        assertEquals(RangeEditValues(0f, .02f), values())
        select(true)
        resize(.05)
        assertEquals(RangeEditValues(0f, .02f), values())
    }

    @Test
    fun rangeBoundariesPushEachOther_andPreserveMinimumRange() {
        openRange(100.0)
        fun checkMove(start: Float, end: Float, editEnd: Boolean, request: Float, lower: Float, upper: Float) {
            setValues(start, end)
            select(editEnd)
            assertTrue(moveTo(request))
            assertEquals(lower, values().startSeconds, .0001f)
            assertEquals(upper, values().endSeconds, .0001f)
        }
        checkMove(20f, 80f, false, 79.99f, 79.99f, 80.04f)
        checkMove(20f, 80f, true, 20.01f, 19.96f, 20.01f)
        checkMove(99.95f, 100f, true, 90f, 89.95f, 90f)
        checkMove(0f, .05f, false, 10f, 10f, 10.05f)
        checkMove(20f, 80f, false, -50f, 0f, 80f)
        checkMove(20f, 80f, true, 150f, 20f, 100f)
    }

    @Test
    fun selectionDurationMovesActiveBoundary_andDefaultsCleanlyToStartSemantics() {
        openRange(100.0)
        fun checkResize(end: Boolean, request: Double, lower: Float, upper: Float) {
            setValues(20f, 80f)
            select(end)
            resize(request)
            assertEquals(RangeEditValues(lower, upper), values())
        }
        checkResize(false, 25.0, 55f, 80f)
        checkResize(true, 25.0, 20f, 45f)
        checkResize(false, 500.0, 0f, 80f)
        checkResize(true, 500.0, 20f, 100f)
    }

    private fun startMarkerCase() {
        openRange(100.0)
        marker.layout(0, 0, 1000, 80)
        setValues(30f, 80f)
        select(false)
    }

    private var eventTime = 0L
    private var gestureDownTime = 0L

    private fun send(action: Int, seconds: Float, target: View = marker) {
        eventTime += 16
        if (action == MotionEvent.ACTION_DOWN) gestureDownTime = eventTime
        val event = MotionEvent.obtain(gestureDownTime, eventTime, action, seconds * 10f, 40f, 0)
        try { target.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test
    fun selectionDurationWheel_pinsOwnerAndCanInvalidateDelayedCommit() {
        startMarkerCase()
        val first = requireNotNull(requireNotNull(wheel()).begin())
        assertEquals(null, requireNotNull(wheel()).begin())
        select(true)
        first.finish(25.0)
        assertEquals(RangeEditValues(55f, 80f), values())
        val cancelled = requireNotNull(requireNotNull(wheel()).begin())
        cancelled.finish(null)
        select(true)
        val next = requireNotNull(requireNotNull(wheel()).begin())
        cancelled.finish(1.0)
        assertEquals(RangeEditValues(55f, 80f), values())
        next.finish(10.0)
        assertEquals(RangeEditValues(55f, 65f), values())
    }

    @Test
    fun markerInputBeforeRedraw_preservesPendingWheelCommit() {
        startMarkerCase()
        val edit = requireNotNull(requireNotNull(wheel()).begin())
        content().onGestureStart = { error("retired marker started audio") }
        send(MotionEvent.ACTION_DOWN, 80f)
        send(MotionEvent.ACTION_UP, 90f)
        assertFalse(selectedEnd)
        assertEquals(RangeEditValues(30f, 80f), values())
        edit.finish(25.0)
        assertEquals(RangeEditValues(55f, 80f), values())
    }

    @Test
    fun wheelTakeoverDuringMarkerDrag_revokesResumeAndCannotReviveOldGesture() {
        startMarkerCase()
        assertTrue(moveTo(35f))
        send(MotionEvent.ACTION_DOWN, 35f)
        val edit = requireNotNull(requireNotNull(wheel()).begin())
        send(MotionEvent.ACTION_MOVE, 40f)
        assertEquals(RangeEditValues(35f, 80f), values())
        edit.finish(null)
        send(MotionEvent.ACTION_UP, 40f)
        send(MotionEvent.ACTION_CANCEL, 40f)
        assertEquals(RangeEditValues(35f, 80f), values())
        send(MotionEvent.ACTION_DOWN, 35f)
        send(MotionEvent.ACTION_UP, 40f)
        assertEquals(RangeEditValues(40f, 80f), values())
    }

    @Test
    fun markerTerminalRechecksWheelOwnerAndExplicitAdmission() {
        startMarkerCase()
        for (takeover in listOf(true, false)) {
            select(true)
            send(MotionEvent.ACTION_DOWN, 80f)
            val admission = content().admitsInput
            val edit = if (takeover) requireNotNull(requireNotNull(wheel()).begin()) else null
            if (!takeover) content().admitsInput = { false }
            try {
                repeat(2) { send(MotionEvent.ACTION_UP, 70f) }
                assertEquals(RangeEditValues(30f, 80f), values())
                edit?.finish(25.0)
                if (takeover) assertEquals(RangeEditValues(30f, 55f), values())
            } finally {
                content().admitsInput = admission
                setValues(30f, 80f)
            }
        }
    }

    private fun markerTerminals(cancel: Boolean): List<String> {
        val view = View(activity)
        val events = mutableListOf<String>()
        val input = NativeHomeRangeInput(view, 100.0,
            startLabelId = R.string.range_start_accessibility, endLabelId = R.string.range_end_accessibility, admitted = { true },
            begin = { events += "select" }, preview = { _, _ -> }, endGesture = { events += "end" },
            paintRange = { _, _ -> events += "edit" }, commit = { _, _ -> events += "release" })
        try {
            view.layout(0, 0, 1000, 80)
            send(MotionEvent.ACTION_DOWN, 0f, view)
            if (cancel) send(MotionEvent.ACTION_CANCEL, 0f, view)
            repeat(2) { send(MotionEvent.ACTION_UP, 10f, view) }
            input.cancel()
            return events
        } finally { input.close() }
    }

    @Test
    fun cancelledMarkerGesture_neverRunsNormalFinallyAction() {
        assertEquals(listOf("select", "end"), markerTerminals(cancel = true))
    }

    @Test
    fun uninterruptedMarkerGesture_keepsActionsAndOneNormalTerminal() {
        assertEquals(listOf("select", "edit", "end", "release"), markerTerminals(cancel = false))
    }

    @Test
    fun completedWheelInteractionBetweenMarkerCallbacks_retiresOldOriginAndAllowsFreshGestures() {
        startMarkerCase()
        for (change in listOf(false, true)) for (releaseNext in listOf(false, true)) {
            setValues(30f, 80f)
            select(false)
            assertTrue(moveTo(35f))
            send(MotionEvent.ACTION_DOWN, 35f)
            val edit = requireNotNull(requireNotNull(wheel()).begin())
            edit.finish(if (change) 25.0 else null)
            val wheelStart = if (change) 55f else 35f
            if (!releaseNext) send(MotionEvent.ACTION_MOVE, 40f)
            send(MotionEvent.ACTION_UP, 40f)
            if (releaseNext) send(MotionEvent.ACTION_MOVE, 40f)
            assertEquals(RangeEditValues(wheelStart, 80f), values())
            repeat(2) { i ->
                send(MotionEvent.ACTION_DOWN, wheelStart + i)
                send(MotionEvent.ACTION_UP, wheelStart + i + 1)
            }
            assertEquals(RangeEditValues(wheelStart + 2f, 80f), values())
        }
    }

    @Test
    fun selectionDurationWheelLimit_respectsFixedOppositeBoundary() {
        openRange(900.0)
        setValues(120f, 600f)
        select(false)
        assertEquals(600.0, requireNotNull(wheel()).maximum, 0.0)
        select(true)
        assertEquals(780.0, requireNotNull(wheel()).maximum, 0.0)
    }

    @Test
    fun selectionDurationWheelLimit_usesStricterReachabilityOrExportLimit() {
        for (cap in listOf(10_000.0, 500.5)) {
            val bounds = DurationBounds(3600.0, 0f, 600f, false, cap)
            assertEquals(minOf(600.0, cap), bounds.maximum, 0.0)
        }
    }

    @Test
    fun wheelReachabilityLimit_matchesDurationClampSoImpossibleElevenMinutesCannotBeShown() {
        openRange(600.0)
        select(false)
        assertEquals(600.0, DurationBounds(600.0, 0f, 600f, false, 10_000.0).maximum, 0.0)
        assertEquals(600.0, requireNotNull(wheel()).maximum, 0.0)
        resize(660.0)
        assertEquals(600.0, endpoint(true) - endpoint(false), 0.0)
    }

    @Test
    fun boundaryCursorPreview_playsForwardFromStart_andLeadInToEnd() {
        openRange(40.0)
        val draft = org.robolectric.util.ReflectionHelpers.getField<Any>(screen, "draft")
        val preview = org.robolectric.util.ReflectionHelpers.getField<NativeHomeRangePreview>(draft, "preview")
        fun window(start: Double, endBoundary: Boolean): Pair<Float, Float> {
            preview.toggle(start, 30.0, endBoundary)
            try {
                val clock = org.robolectric.util.ReflectionHelpers.getField<NativeHomeRangePreviewClock>(preview, "clock")
                val window = clock.finished(0L, 0L)
                return window.startMillis / 1000f to window.endMillis / 1000f
            } finally {
                preview.pause()
            }
        }
        assertEquals(10f to 30f, window(10.0, false))
        assertEquals(27f to 30f, window(10.0, true))
        assertEquals(28.5f to 30f, window(28.5, true))
    }

    @Test
    fun fineTuneHasNearZeroDeadZoneAndAggressiveHorizontalEdges() {
        assertEquals(0f, timelineRateAt(0f, 0f), 0f)
        assertTrue(timelineRateAt(0.006f, 0f) > 0f)
        assertTrue(timelineRateAt(-0.006f, 0f) < 0f)
        val near = timelineRateAt(0.05f, 0f)
        val middle = timelineRateAt(0.5f, 0f)
        val edge = timelineRateAt(1f, 0f)
        assertTrue(middle > near * 2f)
        assertTrue(edge > middle * 8f)
    }

    @Test
    fun fineTuneVerticalAxisControlsPrecisionAndSpeed() {
        val center = timelineRateAt(0.45f, 0f)
        val fastUp = timelineRateAt(0.45f, -0.65f)
        val preciseDown = timelineRateAt(0.45f, 0.65f)
        assertTrue(fastUp > center * 2f)
        assertTrue(preciseDown < center * 0.35f)
        assertTrue(timelineRateAt(-0.45f, -0.65f) < -center * 2f)
    }

    @Test
    fun fineTuneMovementIsTimelineRelative() {
        fun distance(duration: Float): Float {
            ReverbAndroidRuntime.ensureLoaded()
            return NativeFineSeekRateFixture(duration).use { puck ->
                // A .372 visual pull requests a .6 timeline pull.
                val pull = .6f * .62f
                puck.press(pull, anchorY = 108f)
                puck.frame(1_000_000_000L)
                for (frame in 1..5) puck.frame(1_000_000_000L + frame * 50_000_000L)
                val expected = releasedFineSeekDisplayDelta(pull, 0f, duration, .25f)
                assertEquals(expected, puck.displaySeconds.toFloat(), .0001f)
                puck.displaySeconds.toFloat()
            }
        }
        val shortDelta = distance(30f)
        val longDelta = distance(300f)
        assertTrue(shortDelta > 0f)
        assertEquals(shortDelta * 10f, longDelta, 0.0001f)
        assertEquals(shortDelta / 30f, longDelta / 300f, 0.000001f)
    }


    @Test
    fun fineTuneShuttleRateUsesActualSourceTimeVelocity() {
        val short = shuttleRate(0.50f, 0f, 20f)
        val long = shuttleRate(0.50f, 0f, 200f)
        assertTrue(short > 0f)
        assertEquals(short * 10f, long, 0.0001f)
        assertEquals(-short, shuttleRate(-0.50f, 0f, 20f), 0.0001f)
        assertTrue(shuttleRate(0.50f, -0.65f, 20f) > short)
        assertTrue(shuttleRate(0.50f, 0.65f, 20f) < short)

        val shortClipEdge = shuttleRate(1f, 0f, 20f)
        val longClipEdge = shuttleRate(1f, 0f, 200f)
        assertTrue(shortClipEdge in 1f..1.3f)
        assertTrue(shuttleAudibleSpeed(shortClipEdge) in 1f..1.03f)
        assertTrue(longClipEdge > 3f)
        assertTrue(shuttleAudibleSpeed(longClipEdge) < longClipEdge)
    }

    @Test
    fun fineAdjustAudioTargetTracksSelectedBoundaryAndHonorsBounds() {
        openRange(40.0)
        setValues(10f, 30f)
        val limits = DoubleArray(2)
        fun project(end: Boolean, pending: Float): Float {
            select(end)
            HomeRangeMath.limits(40.0, selectedEnd, limits)
            return NativeFineSeekPosition().project(endpoint(selectedEnd), pending, limits[0], limits[1]).toFloat()
        }
        assertEquals(10.25f, project(false, 0.25f), 0.0001f)
        assertEquals(39.95f, project(false, 100f), 0.0001f)
        assertEquals(0.05f, project(true, -100f), 0.0001f)
    }

    @Test
    fun fineTunePuckKeepsLargeHitTargetAndSeparatesTapFromDrag() {
        fun frame(x: Float, moveX: Float = x, moveY: Float = 100f): FloatArray {
            ReverbAndroidRuntime.ensureLoaded()
            val handle = NativeFineSeekRust.create()
            val result = FloatArray(64)
            fun step(op: Int, px: Float, py: Float) = NativeFineSeekRust.step(handle, op, 200, 200, -1,
                1f, 8f, 60f, false, true, 1L, px, py, 0L, result)
            try {
                step(0, 100f, 100f)
                step(1, x, 100f)
                if (moveX != x || moveY != 100f) step(2, moveX, moveY)
                return result
            } finally {
                NativeFineSeekRust.close(handle)
            }
        }
        val center = frame(100f)
        assertEquals(24f, center[6], 0f)
        assertEquals(32f, (center[2] - center[0]) / 2f, 0f)
        fun inside(x: Float) = frame(x)[11] == 0f
        assertTrue(inside(100f))
        assertTrue(inside(124f))
        assertFalse(inside(133f))
        assertFalse(frame(100f, 103f, 104f)[11] != 0f)
        assertTrue(frame(100f, 107f, 107f)[11] != 0f)
    }

    @Test
    fun fineTunePuckTracksTouchXWithoutVisualGain() {
        ReverbAndroidRuntime.ensureLoaded()
        val density = 20f / 34f // 10dp inset + 24dp radius leaves 80px of travel.
        val handle = NativeFineSeekRust.create()
        val frame = FloatArray(64)
        fun step(op: Int, x: Float) = NativeFineSeekRust.step(handle, op, 200, 100, -1,
            density, 8f, 60f, false, true, 1L, x, 50f, 0L, frame)
        try {
            step(0, 100f)
            step(1, 100f)
            for ((x, expectedCenter) in listOf(142f to 142f, 199f to 180f)) {
                step(2, x)
                val sample = FloatArray(4)
                val pull = ((x - 100f) / 80f).coerceIn(-1f, 1f)
                NativeFineSeekProbe.sampleHorizontal(200, 100, -1, density, pull, 0L, sample)
                assertEquals(80f, sample[0], .0001f)
                assertEquals(80f, sample[1], .0001f)
                assertEquals(expectedCenter - 19f, sample[2], 0f) // 38px measured hit child
                assertEquals(sample[2], frame[0], 0f)
                assertEquals(expectedCenter, frame[4], .0001f)
                assertEquals(1f, sample[3], .0001f)
            }
            assertTrue(frame[4] < 199f)
        } finally {
            NativeFineSeekRust.close(handle)
        }
    }

    @Test
    fun fineTuneSeekGainIsSeparateFromPuckGeometry() {
        // The transport saturates while the drawn puck continues tracking the pointer.
        assertTrue(shuttleRate(.31f, 0f, 20f) < shuttleRate(.80f, 0f, 20f))
        assertEquals(shuttleRate(1f, 0f, 20f), shuttleRate(.80f, 0f, 20f), 0f)
        val vertical = verticalDrag(
            startRawVertical = 0f,
            dragDeltaY = 30f,
            verticalTravel = 40f * 2.35f,
        )
        assertTrue(vertical < 0.35f)
    }

    @Test
    fun fineTuneVerticalForceFieldGetsStifferNearHorizontalEdges() {
        val rawY = 0.9f
        val centerY = puckOffsetY(rawY, 0f)
        val edgeY = puckOffsetY(rawY, 0.95f)
        assertTrue(centerY > 0f)
        assertTrue(edgeY > 0f)
        assertTrue(edgeY < centerY)
        assertTrue(puckOffsetY(-rawY, 0.95f) < 0f)
    }

    @Test
    fun fineTuneVerticalDragRemainsRelativeAndLowSensitivity() {
        assertEquals(
            -0.22f,
            verticalDrag(-0.22f, 0f, 40f),
            0f,
        )
        assertEquals(
            -0.02f,
            verticalDrag(-0.22f, 8f, 40f),
            0.0001f,
        )
    }

    private fun timelineRateAt(timelinePull: Float, rawY: Float) =
        shuttleRate(timelinePull * .62f, rawY, 1f)

    private fun shuttleRate(pull: Float, rawY: Float, duration: Float): Float {
        ReverbAndroidRuntime.ensureLoaded()
        return NativeFineSeekRateFixture(duration).use { puck ->
            // Begin outside the puck even at zero X, with room to move in either direction.
            puck.press(pull, anchorY = if (rawY > 0f) 12f else 108f)
            assertEquals(releasedFineSeekDisplayDelta(pull, 0f, duration, 1f), puck.beginRates.single(), .00001f)
            if (rawY != 0f) puck.move(pull, rawY)
            puck.frame(1_000_000_000L)
            puck.frame(1_020_000_000L)
            val rate = puck.shuttleRates.single()
            val vertical = releasedFineSeekConstrainedY(pull, rawY)
            assertEquals(releasedFineSeekDisplayDelta(pull, vertical, duration, 1f), rate, .00001f)
            rate
        }
    }

    private fun puckOffsetY(rawY: Float, horizontal: Float): Float {
        ReverbAndroidRuntime.ensureLoaded()
        val geometry = FloatArray(7)
        val sample = FloatArray(4)
        NativeFineSeekProbe.geometry(200, 200, 88, 1f, 0f, 0f, geometry)
        NativeFineSeekProbe.sampleHorizontal(200, 200, 88, 1f, 0f, 0L, sample)
        val handle = NativeFineSeekRust.create()
        try {
            val frame = FloatArray(64)
            fun step(op: Int, x: Float, y: Float) = NativeFineSeekRust.step(handle, op, 200, 200, 88,
                1f, 8f, 20f, false, true, 1L, x, y, 0L, frame)
            step(0, 100f, 100f)
            step(1, 100f, 100f)
            step(2, 100f + horizontal * sample[0], 100f + rawY * geometry[1] * 2.35f)
            assertEquals(1f, frame[11], 0f)
            return frame[5] - 100f
        } finally {
            NativeFineSeekRust.close(handle)
        }
    }

    private fun verticalDrag(startRawVertical: Float, dragDeltaY: Float, verticalTravel: Float): Float {
        ReverbAndroidRuntime.ensureLoaded()
        // At a logical height of 148px, choose density so the inset and puck radius
        // leave the requested vertical travel after the controller's 2.35 multiplier.
        val density = (74f - verticalTravel / 2.35f) / 34f
        val geometry = FloatArray(7)
        NativeFineSeekProbe.geometry(200, 148, 148, density, startRawVertical, dragDeltaY, geometry)
        assertEquals(verticalTravel, geometry[1] * 2.35f, 0.0001f)
        return geometry[3]
    }
}
