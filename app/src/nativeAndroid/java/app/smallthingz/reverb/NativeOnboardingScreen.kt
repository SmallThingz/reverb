package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.onboardingViewportSnapshot

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackEvent
import app.smallthingz.nativecomponents.reverb.FeedbackTone
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurveModel

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerModel
import app.smallthingz.nativecomponents.reverb.OnboardingForwardPaint
import app.smallthingz.nativecomponents.reverb.OnboardingScrollReader
import app.smallthingz.nativecomponents.reverb.grantedOnboardingPermissionRows

import app.smallthingz.nativecomponents.reverb.NativeScreen
import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import app.smallthingz.nativecomponents.reverb.NativeOnboardingBackOwner
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBackPhase
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBodySlot
import app.smallthingz.nativecomponents.reverb.nativeOnboardingCalibrationSlot
import app.smallthingz.nativecomponents.reverb.nativeOnboardingClearanceSlot
import app.smallthingz.nativecomponents.reverb.nativeOnboardingCompressionSlot
import android.content.Context
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import app.smallthingz.reverb.nativeui.isReadyForHighlightedContinue
import app.smallthingz.reverb.nativeui.OnboardingPageContentState
import app.smallthingz.reverb.nativeui.OnboardingPermission
import app.smallthingz.reverb.nativeui.OnboardingPermissionStatus
import app.smallthingz.reverb.nativeui.SettingsSilenceActions
import app.smallthingz.reverb.nativeui.SettingsSilenceState

internal fun createReverbOnboardingSlot(context: Context, kind: String): NativeOnboardingBodySlot<NativeItem>? =
    if (kind == "settings-clearance") nativeOnboardingClearanceSlot(context, clearanceDialResources)
    else nativeOnboardingCalibrationSlot<NativeItem>(
        context, kind, ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press,
    ) ?: nativeOnboardingCompressionSlot(context, kind, R.string.compression_faster, R.string.compression_smaller, reverbTypography)

internal class NativeOnboardingScreen(private val host: NativeScreenHost) : NativeScreen<NativePage>, NativeOnboardingBackOwner {
    private val activity get() = host.activity
    private var restored: Bundle? = null
    private var backPhase: NativeOnboardingBackPhase? = null
    private var step = 0
    private var currentPage = 0
    private var offsetFraction = 0f
    private var targetPage: Int? = null
    private var motionTarget = 0
    private var moving = false
    private var visible = false
    private var generation = 0L
    private var reportedPage = -1
    private var publishedStep = -1
    private var bodyForm: NativeFormEntries<NativeItem, NativePage>? = null
    private val vertical = IntArray(3)
    private var editorScroll = 0
    private var scrollRow: String? = null
    private var needsRestore = true
    private var active = false
    private var owner: NativeOnboardingScreenOwner? = null
    private val launchers = mutableListOf<ActivityResultLauncher<String>>()
    private var form: NativeFormEntries<NativeItem, NativePage>? = null
    private var feedbackObserver: Job? = null
    private var error: String? = null
    private var editing: String? = null
    // A size-loss remount can reuse this publication between a scroll and the next page().
    private val scrollReader = OnboardingScrollReader { revision, page, saved ->
        if (revision == generation && active && editing == null && page in vertical.indices) vertical[page] else saved
    }
    private var raw = ""
    private class FitSession(val generation: Long, var edit: Long)
    private var fitSession: FitSession? = null
    private class CompressionSession(val generation: Long, var revision: Long, var level: Int, val enabled: Boolean) {
        val id = "level.${java.util.UUID.randomUUID()}"
    }
    private var compressionSession: CompressionSession? = null
    private var originalCurve: String? = null
    private var point = 1
    private var pressedSample: Long? = null

    override fun restoreState(state: Bundle) {
        // The queue and its IDs belong to the current process. Older saves stored a dismissed ID.
        backPhase = null
        restored = Bundle(state).apply { remove("dismissed_failure") }
        val viewport = state.getBundle("native_onboarding_viewport")
        step = state.getInt("step", viewport?.getInt("page") ?: 0).coerceIn(0, 2)
        currentPage = viewport?.getInt("page", step)?.coerceIn(0, 2) ?: step
        offsetFraction = clampOffset(currentPage, viewport?.getFloat("offset") ?: 0f)
        targetPage = null
        moving = false
        visible = false
        generation++
        viewport?.getIntArray("vertical")?.let { saved ->
            for (i in vertical.indices) vertical[i] = saved.getOrNull(i)?.coerceAtLeast(0) ?: 0
        }
        editorScroll = state.getInt("editor_scroll").coerceAtLeast(0)
        editing = state.getString("field")
        raw = state.getString("raw").orEmpty()
        originalCurve = state.getString("curve")
        point = state.getInt("point", 1).coerceAtLeast(0)
    }

