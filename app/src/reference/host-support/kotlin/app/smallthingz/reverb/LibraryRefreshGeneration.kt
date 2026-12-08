package app.smallthingz.reverb

/** A newer refresh inherits the spinner; a non-refresh owner explicitly retires it. */
internal class LibraryRefreshGeneration(private val setRefreshing: (Boolean) -> Unit) {
    private var current = 0L

    fun request(showSpinner: Boolean): Long {
        current++
        if (showSpinner) setRefreshing(true)
        return current
    }

    fun invalidate(): Long {
        current++
        setRefreshing(false)
        return current
    }

    fun isCurrent(generation: Long): Boolean = generation == current

    fun complete(generation: Long) {
        if (isCurrent(generation)) setRefreshing(false)
    }
}
