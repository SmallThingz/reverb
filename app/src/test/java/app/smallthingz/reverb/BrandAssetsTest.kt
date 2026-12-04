package app.smallthingz.reverb

import java.io.File
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class BrandAssetsTest {
    private val root = listOf(File(".."), File(".")).first { File(it, "app/src/main/icon.svg").isFile }
    private val android = "http://schemas.android.com/apk/res/android"
    private fun file(path: String) = File(root, path)
    private fun document(path: String): Element = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(file(path)).documentElement
    private fun Element.nodes(tag: String): List<Element> = getElementsByTagName(tag).let { nodes ->
        List(nodes.length) { nodes.item(it) as Element }
    }
    private fun Element.a(name: String) = getAttributeNS(android, name)
    private fun Element.namedGroup(name: String) = nodes("group").single { it.a("name") == name }
    private val svg get() = document("app/src/main/icon.svg")
    private fun vector(name: String) = document("app/src/main/res/drawable/$name.xml")
    private fun animator(name: String) = document("app/src/main/res/animator/reverb_splash_$name.xml")

    @Test fun nativeVariantsUseTheSameSvgPathsAndOpticalAnchor() {
        val source = svg
        val paths = source.nodes("path").associate { it.getAttribute("id") to it.getAttribute("d") }
        assertEquals(setOf("body", "leg"), paths.keys)
        val anchor = source.nodes("g").single { it.getAttribute("id") == "mark" }
        val translation = Regex("translate\\(([-\\d.]+) ([-\\d.]+)\\)")
            .matchEntire(anchor.getAttribute("transform"))!!.groupValues
        val glyph = source.nodes("g").single { it.getAttribute("id") == "r" }
        val uses = source.nodes("use")
        assertEquals(3, uses.size)
        for (name in listOf("ic_launcher_foreground", "ic_launcher_monochrome", "reverb_splash_vector")) {
            val drawable = vector(name)
            assertEquals("512", drawable.a("viewportWidth"))
            assertEquals("512", drawable.a("viewportHeight"))
            val mark = drawable.namedGroup("mark_root")
            assertEquals(translation[1], mark.a("translateX"))
            assertEquals(translation[2], mark.a("translateY"))
            assertEquals(6, drawable.nodes("path").size)
            for (use in uses) {
                assertEquals("#r", use.getAttribute("href"))
                val layer = use.getAttribute("id")
                val group = drawable.namedGroup(if (layer == "main") "main_r" else "${layer}_echo")
                val expectedX = if (name == "reverb_splash_vector" && layer == "far") {
                    uses.single { it.getAttribute("id") == "near" }.getAttribute("x")
                } else use.getAttribute("x")
                assertEquals(expectedX, group.a("translateX"))
                for (path in group.nodes("path")) {
                    assertEquals(paths[path.a("name").substringAfter('_')], path.a("pathData"))
                    assertEquals(glyph.getAttribute("stroke-width"), path.a("strokeWidth"))
                    assertEquals(glyph.getAttribute("stroke-linecap"), path.a("strokeLineCap"))
                    assertEquals(glyph.getAttribute("stroke-linejoin"), path.a("strokeLineJoin"))
                    val alpha = if (name == "reverb_splash_vector" && layer != "main") "0" else use.getAttribute("stroke-opacity")
                    assertEquals(alpha, path.a("strokeAlpha"))
                }
            }
        }
    }

    @Test fun splashNeverMovesThePrimaryRAndFinishesAtTheSameEchoGeometry() {
        val targets = vector("reverb_splash_animated_icon").nodes("target")
        assertEquals(setOf("far_echo", "near_body", "near_leg", "far_body", "far_leg"),
            targets.map { it.a("name") }.toSet())
        assertEquals("0", vector("reverb_splash_vector").namedGroup("main_r").a("translateX"))
        val uses = svg.nodes("use").associateBy { it.getAttribute("id") }
        assertEquals(uses.getValue("far").getAttribute("x"), animator("far_translate").a("valueTo"))
        for (layer in listOf("far", "near")) {
            assertEquals(uses.getValue(layer).getAttribute("stroke-opacity"), animator("${layer}_alpha").a("valueTo"))
        }
        assertFalse(file("app/src/main/res/animator/reverb_splash_main_translate.xml").exists())
    }

    @Test fun launcherAndMonochromeUseTheCanonicalBounds() {
        for (qualifier in listOf("v26", "v33")) {
            for (name in listOf("ic_launcher", "ic_launcher_round")) {
                val adaptive = document("app/src/main/res/mipmap-anydpi-$qualifier/$name.xml")
                assertEquals("@drawable/ic_launcher_background", adaptive.nodes("background").single().a("drawable"))
                assertEquals("@drawable/ic_launcher_foreground_inset", adaptive.nodes("foreground").single().a("drawable"))
                if (qualifier == "v33") assertEquals("@drawable/ic_launcher_monochrome_inset", adaptive.nodes("monochrome").single().a("drawable"))
            }
        }
        for (name in listOf("foreground", "monochrome")) {
            val inset = vector("ic_launcher_${name}_inset")
            assertEquals("@drawable/ic_launcher_$name", inset.a("drawable"))
            for (edge in listOf("Left", "Top", "Right", "Bottom")) assertEquals("0dp", inset.a("inset$edge"))
        }
    }

    @Test fun generatedRuntimeAssetsMatchSvgAndComponentMaterialWithoutStoreRenderer() {
        val process = ProcessBuilder("python3", "scripts/generate_brand_assets.py", "--check", "--android-only")
            .directory(root).redirectErrorStream(true).start()
        val completed = process.waitFor(30, TimeUnit.SECONDS)
        if (!completed) process.destroyForcibly()
        assertTrue("Brand verification timed out", completed)
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.exitValue())
    }

    @Test fun launcherAndSplashUseTheQualifiedDarkPlateAndContrastingSplashInk() {
        fun colors(directory: String, filename: String) =
            document("app/src/main/res/$directory/$filename.xml").nodes("color")
                .associate { it.getAttribute("name") to it.textContent.trim() }
        val base = colors("values", "colors")
        for (role in listOf("background", "main", "accent")) {
            assertEquals("@color/reverb_brand_$role", base["launcher_$role"])
        }
        val android31 = colors("values-v31", "colors")
        assertEquals("@android:color/system_neutral2_100", android31["reverb_brand_main"])
        assertEquals("@android:color/system_accent1_200", android31["reverb_brand_accent"])
        val android34 = colors("values-v34", "colors")
        assertEquals("@android:color/system_on_surface_dark", android34["reverb_brand_main"])
        assertEquals("@android:color/system_primary_dark", android34["reverb_brand_accent"])
        val day = colors("values", "reverb_splash_colors")
        val night = colors("values-night", "reverb_splash_colors")
        assertEquals("@color/reverb_window_light", day["reverb_splash_background"])
        assertEquals("@color/reverb_brand_background", day["reverb_splash_compat_main"])
        assertEquals("@color/reverb_window_dark", night["reverb_splash_background"])
        assertEquals("@color/reverb_brand_main", night["reverb_splash_compat_main"])
    }

    @Test fun launcherAppliesGrainOpacityOnceToTheRawNativeTile() {
        assertEquals("@drawable/reverb_brand_plate", vector("ic_launcher_background").nodes("item").single().a("drawable"))
        val layers = vector("reverb_brand_plate").nodes("item")
        assertEquals(2, layers.size)
        assertEquals("@color/reverb_brand_background", layers[0].a("drawable"))
        val bitmap = layers[1].nodes("bitmap").single()
        assertEquals("@drawable/reverb_brand_grain_tile", bitmap.a("src"))
        assertEquals("repeat", bitmap.a("tileMode"))
        assertEquals("false", bitmap.a("filter"))
        assertEquals("0.5", bitmap.a("alpha"))

        val tile = ImageIO.read(file("app/src/main/res/drawable-nodpi/reverb_brand_grain_tile.png"))
        assertEquals(64, tile.width)
        assertEquals(64, tile.height)
        val pixels = tile.getRGB(0, 0, tile.width, tile.height, null, 0, tile.width)
        assertEquals(setOf(0x000000, 0xffffff), pixels.map { it and 0xffffff }.toSet())
        assertEquals((5..17).toSet(), pixels.map { it ushr 24 }.toSet())
    }

    @Test fun storeIconBalancesTheCompleteMarkWithCircularClearance() {
        val image = ImageIO.read(file("fastlane/metadata/android/en-US/images/icon.png"))
        assertEquals(512, image.width)
        assertEquals(512, image.height)
        fun luminance(color: Int): Double = .2126 * ((color ushr 16) and 255) +
            .7152 * ((color ushr 8) and 255) + .0722 * (color and 255)

        val background = luminance(image.getRGB(256, 80))
        var left = 512; var right = 0; var top = 512; var bottom = 0
        var primaryCount = 0
        var mass = 0.0; var xSum = 0.0; var ySum = 0.0
        var radiusSquared = 0.0
        for (y in 0 until 512) for (x in 0 until 512) {
            val color = image.getRGB(x, y)
            if (color ushr 24 != 255) continue
            val contrast = abs(luminance(color) - background)
            if (contrast < 1) continue
            if (((color ushr 16) and 255) > 200 && ((color ushr 8) and 255) > 200 && (color and 255) > 200) {
                primaryCount++
            }
            left = minOf(left, x); right = maxOf(right, x)
            top = minOf(top, y); bottom = maxOf(bottom, y)
            mass += contrast; xSum += (x + 0.5) * contrast; ySum += (y + 0.5) * contrast
            val dx = x + 0.5 - 256; val dy = y + 0.5 - 256
            radiusSquared = maxOf(radiusSquared, dx * dx + dy * dy)
        }
        assertTrue(primaryCount > 10_000)
        // Contrast mass leans left while the two echoes still give the full outline a rightward reach.
        assertTrue("Full-mark visual mass lost its slight left bias", xSum / mass in 243.0..251.0)
        assertTrue("Full bounds should retain both echoes", abs((left + right + 1) * 0.5 - 268.5) <= 2)
        assertTrue(abs((top + bottom + 1) * 0.5 - 256) <= 2)
        assertTrue(abs(ySum / mass - 256) <= 4)
        // AdaptiveIconDrawable shows the inner 72 of 108dp in each dimension.
        val circularMaskRadius = 512.0 / 3
        assertTrue("A stroke extends beyond the circular adaptive mask", radiusSquared < circularMaskRadius * circularMaskRadius)
    }
}
