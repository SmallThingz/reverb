package app.smallthingz.reverb

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import app.smallthingz.reverb.nativeui.writeReverbGrain
import smallthingz.ui.graphics.NOISE_TILE_SIZE
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.graphics.NoiseTexture
import smallthingz.ui.graphics.installNoiseBitmapWriter

/** Times a fresh shared generation, including scheduling, allocation and publication, in an idle test process. */
class DebugGrainInstrumentation : Instrumentation() {
    private val requiredNativeWriter: (Bitmap) -> Boolean = { bitmap ->
        check(writeReverbGrain(bitmap)) { "Native writer declined the default tile" }
        true
    }

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    private fun generate(native: Boolean): Pair<Long, BitmapShader> {
        runOnMainSync {
            NoiseTexture.releaseUiResources()
            installNoiseBitmapWriter(if (native) requiredNativeWriter else null)
        }
        val start = SystemClock.elapsedRealtimeNanos()
        NoiseTexture.prepare()
        while (SystemClock.elapsedRealtimeNanos() - start < 10_000_000_000L) {
            val shader = NoiseTexture.shader(NoiseDrawable.SEED_BACKGROUND)
            if (shader != null) return (SystemClock.elapsedRealtimeNanos() - start) to shader
            Thread.sleep(1)
        }
        error("Tile generation failed or timed out (native=$native)")
    }

    private fun raster(shader: BitmapShader): IntArray {
        val side = NOISE_TILE_SIZE + 1 // include both REPEAT seams
        val image = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        return try {
            Canvas(image).drawPaint(Paint().apply { this.shader = shader })
            IntArray(side * side).also { image.getPixels(it, 0, side, 0, 0, side, side) }
        } finally {
            image.recycle()
        }
    }

    override fun onStart() {
        val result = Bundle()
        val status = try {
            val wrongSize = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            try {
                check(!writeReverbGrain(wrongSize) && wrongSize.getPixel(0, 0) == 0)
            } finally {
                wrongSize.recycle()
            }
            val straight = Bitmap.createBitmap(NOISE_TILE_SIZE, NOISE_TILE_SIZE, Bitmap.Config.ARGB_8888)
            try {
                straight.setPremultiplied(false)
                check(!writeReverbGrain(straight) && straight.getPixel(0, 0) == 0)
            } finally {
                straight.recycle()
            }
            check(raster(generate(false).second).contentEquals(raster(generate(true).second))) {
                "Native and default Android shader pixels differ"
            }
            val kotlinNs = LongArray(9)
            val nativeNs = LongArray(9)
            for (i in kotlinNs.indices) {
                for (native in listOf(i % 2 != 0, i % 2 == 0)) {
                    (if (native) nativeNs else kotlinNs)[i] = generate(native).first
                }
            }
            result.putLongArray("kotlinGenerationNs", kotlinNs)
            result.putLongArray("nativeGenerationNs", nativeNs)
            result.putDouble("medianPairedNativeOverKotlin",
                kotlinNs.indices.map { nativeNs[it].toDouble() / kotlinNs[it] }.sorted()[4])
            Activity.RESULT_OK
        } catch (e: Exception) {
            result.putString("error", e.stackTraceToString())
            Activity.RESULT_CANCELED
        } finally {
            runOnMainSync {
                installNoiseBitmapWriter(null)
                NoiseTexture.releaseUiResources()
            }
        }
        finish(status, result)
    }
}
