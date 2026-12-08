package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.restoredSettingsReadingPosition
import app.smallthingz.nativecomponents.reverb.restoredSettingsReadingSubject
import app.smallthingz.nativecomponents.reverb.settingsReadingSubject
import app.smallthingz.nativecomponents.reverb.settingsReadingIndex
import app.smallthingz.nativecomponents.reverb.settingsReadingOffset
import app.smallthingz.nativecomponents.reverb.writeSettingsReadingPosition
import app.smallthingz.nativecomponents.reverb.settingsReadingPositionState
import app.smallthingz.nativecomponents.reverb.retainedSettingsReadingPosition

import app.smallthingz.nativecomponents.reverb.NativeSettingsCurveModel

import app.smallthingz.nativecomponents.reverb.NativeScreen
import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import app.smallthingz.nativecomponents.reverb.NativeSettingsCreationReveal
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileRowModel
import app.smallthingz.nativecomponents.reverb.NotificationDurationCommit
import app.smallthingz.nativecomponents.reverb.SelectorBufferAdmission
import app.smallthingz.nativecomponents.reverb.SettingsBackConfirmation
import app.smallthingz.nativecomponents.reverb.recordingAudioReadPermission
import app.smallthingz.nativecomponents.reverb.supportsAllFilesAccess
import app.smallthingz.nativecomponents.reverb.PlayerTime
import app.smallthingz.nativecomponents.reverb.PlayerTime.quickTileRepresentableSeconds
import android.content.Context
import kotlin.math.roundToLong
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import java.util.UUID
import androidx.lifecycle.lifecycleScope

/** A stale mounted radio may outlive its opening until the next window traversal. */
internal data class NativeTileBufferBinding(val tiles: NativeQuickSettingsTilesOwner, val inline: NativeQuickTileInlineOwner) :
    SelectorBufferAdmission {
    override fun isCurrent() = tiles.inline === inline && tiles.editorState.target === inline.target &&
        tiles.editorState.deleting == null && inline.enabled
}

internal class NativeSettingsScreen(private val host: NativeScreenHost) : NativeScreen<NativePage> {
    private val activity get() = host.activity
    private var restored: Bundle? = null
    private var observingFocus = false
    private val loadingFocus = android.view.ViewTreeObserver.OnWindowFocusChangeListener {
        if (active && owner?.state?.hydrationPending == true) host.invalidate()
    }
    private var active = false
    private var closed = false
    private var pickerKey = UUID.randomUUID().toString()
    private var picker: ActivityResultLauncher<Uri?>? = null
    private var readyToLeave = false
    private var handlingBack = false
    private var position: IntArray? = null
    private var positionSubject: String? = null
    private var sectionRows = emptyList<String>()
    private var restorePosition = false
    private var raw = Bundle()
    private var canonical = Bundle()
    private var pressedSampleId: Long? = null
    private class FitSession(val activation: Any, var revision: Long, var config: SilenceGateConfig)
    private var clearanceSession: FitSession? = null
    private var selectedPoint = 1
    private var pendingRetentionTarget: ReverbService.BufferSlot? = null
    private val invalidBack = SettingsBackConfirmation()
    private var invalidBackHint = false
    private var owner: NativeSettingsOwner? = null
    private var tiles: NativeQuickSettingsTilesOwner? = null
    private var form: NativeFormEntries<NativeItem, NativePage>? = null
    private var compression: CompressionPublication? = null
    private var tileDraft: QuickSettingsTileEditorTarget? = null
    private var creationReveal: NativeSettingsCreationReveal<QuickSettingsTileEditorTarget>? = null

    override fun restoreState(state: Bundle) {
        restored = Bundle(state).apply {
            if (owner == null) {
                val handoff = restoredSettingsDirectoryPicker(state, UUID.randomUUID().toString())
                pickerKey = handoff.launcherKey
                val savedPicker = handoff.savedPicker
                if (savedPicker != null) putSerializable("picker", ArrayList(savedPicker))
                else remove("picker")
                // Keep the pair coherent even if saved again before start.
                putString(DIRECTORY_KEY, pickerKey)
            }
        }
        position = restoredSettingsReadingPosition(state)
        positionSubject = restoredSettingsReadingSubject(state)
        restorePosition = position != null
        pendingRetentionTarget = ReverbService.BufferSlot.entries.firstOrNull {
            it.storageCode.toInt() == state.getInt("buffer_target", -1)
        }
        raw = state.getBundle("rawEditors") ?: Bundle()
        canonical = state.getBundle("editorModels") ?: Bundle()
        selectedPoint = state.getInt("curvePoint", 1)
    }

    override fun saveState() = Bundle(restored ?: Bundle()).apply {
        putInt("buffer_target", pendingRetentionTarget?.storageCode?.toInt() ?: -1)
        val reading = currentPosition()
        writeSettingsReadingPosition(this, reading, currentReadingSubject(reading))
        putString(DIRECTORY_KEY, pickerKey)
        owner?.let { discardInactiveEditorOverrides(it); syncTileDraft(it) }
        if (owner?.state?.active == false) {
            // A retained live attempt may still own these strings, but a new panel does not.
            remove("rawEditors")
            remove("editorModels")
        } else {
            putBundle("rawEditors", Bundle(raw))
            putBundle("editorModels", Bundle(canonical))
        }
        putInt("curvePoint", selectedPoint)
        owner?.let {
            putSerializable("draft", ArrayList(it.saveDraft()))
            putSerializable("picker", ArrayList(it.saveDirectoryPicker()))
            val tile = it.saveTileEditor()
            putSerializable("tile", ArrayList(tile))
            if (tile.isEmpty()) {
                getBundle("rawEditors")?.remove("tile.seconds")
                getBundle("editorModels")?.remove("tile.seconds")
            }
        }
    }