    override fun saveState() = Bundle(restored ?: Bundle()).apply {
        captureScroll()
        putInt("step", step)
        putInt("editor_scroll", editorScroll)
        putBundle("native_onboarding_viewport",
            onboardingViewportSnapshot(currentPage, offsetFraction, vertical.copyOf()))
        putString("field", editing)
        putString("raw", raw)
        putString("curve", originalCurve)
        putInt("point", point)
        owner?.saveInstanceState(this)
    }

    override fun start() {
        active = true
        if (feedbackObserver == null) feedbackObserver = activity.lifecycleScope.launch {
            AppFeedbackCenter.events.map(::firstFailure).distinctUntilChanged().collect {
                if (active) host.invalidate()
            }
        }
        if (owner == null) {
            val pending = ArrayList<(NativeOnboardingScreenOwner) -> Unit>()
            fun launcher(index: Int, receive: (NativeOnboardingScreenOwner, Boolean) -> Unit):
                ActivityResultLauncher<String> {
                // Registration may replay a result synchronously during Activity recreation.
                return activity.activityResultRegistry.register("activity_rq#$index", ActivityResultContracts.RequestPermission()) {
                    granted -> owner?.let { receive(it, granted) } ?: run { pending += { receive(it, granted) } }
                }.also(launchers::add)
            }
            val requests = NativeOnboardingPermissionLaunchers(
                launcher(0, NativeOnboardingScreenOwner::onMicrophonePermissionResult),
                launcher(1, NativeOnboardingScreenOwner::onStoragePermissionResult),
                launcher(2, NativeOnboardingScreenOwner::onRecoveryPermissionResult),
                launcher(3, NativeOnboardingScreenOwner::onNotificationPermissionResult),
            )
            val created = NativeOnboardingScreenOwner(activity, restored, requests) { snapshot ->
                if (active && !snapshot.showingOnboarding) {
                    activity.window.decorView.post {
                        if (active && owner?.snapshot?.showingOnboarding == false) host.navigate("home")
                    }
                } else if (active) host.invalidate()
            }
            owner = created
            restored = null
            created.attach()
            pending.forEach { it(created) }
        }
        owner?.onStart()
        reportPage()
    }

    private fun captureScroll() {
        val first = scrollRow ?: return
        if (!active || needsRestore) return
        val offset = host.viewportPosition(listOf(first))?.getOrNull(1) ?: return
        if (editing != null) editorScroll = offset
    }

    private fun switchViewport() {
        captureScroll()
        needsRestore = true
        scrollRow = null
    }

    private fun firstFailure(queue: List<FeedbackEvent>): FeedbackEvent? {
        val operation = activity.getString(R.string.recorder_state_persist_failed)
        return queue.firstOrNull { it.tone == FeedbackTone.ERROR && it.message.startsWith(operation) }
    }

    private fun bindFailure(form: NativeFormEntries<NativeItem, NativePage>) {
        val event = firstFailure(AppFeedbackCenter.events.value) ?: return
        val dismiss = "failure.dismiss.${event.id}"
        form.confirmation(activity.getString(R.string.error), event.message,
            listOf(NativeItem(dismiss, activity.getString(android.R.string.ok)) to {
                AppFeedbackCenter.acknowledgeDisplayed(event)
                host.invalidate()
            }), dismissId = dismiss)
    }

    private fun publishPage(form: NativeFormEntries<NativeItem, NativePage>): NativePage {
        bindFailure(form)
        val page = form.page()
        val first = page.items.firstOrNull()?.id ?: return page
        scrollRow = first
        if (active && needsRestore) {
            host.restoreViewport(listOf(first), 0, if (editing == null) vertical[step] else editorScroll)
            needsRestore = false
        }
        return page
    }

    private fun clampOffset(page: Int, offset: Float): Float =
        if (!offset.isFinite()) 0f else offset.coerceIn(if (page == 0) 0f else -.5f, if (page == 2) 0f else .5f)

