package app.smallthingz.reverb

internal class NativeRouteStack(onboardingPending: Boolean, restored: List<String>?) {
    private companion object {
        val destinations = setOf("home", "library", "incidents", "settings", "about")
    }

    private val history = ArrayList<String>()

    init {
        if (onboardingPending) {
            history.add("onboarding")
        } else {
            history.add("home")
            if (restored?.firstOrNull() == "home") {
                // Saved entries describe already-open screens, not new navigation actions.
                for (route in restored.drop(1)) {
                    if (route in destinations && route != current) history.add(route)
                }
            }
        }
    }

    val current: String get() = history.last()

    fun snapshot(): ArrayList<String> = ArrayList(history)

    fun navigate(route: String): Boolean {
        if (route !in destinations || route == current) return false
        if (current == "onboarding") {
            if (route != "home") return false
            history[0] = route
        } else {
            if (current == "library" && (route == "settings" || route == "incidents")) {
                history.removeAll { it == "library" }
            }
            if (current != route) history.add(route)
        }
        return true
    }

    fun openSavedRecordingLibrary(): Boolean {
        if (current == "onboarding" || (history.size == 2 && current == "library")) return false
        history.clear()
        history.add("home")
        history.add("library")
        return true
    }

    fun back(): Boolean {
        if (history.size == 1) return false
        history.removeAt(history.lastIndex)
        return true
    }
}
