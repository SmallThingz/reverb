package app.smallthingz.reverb

/** Exactly the five released rememberSaveable fields; motion/selection/retention stay transient. */
internal data class NativeMainSavedNavigation(
    val showSettings: Boolean = false,
    val settingsBufferTargetCode: Int = -1,
    val showAboutDialog: Boolean = false,
    val showIncidents: Boolean = false,
    val showLibrary: Boolean = false,
)

internal enum class NativeMainPanel { SETTINGS, LIBRARY }

/** Rust projects paint and admission together; visual reveal does not transfer input. */
@JvmInline internal value class MainShellPlan(val bits: Long) {
    val toolbar get() = bits and 1L != 0L
    val aboveHome get() = bits and 2L != 0L
    val saveFeedback get() = bits and 16L != 0L
    val feedbackGeometry get() = bits.toInt() and 0x3ffe0
    val order get() = (bits ushr 18) and 0xfffffffffL
    val paint get() = order.toInt() and 0x3ffff
    val input get() = (order ushr 18).toInt()
    val surfaces get() = (bits ushr 54).toInt()
    val admission get() = surfaces and 255
    val home get() = surfaces and 1 != 0
    val settings get() = surfaces and 2 != 0
    val library get() = surfaces and 4 != 0
    val toolbarInput get() = surfaces and 8 != 0
    val settingsShown get() = surfaces and 16 != 0
    val libraryShown get() = surfaces and 32 != 0
    val mountSettings get() = surfaces and 256 != 0
    val mountLibrary get() = surfaces and 512 != 0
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
    private var poses = 0L
    val settingsDragProgress get() = Float.fromBits((poses ushr 32).toInt())
    val libraryDragProgress get() = Float.fromBits(poses.toInt())
    private val revealRoute get() = (state.toInt() and (DRAG_SETTINGS or DRAG_LIBRARY)) ushr 8

    val incidentsOverlayVisible get() = has(OVERLAY)
    val settingsBackEnabled get() = has(SETTINGS_ACTIVE)
    val incidentsBackEnabled get() = has(INCIDENTS_BACK)
    val libraryBackEnabled get() = has(LIBRARY_BACK)
    val homeGesturesEnabled get() = has(HOME)
    val homeVisualizerVisible get() = has(HOME)
    val deliveryAllowed get() = has(DELIVERY)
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
        val held = (currentSettingsProgress.toRawBits().toLong() shl 32) or
            (currentLibraryProgress.toRawBits().toLong() and 0xffffffffL)
        poses = LibraryRouter.drag(6, held, revealRoute or 4, 0f, 0f)
        return dragTarget
    }

    fun verticalRevealDelta(amount: Float, height: Float) {
        if (revealRoute != 0) poses = LibraryRouter.drag(6, poses, revealRoute, amount, height)
    }

    fun endVerticalReveal() = send(END, a = settingsDragProgress, b = libraryDragProgress)
    fun cancelVerticalReveal() = send(CANCEL)

    fun libraryTarget() = if (dragTarget == NativeMainPanel.LIBRARY) libraryDragProgress else if (showLibrary) 1f else 0f

    // Cache only discrete facts. Measurement can read the plan but must not
    // claim either mount lease before a surface pass accepts the projection.
    private var shellKey = -1
    private var current = MainShellPlan(0L)
    private var mounts = 0

    fun shell(settingsProgress: Float, libraryProgress: Float, preview: Boolean = false,
        hasSettings: Boolean = false, hasLibrary: Boolean = false, modal: Boolean = false,
        backdrop: Boolean = false, retain: Boolean = true): MainShellPlan {
        val facts = (if (modal) 1 else 0) or (if (settingsProgress > 0f) 2 else 0) or
            (if (libraryProgress > 0f) 4 else 0) or (if (settingsProgress == 0f && libraryProgress == 0f) 8 else 0) or
            (if (preview) 16 else 0) or (if (hasSettings) 32 else 0) or
            (if (hasLibrary) 64 else 0) or (if (backdrop) 128 else 0)
        val key = (state.toInt() shl 8) or facts
        if (key != shellKey) {
            current = MainShellPlan(LibraryRouter.navigate(state, 0x4c590002, facts or mounts, 0f, 0f))
            shellKey = key
        }
        if (retain) mounts = current.surfaces and 768
        return current
    }

    // Compare rounded physical padding, not the layer: changing screens
    // with equal padding must not request layout. Never sample on animation ticks.
    private var geometry = -1
    private var density = 0f
    private var inset = 0
    private var padding = 0L
    fun feedbackPadding(plan: MainShellPlan, navigationBottom: Int, scale: Float): Long {
        val key = plan.feedbackGeometry
        if (key != geometry || inset != navigationBottom || density != scale) {
            padding = LibraryRouter.layout(ReverbSlotLayout.MAIN_FEEDBACK, 0, 0, scale,
                0, 0, 0, navigationBottom, key, -2, 0)
            geometry = key
            density = scale
            inset = navigationBottom
        }
        return padding
    }
}