    private fun pageAvailable() = active && host.isCurrentRoute && owner?.snapshot?.page?.interactionEnabled == true &&
        editing == null && firstFailure(AppFeedbackCenter.events.value) == null

    private fun pagerEnabled() = backPhase == null && pageAvailable()

    override fun backSource(): Int? = step.takeIf {
        it > 0 && visible && pageAvailable() &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            activity.window.decorView.hasWindowFocus()
    }

    override fun beginBackPhase(phase: NativeOnboardingBackPhase): Boolean {
        if (phase.source != backSource() || phase.previous != phase.source - 1) return false
        // step is the last settled page even if an ordinary Next animation is in flight.
        backPhase = phase
        snapToStep(phase.source)
        return true
    }

    override fun ownsBackPhase(phase: NativeOnboardingBackPhase): Boolean =
        backPhase === phase && backSource() == phase.source

    override fun endBackPhase(phase: NativeOnboardingBackPhase, commit: Boolean) {
        if (backPhase !== phase) return
        val destination = if (commit && ownsBackPhase(phase)) phase.previous else phase.source
        backPhase = null
        snapToStep(destination)
    }

    private fun snapToStep(page: Int) {
        generation++
        step = page
        currentPage = page
        offsetFraction = 0f
        moving = false
        targetPage = null
        reportPage()
        host.invalidate()
    }

    private fun footerPage(settled: Int): Int {
        backPhase?.let { return it.source }
        val target = if (visible && moving) motionTarget else targetPage ?: settled
        return minOf(settled, target)
    }

    private fun admitsBody() = pagerEnabled() && visible && !moving && targetPage == null &&
        currentPage == step

    private fun reportPage() {
        // The settings editor replaces the viewport but still edits page two's live draft.
        val editorActive = editing != null && step == 2 && active && host.isCurrentRoute &&
            owner?.snapshot?.page?.interactionEnabled == true && firstFailure(AppFeedbackCenter.events.value) == null
        val page = if (editorActive || admitsBody()) step else -1
        if (reportedPage != page) {
            if (page != 2) pressedSample = null
            reportedPage = page
            owner?.actions?.pageChanged(page)
        }
    }

    private fun move(to: Int) {
        if (to !in 0..2 || targetPage != null || moving) return
        error = null
        if (visible) {
            targetPage = to
            generation++
        } else {
            // Back can arrive during hydration, before a viewport exists.
            step = to
            currentPage = to
            offsetFraction = 0f
        }
        reportPage()
        host.invalidate()
    }

