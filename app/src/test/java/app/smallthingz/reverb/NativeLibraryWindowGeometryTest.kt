package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindow
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowState

import android.app.Application
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class NativeLibraryWindowGeometryTest {
    private val rows = listOf("day", "recording.a", "recording.b", "recording.c")

    private fun MountedLibraryWindow.render(state: NativeLibraryWindowState, ids: List<String>, headers: Int = 1) {
        val slots = ids.map { NativeLibrarySlot(it, if (it == "day") "heading" else "library-recording") }
        state.replace(slots)
        val items = List(headers) { NativeItem("intro.$it", "Introduction", kind = "text") } +
            slots.map { NativeItem(it.id, it.id, kind = it.kind) }
        val model = NativeLibraryWindow(state.revision, state.slots, state.first, state.endExclusive,
            ids.withIndex().associate { it.value to it.index }, { _, _, _ -> }, {}, state, state.ids)
        present(model, items)
    }

    @Test fun progressLabelsValidateTheWholeBatchBeforeOrderedWrites() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val controls = android.widget.FrameLayout(context)
        val original = listOf("a", "b", "c").map {
            NativeItem("save-job:$it", "Pending $it", "10%", "text",
                saveJobPhase = SavePhase.SAVING, saveJobStatus = "Saving")
        }
        val current = original.toMutableList()
        val writes = mutableListOf<String>()
        val faces = original.mapIndexed { index, item ->
            android.widget.TextView(context).apply {
                tag = item.id
                text = item.label + "\n" + item.value
                controls.addView(this)
                addTextChangedListener(object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: android.text.Editable?) {
                        writes += "$index:${current[index].value}:$s"
                    }
                })
            }
        }
        // Admit domain values here; the selected supplier owns kind/id/label lookup and commit.
        fun bind(next: List<NativeItem>) = app.smallthingz.nativecomponents.reverb.bindLibrarySaveProgress(
            controls, { current }, next) { _, _ -> true }
        val next = listOf(original[0].copy(value = "20%"), original[1].copy(value = ""),
            original[2].copy(value = "70%"))
        fun pristine() {
            assertTrue(writes.isEmpty())
            for (i in original.indices) {
                org.junit.Assert.assertSame(original[i], current[i])
                assertEquals(original[i].label + "\n10%", faces[i].text.toString())
            }
        }
        // A real tagged TextView exists, but belongs to another row. A may not commit early.
        faces[1].tag = "unrelated"
        assertTrue(!bind(next))
        pristine()
        faces[1].tag = original[1].id
        assertTrue(!bind(next.toMutableList().apply { this[1] = this[1].copy(kind = "button") }))
        pristine()
        assertTrue(bind(next))
        assertEquals(listOf("0:20%:Pending a\n20%", "1::Pending b", "2:70%:Pending c\n70%"), writes)
        for (i in next.indices) org.junit.Assert.assertSame(next[i], current[i])
        writes.clear()
        assertTrue(!bind(next.map { it.copy() }))
        assertTrue(writes.isEmpty())
        val one = next.toMutableList().apply { this[2] = this[2].copy(value = "71%") }
        assertTrue(bind(one))
        assertEquals(listOf("2:71%:Pending c\n71%"), writes)
    }

    @Test fun partialPhysicalRowRoundTripsBelowScrollablePreamble() {
        NativeLibraryWindowState().use { state -> MountedLibraryWindow().use { frame ->
            frame.render(state, rows)
            val host = frame.host
            fun top(i: Int) = checkNotNull(host.measuredTop(rows[i]))
            val y = top(1) + 17
            assertEquals(y, frame.scrollTo(y))
            assertArrayEquals(intArrayOf(1, 17), host.position(rows, frame.scrollY, false))
            assertEquals(y, host.restoreY(rows, 1, 17, false))
            assertEquals(top(2), host.restoreY(rows, 2, 0, false))
            assertTrue(top(0) > 0)
            assertArrayEquals(intArrayOf(0, 0), host.position(rows, top(0) - 1, false))
            assertEquals(0, host.restoreY(rows, 0, 0, false))
            assertEquals(top(0) + 7, host.restoreY(rows, 0, 7, false))
            assertNull(host.restoreY(rows.reversed(), 1, 17, false))
        } }
    }

    @Test fun insertionBelowThePhysicalAnchorKeepsThePartialRowAtTheSamePixel() {
        NativeLibraryWindowState().use { state -> MountedLibraryWindow().use { frame ->
            frame.render(state, rows)
            fun anchorY() = checkNotNull(frame.host.measuredTop("recording.a")) + 17
            val initial = anchorY()
            assertEquals(initial, frame.scrollTo(initial))
            val below = rows.toMutableList().apply { add(2, "new") }
            frame.render(state, below)
            assertEquals(initial, frame.scrollY)
            assertArrayEquals(intArrayOf(1, 17), frame.host.position(below, frame.scrollY, false))

            val before = below.toMutableList().apply { add(1, "earlier") }
            frame.render(state, before)
            val moved = anchorY()
            assertTrue(moved > initial)
            assertEquals(moved, frame.scrollY)
            assertArrayEquals(intArrayOf(2, 17), frame.host.position(before, frame.scrollY, false))

            frame.render(state, before, headers = 2)
            assertTrue(anchorY() > moved)
            assertEquals(anchorY(), frame.scrollY)
            assertArrayEquals(intArrayOf(2, 17), frame.host.position(before, frame.scrollY, false))
        } }
    }

    @Test fun emptyBranchHasAnIndependentAbsolutePixelOffset() {
        val host = NativeLibraryWindowHost()
        host.publish(NativeLibraryWindow(0, emptyList(), 0, 0, emptyMap(), { _, _, _ -> }))
        val status = listOf("library.status")
        assertArrayEquals(intArrayOf(0, 37), host.position(status, 37, true))
        assertEquals(37, host.restoreY(status, 0, 37, true))
        assertNull(host.position(status, 37, false))
        assertNull(host.restoreY(rows, 1, 37, true))
    }

    @Test fun presentingDifferentPrefixesNeverReusesAPublishedPacketBuffer() {
        NativeLibraryWindowState().use { state -> MountedLibraryWindow().use { frame ->
            frame.render(state, rows)
            val prefix = byteArrayOf(0, -1, 4, 0)
            val items = listOf(NativeItem(rows[1], "first"), NativeItem("not.in.catalog", "other"))
            val first = frame.host.packet(prefix, items)
            val original = first.copyOf()
            prefix[1] = 42
            val second = frame.host.packet(prefix, items.reversed())
            assertArrayEquals(original, first)
            assertEquals(-1, first[1].toInt())
            assertEquals(42, second[1].toInt())
            fun verify(bytes: ByteArray, row1: Int, row2: Int): Long =
                java.io.DataInputStream(bytes.inputStream(prefix.size, bytes.size - prefix.size)).use {
                    assertEquals(4, it.readUnsignedByte())
                    val token = it.readLong()
                    assertTrue(token != 0L)
                    assertEquals(row1, it.readInt())
                    assertEquals(row2, it.readInt())
                    assertEquals(-1, it.read())
                    token
                }
            assertEquals(verify(first, 2, 0), verify(second, 0, 2))
        } }
    }
}
