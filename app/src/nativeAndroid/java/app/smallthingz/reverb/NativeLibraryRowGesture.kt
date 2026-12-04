package app.smallthingz.reverb

internal enum class LibraryRowGesture { Open, Menu, Toggle }

internal fun nativeLibraryRowGesture(value: String, selecting: Boolean): LibraryRowGesture? = when (value) {
    "select" -> LibraryRowGesture.Toggle
    "long-press" -> if (selecting) LibraryRowGesture.Toggle else LibraryRowGesture.Menu
    "" -> if (selecting) LibraryRowGesture.Toggle else LibraryRowGesture.Open
    else -> null
}
