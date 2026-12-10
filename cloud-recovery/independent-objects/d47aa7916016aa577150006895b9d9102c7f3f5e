package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Test

class DebugUiBoundsTest {
    @Test fun rejectsOversizedPageBeforeInspectingItems() {
        val items = object : AbstractList<NativeItem>() {
            override val size = DEBUG_UI_ITEM_LIMIT + 1
            override fun get(index: Int): NativeItem = error("Oversized page was traversed")
        }
        val snapshot = inspectNativePage(NativePage("Home", items), "home", "Select all")
        assertEquals(DebugUiStatus.TREE_LIMIT, snapshot.status)
        assertEquals(setOf(DebugUiStatus.TREE_LIMIT), snapshot.controls.map { it.status }.toSet())
    }
}