    @Suppress("DEPRECATION", "UNCHECKED_CAST")
    private fun restoredList(key: String) = restored?.getSerializable(key) as? ArrayList<Any>

    private fun tileInputs(o: NativeSettingsOwner) = NativeQuickTilesInputs(o.state.active && active,
        o.state.interactionReady && !o.state.persisting, o.tileCapacityDraftReady(), o.state.editRevision)

    override fun start() {
        active = true
        if (!observingFocus) {
            activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(loadingFocus)
            observingFocus = true
        }
        if (owner == null) {
            val o = NativeSettingsOwner(activity, activity.window.decorView, activity.lifecycle, activity.lifecycleScope,
                initiallyActive = true, savedDraft = restoredList("draft").orEmpty(),
                savedDirectoryPicker = restoredList("picker"), savedTileEditor = restoredList("tile"),
                isPanelActive = { !closed && host.isCurrentRoute }, onThemePreview = host::previewTheme,
                releaseInputFocus = {
                    // The retained owner may finish work after its panel stops owning input.
                    if (active && !closed && host.isCurrentRoute) activity.currentFocus?.clearFocus()
                },
                launchDirectory = { initial -> checkNotNull(picker).launch(initial) },
                onBack = {
                    if (active && !closed && host.isCurrentRoute) {
                        readyToLeave = true
                        if (!handlingBack) host.closeAfterSettingsAction()
                    }
                })
            owner = o
            o.resetRawBackOnPause = ::clearInvalidBackConfirmation
            picker = registerSettingsDirectoryResult(activity.activityResultRegistry, pickerKey, o::receiveDirectoryResult)
            restored = null
            val t = NativeQuickSettingsTilesOwner(activity, activity.lifecycle, activity.lifecycleScope,
                o.quickTileEditorState, tileInputs(o), o::tileActionAdmission, o::tileActionRevision,
                o::tileDraftAdmission, o::tileDraftRevision)
            tiles = t
            t.start { if (active) host.invalidate() }
            o.start {
                discardInactiveEditorOverrides(o)
                t.bind(tileInputs(o))
                if (active) host.invalidate()
            }
        } else {
            owner?.let {
                it.resetRawBackOnPause = ::clearInvalidBackConfirmation
                discardInactiveEditorOverrides(it)
                it.setActive(true)
                tiles?.bind(tileInputs(it))
            }
        }
        host.invalidate()
    }