    override fun page(): NativePage {
        val titles = listOf(R.string.onboarding_permissions_title, R.string.onboarding_title, R.string.recording_settings_title)
        val sampledOwner = owner
        val sampledState = sampledOwner?.snapshot?.page
        form = null
        reportPage()
        // Reporting can synchronously publish owner state; pick the step after that edge
        // and never mix a retired owner's sample with a replacement owner's form.
        val publicationStep = step
        val current = owner
        val state = if (current === sampledOwner) sampledState else current?.snapshot?.page
        val result = NativeFormEntries(activity.getString(titles[publicationStep]), NativePage)
        form = result
        if (current == null || state == null) {
            bindFailure(result)
            val progress = NativeItem("loading", activity.getString(R.string.in_progress), kind = "onboarding-progress", enabled = false)
            return result.page(editorsReady = false).copy(title = "", items = listOf(progress))
        }
        if (publicationStep == 2 && editing != null) {
            editorPage(result, current, state)
            return publishPage(result)
        }
        if (!state.skipSilence || state.silenceState?.calibrating != false) fitSession = null
        val forms = titles.mapIndexed { index, title ->
            body(index, activity.getString(title), current, state, collectActions = index == publicationStep)
        }
        val bodies = forms.map { it.page() }
        val ready = admitsBody()
        val footerPage = footerPage(publicationStep)
        val emphasized = footerPage != 0 || state.permissions.isReadyForHighlightedContinue()
        val forwardPaint = OnboardingForwardPaint.from(state.controlsEnabled, emphasized)
        with(result) {
            error?.let { text("feedback", it) }
            button("back", activity.getString(R.string.onboarding_back), enabled = publicationStep > 0 && ready) { move(step - 1) }
            // Keep action ownership on the settled page while the label follows the pager target.
            val forwardLabel = activity.getString(if (footerPage < 2) R.string.onboarding_continue else R.string.onboarding_get_started)
            val hasBuffer = state.oneShotEnabled || state.loopingEnabled
            if (publicationStep < 2) interactive(NativeItem("next", forwardLabel,
                enabled = ready && (publicationStep != 1 || hasBuffer),
                checked = emphasized)) { move(step + 1) }
            else button("finish", forwardLabel, enabled = ready && hasBuffer) { current.finish() }
        }
        bindFailure(result)
        val footer = result.page()
        val revision = generation
        val pager = NativeOnboardingPagerModel(bodies, footer.items, currentPage, offsetFraction, publicationStep,
            targetPage, moving, visible, vertical.toList(), pagerEnabled(), onPosition = position@{ page, offset, inMotion, shown, target ->
                if (revision != generation || !active || editing != null || page !in 0..2 || target !in 0..2 || !offset.isFinite()) return@position
                if (!shown) {
                    if (visible) {
                        visible = false
                        reportPage()
                        host.invalidate()
                    }
                    return@position
                }
                if (!pagerEnabled()) return@position
                if (targetPage != null && !moving && !inMotion && targetPage != page) return@position
                val wasVisible = visible
                val wasMoving = moving
                val wasSettled = admitsBody()
                val previousFooter = footerPage(step)
                currentPage = page
                offsetFraction = clampOffset(page, offset)
                motionTarget = target
                moving = inMotion
                visible = shown
                // The released pager may be idle at a restored fractional position.
                val settled = !inMotion
                val pageChanged = settled && (step != page || targetPage != null)
                if (settled) {
                    step = page
                    targetPage = null
                }
                reportPage()
                if (wasVisible != shown || wasMoving != inMotion || wasSettled != admitsBody() || pageChanged ||
                    previousFooter != footerPage(step)) host.invalidate()
            }, onVertical = { page, offset ->
                if (revision == generation && active && backPhase == null && editing == null && page in vertical.indices)
                    vertical[page] = offset.coerceAtLeast(0)
            }, scrollReader = scrollReader, scrollGeneration = revision, forwardPaint = forwardPaint,
            clearanceSession = fitSession, grantedPermissionRows = with(state.permissions) {
                grantedOnboardingPermissionRows(microphoneAllowed, notificationsAllowed, batteryOptimizationAllowed)
            })
        publishedStep = publicationStep
        bodyForm = forms[publicationStep]
        return footer.copy(items = bodies[publicationStep].items + footer.items, onboardingPager = pager)
    }

    private fun body(page: Int, title: String, current: NativeOnboardingScreenOwner,
                     state: OnboardingPageContentState, collectActions: Boolean): NativeFormEntries<NativeItem, NativePage> {
        return NativeFormEntries(title, NativePage, collectActions).apply {
            val actions = current.actions
            val ready = state.interactionEnabled
            when (page) {
                0 -> {
                    text("intro", activity.getString(R.string.onboarding_permissions_body))
                    permissionRows(activity, state.permissions, ready, actions.requestPermission)
                }
                1 -> {
                    toggle("buffer.one", activity.getString(R.string.onboarding_one_shot_title), state.oneShotEnabled,
                        ready, activity.getString(R.string.onboarding_one_shot_body), actions.oneShotChanged)
                    toggle("buffer.loop", activity.getString(R.string.onboarding_looping_title), state.loopingEnabled,
                        ready, activity.getString(R.string.onboarding_looping_body), actions.loopingChanged)
                    text("order", activity.getString(R.string.onboarding_order))
                }
                2 -> {
                    toggle("compression", activity.getString(R.string.output_compression), state.outputCompression,
                        ready && (state.compressionAvailable || state.outputCompression), change = actions.compressionChanged)
                    compressionControl(current, state)
                    toggle("silence", activity.getString(R.string.silence_title), state.skipSilence, ready, change = actions.skipSilenceChanged)
                    if (!state.silenceValid) text("invalid.silence", activity.getString(R.string.silence_invalid_settings))
                    val silence = state.silenceState
                    val commands = actions.silenceActions
                    if (state.skipSilence && silence != null && commands != null) {
                        val config = silence.config
                        val mutable = ready && !silence.calibrating
                        calibrationControls(current, state, silence, commands)
                        val session = fitSession?.takeIf { it.generation == generation && it.edit == current.editRevision }
                            ?: FitSession(generation, current.editRevision).also { fitSession = it }
                        val fit = NativeItem("clearance.fit", activity.getString(R.string.silence_fit_description),
                            config.clearanceDb.toString(), "settings-clearance",
                            enabled = mutable && state.controlsEnabled && silence.enabled && config.enabled)
                        interactive(fit) { input ->
                            val db = input.toFloatOrNull() ?: return@interactive
                            if (db !in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB ||
                                session !== fitSession || generation != session.generation || owner !== current ||
                                step != 2 || !admitsBody() || current.editRevision != session.edit) return@interactive
                            val live = current.snapshot.page?.silenceState ?: return@interactive
                            if (!live.enabled || !live.config.enabled || live.calibrating ||
                                live.config.clearanceDb == db) return@interactive
                            // Carry the active gesture across its own synchronous draft publication.
                            session.edit = current.editRevision + 1
                            current.fitClearance(db)
                        }
                        silence.calibrationUnavailableReason?.let { text("calibration.unavailable", it) }
                        silence.calibrationError?.let { text("calibration.error", it) }
                    }
                }
            }
        }
    }

