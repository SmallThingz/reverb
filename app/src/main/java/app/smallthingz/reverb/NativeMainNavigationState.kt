package app.smallthingz.reverb

import smallthingz.ui.reverb.ReverbMainFeedbackLayer

/** Exactly the five released rememberSaveable fields; motion/selection/retention stay transient. */
internal data class NativeMainSavedNavigation(
    val showSettings: Boolean = false,
    val settingsBufferTargetCode: Int = -1,
    val showAboutDialog: Boolean = false,
    val showIncidents: Boolean = false,
    val showLibrary: Boolean = false,
)

internal enum class NativeMainPanel { SETTINGS, LIBRARY }

internal typealias NativeMainFeedbackPlacement = smallthingz.ui.reverb.ReverbMainFeedbackPlacement

/** No Android references cross the boundary. See reverb_ui::layers. */
@JvmInline internal value class MainLayerPlan(val bits: Long) {
    val toolbar get() = bits and 1L != 0L
    val aboveHome get() = bits and 2L != 0L
    val paint get() = (bits ushr 18).toInt() and 0x3ffff
    val input get() = (bits ushr 36).toInt()
    fun placement() = NativeMainFeedbackPlacement(
        bits and 16L != 0L,
        when ((bits.toInt() ushr 2) and 3) {
            1 -> ReverbMainFeedbackLayer.LIBRARY
            2 -> ReverbMainFeedbackLayer.INCIDENTS
            else -> ReverbMainFeedbackLayer.SCREEN
        },
        (bits.toInt() ushr 13) and 31, (bits.toInt() ushr 6) and 127, bits and 32L != 0L,
    )
}

/** A visual reveal does not admit keyboard, pointer or accessibility input. */
@JvmInline internal value class MainSurfacePlan(val bits: Int) {
    val admission get() = bits and 255
    val home get() = bits and 1 != 0
    val settings get() = bits and 2 != 0
    val library get() = bits and 4 != 0
    val toolbar get() = bits and 8 != 0
    val settingsShown get() = bits and 16 != 0
    val libraryShown get() = bits and 32 != 0
    val mountSettings get() = bits and 256 != 0
    val mountLibrary get() = bits and 512 != 0
    val saveFeedback get() = bits and 1024 != 0
}

// Wire flags and events in reverb_ui::main_screen. Never saved as a packed word.
private const val SETTINGS = 1
private const val LIBRARY = 2
private const val INCIDENTS = 4
private const val ABOUT = 8
private const val INCIDENT_MOTION = 16
private const val SELECTING = 32
private const val EXPANDED = 64
private const val UNDO = 128
private const val DRAG_SETTINGS = 256
private const val DRAG_LIBRARY = 512
private const val OVERLAY = 1024
private const val SETTINGS_ACTIVE = 2048
private const val INCIDENTS_BACK = 4096
private const val LIBRARY_ACTIVE = 8192
private const val LIBRARY_BACK = 16384
private const val HOME = 32768
private const val DELIVERY = 65536

private const val SAVED_RECORDING = 1001
private const val LIBRARY_SETTINGS = 1002
private const val LIBRARY_INCIDENTS = 1003
private const val START = 1004
private const val END = 1005
private const val CANCEL = 1006

/** Android retains one Rust-produced snapshot plus live, frame-local animation state. */
internal class NativeMainNavigationState(restored: NativeMainSavedNavigation = NativeMainSavedNavigation()) {
    private var state = LibraryRouter.navigate(
        ((if (restored.showSettings) SETTINGS else 0) or (if (restored.showLibrary) LIBRARY else 0) or
            (if (restored.showIncidents) INCIDENTS else 0) or (if (restored.showAboutDialog) ABOUT else 0)).toLong(),
        0, restored.settingsBufferTargetCode, 0f, 0f)

    private fun has(flag: Int) = state.toInt() and flag != 0
    private fun send(event: Int, target: Int = -1, a: Float = 0f, b: Float = 0f) {
        state = LibraryRouter.navigate(state, event, target, a, b)
    }
    private fun bind(flag: Int, enabled: Boolean) {
        if (has(flag) != enabled) send(if (enabled) flag else -flag)
    }

    val showSettings get() = has(SETTINGS)
    val settingsBufferTargetCode get() = (state shr 32).toInt()
    val showAboutDialog get() = has(ABOUT)
    val showIncidents get() = has(INCIDENTS)
    val showLibrary get() = has(LIBRARY)
    var librarySelectionActive: Boolean
        get() = has(SELECTING)
        set(value) = bind(SELECTING, value)
    var libraryExpandedRecordingActive: Boolean
        get() = has(EXPANDED)
        set(value) = bind(EXPANDED, value)
    var libraryUndoVisible: Boolean
        get() = has(UNDO)
        set(value) = bind(UNDO, value)
    val dragTarget: NativeMainPanel? get() = when {
        has(DRAG_SETTINGS) -> NativeMainPanel.SETTINGS
        has(DRAG_LIBRARY) -> NativeMainPanel.LIBRARY
        else -> null
    }
    var settingsDragProgress = 0f
        private set
    var libraryDragProgress = 0f
        private set

