package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.LibraryRouter

internal typealias NativeListSavedPosition = smallthingz.ui.scroll.NativeListSavedPosition
internal typealias SettingsListSavedPosition = smallthingz.ui.scroll.NativeListSavedPosition
internal typealias SettingsPendingScrollPosition = smallthingz.ui.scroll.NativePendingListPosition

/** Library only. Keep RecyclerView identities on the JVM, not in native handles. */
internal class NativePendingListPosition(restored: NativeListSavedPosition?) {
    private var pending = restored
    var requestedKey: String? = null
        private set
    val hasRequest get() = pending != null
    val hasKeyedRequest get() = requestedKey != null

    fun request(position: NativeListSavedPosition, key: String? = null) {
        pending = position
        requestedKey = key
    }

    private fun clear() { pending = null; requestedKey = null }
    fun cancelKeyedRequest() { if (hasKeyedRequest) clear() }
    fun placed(position: NativeListSavedPosition?) { if (position != null) clear() }

    fun pendingForPlacement(itemCount: Int, indexOfKey: ((String) -> Int)? = null): NativeListSavedPosition? {
        val value = pending ?: return null
        val key = requestedKey
        val index = if (key == null) value.firstVisibleItemIndex else indexOfKey?.invoke(key) ?: return null
        return when (val target = LibraryRouter.placement(itemCount, key != null, index)) {
            LibraryRouter.EXPIRED -> { clear(); null }
            LibraryRouter.WAIT -> null
            LibraryRouter.KEEP -> value
            else -> NativeListSavedPosition(target, 0)
        }
    }

    fun save(placed: NativeListSavedPosition?): NativeListSavedPosition {
        val value = pending ?: return placed ?: NativeListSavedPosition(0, 0)
        val pair = LibraryRouter.save(hasKeyedRequest, value.firstVisibleItemIndex, value.firstVisibleItemScrollOffset,
            placed?.firstVisibleItemIndex ?: 0, placed?.firstVisibleItemScrollOffset ?: 0)
        return NativeListSavedPosition((pair shr 32).toInt(), pair.toInt())
    }
}
