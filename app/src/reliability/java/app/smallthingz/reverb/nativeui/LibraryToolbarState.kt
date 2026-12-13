package app.smallthingz.reverb.nativeui

/** Isolated layout probes share the production projection without mounting a Library owner. */
internal fun LibraryToolbarState(selectedCount: Int, selectionHasBusyMutation: Boolean,
    acceptsDeletions: Boolean, hasIncidents: Boolean, showNormalTopBar: Boolean = true) =
    LibraryChrome.project(null, selectedCount, selectionHasBusyMutation, acceptsDeletions,
        hasIncidents, showNormalTopBar)