    override fun page(): NativePage {
        val result = NativeFormEntries(activity.getString(R.string.settings_title), NativePage)
        form = result
        val o = owner
        val dirty = o?.state?.hasUnsavedChanges == true
        val ready = o != null && o.state.hydrated && o.state.interactionReady
        val activation = o?.state?.activation
        val target = o?.quickTileEditorState?.target
        val child = o?.quickTileEditorState?.editorOpen == true
        val hasInvalid = invalidEditors(o)
        val undo = dirty || hasInvalid
        val toolbarEnabled = ready || o?.canUseHydrationToolbarBack() == true
        result.button(if (undo) "undo" else "nav:back", activity.getString(if (undo) R.string.undo else R.string.back),
            enabled = toolbarEnabled) {
            if (o?.state?.activation !== activation || o?.quickTileEditorState?.target !== target ||
                (o?.quickTileEditorState?.editorOpen == true) != child) return@button
            if (undo) {
                if (!child && o != null && !o.calibration.running && !o.state.persisting &&
                    !o.notificationDurationInteraction.pending) {
                    raw.clear()
                    canonical.clear()
                    if (dirty) o.navigationAction(o.state.activation)
                } else o?.navigationAction(o.state.activation)
            } else if (activity.window.decorView.hasWindowFocus() &&
                (o?.state?.interactionReady == true || o?.canUseHydrationToolbarBack() == true)) {
                activity.onBackPressedDispatcher.onBackPressed()
            }
        }
        result.button("save", activity.getString(R.string.done),
            enabled = ready && dirty && !hasInvalid && o?.settingsCommitBlocked == false) {
            if (o != null && activation != null && !invalidEditors(o)) o.done(activation)
        }
        if (o?.backHint != null || invalidBackHint) {
            result.text("back.hint", activity.getString(R.string.settings_back_discard_hint))
        }
        // Hydrated values remain visible during a fresh panel read; readiness only grants input.
        if (o == null || !o.state.hydrated) {
            compression = null
            if (active) result.text("loading", activity.getString(R.string.tiles_ui_loading))
            return result.page(editorsReady = false)
        }
        with(result) {
            val session = o.state.activation
            val value = o.snapshot
            val editable = ready && !o.state.persisting
            syncTileDraft(o)
            val warningRow = when {
                o.batteryOptimizationRestricted -> "restart.battery"
                o.resumeNotificationBlocked -> "restart.notifications"
                o.restartAccessMissing -> "restart.warning"
                else -> null
            }
            val nextRows = listOfNotNull(warningRow, "theme", "choice.mode", "audio.title", "tiles.title", "storage.title")
            if (!restorePosition && sectionRows.isNotEmpty() && sectionRows != nextRows) {
                val reading = currentPosition()
                positionSubject = currentReadingSubject(reading)
                position = reading
                restorePosition = reading != null
            }
            sectionRows = nextRows
            if (ready && pendingRetentionTarget != null) {
                position = intArrayOf(sectionRows.indexOf("choice.mode"), 0)
                positionSubject = settingsReadingSubject(sectionRows, position)
                restorePosition = true
                pendingRetentionTarget = null
            }
            if (ready && restorePosition) position?.let { saved ->
                val index = settingsReadingIndex(sectionRows, saved, positionSubject)
                if (index < 0) {
                    // Leave the stock viewport alone when this subject no longer exists.
                    if (sectionRows.isNotEmpty()) {
                        position = null
                        positionSubject = null
                        restorePosition = false
                    }
                    return@let
                }
                val afterTiles = index >= sectionRows.indexOf("tiles.title")
                val t = tiles
                val inline = t?.inline
                // Stored options and the restored editor both contribute to a trailing section's top.
                val tileListReady = t == null || t.options != null || t.failure != null
                val creationPending = child && target == null && o.quickTileEditorState.deleting == null
                if (!afterTiles || (tileListReady && !creationPending && (inline == null || tileGeometryReady(inline)))) {
                    // Keyed state keeps its subject; legacy numeric state retains the stock clamp.
                    val offset = settingsReadingOffset(saved, index, positionSubject)
                    position = intArrayOf(index, offset)
                    host.restoreViewport(sectionRows, index, offset)
                    restorePosition = false
                }
            }
            if (o.batteryOptimizationRestricted) button("restart.battery", activity.getString(R.string.background_use_restricted),
                activity.getString(R.string.background_review), enabled = ready) { o.reviewBattery(session) }
            if (o.resumeNotificationBlocked) button("restart.notifications", activity.getString(R.string.settings_resume_notification_blocked),
                activity.getString(R.string.settings_notification_access), enabled = ready) { o.reviewResumeNotifications(session) }
            if (o.restartAccessMissing) {
                text("restart.warning", activity.getString(R.string.settings_restart_access_missing))
                button("restart.overlay", activity.getString(R.string.settings_restart_access), enabled = ready) { o.reviewRestartAccess(session) }
            }
            text("theme", activity.getString(R.string.native_theme_title), heading = true)
            for (mode in AppThemeMode.entries) choice("option.theme.$mode", activity.getString(settingsThemeLabel(mode)),
                mode == value.themeMode, editable) { if (o.featureInputReady(session)) o.themeChanged(session, mode) }
            text("choice.mode", activity.getString(R.string.retention_mode_title), heading = true)
            for (mode in listOf(RetentionMode.TIME, RetentionMode.SIZE)) {
                choice("option.mode.$mode", activity.getString(settingsRetentionLabel(mode)),
                    mode == value.retentionMode, editable) { if (o.featureInputReady(session)) o.retentionModeChanged(session, mode) }
            }
            val d = o.state.displayed
            val e = o.errors
            val estimates = o.estimates
            if (value.retentionMode == RetentionMode.TIME) {
                edit("time.one", "${activity.getString(R.string.buffer_one_shot)} (H:MM:SS)", d.oneShotTimeText, editable, e.oneShotTime?.let { activity.getString(it) }) { o.oneShotTimeChanged(session, it) }
                text("estimate.one", settingsRetentionEstimate(activity, value.retentionMode, estimates.oneShotSizeMb, estimates.oneShotSeconds))
                edit("time.loop", "${activity.getString(R.string.retention_loop_label)} (H:MM:SS)", d.loopingTimeText, editable, e.loopingTime?.let { activity.getString(it) }) { o.loopingTimeChanged(session, it) }
                text("estimate.loop", settingsRetentionEstimate(activity, value.retentionMode, estimates.loopingSizeMb, estimates.loopingSeconds))
            } else {
                edit("size.one", "${activity.getString(R.string.buffer_one_shot)} (MiB)", d.oneShotSizeText, editable, e.oneShotSize?.let { activity.getString(it) }) { o.oneShotSizeChanged(session, it) }
                text("estimate.one", settingsRetentionEstimate(activity, value.retentionMode, estimates.oneShotSizeMb, estimates.oneShotSeconds))
                edit("size.loop", "${activity.getString(R.string.retention_loop_label)} (MiB)", d.loopingSizeText, editable, e.loopingSize?.let { activity.getString(it) }) { o.loopingSizeChanged(session, it) }
                text("estimate.loop", settingsRetentionEstimate(activity, value.retentionMode, estimates.loopingSizeMb, estimates.loopingSeconds))
            }
            listOfNotNull(e.oneShotTime, e.oneShotSize, e.loopingTime, e.loopingSize)
                .distinct().forEach { text("validation.$it", activity.getString(it)) }
            text("audio.title", activity.getString(R.string.recording_settings_title), heading = true)
            val audio = o.audioOptions
            choices(this, "channels", activity.getString(R.string.channel_mode_label), value.channelMode, audio.channels,
                { activity.getString(it.labelRes) }, editable) { o.channelChanged(session, it) }
            choices(this, "sample", activity.getString(R.string.sample_format_label), value.sampleFormat, PcmSampleFormat.entries,
                { activity.getString(it.labelRes) }, editable) { o.sampleFormatChanged(session, it) }
            choices(this, "rate", activity.getString(R.string.sample_rate_label), value.sampleRate, audio.rates,
                { "$it Hz" }, editable) { o.sampleRateChanged(session, it) }
            choices(this, "source", activity.getString(R.string.audio_source_label), value.source, audio.sources,
                { activity.getString(it.labelRes) }, editable) { o.sourceChanged(session, it) }
            choices(this, "route", activity.getString(R.string.input_route_label), value.route, audio.routes,
                { activity.getString(it.labelRes) }, editable) { o.routeChanged(session, it) }
            val flac = value.format == ExportFormat.FLAC
            toggle("flac", activity.getString(R.string.output_compression), flac, editable && (flac || value.sampleFormat == PcmSampleFormat.PCM_16)) {
                o.outputCompressionChanged(session, it)
            }
            publishCompression(this, o, ready)
            if (flac && value.sampleFormat != PcmSampleFormat.PCM_16) {
                text("flac.warning", activity.getString(R.string.flac_pcm_required))
            }
            val config = decodeSilenceGate(value.silenceGate)
            val revision = o.state.editRevision
            toggle("silence", activity.getString(R.string.silence_title), config.enabled, editable) {
                o.silenceChanged(session, config, revision, config.copy(enabled = it))
            }
            if (config.enabled) {
                val sampling = o.calibration
                val allowed = editable && value.silenceCalibrationInput() == o.state.baseline.silenceCalibrationInput()
                val histogram = decodeSilenceCalibrationHistogram(value.silenceHistogram)
                    ?.takeIf { it.input == value.silenceCalibrationInput() }
                val model = NativeSettingsCurveModel(config.points, selectedPoint.coerceIn(config.points.indices),
                    histogram?.peaks, minOf(SILENCE_MAX_HZ, (histogram?.measuredSampleRate ?: value.sampleRate) / 2), revision)
                interactive(NativeItem("curve.graph", activity.getString(R.string.silence_graph_description),
                    kind = "settings-curve", enabled = editable && !sampling.running, curve = model)) { payload ->
                    val edit = model.decodeEdit(payload) ?: return@interactive
                    if (o.state.editRevision != revision || !o.featureInputReady(session)) return@interactive
                    selectedPoint = edit.selected
                    if (edit.changed) o.silenceChanged(session, config, revision, config.copy(points = edit.points))
                }
                val label = when {
                    sampling.holding -> R.string.silence_release_to_finish
                    sampling.running -> R.string.common_cancel
                    else -> R.string.silence_calibrate
                }
                val sampleId = sampling.sampleId
                interactive(NativeItem("calibration.press", activity.getString(label),
                    value = if (sampling.holding) "holding" else if (sampling.running) "timed" else "idle", kind = "settings-calibration",
                    enabled = ready && (allowed || sampling.running), calibrationProgress = sampling.progress,
                    calibrationSampleId = sampleId)) { event ->
                    when (event) {
                        "down" -> pressedSampleId = if (allowed && o.beginHeldCalibration()) sampling.heldSampleId else null
                        "tap", "release", "cancel" -> {
                            val owned = pressedSampleId
                            pressedSampleId = null
                            if (owned != null && owned == sampling.heldSampleId) {
                                when (event) {
                                    "tap" -> sampling.completeTap()
                                    "release" -> sampling.finishHeld()
                                    else -> sampling.cancel()
                                }
                            }
                        }
                        "click" -> if (sampleId == sampling.sampleId && o.featureInputReady(session)) {
                            if (sampling.running) sampling.cancel() else if (allowed) o.beginTimedCalibration()
                        }
                    }
                }
                val clearanceText = editorText("clearance", config.clearanceDb.toString())
                val fit = clearanceSession?.takeIf { it.activation === session && it.revision == revision && it.config == config }
                    ?: FitSession(session, revision, config).also { clearanceSession = it }
                fun acceptsFit() = clearanceSession === fit && o.featureInputReady(session) && !o.calibration.running &&
                    o.state.editRevision == fit.revision && decodeSilenceGate(o.snapshot.silenceGate) == fit.config
                fun setFit(db: Float) {
                    if (db !in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB || !acceptsFit()) return
                    val previous = fit.config
                    val revisionBefore = fit.revision
                    val points = histogram?.let { sampledSilenceCurve(it.peaks, model.maximumHz, db) } ?: previous.points
                    val next = previous.copy(clearanceDb = db, points = points)
                    // SettingsDraftController.edited increments once, then publishes synchronously.
                    // Claim just that revision so a reentrant bind can keep this pointer.
                    fit.config = next
                    fit.revision = revisionBefore + 1
                    o.silenceChanged(session, previous, revisionBefore, next)
                    if (o.state.editRevision == fit.revision && decodeSilenceGate(o.snapshot.silenceGate) == next) {
                        forgetEditor("clearance")
                    } else if (clearanceSession === fit) clearanceSession = null
                }
                interactive(NativeItem("clearance.fit", activity.getString(R.string.silence_fit_description),
                    config.clearanceDb.toString(), "settings-clearance", enabled = editable && !sampling.running, clearanceSession = fit)) {
                    it.toFloatOrNull()?.let(::setFit)
                }
                // Preserve text and selection restored from the earlier numeric editor.
                if (raw.containsKey("clearance")) {
                    val error = if ((clearanceText.toFloatOrNull() ?: Float.NaN) in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB) null
                        else "Enter a clearance from $SILENCE_MIN_CLEARANCE_DB to $SILENCE_MAX_CLEARANCE_DB dB."
                    edit("clearance", "Clearance (dB)", clearanceText, editable && !sampling.running, error) { input ->
                        if (acceptsFit()) {
                            val db = input.toFloatOrNull()
                            if (db != null && db in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB) setFit(db)
                            else remember("clearance", input, fit.config.clearanceDb.toString())
                        }
                    }
                    error?.let { text("clearance.error", it) }
                }
                if (sampling.running) text("calibration.elapsed", activity.getString(R.string.silence_sampling),
                    formatSavedRecordingDuration(activity, sampling.elapsedMillis))
                else if (!allowed && editable) text("calibration.unavailable", activity.getString(R.string.silence_apply_input_first))
                o.calibration.error?.let { text("calibration.error", it) }

            }
            toggle("quick.save", activity.getString(R.string.feature_notification_save), value.quickSaveEnabled, editable) {
                o.notificationEnabledChanged(session, it)
            }
            if (value.quickSaveEnabled) {
                val max = notificationLimit(value)
                val durationText = editorText("quick.duration", value.quickSaveSeconds.toString())
                val durationError = if (raw.containsKey("quick.duration") && (durationText.toIntOrNull() ?: 0) !in 1..max) {
                    "Enter a duration from 1 to $max seconds."
                } else null
                val readOwner = { if (!ready) null else o.notificationEditRevision()?.takeIf {
                    active && !closed && host.isCurrentRoute && owner === o &&
                        o.state.activation === session && o.quickTileEditorState.deleting == null
                } }
                val model = NativeSettingsDurationModel(o.notificationDurationInteraction,
                    value.quickSaveSeconds, max, o.state.editRevision, readOwner,
                    change = { seconds ->
                        if (readOwner() == null) null else {
                            o.notificationSecondsChanged(seconds)
                            forgetEditor("quick.duration")
                            readOwner()?.let { NotificationDurationCommit(o.snapshot.quickSaveSeconds, it) }
                        }
                    }, interactionChanged = o::childInteractionChanged)
                interactive(NativeItem("quick.duration", activity.getString(R.string.range_export_duration),
                    durationText, "settings-duration", editable, validationError = durationError,
                    settingsDuration = model)) {
                    // Older publishers used a raw-string action. Keep its draft repair/restore contract.
                    if (readOwner() == null || model.interaction.pending) return@interactive
                    val seconds = it.toIntOrNull()
                    remember("quick.duration", it, if (seconds != null && seconds in 1..max) seconds.toString() else o.snapshot.quickSaveSeconds.toString())
                    if (seconds != null && seconds in 1..max && o.notificationEditRevision() != null) {
                        o.notificationSecondsChanged(seconds)
                        o.childInteractionChanged()
                    }
                }
                durationError?.let { text("quick.duration.error", it) }
            }
            val choice = o.autoStartChoice
            val description = when {
                choice.unavailable -> R.string.auto_start_unavailable
                choice.permissionPending -> R.string.auto_start_permission_pending
                choice.enabled && o.restartAccessMissing -> R.string.auto_start_permission_missing
                else -> R.string.auto_start_summary
            }
            toggle("restart.auto", activity.getString(R.string.auto_start_title), choice.permissionPending || choice.enabled,
                ready && choice.loaded && !choice.saving,
                activity.getString(description)) { o.autoStartChanged(session, it) }
            text("tiles.title", activity.getString(R.string.tiles_ui_title), heading = true)
            tiles?.let { tilePage(this, o, it, ready) }
            text("storage.title", activity.getString(R.string.storage_settings_title), heading = true)
            storageDirectory(activity, o.exportPathText, value.exportDirectoryUri != null, editable,
                canMove = ready && o.canMove && !o.settingsCommitBlocked,
                onDefault = { if (o.snapshot.exportDirectoryUri != null) o.useDefaultDirectory(session) },
                onChoose = { o.chooseDirectory(session) },
                onMove = { o.moveExistingRecordings(session) }, defaultEnabled = ready)
            if (supportsAllFilesAccess()) button("access.files", activity.getString(R.string.all_files_access_settings), if (o.allFilesAllowed) activity.getString(R.string.onboarding_allowed) else activity.getString(R.string.state_off), enabled = ready) {
                o.reviewAllFilesAccess(session)
            }
            if (!o.allFilesAllowed && recordingAudioReadPermission() != null)
                button("access.audio", activity.getString(R.string.audio_read_access_settings), if (o.audioReadAllowed) activity.getString(R.string.onboarding_allowed) else activity.getString(R.string.state_off), enabled = ready) {
                    o.reviewAudioReadAccess(session)
                }
        }
        return result.page(editorsReady = ready && !o.state.persisting && o.quickTileEditorState.deleting == null)
            .copy(settingsCreationReveal = creationReveal.takeIf { ready })
    }