    val incidentsOverlayVisible get() = has(OVERLAY)
    val settingsBackEnabled get() = has(SETTINGS_ACTIVE)
    val incidentsBackEnabled get() = has(INCIDENTS_BACK)
    val libraryBackEnabled get() = has(LIBRARY_BACK)
    val homeGesturesEnabled get() = has(HOME)
    val homeVisualizerVisible get() = has(HOME)
    val libraryActive get() = has(LIBRARY_ACTIVE)
    val settingsPanelActive get() = has(SETTINGS_ACTIVE)

    fun save() = NativeMainSavedNavigation(showSettings, settingsBufferTargetCode, showAboutDialog, showIncidents, showLibrary)
    fun openSettings(bufferTargetCode: Int = -1) = send(SETTINGS, bufferTargetCode)
    fun closeSettings() = send(-SETTINGS)
    fun openLibrary() = send(LIBRARY)
    fun openSavedRecordingLibrary() = send(SAVED_RECORDING)
    fun closeLibrary() = send(-LIBRARY)
    fun openSettingsFromLibrary() = send(LIBRARY_SETTINGS)
    fun openIncidents() = send(INCIDENTS)
    fun openIncidentsFromLibrary() = send(LIBRARY_INCIDENTS)
    fun closeIncidents() = send(-INCIDENTS)
    fun openAbout() = send(ABOUT)
    fun closeAbout() = send(-ABOUT)
    fun bindIncidentsOverlayVisibility(visible: Boolean) = bind(INCIDENT_MOTION, visible)

    /** Return target so the corresponding retained Back owner calls beginForwardMotion. */
    fun beginVerticalReveal(startY: Float, height: Float,
        currentSettingsProgress: Float = 0f, currentLibraryProgress: Float = 0f): NativeMainPanel? {
        send(START, a = startY, b = height)
        settingsDragProgress = if (has(DRAG_SETTINGS)) currentSettingsProgress.coerceIn(0f, 1f) else 0f
        libraryDragProgress = if (has(DRAG_LIBRARY)) currentLibraryProgress.coerceIn(0f, 1f) else 0f
        return dragTarget
    }

    fun verticalRevealDelta(amount: Float, height: Float) {
        when (dragTarget) {
            NativeMainPanel.SETTINGS -> settingsDragProgress =
                panelRevealProgress(settingsDragProgress * height + amount, height)
            NativeMainPanel.LIBRARY -> libraryDragProgress =
                panelRevealProgress(libraryDragProgress * height - amount, height)
            null -> Unit
        }
    }

    fun endVerticalReveal() = send(END, a = settingsDragProgress, b = libraryDragProgress)
    fun cancelVerticalReveal() = send(CANCEL)

    fun libraryTarget() = if (dragTarget == NativeMainPanel.LIBRARY) libraryDragProgress else if (showLibrary) 1f else 0f

    private var surfaceKey = -1
    private var current = MainSurfacePlan(0)

    fun surfaces(settingsProgress: Float, libraryProgress: Float, modal: Boolean = false): MainSurfacePlan {
        val facts = (if (modal) 1 else 0) or (if (settingsProgress > 0f) 2 else 0) or
            (if (libraryProgress > 0f) 4 else 0) or (if (settingsProgress == 0f && libraryProgress == 0f) 8 else 0)
        val key = (state.toInt() shl 4) or facts
        if (key != surfaceKey) {
            // Only the two mount leases survive a projection. Never serialize them.
            val input = facts or (current.bits and 768)
            current = MainSurfacePlan(LibraryRouter.navigate(state, 0x4c590001, input, 0f, 0f).toInt())
            surfaceKey = key
        }
        return current
    }

    // A normal motion frame changes neither membership nor placement. Cache
    // the discrete projection, never the fractional progress or View handles.
    private var layerFacts = -1
    private var layerPlan = MainLayerPlan(0L)
    private var placementKey = -1
    private lateinit var placement: NativeMainFeedbackPlacement

    fun layers(libraryProgress: Float, preview: Boolean = false, hasSettings: Boolean = false,
        hasLibrary: Boolean = false, modal: Boolean = false, backdrop: Boolean = false): MainLayerPlan {
        val facts = (state.toInt() and (SETTINGS or LIBRARY)) or
            (if (incidentsOverlayVisible) 4 else 0) or (if (has(DELIVERY)) 8 else 0) or
            (if (librarySelectionActive) 16 else 0) or (if (libraryProgress > 0f) 32 else 0) or
            (if (preview) 64 else 0) or (if (hasSettings) 128 else 0) or
            (if (hasLibrary) 256 else 0) or (if (modal) 512 else 0) or (if (backdrop) 1024 else 0)
        if (facts != layerFacts) {
            layerPlan = MainLayerPlan(LibraryRouter.navigate(0L, 0x4c590000, facts, 0f, 0f))
            layerFacts = facts
        }
        return layerPlan
    }

    fun feedbackPlacement(plan: MainLayerPlan): NativeMainFeedbackPlacement {
        val key = plan.bits.toInt() and 0x3fffc
        if (placementKey != key) {
            placement = plan.placement()
            placementKey = key
        }
        return placement
    }

    fun feedbackPlacement(libraryPanelProgress: Float) = feedbackPlacement(layers(libraryPanelProgress))
}