    private fun NativeFormEntries<NativeItem, NativePage>.compressionControl(current: NativeOnboardingScreenOwner, state: OnboardingPageContentState) {
        if (!state.outputCompression) {
            compressionSession = null
            return
        }
        val enabled = state.controlsEnabled && state.interactionEnabled
        val session = compressionSession?.takeIf {
            it.generation == generation && it.revision == current.editRevision &&
                it.level == state.compressionLevel && it.enabled == enabled
        } ?: CompressionSession(generation, current.editRevision, state.compressionLevel, enabled).also { compressionSession = it }
        val shown = state.compressionLevel.takeIf(::validFlacCompression) ?: DEFAULT_FLAC_COMPRESSION
        interactive(NativeItem(session.id, activity.getString(R.string.compression_level),
            shown.toString(), "compression-slider", enabled = enabled, editorRestoreKey = session.id)) { value ->
            val level = value.toIntOrNull() ?: return@interactive
            if (!validFlacCompression(level) || value != level.toString() || compressionSession !== session ||
                owner !== current || generation != session.generation || current.editRevision != session.revision ||
                step != 2 || !admitsBody()) return@interactive
            val live = current.snapshot.page ?: return@interactive
            if (!live.outputCompression || !live.controlsEnabled || !live.interactionEnabled ||
                live.compressionLevel != session.level || live.compressionLevel == level) return@interactive
            // edit() publishes synchronously. Only this gesture's accepted edit keeps the same item.
            session.revision = current.editRevision + 1
            session.level = level
            current.actions.compressionLevelChanged(level)
        }
    }

    private fun NativeFormEntries<NativeItem, NativePage>.calibrationControls(current: NativeOnboardingScreenOwner,
        state: OnboardingPageContentState, silence: SettingsSilenceState, commands: SettingsSilenceActions) {
        val config = silence.config
        val revision = current.editRevision
        val pageGeneration = generation
        val enabled = state.controlsEnabled && silence.enabled && config.enabled
        fun admitted() = owner === current && generation == pageGeneration && step == 2 && admitsBody() &&
            current.editRevision == revision && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            activity.window.decorView.hasWindowFocus()

        val graph = NativeSettingsCurveModel(config.points, point.coerceIn(config.points.indices),
            silence.sampledPeaks, silence.maximumHz, revision)
        interactive(NativeItem("curve.graph", activity.getString(R.string.silence_graph_description),
            kind = "settings-curve", enabled = enabled && !silence.calibrating, curve = graph)) { payload ->
            if (!admitted() || current.calibration.running) return@interactive
            val edit = graph.decodeEdit(payload) ?: return@interactive
            point = edit.selected
            if (edit.changed) commands.configChanged(config.copy(points = edit.points))
            else host.invalidate()
        }

        val calibration = current.calibration
        val sample = calibration.sampleId
        val label = when {
            silence.holdingCalibration -> R.string.silence_release_to_finish
            silence.calibrating -> R.string.cancel
            else -> R.string.silence_calibrate
        }
        val mode = if (silence.holdingCalibration) "holding" else if (silence.calibrating) "timed" else "idle"
        interactive(NativeItem("calibration.press", activity.getString(label), mode, "settings-calibration",
            enabled && (silence.calibrationAllowed || silence.calibrating),
            calibrationProgress = silence.calibrationProgress, calibrationSampleId = sample)) { event ->
            if (!admitted()) return@interactive
            when (event) {
                "down" -> if (sample == null && silence.calibrationAllowed && calibration.sampleId == null && commands.beginHeld()) {
                    pressedSample = calibration.heldSampleId
                }
                "tap", "release", "cancel" -> {
                    val owned = pressedSample
                    pressedSample = null
                    if (owned != null && owned == calibration.heldSampleId) {
                        when (event) {
                            "tap" -> commands.completeTap()
                            "release" -> commands.finishHeld()
                            else -> commands.cancel()
                        }
                    }
                }
                "click" -> if (sample == calibration.sampleId) {
                    if (sample != null) commands.cancel() else if (silence.calibrationAllowed) commands.calibrate()
                }
            }
        }
    }

