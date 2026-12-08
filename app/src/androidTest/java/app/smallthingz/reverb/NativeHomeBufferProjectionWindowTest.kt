package app.smallthingz.reverb

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeHomeBufferProjectionWindowTest {
    @Test fun settledFilledInkRetiresOnSameTextPublication() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var host: FrameLayout
            lateinit var binding: NativeBlobBinding
            lateinit var window: NativeReverbWindow
            // Deliberately identical items (including secondary); isolate mode from text or action changes.
            val items = listOf(
                NativeItem("home.select.one", "One-shot", kind = "choice", checked = true),
                NativeItem("home.select.loop", "Loop", kind = "choice"),
                NativeItem("home.capture.one", "Stopped", kind = "blob", enabled = false, checked = false),
                NativeItem("home.primary", "00:30", kind = "text"), NativeItem("home.secondary", "512 KB", kind = "text"),
                NativeItem("home.full.one", "Save all"), NativeItem("home.range.one", "Range"),
                NativeItem("home.clear.one", "Clear"), NativeItem("nav:library", "Library"))
            fun present(mode: HomeRestingBlob) {
                binding.source(null, null, 0L, mode == HomeRestingBlob.FILLED, false, null)
                window.present("home", NativePage("Home", items, homeRestingBlob = mode))
            }
            scenario.onActivity { activity ->
                host = FrameLayout(activity)
                activity.setContentView(host)
                binding = NativeBlobBinding(activity)
                window = NativeReverbWindow(activity, host, binding) { _, _ -> error("Unexpected action") }
                window.setDark(false)
                window.setStarted(true)
                present(HomeRestingBlob.DISABLED)
            }
            try {
                val inst = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                inst.waitForIdleSync()
                fun leaves() = listOf("primary" to "00:30", "secondary" to "512 KB").map { (id, text) ->
                    requireNotNull(host.findViewWithTag<android.widget.TextView>("home.$id")).also {
                        assertEquals(text, it.text.toString())
                        assertTrue(it.isAttachedToWindow && it.isShown && it.width > 0)
                        assertEquals(1f, it.alpha, 0f)
                    }
                }
                fun colors(v: android.widget.TextView): List<Int> {
                    val list = v.textColors
                    return listOf(v.currentTextColor, list.defaultColor,
                        list.getColorForState(intArrayOf(android.R.attr.state_enabled), list.defaultColor),
                        list.getColorForState(intArrayOf(-android.R.attr.state_enabled), list.defaultColor))
                }
                lateinit var ordinary: List<List<Int>>
                var ink = 0
                scenario.onActivity { activity ->
                    ordinary = leaves().map(::colors)
                    // Released light on-primary-container role; do not use the candidate resolver as oracle.
                    ink = when {
                        android.os.Build.VERSION.SDK_INT >= 34 -> activity.getColor(android.R.color.system_on_primary_container_light)
                        android.os.Build.VERSION.SDK_INT >= 31 -> activity.getColor(android.R.color.system_accent1_900)
                        else -> 0xff21005d.toInt()
                    }
                }
                org.junit.Assume.assumeTrue("Palette coincides: neither ordinary foreground distinguishes FILLED",
                    ordinary.any { it.first() != ink })
                scenario.onActivity { present(HomeRestingBlob.FILLED) }
                inst.waitForIdleSync()
                scenario.onActivity {
                    for (leaf in leaves()) {
                        assertEquals(ink, leaf.currentTextColor)
                        assertEquals(ink, leaf.textColors.getColorForState(leaf.drawableState, leaf.textColors.defaultColor))
                    }
                    present(HomeRestingBlob.DISABLED)
                }
                inst.waitForIdleSync()
                scenario.onActivity { assertEquals(ordinary, leaves().map(::colors)) }
            } finally { scenario.onActivity { window.close() } }
        }
    }

    @Test fun registeredFilledHomeReadoutMetrics() {
        val inst = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString("homeReadoutTypePair") == "1")
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var host: FrameLayout
            lateinit var window: NativeReverbWindow
            lateinit var filledPage: NativePage
            scenario.onActivity { activity ->
                host = FrameLayout(activity)
                val outer = FrameLayout(activity)
                outer.addView(host, FrameLayout.LayoutParams(336, 520))
                activity.setContentView(outer)
                val binding = NativeBlobBinding(activity)
                binding.source(null, null, 0L, true, true, null)
                window = NativeReverbWindow(activity, host, binding) { _, _ -> error("Unexpected action") }
                window.setDark(false)
                window.setStarted(true)
                filledPage = NativePage("Home", listOf(
                    NativeItem("home.select.one", "One-shot", kind = "choice", checked = true),
                    NativeItem("home.select.loop", "Loop", kind = "choice"),
                    NativeItem("home.capture.one", "Filled", kind = "blob", checked = false, enabled = false),
                    NativeItem("home.primary", "00:30", kind = "text"),
                    NativeItem("home.secondary", "512 KB", kind = "text"),
                    NativeItem("home.full.one", "Save all"), NativeItem("home.range.one", "Range"),
                    NativeItem("home.clear.one", "Clear"), NativeItem("nav:library", "Library")
                ), homeRestingBlob = HomeRestingBlob.FILLED, homeFilledReadoutIcon = true)
                window.present("home", filledPage)
            }
            try {
                inst.waitForIdleSync()
                scenario.onActivity { activity ->
                    val cf = activity.resources.configuration
                    assertEquals(160, cf.densityDpi)
                    assertEquals(2f, cf.fontScale, 0f)
                    assertEquals("en-US", cf.locales.toLanguageTags())
                    val night = cf.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
                    assertEquals(android.content.res.Configuration.UI_MODE_NIGHT_NO, night)
                    val blob = descendants(host).filterIsInstance<NativeMeasuredBlob>().single()
                    fun box(v: View): Rect {
                        assertTrue(v.isAttachedToWindow && v.isShown && v.alpha == 1f && v.matrix.isIdentity)
                        assertEquals(View.LAYOUT_DIRECTION_LTR, v.layoutDirection)
                        val xy = IntArray(2)
                        v.getLocationInWindow(xy)
                        return Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height)
                    }
                    fun rect(r: Rect) = org.json.JSONArray(listOf(r.left, r.top, r.right, r.bottom))
                    assertFalse(blob.isClickable)
                    val origin = box(blob)
                    assertEquals(270, blob.measuredWidth)
                    assertEquals(270, blob.measuredHeight)
                    val visibleBlob = Rect()
                    assertTrue(blob.getLocalVisibleRect(visibleBlob))
                    assertEquals(Rect(0, 0, 270, 270), visibleBlob)
                    assertEquals(270, origin.width())
                    assertEquals(270, origin.height())
                    val leaves = mutableListOf<Rect>()
                    val rows = org.json.JSONArray()
                    var clippedAny = false
                    for ((role, text) in listOf("primary" to "00:30", "secondary" to "512 KB")) {
                        val v = requireNotNull(host.findViewWithTag<android.widget.TextView>("home.$role"))
                        assertEquals(text, v.text.toString())
                        val actual = v.resources.configuration
                        assertEquals(cf.densityDpi, actual.densityDpi)
                        assertEquals(cf.fontScale, actual.fontScale, 0f)
                        assertEquals(cf.locales.toLanguageTags(), actual.locales.toLanguageTags())
                        assertEquals(night, actual.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                        assertEquals(View.LAYOUT_DIRECTION_LTR, cf.layoutDirection)
                        assertEquals(cf.layoutDirection, actual.layoutDirection)
                        assertEquals(cf.layoutDirection, v.layoutDirection)
                        val leaf = box(v).apply { offset(-origin.left, -origin.top) }
                        leaves += leaf
                        val visible = Rect()
                        if (!v.getLocalVisibleRect(visible)) visible.setEmpty()
                        visible.offset(leaf.left, leaf.top)
                        val l = requireNotNull(v.layout)
                        val x = (leaf.left + v.compoundPaddingLeft - v.scrollX).toFloat()
                        val hasLines = l.lineCount > 0
                        val baseline = if (hasLines) v.baseline else -1
                        val hasOrigin = hasLines && baseline >= 0
                        val y = if (hasOrigin) (leaf.top + baseline - l.getLineBaseline(0) - v.scrollY).toFloat() else 0f
                        // TextView also clips drawing within its compound padding, not just at ancestors.
                        val clip = Rect(leaf.left + v.compoundPaddingLeft, leaf.top + v.compoundPaddingTop,
                            leaf.right - v.compoundPaddingRight, leaf.bottom - v.compoundPaddingBottom)
                        if (!clip.intersect(visible)) clip.setEmpty()
                        var clipped = visible != leaf || !hasOrigin || l.getLineVisibleEnd(l.lineCount - 1) != text.length
                        val lines = org.json.JSONArray()
                        for (i in 0 until (if (hasOrigin) l.lineCount else 0)) {
                            val top = y + l.getLineTop(i)
                            val bottom = y + l.getLineBottom(i)
                            val left = x + l.getLineLeft(i)
                            val right = x + l.getLineRight(i)
                            val ellipsis = l.getEllipsisCount(i) != 0
                            clipped = clipped || ellipsis || top < clip.top || bottom > clip.bottom ||
                                left < clip.left || right > clip.right
                            lines.put(org.json.JSONObject().put("start", l.getLineStart(i)).put("end", l.getLineEnd(i))
                                .put("visibleEnd", l.getLineVisibleEnd(i)).put("baseline", (y + l.getLineBaseline(i)).toDouble())
                                .put("top", top.toDouble()).put("bottom", bottom.toDouble())
                                .put("left", left.toDouble()).put("right", right.toDouble()).put("ellipsized", ellipsis))
                        }
                        rows.put(org.json.JSONObject().put("role", role).put("text", text).put("leafRect", rect(leaf))
                            .put("visibleRect", rect(visible)).put("hasBaselineOrigin", hasOrigin).put("clipped", clipped).put("lines", lines))
                        clippedAny = clippedAny || clipped
                    }
                    val overlap = Rect.intersects(leaves[0], leaves[1])
                    val record = org.json.JSONObject().put("schema", "reverb.homeReadoutType.metrics.v1")
                        .put("layer", "candidate").put("build", android.os.Build.FINGERPRINT).put("api", android.os.Build.VERSION.SDK_INT)
                        .put("densityDpi", cf.densityDpi).put("fontScale", cf.fontScale.toDouble())
                        .put("localeTags", cf.locales.toLanguageTags()).put("uiMode", cf.uiMode).put("direction", "LTR")
                        .put("blobWindow", rect(origin)).put("rows", rows).put("overlap", overlap)
                    android.util.Log.i("HomeReadoutTypePair", record.toString())
                    val localized = activity.getString(R.string.buffer_filled)
                    val icon = descendants(host).filterIsInstance<android.widget.ImageView>().single {
                        it.isShown && it.contentDescription == localized
                    }
                    assertEquals(android.widget.ImageView::class.java, icon.javaClass)
                    assertEquals(android.widget.ImageView.ScaleType.FIT_CENTER, icon.scaleType)
                    val drawable = requireNotNull(icon.drawable)
                    assertTrue(drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0)
                    val tint = requireNotNull(icon.imageTintList)
                    val expectedInk = when {
                        android.os.Build.VERSION.SDK_INT >= 34 -> activity.getColor(android.R.color.system_on_primary_container_light)
                        android.os.Build.VERSION.SDK_INT >= 31 -> activity.getColor(android.R.color.system_accent1_900)
                        else -> 0xff21005d.toInt()
                    }
                    assertEquals(expectedInk, tint.getColorForState(icon.drawableState, tint.defaultColor))
                    for (role in listOf("primary", "secondary")) {
                        val text = requireNotNull(host.findViewWithTag<android.widget.TextView>("home.$role"))
                        assertEquals(expectedInk, text.currentTextColor)
                    }
                    val layers = icon.parent as ViewGroup
                    val primary = requireNotNull(host.findViewWithTag<android.widget.TextView>("home.primary"))
                    var plane: View = primary
                    while (plane.parent !== layers) plane = plane.parent as View
                    assertEquals(layers.indexOfChild(plane) + 1, layers.indexOfChild(icon))
                    val r = box(icon).apply { offset(-origin.left, -origin.top) }
                    val shown = Rect()
                    assertTrue(icon.getLocalVisibleRect(shown))
                    assertEquals(Rect(0, 0, 38, 38), shown)
                    val p = leaves[0]; val q = leaves[1]
                    val groupWidth = maxOf(38, p.width(), q.width())
                    fun half(space: Int) = (space / 2f).roundToInt()
                    val groupX = half(270 - groupWidth)
                    val groupY = half(270 - (38 + 10 + p.height() + 2 + q.height()))
                    val x = groupX + half(groupWidth - 38)
                    assertEquals(Rect(x, groupY, x + 38, groupY + 38), r)
                    assertEquals(r.bottom + 10, p.top)
                    assertEquals(p.bottom + 2, q.top)
                    assertEquals(groupX + half(groupWidth - p.width()), p.left)
                    assertEquals(groupX + half(groupWidth - q.width()), q.left)
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, icon.importantForAccessibility)
                    assertFalse(icon.isClickable || icon.isLongClickable || icon.isFocusable)
                    val node = icon.createAccessibilityNodeInfo()
                    try {
                        assertEquals(localized, node.contentDescription.toString())
                        assertFalse(node.isClickable || node.isLongClickable || node.isFocusable)
                        assertFalse(node.actionList.any { it.id in listOf(
                            android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK,
                            android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK,
                            android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS) })
                    } finally { node.recycle() }
                    assertEquals(255, drawable.alpha)
                    android.util.Log.i("HomeReadoutFilledIcon", org.json.JSONObject().put("layer", "candidate")
                        .put("viewClass", icon.javaClass.name).put("drawableClass", drawable.javaClass.name)
                        .put("iconRect", rect(r)).put("description", localized).put("tintArgb", expectedInk)
                        .put("drawableAlpha", drawable.alpha).put("leafAlpha", icon.alpha.toDouble()).toString())
                    assertFalse("Registered readout line/visibility clipping: $record", clippedAny)
                    assertFalse("Registered readout leaves overlap: $record", overlap)
                }
                // Keep the exact filled publication. Resize the attached host, not the labels or renderer.
                lateinit var retained: android.widget.ImageView
                lateinit var layers: ViewGroup
                var detachments = 0
                val watch = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {}
                    override fun onViewDetachedFromWindow(v: View) { detachments++ }
                }
                fun icon() = descendants(host).filterIsInstance<android.widget.ImageView>().single {
                    it.isShown && it.contentDescription == host.context.getString(R.string.buffer_filled)
                }
                fun localRect(v: View): Rect {
                    val blob = descendants(host).filterIsInstance<NativeMeasuredBlob>().single()
                    val xy = IntArray(2); val origin = IntArray(2)
                    v.getLocationInWindow(xy); blob.getLocationInWindow(origin)
                    return Rect(0, 0, v.width, v.height).apply { offset(xy[0] - origin[0], xy[1] - origin[1]) }
                }
                lateinit var firstIcon: Rect
                scenario.onActivity {
                    retained = icon()
                    layers = retained.parent as ViewGroup
                    firstIcon = localRect(retained)
                    assertEquals(336, host.width)
                    assertEquals(520, host.height)
                    retained.addOnAttachStateChangeListener(watch)
                    host.layoutParams = host.layoutParams.apply { width = 280 }
                }
                inst.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(280, host.width)
                    assertEquals(520, host.height)
                    val face = descendants(host).filterIsInstance<NativeMeasuredBlob>().single()
                    val cap = face.width
                    assertEquals(220, cap) // mdpi: round(.90 * (280 - 2*18)); height was not limiting at 336
                    assertEquals(cap, face.height)
                    val visible = Rect()
                    assertTrue(face.getLocalVisibleRect(visible))
                    assertEquals(Rect(0, 0, cap, cap), visible)
                    fun label(id: String, text: String): Rect {
                        val v = requireNotNull(host.findViewWithTag<android.widget.TextView>(id))
                        assertEquals(text, v.text.toString())
                        return localRect(v)
                    }
                    val p = label("home.primary", "00:30")
                    val q = label("home.secondary", "512 KB")
                    val next = localRect(icon())
                    val groupW = maxOf(p.width(), q.width(), 38)
                    val groupH = 38 + 10 + p.height() + 2 + q.height()
                    assertTrue(groupW in 38..cap && groupH in 51..cap)
                    fun half(space: Int) = (space / 2f).roundToInt()
                    val gx = half(cap - groupW)
                    val x = gx + half(groupW - 38)
                    val y = half(cap - groupH)
                    assertEquals(Rect(x, y, x + 38, y + 38), next)
                    assertTrue("Icon placement still uses prior cap", next.left < firstIcon.left)
                    assertEquals(next.bottom + 10, p.top)
                    assertEquals(p.bottom + 2, q.top)
                    assertEquals(gx + half(groupW - p.width()), p.left)
                    assertEquals(gx + half(groupW - q.width()), q.left)
                    assertSame(layers, retained.parent)
                    assertSame(retained, icon())
                    assertTrue(retained.isAttachedToWindow)
                    assertEquals(0, detachments)
                    window.present("home", filledPage.copy(homeFilledReadoutIcon = false))
                }
                inst.waitForIdleSync()
                scenario.onActivity { activity ->
                    assertNull(retained.parent)
                    assertFalse(retained.isAttachedToWindow)
                    assertEquals(1, detachments)
                    retained.removeOnAttachStateChangeListener(watch)
                    val label = activity.getString(R.string.buffer_filled)
                    assertFalse(descendants(host).filterIsInstance<android.widget.ImageView>().any {
                        it.contentDescription == label && it.isShown && it.alpha > 0f && it.width > 0 && it.height > 0
                    })
                    assertTrue(requireNotNull(host.findViewWithTag<View>("home.primary")).isShown)
                    assertTrue(descendants(host).filterIsInstance<NativeMeasuredBlob>().single().mounted)
                }
            } finally { scenario.onActivity { window.close() } }
        }
    }

    @Test fun detachedRestingBodyFollowsTargetWithoutChangingMountedHome() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var host: FrameLayout
            lateinit var binding: NativeBlobBinding
            lateinit var window: NativeReverbWindow
            fun page(body: HomeRestingBlob) = NativePage("Home", buildList {
                add(NativeItem("home.select.one", "One-shot", kind = "choice", checked = true))
                add(NativeItem("home.select.loop", "Loop", kind = "choice"))
                add(NativeItem("home.capture.one", "Capture", kind = "blob", enabled = body != HomeRestingBlob.UNKNOWN))
                if (body != HomeRestingBlob.UNKNOWN) add(NativeItem("home.primary", "00:30", kind = "text"))
                if (body == HomeRestingBlob.FILLED) add(NativeItem("home.secondary", "512 KB", kind = "text"))
                add(NativeItem("home.full.one", "Save all"))
                add(NativeItem("home.range.one", "Range"))
                add(NativeItem("home.clear.one", "Clear"))
                add(NativeItem("nav:library", "Library"))
            }, homeRestingBlob = body)
            scenario.onActivity { activity ->
                host = FrameLayout(activity)
                activity.setContentView(host)
                binding = NativeBlobBinding(activity)
                binding.source(null, null, 0L, false, true, null)
                window = NativeReverbWindow(activity, host, binding) { _, _ -> error("Unexpected action") }
                window.setDark(false)
                window.setStarted(true)
                window.present("home", page(HomeRestingBlob.ENABLED))
            }
            try {
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    fun live() = descendants(host).filterIsInstance<NativeMeasuredBlob>().single()
                    val face = live()
                    val parent = face.parent
                    val layers = parent as FrameLayout
                    val primary = requireNotNull(host.findViewWithTag<android.widget.TextView>("home.primary"))
                    val root = (primary.parent as ViewGroup).parent as ViewGroup
                    val content = root.parent as FrameLayout
                    val fields = (0 until layers.childCount).map(layers::getChildAt)
                        .filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummaryPlane>().single()
                    assertTrue(binding.ownsSavingLayers(layers, content, fields, "home.capture.one", null, true))
                    assertFalse(binding.ownsSavingLayers(layers, content, fields, "home.capture.loop", null, true))
                    fun bounds() = Rect(0, 0, face.width, face.height).also { host.offsetDescendantRectToMyCoords(face, it) }
                    val rect = bounds()
                    assertTrue(face.mounted && face.isShown && rect.width() >= 32 && rect.height() >= 32)
                    val cx = rect.centerX()
                    val cy = rect.centerY()
                    val outside = cx + rect.width() / 3
                    assertTrue(cx >= 0 && outside < host.width && cy in 0 until host.height)
                    val resting = 0xfffcfcfc.toInt()
                    val filled = app.smallthingz.nativecomponents.reverb.reverbPrimaryContainer(activity, false)
                    assertNotEquals(resting, filled)
                    val lease = NativeBlobBinding::class.java.getDeclaredField("lease").apply { isAccessible = true }
                    val poseFields = listOf("flipDegrees", "depthScale").map {
                        NativeMeasuredBlob::class.java.getDeclaredField(it).apply { isAccessible = true }
                    }
                    fun pose() = poseFields.map { it.getFloat(face).toRawBits() }
                    val before = pose()
                    assertNull(lease.get(binding))
                    var nonBody: Int? = null
                    for (body in listOf(HomeRestingBlob.UNKNOWN, HomeRestingBlob.ENABLED,
                            HomeRestingBlob.FILLED, HomeRestingBlob.UNKNOWN)) {
                        val picture = requireNotNull(window.motionPreview("home", page(body)))
                        assertEquals(host.width, picture.width)
                        assertEquals(host.height, picture.height)
                        val image = Bitmap.createBitmap(picture)
                        try {
                            val pixels = requireNotNull(image.copy(Bitmap.Config.ARGB_8888, false))
                            try {
                                assertEquals(body.name, if (body == HomeRestingBlob.FILLED) filled else resting,
                                    pixels.getPixel(cx, cy))
                                val margin = pixels.getPixel(outside, cy)
                                nonBody?.let { assertEquals(it, margin) }
                                nonBody = margin
                                if (body == HomeRestingBlob.FILLED) assertNotEquals(filled, margin)
                            } finally { pixels.recycle() }
                        } finally { image.recycle() }
                        assertSame(face, live())
                        assertSame(parent, face.parent)
                        assertTrue(face.mounted && face.isShown)
                        assertEquals(rect, bounds())
                        assertEquals(before, pose())
                        assertFalse(binding.trackingHomeSwipe)
                        assertNull(lease.get(binding))
                    }
                }
            } finally { scenario.onActivity { window.close() } }
        }
    }

    @Test fun registeredRestingEdgeWindowStrip() {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("blobRestEdgePair") == "1" && android.os.Build.VERSION.SDK_INT >= 33)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var host: FrameLayout
            lateinit var binding: NativeBlobBinding
            scenario.onActivity { activity ->
                val config = activity.resources.configuration
                assertEquals(android.content.res.Configuration.UI_MODE_NIGHT_NO,
                    config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                assertFalse(activity.window.isWideColorGamut)
                host = FrameLayout(activity).apply { setBackgroundColor(android.graphics.Color.BLACK) }
                activity.setContentView(host)
                binding = NativeBlobBinding(activity)
            }
            try {
                var enabledRed74 = -1
                for (enabled in listOf(true, false)) {
                    val committed = java.util.concurrent.CountDownLatch(1)
                    val frame = Runnable { committed.countDown() }
                    scenario.onActivity {
                        binding.source(null, null, 0L, false, enabled, null)
                        binding.mount(host, NativeItem("home.capture.one", "Capture", kind = "blob",
                            checked = false, enabled = enabled), 0, 0, 401, 401, false) { _, _ -> error("Unexpected input") }
                        host.viewTreeObserver.registerFrameCommitCallback(frame)
                        host.invalidate()
                    }
                    try {
                        assertTrue("No committed hardware frame", committed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    } finally { scenario.onActivity { host.viewTreeObserver.unregisterFrameCommitCallback(frame) } }
                    val origin = IntArray(2)
                    val copied = java.util.concurrent.CountDownLatch(1)
                    var status = android.view.PixelCopy.ERROR_UNKNOWN
                    val bmp = Bitmap.createBitmap(86, 1, Bitmap.Config.ARGB_8888)
                    // Reader keeps one reference. Once scheduled, PixelCopy keeps the other
                    // through completion, including after a timeout/interrupted wait.
                    val owners = java.util.concurrent.atomic.AtomicInteger(1)
                    fun release() { if (owners.decrementAndGet() == 0) bmp.recycle() }
                    lateinit var sampled: NativeMeasuredBlob
                    try {
                        scenario.onActivity { activity ->
                            assertEquals(1, host.childCount)
                            val blob = host.getChildAt(0) as NativeMeasuredBlob
                            sampled = blob
                            assertTrue(blob.isAttachedToWindow && blob.isShown && blob.isHardwareAccelerated)
                            assertTrue(blob.matrix.isIdentity && host.matrix.isIdentity)
                            val visible = Rect()
                            assertTrue(blob.getLocalVisibleRect(visible))
                            assertEquals(Rect(0, 0, 401, 401), visible)
                            assertEquals(401, blob.width)
                            assertEquals(401, blob.height)
                            blob.getLocationInWindow(origin)
                            val strip = Rect(200, 200, 286, 201).apply { offset(origin[0], origin[1]) }
                            owners.incrementAndGet()
                            try {
                                android.view.PixelCopy.request(activity.window, strip, bmp, {
                                    status = it
                                    release()
                                    copied.countDown()
                                }, android.os.Handler(android.os.Looper.getMainLooper()))
                            } catch (failure: Throwable) {
                                release() // request was not scheduled
                                throw failure
                            }
                        }
                        assertTrue("No PixelCopy result", copied.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        assertEquals(android.view.PixelCopy.SUCCESS, status)
                        scenario.onActivity {
                            assertSame(sampled, host.getChildAt(0))
                            assertTrue(sampled.isAttachedToWindow && sampled.isShown)
                            val after = IntArray(2)
                            sampled.getLocationInWindow(after)
                            assertArrayEquals(origin, after)
                        }
                        val strip = IntArray(86) { bmp.getPixel(it, 0) }
                        val offsets = listOf(0, 70, 72, 74, 75, 76, 77, 78, 80, 85)
                        val cf = host.resources.configuration
                        val row = org.json.JSONObject().put("schema", "reverb.blobRestEdge.windowStrip.v1")
                            .put("layer", "candidate").put("enabled", enabled).put("width", 401).put("height", 401)
                            .put("originWindow", org.json.JSONArray(origin.toList()))
                            .put("offsets", org.json.JSONArray(offsets)).put("argb", org.json.JSONArray(offsets.map { strip[it] }))
                            .put("stripArgb", org.json.JSONArray(strip.toList())).put("api", android.os.Build.VERSION.SDK_INT)
                            .put("build", android.os.Build.FINGERPRINT).put("densityDpi", cf.densityDpi)
                            .put("fontScale", cf.fontScale.toDouble()).put("localeTags", cf.locales.toLanguageTags())
                        android.util.Log.i("BlobRestEdgePair", row.toString())
                        assertTrue("Nonopaque window strip", strip.all { android.graphics.Color.alpha(it) == 255 })
                        val red74 = android.graphics.Color.red(strip[74])
                        if (enabled) enabledRed74 = red74
                        else assertTrue("Disabled rim did not recede at +74", red74 < enabledRed74)
                        assertEquals(0xfffcfcfc.toInt(), strip[0])
                        assertEquals(android.graphics.Color.BLACK, strip[85])
                        // Two distinct intermediate tones inside the rim, not one antialiased contour pixel.
                        val inner = android.graphics.Color.red(strip[if (enabled) 74 else 72])
                        val outer = android.graphics.Color.red(strip[if (enabled) 76 else 74])
                        assertTrue("Unresolved resting rim: $inner / $outer", inner in 1..251 && outer in 1 until inner)
                    } finally { release() }
                }
            } finally { scenario.onActivity { binding.unmount() } }
        }
    }

    @Test fun mountedRestingCaptureUsesThePublishedHomeMaterial() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val layer = FrameLayout(activity)
                activity.setContentView(layer)
                val binding = NativeBlobBinding(activity)
                val bitmap = Bitmap.createBitmap(128, 64, Bitmap.Config.ARGB_8888)
                val item = NativeItem("home.capture.one", "Capture", kind = "blob", checked = false)
                try {
                    for (dark in listOf(false, true)) for (filled in listOf(false, true)) {
                        binding.source(null, null, 0L, filled, true, null)
                        binding.mount(layer, item, 0, 0, 128, 64, dark) { _, _ -> fail("Unexpected capture") }
                        layer.measure(View.MeasureSpec.makeMeasureSpec(128, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(64, View.MeasureSpec.EXACTLY))
                        layer.layout(0, 0, 128, 64)
                        val blob = descendants(layer).filterIsInstance<NativeMeasuredBlob>().single()
                        assertTrue(blob.isAttachedToWindow)
                        assertEquals(128, blob.width)
                        assertEquals(64, blob.height)
                        bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
                        blob.draw(Canvas(bitmap))
                        val expected = if (filled)
                            app.smallthingz.nativecomponents.reverb.reverbPrimaryContainer(activity, dark)
                        else if (dark) 0xff111111.toInt() else 0xfffcfcfc.toInt()
                        assertEquals("dark=$dark filled=$filled", expected, bitmap.getPixel(64, 32))
                        assertEquals(android.graphics.Color.TRANSPARENT, bitmap.getPixel(0, 0))
                    }
                } finally { try { binding.unmount() } finally { bitmap.recycle() } }
            }
        }
    }

    @Test fun controllingFingerCanTransferBetweenBlobAndSwipeMargin() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val layer = FrameLayout(activity)
                activity.setContentView(layer)
                val binding = NativeBlobBinding(activity)
                try {
                    binding.mount(layer, NativeItem("home.capture.one", "Capture", kind = "blob"),
                        120, 20, 360, 220, false, Rect(0, 0, 480, 240)) { _, _ -> fail("Drag activated capture") }
                    val exactly = View.MeasureSpec.EXACTLY
                    layer.measure(View.MeasureSpec.makeMeasureSpec(480, exactly), View.MeasureSpec.makeMeasureSpec(240, exactly))
                    layer.layout(0, 0, 480, 240)
                    val blob = descendants(layer).filterIsInstance<NativeMeasuredBlob>().single()
                    val deltas = mutableListOf<Float>()
                    val ends = mutableListOf<Boolean>()
                    val move = checkNotNull(blob.onBufferDragDelta)
                    val finish = checkNotNull(blob.onBufferDragFinish)
                    blob.onBufferDragDelta = { deltas += it; move(it) }
                    blob.onBufferDragFinish = { ends += it; finish(it) }
                    val slop = ViewConfiguration.get(activity).scaledTouchSlop
                    // Transfer before slop from margin to blob, then after slop from blob to margin.
                    for (beforeSlop in listOf(true, false)) {
                        val origin = if (beforeSlop) 40f else 160f
                        val replacement = if (beforeSlop) 160f else 40f
                        val down = SystemClock.uptimeMillis()
                        fun send(action: Int, elapsed: Long, vararg contacts: Pair<Int, Float>) {
                            val props = contacts.map { (pointerId, _) -> MotionEvent.PointerProperties().apply {
                                id = pointerId
                                toolType = MotionEvent.TOOL_TYPE_FINGER
                            } }.toTypedArray()
                            val coords = contacts.map { (_, position) -> MotionEvent.PointerCoords().apply {
                                x = position
                                y = 100f
                                pressure = 1f
                            } }.toTypedArray()
                            val event = MotionEvent.obtain(down, down + elapsed, action, contacts.size,
                                props, coords, 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                            try { assertTrue(layer.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                        val first = 7 to (origin + slop + if (beforeSlop) -4f else 2f)
                        send(MotionEvent.ACTION_DOWN, 0, 7 to origin)
                        send(MotionEvent.ACTION_MOVE, 10, first)
                        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                            20, first, 19 to replacement)
                        send(MotionEvent.ACTION_POINTER_UP, 30, first, 19 to replacement)
                        val next = 19 to (replacement + if (beforeSlop) 5f else 4f)
                        send(MotionEvent.ACTION_MOVE, 40, next)
                        send(MotionEvent.ACTION_UP, 50, next)
                        assertEquals(if (beforeSlop) listOf(1f) else listOf(2f, 4f), deltas)
                        assertEquals(listOf(false), ends)
                        deltas.clear()
                        ends.clear()
                    }
                } finally { binding.unmount() }
            }
        }
    }

    @Test fun bodyMarginDragProjectsReadoutsAndGlyphsWhileActionTargetsStayStill() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var frame: FrameLayout
            lateinit var window: NativeReverbWindow
            val actions = mutableListOf<String>()
            fun awaitMeasuredButton(id: String) {
                val deadline = SystemClock.uptimeMillis() + 5000
                do {
                    var measured = false
                    scenario.onActivity {
                        val button = frame.findViewWithTag<Button>(id)
                        measured = button != null && button.width > 0 && button.height > 0 && button.hasWindowFocus()
                    }
                    if (measured) return
                    SystemClock.sleep(16)
                } while (SystemClock.uptimeMillis() < deadline)
                fail("No measured, focused window for $id")
            }
            fun page(suffix: String) = NativePage("Home", listOf(
                NativeItem("home.capture.$suffix", "Capture", kind = "blob"),
                NativeItem("home.primary", "00:30", kind = "text"),
                NativeItem("home.secondary", "512 KB", kind = "text"),
                NativeItem("home.select.one", "One-shot", kind = "choice"),
                NativeItem("home.select.loop", "Loop", kind = "choice"),
                NativeItem("home.full.$suffix", "Save all"), NativeItem("home.range.$suffix", "Range"),
                NativeItem("home.clear.$suffix", "Clear"), NativeItem("nav:library", "Library"),
            ))
            scenario.onActivity { activity ->
                frame = FrameLayout(activity)
                activity.setContentView(frame)
                val blob = NativeBlobBinding(activity)
                window = NativeReverbWindow(activity, frame, blob) { id, _ -> actions.add(id) }
                blob.bindBufferSelection(ReverbService.BufferSlot.ONE_SHOT, false)
                window.setStarted(true)
                window.present("home", page("one"))
            }
            try {
                awaitMeasuredButton("home.full.one")
                val down = SystemClock.uptimeMillis()
                var lastX = 0f
                var y = 0f
                fun touch(action: Int, atX: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, atX, y, 0)
                    try { assertTrue(frame.dispatchTouchEvent(event)) } finally { event.recycle() }
                    lastX = atX
                }
                scenario.onActivity {
                    fun view(id: String) = requireNotNull(frame.findViewWithTag<View>(id))
                    fun bounds(v: View) = Rect(0, 0, v.width, v.height).also {
                        frame.offsetDescendantRectToMyCoords(v, it)
                    }
                    val blob = checkNotNull(descendants(frame).filterIsInstance<NativeMeasuredBlob>().singleOrNull())
                    val blobRect = bounds(blob)
                    val readouts = listOf(view("home.primary"), view("home.secondary"))
                    val ids = listOf("home.full.one", "home.range.one", "home.clear.one")
                    val buttons = ids.map { view(it) as Button }
                    val stationary = buttons + listOf(view("nav:library"), view("home.select.one"), view("home.select.loop"))
                    val targets = stationary.associateWith(::bounds)
                    val originalArt = buttons.map(::foregroundPixels)
                    assertTrue(originalArt.all { pixels -> pixels.any { it ushr 24 != 0 } })
                    val gutter = (18f * frame.resources.displayMetrics.density).roundToInt()
                    val swipeWidth = frame.width - 2 * gutter
                    val x = frame.width - gutter - 1f
                    y = blobRect.exactCenterY()
                    assertTrue("Start inside the swipe body and outside the square blob", x >= blobRect.right)
                    for (v in readouts) {
                        val r = bounds(v)
                        assertEquals(blobRect.exactCenterX(), r.left + v.pivotX, 1f)
                        assertEquals(blobRect.exactCenterY(), r.top + v.pivotY, 1f)
                    }
                    val slop = ViewConfiguration.get(frame.context).scaledTouchSlop
                    touch(MotionEvent.ACTION_DOWN, x)
                    touch(MotionEvent.ACTION_MOVE, x - slop - swipeWidth * .25f)
                    for (v in readouts) {
                        assertEquals(-45f, v.rotationY, .05f)
                        assertEquals(.97f, v.scaleY, .001f)
                    }
                    for ((v, r) in targets) {
                        assertTrue(v.matrix.isIdentity)
                        assertEquals(r, bounds(v))
                    }
                    buttons.forEachIndexed { i, button ->
                        assertFalse(originalArt[i].contentEquals(foregroundPixels(button)))
                    }
                    touch(MotionEvent.ACTION_MOVE, x - slop - swipeWidth * .6f)
                    assertTrue(readouts.all { it.alpha == 0f })
                    assertTrue(buttons.all { foregroundPixels(it).all { pixel -> pixel ushr 24 == 0 } })
                    window.present("home", page("loop"))
                }
                awaitMeasuredButton("home.full.loop")
                scenario.onActivity {
                    assertTrue(requireNotNull(frame.findViewWithTag<View>("home.primary")).alpha > 0f)
                    for (id in listOf("home.full.loop", "home.range.loop", "home.clear.loop")) {
                        assertTrue(foregroundPixels(requireNotNull(frame.findViewWithTag<Button>(id))).any { it ushr 24 != 0 })
                    }
                    touch(MotionEvent.ACTION_CANCEL, lastX)
                    assertTrue(actions.isEmpty())
                }
            } finally { scenario.onActivity { window.close() } }
        }
    }

    @Test fun stationarySavedSummaryGroupsThreeVisibleLabelsAndWithdrawsWithItsPage() {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var host: FrameLayout
            lateinit var window: NativeReverbWindow
            lateinit var binding: NativeBlobBinding
            lateinit var summaryFace: ViewGroup
            lateinit var saving: app.smallthingz.nativecomponents.reverb.HomeSavingSummary
            lateinit var cancelLabel: String
            lateinit var firstSpinner: android.widget.ProgressBar
            lateinit var ordinaryCancel: Button
            val actions = mutableListOf<Pair<String, String>>()
            val labels = listOf("Voice note", "30s • 0.5 MiB", "14:37")
            val summary = app.smallthingz.nativecomponents.reverb.HomeSavedSummary(labels[0],
                app.smallthingz.nativecomponents.reverb.RecordingSummaryMetadata(labels[1], labels[2], null))
            // Presentation fixture: no recorder, receiver, save, or synthetic home.status item.
            val page = NativePage("Home", listOf(
                NativeItem("home.select.one", "One-shot", kind = "choice", checked = true),
                NativeItem("home.select.loop", "Loop", kind = "choice"),
                NativeItem("home.capture.one", "Stopped", kind = "blob", enabled = false),
                NativeItem("home.primary", "00:30", kind = "text"),
                NativeItem("home.secondary", "512 KB", kind = "text"),
                NativeItem("home.full.one", "Save all"), NativeItem("home.range.one", "Range"),
                NativeItem("home.clear.one", "Clear"), NativeItem("nav:library", "Library")),
                homeRestingBlob = HomeRestingBlob.DISABLED)
            scenario.onActivity { a ->
                host = FrameLayout(a)
                a.setContentView(host)
                binding = NativeBlobBinding(a)
                binding.source(null, null, 0L, false, false, null)
                window = NativeReverbWindow(a, host, binding) { id, value -> actions += id to value }
                window.setStarted(true)
                saving = app.smallthingz.nativecomponents.reverb.HomeSavingSummary(
                    a.getString(R.string.saving), a.getString(R.string.app_name), a.getString(R.string.in_progress))
                cancelLabel = a.getString(R.string.common_cancel)
                window.present("home", page.copy(homeCaptureSummary = saving))
            }
            try {
                val inst = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                inst.waitForIdleSync()
                fun currentFields(): app.smallthingz.nativecomponents.reverb.RecordingSummaryPlane {
                    val blob = descendants(host).filterIsInstance<NativeMeasuredBlob>().single()
                    assertTrue(blob.mounted && blob.isAttachedToWindow)
                    assertEquals("Stopped", blob.contentDescription.toString())
                    val layers = blob.parent as FrameLayout
                    val fields = (0 until layers.childCount).map(layers::getChildAt)
                        .filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummaryPlane>().single()
                    val label = requireNotNull(host.findViewWithTag<android.widget.TextView>("home.primary"))
                    val content = generateSequence(label as View) { it.parent as? View }
                        .single { it.parent === layers }
                    val blobAt = layers.indexOfChild(blob)
                    val contentAt = layers.indexOfChild(content)
                    assertTrue(blobAt >= 0 && blobAt < contentAt && contentAt < layers.indexOfChild(fields))
                    // The optional swipe surface is untagged. Read its exact owner reference;
                    // do not mistake an arbitrary child at index 1 for the surface or fields.
                    val swipe = NativeBlobBinding::class.java.getDeclaredField("swipeSurface").let {
                        it.isAccessible = true
                        it.get(binding) as View?
                    }
                    if (swipe != null) {
                        assertSame(layers, swipe.parent)
                        assertTrue(layers.indexOfChild(swipe) in (blobAt + 1) until contentAt)
                    }
                    return fields
                }
                fun savingSpinner(): android.widget.ProgressBar {
                    val fields = currentFields()
                    val bar = descendants(fields).filterIsInstance<android.widget.ProgressBar>().single()
                    val card = generateSequence(bar as View) { it.parent as? View }.single { it.parent === fields }
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, card.accessibilityLiveRegion)
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, card.importantForAccessibility)
                    assertFalse(card.isClickable || card.isLongClickable)
                    assertFalse(descendants(card).any { it is Button || it is android.widget.ImageView })
                    val paragraphs = descendants(card).filterIsInstance<android.widget.TextView>().filter { it.isShown }.toList()
                    assertEquals(listOf(saving.title, saving.appName), paragraphs.map { it.text.toString() })
                    paragraphs.forEach { v ->
                        assertTrue(v.isAttachedToWindow && v.width > 0 && v.height > 0)
                        val n = v.createAccessibilityNodeInfo()
                        try {
                            assertEquals(v.text.toString(), n.text?.toString())
                            assertTrue(androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(n).isScreenReaderFocusable)
                            assertFalse(n.isClickable)
                        } finally { n.recycle() }
                    }
                    assertTrue(bar.isAttachedToWindow && bar.isShown && bar.isIndeterminate)
                    val diameter = (22 * bar.resources.displayMetrics.density).roundToInt()
                    assertEquals(diameter, bar.width)
                    assertEquals(diameter, bar.height)
                    val node = bar.createAccessibilityNodeInfo()
                    try {
                        val compat = androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node)
                        assertTrue(compat.isScreenReaderFocusable)
                        assertEquals(saving.inProgress, compat.stateDescription?.toString())
                        assertNull(node.rangeInfo)
                        assertFalse(node.isClickable || node.isLongClickable)
                        assertFalse(node.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK ||
                            it.id == android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id })
                    } finally { node.recycle() }
                    assertFalse(descendants(host).filterIsInstance<Button>().any { it.text.toString() == cancelLabel })
                    return bar
                }
                scenario.onActivity {
                    firstSpinner = savingSpinner()
                    // The real producer keeps typed Saving data alongside the stock action pair.
                    window.present("home", page.copy(homeCaptureSummary = saving, items = page.items + listOf(
                        NativeItem("home.status", saving.title, kind = "text"), NativeItem("export.cancel", cancelLabel))))
                }
                inst.waitForIdleSync()
                scenario.onActivity {
                    assertFalse(firstSpinner.isAttachedToWindow)
                    assertFalse(descendants(currentFields()).any { it is android.widget.ProgressBar })
                    val status = requireNotNull(host.findViewWithTag<android.widget.TextView>("home.status"))
                    assertTrue(status.isShown)
                    assertEquals(saving.title, status.text.toString())
                    ordinaryCancel = descendants(host).filterIsInstance<Button>().single { it.text.toString() == cancelLabel }
                    assertTrue(ordinaryCancel.isShown && ordinaryCancel.isEnabled && ordinaryCancel.isClickable)
                    assertEquals("export.cancel", ordinaryCancel.tag)
                    assertTrue(actions.isEmpty())
                    assertTrue(ordinaryCancel.performClick())
                    assertEquals(listOf("export.cancel" to ""), actions)
                    window.present("home", page.copy(homeCaptureSummary = saving))
                }
                inst.waitForIdleSync()
                scenario.onActivity {
                    firstSpinner = savingSpinner()
                    assertFalse(ordinaryCancel.isAttachedToWindow && ordinaryCancel.isShown &&
                        ordinaryCancel.text.toString() == cancelLabel)
                    // Retire the enabled, callback-proven object, not a previously disabled control.
                    ordinaryCancel.performClick()
                    assertEquals(listOf("export.cancel" to ""), actions)
                    window.present("home", page.copy(homeCaptureSummary = saving, items = page.items + listOf(
                        NativeItem("home.status", saving.title, kind = "text"),
                        NativeItem("export.cancel", cancelLabel, enabled = false))))
                }
                inst.waitForIdleSync()
                scenario.onActivity {
                    assertFalse(firstSpinner.isAttachedToWindow)
                    assertFalse(descendants(currentFields()).any { it is android.widget.ProgressBar })
                    assertTrue(requireNotNull(host.findViewWithTag<android.widget.TextView>("home.status")).isShown)
                    val disabled = requireNotNull(host.findViewWithTag<Button>("export.cancel"))
                    assertTrue(disabled.isShown)
                    assertFalse(disabled.isEnabled)
                    // performClick enters the listener path; this is not touch/AT delivery evidence.
                    disabled.performClick()
                    assertEquals(listOf("export.cancel" to ""), actions)
                    window.present("home", page.copy(homeCaptureSummary = saving))
                }
                inst.waitForIdleSync()
                scenario.onActivity {
                    firstSpinner = savingSpinner()
                    assertEquals(listOf("export.cancel" to ""), actions)
                    window.present("home", page.copy(homeCaptureSummary = summary))
                }
                inst.waitForIdleSync()
                scenario.onActivity {
                    assertFalse(firstSpinner.isAttachedToWindow)
                    assertFalse(descendants(currentFields()).any { it is android.widget.ProgressBar })
                    summaryFace = descendants(host)
                        .filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>()
                        .single { it.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE }
                    val fields = currentFields()
                    assertSame(fields, summaryFace.parent)
                    val layers = fields.parent as FrameLayout
                    val viewport = layers.parent as ViewGroup
                    assertSame(layers, viewport.getChildAt(0))
                    assertSame(host, viewport.parent)
                    assertEquals(0, viewport.scrollX)
                    assertEquals(0, viewport.scrollY)
                    fun screenBounds(v: View): Rect {
                        val xy = IntArray(2).also(v::getLocationOnScreen)
                        return Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height)
                    }
                    val safe = screenBounds(viewport).apply {
                        left += viewport.paddingLeft; right -= viewport.paddingRight
                        top += viewport.paddingTop; bottom -= viewport.paddingBottom
                    }
                    val actual = screenBounds(summaryFace)
                    val density = viewport.resources.displayMetrics.density
                    val side = (18 * density).roundToInt()
                    val bottomInset = (142 * density).roundToInt()
                    assertTrue(actual.width() > 0 && actual.height() > 0 && safe.contains(actual))
                    assertTrue(actual.left >= safe.left + side && actual.right <= safe.right - side)
                    assertTrue(kotlin.math.abs((actual.left - safe.left) - (safe.right - actual.right)) <= 1)
                    assertEquals(safe.bottom - bottomInset, actual.bottom)
                    val visibleFace = Rect()
                    assertTrue(summaryFace.getLocalVisibleRect(visibleFace))
                    assertEquals(Rect(0, 0, actual.width(), actual.height()), visibleFace)
                    assertEquals(3, summaryFace.childCount)
                    labels.forEachIndexed { index, text ->
                        val leaf = summaryFace.getChildAt(index) as android.widget.TextView
                        assertEquals(text, leaf.text.toString())
                        val visible = Rect()
                        assertTrue(leaf.isShown && leaf.width > 0 && leaf.height > 0 && leaf.getLocalVisibleRect(visible))
                        assertEquals(Rect(0, 0, leaf.width, leaf.height), visible)
                        assertFalse(leaf.isClickable || leaf.isLongClickable)
                    }
                    val node = summaryFace.createAccessibilityNodeInfo()
                    try {
                        assertEquals(View::class.java.name, node.className.toString())
                        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, node.liveRegion)
                        assertTrue(androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).isScreenReaderFocusable)
                        assertNull(node.text)
                        assertNull(node.contentDescription)
                        assertFalse(node.isClickable || node.isLongClickable || node.isCheckable)
                        assertFalse(node.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK ||
                            it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK })
                    } finally { node.recycle() }
                    window.present("home", page) // identical ordinary items; only the rich receipt is withdrawn
                }
                inst.waitForIdleSync()
                scenario.onActivity {
                    val fields = currentFields()
                    assertEquals(-1, fields.indexOfChild(summaryFace))
                    assertFalse(summaryFace.isAttachedToWindow)
                    assertFalse(descendants(host).any { it is android.widget.TextView && it.text.toString() in labels })
                    assertEquals(listOf("export.cancel" to ""), actions)
                }
            } finally { scenario.onActivity { window.close() } }
            scenario.onActivity { assertEquals(listOf("export.cancel" to ""), actions) }
        }
    }

    @Test fun savedFaceDrawsRoundedFinalRimAtFractionalDensity() {
        val inst = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        inst.runOnMainSync {
            val base = inst.targetContext
            val config = android.content.res.Configuration(base.resources.configuration).apply { densityDpi = 240 }
            val context = android.view.ContextThemeWrapper(base.createConfigurationContext(config),
                android.R.style.Theme_Material_Light_NoActionBar)
            val fields = FrameLayout(context)
            assertEquals(1.5f, fields.resources.displayMetrics.density, 0f)
            val data = app.smallthingz.nativecomponents.reverb.HomeSavedSummary("Voice note",
                app.smallthingz.nativecomponents.reverb.RecordingSummaryMetadata("30s • 0.5 MiB", "14:37", null))
            val owner = app.smallthingz.nativecomponents.reverb.NativeHomeSavedSummary(context,
                R.drawable.reverb_icon_audio_file, R.drawable.reverb_icon_play) { reverbTypography }
            data class Round(val rect: android.graphics.RectF, val rx: Float, val ry: Float,
                             val style: android.graphics.Paint.Style, val stroke: Float)
            fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
            fun probe(inert: Boolean, cap: Int) {
                val h = 213 + cap // 142dp reserved by the real owner at 240dpi
                owner.place(fields, data, 360, h, 0, false, false, inert)
                fields.measure(exact(360), exact(h))
                fields.layout(0, 0, 360, h)
                assertEquals(1, fields.childCount)
                val face = fields.getChildAt(0) as app.smallthingz.nativecomponents.reverb.RecordingSummary
                assertEquals(3, face.childCount)
                if (cap <= 4) assertEquals(cap, face.height) else assertTrue(face.height >= 48)
                assertTrue(face.width > 48)
                val bitmap = Bitmap.createBitmap(face.width, face.height, Bitmap.Config.ARGB_8888)
                try {
                    var finalContour: Round? = null
                    val canvas = object : Canvas(bitmap) {
                        override fun drawRoundRect(l: Float, t: Float, r: Float, b: Float,
                                                   rx: Float, ry: Float, paint: android.graphics.Paint) {
                            finalContour = Round(android.graphics.RectF(l,t,r,b), rx, ry, paint.style, paint.strokeWidth)
                            super.drawRoundRect(l,t,r,b,rx,ry,paint)
                        }
                        override fun drawPath(path: android.graphics.Path, paint: android.graphics.Paint) {
                            finalContour = null // A later joined rim path must not pass on the earlier body fill.
                            super.drawPath(path, paint)
                        }
                    }
                    face.draw(canvas)
                    val rim = requireNotNull(finalContour) { "Final contour was not a round rect (cap=$cap)" }
                    val w = face.width.toFloat()
                    val height = face.height.toFloat()
                    if (cap == 3) {
                        assertEquals(android.graphics.Paint.Style.FILL, rim.style)
                        assertEquals(android.graphics.RectF(0f,0f,w,3f), rim.rect)
                        assertEquals(1.5f, rim.rx, 0f)
                    } else {
                        assertEquals(android.graphics.Paint.Style.STROKE, rim.style)
                        assertEquals(2f, rim.stroke, 0f)
                        assertEquals(android.graphics.RectF(1f,1f,w-1f,height-1f), rim.rect)
                        assertEquals(if (cap == 4) 1f else 23f, rim.rx, 0f)
                    }
                    assertEquals(rim.rx, rim.ry, 0f)
                } finally { bitmap.recycle() }
            }
            try {
                for (inert in listOf(false, true)) {
                    probe(inert, 160)
                    probe(inert, 3)
                    probe(inert, 4)
                }
            } finally { owner.clear() }
        }
    }

    @Test fun detachedSavingAccessoryMeasuresAndCommitsOnlyItsCurrentReceipt() {
        val inst = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        inst.runOnMainSync {
            val base = inst.targetContext
            val cfg = android.content.res.Configuration(base.resources.configuration).apply {
                densityDpi = 160
                fontScale = 1f
            }
            val ctx = android.view.ContextThemeWrapper(base.createConfigurationContext(cfg),
                android.R.style.Theme_Material_Light_NoActionBar)
            val layers = FrameLayout(ctx)
            val content = FrameLayout(ctx)
            layers.addView(content)
            val owner = app.smallthingz.nativecomponents.reverb.NativeHomeSavedSummary(ctx,
                R.drawable.reverb_icon_audio_file, R.drawable.reverb_icon_play) { reverbTypography }
            val data = app.smallthingz.nativecomponents.reverb.HomeSavingSummary("Saving", "Reverb", "In progress")
            fun arrange(w: Int, h: Int) {
                fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
                layers.measure(exact(w), exact(h))
                layers.layout(0, 0, w, h)
            }
            val bodyTop = 40
            try {
                for (rtl in listOf(false, true)) {
                    layers.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                    // At mdpi both 18px outer margins leave a 142px card:
                    // 72 leading + 8 gap + 48 target + 14 end leaves no text column.
                    arrange(178, 482)
                    assertNull(owner.prepareAccessory(layers, content, data, 178, 482, bodyTop,
                        dark = false, rtl = rtl, inert = false))
                    assertEquals(1, layers.childCount)
                    assertSame(content, layers.getChildAt(0))
                    // An inset body with only 38px left is not an authorized 48px slot.
                    arrange(320, 244)
                    assertNull(owner.prepareAccessory(layers, content, data, 320, 244, bodyTop,
                        dark = false, rtl = rtl, inert = false))
                    assertSame(content, layers.getChildAt(0))
                    assertEquals(1, layers.childCount)
                    // At 254px the actual trailing cap reaches 48px exactly.
                    for (h in listOf(482, 254)) {
                        val w = 320
                        arrange(w, h)
                        fun prepare() = owner.prepareAccessory(layers, content, data, w, h, bodyTop,
                            dark = false, rtl = rtl, inert = false)
                        val obsolete = requireNotNull(prepare())
                        val r = requireNotNull(prepare())
                        assertEquals(1, layers.childCount) // detached measurement did not publish a face
                        assertTrue(owner.commitBelow(r, layers, content, data, w, h, bodyTop, false, rtl, false))
                        arrange(w, h)
                        val face = layers.getChildAt(layers.indexOfChild(content) - 1) as
                            app.smallthingz.nativecomponents.reverb.RecordingSummary
                        val card = Rect(face.left, face.top, face.right, face.bottom)
                        assertEquals(card, Rect(r.cardLeft, r.cardTop, r.cardRight, r.cardBottom))
                        assertEquals(18, card.left)
                        assertEquals(w - 18, card.right)
                        assertEquals(h - 142, card.bottom)
                        assertTrue(card.top >= bodyTop)
                        val slot = Rect(r.cancelLeft, r.cancelTop, r.cancelRight, r.cancelBottom)
                        assertTrue(card.contains(slot))
                        assertEquals(48, slot.width())
                        assertEquals(48, slot.height())
                        if (rtl) assertEquals(card.left + 14, slot.left)
                        else assertEquals(card.right - 14, slot.right)
                        assertTrue(kotlin.math.abs((slot.top - card.top) - (card.bottom - slot.bottom)) <= 1)
                        val spinner = descendants(face).filterIsInstance<android.widget.ProgressBar>().single()
                        assertTrue(spinner.isIndeterminate && spinner.width > 0 && spinner.height > 0)
                        fun rect(v: View) = Rect(0, 0, v.width, v.height).also { layers.offsetDescendantRectToMyCoords(v, it) }
                        val texts = descendants(face).filterIsInstance<android.widget.TextView>()
                            .filter { it.visibility == View.VISIBLE }.toList()
                        assertEquals(listOf(data.title, data.appName), texts.map { it.text.toString() })
                        for (v in texts) {
                            assertTrue(v.measuredWidth > 0 && v.measuredHeight > 0)
                            val b = rect(v)
                            assertTrue(b.width() > 0 && b.height() > 0)
                            if (rtl) assertTrue(b.left >= slot.right + 8) else assertTrue(b.right <= slot.left - 8)
                        }
                        assertFalse(Rect.intersects(rect(spinner), slot))
                        assertFalse(descendants(face).any { it is Button })
                        // A later denial/withdraw of an obsolete receipt cannot retire the replacement.
                        owner.withdrawAccessory(obsolete)
                        assertFalse(owner.commitBelow(obsolete, layers, content, data, w, h, bodyTop, false, rtl, false))
                        assertSame(face, layers.getChildAt(layers.indexOfChild(content) - 1))
                        owner.withdrawAccessory(r)
                        assertNull(face.parent)
                        assertEquals(1, layers.childCount)
                    }
                }
                arrange(320, 182)
                assertNull(owner.prepareAccessory(layers, content, data, 320, 182, bodyTop,
                    dark = false, rtl = false, inert = false)) // no height beyond the reserved 142px
                assertSame(content, layers.getChildAt(0))
                assertEquals(1, layers.childCount)
            } finally { owner.clear() }
        }
    }

    private fun descendants(v: View): Sequence<View> = sequence {
        yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(descendants(v.getChildAt(i)))
    }

    private fun foregroundPixels(button: Button): IntArray {
        val bitmap = Bitmap.createBitmap(button.width, button.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            button.draw(canvas) // Let the Button lay out its actual foreground.
            bitmap.eraseColor(0)
            checkNotNull(button.foreground).draw(canvas)
            return IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally { bitmap.recycle() }
    }
}