    private fun currentPosition() = if (restorePosition) position else host.viewportPosition(sectionRows) ?: position

    /** Only this viewport survives a committed Settings pop. The next screen has new input owners. */
    fun readingPositionState(): Bundle? {
        val reading = currentPosition()
        return settingsReadingPositionState(reading, currentReadingSubject(reading))
    }

    private fun currentReadingSubject(reading: IntArray?): String? =
        if (restorePosition) positionSubject else settingsReadingSubject(sectionRows, reading)

    private fun tileGeometryReady(inline: NativeQuickTileInlineOwner) =
        inline.capacity != null || inline.message != null || !inline.durationSubmissionAllowed

    private fun discardInactiveEditorOverrides(o: NativeSettingsOwner) {
        if (raw.isEmpty && canonical.isEmpty) return
        val current = o.state
        // The controller preserves the parent draft while a UI persistence attempt is unresolved.
        if (!current.active && !current.persisting) {
            raw.clear()
            canonical.clear()
        }
    }

    private fun syncTileDraft(o: NativeSettingsOwner) {
        val target = o.quickTileEditorState.target
        if (tileDraft !== target || !o.quickTileEditorState.editorOpen) {
            // A restored raw value belongs to the first restored target. A later opening starts fresh.
            if (tileDraft != null || target == null) forgetEditor("tile.seconds")
            tileDraft = target
        }
        if (creationReveal?.target !== target) {
            creationReveal?.cancel()
            creationReveal = null
        }
    }

