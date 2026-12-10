package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.PlayerTime.parseNativeLibraryTimeInput

import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

class InlineTrimBoundaryActionTest : InlineLibraryPlaybackFixture() {
    private fun prepare(duration: Int): NativeLibraryRange {
        val editor = detail ?: open(a).also { expectStart(a) }
        if (editor.trimming) action("cancel")
        action("trim")
        InlineRecordingPreviewShadow.preparations.last().ready(duration)
        frame()
        return editor
    }

    private fun apply(field: String, value: String) {
        action(field, value)
        action("apply")
    }

    @Test fun eachEndpointCanBeEditedWithoutMovingTheOtherEndpoint() {
        val editor = prepare(20_000)
        apply("start", "2000")
        apply("end", "10000")
        action("play")
        assertTrue(editor.previewPlaying)
        apply("start", "0:03.125")
        assertFalse(editor.previewPlaying)
        assertEquals(3125 to 10000, editor.start to editor.end)
        action("play")
        assertTrue(editor.previewPlaying)
        apply("end", "0:08.25")
        assertFalse(editor.previewPlaying)
        assertEquals(3125 to 8250, editor.start to editor.end)
    }

    @Test fun crossingAndSourceLimitsMatchTheExistingPointerBoundaryPolicy() {
        val cases = listOf(
            Triple("start", "-999999999999", 0 to 10000),
            Triple("start", "15000", 15000 to 15050),
            Triple("start", "999999999999", 19950 to 20000),
            Triple("end", "-999999999999", 0 to 50),
            Triple("end", "1000", 950 to 1000),
            Triple("end", "999999999999", 2000 to 20000),
        )
        for ((field, request, expected) in cases) {
            val editor = prepare(20_000)
            apply("start", "2000")
            apply("end", "10000")
            apply(field, request)
            assertEquals("$field $request", expected, editor.start to editor.end)
            assertTrue(editor.end - editor.start >= 50)
        }
    }

    @Test fun subMinimumSourceAndMaximumIntDurationStayBounded() {
        for (duration in listOf(1, 25, 50, Int.MAX_VALUE)) {
            val editor = prepare(duration)
            val gap = minOf(50, duration)
            for (field in listOf("start", "end")) for (request in listOf("-999999999999", "999999999999")) {
                apply(field, request)
                assertTrue(editor.start >= 0 && editor.end <= duration)
                assertTrue(editor.end - editor.start >= gap)
                assertEquals(if (field == "start") {
                    if (request.startsWith("-")) 0 else duration - gap
                } else {
                    if (request.startsWith("-")) gap else duration
                }, if (field == "start") editor.start else editor.end)
            }
        }
    }

    @Test fun nonCurrentOrUnavailableOwnersCannotPauseOrMutateTheRange() {
        val editor = open(a)
        expectStart(a)
        action("trim")
        val startId = actionId("start")
        val applyId = actionId("apply")
        fun denied(request: String = "300") {
            val before = Triple(editor.start, editor.end, editor.previewPlaying)
            library.action(startId, request)
            library.action(applyId, "")
            assertEquals(before, Triple(editor.start, editor.end, editor.previewPlaying))
        }
        denied() // Waiting for provider preparation.
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        frame()
        action("play")
        assertTrue(editor.previewPlaying)
        val expectedInterval = editor.start to editor.end
        editor.view.visibility = View.INVISIBLE
        denied("625")
        editor.view.visibility = View.VISIBLE
        assertTrue("Waveform rejected DOWN", touch(editor, MotionEvent.ACTION_DOWN, 0f))
        assertTrue("DOWN did not acquire the trim gesture", editor.gestureActive)
        assertFalse(editor.previewPlaying)
        denied()
        assertTrue("Denied edit retired the trim gesture", editor.gestureActive)
        assertTrue("Waveform rejected CANCEL", touch(editor, MotionEvent.ACTION_CANCEL, 0f))
        assertFalse("CANCEL left the trim gesture active", editor.gestureActive)
        assertFalse(editor.previewPlaying)
        controller.pause()
        denied()
        controller.resume()
        frame()
        action("save")
        denied()
        val write = requireNotNull(InlineTrimWriterShadow.held)
        assertEquals("Rejected edits reached the trim writer", expectedInterval, write.from to write.until)
        write.succeed()
        idle()
        denied() // Current row, outside trim mode.
        action("collapse")
        assertNull(editor.view.parent)
        denied() // Hidden and released.
        val replacement = open(b)
        denied()
        assertEquals(0 to 2000, replacement.start to replacement.end)
    }

