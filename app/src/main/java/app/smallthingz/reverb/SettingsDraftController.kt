package app.smallthingz.reverb

/**
 * Android binder for settings::draft. Retain exact immutable field objects and identity tokens;
 * publish a resolved snapshot before each reentrant platform callback.
 */
internal class SettingsDraftController(
    initiallyActive: Boolean,
    savedDraft: List<Any> = emptyList(),
    savedDirectoryPicker: List<Any>? = null,
    private val barrier: SettingsCommitBarrier = processSettingsCommitBarrier,
    private val isPanelActive: () -> Boolean,
    private val onChanged: (SettingsDraftPresentation) -> Unit,
    private val onThemePreview: (AppThemeMode?) -> Unit,
    private val onChildEditorReadiness: (active: Boolean, parentReady: Boolean) -> Unit,
) {
    private val restoration = SettingsDraftRestoration.restore(savedDraft)
    val retentionFields = SettingsRetentionFields()
    val directoryPicker = savedDirectoryPicker?.let(SettingsDirectoryPickerState::restore)
        ?: SettingsDirectoryPickerState(initiallyActive)

    // Only immutable platform payloads and exact object identities live here.
    // Rust authors the revision counters, merge, pending, read and save lifetime.
    private var activation = Any()
    private var baseline = SettingsSnapshot()
    private var displayed = SettingsUiDraft.normalized(baseline)
    private var silenceRaw: String? = null
    private var persistence: PersistenceAttempt? = null
    private var presentation: SettingsDraftPresentation? = null
    private val active get() = restoration.phase and 1 != 0
    private val hydrated get() = restoration.phase and 2 != 0
    private val ready get() = restoration.phase and 4 != 0
    private val saving get() = restoration.phase and 8 != 0
    private val retired get() = restoration.phase and 16 != 0
    private val acceptsEdits get() = restoration.phase and 64 != 0

    init {
        if (initiallyActive) restoration.send(ACTIVATE, true) else restoration.discard()
        directoryPicker.setPanelActive(initiallyActive)
    }

    val snapshot: SettingsSnapshot get() = displayed.snapshot
    val needsHydration get() = restoration.phase and 32 != 0
    val state: SettingsDraftPresentation
        get() = presentation ?: SettingsDraftPresentation(
            activation, active, hydrated, ready, saving, baseline, displayed, restoration.dirty,
            restoration.edit, restoration.output, restoration.calibration, silenceRaw,
        ).also { presentation = it }

    fun acceptsInput(renderedActivation: Any, panelIsActuallyActive: Boolean) =
        acceptsEdits && activation === renderedActivation && panelIsActuallyActive

    fun setActive(value: Boolean) {
        val action = restoration.send(ACTIVATE, value)
        if (action == IGNORE) return
        activation = Any()
        directoryPicker.setPanelActive(value)
        if (!value) restoration.release()
        settle(action)
    }

    suspend fun hydrate(
        readDurable: suspend () -> SettingsDraftBaseline,
        restoreFields: (SettingsUiDraft) -> SettingsUiDraft,
    ): SettingsDraftHydrationResult {
        val owner = restoration.activation
        val edit = restoration.edit
        if (restoration.send(BEGIN_READ) == IGNORE) return SettingsDraftHydrationResult.NOT_NEEDED
        if (presentation?.interactionReady != ready) presentation = null
        publish()
        val durable = barrier.readSettled(readDurable)
        val action = restoration.send(RESOLVE, durable.normalized.snapshot.autoStartAfterRestart, a = owner, b = edit)
        when (action) {
            RETIRED -> return SettingsDraftHydrationResult.RETIRED
            SUPERSEDED -> return SettingsDraftHydrationResult.SUPERSEDED
            REDRAW -> {
                presentation = null
                publish()
                return SettingsDraftHydrationResult.SUPERSEDED
            }
        }
        val hydration = restoration.bind(action, durable.normalized)
        baseline = hydration.baseline
        silenceRaw = durable.silenceRaw
        presentation = null // restoreFields can inspect the new baseline synchronously
        val next = if (hydration.restored) restoreFields(hydration.displayed) else hydration.displayed
        install(next, LOADED)
        onThemePreview(hydration.themePreview)
        applyDirectory()
        publish()
        return SettingsDraftHydrationResult.APPLIED
    }

    private fun install(next: SettingsUiDraft, event: Int, output: Boolean = false): Boolean {
        if (restoration.send(event, next.hasUnsavedChanges(baseline, retentionFields), output) == IGNORE) return false
        if (event != INSTALL || displayed !== next || presentation?.baseline !== baseline ||
            presentation?.originalSilenceRaw !== silenceRaw) presentation = null
        displayed = next
        return true
    }

    fun edited(next: SettingsUiDraft, explicitOutputChoice: Boolean = false) {
        if (install(next, EDIT, explicitOutputChoice)) publish()
    }

    fun previewTheme(mode: AppThemeMode) = onThemePreview(mode)
    fun undo(): Boolean = settle(restoration.send(UNDO))

    fun beginPersistence(): PersistenceAttempt? {
        if (restoration.send(BEGIN_SAVE) == IGNORE) return null
        return PersistenceAttempt().also { persistence = it; presentation = null; publish() }
    }

    fun submission(attempt: PersistenceAttempt, validatedDraft: SettingsUiDraft): Submission {
        check(persistence === attempt && install(validatedDraft, INSTALL))
        return Submission(attempt, activation, validatedDraft.snapshot, restoration.edit, restoration.output, silenceRaw)
    }

    fun committed(submission: Submission, committedFormat: ExportFormat,
        committedAutoStartAfterRestart: Boolean = submission.snapshot.autoStartAfterRestart): Boolean {
        check(persistence === submission.attempt)
        val durable = submission.snapshot.copy(format = committedFormat, autoStartAfterRestart = committedAutoStartAfterRestart)
        val merge = restoration.send(MERGE, a = submission.editRevision, b = submission.outputRevision)
        val next = when (merge) {
            NORMALIZE -> SettingsUiDraft.normalized(durable)
            CONVERGE, KEEP_CHOICE -> displayed.copy(snapshot = snapshot.copy(
                format = if (merge == KEEP_CHOICE) snapshot.format ?: ExportFormat.WAV else committedFormat,
                autoStartAfterRestart = committedAutoStartAfterRestart))
            else -> error("No current settings submission")
        }
        baseline = durable
        silenceRaw = submission.snapshot.silenceGate
        check(install(next, INSTALL)) // dirty and payload must be current before isPanelActive can reenter
        val visible = !retired && active && isPanelActive() && activation === submission.activation
        val action = restoration.send(PREVIEW, visible, snapshot.themeMode == durable.themeMode)
        if (action == RELEASE_PREVIEW) onThemePreview(null)
        publish()
        return !restoration.dirty
    }

    fun finishPersistence(attempt: PersistenceAttempt) {
        if (persistence !== attempt) return
        persistence = null
        presentation = null
        settle(restoration.send(FINISH))
    }

    private fun settle(action: Int): Boolean {
        if (action == IGNORE) return false
        presentation = null
        if (action == RESET || action == RESET_AND_CLEAR) {
            restoration.release()
            directoryPicker.retire()
            displayed = SettingsUiDraft.normalized(baseline)
            onThemePreview(baseline.themeMode)
        }
        if (action == CLEAR || action == RESET_AND_CLEAR) onThemePreview(null)
        publish()
        return true
    }

    fun receiveDirectoryResult(canonicalTreeUri: String?) {
        if (!isPanelActive()) directoryPicker.setPanelActive(false)
        directoryPicker.receiveResult(canonicalTreeUri)
        if (applyDirectory()) publish()
    }

    private fun applyDirectory(): Boolean {
        if (retired || !active || !isPanelActive()) return false
        val value = directoryPicker.takePendingResult(acceptsEdits) ?: return false
        return install(displayed.copy(snapshot = snapshot.copy(exportDirectoryUri = value)), EDIT)
    }

    fun saveDraft() = restoration.save(!retired && active && isPanelActive(), hydrated, saving, baseline) { displayed }
    fun saveDirectoryPicker() = directoryPicker.save()

    fun dispose() {
        if (restoration.send(RETIRE) == IGNORE) return
        presentation = null
        activation = Any()
    }

    private fun publish() {
        if (retired) return
        onChanged(state)
        onChildEditorReadiness(active, hydrated && ready)
    }

    internal class PersistenceAttempt internal constructor()
    internal class Submission internal constructor(
        internal val attempt: PersistenceAttempt,
        internal val activation: Any,
        val snapshot: SettingsSnapshot,
        internal val editRevision: Long,
        internal val outputRevision: Long,
        val originalSilenceRaw: String?,
    )
}

