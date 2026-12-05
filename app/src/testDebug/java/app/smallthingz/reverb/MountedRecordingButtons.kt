package app.smallthingz.reverb

import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/** A window and its stock mounted controls, not a second input implementation. */
internal class MountedRecordingButtons(direction: Int = View.LAYOUT_DIRECTION_LTR) : AutoCloseable {
    private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
    val activity = controller.get()
    val host = FrameLayout(activity).apply { layoutDirection = direction }
    val events = mutableListOf<Pair<String, String>>()
    var afterAction: () -> Unit = {}
    val window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, value ->
        events.add(id to value)
        afterAction()
        true
    }
    init {
        activity.setContentView(host)
        window.setStarted(true)
    }

    fun present(vararg items: NativeItem) = window.present("library", NativePage("Library", items.toList()))
    fun row(label: String): Button {
        repeat(60) {
            val row = host.descendants.filterIsInstance<Button>().singleOrNull {
                it.text.toString().substringBefore('\n') == label && it.isAttachedToWindow && it.width > 0
            }
            if (row != null) return row
            shadowOf(Looper.getMainLooper()).idleFor(17, TimeUnit.MILLISECONDS)
        }
        error("Missing mounted recording: $label")
    }

    override fun close() {
        try { window.close() } finally { controller.pause().stop().destroy() }
    }
}
