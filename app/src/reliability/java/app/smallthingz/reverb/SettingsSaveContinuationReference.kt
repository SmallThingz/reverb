package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.runSettingsSaveContinuation as supplierRunSettingsSaveContinuation

// The byte-pinned Settings renderer is emitted into this reliability variant by the oracle generator.
internal suspend fun runSettingsSaveContinuation(
    submittedOwner: Any,
    persistSettings: suspend () -> Boolean,
    currentVisibleOwner: () -> Any?,
    onSaved: () -> Unit,
): Boolean = supplierRunSettingsSaveContinuation(submittedOwner, persistSettings, currentVisibleOwner, onSaved)
