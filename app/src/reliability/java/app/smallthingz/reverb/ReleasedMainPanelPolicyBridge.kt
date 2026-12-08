package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.panelRevealProgress as supplierPanelRevealProgress
import app.smallthingz.nativecomponents.reverb.shouldCommitPanelReveal as supplierShouldCommitPanelReveal
import app.smallthingz.nativecomponents.reverb.shouldComposeMainPanel as supplierShouldComposeMainPanel

// The byte-pinned released Main oracle uses these unqualified names.
internal fun panelRevealProgress(dragDistancePx: Float, viewportHeightPx: Float): Float =
    supplierPanelRevealProgress(dragDistancePx, viewportHeightPx)

internal fun shouldCommitPanelReveal(progress: Float): Boolean =
    supplierShouldCommitPanelReveal(progress)

internal fun shouldComposeMainPanel(previouslyComposed: Boolean, visible: Boolean, progress: Float): Boolean =
    supplierShouldComposeMainPanel(previouslyComposed, visible, progress)