    private fun forgetEditor(id: String) {
        raw.remove(id)
        canonical.remove(id)
    }

    private fun remember(id: String, text: String, model: String) {
        raw.putString(id, text)
        canonical.putString(id, model)
    }

    private fun editorText(id: String, model: String): String {
        if (canonical.getString(id) == model) return raw.getString(id) ?: model
        raw.remove(id)
        canonical.remove(id)
        return model
    }

    private class CompressionPublication(state: SettingsDraftPresentation, val enabled: Boolean) {
        val id = "compression.level.${UUID.randomUUID()}"
        val activation = state.activation
        private val outputRevision = state.outputSelectionRevision
        var revision = state.editRevision
        var level = state.displayed.snapshot.flacCompression

        fun matches(state: SettingsDraftPresentation) = state.activation === activation &&
            state.outputSelectionRevision == outputRevision && state.editRevision == revision &&
            state.displayed.snapshot.flacCompression == level
    }

    private fun publishCompression(form: NativeFormEntries<NativeItem, NativePage>, o: NativeSettingsOwner, ready: Boolean) {
        val state = o.state
        val value = state.displayed.snapshot
        if (value.format != ExportFormat.FLAC) {
            compression = null
            return
        }
        val editable = ready && !state.persisting && value.sampleFormat == PcmSampleFormat.PCM_16
        val publication = compression?.takeIf { it.enabled == editable && it.matches(state) }
            ?: CompressionPublication(state, editable).also { compression = it }
        val shown = value.flacCompression.takeIf(::validFlacCompression) ?: DEFAULT_FLAC_COMPRESSION
        form.interactive(NativeItem(publication.id, activity.getString(R.string.compression_level),
            shown.toString(), "compression-slider", enabled = editable, editorRestoreKey = publication.id)) { raw ->
            val level = raw.toIntOrNull() ?: return@interactive
            if (!validFlacCompression(level) || raw != level.toString()) return@interactive
            val live = o.state
            val snapshot = live.displayed.snapshot
            if (compression !== publication || !publication.matches(live) ||
                !o.featureInputReady(publication.activation) || !active || closed || !host.isCurrentRoute ||
                o.quickTileEditorState.deleting != null || snapshot.format != ExportFormat.FLAC ||
                snapshot.sampleFormat != PcmSampleFormat.PCM_16 || snapshot.flacCompression == level) return@interactive
            // edited() increments once and can synchronously republish before this call returns.
            publication.revision = live.editRevision + 1
            publication.level = level
            o.compressionLevelChanged(publication.activation, level)
        }
    }

