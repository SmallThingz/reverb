package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindow

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLibraryWindowFocusTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    // Isolated paragraph strip only. No surface, disc, ripple, parent clipping or hardware capture.
    private fun summaryReceipt(narrow: Boolean, width: Int, height: Int, leaves: List<View>,
            boxes: List<android.graphics.Rect>, texts: List<String>, ellipsized: List<Boolean>, nightActivity: android.app.Activity? = null, inks: List<Int> = emptyList()) {
        val cfg = leaves.first().resources.configuration
        val night = nightActivity != null
        if (nightActivity != null) {
            val actual = nightActivity.resources.configuration
            for (configuration in listOf(actual,cfg)) {
                check(configuration.densityDpi == 464 && configuration.fontScale == 1.35f &&
                    configuration.locales.toLanguageTags() == "ar-EG" && configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL &&
                    (configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES)
            }
            val theme = android.util.TypedValue()
            check(leaves.first().context.theme.resolveAttribute(android.R.attr.isLightTheme,theme,true) && theme.data == 0)
            check(narrow && width == 484 && inks.size == 2 && inks[0] != inks[1])
        } else {
            check(cfg.densityDpi == 160 && cfg.fontScale == (if (narrow) 1.35f else 1f))
            check(cfg.locales.toLanguageTags() == "en-US" && width == if (narrow) 167 else 320)
        }
        val dir = if (narrow) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        check(leaves.size == 3 && leaves.all { it.layoutDirection == dir && it.visibility == View.VISIBLE })
        val strip = if (night) android.graphics.Rect(41,0,width - 209,height) else
            android.graphics.Rect(if (narrow) 14 else 72, 0, width - (if (narrow) 72 else 14), height)
        check(boxes.all { !it.isEmpty && strip.contains(it) } && height in 1..2048)
        fun rect(r: android.graphics.Rect) = org.json.JSONArray(listOf(r.left, r.top, r.right, r.bottom))
        val image = android.graphics.Bitmap.createBitmap(strip.width(), height, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(image)
            for ((i, v) in leaves.withIndex()) {
                val b = boxes[i]
                check(v.width == b.width() && v.height == b.height())
                val mark = canvas.save()
                canvas.translate((b.left - strip.left).toFloat(), b.top.toFloat())
                canvas.clipRect(0, 0, v.width, v.height)
                v.draw(canvas)
                canvas.restoreToCount(mark)
            }
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val scan = IntArray(image.width)
            val bytes = java.nio.ByteBuffer.allocate(image.width * 4)
            var ink = false
            var clear = false
            var painted = 0
            for (y in 0 until height) {
                image.getPixels(scan, 0, image.width, 0, y, image.width, 1)
                bytes.clear()
                for (pixel in scan) {
                    ink = ink || (pixel ushr 24) != 0
                    clear = clear || pixel == 0
                    if (night && pixel == inks[0]) painted = painted or 1
                    if (night && pixel == inks[1]) painted = painted or 2
                    bytes.putInt(pixel)
                }
                md.update(bytes.array())
            }
            check(ink && clear && (!night || painted == 3))
            val hash = md.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
            val result = org.json.JSONObject().put("schema","reverb.recordingSummary.textStripArgb32be.v1")
                .put("case",if (narrow) "narrow" else "wide").put("api",android.os.Build.VERSION.SDK_INT)
                .put("build",android.os.Build.FINGERPRINT).put("densityDpi",cfg.densityDpi)
                .put("localeTags",cfg.locales.toLanguageTags()).put("fontScale",cfg.fontScale.toDouble())
                .put("direction",leaves.first().layoutDirection).put("dark",false)
                .put("rowWidthPx",width).put("rowHeightPx",height).put("stripRect",rect(strip))
                .put("texts",org.json.JSONArray(texts)).put("rects",org.json.JSONArray(boxes.map(::rect)))
                .put("baselines",org.json.JSONArray(leaves.indices.map { boxes[it].top + leaves[it].baseline }))
                .put("ellipsized",org.json.JSONArray(ellipsized)).put("stripSha256",hash)
            if (nightActivity != null) result.put("schema","reverb.recordingSummary.nightTextStrip.v1")
                .put("case","night464rtl").put("dark",true).put("layer","isolatedThreeTextLeaves")
                .put("activityUiMode",nightActivity.resources.configuration.uiMode).put("leafUiMode",cfg.uiMode)
                .put("paintedRoleArgb",org.json.JSONArray(inks))
            android.util.Log.i(if (night) "LibrarySummaryNightPair" else "LibraryRecordingSummaryPair",result.toString())
        } finally { image.recycle() }
    }


    // Crop is wholly inside the released outline: no software reproduction of a RenderNode corner.
    private fun discReceipt(narrow: Boolean, playing: Boolean, row: View, disc: android.graphics.Rect,
            layer: String, drawInterior: (android.graphics.Canvas) -> Unit): org.json.JSONObject {
        val cfg = row.resources.configuration
        check(cfg.densityDpi == 160 && cfg.fontScale == (if (narrow) 1.35f else 1f) &&
            cfg.locales.toLanguageTags() == "en-US")
        check(row.width == (if (narrow) 167 else 320) && row.height >= 68)
        check(row.layoutDirection == if (narrow) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR)
        check(disc.width() == 44 && disc.height() == 44 && android.graphics.Rect(0,0,row.width,row.height).contains(disc))
        val bmp = android.graphics.Bitmap.createBitmap(30,30,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            drawInterior(android.graphics.Canvas(bmp))
            val px = IntArray(900)
            bmp.getPixels(px,0,30,0,0,30,30)
            check(px.any { it ushr 24 != 0 } && px.any { it != px[0] })
            val bytes = java.nio.ByteBuffer.allocate(px.size * 4)
            for (pixel in px) bytes.putInt(pixel)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes.array())
                .joinToString("") { "%02x".format(java.util.Locale.ROOT,it.toInt() and 255) }
            return org.json.JSONObject().put("schema","reverb.recordingDisc.interiorArgb32be.v1")
                .put("case",if(narrow) "narrow" else "wide").put("state",if(playing) "playing" else "idle")
                .put("layer",layer).put("api",android.os.Build.VERSION.SDK_INT).put("build",android.os.Build.FINGERPRINT)
                .put("densityDpi",cfg.densityDpi).put("fontScale",cfg.fontScale.toDouble())
                .put("localeTags",cfg.locales.toLanguageTags()).put("direction",row.layoutDirection).put("dark",false)
                .put("rowWidthPx",row.width).put("rowHeightPx",row.height)
                .put("discRect",org.json.JSONArray(listOf(disc.left,disc.top,disc.right,disc.bottom)))
                .put("cropLocal",org.json.JSONArray(listOf(7,7,37,37))).put("interiorSha256",digest)
        } finally { bmp.recycle() }
    }

    // Run each case on its matching prepared en-US/light/mdpi profile. No global configuration edits.
    @Test fun mountedRecordingSummaryNarrowTextStrip() = mountedSummaryStrip(true)
    @Test fun mountedRecordingSummaryWideTextStrip() = mountedSummaryStrip(false)

    @Test fun mountedRecordingSummaryPreparedNightStrip() = mountedSummaryStrip(true, night = true)

    // Isolated draw on transparent ARGB, not a window capture. Four pixels outside each
    // edge are registration margins, NOT sampled Library panel backdrop pixels.
    private fun surfaceBand(row: View, first: Boolean, layer: String, draw: (android.graphics.Canvas) -> Unit) {
        val cfg = row.resources.configuration
        check(cfg.densityDpi == 160 && cfg.fontScale == 1f && cfg.locales.toLanguageTags() == "en-US")
        check(row.layoutDirection == View.LAYOUT_DIRECTION_LTR && row.width == 320 && row.height >= 68)
        val bitmap = android.graphics.Bitmap.createBitmap(328,8,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            draw(android.graphics.Canvas(bitmap))
            val px = IntArray(328 * 8)
            bitmap.getPixels(px,0,328,0,0,328,8)
            fun argb(x: Int, y: Int) = px[y * 328 + 4 + x] // x is row-local
            check((argb(160,4) ushr 24) > 0)
            if (layer == "ReverbLibraryRecordingRow") {
                check(argb(-2,4) == 0 && argb(321,4) == 0)
                check(if (first) argb(1,1) == 0 else (argb(1,1) ushr 24) > 0)
            }
            val bytes = java.nio.ByteBuffer.allocate(px.size * 4)
            for (v in px) bytes.putInt(v)
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes.array())
                .joinToString("") { "%02x".format(java.util.Locale.ROOT,it.toInt() and 255) }
            android.util.Log.i("LibraryRecordingSurfacePair",org.json.JSONObject()
                .put("schema","reverb.recordingSurface.isolatedTopBand.v1").put("case",if(first) "first" else "last")
                .put("layer",layer).put("api",android.os.Build.VERSION.SDK_INT).put("build",android.os.Build.FINGERPRINT)
                .put("densityDpi",cfg.densityDpi).put("fontScale",cfg.fontScale.toDouble())
                .put("localeTags",cfg.locales.toLanguageTags()).put("direction",row.layoutDirection).put("dark",false)
                .put("rowWidthPx",row.width).put("rowHeightPx",row.height)
                .put("cropLocal",org.json.JSONArray(listOf(-4,0,324,8)))
                .put("samplesArgb",org.json.JSONArray(listOf(argb(-2,4),argb(1,1),argb(160,0),
                    argb(160,1),argb(160,4),argb(318,1),argb(321,4)))).put("stripSha256",hash).toString())
        } finally { bitmap.recycle() }
    }

    @Test fun mountedJoinedRecordingSurfaceTopBands() = mountedSummaryStrip(false, surface = true)

    private fun sampleSelection(root: FrameLayout, title: String, select: () -> Unit) {
        val latch = java.util.concurrent.CountDownLatch(1)
        var failure: Throwable? = null
        var cleanup: () -> Unit = {}
        try {
            runOnDeviceMain {
                check(android.os.Build.VERSION.SDK_INT >= 33)
                val clock = android.view.Choreographer.getInstance()
                val bmp = android.graphics.Bitmap.createBitmap(2,1,android.graphics.Bitmap.Config.ARGB_8888)
                val scale = android.animation.ValueAnimator.getDurationScale()
                check(scale.isFinite() && scale >= 0f)
                val trace = mutableListOf<Triple<Long,Int,Int>>()
                var owner: View? = null
                var boundAt = -1L
                var stamp = -1L
                val ticker = object : android.view.Choreographer.FrameCallback {
                    override fun doFrame(time: Long) {
                        stamp = time
                        if (latch.count > 0) { root.invalidate(); clock.postFrameCallback(this) }
                    }
                }
                val observer = android.view.ViewTreeObserver.OnPreDrawListener {
                    try {
                        val v = descendants(root).filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>().singleOrNull()
                        if (stamp >= 0 && latch.count > 0 && stamp != trace.lastOrNull()?.first && v != null && v.width > 0) {
                            if (owner == null) owner = v
                            check(owner === v && v.width == 320 && v.height >= 68 && v.isShown && v.isAttachedToWindow)
                            val plane = v.parent as FrameLayout
                            val button = (0 until plane.childCount).map(plane::getChildAt).filterIsInstance<Button>()
                                .single { it.text.toString().substringBefore('\n') == title && it.left == v.left && it.top == v.top && it.right == v.right && it.bottom == v.bottom }
                            check(!button.isPressed && !button.isHovered && !button.isFocused && button.isSelected == (boundAt >= 0))
                            check(plane.background == null && plane.foreground == null && plane.scrollX == 0 && plane.scrollY == 0)
                            check(android.animation.ValueAnimator.getDurationScale() == scale)
                            bmp.eraseColor(0)
                            val canvas = android.graphics.Canvas(bmp)
                            canvas.translate(-(v.left + v.width/2).toFloat(), -(v.top + 4).toFloat())
                            plane.draw(canvas)
                            val x = bmp.getPixel(0,0); val y = bmp.getPixel(1,0)
                            check(x ushr 24 != 0 && y ushr 24 != 0)
                            trace += Triple(stamp,x,y)
                            if (trace.size == 2) {
                                check(trace.first().second == x && trace.first().third == y)
                                boundAt = stamp; select()
                            } else if (boundAt >= 0 && stamp-boundAt >= 180_000_000.0*scale &&
                                !recordingSelectionRunning(v) && trace.size >= 4 &&
                                trace[trace.lastIndex-1].let { it.second == x && it.third == y }) {
                                val idle = trace.first()
                                check(idle.second != x || idle.third != y)
                                check(trace.any { (it.second != x || it.third != y) &&
                                    (it.second != idle.second || it.third != idle.third) }) { "No interior face sample" }
                                val cfg = v.resources.configuration
                                    val meta = org.json.JSONObject().put("schema","reverb.selection.face2.v1")
                                        .put("layer","CatalogPlane").put("build",android.os.Build.FINGERPRINT).put("api",android.os.Build.VERSION.SDK_INT)
                                        .put("width",v.width).put("height",v.height).put("dpi",cfg.densityDpi)
                                        .put("fontScale",cfg.fontScale.toDouble()).put("locale",cfg.locales.toLanguageTags())
                                        .put("direction",v.layoutDirection).put("uiMode",cfg.uiMode).put("scale",scale.toDouble())
                                        .put("bindVsync",boundAt).put("count",trace.size)
                                    android.util.Log.i("RecordingSelectionFrames",meta.toString())
                                    trace.forEachIndexed { i,t -> android.util.Log.i("RecordingSelectionFrames",
                                        "CatalogPlane $i ${t.first-boundAt} ${t.second} ${t.third}") }
                                latch.countDown()
                            }
                        }
                    } catch (t: Throwable) { failure = t; latch.countDown() }
                    true
                }
                cleanup = { clock.removeFrameCallback(ticker)
                    if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnPreDrawListener(observer)
                    bmp.recycle() }
                root.viewTreeObserver.addOnPreDrawListener(observer); clock.postFrameCallback(ticker)
            }
            check(latch.await(8,java.util.concurrent.TimeUnit.SECONDS)) { "Invalid selection trace: cutoff" }
            failure?.let { throw it }
        } finally { runOnDeviceMain { cleanup() } }
    }

    @Test fun mountedSelectionObservesActualFrameMaterial() = mountedSummaryStrip(false, motion = true)

    private fun mountedSummaryStrip(narrow: Boolean, night: Boolean = false, surface: Boolean = false, motion: Boolean = false) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val a = inst.startActivitySync(Intent(inst.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val width = if (night) 484 else if (narrow) 167 else 320
        val texts = listOf("Captured recording with a long descriptive filename.wav", "20 seconds • 2.4 MB", "10:42 PM")
        val discMode = !night && InstrumentationRegistry.getArguments().getString("recordingDisc") == "1"
        lateinit var idlePage: NativePage
        lateinit var idleDisc: org.json.JSONObject
        fun sampleDisc(row: app.smallthingz.nativecomponents.reverb.RecordingSummary, playing: Boolean): org.json.JSONObject {
            val x = (if (narrow) row.width - 72 else 0) + 14
            val y = (row.height - 68 + 1) / 2 + 12
            val r = android.graphics.Rect(x,y,x + 44,y + 44)
            for (i in 0 until row.childCount) {
                val v = row.getChildAt(i)
                check(!android.graphics.Rect.intersects(r,android.graphics.Rect(v.left,v.top,v.right,v.bottom)))
            }
            return discReceipt(narrow,playing,row,r,"RecordingSummary") { canvas ->
                canvas.translate(-(r.left + 7).toFloat(),-(r.top + 7).toFloat())
                row.draw(canvas)
            }
        }
        val id = "recording.synthetic.open"
        val next = "recording.next.open"
        lateinit var frame: FrameLayout
        var window: NativeReverbWindow? = null
        var source: app.smallthingz.nativecomponents.reverb.NativeLibraryWindowState? = null
        try {
            runOnDeviceMain {
                val cfg = a.resources.configuration
                if (night) check(cfg.densityDpi == 464 && cfg.fontScale == 1.35f &&
                    cfg.locales.toLanguageTags() == "ar-EG" && cfg.layoutDirection == View.LAYOUT_DIRECTION_RTL &&
                    (cfg.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES)
                else {
                    check(cfg.densityDpi == 160 && cfg.fontScale == (if (narrow) 1.35f else 1f))
                    check(cfg.locales.toLanguageTags() == "en-US" && (cfg.uiMode and
                        android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_NO)
                }
                frame = FrameLayout(a).apply {
                    layoutDirection = if (narrow) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                }
                a.setContentView(FrameLayout(a).apply { addView(frame, width + (if (night) 92 else 32), -1) })
                val renderer = NativeReverbWindow(a, frame, NativeBlobBinding(a)) { _, _ -> error("unexpected action") }
                window = renderer
                renderer.setStarted(true)
                ReverbAndroidRuntime.ensureLoaded()
                val state = app.smallthingz.nativecomponents.reverb.NativeLibraryWindowState()
                source = state
                state.replace(listOf(NativeLibrarySlot(id,"library-recording"), NativeLibrarySlot(next,"library-recording")))
                val model = NativeLibraryWindow(state.revision,state.slots,state.first,state.endExclusive,
                    mapOf(id to 0,next to 1), { _, _, _ -> }, {},state,state.ids)
                val items = listOf(NativeItem(id,texts[0],texts[2] + " • " + texts[1],"library-recording",
                    recordingSummary = app.smallthingz.nativecomponents.reverb.RecordingSummaryMetadata(texts[1],texts[2],null)),
                    NativeItem(next,if (surface) texts[0] else "Next",kind = "library-recording",
                        recordingSummary = if (!surface) null else app.smallthingz.nativecomponents.reverb.RecordingSummaryMetadata(texts[1],texts[2],null)))
                idlePage = NativePage("Library",items,libraryWindow = model)
                renderer.present("library",idlePage)
            }
            if (motion) {
                sampleSelection(frame,texts[0]) {
                    val state = requireNotNull(source)
                    state.replace(listOf(NativeLibrarySlot(id,"library-recording-selected"),NativeLibrarySlot(next,"library-recording")))
                    val model = NativeLibraryWindow(state.revision,state.slots,state.first,state.endExclusive,
                        mapOf(id to 0,next to 1), { _, _, _ -> }, {},state,state.ids)
                    requireNotNull(window).present("library",idlePage.copy(libraryWindow = model,
                        items = idlePage.items.map { if (it.id == id) it.copy(kind = "library-recording-selected") else it }))
                }
                return
            }
            val until = SystemClock.uptimeMillis() + 5000
            var ready = false
            while (!ready && SystemClock.uptimeMillis() < until) {
                inst.waitForIdleSync()
                runOnDeviceMain {
                    val rows = descendants(frame).filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>().toList()
                    ready = rows.size == (if (surface) 2 else 1) && rows.all {
                        it.width > 0 && it.height > 0 && it.isShown && !it.isLayoutRequested
                    }
                }
                if (!ready) SystemClock.sleep(16)
            }
            assertTrue("genuine catalog summary did not settle", ready)
            if (surface) {
                runOnDeviceMain {
                    val vp = requireNotNull(window?.libraryViewport)
                    val rows = descendants(vp).filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>().sortedBy { it.top }.toList()
                    val plane = rows.first().parent as FrameLayout
                    check(rows.size == 2 && rows.all { it.parent === plane && it.width == 320 && it.isAttachedToWindow })
                    check(plane.background == null && plane.foreground == null && plane.scrollX == 0 && plane.scrollY == 0)
                    check(rows.first().bottom == rows.last().top && rows.first().left == rows.last().left)
                    val buttons = (0 until plane.childCount).map(plane::getChildAt).filterIsInstance<Button>()
                    for ((i,row) in rows.withIndex()) {
                        val b = buttons.single { it.left == row.left && it.right == row.right && it.top == row.top && it.bottom == row.bottom }
                        check(b.isEnabled && b.isShown && !b.isPressed && !b.isHovered && !b.isFocused &&
                            row.alpha == 1f && b.alpha == 1f && b.matrix.isIdentity && row.matrix.isIdentity)
                        check(row.left >= 4 && plane.width - row.right >= 4)
                        surfaceBand(row,i == 0,"RecordingSummaryPlane") { canvas ->
                            canvas.translate(4f - row.left,-row.top.toFloat())
                            plane.draw(canvas) // actual sibling paint order, including the idle live Button
                        }
                    }
                }
                return
            }
            runOnDeviceMain {
                val vp = requireNotNull(window?.libraryViewport)
                val row = descendants(vp).filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>().single()
                val leaves = (0 until row.childCount).map { row.getChildAt(it) as android.widget.TextView }
                assertEquals(texts, leaves.map { it.text.toString() })
                val button = descendants(vp).filterIsInstance<Button>().single { it.text.toString().startsWith(texts[0]) }
                fun rect(v: View) = android.graphics.Rect(0,0,v.width,v.height).apply { frame.offsetDescendantRectToMyCoords(v,this) }
                assertEquals(rect(button), rect(row))
                assertTrue(button.isEnabled && button.isClickable && button.isAttachedToWindow)
                val catalog = NativeReverbWindow::class.java.getDeclaredField("catalog").apply { isAccessible = true }
                    .get(requireNotNull(window)) as app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost
                assertEquals(row.height, requireNotNull(catalog.revealY(next)) - requireNotNull(catalog.revealY(id)))
                assertEquals(width + (if (night) 92 else 32), vp.width)
                assertEquals(width, row.width)
                if (discMode) {
                    check(!button.isPressed && !button.isHovered)
                    idleDisc = sampleDisc(row,false)
                    val play = a.getString(R.string.recording_playback_playing)
                    val nextItems = idlePage.items.map { item ->
                        if (item.id != id) item else item.copy(value = play + " · " + item.value,
                            recordingSummary = requireNotNull(item.recordingSummary).copy(
                                subtitle = play + " · " + texts[1], playingDescription = play))
                    }
                    requireNotNull(window).present("library",idlePage.copy(items = nextItems))
                } else summaryReceipt(narrow,row.width,row.height,leaves,leaves.map { android.graphics.Rect(it.left,it.top,it.right,it.bottom) },
                    texts,leaves.map { requireNotNull(it.layout).getEllipsisCount(0) > 0 }, if (night) a else null,
                    if (!night) emptyList() else {
                        val primary = org.smallthingz.ui.NativeSurfaceMaterial.color(row.context,true,org.smallthingz.ui.NativeSurfaceMaterial.NEUTRAL_INK)
                        val muted = org.smallthingz.ui.NativeSurfaceMaterial.color(row.context,true,org.smallthingz.ui.NativeSurfaceMaterial.MUTED_INK)
                        assertEquals(listOf(primary,muted,primary), leaves.map { it.currentTextColor })
                        listOf(primary,muted)
                    })
            }
            if (discMode) {
                val deadline = SystemClock.uptimeMillis() + 5000
                var playing: org.json.JSONObject? = null
                do {
                    inst.waitForIdleSync()
                    runOnDeviceMain {
                        val row = descendants(frame).filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>().singleOrNull()
                        val text = a.getString(R.string.recording_playback_playing) + " · " + texts[1]
                        if (row != null && row.isShown && row.isAttachedToWindow && !row.isLayoutRequested &&
                            row.width == width && row.height > 0 &&
                            descendants(row).filterIsInstance<android.widget.TextView>().any { it.text.toString() == text })
                            playing = sampleDisc(row,true)
                    }
                    if (playing == null) SystemClock.sleep(16)
                } while (playing == null && SystemClock.uptimeMillis() < deadline)
                val nextDisc = requireNotNull(playing)
                check(idleDisc.getString("interiorSha256") != nextDisc.getString("interiorSha256"))
                for (rec in listOf(idleDisc,nextDisc)) android.util.Log.i("LibraryRecordingDiscPair",rec.toString())
            }
        } finally {
            runOnDeviceMain { try { window?.close() } finally { try { source?.close() } finally { a.finish() } } }
        }
    }

    @Test fun scrollingAwayAndBackRetainsFocusedEditorAndBoundsMountCount() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val slots = List(10_000) { NativeLibrarySlot("recording.$it", "library-recording") }
        lateinit var renderer: NativeReverbWindow
        lateinit var editor: EditText
        val clicks = mutableListOf<String>()
        var enabled = true
        var mounted = 0 until 32
        fun present(first: Int, end: Int) {
            mounted = first until end
            val items = mounted.filter { it != 1 }.map { NativeItem(slots[it].id, "Recording $it", kind = "library-recording",
                enabled = it != 12 || enabled) } +
                NativeItem("focused-editor", "Name", "draft value", "edit")
            val itemRows = mounted.associateBy { slots[it].id } + ("focused-editor" to 1)
            renderer.present("library", NativePage("Library", items, libraryWindow =
                NativeLibraryWindow(1, slots, first, end, itemRows) { _, a, b -> present(a, b) }))
        }
        fun awaitInterval(index: Int) {
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                var visible = false
                runOnDeviceMain { visible = index in mounted }
                if (visible) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            fail("Viewport did not hydrate recording $index")
        }
        var opened: NativeReverbWindow? = null
        try {
            runOnDeviceMain {
                val frame = FrameLayout(activity)
                activity.setContentView(frame)
                renderer = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { id, _ -> clicks.add(id) }
                opened = renderer
                renderer.setStarted(true)
                present(0, 32)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                editor = descendants(checkNotNull(renderer.libraryViewport)).filterIsInstance<EditText>().single()
                editor.isFocusableInTouchMode = true
                assertTrue(editor.requestFocus())
                editor.setSelection(2, 6)
                val viewport = checkNotNull(renderer.libraryViewport)
                fun row() = descendants(viewport).filterIsInstance<Button>().single { it.text.toString() == "Recording 12" }
                val overlapping = row()
                val ripple = overlapping.background
                assertTrue(ripple is android.graphics.drawable.RippleDrawable)
                overlapping.isPressed = true
                present(8, 40)
                assertSame(overlapping, row())
                assertSame(ripple, row().background)
                assertTrue(row().isPressed)
                overlapping.isPressed = false
                enabled = false
                present(8, 40)
                assertFalse(row().isEnabled)
                assertSame(ripple, row().background)
                row().performClick()
                assertTrue(clicks.isEmpty())
                enabled = true
                present(8, 40)
                assertTrue(row().isEnabled)
                assertSame(ripple, row().background)
                row().performClick()
                assertEquals(listOf("recording.12"), clicks)
                present(40, 72)
                overlapping.performClick()
                assertEquals(listOf("recording.12"), clicks)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain { checkNotNull(renderer.libraryViewport).scrollTo(0, Int.MAX_VALUE / 2) }
            awaitInterval(9_999)
            runOnDeviceMain {
                val viewport = checkNotNull(renderer.libraryViewport)
                assertTrue(descendants(viewport).filterIsInstance<Button>().count() < 150)
                assertSame(editor, descendants(viewport).filterIsInstance<EditText>().single())
                viewport.scrollTo(0, 0)
            }
            awaitInterval(0)
            runOnDeviceMain {
                assertSame(editor, checkNotNull(renderer.libraryViewport).findFocus())
                assertEquals("draft value", editor.text.toString())
                assertEquals(2, editor.selectionStart)
                assertEquals(6, editor.selectionEnd)
                assertTrue(checkNotNull(renderer.libraryViewport)
                    .performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
            }
        } finally {
            runOnDeviceMain { opened?.close(); activity.finish() }
        }
    }

    @Test fun twoRecoveryPrefixRowsStayCompactWithoutAdoptingDateHeadingSemantics() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        androidx.test.core.app.ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var window: NativeReverbWindow
            lateinit var root: FrameLayout
            lateinit var prefix: List<NativeItem>
            lateinit var catalog: NativeLibraryWindow
            lateinit var retainedRetry: Button
            fun checkPrefixFace(button: Button, enabled: Boolean) {
                assertTrue(button.isAttachedToWindow)
                if (enabled) assertTrue(button.isClickable)
                assertEquals(enabled, button.isEnabled)
                val label = prefix.last().label
                assertEquals(label, button.text.toString())
                assertEquals(label, button.layout.text.toString()) // Check transformed display text, not just its model.
                assertTrue(button.compoundDrawables.all { it == null })
                val dark = button.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                val colorRole = if (enabled) org.smallthingz.ui.NativeSurfaceMaterial.FILLED_FILL
                    else org.smallthingz.ui.NativeSurfaceMaterial.NEUTRAL_INK
                val ink = org.smallthingz.ui.NativeSurfaceMaterial.color(button.context, dark, colorRole)
                assertEquals(if (enabled) ink else (ink and 0xffffff) or 0x61000000, button.currentTextColor)
                val ripple = button.background as android.graphics.drawable.RippleDrawable
                assertEquals(1, ripple.numberOfLayers) // Only an indication mask, no idle painted fill.
                assertNotNull(ripple.findDrawableByLayerId(android.R.id.mask))
                val metrics = button.resources.displayMetrics
                val reference = android.widget.TextView(button.context).apply {
                    text = label
                    layoutDirection = button.layoutDirection
                    reverbTypography.bindRole(this, 11)
                    val pad = (12 * metrics.density + .5f).toInt()
                    measure(View.MeasureSpec.makeMeasureSpec((button.width - 2 * pad).coerceAtLeast(0),
                        View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                }
                // View.draw establishes the installed background bounds; no pixel or touch assertion.
                val probe = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
                try { button.draw(android.graphics.Canvas(probe)) } finally { probe.recycle() }
                val mask = requireNotNull(ripple.findDrawableByLayerId(android.R.id.mask))
                val capsule = (mask as android.graphics.drawable.DrawableWrapper).drawable
                    as android.graphics.drawable.GradientDrawable
                val bounds = ripple.bounds
                assertEquals(button.width, bounds.width())
                assertEquals(button.height, bounds.height())
                assertEquals(bounds, mask.bounds)
                fun dp(n: Int) = (metrics.density * n + .5f).toInt()
                val visual = maxOf(dp(40), reference.measuredHeight + 2 * dp(8))
                // This short localized fixture must actually distinguish the capsule from the catalog band.
                assertTrue("Expected spare height in the assigned Retry band", visual < bounds.height())
                val top = bounds.top + ((bounds.height() - visual) * .5f + .5f).toInt()
                assertEquals(android.graphics.Rect(bounds.left, top, bounds.right, top + visual), capsule.bounds)
                assertEquals(reference.textSize, button.textSize, 0f)
                assertEquals(600, button.typeface.weight)
                assertEquals(reference.letterSpacing, button.letterSpacing, 0f)
                assertFalse(button.includeFontPadding)
                // Only horizontal geometry consumes the existing node width; no catalog height/refit claim.
                assertTrue(reference.measuredWidth in 1 until button.width)
                assertEquals(((button.width - reference.measuredWidth) * .5f + .5f).toInt(), button.compoundPaddingLeft)
            }
            val offline = "Catalog offline"
            val dispatches = mutableListOf<String>()
            scenario.onActivity { activity ->
                root = FrameLayout(activity)
                activity.setContentView(root)
                window = NativeReverbWindow(activity, root, NativeBlobBinding(activity)) { id, _ -> dispatches.add(id) }
                window.setStarted(true)
            }
            try {
                scenario.onActivity { activity ->
                    prefix = listOf(
                        NativeItem("save-job-recovery", activity.getString(R.string.save_jobs_recovery_failed), kind = "text"),
                        NativeItem("library-catalog-recovery", offline, kind = "text"),
                        NativeItem("save-jobs-retry", activity.getString(R.string.library_retry)))
                    // Use the prefix segment rather than laundering these IDs through finished rows.
                    val slots = app.smallthingz.nativecomponents.reverb.NativeLibrarySegments(
                        prefix.map { NativeLibrarySlot(it.id, it.kind) }, emptyList())
                    catalog = NativeLibraryWindow(1, slots, 0, slots.size, prefix.indices.associateBy { prefix[it].id }) { _, _, _ -> }
                    window.present("library", NativePage("Library", prefix, libraryWindow = catalog))
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val viewport = checkNotNull(window.libraryViewport)
                    val geometry = NativeReverbWindow::class.java.getDeclaredField("catalog").run {
                        isAccessible = true
                        get(window) as app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost
                    }
                    val density = viewport.resources.displayMetrics.density
                    val pad = (8 * density + .5f).toInt()
                    val inset = (16 * density + .5f).toInt()
                    val windowY = IntArray(2).also(viewport::getLocationOnScreen)[1]
                    for (i in 0..1) {
                        val item = prefix[i]
                        val leaf = requireNotNull(viewport.findViewWithTag<android.widget.TextView>(item.id))
                        assertTrue(leaf.isAttachedToWindow && leaf !is Button)
                        assertEquals(item.label, leaf.text.toString())
                        val node = leaf.createAccessibilityNodeInfo()
                        try {
                            assertFalse(node.isHeading || node.isClickable)
                            assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, node.liveRegion)
                        } finally { node.recycle() }
                        val ref = android.widget.TextView(leaf.context).apply {
                            text = item.label
                            layoutDirection = viewport.layoutDirection
                            // Released header: LabelLarge with .04sp tracking, not the generic text role.
                            reverbTypography.bindRole(this, 8)
                            letterSpacing = android.util.TypedValue.applyDimension(
                                android.util.TypedValue.COMPLEX_UNIT_SP, .04f, resources.displayMetrics) / textSize
                            measure(View.MeasureSpec.makeMeasureSpec(viewport.width - 2 * inset, View.MeasureSpec.AT_MOST),
                                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                        }
                        val night = leaf.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                            android.content.res.Configuration.UI_MODE_NIGHT_YES
                        assertEquals(org.smallthingz.ui.NativeSurfaceMaterial.color(leaf.context, night,
                            org.smallthingz.ui.NativeSurfaceMaterial.MUTED_INK), leaf.currentTextColor)
                        assertEquals(ref.textSize, leaf.textSize, .01f)
                        assertEquals(600, leaf.typeface.weight)
                        assertEquals(ref.letterSpacing, leaf.letterSpacing, .0001f)
                        assertEquals(ref.measuredWidth, leaf.width)
                        assertEquals(ref.measuredHeight, leaf.height)
                        if (i == 1) assertTrue(leaf.width in 1 until viewport.width - 2 * inset)
                        val y = IntArray(2).also(leaf::getLocationOnScreen)[1] - windowY +
                            viewport.scrollY - viewport.paddingTop
                        assertEquals(pad, y - requireNotNull(geometry.revealY(item.id)))
                        assertEquals(pad, requireNotNull(geometry.revealY(prefix[i + 1].id)) - y - leaf.height)
                    }
                    retainedRetry = requireNotNull(viewport.findViewWithTag<Button>(prefix.last().id))
                    checkPrefixFace(retainedRetry, true)
                }
                for (enabled in listOf(false, true)) {
                    scenario.onActivity {
                        prefix = prefix.dropLast(1) + prefix.last().copy(enabled = enabled)
                        window.present("library", NativePage("Library", prefix, libraryWindow = catalog))
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        val rebound = requireNotNull(root.findViewWithTag<Button>(prefix.last().id))
                        assertSame(retainedRetry, rebound)
                        checkPrefixFace(rebound, enabled)
                        assertTrue(dispatches.isEmpty())
                    }
                }
                scenario.onActivity {
                    // Same status label, but the empty-catalog full-body branch has no slot mapping.
                    val body = listOf(NativeItem("library.status", offline, kind = "text"),
                        NativeItem("library.retry", prefix.last().label))
                    window.present("library", NativePage("Library", body, libraryWindow = NativeLibraryWindow(
                        2, emptyList(), 0, 0, emptyMap()) { _, _, _ -> }))
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val body = descendants(root).filterIsInstance<android.widget.TextView>()
                        .single { it.text.toString() == offline && it.isShown }
                    val ref = android.widget.TextView(body.context).also {
                        reverbTypography.bindKind(it, "text")
                    }
                    assertEquals(ref.typeface.weight, body.typeface.weight)
                    assertEquals(ref.letterSpacing, body.letterSpacing, 0f)
                    assertFalse(body.isAccessibilityHeading || body.isClickable)
                    val ordinary = requireNotNull(root.findViewWithTag<Button>("library.retry"))
                    assertEquals(prefix.last().label, ordinary.text.toString())
                    val dark = ordinary.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                        android.content.res.Configuration.UI_MODE_NIGHT_YES
                    assertEquals(org.smallthingz.ui.NativeSurfaceMaterial.color(ordinary.context, dark,
                        org.smallthingz.ui.NativeSurfaceMaterial.NEUTRAL_INK), ordinary.currentTextColor)
                    assertTrue(dispatches.isEmpty())
                }
            } finally {
                scenario.onActivity { window.close() }
            }
        }
    }
}
