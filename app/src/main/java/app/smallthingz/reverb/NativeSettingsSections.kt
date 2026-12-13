package app.smallthingz.reverb

import smallthingz.ui.common.ToggleState
import smallthingz.ui.common.DropdownContent
import smallthingz.ui.input.phase.NativeDragPointerChange
import smallthingz.ui.input.phase.NativeViewPhasePointerNode
import android.content.Context
import android.os.LocaleList
import android.view.View
import androidx.lifecycle.Lifecycle
import app.smallthingz.reverb.nativeui.*
import smallthingz.ui.reverb.settings.ReverbAudioActions
import smallthingz.ui.reverb.settings.ReverbAudioChoices
import smallthingz.ui.reverb.settings.ReverbAudioOptions
import smallthingz.ui.reverb.settings.ReverbSettingsToggle
import smallthingz.ui.reverb.settings.ReverbSettingsToggleRole
import smallthingz.ui.reverb.settings.ReverbRecordingPresentation
import smallthingz.ui.reverb.settings.ReverbRecordingSettingsView
import smallthingz.ui.reverb.settings.ReverbSettingsBackgroundWarningView
import smallthingz.ui.reverb.settings.ReverbThemeSelector
import kotlinx.coroutines.CoroutineScope

/** Reuse the typed model only. Every bind still reaches the Android fields
 * for theme, focus and open-popup reconciliation. */
internal class RecordingChoiceContent(private val text: (Int) -> String) {
    private val labels = HashMap<Int, String>()
    private val sampleRates = HashMap<Int, String>()
    private var previous: NativeSettingsAudioOptions? = null
    private var frame: ReverbAudioOptions<ChannelMode, PcmSampleFormat, AudioSourceMode, InputRouteMode>? = null

    fun invalidateLabels() {
        labels.clear()
        frame = null
    }

    private fun label(resource: Int) = labels.getOrPut(resource) { text(resource) }

    fun bind(value: SettingsSnapshot, options: NativeSettingsAudioOptions): ReverbAudioOptions<ChannelMode, PcmSampleFormat, AudioSourceMode, InputRouteMode> {
        val old = frame
        if (old != null && previous === options &&
            old.channels.selected == value.channelMode && old.format.selected == value.sampleFormat &&
            old.rate.selected == value.sampleRate && old.source.selected == value.source &&
            old.route.selected == value.route) return old
        return ReverbAudioOptions(
            DropdownContent(label(R.string.channel_mode_label),
                requireNotNull(value.channelMode), ChannelMode.entries) { label(it.labelRes) },
            DropdownContent(label(R.string.sample_format_label),
                value.sampleFormat, PcmSampleFormat.entries) { label(it.labelRes) },
            DropdownContent(label(R.string.sample_rate_label), value.sampleRate, options.rates) {
                sampleRates.getOrPut(it) { sampleRateLabel(it) }
            },
            DropdownContent(label(R.string.audio_source_label),
                requireNotNull(value.source), options.sources) { label(it.labelRes) },
            DropdownContent(label(R.string.input_route_label),
                requireNotNull(value.route), options.routes) { label(it.labelRes) },
        ).also { previous = options; frame = it }
    }
}

/** High bits retain the individual warning inputs, even when they share a row. */
@JvmInline
internal value class SectionChrome(val word: Int) {
    val editable get() = word and 1 != 0
    val warnFlac get() = word and 2 != 0
    val restartEnabled get() = word and 4 != 0
    val restartChecked get() = word and 8 != 0
    val restartDescription get() = when ((word ushr 4) and 3) {
        1 -> R.string.auto_start_unavailable
        2 -> R.string.auto_start_permission_pending
        3 -> R.string.auto_start_permission_missing
        else -> R.string.auto_start_summary
    }
    val showBackground get() = word and 64 != 0
    val allowMove get() = word and 128 != 0
}