    private fun notificationLimit(value: SettingsSnapshot): Int =
        exportDurationLimitExactSeconds(requireNotNull(value.format), ExportCodec.PCM_16,
            value.sampleRate, requireNotNull(value.channelMode).channelCount, value.sampleFormat)
            .toInt().coerceIn(1, 86_400)

    private fun invalidEditors(o: NativeSettingsOwner?): Boolean {
        if (o == null || !o.state.hydrated || !o.state.interactionReady) return false
        val value = o.snapshot
        val config = decodeSilenceGate(value.silenceGate)
        if (config.enabled && (editorText("clearance", config.clearanceDb.toString()).toFloatOrNull() ?: Float.NaN)
            !in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB) return true
        if (!value.quickSaveEnabled || !raw.containsKey("quick.duration")) return false
        val seconds = editorText("quick.duration", value.quickSaveSeconds.toString()).toIntOrNull()
        return seconds == null || seconds !in 1..notificationLimit(value) || seconds != value.quickSaveSeconds
    }

    private fun <T : Any> choices(form: NativeFormEntries<NativeItem, NativePage>, id: String, label: String, current: T?,
                                   items: List<T>, display: (T) -> String, enabled: Boolean, apply: (T) -> Unit) {
        if (items.size < 2) return
        val keys = items.map { if (it is Enum<*>) it.name else it.toString() }
        val dropdown = NativeSettingsDropdownModel(keys, items.map(display), items.indexOf(current))
        form.interactive(NativeItem("choice.$id", label, current?.let(display).orEmpty(),
            kind = "settings-dropdown", enabled = enabled && dropdown.selected >= 0, dropdown = dropdown)) { key ->
            items.getOrNull(keys.indexOf(key))?.let(apply)
        }
    }

    private fun bufferLabel(slot: ReverbService.BufferSlot) = activity.getString(when (slot) {
        ReverbService.BufferSlot.ONE_SHOT -> R.string.buffer_one_shot
        ReverbService.BufferSlot.LOOPING -> R.string.buffer_loop
    })

