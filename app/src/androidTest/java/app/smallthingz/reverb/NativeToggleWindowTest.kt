package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SwitchMarkInspection
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Canvas
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckedTextView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class NativeToggleWindowTest {
    private fun rows(view: View): Sequence<CheckedTextView> = sequence {
        if (view is CheckedTextView) yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(rows(view.getChildAt(index)))
    }

    @Test fun rustRendererBindsPaletteAndOnlyCurrentOwnerCanAdmitChanges() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var frame: FrameLayout
        lateinit var window: NativeReverbWindow
        var opened: NativeReverbWindow? = null
        val actions = mutableListOf<Pair<String, String>>()
        fun present(checked: Boolean, enabled: Boolean) {
            window.present("settings", NativePage("Settings", listOf(
                NativeItem("automatic", "Automatic start", "Recording", "toggle", enabled, checked))))
        }
        fun row() = rows(frame).single()
        try {
            runOnDeviceMain {
                frame = FrameLayout(activity)
                activity.setContentView(frame)
                window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { id, value ->
                    actions.add(id to value)
                }
                opened = window
                window.setDark(false)
                window.setStarted(true)
                present(true, true)
            }
            instrumentation.waitForIdleSync()
            for (dark in listOf(false, true)) {
                runOnDeviceMain {
                    window.setDark(dark)
                    present(true, true)
                }
                instrumentation.waitForIdleSync()
                runOnDeviceMain {
                    val row = row()
                    val node = row.createAccessibilityNodeInfo()
                    assertEquals("android.widget.Switch", node.className)
                    assertEquals("Automatic start\nRecording", node.text.toString())
                    assertTrue(node.isCheckable && node.isChecked)
                    val mark = requireNotNull(row.checkMarkDrawable)
                    val density = row.resources.displayMetrics.density
                    val width = mark.intrinsicWidth
                    val height = mark.intrinsicHeight
                    assertEquals((52 * density).roundToInt(), width)
                    assertEquals((32 * density).roundToInt(), height)
                    assertEquals((24 * density).toInt(), SwitchMarkInspection.diameter(mark))
                    val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    try {
                        mark.setBounds(0, 0, width, height)
                        mark.draw(Canvas(image))
                        val primary = when {
                            Build.VERSION.SDK_INT >= 34 -> context.getColor(if (dark)
                                android.R.color.system_primary_dark else android.R.color.system_primary_light)
                            Build.VERSION.SDK_INT >= 31 -> context.getColor(if (dark)
                                android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
                            dark -> 0xffd0bcff.toInt()
                            else -> 0xff6750a4.toInt()
                        }
                        val trackX = (8 * density).roundToInt()
                        val x = if (row.layoutDirection == View.LAYOUT_DIRECTION_RTL) width - 1 - trackX else trackX
                        val reference = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        try {
                            val tile = requireNotNull(ReverbMaterialBinding.cachedGrain())
                            val grain = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                                shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                                alpha = if (dark) 128 else 51
                            }
                            reference.eraseColor(primary)
                            Canvas(reference).drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(),
                                height / 2f, height / 2f, grain)
                            assertEquals(reference.getPixel(x, height / 2), image.getPixel(x, height / 2))
                        } finally { reference.recycle() }
                    } finally { image.recycle() }
                }
            }
            runOnDeviceMain {
                val active = row()
                assertTrue(active.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(listOf("automatic" to "false"), actions)
                assertTrue(active.isChecked)
                present(false, false)
                assertFalse(row().isChecked)
                row().isEnabled = true
                row().performClick()
                assertEquals(1, actions.size)
                present(false, true)
                assertTrue(row().performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals("automatic" to "true", actions.last())
                val retired = row()
                window.setStarted(false)
                retired.performClick()
                assertFalse(retired.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(2, actions.size)
            }
        } finally {
            runOnDeviceMain {
                try { opened?.close() } finally { activity.finish() }
            }
        }
    }
}
