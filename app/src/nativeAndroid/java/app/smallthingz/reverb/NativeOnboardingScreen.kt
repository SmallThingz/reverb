package app.smallthingz.reverb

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

internal class NativeOnboardingScreen(private val host: NativeScreenHost) : NativeScreen, NativeOnboardingBackOwner {
    private val activity get() = host.activity
    private var restored: Bundle? = null
    private var backPhase: NativeOnboardingBackPhase? = null
    private var step = 0
    private var currentPage = 0
    private var offsetFraction = 0f
    private var targetPage: Int? = null
    private var moving = false
    private var visible = false
    private var generation = 0L
    private var reportedPage = -1
    private var publishedStep = -1
    private var bodyForm: NativeFormEntries? = null
    private val vertical = IntArray(3)
    private var editorScroll = 0
    private var scrollRow: String? = null
    private var needsRestore = true
    private var active = false
    private var owner: NativeOnboardingScreenOwner? = null
    private val launchers = mutableListOf<ActivityResultLauncher<String>>()
    private var form: NativeFormEntries? = null
    private var feedbackObserver: Job? = null
    private var error: String? = null
    private var editing: String? = null
    private var raw = ""
    private var originalCurve: String? = null
    private var point = 0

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
        point = state.getInt("point").coerceAtLeast(0)
    }

    override fun saveState() = Bundle(restored ?: Bundle()).apply {
        captureScroll()
        putInt("step", step)
        putInt("editor_scroll", editorScroll)
        putBundle("native_onboarding_viewport", Bundle().apply {
            putInt("page", currentPage)
            putFloat("offset", offsetFraction)
            putIntArray("vertical", vertical.copyOf())
        })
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

    private fun bindFailure(form: NativeFormEntries) {
        val event = firstFailure(AppFeedbackCenter.events.value) ?: return
        val dismiss = "failure.dismiss.${event.id}"
        form.confirmation(activity.getString(R.string.error), event.message,
            listOf(NativeItem(dismiss, activity.getString(android.R.string.ok)) to {
                AppFeedbackCenter.acknowledgeDisplayed(event)
                host.invalidate()
            }), dismissId = dismiss)
    }

    private fun publishPage(form: NativeFormEntries): NativePage {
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

    private fun admitsBody() = pagerEnabled() && visible && !moving && targetPage == null &&
        currentPage == step

    private fun reportPage() {
        // The settings editor replaces the viewport but still edits page two's live draft.
        val editorActive = editing != null && step == 2 && active && host.isCurrentRoute &&
            owner?.snapshot?.page?.interactionEnabled == true && firstFailure(AppFeedbackCenter.events.value) == null
        val page = if (editorActive || admitsBody()) step else -1
        if (reportedPage != page) {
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
        val result = NativeFormEntries(activity.getString(titles[step]))
        form = result
        val current = owner
        val state = current?.snapshot?.page
        reportPage()
        if (current == null || state == null) {
            result.text("loading", activity.getString(R.string.recording_details_loading))
            bindFailure(result)
            return result.page(editorsReady = false)
        }
        if (step == 2 && editing != null) {
            editorPage(result, current, state)
            return publishPage(result)
        }
        val forms = titles.mapIndexed { index, title -> body(index, activity.getString(title), current, state) }
        publishedStep = step
        bodyForm = forms[step]
        val bodies = forms.map { it.page() }
        val ready = admitsBody()
        with(result) {
            error?.let { text("feedback", it) }
            if (step > 0) button("back", activity.getString(R.string.onboarding_back), enabled = ready) { move(step - 1) }
            val hasBuffer = state.oneShotEnabled || state.loopingEnabled
            if (step < 2) interactive(NativeItem("next", activity.getString(R.string.onboarding_continue),
                enabled = ready && (step != 1 || hasBuffer),
                checked = step != 0 || state.permissions.isReadyForHighlightedContinue())) { move(step + 1) }
            else button("finish", activity.getString(R.string.onboarding_get_started), enabled = ready && hasBuffer) { current.finish() }
        }
        bindFailure(result)
        val footer = result.page()
        val revision = generation
        val pager = NativeOnboardingPagerModel(bodies, footer.items, currentPage, offsetFraction, step,
            targetPage, moving, visible, vertical.toList(), pagerEnabled(), onPosition = position@{ page, offset, inMotion, shown ->
                if (revision != generation || !active || editing != null || page !in 0..2 || !offset.isFinite()) return@position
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
                currentPage = page
                offsetFraction = clampOffset(page, offset)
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
                if (wasVisible != shown || wasMoving != inMotion || wasSettled != admitsBody() || pageChanged) host.invalidate()
            }, onVertical = { page, offset ->
                if (revision == generation && active && backPhase == null && editing == null && page in vertical.indices)
                    vertical[page] = offset.coerceAtLeast(0)
            })
        return footer.copy(items = bodies[step].items + footer.items, onboardingPager = pager)
    }

    private fun body(page: Int, title: String, current: NativeOnboardingScreenOwner,
                     state: OnboardingPageContentState): NativeFormEntries {
        return NativeFormEntries(title).apply {
            val actions = current.actions
            val ready = state.interactionEnabled
            when (page) {
                0 -> {
                    val p = state.permissions
                    text("intro", activity.getString(R.string.onboarding_permissions_body))
                    fun permission(permission: OnboardingPermission, label: Int, granted: Boolean, detail: String = "") {
                        button("permission.${permission.name}", activity.getString(label),
                            if (granted) activity.getString(R.string.onboarding_allowed) else detail,
                            ready && !granted) { actions.requestPermission(permission) }
                    }
                    permission(OnboardingPermission.MICROPHONE, R.string.onboarding_microphone_title, p.microphoneAllowed,
                        activity.getString(R.string.onboarding_microphone_body))
                    if (p.storageRequired) permission(OnboardingPermission.STORAGE, R.string.storage_settings_title, p.storageAllowed,
                        activity.getString(R.string.onboarding_storage_body))
                    if (p.allFilesAvailable) permission(OnboardingPermission.ALL_FILES, R.string.all_files_access_title, p.allFilesAllowed,
                        activity.getString(R.string.all_files_access_body))
                    if (p.recoveryRequired && !p.allFilesAllowed) permission(OnboardingPermission.RECOVERY,
                        R.string.recording_recovery_title, p.recoveryAllowed, activity.getString(R.string.recording_recovery_body))
                    if (p.notificationPermissionRequired) permission(OnboardingPermission.NOTIFICATIONS,
                        R.string.onboarding_notifications_title, p.notificationsAllowed, activity.getString(R.string.onboarding_notifications_body))
                    permission(OnboardingPermission.BATTERY, R.string.onboarding_background_title, p.batteryOptimizationAllowed,
                        activity.getString(R.string.onboarding_background_body))
                    restartPermission(activity, p.overlayAllowed, ready) { actions.requestPermission(OnboardingPermission.OVERLAY) }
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
                    if (state.outputCompression) button("level", "FLAC compression level", state.compressionLevel.toString(), ready) {
                        openEditor("level", state.compressionLevel.toString(), null)
                    }
                    toggle("silence", activity.getString(R.string.silence_title), state.skipSilence, ready, change = actions.skipSilenceChanged)
                    if (!state.silenceValid) text("invalid.silence", "Stored silence settings are unreadable. Finishing setup can replace them.")
                    val silence = state.silenceState
                    val commands = actions.silenceActions
                    if (state.skipSilence && silence != null && commands != null) {
                        val config = silence.config
                        val curve = encodeSilenceGate(config)
                        val mutable = ready && !silence.calibrating
                        button("clearance", "Noise clearance", "${config.clearanceDb} dB", mutable) {
                            openEditor("clearance", config.clearanceDb.toString(), curve)
                        }
                        if (silence.sampledPeaks != null) {
                            val index = point.coerceIn(config.points.indices)
                            val currentPoint = config.points[index]
                            text("point", "Noise threshold point ${index + 1} of ${config.points.size}",
                                "${currentPoint.hz} Hz · ${currentPoint.db} dBFS")
                            button("point.previous", "Previous point", enabled = mutable && index > 0) {
                                point = index - 1; host.invalidate()
                            }
                            button("point.next", "Next point", enabled = mutable && index < config.points.lastIndex) {
                                point = index + 1; host.invalidate()
                            }
                            button("point.cutoff", "Adjust threshold", enabled = mutable) {
                                point = index
                                openEditor("cutoff", currentPoint.db.toString(), curve)
                            }
                            if (index in 1 until config.points.lastIndex)
                                button("point.frequency", "Adjust frequency", enabled = mutable) {
                                    point = index
                                    openEditor("frequency", currentPoint.hz.toString(), curve)
                                }
                        }
                        if (silence.calibrating) {
                            if (silence.holdingCalibration)
                                button("calibration.finish", "Finish measurement", click = commands::finishHeld)
                            button("calibration.cancel", "Cancel calibration", click = commands::cancel)
                        } else {
                            button("calibration.start", "Measure for four seconds", enabled = ready && silence.calibrationAllowed,
                                click = commands::calibrate)
                            button("calibration.manual", "Start manual measurement", enabled = ready && silence.calibrationAllowed) {
                                commands.beginHeld()
                            }
                        }
                        silence.calibrationError?.let { text("calibration.error", it) }
                    }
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

    private fun editorPage(result: NativeFormEntries, owner: NativeOnboardingScreenOwner, state: OnboardingPageContentState) {
        val field = editing ?: return
        val label = when (field) {
            "level" -> "FLAC compression level (0–8)"
            "clearance" -> "Noise clearance (dB)"
            "frequency" -> "Frequency (Hz)"
            else -> "Threshold (dBFS)"
        }
        val silence = state.silenceState
        val current = silence?.config
        val enabled = state.interactionEnabled && if (field == "level") state.outputCompression else
            current != null && state.skipSilence && originalCurve == encodeSilenceGate(current)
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
                        val db = number.toFloatOrNull()
                        if (db == null || db !in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB) {
                            showError("Enter a clearance from ${SILENCE_MIN_CLEARANCE_DB} to ${SILENCE_MAX_CLEARANCE_DB} dB.")
                            return@button
                        }
                        current.copy(clearanceDb = db, points = silence.sampledPeaks?.let {
                            sampledSilenceCurve(it, silence.maximumHz, db)
                        } ?: current.points)
                    }
                    "frequency", "cutoff" -> {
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

internal fun NativeFormEntries.restartPermission(context: Context, granted: Boolean, ready: Boolean, request: () -> Unit) {
    button("permission.${OnboardingPermission.OVERLAY.name}", context.getString(R.string.onboarding_restart_resume_title),
        context.getString(if (granted) R.string.onboarding_allowed else R.string.onboarding_restart_resume_body),
        ready && !granted, click = request)
}
