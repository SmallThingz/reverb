// Generated from app/src/main/icon.svg by scripts/generate_brand_assets.py.
package app.smallthingz.reverb

import androidx.core.graphics.PathParser

internal object ReverbBrandStrokes {
    const val intrinsicDp = 108f
    const val viewport = 512f
    const val originX = 28.5f
    const val strokeWidth = 26f

    class Layer(val offset: Float, val opacity: Float, val color: Int)
    val layers = listOf(
        Layer(56f, 0.16f, R.color.reverb_brand_accent),
        Layer(28f, 0.34f, R.color.reverb_brand_accent),
        Layer(0f, 1f, R.color.reverb_brand_main),
    )
    val paths = listOf(
        requireNotNull(PathParser.createPathFromPathData("M127.686 358 L156.357 154 L222.357 154 C272.357 154 301.859 186 295.676 230 C289.492 274 250.995 306 200.995 306 L134.995 306")),
        requireNotNull(PathParser.createPathFromPathData("M196.995 306 L281.686 358")),
    )
}
