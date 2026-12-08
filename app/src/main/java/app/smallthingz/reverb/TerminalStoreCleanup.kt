package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure

/**
 * A terminal cleanup owns its failures independently of the retiring Service/UI binding.
 * Attempt every stage before reporting once; cleanup failures cannot replace the first cause.
 */
internal fun runTerminalStoreCleanup(
    seal: () -> Unit = {},
    releaseInput: () -> Unit = {},
    closeLoopingStore: () -> Unit = {},
    closeOneShotStore: () -> Unit = {},
    onFailure: (Throwable) -> Unit,
) {
    var failure = closePreservingPrimaryFailure(null, seal)
    failure = closePreservingPrimaryFailure(failure, releaseInput)
    failure = closePreservingPrimaryFailure(failure, closeLoopingStore)
    failure = closePreservingPrimaryFailure(failure, closeOneShotStore)
    failure?.let(onFailure)
}
