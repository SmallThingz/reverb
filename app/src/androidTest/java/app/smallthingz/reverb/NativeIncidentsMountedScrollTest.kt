package app.smallthingz.reverb

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeIncidentsMountedScrollTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private class Store(private val strings: android.content.res.Resources? = null,
                        private val dayLocale: Locale? = null) : IncidentHistoryAccess {
        override val revisions = MutableStateFlow(0L)
        val day = List(32) { RecordingIncident(10_000L + it * 1_000L) }
        val hidden = RecordingIncident(90_000_000L)
        var records = day + hidden
        val deletions = mutableListOf<List<RecordingIncident>>()

        override suspend fun readHistory(zone: ZoneId) = prepareIncidentHistory(records, locale = dayLocale ?: Locale.getDefault(), zone = zone, resources = strings)
        override fun toggleAcknowledgedInBackground(incident: RecordingIncident) = error("Unexpected acknowledgement")
        override fun deleteInBackground(incidents: List<RecordingIncident>) { deletions.add(incidents.toList()) }
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            var ready = false
            runOnDeviceMain { ready = condition() }
            if (ready) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail(description)
    }

    private fun texts(root: View): Sequence<TextView> = sequence {
        if (root is TextView) yield(root)
        if (root is ViewGroup) for (index in 0 until root.childCount) yieldAll(texts(root.getChildAt(index)))
    }

    @Test fun physicalRightThumbPreservesDaySelectionAcrossHistoryMutation() {
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) exercise(direction)
    }

    @Test fun wrappedDetailLastLineAndFollowingActionRemainReachableAtRegularAndLargeFonts() {
        val description = "Audio input interrupted before recovery. ".repeat(8) + "Final diagnostic line."
        val incident = RecordingIncident(10_000, description = description)
        val key = recordingIncidentPresentationKey(incident)
        val store = Store().apply { records = listOf(incident) }
        withScreen(View.LAYOUT_DIRECTION_LTR, store) {
            await("Loaded the incident") { page.items.any { it.id == "row.$key" } }
            runOnDeviceMain {
                screen.action("row.$key", "context.open")
                assertTrue(screen.page().anchoredMenu?.actions?.any { it.id == "context.details" } == true)
                screen.action("context.details", "")
            }
            await("Published complete description") {
                page.items.any { it.kind == "text" && it.id.startsWith("detail.") && it.label == description }
            }
            val original = Configuration(activity.resources.configuration)
            try {
                var regularHeight = 0
                var retained: TextView? = null
                for ((scale, widthDp, locale) in listOf(Triple(1f, 240, Locale.ENGLISH), Triple(1.8f, 188, Locale.FRENCH))) {
                    runOnDeviceMain {
                        val config = Configuration(original).apply { fontScale = scale; setLocale(locale) }
                        @Suppress("DEPRECATION")
                        activity.resources.updateConfiguration(config, null)
                        surface.layoutParams = surface.layoutParams.apply {
                            width = (widthDp * activity.resources.displayMetrics.density).toInt()
                        }
                        surface.dispatchConfigurationChanged(config)
                        render.run()
                    }
                    await("Relayout at ${widthDp}dp and scale $scale") {
                        surface.width == surface.layoutParams.width && !surface.isLayoutRequested &&
                            control("copy.$key").isLaidOut && !control("copy.$key").isLayoutRequested
                    }
                    runOnDeviceMain {
                        val viewport = requireNotNull(window.incidentsViewport)
                        viewport.scrollTo(0, 0)
                        assertTrue(viewport.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                    }
                    await("Accessibility scroll moved the incident viewport") { requireNotNull(window.incidentsViewport).scrollY > 0 }
                    runOnDeviceMain {
                        val copy = control("copy.$key")
                        val controls = copy.parent as ViewGroup
                        val detail = controls.getChildAt(controls.indexOfChild(copy) - 1) as TextView
                        assertEquals(description, detail.text.toString())
                        assertEquals(scale, detail.resources.configuration.fontScale, 0f)
                        retained?.let { assertSame(it, detail) }
                        retained = detail
                        val layout = requireNotNull(detail.layout)
                        val last = layout.lineCount - 1
                        assertTrue("Description must soft-wrap", last >= 2)
                        assertEquals(description.length, layout.getLineEnd(last))
                        assertEquals(0, layout.getEllipsisCount(last))
                        val origin = detail.baseline - layout.getLineBaseline(0)
                        val line = Rect(0, origin + layout.getLineTop(last), detail.width, origin + layout.getLineBottom(last))
                        assertTrue("Last line fits inside the mounted detail", line.bottom <= detail.height)
                        assertTrue("Copy follows the final glyphs", detail.top + line.bottom <= copy.top)
                        if (regularHeight == 0) regularHeight = detail.height else assertTrue(detail.height > regularHeight)
                        detail.requestRectangleOnScreen(Rect(line), true)
                        val visible = Rect()
                        assertTrue(detail.getLocalVisibleRect(visible))
                        assertTrue("Scroll exposes the entire final line", visible.top <= line.top && visible.bottom >= line.bottom)
                        assertEquals(description, detail.createAccessibilityNodeInfo().text.toString())
                        copy.requestRectangleOnScreen(Rect(0, 0, copy.width, copy.height), true)
                        assertTrue(copy.getLocalVisibleRect(visible))
                        assertTrue(copy.createAccessibilityNodeInfo().actionList.contains(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK))
                        assertNotNull(window.motionPreview("incidents", page))
                    }
                }
            } finally {
                runOnDeviceMain {
                    @Suppress("DEPRECATION")
                    activity.resources.updateConfiguration(original, null)
                    surface.dispatchConfigurationChanged(original)
                }
            }
        }
    }

    private inner class Mounted(val activity: ComponentActivity, val surface: FrameLayout, val window: NativeReverbWindow,
                                val screen: NativeIncidentsScreen, val currentPage: () -> NativePage,
                                val actions: MutableList<String>, val render: Runnable) {
        val page get() = currentPage()
        fun rows() = page.items.map { it.id }.filter {
            it.startsWith("day.") || it.startsWith("group.") || it.startsWith("row.")
        }
        fun position() = window.viewportPosition("incidents", rows())
        fun control(id: String): TextView {
            val item = page.items.single { it.id == id }
            val caption = if (item.value.isEmpty()) item.label else "${item.label}\n${item.value}"
            return texts(surface).single { it.isClickable && it.text.toString() == caption }
        }
        fun tap(id: String) {
            await("Mounted enabled item $id") {
                page.items.any { it.id == id && it.enabled } && surface.isLaidOut && !surface.isLayoutRequested
            }
            runOnDeviceMain {
                val count = actions.size
                assertTrue(id, control(id).performClick())
                assertEquals(listOf(id), actions.drop(count))
            }
        }
    }

    private fun exercise(direction: Int) {
        val store = Store()
        val selected = store.day.last()
        val selectedId = "row." + recordingIncidentPresentationKey(selected)
        val inserted = RecordingIncident(selected.occurredAtMillis + 1_000L)
        val insertedId = "row." + recordingIncidentPresentationKey(inserted)
        withScreen(direction, store) {
            tap("filter.day")
            tap("filter.day.0")
            tap("selection.start")
            await("Mounted selection controls") { page.items.any { it.id == "selection.all" } }
            tap(selectedId)
            await("Selected occurrence and measured day") {
                page.items.any { it.id == selectedId && it.checked } && position() != null
            }

            lateinit var anchor: String
            var offset = -1
            runOnDeviceMain {
                assertEquals(listOf("day.0"), rows().filter { it.startsWith("day.") })
                assertTrue((control(selectedId) as CheckedTextView).isChecked)
                val viewport = requireNotNull(window.incidentsViewport)
                assertEquals(direction, viewport.layoutDirection)
                val extent = viewport.height - viewport.paddingTop - viewport.paddingBottom
                val maximum = viewport.getChildAt(0).height - extent
                assertTrue(maximum > 2 * extent)
                assertEquals(0, viewport.scrollY)
                val actionCount = actions.size
                val down = SystemClock.uptimeMillis()
                fun touch(action: Int, y: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, viewport.width - 1f, y, 0)
                    try { assertTrue(surface.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                val top = viewport.paddingTop + 1f
                touch(MotionEvent.ACTION_DOWN, top)
                touch(MotionEvent.ACTION_MOVE, viewport.height - viewport.paddingBottom - 1f)
                assertEquals(maximum, viewport.scrollY)
                touch(MotionEvent.ACTION_MOVE, top)
                assertEquals(0, viewport.scrollY)
                touch(MotionEvent.ACTION_MOVE, viewport.height / 2f)
                touch(MotionEvent.ACTION_UP, viewport.height / 2f)
                assertTrue(viewport.scrollY in 1 until maximum)
                assertEquals(actionCount, actions.size)
                val before = requireNotNull(position())
                anchor = rows()[before[0]]
                assertTrue(anchor.startsWith("row."))
                offset = before[1]
                store.records = store.records + inserted + RecordingIncident(store.hidden.occurredAtMillis + 1_000L)
                store.revisions.value++
            }
            await("Repositioned the same occurrence after inserting above it") {
                insertedId in rows() && position()?.let { rows()[it[0]] == anchor && it[1] == offset } == true
            }
            runOnDeviceMain {
                assertEquals(listOf("day.0"), rows().filter { it.startsWith("day.") })
                assertEquals(listOf(selectedId), page.items.filter { it.checked }.map { it.id })
                assertTrue((control(selectedId) as CheckedTextView).isChecked)
            }
            tap("selection.delete")
            runOnDeviceMain { assertEquals(listOf(listOf(selected)), store.deletions) }
        }
    }

    private fun withScreen(direction: Int, store: Store, checkScreen: Mounted.() -> Unit) {
        val hostActivity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var surface: FrameLayout
        lateinit var window: NativeReverbWindow
        lateinit var screen: NativeIncidentsScreen
        var page = NativePage("", emptyList())
        val actions = mutableListOf<String>()
        var active = true
        val render = Runnable {
            if (active) {
                page = screen.page()
                window.present("incidents", page)
            }
        }
        var mounted: NativeReverbWindow? = null
        var owner: NativeIncidentsScreen? = null
        try {
            runOnDeviceMain {
                val outer = FrameLayout(hostActivity)
                surface = FrameLayout(hostActivity).apply { layoutDirection = direction }
                val height = (280 * hostActivity.resources.displayMetrics.density).toInt()
                outer.addView(surface, FrameLayout.LayoutParams(-1, height))
                hostActivity.setContentView(outer)
                val host = object : NativeScreenHost {
                    override val activity = hostActivity
                    override fun viewportPosition(rows: List<String>) = window.viewportPosition("incidents", rows)
                    override fun restoreViewport(rows: List<String>, index: Int, offset: Int) =
                        window.restoreViewport("incidents", rows, index, offset) { active }
                    override fun invalidate() {
                        surface.removeCallbacks(render)
                        if (active) surface.postOnAnimation(render)
                    }
                    override fun navigate(route: String) = error("Unexpected navigation")
                    override fun previewTheme(mode: AppThemeMode?) {}
                    override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
                    override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permissions")
                }
                val history = NativeIncidentHistory(IncidentHistoryController(store, displayTimeZone = { ZoneOffset.UTC }),
                    hostActivity.lifecycleScope)
                window = NativeReverbWindow(hostActivity, surface, NativeBlobBinding(hostActivity)) { id, value ->
                    actions.add(id)
                    screen.action(id, value)
                    true
                }
                mounted = window
                screen = NativeIncidentsScreen(host, history)
                owner = screen
                window.setStarted(true)
                screen.start()
                render.run()
            }

            Mounted(hostActivity, surface, window, screen, { page }, actions, render).checkScreen()
        } finally {
            runOnDeviceMain {
                active = false
                owner?.close()
                mounted?.close()
                hostActivity.finish()
            }
            instrumentation.waitForIdleSync()
        }
    }

    @Test fun separatedDetailRowsShiftOnlyTheirFollowingControlsByTheirOwnMeasuredGrowth() =
        withScreen(View.LAYOUT_DIRECTION_LTR, Store().apply { records = emptyList() }) {
            // Exercise the mounted renderer, not screen policy (the screen opens one occurrence).
            runOnDeviceMain { screen.stop(); surface.removeCallbacks(render) }
            val base = listOf(
                NativeItem("copy.before", "Before"),
                NativeItem("detail.first", "First", kind = "text"),
                NativeItem("detail.close.first", "Between"),
                NativeItem("detail.second", "Second", kind = "text"),
                NativeItem("note.after", "After", kind = "text"),
            )
            fun sample(items: List<NativeItem>): List<Rect> {
                runOnDeviceMain { window.present("incidents", NativePage("Incidents", items)) }
                fun leaf(label: String) = texts(surface).singleOrNull { it.text.toString() == label }
                await("Laid out both measured detail rows and their neighbors") {
                    surface.isLaidOut && !surface.isLayoutRequested && items.all {
                        leaf(it.label)?.let { v -> v.isAttachedToWindow && v.isLaidOut && !v.isLayoutRequested } == true
                    }
                }
                lateinit var result: List<Rect>
                runOnDeviceMain {
                    val views = items.map { requireNotNull(leaf(it.label)) }
                    views.forEach { assertSame(views.first().parent, it.parent) }
                    for (i in listOf(1, 3)) {
                        val v = views[i]
                        val layout = requireNotNull(v.layout)
                        val last = layout.lineCount - 1
                        assertEquals(items[i].label.length, layout.getLineEnd(last))
                        assertEquals(0, layout.getEllipsisCount(last))
                        assertTrue(v.baseline - layout.getLineBaseline(0) + layout.getLineBottom(last) <= v.height)
                    }
                    result = views.map { Rect(it.left, it.top, it.right, it.bottom) }
                }
                return result
            }
            fun growth(before: List<Rect>, after: List<Rect>, index: Int): Int {
                val delta = after[index].height() - before[index].height()
                assertTrue("Changed paragraph must actually grow", delta > 0)
                for (i in before.indices) {
                    val expected = Rect(before[i])
                    if (i == index) expected.bottom += delta
                    if (i > index) expected.offset(0, delta)
                    assertEquals("Wrong prefix adjustment at item $i", expected, after[i])
                }
                return delta
            }
            val firstLong = base.mapIndexed { i, item ->
                if (i == 1) item.copy(label = "Alpha\nBeta\nGamma") else item
            }
            val bothLong = firstLong.mapIndexed { i, item ->
                if (i == 3) item.copy(label = "One\nTwo\nThree\nFour\nFive\nSix") else item
            }
            val initial = sample(base)
            val intermediate = sample(firstLong)
            val final = sample(bothLong)
            assertTrue(growth(intermediate, final, 3) > growth(initial, intermediate, 1))
        }

    @Test fun occurrenceMenuIsRevokedForBothRowsButNotTheGroupWhileSelecting() {
        val a = RecordingIncident(600_000L, description = "Local occurrence group")
        val b = a.copy(occurredAtMillis = 7_200_000L)
        val ids = listOf(a, b).map { "row." + recordingIncidentPresentationKey(it) }
        val store = Store().apply { records = listOf(a, b) }
        withScreen(View.LAYOUT_DIRECTION_LTR, store) {
            await("Published both occurrences in one group") { ids.all { it in rows() } }
            runOnDeviceMain {
                val group = page.items.single { it.id.startsWith("group.") }.id
                fun longAction(view: View, offered: Boolean) {
                    assertTrue(view.isAttachedToWindow && view.isEnabled)
                    assertEquals(offered, view.isLongClickable)
                    val node = view.createAccessibilityNodeInfo()
                    try {
                        assertEquals(offered, node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK })
                    } finally { node.recycle() }
                }
                fun checkOffers(occurrence: Boolean) {
                    ids.forEach { longAction(control(it), occurrence) }
                    val heading = page.items.single { it.id == group }
                    longAction(texts(surface).single { it.text.toString() == heading.label }, true)
                }
                checkOffers(true)
                screen.action("selection.start", "")
                render.run()
                assertTrue(page.items.any { it.id == "selection.exit" })
                checkOffers(false) // before any row is marked
                screen.action(ids.first(), "true")
                render.run()
                assertEquals(listOf(ids.first()), page.items.filter { it.id in ids && it.checked }.map { it.id })
                checkOffers(false)
                // Previously valid command delivered after the mode switch. Neither row may open a menu.
                for (id in ids) {
                    screen.action(id, "context.open")
                    render.run()
                    assertNull(page.anchoredMenu)
                }
                screen.action("selection.exit", "")
                render.run()
                checkOffers(true)
                assertNull(page.anchoredMenu)
                assertTrue(store.deletions.isEmpty())
            }
        }
    }

    @Test fun fallbackGroupFitsItsLocalizedLabelBeforeTheFirstOccurrence() {
        val strings = instrumentation.targetContext.resources
        val incident = RecordingIncident(10_000L, kind = RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION)
        val store = Store(strings).apply { records = listOf(incident) }
        val label = strings.getString(R.string.incident_input_heading)
        val rowId = "row." + recordingIncidentPresentationKey(incident)
        withScreen(View.LAYOUT_DIRECTION_LTR, store) {
            fun title() = texts(surface).single { it.text.toString() == label }
            await("Mounted resource-backed fallback heading") {
                page.items.any { it.id == rowId } && texts(surface).any { it.text.toString() == label && it.isLaidOut }
            }
            // Both widths are below the scene's 272dp pairing threshold. There is only one
            // group and no details. Its provisional 48dp height and all prefix y's are thus
            // width-independent, including their font-scaled rounding phases.
            fun fixtureWidth(dp: Int) = (dp * activity.resources.displayMetrics.density + .5f).toInt()
            runOnDeviceMain { surface.layoutParams = surface.layoutParams.apply { width = fixtureWidth(240) } }
            await("Unpaired reference width") {
                surface.width == fixtureWidth(240) && !surface.isLayoutRequested && title().isLaidOut &&
                    !title().isLayoutRequested && !control(rowId).isLayoutRequested &&
                    title().width in 1..surface.width
            }
            var wideGap = 0
            var wideTop = 0
            var wideWidth = 0
            var wideHeight = 0
            runOnDeviceMain {
                val index = page.items.indexOfFirst { it.id.startsWith("group.") }
                assertTrue(index >= 0)
                val item = page.items[index]
                assertTrue(item.id.endsWith(".kind:${incident.kind.storageCode}:0"))
                assertEquals(label, item.label)
                assertEquals(rowId, page.items[index + 1].id)
                wideWidth = title().width
                wideHeight = title().height
                val occurrence = control(rowId)
                assertSame(title().parent, occurrence.parent)
                wideGap = occurrence.top - title().bottom
                wideTop = title().top
                assertTrue(wideGap >= 0)
                surface.layoutParams = surface.layoutParams.apply {
                    width = (104 * activity.resources.displayMetrics.density + .5f).toInt()
                }
            }
            await("Narrow group and occurrence laid out") {
                surface.width == surface.layoutParams.width && !surface.isLayoutRequested &&
                    title().width in 1 until wideWidth && !title().isLayoutRequested && !control(rowId).isLayoutRequested
            }
            runOnDeviceMain {
                val heading = title()
                val following = control(rowId)
                assertSame(heading.parent, following.parent)
                val placed = heading.height
                val layout = requireNotNull(heading.layout)
                val last = layout.lineCount - 1
                assertTrue("Fallback label must really wrap", last >= 1)
                assertEquals(label.length, layout.getLineEnd(last))
                assertEquals(0, layout.getEllipsisCount(last))
                assertTrue(heading.baseline - layout.getLineBaseline(0) + layout.getLineBottom(last) <= placed)
                val density = heading.resources.displayMetrics.density
                assertEquals(wideTop, heading.top)
                assertEquals(wideGap, following.top - heading.bottom)
                val exact = View.MeasureSpec.makeMeasureSpec(heading.width, View.MeasureSpec.EXACTLY)
                try {
                    heading.measure(exact, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    val natural = heading.measuredHeight
                    val nominal = (48 * density + .5f).toInt()
                    val scale = heading.resources.configuration.fontScale.coerceAtLeast(1f)
                    // Even with a scaled provisional band, the legacy path yields the SAME
                    // height at both widths. Do not use nominal 48dp alone as the falsifier.
                    assertTrue("natural=$natural nominal=$nominal fontScale=$scale", natural > nominal)
                    assertEquals(last + 1, requireNotNull(heading.layout).lineCount)
                    assertTrue(natural > wideHeight)
                    assertEquals(natural, placed)
                } finally {
                    heading.measure(exact, View.MeasureSpec.makeMeasureSpec(placed, View.MeasureSpec.EXACTLY))
                }
                assertTrue(actions.isEmpty() && store.deletions.isEmpty())
            }
        }
    }

    @Test fun registeredMicrophoneGroupHeadingMetrics() = registeredHeadingMetrics(false)

    @Test fun registeredPassiveDayThenGroupMetrics() = registeredHeadingMetrics(true)

    private fun registeredHeadingMetrics(dayHeading: Boolean) {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString(if (dayHeading) "incidentDayPair" else "incidentHeadingPair") == "1")
        val strings = instrumentation.targetContext.resources
        val message = strings.getString(R.string.incident_input_heading)
        check(message == "Microphone input issue")
        val date = java.time.LocalDate.of(2024, 9, 25)
        val label = if (dayHeading) "Wednesday, 25 Sep 24" else message
        val incident = RecordingIncident(if (dayHeading) date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else 10_000L, kind = RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION)
        val rowId = "row." + recordingIncidentPresentationKey(incident)
        withScreen(View.LAYOUT_DIRECTION_LTR, Store(strings, Locale.US).apply { records = listOf(incident) }) {
            fun title() = texts(surface).single { it.text.toString() == label }
            fun nextLeaf() = if (dayHeading) texts(surface).single { it.text.toString() == message } else control(rowId)
            await("Resource-backed occurrence and group laid out") {
                page.items.any { it.id == rowId } && texts(surface).any { it.text.toString() == label && it.width > 0 }
            }
            lateinit var retained: TextView
            runOnDeviceMain {
                retained = title()
                val cfg = retained.resources.configuration
                check(cfg.densityDpi == 160 && cfg.fontScale == 1.35f && cfg.locales.toLanguageTags() == "en-US")
                check((cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_NO)
                check(java.util.TimeZone.getDefault().id in setOf("UTC", "Etc/UTC"))
                val i = page.items.indexOfFirst { it.id.endsWith(".kind:${incident.kind.storageCode}:0") }
                check(i >= 0 && page.items[i].label == message && page.items[i+1].id == rowId)
                if (dayHeading) check(i > 0 && page.items[i-1].id == "day.19991" &&
                    page.items[i-1].kind == "heading" && page.items[i-1].label == label)
                // Register the actual heading width, not an assumed screen width or text inset.
                surface.layoutParams = surface.layoutParams.apply {
                    width = surface.width - retained.width + 176
                    height = FrameLayout.LayoutParams.MATCH_PARENT
                }
            }
            await("Registered group outer width") {
                title().width == 176 && !title().isLayoutRequested && !nextLeaf().isLayoutRequested
            }
            runOnDeviceMain {
                val h = title()
                val next = nextLeaf()
                check(h.parent === next.parent)
                val union = Rect(h.left,h.top,h.right,h.bottom)
                union.union(next.left,next.top,next.right,next.bottom)
                (h.parent as View).requestRectangleOnScreen(union,true)
            }
            fun visible(v: View): Boolean {
                val r = Rect()
                return v.isShown && v.isAttachedToWindow && v.getLocalVisibleRect(r) && r == Rect(0,0,v.width,v.height)
            }
            await("Both heading and following occurrence fully mounted") { visible(title()) && visible(nextLeaf()) }
            runOnDeviceMain {
                val h = title()
                val next = nextLeaf()
                assertSame(retained, h)
                check(h.width == 176 && h.layoutDirection == View.LAYOUT_DIRECTION_LTR && h.parent === next.parent)
                val cfg = h.resources.configuration
                val l = requireNotNull(h.layout)
                val lines = org.json.JSONArray()
                val origin = h.baseline - l.getLineBaseline(0) - h.scrollY
                for (i in 0 until l.lineCount)
                    lines.put(org.json.JSONArray(listOf(l.getLineStart(i),l.getLineEnd(i),origin+l.getLineBaseline(i))))
                val padding = listOf(h.paddingLeft,h.paddingTop,h.paddingRight,h.paddingBottom)
                // A one-line/clipped candidate is still a measurement, not a registration failure.
                android.util.Log.i(if (dayHeading) "IncidentDayPair" else "IncidentHeadingPair",org.json.JSONObject()
                    .put("schema",if (dayHeading) "reverb.incidentDay.metrics.v1" else "reverb.incidentHeading.metrics.v1").put("layer","candidate")
                    .put("api",android.os.Build.VERSION.SDK_INT).put("build",android.os.Build.FINGERPRINT)
                    .put("densityDpi",cfg.densityDpi).put("fontScale",cfg.fontScale.toDouble())
                    .put("localeTags",cfg.locales.toLanguageTags()).put("uiMode",cfg.uiMode)
                    .put("direction",h.layoutDirection).put("zone","UTC").put("label",label)
                    .put("width",h.width).put("height",h.height)
                    .put("leafRect",org.json.JSONArray(listOf(0,0,h.width,h.height)))
                    .put("padding",org.json.JSONArray(padding)).put("lines",lines)
                    .put("nextTop",next.top-h.top).put("nextGap",next.top-h.bottom).toString())
                val last = l.lineCount - 1
                val complete = last >= 0 && l.getLineStart(0) == 0 && l.getLineEnd(last) == label.length &&
                    (0..last).none { l.getEllipsisCount(it) != 0 } && origin+l.getLineTop(0) >= 0 &&
                    origin+l.getLineBottom(last) <= h.height
                android.util.Log.i(if (dayHeading) "IncidentDayShape" else "IncidentHeadingShape","candidate lines=${l.lineCount} complete=$complete")
                val body = TextView(h.context)
                reverbTypography.bindRole(body,
                    app.smallthingz.nativecomponents.reverb.TextViewTypography.BODY_MEDIUM)
                assertEquals(body.textSize,h.textSize,0f)
                assertEquals(0f,h.letterSpacing,0f)
                assertEquals(600,h.typeface.weight)
                assertFalse(h.includeFontPadding)
                assertEquals(if (dayHeading) listOf(12,10,12,4) else listOf(12,8,12,5),padding)
                if (dayHeading) assertFalse(h.isClickable || h.isLongClickable)
                assertTrue(h.isAccessibilityHeading)
            }
        }
    }

    @Test fun passiveLocalizedDayFitsItsTextAndShiftsTheFollowingLiveGroup() {
        val date = java.time.LocalDate.of(2024, 9, 25)
        val locale = Locale.GERMANY
        val label = date.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMM yy", locale))
        val dayId = "day.${date.toEpochDay()}"
        val incident = RecordingIncident(date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            description = "Group")
        val rowId = "row." + recordingIncidentPresentationKey(incident)
        val store = Store(dayLocale = locale).apply { records = listOf(incident) }
        withScreen(View.LAYOUT_DIRECTION_LTR, store) {
            fun day() = texts(surface).single { it.text.toString() == label }
            fun group() = texts(surface).single { it.text.toString() == "Group" }
            fun dp(n: Int) = (n * activity.resources.displayMetrics.density + .5f).toInt()
            await("Mounted actual day, group and occurrence") {
                page.items.any { it.id == rowId } && texts(surface).any { it.text.toString() == label && it.isLaidOut }
            }
            runOnDeviceMain {
                val i = page.items.indexOfFirst { it.id == dayId }
                assertTrue(i >= 0)
                assertEquals("heading",page.items[i].kind)
                assertEquals(label,page.items[i].label)
                assertTrue(page.items[i+1].id.startsWith("group."))
                assertEquals(rowId,page.items[i+2].id)
                window.setDark(false)
            }
            var priorWidth = 0
            var priorHeight = 0
            var priorTop = 0
            var gap = 0
            // Both widths stay below the paired-control threshold: same provisional
            // prefix and rounded y phase. No assumption about a scaled one-dp gap.
            for (outer in listOf(240, 96)) {
                runOnDeviceMain { surface.layoutParams = surface.layoutParams.apply { width = dp(outer) } }
                await("Day and following group laid out at ${outer}dp") {
                    surface.width == dp(outer) && !surface.isLayoutRequested && !day().isLayoutRequested &&
                        !group().isLayoutRequested && day().width in 1..surface.width &&
                        (priorWidth == 0 || day().width < priorWidth)
                }
                runOnDeviceMain {
                    val d = day()
                    val g = group()
                    val occurrence = control(rowId)
                    assertSame(d.parent,g.parent)
                    assertSame(g.parent,occurrence.parent)
                    assertTrue(g.isLongClickable && occurrence.isLongClickable && occurrence.isClickable)
                    val node = d.createAccessibilityNodeInfo()
                    try {
                        assertTrue(node.isHeading)
                        assertFalse(node.isClickable || node.isLongClickable)
                        assertFalse(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK ||
                            it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK })
                    } finally { node.recycle() }
                    assertEquals(listOf(dp(12),dp(10),dp(12),dp(4)),
                        listOf(d.paddingStart,d.paddingTop,d.paddingEnd,d.paddingBottom))
                    assertEquals(600,d.typeface.weight)
                    assertEquals(org.smallthingz.ui.NativeSurfaceMaterial.color(d.context,false,
                        org.smallthingz.ui.NativeSurfaceMaterial.MUTED_INK),d.currentTextColor)
                    val l = requireNotNull(d.layout)
                    if (priorWidth != 0) {
                        val last = l.lineCount-1
                        assertTrue("Localized day must actually wrap", last > 0)
                        assertEquals(label.length,l.getLineEnd(last))
                        assertTrue((0..last).all { l.getEllipsisCount(it) == 0 })
                        assertTrue(d.baseline-l.getLineBaseline(0)+l.getLineBottom(last) <= d.height-d.paddingBottom)
                        assertTrue(d.height > priorHeight)
                        assertEquals(gap,g.top-d.bottom)
                        assertEquals(d.height-priorHeight,g.top-priorTop)
                    }
                    priorWidth = d.width
                    priorHeight = d.height
                    priorTop = g.top
                    gap = g.top-d.bottom
                    val exact = View.MeasureSpec.makeMeasureSpec(d.width,View.MeasureSpec.EXACTLY)
                    try {
                        d.measure(exact,View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
                        assertEquals("day has no group height floor",d.measuredHeight,d.height)
                    } finally { d.measure(exact,View.MeasureSpec.makeMeasureSpec(d.height,View.MeasureSpec.EXACTLY)) }
                }
            }
            assertTrue(actions.isEmpty() && store.deletions.isEmpty())
        }
    }
}