    private fun openEditor(field: String, value: String, baseline: String?) {
        switchViewport()
        generation++
        visible = false
        editorScroll = 0
        editing = field
        reportPage()
        raw = value
        originalCurve = baseline
        error = null
        host.invalidate()
    }

    private fun dismissEditor() {
        switchViewport()
        editing = null
        originalCurve = null
        raw = ""
        error = null
        host.invalidate()
    }

    private fun editorPage(result: NativeFormEntries<NativeItem, NativePage>, owner: NativeOnboardingScreenOwner, state: OnboardingPageContentState) {
        val field = editing ?: return
        val label = when (field) {
            "level" -> "FLAC compression level (0–8)"
            "clearance" -> "Noise clearance (dB)"
            "frequency" -> "Frequency (Hz)"
            else -> "Threshold (dBFS)"
        }
        val silence = state.silenceState
        val current = silence?.config
        val editRevision = owner.editRevision
        val enabled = state.interactionEnabled && if (field == "level") state.outputCompression else
            current != null && state.skipSilence && originalCurve == encodeSilenceGate(current) &&
                (field != "clearance" || silence?.calibrating == false)
        with(result) {
            edit("field.$field", label, raw, enabled) { raw = it; error = null; host.invalidate() }
            if (!enabled) text("field.stale", "Recording settings changed. Reopen this field to edit the current value.")
            error?.let { text("field.error", it) }
            button("field.cancel", activity.getString(R.string.cancel)) { dismissEditor() }
            button("field.apply", activity.getString(R.string.done), enabled = enabled) {
                val number = raw.trim()
                if (field == "level") {
                    val level = number.toIntOrNull()
                    if (level == null || !validFlacCompression(level)) showError("Enter a level from 0 to 8.")
                    else { owner.actions.compressionLevelChanged(level); dismissEditor() }
                    return@button
                }
                if (current == null || silence == null) return@button
                val changed = when (field) {
                    "clearance" -> {
                        val live = owner.snapshot.page?.silenceState ?: return@button
                        if (this@NativeOnboardingScreen.owner !== owner || !host.isCurrentRoute ||
                            owner.editRevision != editRevision || live.config != current ||
                            !live.enabled || !live.config.enabled || live.calibrating) return@button
                        val db = number.toFloatOrNull()
                        if (db == null || db !in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB) {
                            showError("Enter a clearance from ${SILENCE_MIN_CLEARANCE_DB} to ${SILENCE_MAX_CLEARANCE_DB} dB.")
                            return@button
                        }
                        owner.fitClearance(db)
                        dismissEditor()
                        return@button
                    }
                    "frequency", "cutoff" -> {
                        val live = owner.snapshot.page?.silenceState ?: return@button
                        if (this@NativeOnboardingScreen.owner !== owner || !host.isCurrentRoute ||
                            owner.editRevision != editRevision || live.config != current ||
                            !live.enabled || !live.config.enabled || live.calibrating) return@button
                        val at = current.points.getOrNull(point) ?: return@button
                        val n = number.toIntOrNull()
                        val range = if (field == "cutoff") SILENCE_MIN_DB..0 else {
                            if (point !in 1 until current.points.lastIndex) return@button
                            (current.points[point - 1].hz + 1)..minOf(current.points[point + 1].hz - 1, silence.maximumHz)
                        }
                        if (n == null || n !in range) {
                            showError("Enter a whole number from ${range.first} to ${range.last}.")
                            return@button
                        }
                        val points = current.points.toMutableList()
                        points[point] = if (field == "cutoff") at.copy(db = n) else at.copy(hz = n)
                        current.copy(points = points)
                    }
                    else -> return@button
                }
                owner.actions.silenceActions?.configChanged(changed)
                dismissEditor()
            }
        }
    }

