package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries
import org.junit.Assert.*
import org.junit.Test

class NativeFormPublicationTest {
    @Test fun retainedModelsDoNotFreezeHandlersOrAuthorizeReplacedModalActions() {
        val calls = mutableListOf<String>()
        val form = NativeFormEntries("Form", NativePage)
        form.button("same", "First") { calls += "first" }
        val first = form.page()
        form.edit("same", "Latest", "") { calls += it }
        form.button("same", "Disabled", enabled = false) { error("disabled handler") }
        assertEquals(listOf("First"), first.items.map { it.label })
        assertEquals(listOf("First", "Latest", "Disabled"), form.page().items.map { it.label })
        form.action("same", "latest body")

        fun replace(label: String, enabled: Boolean) {
            form.confirmation(label, "", listOf(
                NativeItem("close", "Close") to { Unit },
                NativeItem("same", label, enabled = enabled) to { calls.add(label); Unit },
            ), "close")
        }
        replace("old modal", true)
        val old = form.page()
        form.action("same", "")
        replace("disabled modal", false)
        assertTrue(requireNotNull(old.sheet).admits("same"))
        assertFalse(requireNotNull(form.page().sheet).admits("same"))
        form.action("same", "")
        replace("new modal", true)
        form.action("same", "")
        assertEquals(listOf("latest body", "old modal", "new modal"), calls)

        val paint = NativeFormEntries("Form", NativePage, collectActions = false)
        paint.button("same", "First") { error("paint dispatched") }
        assertEquals(first.items, paint.page().items)
        paint.action("same", "")
    }
}