/** Direct released section bindings; the list owns each keyed section's actual lifetime. */
internal class NativeSettingsSections(
    private val context: Context,
    private val owner: NativeSettingsOwner,
    private val environment: () -> ReverbViewEnvironment,
    private val lifecycle: Lifecycle,
    private val inputRoot: () -> View?,
    private val animationScope: CoroutineScope,
    private val parentInterested: (NativeDragPointerChange) -> Boolean,
    private val focusRetention: () -> ReverbService.BufferSlot?,
    private val deleteTargetChanged: (NativeQuickSettingsTilesOwner, QuickSettingsTileDeleteTarget?) -> Unit,
    private val structureChanged: () -> Unit,
) : SettingsSectionFactory {
    private var chrome = SectionChrome(-1)
    fun controls(): SectionChrome {
        val state = owner.state
        val choice = owner.autoStartChoice
        val value = state.displayed.snapshot
        val flags = (if (state.interactionReady) 1 else 0) or (if (state.persisting) 2 else 0) or
            (if (choice.loaded) 4 else 0) or (if (choice.enabled) 8 else 0) or
            (if (choice.permissionPending) 16 else 0) or (if (choice.unavailable) 32 else 0) or
            (if (owner.restartAccessMissing) 64 else 0) or (if (value.format == ExportFormat.FLAC) 128 else 0) or
            (if (value.sampleFormat == PcmSampleFormat.PCM_16) 256 else 0) or
            (if (owner.batteryOptimizationRestricted) 512 else 0) or (if (owner.resumeNotificationBlocked) 1024 else 0) or
            (if (owner.canMove) 2048 else 0) or (if (owner.settingsCommitBlocked) 4096 else 0)
        if (flags != chrome.word ushr 8) {
            chrome = SectionChrome((flags shl 8) or LibraryRouter.route(0x53540001, flags))
        }
        return chrome
    }

    private val recordings = ArrayList<Recording>(1)
    fun dismissAudioChoices() = recordings.forEach { it.dismissAudioChoice() }

    fun bindDetachedRecordingSections() {
        recordings.forEach { if (!it.view.isAttachedToWindow) it.bind() }
    }

    fun refreshCalibration() {
        // No list allocation in the common case. During replacement take a snapshot as before.
        if (recordings.size <= 1) recordings.firstOrNull()?.takeIf { it.view.isAttachedToWindow }?.refreshCalibration()
        else recordings.filter { it.view.isAttachedToWindow }.forEach { it.refreshCalibration() }
    }
    fun pointerNodes(view: View): List<NativeViewPhasePointerNode> {
        for (recording in recordings) {
            val nodes = recording.pointerNodes(view)
            if (nodes.isNotEmpty()) return nodes
        }
        return emptyList()
    }
    override fun create(key: SettingsSectionKey): NativeSettingsSection = when (key) {
        SettingsSectionKey.BACKGROUND -> background()
        SettingsSectionKey.THEME -> theme()
        SettingsSectionKey.RETENTION -> retention()
        SettingsSectionKey.RECORDING -> Recording().also { recordings.add(it) }
        SettingsSectionKey.QUICK_TILES -> tiles()
        SettingsSectionKey.STORAGE -> storage()
        SettingsSectionKey.AUTO_START -> error("Auto-start is owned by the Recording settings group")
    }

    private fun background(): NativeSettingsSection {
        var activation = owner.state.activation
        val body = ReverbSettingsBackgroundWarningView(context, environment(), inputRoot,
            owner.batteryOptimizationRestricted, owner.resumeNotificationBlocked, owner.restartAccessMissing,
            { owner.reviewBattery(activation) }, { owner.reviewResumeNotifications(activation) },
            { owner.reviewRestartAccess(activation) })
        return object : NativeSettingsSection {
            override val view = body
            override fun bind() {
                activation = owner.state.activation
                body.bind(environment(), owner.batteryOptimizationRestricted, owner.resumeNotificationBlocked,
                    owner.restartAccessMissing)
            }
            override fun close() = body.close()
        }
    }

    private fun theme(): NativeSettingsSection {
        val initial = owner.state
        var activation = initial.activation
        val body = ReverbThemeSelector(context, environment().theme,
            initial.displayed.snapshot.themeMode.toNativeThemeMode(),
            inputAllowed = { inputRoot() != null && owner.acceptsInput(activation) },
            onSelectionRequest = { owner.themeChanged(activation, it.toAppThemeMode()) })
        return object : NativeSettingsSection {
            override val view = body.view
            override fun bind() {
                val state = owner.state
                activation = state.activation
                body.bind(state.displayed.snapshot.themeMode.toNativeThemeMode(), environment().theme)
            }
            override fun close() = body.close()
        }
    }

    private fun retention(): NativeSettingsSection {
        var activation = owner.state.activation
        val firstEditor = SettingsRetentionInputView(context, environment())
        val secondEditor = SettingsRetentionInputView(context, environment())
        val firstLabel = context.getString(R.string.buffer_one_shot)
        val secondLabel = context.getString(R.string.retention_loop_label)
        val first = SettingsRetentionValueView(context, ReverbIcon.OneShot, firstLabel, firstEditor, environment())
        val second = SettingsRetentionValueView(context, ReverbIcon.Looping, secondLabel, secondEditor, environment())
        val body = SettingsRetentionSection(context, owner.snapshot.retentionMode, environment(), inputRoot,
            { owner.retentionModeChanged(activation, it) }, first, second)
        return object : NativeSettingsSection {
            override val view = body
            private var source: SettingsSnapshot? = null
            private var sourceMode: RetentionMode? = null
            // Cache only the ASCII number (fixed Locale.US), never Android's localized label.
            private var firstReadout = ""
            private var secondReadout = ""

            override fun bind() {
                val state = owner.state
                activation = state.activation
                val values = state.displayed
                val mode = values.snapshot.retentionMode
                val env = environment()
                val focus = focusRetention().takeIf { owner.acceptsInput(activation) }
                firstEditor.bind(
                    if (mode == RetentionMode.TIME) values.oneShotTimeText else values.oneShotSizeText,
                    mode, firstLabel, env, focus == ReverbService.BufferSlot.ONE_SHOT,
                    readCurrentRaw = {
                        val current = owner.state.displayed
                        if (current.snapshot.retentionMode == RetentionMode.TIME) current.oneShotTimeText else current.oneShotSizeText
                    },
                    onRawChanged = { owner.retentionChanged(activation, mode, true, it) },
                )
                secondEditor.bind(
                    if (mode == RetentionMode.TIME) values.loopingTimeText else values.loopingSizeText,
                    mode, secondLabel, env, focus == ReverbService.BufferSlot.LOOPING,
                    readCurrentRaw = {
                        val current = owner.state.displayed
                        if (current.snapshot.retentionMode == RetentionMode.TIME) current.loopingTimeText else current.loopingSizeText
                    },
                    onRawChanged = { owner.retentionChanged(activation, mode, false, it) },
                )
                val current = owner.snapshot
                if (current !== source || mode != sourceMode) {
                    firstReadout = current.retentionReadout(mode, true)
                    secondReadout = current.retentionReadout(mode, false)
                    source = current
                    sourceMode = mode
                }
                // A reentrant bind of the first row must not change its partner in this pass.
                val looping = secondReadout
                first.bind(mode, firstReadout, env)
                second.bind(mode, looping, env)
                val errors = owner.errors
                val error = if (mode == RetentionMode.TIME) errors.oneShotTime ?: errors.loopingTime
                    else errors.oneShotSize ?: errors.loopingSize
                body.bind(mode, error?.let(context::getString), env)
            }
            override fun close() {
                firstEditor.releaseCallbacks(); secondEditor.releaseCallbacks(); body.close()
            }
        }
    }

    private inner class Recording : NativeSettingsSection {
        private var activation = owner.state.activation
        private var optionLocales: LocaleList? = null
        private val audioContent = RecordingChoiceContent { context.getString(it) }
        private var silenceRaw: String? = null
        private var histogramRaw: String? = null
        private var silence = decodeSilenceGate(owner.snapshot.silenceGate)
        private var histogram: SilenceCalibrationHistogram? = null
        private var silenceDraft: SettingsDraftPresentation? = null
        private var silenceLocales: LocaleList? = null
        private var silenceFrame: SettingsSilenceState? = null
        private var silenceCallbacks: SettingsSilenceActions? = null
        private val choices = ReverbAudioChoices(
            context,
            environment().theme, audioState(),
            ReverbAudioActions(
                { owner.channelChanged(activation, it) },
                { owner.sampleFormatChanged(activation, it) },
                { owner.sampleRateChanged(activation, it) },
                { owner.sourceChanged(activation, it) },
                { owner.routeChanged(activation, it) },
            ), inputRoot,
            inputAllowed = { owner.acceptsInput(activation) && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
        )
        private val compression = SettingsOutputCompressionView(
            context, compressionState(), environment(), inputRoot, animationScope, parentInterested,
            { owner.outputCompressionChanged(activation, it) }, { owner.compressionLevelChanged(activation, it) },
        )
        private val skip = SettingsSilenceView(context, silenceState(), environment(), inputRoot,
            animationScope, silenceActions())
        private val notification = SettingsNotificationSaveView(
            context, notificationState(), environment(), inputRoot, lifecycle, owner.notificationDurationInteraction,
            { owner.notificationEnabledChanged(activation, it) }, owner::notificationSecondsChanged,
            owner::notificationEditRevision,
        )
        private val autoStart = ReverbSettingsToggle(context, environment().theme, autoStartState(),
            ReverbSettingsToggleRole.AUTO_START, inputRoot) { owner.autoStartChanged(activation, it) }
        override val view = ReverbRecordingSettingsView(context, choices, compression, skip, notification, autoStart.view,
            recordingPresentation(), environment().theme)

        override fun bind() {
            val state = owner.state
            activation = state.activation
            val env = environment()
            choices.bind(audioState(), env.theme)
            compression.bind(compressionState(), env)
            skip.bind(silenceState(), env, silenceActions())
            notification.callbacks(owner::notificationSecondsChanged, owner::notificationEditRevision,
                owner::childInteractionChanged)
            notification.bind(notificationState(), env)
            autoStart.bind(autoStartState(), env.theme)
            view.bind(recordingPresentation(), env.theme)
            structureChanged()
        }

        fun dismissAudioChoice() = choices.dismissDropdown()
        fun refreshCalibration() { skip.bind(silenceState(), environment(), silenceActions()) }
        fun pointerNodes(view: View): List<NativeViewPhasePointerNode> {
            compression.currentSlider?.let { if (it.pointerView === view) return it.pointerNodes }
            skip.calibrationPointerNode?.let { if (it.view === view) return listOf(it) }
            return emptyList()
        }

        private fun audioState(): ReverbAudioOptions<ChannelMode, PcmSampleFormat, AudioSourceMode, InputRouteMode> {
            val locales = context.resources.configuration.locales
            if (optionLocales != locales) {
                optionLocales = locales
                audioContent.invalidateLabels()
            }
            return audioContent.bind(owner.snapshot, owner.audioOptions)
        }
        private fun recordingPresentation(): ReverbRecordingPresentation {
            return ReverbRecordingPresentation(context.getString(R.string.recording_settings_title),
                if (controls().warnFlac)
                    context.getString(R.string.flac_pcm_required) else null)
        }
        private fun compressionState(): SettingsOutputCompressionState {
            val state = owner.state
            val value = state.displayed.snapshot
            return SettingsOutputCompressionState(
                value.format == ExportFormat.FLAC, value.flacCompression,
                controls().editable,
            )
        }
        private fun silenceState(): SettingsSilenceState {
            val state = owner.state
            val locales = context.resources.configuration.locales
            val previous = silenceFrame
            val calibration = owner.calibration
            if (state === silenceDraft && locales == silenceLocales && previous != null) {
                if (previous.calibrating == calibration.running && previous.holdingCalibration == calibration.holding &&
                    previous.calibrationProgress == calibration.progress && previous.calibrationError == calibration.error)
                    return previous
                return previous.copy(calibrating = calibration.running, holdingCalibration = calibration.holding,
                    calibrationProgress = calibration.progress, calibrationError = calibration.error)
                    .also { silenceFrame = it }
            }
            val value = state.displayed.snapshot
            if (silenceRaw != value.silenceGate) { silenceRaw = value.silenceGate; silence = decodeSilenceGate(value.silenceGate) }
            if (histogramRaw != value.silenceHistogram) {
                histogramRaw = value.silenceHistogram
                histogram = decodeSilenceCalibrationHistogram(value.silenceHistogram)
            }
            val input = value.silenceCalibrationInput()
            val measured = histogram?.takeIf { it.input == input }
            return SettingsSilenceState(
                config = silence,
                enabled = controls().editable,
                maximumHz = minOf(SILENCE_MAX_HZ,
                    (measured?.measuredSampleRate ?: value.sampleRate) / 2),
                sampledPeaks = measured?.peaks,
                calibrationAllowed = state.baseline.silenceCalibrationInput() == input,
                calibrating = owner.calibration.running,
                holdingCalibration = owner.calibration.holding,
                calibrationProgress = owner.calibration.progress,
                calibrationError = owner.calibration.error,
                calibrationUnavailableReason = context.getString(R.string.silence_apply_input_first),
            ).also {
                silenceDraft = state
                silenceLocales = locales
                silenceFrame = it
                silenceCallbacks = null
            }
        }
        private fun silenceActions(): SettingsSilenceActions {
            silenceCallbacks?.let { return it }
            val state = checkNotNull(silenceDraft)
            val token = state.activation
            val revision = state.editRevision
            val rendered = silence
            return object : SettingsSilenceActions {
                override fun configChanged(config: SilenceGateConfig) = owner.silenceChanged(token, rendered, revision, config)
                override fun calibrate() = owner.beginTimedCalibration()
                override fun beginHeld() = owner.beginHeldCalibration()
                override fun completeTap() = owner.calibration.completeTap()
                override fun finishHeld() = owner.calibration.finishHeld()
                override fun cancel() = owner.calibration.cancel()
            }.also { silenceCallbacks = it }
        }
        private fun notificationState(): SettingsNotificationSaveState {
            val state = owner.state
            val value = state.displayed.snapshot
            return SettingsNotificationSaveState(
                value.quickSaveEnabled, value.quickSaveSeconds,
                exportDurationLimitExactSeconds(requireNotNull(value.format), ExportCodec.PCM_16,
                    value.sampleRate, requireNotNull(value.channelMode).channelCount, value.sampleFormat)
                    .toInt().coerceIn(1, 86_400),
                controls().editable, state.editRevision,
            )
        }
        override fun close() {
            recordings.remove(this)
            var failure: Throwable? = null
            for (owned in listOf(choices, compression, skip, notification, autoStart)) try { owned.close() }
            catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error) }
            failure?.let { throw it }
        }
    }

    private fun tiles(): NativeSettingsSection {
        fun inputs(): NativeQuickTilesInputs {
            val state = owner.state
            return NativeQuickTilesInputs(state.active,
                controls().editable,
                owner.tileCapacityDraftReady(), state.editRevision)
        }
        val controller = NativeQuickSettingsTilesOwner(context, lifecycle, animationScope, owner.quickTileEditorState,
            inputs(), owner::tileActionAdmission, owner::tileActionRevision, owner::tileDraftAdmission, owner::tileDraftRevision)
        val body = SettingsQuickTilesView(context, controller, environment(), inputRoot,
            owner::childInteractionChanged, { deleteTargetChanged(controller, it) })
        return object : NativeSettingsSection {
            override val view = body
            override fun bind() { body.bind(inputs(), environment()); structureChanged() }
            override fun close() = body.close()
        }
    }

    private fun storage(): NativeSettingsSection {
        val initial = owner.state
        var activation = initial.activation
        fun state(current: SettingsDraftPresentation) = SettingsStorageState(
            owner.exportPathText, current.displayed.snapshot.exportDirectoryUri != null,
            controls().allowMove, current.persisting,
            supportsAllFilesAccess(), owner.allFilesAllowed,
            recordingAudioReadPermission() != null && !owner.allFilesAllowed, owner.audioReadAllowed)
        val body = SettingsStorageSection(context, state(initial), environment(), inputRoot,
            { owner.useDefaultDirectory(activation) }, { owner.chooseDirectory(activation) },
            { owner.moveExistingRecordings(activation) }, { owner.reviewAllFilesAccess(activation) },
            { owner.reviewAudioReadAccess(activation) })
        return object : NativeSettingsSection {
            override val view = body
            override fun bind() {
                val current = owner.state
                activation = current.activation
                body.bind(state(current), environment())
                structureChanged()
            }
            override fun close() = body.close()
        }
    }

    private fun autoStartState(): ToggleState {
        val chrome = controls()
        return ToggleState(context.getString(R.string.auto_start_title), chrome.restartChecked,
            chrome.restartEnabled, context.getString(chrome.restartDescription))
    }
}
