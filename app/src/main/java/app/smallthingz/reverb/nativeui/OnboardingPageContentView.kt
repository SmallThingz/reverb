package app.smallthingz.reverb.nativeui

import smallthingz.ui.reverb.onboarding.ReverbOnboardingPageLayout
import smallthingz.ui.scroll.NativeVerticalNestedHost
import smallthingz.ui.scroll.NativeVerticalScrollState
import smallthingz.ui.text.view.NativeSourceAccessibilityNode
import android.content.Context
import android.view.View
import android.view.KeyEvent
import smallthingz.ui.runtime.MonotonicFrameClock
import kotlinx.coroutines.CoroutineScope
import smallthingz.ui.text.font.FontFamily
import smallthingz.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.DEFAULT_FLAC_COMPRESSION
import app.smallthingz.reverb.LibraryRouter
import smallthingz.ui.input.phase.NativeDragPointerChange
import smallthingz.ui.input.phase.NativeViewPhasePointerNode
import app.smallthingz.reverb.SilenceGateConfig

internal data class OnboardingPageContentState(
    val permissions: OnboardingPermissionStatus,
    val oneShotEnabled: Boolean,
    val loopingEnabled: Boolean,
    val outputCompression: Boolean,
    val skipSilence: Boolean,
    val compressionAvailable: Boolean,
    val silenceValid: Boolean,
    /** Visual enabled state; predictive preview retains these exact colors/switch states. */
    val controlsEnabled: Boolean,
    /** False only for Finish/predictive preview, never merely because the pager is moving. */
    val interactionEnabled: Boolean,
    val compressionLevel: Int = DEFAULT_FLAC_COMPRESSION,
    val silenceState: SettingsSilenceState? = null,
) {
    fun facts() = permissions.permissionFacts() or (if (oneShotEnabled) 4096 else 0) or
        (if (loopingEnabled) 8192 else 0) or (if (outputCompression) 1 shl 14 else 0) or
        (if (skipSilence) 1 shl 15 else 0) or (if (compressionAvailable) 1 shl 16 else 0) or
        (if (silenceValid) 1 shl 17 else 0) or (if (controlsEnabled) 1 shl 18 else 0) or
        (if (interactionEnabled) 1 shl 19 else 0) or (if (silenceState?.enabled != false) 1 shl 20 else 0)

    fun changesFrom(old: OnboardingPageContentState): Int {
        var changes = if (old.compressionLevel != compressionLevel) 1 shl 22 else 0
        if (old.silenceState != silenceState) {
            changes = changes or (1 shl 23)
            if (old.silenceState?.calibrationProgress != null && silenceState?.calibrationProgress != null &&
                old.silenceState.sameEditor(silenceState)) changes = changes or (1 shl 24)
        }
        return changes
    }

    private fun SettingsSilenceState.sameEditor(other: SettingsSilenceState) =
        config == other.config && enabled == other.enabled && maximumHz == other.maximumHz &&
            sampledPeaks == other.sampledPeaks && calibrationAllowed == other.calibrationAllowed &&
            calibrating == other.calibrating && holdingCalibration == other.holdingCalibration &&
            calibrationError == other.calibrationError && calibrationUnavailableReason == other.calibrationUnavailableReason
}

internal data class OnboardingPageActions(
    val requestPermission: (OnboardingPermission) -> Unit,
    val oneShotChanged: (Boolean) -> Unit,
    val loopingChanged: (Boolean) -> Unit,
    val compressionChanged: (Boolean) -> Unit,
    val skipSilenceChanged: (Boolean) -> Unit,
    /** -1 means no settled visible page, including swipe, predictive Back and detach. */
    val pageChanged: (Int) -> Unit = {},
    val compressionLevelChanged: (Int) -> Unit = {},
    val silenceActions: SettingsSilenceActions? = null,
)

/**
 * One stable released page body. The owner retains one instance/scroll position per page and owns
 * pager/footer/permission launchers, drafts and Finish. No production Activity route is changed.
 * The outer screen supplies its existing safe-area and24/20dp padding, not this body.
 *
 * Typography/Density/resolver are immutable configuration inputs. Recreate with new inputs on
 * configuration replacement and restore the externally saved vertical scroll position.
 */