    @Test fun trimApplyDoesNotConsumeASeekOnlyDraft() {
        val editor = prepare(20_000)
        // A saved "times" bundle can carry a playback key, not a trim endpoint.
        val times = ReflectionHelpers.getField<MutableMap<String, String>>(library, "timeDrafts")
        assertTrue(times.isEmpty())
        times["seek"] = "0:03.500"
        val before = Triple(editor.start, editor.end, editor.previewPlaying)
        action("apply")
        assertEquals(before, Triple(editor.start, editor.end, editor.previewPlaying))
        assertEquals("0:03.500", library.saveState().getBundle("times")?.getString("seek"))
        apply("start", "1500")
        assertEquals(1500, editor.start)
    }

    @Test fun invalidRequestsHaveNoPlaybackOrRangeSideEffects() {
        val editor = prepare(10_000)
        action("play")
        val before = Triple(editor.start, editor.end, editor.cursor)
        for ((field, value) in listOf("start" to "NaN", "end" to "Infinity")) {
            action(field, value)
            action("apply")
            assertEquals(before, Triple(editor.start, editor.end, editor.cursor))
            assertTrue(editor.previewPlaying)
        }
        assertFalse(library.page().items.any { it.id.endsWith(".seek") })
        library.action(actionId("start").substringBeforeLast('.') + ".seek", "1000")
        assertEquals(before, Triple(editor.start, editor.end, editor.cursor))
        assertTrue(editor.previewPlaying)
        prepare(0)
        library.action(actionId("start"), "1000")
        library.action(actionId("apply"), "")
        assertEquals(0 to 0, editor.start to editor.end)
        assertFalse(editor.previewPlaying)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun advertisedFloatEndpointsRoundTripToExactSourceBounds() {
        open(a)
        expectStart(a)
        System.loadLibrary("reverb_ui")
        val window = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
        val root = ReflectionHelpers.getField<FrameLayout>(activity, "root")
        window.setStarted(true)
        window.present("library", library.page())
        fun field(key: String): EditText {
            frame()
            window.present("library", library.page())
            root.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 360, 1400)
            return requireNotNull(root.findViewWithTag<EditText>(actionId(key)))
        }
        fun setProgress(view: EditText, value: Float): Boolean {
            val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) }
            return view.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, args)
        }
        for (duration in listOf(25, 100_000_003, 2_000_000_050, Int.MAX_VALUE)) {
            val editor = prepare(duration)
            val gap = minOf(50, duration)
            for ((key, limits) in listOf("start" to 0..(duration - gap), "end" to gap..duration)) {
                for (exact in listOf(limits.first, limits.last)) {
                    val view = field(key)
                    val node = view.createAccessibilityNodeInfo()
                    assertTrue(node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS))
                    val advertised = requireNotNull(node.rangeInfo)
                    assertEquals(limits.first / 1000f, advertised.min, 0f)
                    assertEquals(limits.last / 1000f, advertised.max, 0f)
                    assertTrue(setProgress(view, if (exact == limits.first) advertised.min else advertised.max))
                    assertEquals(exact, if (key == "start") editor.start else editor.end)
                    val clock = library.page().items.single { it.id.endsWith(".$key") }.value
                    assertEquals(exact, parseNativeLibraryTimeInput(clock))
                }
            }
        }
        val editor = prepare(10_000)
        assertTrue(setProgress(field("start"), 1.25f))
        assertEquals(1250, editor.start)
        assertFalse(setProgress(field("start"), Float.NaN))
        assertFalse(setProgress(field("end"), Float.POSITIVE_INFINITY))
        assertEquals(1250 to 10000, editor.start to editor.end)
    }

    @Test fun rapidActionsPauseAndQueueOnlyTheirLatestExplicitEndpoint() {
        val editor = prepare(10_000)
        action("play")
        val oldPreview = InlineRecordingPreviewShadow.previews.single()
        for (value in listOf(1000, 2000, 3000)) apply("start", value.toString())
        oldPreview.finished()
        idle()
        assertFalse(editor.previewPlaying)
        assertEquals(3000 to 10000, editor.start to editor.end)
        assertEquals(3000, editor.cursor)
        noStart()
        action("play")
        val next = InlineRecordingPreviewShadow.previews.last()
        assertEquals(2, InlineRecordingPreviewShadow.previews.size)
        assertEquals(3000 to 10000, next.from to next.until)
    }
}