internal data class SettingsDraftBaseline(
    val normalized: SettingsUiDraft,
    val silenceRaw: String?,
)

internal data class SettingsDraftPresentation(
    val activation: Any,
    val active: Boolean,
    val hydrated: Boolean,
    val interactionReady: Boolean,
    val persisting: Boolean,
    val baseline: SettingsSnapshot,
    val displayed: SettingsUiDraft,
    val hasUnsavedChanges: Boolean,
    val editRevision: Long,
    val outputSelectionRevision: Long,
    val calibrationResetRevision: Int,
    val originalSilenceRaw: String?,
) {
    val hydrationPending: Boolean get() = active && !interactionReady
}

internal enum class SettingsDraftHydrationResult {
    APPLIED,
    SUPERSEDED,
    RETIRED,
    NOT_NEEDED,
}

// settings::draft::dispatch and Change. Inline codes keep the Android binder allocation-free.
private const val ACTIVATE = 1
private const val BEGIN_READ = 2
private const val RESOLVE = 3
private const val LOADED = 4
private const val EDIT = 5
private const val UNDO = 6
private const val BEGIN_SAVE = 7
private const val INSTALL = 8
private const val MERGE = 9
private const val PREVIEW = 10
private const val FINISH = 11
private const val RETIRE = 12
private const val IGNORE = 0
private const val RETIRED = 4
private const val SUPERSEDED = 5
private const val REDRAW = 6
private const val RESET = 7
private const val CLEAR = 8
private const val RESET_AND_CLEAR = 9
private const val NORMALIZE = 10
private const val CONVERGE = 11
private const val KEEP_CHOICE = 12
private const val RELEASE_PREVIEW = 13
