package app.smallthingz.reverb

/** Only a complete retained draft can bypass clean-panel durable hydration after a save. */
internal fun settingsRetainedDraftMayReleaseInteraction(
    active: Boolean,
    hydrated: Boolean,
    persisting: Boolean,
    hasUnsavedChanges: Boolean,
): Boolean = active && hydrated && !persisting && hasUnsavedChanges

internal fun settingsEditedDuringPersistence(submittedRevision: Long, currentRevision: Long): Boolean =
    submittedRevision != currentRevision

internal fun settingsShouldRehydrate(
    active: Boolean,
    persisting: Boolean,
    hasUnsavedChanges: Boolean,
): Boolean = active && !persisting && !hasUnsavedChanges

internal fun settingsSupersededHydrationMayReleaseInteraction(
    active: Boolean,
    persisting: Boolean,
    hasUnsavedChanges: Boolean,
): Boolean = active && !persisting && hasUnsavedChanges

/** A later output edit or Undo owns its value even when it returns to the submitted selection. */
internal fun reconcileSettingsOutputAfterCommit(
    currentFormat: ExportFormat,
    committedFormat: ExportFormat,
    submittedOutputRevision: Long,
    currentOutputRevision: Long,
): ExportFormat = if (submittedOutputRevision == currentOutputRevision) committedFormat else currentFormat
