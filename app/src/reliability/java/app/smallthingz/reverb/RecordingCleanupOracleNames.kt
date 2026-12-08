package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.configureOwnedResourceOrRelease as supplierConfigureOwnedResourceOrRelease
import app.smallthingz.nativecomponents.reverb.runCleanupReportingThrowable as supplierRunCleanupReportingThrowable

// Names required by the byte-pinned RecordingInlinePlayerRenderer.kt. QA only.
internal typealias RecordingReadCleanup = app.smallthingz.nativecomponents.reverb.RecordingReadCleanup

internal inline fun <Owner> configureOwnedResourceOrRelease(
    owner: Owner,
    release: (Owner) -> Unit,
    configure: (Owner) -> Unit,
): Owner = supplierConfigureOwnedResourceOrRelease(owner, release, configure)

internal inline fun runCleanupReportingThrowable(
    cleanup: () -> Unit,
    onFailure: (Throwable) -> Unit,
) = supplierRunCleanupReportingThrowable(cleanup, onFailure)