internal class OnboardingPageContentView(
    context: Context,
    page: Int,
    typography: OnboardingPageTypography,
    density: Density,
    resolver: FontFamily.Resolver,
    initialState: OnboardingPageContentState,
    initialPalette: ReverbPalette,
    scrollState: NativeVerticalScrollState,
    scrollFrames: MonotonicFrameClock,
    scrollScope: CoroutineScope,
    scrollNested: NativeVerticalNestedHost,
    initialPlan: Int = (LibraryRouter.firstRunPages(0, initialState.facts() or (1 shl 21)) ushr (page * 8)) and 255,
    inputRoot: () -> View? = { null },
    parentInterested: (NativeDragPointerChange) -> Boolean = { false },
) : ReverbOnboardingPageLayout(context, page, typography, density, resolver, initialPalette,
    scrollState, scrollFrames, scrollScope, scrollNested, inputRoot), AutoCloseable {
    private var boundPalette = initialPalette
    private var closed = false
    private var pageInteractionAllowed = true
    private var owner: ActionOwner? = null
    private var textAccessibility: NativePageTextAccessibilityOwner? = null
    private var environment = ReverbViewEnvironment(density, resolver, initialPalette)
    private val silenceCallbacks = createSilenceCallbacks()
    private var pagePlan = initialPlan
    private val compression = if (page == 2)
        SettingsOutputCompressionView(context, compressionState(initialState, pagePlan), environment, inputRoot,
            scrollScope, parentInterested,
            { checked -> activate { it.compressionChanged(checked) } },
            { level -> activate { it.compressionLevelChanged(level) } }) else null
    private val silence = if (page == 2)
        SettingsSilenceView(context, silenceState(initialState, pagePlan), environment, inputRoot,
            scrollScope, silenceCallbacks) else null
    init {
        onToggleOneShot = { activate { it.oneShotChanged(pagePlan and 32 != 0) } }
        onToggleLooping = { activate { it.loopingChanged(pagePlan and 64 != 0) } }
        if (page == 2) installAudioRows(checkNotNull(compression), checkNotNull(silence))
        bind(initialState, initialPalette, pagePlan)
    }

    /** Current-owner callbacks only; no page-body callback persists or starts capture itself. */
    fun connect(lifecycleOwner: LifecycleOwner, actions: OnboardingPageActions) {
        owner?.let(::releaseOwner)
        val connected = ActionOwner(lifecycleOwner, actions)
        connected.permissionLease = connectPermission(lifecycleOwner) { permission ->
            if (owner === connected) currentActions()?.requestPermission?.invoke(permission)
        }
        connected.observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) releaseOwner(connected)
        }
        owner = connected
        lifecycleOwner.lifecycle.addObserver(connected.observer)
    }

    fun bind(next: OnboardingPageContentState, palette: ReverbPalette, plan: Int) {
        val paletteChanged = boundPalette !== palette
        if (paletteChanged) {
            boundPalette = palette
            environment = environment.withPalette(palette)
        }
        pagePlan = plan
        if (plan and 1 != 0) {
            viewport.interactionEnabled = next.interactionEnabled
            updateAudioExposure()
            bindPageAppearance(palette, next.permissions, next.oneShotEnabled, next.loopingEnabled,
                next.controlsEnabled, next.interactionEnabled, next.compressionAvailable, next.silenceValid)
        }
        if (plan and 2 != 0) compression?.bind(compressionState(next, plan), environment)
        if (plan and 4 != 0) silence?.bind(silenceState(next, plan), environment, silenceCallbacks)
        if (plan and 16 != 0) cancelInputs()
        if (plan and 8 != 0) textAccessibility?.refresh()
    }

    /** Window-owned cursor/float geometry; retained across page detach and refreshed only as needed. */
    fun bindTextAccessibility(
        window: NativeWindowTextAccessibilityOwner,
        sourceNode: ((View) -> NativeSourceAccessibilityNode)? = null,
        sourceExposure: (View) -> Boolean,
    ) {
        textAccessibility?.close()
        textAccessibility = window.bindPage(this, viewport, sourceNode, sourceExposure)
    }

    fun verticalScrollPosition(): Int = viewport.saveScrollPosition()
    fun maximumVerticalScrollPosition(): Int = viewport.state.maxValue
    val acceptsPointerInput: Boolean get() = pagePlan and 128 != 0 && pageInteractionAllowed

    fun pageInteractionAllowed(allowed: Boolean) {
        if (pageInteractionAllowed == allowed) return
        pageInteractionAllowed = allowed
        updateAudioExposure()
        if (allowed) textAccessibility?.refresh()
        if (!allowed) cancelInputs()
    }

    private fun updateAudioExposure() = setAudioSectionExposed(viewport.interactionEnabled && pageInteractionAllowed)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // The pager can retain a focused page after it leaves placement. Its editor must not
        // consume keyboard input or mutate the draft while another page is displayed.
        if (!acceptsPointerInput) return false
        return super.dispatchKeyEvent(event)
    }

    fun pointerNodes(view: View): List<NativeViewPhasePointerNode> {
        compression?.currentSlider?.let { if (it.pointerView === view) return it.pointerNodes }
        silence?.calibrationPointerNode?.let { if (it.view === view) return listOf(it) }
        return emptyList()
    }

    private fun compressionState(value: OnboardingPageContentState, plan: Int) =
        SettingsOutputCompressionState(value.outputCompression, value.compressionLevel, plan and 32 != 0)

    private fun silenceState(value: OnboardingPageContentState, plan: Int): SettingsSilenceState {
        val enabled = plan and 64 != 0
        val source = value.silenceState ?: return SettingsSilenceState(SilenceGateConfig(enabled = value.skipSilence), enabled)
        return if (source.enabled == enabled) source else source.copy(enabled = enabled)
    }

    private fun createSilenceCallbacks() = object : SettingsSilenceActions {
        override fun configChanged(config: SilenceGateConfig) {
            currentActions()?.let { actions ->
                actions.silenceActions?.configChanged(config) ?: actions.skipSilenceChanged(config.enabled)
            }
        }
        override fun calibrate() { currentActions()?.silenceActions?.calibrate() }
        override fun beginHeld(): Boolean = currentActions()?.silenceActions?.beginHeld() == true
        override fun completeTap() { currentActions()?.silenceActions?.completeTap() }
        override fun finishHeld() { currentActions()?.silenceActions?.finishHeld() }
        // Cancellation must reach the owner after visibility/interaction eligibility was revoked.
        override fun cancel() { owner?.actions?.silenceActions?.cancel() }
    }

    private fun currentActions(): OnboardingPageActions? = owner?.actions?.takeIf {
        !closed && isAttachedToWindow && acceptsPointerInput
    }

    private fun activate(action: (OnboardingPageActions) -> Unit) {
        currentActions()?.let(action)
    }
    private fun cancelInputs() {
        cancelPageInput()
        compression?.cancelPendingInputEvents()
        silence?.cancelPendingInputEvents()
        compression?.currentSlider?.pointerNodes?.forEach { it.cancel() }
        silence?.calibrationPointerNode?.cancel()
    }
    private fun releaseOwner(expected: ActionOwner) {
        if (owner !== expected) return
        owner = null
        if (page == 2) expected.actions.silenceActions?.cancel()
        expected.lifecycleOwner.lifecycle.removeObserver(expected.observer)
        expected.permissionLease?.close()
        cancelInputs()
    }
    override fun onDetachedFromWindow() {
        cancelInputs()
        super.onDetachedFromWindow()
    }
    override fun close() {
        if (closed) return
        closed = true
        try { owner?.let(::releaseOwner) } finally {
            textAccessibility?.close()
            textAccessibility = null
            cancelInputs()
            compression?.close()
            silence?.close()
        }
    }
    private class ActionOwner(val lifecycleOwner: LifecycleOwner, val actions: OnboardingPageActions) {
        lateinit var observer: LifecycleEventObserver
        var permissionLease: AutoCloseable? = null
    }
}
