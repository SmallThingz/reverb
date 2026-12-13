package app.smallthingz.reverb

internal fun libraryEmptyStateVisible(
    hasLoaded: Boolean,
    listEmpty: Boolean,
    isRefreshing: Boolean,
): Boolean = hasLoaded && listEmpty && !isRefreshing