    private fun tilePage(form: NativeFormEntries<NativeItem, NativePage>, o: NativeSettingsOwner, t: NativeQuickSettingsTilesOwner, ready: Boolean) = with(form) {
        val deleting = t.editorState.deleting
        val inline = t.inline
        if (deleting != null) {
            val suffix = "${deleting.option.slot}.${deleting.option.revision}.${deleting.openingId}"
            val cancel = NativeItem("tile.cancel.$suffix", activity.getString(R.string.common_cancel),
                enabled = ready && !t.editorState.deletingBusy)
            val delete = NativeItem("tile.confirm.$suffix", activity.getString(R.string.tiles_ui_delete),
                enabled = ready && t.canConfirmDelete(deleting, sheetReady = true))
            confirmation(activity.getString(R.string.tiles_ui_delete),
                activity.getString(R.string.tiles_ui_delete_confirmation), listOf(
                    cancel to { t.dismissDelete(deleting) },
                    delete to { t.confirmDelete(deleting, sheetReady = true) },
                ), dismissId = cancel.id, destructiveId = delete.id)
        }
        val entries = t.options
        val rowEnabled = ready && t.interactive && !t.editorState.editorOpen && t.failure == null
        for (option in entries.orEmpty()) {
            val id = "${option.slot}.${option.revision}"
            val added = quickSaveTileAddedState(option, t.observations)
            val status = when (added) {
                QuickSaveTileAddedState.ADDED -> R.string.tiles_ui_added
                QuickSaveTileAddedState.NOT_ADDED -> R.string.tiles_ui_not_added
                QuickSaveTileAddedState.UNKNOWN -> R.string.tile_state_unavailable
            }
            val pinAction = when (added) {
                QuickSaveTileAddedState.ADDED -> NativeSettingsTileRowModel.PIN_NONE
                QuickSaveTileAddedState.NOT_ADDED -> NativeSettingsTileRowModel.PIN_ADD
                QuickSaveTileAddedState.UNKNOWN -> NativeSettingsTileRowModel.PIN_SETUP
            }
            tileCaption("tile.$id", bufferLabel(option.buffer), NativeSettingsTileRowModel(
                looping = option.buffer == ReverbService.BufferSlot.LOOPING,
                amount = option.amount,
                unit = option.unit.symbol,
                duration = formatDurationInput(option.seconds),
                pinAction = pinAction,
                slotLabel = activity.getString(R.string.tile_slot_label, option.slot + 1),
                statusLabel = activity.getString(status),
            ))
            if (pinAction != NativeSettingsTileRowModel.PIN_NONE) {
                val label = if (pinAction == NativeSettingsTileRowModel.PIN_ADD) R.string.tiles_ui_add else R.string.tiles_ui_setup
                button("tile.pin.$id", activity.getString(label), enabled = rowEnabled) { t.add(option) }
            }
            button("tile.delete.$id", activity.getString(R.string.tiles_ui_delete), enabled = rowEnabled) { t.requestDelete(option) }
        }
        if (entries == null && t.failure == null) text("tile.loading", activity.getString(R.string.tiles_ui_loading))
        if (inline != null) {
            val bufferBinding = NativeTileBufferBinding(t, inline)
            for (slot in ReverbService.BufferSlot.entries) {
                interactive(NativeItem("tile.buffer.$slot", bufferLabel(slot), kind = "choice",
                    enabled = ready && inline.enabled, checked = inline.target.buffer == slot, tileBuffer = bufferBinding)) {
                    if (bufferBinding.isCurrent()) inline.selectBuffer(slot)
                }
            }
            val field = settingsTileDurationField(inline.durationSubmissionAllowed, inline.capacity?.maximumSeconds,
                inline.message, inline.target.seconds)
            val maximum = field.maximum
            field.status?.let { text("tile.capacity.status", activity.getString(it)) }
            val secondsText = editorText("tile.seconds", inline.target.seconds.toString())
            val shownSeconds = secondsText.toIntOrNull()
            val tileError = if (maximum != null && raw.containsKey("tile.seconds") && (shownSeconds == null || shownSeconds !in 1..maximum ||
                    shownSeconds != quickTileRepresentableSeconds(shownSeconds))) {
                activity.getString(R.string.tile_duration_invalid)
            } else null
            if (maximum != null) {
                val readOwner = { if (!ready) null else inline.wheelOwner(maximum)?.takeIf {
                    active && !closed && host.isCurrentRoute && t.inline === inline &&
                        t.editorState.deleting == null
                } }
                val model = NativeSettingsDurationModel(inline.durationInteraction,
                    inline.target.seconds, maximum, inline.target.wheelOwner(inline.renderedRevision),
                    readOwner, change = { seconds ->
                        if (readOwner() == null) null else inline.changeSeconds(seconds, maximum)?.also {
                            forgetEditor("tile.seconds")
                        }
                    }, interactionChanged = inline::interactionChanged, step = PlayerTime::quickTileStepSeconds)
                interactive(NativeItem("tile.seconds", activity.getString(R.string.range_export_duration),
                    secondsText, "settings-duration", ready && inline.enabled && inline.capacityReady,
                    validationError = tileError, settingsDuration = model)) {
                    if (readOwner() == null || model.interaction.pending) return@interactive
                    val seconds = it.toIntOrNull()
                    val valid = seconds != null && seconds in 1..maximum && seconds == quickTileRepresentableSeconds(seconds)
                    remember("tile.seconds", it, if (valid) seconds.toString() else inline.target.seconds.toString())
                    if (seconds != null && valid) {
                        inline.changeSeconds(seconds, maximum)
                        inline.interactionChanged()
                    }
                }
            }
            if (field.reduceDuration) text("tile.capacity.reduce",
                activity.getString(R.string.tiles_ui_reduce_duration, formatDurationInput(inline.target.seconds)))
            tileError?.let { text("tile.seconds.error", it) }
            inline.message?.let { text("tile.message", it) }
            button("tile.save", activity.getString(if (inline.shortened == null) R.string.tiles_ui_save else R.string.tiles_ui_save_anyway),
                enabled = ready && inline.saveEnabled && shownSeconds == inline.target.seconds) {
                if (t.inline === inline && inline.saveEnabled &&
                    editorText("tile.seconds", inline.target.seconds.toString()).toIntOrNull() == inline.target.seconds) inline.save()
            }
            button("tile.cancel", activity.getString(R.string.common_cancel), enabled = ready && !inline.target.busy) {
                if (t.inline === inline && o.featureInputReady() && t.editorState.deleting == null) inline.dismiss()
            }
        } else if (entries != null && entries.size < QUICK_SAVE_TILE_COUNT && t.failure == null) {
            button("tile.create", activity.getString(R.string.tiles_ui_create),
                enabled = rowEnabled && o.tileCapacityDraftReady()) {
                if (!t.editorState.editorOpen && t.options?.size?.let { it < QUICK_SAVE_TILE_COUNT } == true) {
                    t.openCreation()
                    t.inline?.let { opened ->
                        creationReveal = NativeSettingsCreationReveal(opened.target, ready = {
                            tileGeometryReady(opened)
                        }) {
                            active && !closed && host.isCurrentRoute && t.inline === opened &&
                                t.editorState.target === opened.target && t.editorState.deleting == null
                        }
                    }
                }
            }
        }
        if (!t.inputs.durationSubmissionAllowed) text("tile.apply", activity.getString(R.string.tiles_ui_apply_first))
        (t.failure ?: t.observationFailure)?.let { failure ->
            text("tile.failure", failure)
            button("tile.retry", activity.getString(R.string.tiles_ui_retry), enabled = ready && t.interactive, click = t::retry)
        }
    }

