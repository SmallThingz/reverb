package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryWindow
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost

import android.os.Looper
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import java.io.DataInputStream
import org.junit.Assert.*
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

/** A physical Library presenter. Tests drive hydration themselves; the viewport does not own the screen. */
internal class MountedLibraryWindow : AutoCloseable {
    private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
    private val activity = controller.get()
    private val board = FrameLayout(activity)
    private val window = NativeReverbWindow(activity, board, NativeBlobBinding(activity)) { _, _ -> false }
    val host: NativeLibraryWindowHost = ReflectionHelpers.getField(window, "catalog")
    private val viewport get() = checkNotNull(window.libraryViewport)
    val scrollY get() = viewport.scrollY
    private var previous: NativeLibraryWindow? = null
    private var token = 0L

    init {
        activity.setContentView(FrameLayout(activity).apply {
            addView(board, FrameLayout.LayoutParams(400, 100))
        })
        controller.windowFocusChanged(true)
        layout()
        window.setStarted(true)
    }

    private fun layout() {
        board.measure(MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(100, MeasureSpec.EXACTLY))
        board.layout(0, 0, 400, 100)
    }

    fun focusOutsideViewport() {
        board.isFocusableInTouchMode = true
        assertTrue(board.requestFocus())
        assertBoardFocus()
    }

    private fun assertMountedFocus(view: android.view.View) {
        assertTrue(board.isAttachedToWindow && viewport.isAttachedToWindow)
        assertTrue(view.isFocused)
        assertSame(view, board.findFocus())
    }

    fun assertBoardFocus() = assertMountedFocus(board)

    val viewportHeight get() = viewport.height
    val pendingAnchor get() = ReflectionHelpers.getField<Long>(host, "pendingPlacement")
    var beforeNextLayout: (() -> Unit)? = null

    fun focusedButtonBounds(): android.graphics.Rect {
        val button = viewport.findFocus() as android.widget.Button
        assertMountedFocus(button)
        return android.graphics.Rect().also { bounds ->
            button.getDrawingRect(bounds)
            viewport.offsetDescendantRectToMyCoords(button, bounds)
        }
    }

    fun scrollTo(y: Int): Int {
        viewport.scrollTo(0, y)
        return scrollY
    }

    fun present(model: NativeLibraryWindow, items: List<NativeItem>, y: Int? = null): Int {
        if (y != null && window.libraryViewport != null) scrollTo(y)
        val first = previous == null
        window.present("library", NativePage("", items, libraryWindow = model.copy(request = { _, _, _ -> })))
        beforeNextLayout?.let { beforeNextLayout = null; it() }
        layout()
        // A cold attach can set the content minimum during its parent's layout.
        if (viewport.getChildAt(0).height < viewport.getChildAt(0).minimumHeight) {
            viewport.getChildAt(0).requestLayout()
        }
        if (first || board.isLayoutRequested) layout()
        shadowOf(Looper.getMainLooper()).idle() // run any placement posted by receipt(), not a synthetic restore
        assertTrue(viewport.isAttachedToWindow && viewport.width > 0 && viewport.height > 0)

        // Inspect the mounted owner's admitted lease. Only the normal render loop consumes the
        // variable-length geometry prefix and admits the trailing mode-4 receipt.
        val admitted: Long = ReflectionHelpers.getField(host, "admitted")
        assertNotEquals(0L, admitted)
        val old = previous
        if (old != null && old.slots === model.slots && old.source === model.source &&
            old.revision == model.revision && old.first == model.first && old.endExclusive == model.endExclusive)
            assertEquals(token, admitted)
        else assertNotEquals(token, admitted)
        DataInputStream(host.packet(byteArrayOf(), items).inputStream()).use { suffix ->
            assertEquals(4, suffix.readUnsignedByte())
            assertEquals(admitted, suffix.readLong())
            for (item in items) assertEquals(item.id, model.itemRows[item.id]?.plus(1) ?: 0, suffix.readInt())
            assertEquals(-1, suffix.read())
        }
        previous = model
        token = admitted
        if (first && y != null) scrollTo(y)
        return scrollY
    }

    override fun close() {
        try { window.close() } finally { controller.pause().stop().destroy() }
    }
}