    private fun showError(message: String) { error = message; host.invalidate() }

    override fun action(id: String, value: String) {
        if (backPhase != null) return
        if (active && (id.startsWith("failure.dismiss.") || owner?.snapshot?.page?.interactionEnabled == true)) {
            error = null
            when {
                id.startsWith("failure.dismiss.") || editing != null -> form?.action(id, value)
                publishedStep != step || !admitsBody() -> return
                id == "back" || id == "next" || id == "finish" -> form?.action(id, value)
                else -> bodyForm?.action(id, value)
            }
        }
    }

    override fun back(): Boolean {
        if (backPhase != null) return true
        firstFailure(AppFeedbackCenter.events.value)?.let {
            form?.action("failure.dismiss.${it.id}", "")
            return true
        }
        if (owner?.snapshot?.finishing == true) return true
        if (editing != null) { dismissEditor(); return true }
        if (step == 0) return false
        if (moving || targetPage != null) return true
        move(step - 1)
        return true
    }

    override fun stop() {
        backPhase = null
        switchViewport()
        active = false
        visible = false
        moving = false
        targetPage = null
        generation++
        form = null
        bodyForm = null
        reportPage()
    }

    override fun close() {
        backPhase = null
        active = false
        feedbackObserver?.cancel()
        feedbackObserver = null
        owner?.close()
        owner = null
        launchers.forEach { it.unregister() }
        launchers.clear()
    }
}

internal fun NativeFormEntries<NativeItem, NativePage>.permissionRows(
    context: Context,
    p: OnboardingPermissionStatus,
    ready: Boolean,
    request: (OnboardingPermission) -> Unit,
) {
    fun row(permission: OnboardingPermission, title: Int, granted: Boolean, requestEnabled: Boolean, detail: Int? = null) {
        val body = when {
            granted -> context.getString(R.string.onboarding_allowed)
            detail != null -> context.getString(detail)
            else -> ""
        }
        button("permission.${permission.name}", context.getString(title), body, enabled = requestEnabled) { request(permission) }
    }
    row(OnboardingPermission.MICROPHONE, R.string.onboarding_microphone_title, p.microphoneAllowed,
        requestEnabled = ready && !p.microphoneAllowed, detail = R.string.onboarding_microphone_body)
    if (p.storageRequired && !p.storageAllowed) {
        row(OnboardingPermission.STORAGE, R.string.storage_settings_title, granted = false, requestEnabled = ready)
    }
    if (p.recoveryRequired && !p.recoveryAllowed && !p.allFilesAllowed) {
        row(OnboardingPermission.RECOVERY, R.string.settings_audio_read_missing, granted = false, requestEnabled = ready)
    }
    if (p.allFilesAvailable && !p.allFilesAllowed) {
        row(OnboardingPermission.ALL_FILES, R.string.settings_all_files_optional, granted = false, requestEnabled = ready)
    }
    row(OnboardingPermission.NOTIFICATIONS, R.string.onboarding_notifications_title, p.notificationsAllowed,
        requestEnabled = ready && p.notificationPermissionRequired && !p.notificationsAllowed,
        detail = R.string.onboarding_notifications_body)
    row(OnboardingPermission.BATTERY, R.string.onboarding_background_title, p.batteryOptimizationAllowed,
        requestEnabled = ready && !p.batteryOptimizationAllowed, detail = R.string.onboarding_background_body)
    restartPermission(context, p.overlayAllowed, ready) { request(OnboardingPermission.OVERLAY) }
}

internal fun NativeFormEntries<NativeItem, NativePage>.restartPermission(context: Context, granted: Boolean, ready: Boolean, request: () -> Unit) {
    if (granted) return
    button("permission.${OnboardingPermission.OVERLAY.name}", context.getString(R.string.onboarding_restart_resume_title),
        context.getString(R.string.onboarding_restart_resume_body), ready, click = request)
}
