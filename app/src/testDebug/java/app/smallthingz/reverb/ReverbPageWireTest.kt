package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.encodeReverbPage
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ReverbPageWireTest {
    @Test fun utf8PacketMatchesTheLiteralNoCatalogGolden() {
        val item = NativeItem("\uD800", "", "\u0000", "text", enabled = false, checked = true)
        val hex = "00000004 686f6d65 00000007 c3a900f09f9a80 00000001 " +
            "00000001 3f 00000000 00000001 00 00000004 74657874 0001"
        val expected = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected, encodeReverbPage("home", "é\u0000🚀", listOf(item)))
    }

    // Read the actual packet independently; check item order, byte boundaries and no trailing catalog.
    private fun kinds(route: String, items: List<NativeItem>, live: Boolean): List<String> {
        val input = ByteBuffer.wrap(encodeReverbPage(route, "", items, live))
        fun field(): String {
            val n = input.int
            require(n in 0..input.remaining())
            return String(ByteArray(n).also { input.get(it) }, Charsets.UTF_8)
        }
        assertEquals(route, field())
        assertEquals("", field())
        assertEquals(items.size, input.int)
        return items.map { item ->
            assertEquals(item.id, field())
            assertEquals(item.label, field())
            assertEquals(item.value, field())
            val kind = field()
            assertEquals(if (item.enabled) 1 else 0, input.get().toInt())
            assertEquals(if (item.checked) 1 else 0, input.get().toInt())
            kind
        }.also { assertFalse(input.hasRemaining()) }
    }

    @Test fun onlyOrderedLiveLibraryPrefixReservesThreeHeaderSlots() {
        val marker = "library-header-slot"
        val items = listOf(NativeItem("nav:back", "", kind = marker), NativeItem("nav:about", ""),
            NativeItem("nav:settings", "", kind = "text"), NativeItem("other", "", kind = marker))
        assertEquals(listOf(marker, marker, marker, "button"), kinds("library", items, true))
        assertEquals(listOf("button", "button", "text", "button"), kinds("library", items, false))
        val reordered = listOf(items[0], items[2], items[1], items[3])
        assertEquals(listOf("button", "text", "button", "button"), kinds("library", reordered, true))
    }

    @Test fun settingsClassifiesSavedLabelPinAndDeleteButLeavesCreateAlone() {
        val key = "2." + "b".repeat(32)
        val items = listOf(NativeItem("tile.$key", "", kind = "text"), NativeItem("tile.pin.$key", ""),
            NativeItem("tile.delete.$key", ""), NativeItem("tile.create", ""))
        val expected = listOf("settings-tile-label", "settings-tile-action", "settings-tile-action", "button")
        assertEquals(expected, kinds("settings", items, true))
        assertEquals(expected, kinds("settings", items, false))
        assertEquals(listOf("text", "button", "button", "button"), kinds("home", items, true))
    }
}