    private fun clearInvalidBackConfirmation() {
        invalidBack.reset()
        invalidBackHint = false
    }

    override fun action(id: String, value: String) {
        if (!active || closed || !host.isCurrentRoute) return
        clearInvalidBackConfirmation()
        form?.action(id, value)
        host.invalidate()
    }

    override val previewsRouteBack: Boolean
        get() {
            val o = owner ?: return false
            return !o.quickTileEditorState.editorOpen && !o.calibration.running &&
                !o.settingsCommitBlocked && !o.state.hasUnsavedChanges && !invalidEditors(o) &&
                (o.state.interactionReady || o.canUseHydrationToolbarBack())
        }

    override fun back(): Boolean {
        if (readyToLeave) return false
        val o = owner ?: return false
        handlingBack = true
        try {
            if (o.quickTileEditorState.editorOpen || o.calibration.running || o.state.persisting ||
                o.notificationDurationInteraction.pending) o.navigateBack(o.state.activation)
            else if (!o.state.hasUnsavedChanges && invalidEditors(o) &&
                !invalidBack.confirm(android.os.SystemClock.uptimeMillis(), o.state.editRevision)) {
                invalidBackHint = true
                activity.window.decorView.announceForAccessibility(activity.getString(R.string.settings_back_discard_hint))
            } else o.navigateBack(o.state.activation)
        } finally {
            handlingBack = false
        }
        host.invalidate()
        return !readyToLeave
    }

    private fun releaseLoadingFocus() {
        if (!observingFocus) return
        activity.window.decorView.viewTreeObserver.removeOnWindowFocusChangeListener(loadingFocus)
        observingFocus = false
    }

    override fun stop() {
        val reading = currentPosition()
        positionSubject = currentReadingSubject(reading)
        position = reading
        restorePosition = position != null
        active = false
        form = null
        clearanceSession = null
        compression = null
        creationReveal?.cancel()
        creationReveal = null
        releaseLoadingFocus()
        owner?.calibration?.takeIf { it.holding }?.cancel()
        clearInvalidBackConfirmation()
        owner?.let {
            // Activity suspension keeps the same panel/draft; route departure retires its activation.
            if (!host.isCurrentRoute) it.setActive(false)
            discardInactiveEditorOverrides(it)
            tiles?.bind(tileInputs(it))
        }
    }

    override fun close() {
        clearanceSession = null
        compression = null
        creationReveal?.cancel()
        creationReveal = null
        form = null
        releaseLoadingFocus()
        closed = true
        picker?.unregister()
        picker = null
        active = false
        tiles?.close()
        owner?.close()
        host.previewTheme(null)
    }

    companion object {
        private const val DIRECTORY_KEY = "native_settings_directory_result_key"

        fun readingPositionState(saved: Bundle?): Bundle? = retainedSettingsReadingPosition(saved)
    }
}

internal fun settingsThemeLabel(mode: AppThemeMode) = when (mode) {
    AppThemeMode.SYSTEM -> R.string.native_theme_system
    AppThemeMode.LIGHT -> R.string.native_theme_light
    AppThemeMode.DARK -> R.string.native_theme_dark
}

internal fun settingsRetentionLabel(mode: RetentionMode) = when (mode) {
    RetentionMode.SIZE -> R.string.retention_size_mode_label
    RetentionMode.TIME -> R.string.retention_time_label
}


internal fun settingsRetentionEstimate(context: Context, mode: RetentionMode, sizeMb: Double, seconds: Long): String =
    if (mode == RetentionMode.TIME) context.getString(R.string.retention_size_estimate,
        sizeMb.coerceAtLeast(0.0).roundToLong().toString())
    else context.getString(R.string.retention_time_estimate, formatRetentionMinutesEstimate(seconds))

internal data class SettingsTileDurationField(val maximum: Int?, val status: Int?, val reduceDuration: Boolean)

internal fun settingsTileDurationField(allowed: Boolean, capacity: Int?, error: String?, seconds: Int): SettingsTileDurationField {
    if (!allowed) return SettingsTileDurationField(null, null, false)
    if (capacity == null) return SettingsTileDurationField(null, R.string.tiles_ui_loading.takeIf { error == null }, false)
    if (capacity < 1) return SettingsTileDurationField(null, R.string.tiles_ui_unavailable, false)
    val maximum = quickTileRepresentableSeconds(capacity)
    return SettingsTileDurationField(maximum, null, seconds > maximum)
}

internal fun NativeFormEntries<NativeItem, NativePage>.storageDirectory(
    context: android.content.Context, path: String, custom: Boolean, editable: Boolean, canMove: Boolean,
    onDefault: () -> Unit, onChoose: () -> Unit, onMove: () -> Unit, defaultEnabled: Boolean = true,
) {
    text("directory", path)
    if (custom) button("directory.default", context.getString(R.string.default_folder), enabled = defaultEnabled, click = onDefault)
    button("directory.choose", context.getString(R.string.choose_folder), enabled = editable, click = onChoose)
    button("directory.move", context.getString(R.string.move_recordings), enabled = canMove, click = onMove)
}
