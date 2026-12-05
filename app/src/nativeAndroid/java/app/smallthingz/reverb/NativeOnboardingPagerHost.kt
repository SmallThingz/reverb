package app.smallthingz.reverb

import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import app.smallthingz.reverb.nativeui.NativeOnboardingFooter
import kotlin.math.roundToInt

internal class NativeOnboardingPagerHost(
    context: Context,
    private val isCurrentMount: (NativeOnboardingPagerHost) -> Boolean,
    private val open: (FrameLayout, FrameLayout, FrameLayout) -> Long,
    private val paint: (Long, NativePage, Int, Int, NativeWindowActionFocus, (Int) -> Int) -> IntArray,
    private val dark: Boolean = false,
    private val closeScene: (Long) -> Unit,
    private val action: (String, String) -> Unit,
) : LinearLayout(context), NativeOnboardingBackViewport {
    val pager = NativeOnboardingPagerViewport(context)
    private val footer = NativeOnboardingFooter(context, dark) { id ->
        if (model?.footer?.any { it.id == id && it.enabled } == true) action(id, "")
    }
    private var model: NativeOnboardingPagerModel? = null
    private var closed = false
    private val bodies = mutableListOf<Body>()
    private var lifecycle: Lifecycle? = null
    private val slotLifecycle = LifecycleEventObserver { _, _ -> refreshSlotInput() }

    private var previewLayers: NativeOnboardingPreviewLayers? = null

    // A phase is an identity token. Remember admission while any sender can still replay it.
    private val admittedPhases = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<NativeOnboardingBackPhase, Boolean>())
    private var backPhase: NativeOnboardingBackPhase? = null

    override fun prepareBack(source: Int): Boolean {
        if (closed) return false
        val publication = model ?: return false
        if (!isCurrentMount(this) || backPhase != null || source != pager.settledPage || source <= 0) return false
        val prior = bodies.getOrNull(source - 1) ?: return false
        val current = bodies.getOrNull(source) ?: return false
        return prior.preparePlacement() && current.preparePlacement() && model === publication &&
            prior.isPlaced() && current.isPlaced() && isCurrentMount(this)
    }

    override fun showBackPhase(phase: NativeOnboardingBackPhase, progress: Float): Boolean {
        if (!isCurrentMount(this) || model == null || !isAttachedToWindow || !isShown || !hasWindowFocus() ||
            windowVisibility != VISIBLE || pager.width <= 0 || pager.height <= 0 || !progress.isFinite()) return false
        val active = backPhase
        if (active != null && active !== phase) return false
        if (active == null) {
            if (phase in admittedPhases || phase.previous != phase.source - 1 || !prepareBack(phase.source)) return false
            val previous = bodies.getOrNull(phase.previous) ?: return false
            val preview = previous.viewport
            val foreground = bodies.getOrNull(phase.source)?.viewport ?: return false
            if (!admittedPhases.add(phase)) return false
            pager.startBackPlacement(phase.source)
            backPhase = phase
            bodies.forEach { it.bindSlotInput() }
            previewLayers = NativeOnboardingPreviewLayers(preview, pager, foreground)
            previous.bindPreviewText()
            preview.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        val layers = previewLayers ?: return false
        val p = progress.coerceIn(0f, 1f)
        val direction = if (phase.edge == androidx.activity.BackEventCompat.EDGE_RIGHT) -1f else 1f
        layers.foreground.translationX = direction * pager.width * p
        layers.foreground.alpha = 1f - .05f * p
        layers.preview.translationX = -direction * pager.width * .08f * (1f - p)
        layers.preview.scaleX = .97f + .03f * p
        layers.preview.scaleY = layers.preview.scaleX
        layers.preview.alpha = (1.45f * p).coerceIn(0f, 1f)
        return true
    }

    override fun endBackPhase(phase: NativeOnboardingBackPhase, page: Int) {
        if (backPhase !== phase) return
        val layers = previewLayers ?: return
        backPhase = null
        previewLayers = null
        layers.foreground.alpha = 1f
        layers.preview.alpha = 1f
        layers.preview.scaleX = 1f
        layers.preview.scaleY = 1f
        pager.endBackPlacement(page)
    }

    private fun clearBackPreview() {
        backPhase?.let { endBackPhase(it, it.source) }
    }

    override fun onDetachedFromWindow() {
        lifecycle?.removeObserver(slotLifecycle)
        lifecycle = null
        clearBackPreview()
        bodies.forEach { it.bindSlotInput(attached = false) }
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lifecycle = findViewTreeLifecycleOwner()?.lifecycle
        lifecycle?.addObserver(slotLifecycle)
        refreshSlotInput()
    }

    init {
        orientation = VERTICAL
        addView(pager, LayoutParams(-1, 0, 1f))
        addView(footer, footerLayoutParams())
    }

    private fun footerLayoutParams() = LayoutParams(-1, -2).apply {
        // The window has already applied system, cutout and IME insets.
        val density = resources.displayMetrics.density
        val side = (24 * density).roundToInt()
        setMargins(side, 0, side, (20 * density).roundToInt())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        footer.layoutParams = footerLayoutParams()
    }

    private inner class Body(val index: Int) {
        val viewport: ScrollView = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY &&
                    MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                    // Install the real children before ScrollView measures its content.
                    paintPage(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec), measuring = true)
                }
                val revision = sceneRevision
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                measuredRevision = revision
            }

            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                placedRevision = measuredRevision
                if (matchesViewport()) restorePosition() else retryAfterLayout()
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                requestLayout()
            }

            override fun onDetachedFromWindow() {
                placedRevision = -1
                super.onDetachedFromWindow()
            }
        }
        val layers = FrameLayout(context)
        private val content = FrameLayout(context)
        private val fields = FrameLayout(context)
        private val previewText = NativeOnboardingPreviewText {
            previewLayers?.takeIf { it.preview === viewport && viewport.parent === pager && viewport.isAttachedToWindow }
        }
        private val keys = NativeWindowActionFocus()
        private val slots = NativeOnboardingBodySlots(fields, dark, ::ownsSlotInput, action)
        private val handle: Long
        private var rendered: NativePage? = null
        private var renderWidth = 0
        private var renderHeight = 0
        private var renderDirection = -1
        private var restore: Int? = null
        private var sceneRevision = 0L
        private var measuredRevision = -1L
        private var placedRevision = -1L
        private var painting = false
        private var retired = false
        private val retry = Runnable { if (ownsBody() && viewport.isAttachedToWindow) render() }
        private val compression = if (index == 2) NativeCompressionExpansion(viewport) {
            rendered = null
            render()
        } else null
        private val compressionHeight: (Int) -> Int = { natural ->
            if (backPhase != null) compression?.previewHeight(natural) ?: natural
            else compression?.height(natural) ?: natural
        }

        init {
            viewport.tag = "onboarding.page.$index"
            viewport.isFillViewport = true
            layers.addView(content, FrameLayout.LayoutParams(-1, -2))
            layers.addView(fields, FrameLayout.LayoutParams(-1, -1))
            viewport.addView(layers)
            handle = open(content, layers, fields)
            viewport.setOnScrollChangeListener { _: View, _: Int, y: Int, _: Int, _: Int ->
                if (ownsBody() && restore == null) model?.onVertical?.invoke(index, y)
            }
        }

        fun bind(y: Int) {
            val publication = model ?: return
            val page = publication.pages[index]
            compression?.bind(page, "compression")
            slots.retain(compression?.visualPage(page) ?: page)
            bindSlotInput()
            if (!ownsBody() || model !== publication) return
            restore = y.takeIf { restore != null || it != viewport.scrollY }
            render()
        }

        private fun exposesSlotPage() = lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true &&
            backPhase == null && model?.targetPage == null && index == pager.settledPage &&
            pager.exposesSettledPage && isCurrentMount(this@NativeOnboardingPagerHost)

        private fun ownsSlotInput() = ownsBody() && model?.enabled == true && pager.admitsActions && exposesSlotPage()

        fun bindSlotInput(attached: Boolean = true) = slots.bindInput(model?.clearanceSession,
            compression?.targetVisible == true, attached, settledReadOnly = model?.visible == true && exposesSlotPage())

        fun bindPreviewText() = previewText.bind(content)

        private fun ownsBody() = !closed && !retired && model != null && bodies.getOrNull(index) === this &&
            viewport.parent === pager

        private fun matchesViewport(): Boolean {
            val actual = model?.pages?.getOrNull(index) ?: return false
            return rendered == (compression?.visualPage(actual) ?: actual) && renderWidth == viewport.width &&
                renderHeight == viewport.height && renderDirection == layoutDirection
        }

        fun isPlaced() = ownsBody() && !painting && viewport.isAttachedToWindow &&
            viewport.isLaidOut && viewport.width > 0 && viewport.height > 0 &&
            placedRevision == sceneRevision && matchesViewport() && restore == null &&
            !viewport.isLayoutRequested && !layers.isLayoutRequested

        fun preparePlacement(): Boolean {
            if (isPlaced()) return true
            if (!ownsBody() || painting || viewport.isInLayout || !viewport.isAttachedToWindow ||
                viewport.width <= 0 || viewport.height <= 0 || viewport.width != pager.width ||
                viewport.height != pager.height) return false
            // A same-turn rebind or reattach can precede the next traversal. Finish only
            // this participating body in the rectangle the pager actually allocated to it.
            viewport.forceLayout()
            viewport.measure(View.MeasureSpec.makeMeasureSpec(viewport.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(viewport.height, View.MeasureSpec.EXACTLY))
            if (!ownsBody() || !viewport.isAttachedToWindow) return false
            viewport.layout(viewport.left, viewport.top, viewport.right, viewport.bottom)
            return isPlaced()
        }

        private fun retryAfterLayout() {
            if (ownsBody() && viewport.isAttachedToWindow) {
                viewport.removeCallbacks(retry)
                viewport.post(retry)
            }
        }

        private fun render() {
            if (!ownsBody() || !viewport.isAttachedToWindow) return
            if (viewport.isInLayout || painting) {
                retryAfterLayout()
                return
            }
            viewport.removeCallbacks(retry)
            paintPage(viewport.width, viewport.height, measuring = false)
            if (ownsBody() && restore != null) {
                if (!viewport.isLayoutRequested && !layers.isLayoutRequested && placedRevision == sceneRevision) {
                    restorePosition()
                } else {
                    viewport.requestLayout()
                }
            }
        }

        private fun paintPage(w: Int, h: Int, measuring: Boolean) {
            if (!ownsBody() || painting || !viewport.isAttachedToWindow) return
            val publication = requireNotNull(model)
            val actual = publication.pages[index]
            val page = compression?.visualPage(actual) ?: actual
            if (w <= 0 || h <= 0) {
                slots.clear()
                rendered = null
                return
            }
            if (rendered == page && renderWidth == w && renderHeight == h && renderDirection == layoutDirection) return
            fun current() = ownsBody() && model === publication && viewport.isAttachedToWindow
            painting = true
            rendered = null
            sceneRevision++
            try {
                keys.begin(viewport.findFocus())
                val geometry = try { paint(handle, page, w, h, keys, compressionHeight) }
                    finally { if (current()) keys.end() }
                // keys.end may request focus and synchronously replace the owner.
                if (!current()) return
                slots.place(page, geometry, compression?.alpha ?: 1f)
                if (!current()) return
                if (previewLayers?.preview === viewport) bindPreviewText()
                if (!current()) return
                val height = geometry[0]
                if (layers.layoutParams.height != height) layers.layoutParams = layers.layoutParams.apply { this.height = height }
                if (!current()) return
                rendered = page
                renderWidth = w
                renderHeight = h
                renderDirection = layoutDirection
                bindSlotInput()
                if (current() && !measuring) viewport.requestLayout()
            } finally {
                painting = false
                if (retired) releaseScene() else if (!current()) retryAfterLayout()
            }
        }

        private fun restorePosition() {
            val y = restore ?: return
            if (!ownsBody() || painting || !viewport.isAttachedToWindow || placedRevision != sceneRevision ||
                !matchesViewport()) return
            val publication = model ?: return
            viewport.scrollTo(0, y)
            if (ownsBody() && model === publication && restore == y) {
                restore = null
                publication.onVertical(index, viewport.scrollY)
            }
        }

        fun retire() {
            if (retired) return
            retired = true
            restore = null
            viewport.removeCallbacks(retry)
            if (previewLayers?.preview === viewport || previewLayers?.foreground === viewport) clearBackPreview()
            compression?.close()
            if (!painting) releaseScene()
        }

        private fun releaseScene() {
            slots.clear()
            keys.clear()
            closeScene(handle)
        }
    }

    fun bind(next: NativeOnboardingPagerModel) {
        if (closed) return
        val previousPages = model?.pages
        model = next
        backPhase?.let { phase ->
            if (previousPages?.getOrNull(phase.source) != next.pages.getOrNull(phase.source) ||
                previousPages?.getOrNull(phase.previous) != next.pages.getOrNull(phase.previous)) clearBackPreview()
        }
        if (model !== next) return
        while (bodies.size < next.pages.size) {
            val body = Body(bodies.size)
            if (model !== next) {
                body.retire()
                return
            }
            bodies.add(body)
            pager.addView(body.viewport)
            if (model !== next) return
        }
        while (bodies.size > next.pages.size) {
            val body = bodies.removeAt(bodies.lastIndex)
            pager.removeView(body.viewport)
            body.retire()
            if (model !== next) return
        }
        for (i in next.pages.indices) {
            bodies[i].bind(next.vertical.getOrElse(i) { 0 })
            if (model !== next) return
        }
        footer.bind(next.footer, next.settledPage, next.pages.size)
        if (model !== next) return
        pager.bind(next.copy(onPosition = { page, offset, moving, visible ->
            bodies.forEach { it.bindSlotInput() }
            next.onPosition(page, offset, moving, visible)
        }))
        if (model === next) refreshSlotInput()
    }

    fun refreshSlotInput() = bodies.forEach { it.bindSlotInput() }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        refreshSlotInput()
    }

    fun admitsAction(id: String): Boolean {
        val current = model ?: return false
        if (!pager.admitsActions || current.targetPage != null) return false
        val body = current.pages.getOrNull(pager.settledPage) ?: return false
        return (body.items.any { it.id == id && it.enabled } || current.footer.any { it.id == id && it.enabled })
    }

    fun retire() {
        if (closed) return
        closed = true
        clearBackPreview()
        model = null
        footer.retire()
        pager.retire()
        bodies.forEach { it.retire() }
    }
}
