package app.smallthingz.reverb

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry

internal class SourceFocusWindowFixture {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var host: FrameLayout
    lateinit var window: NativeReverbWindow
        private set
    val actions = mutableListOf<String>()
    val field = NativeItem("name", "Name", "draft", "edit", editorRestoreKey = "entry")
    private val action = NativeItem("continue", "Continue")
    val editor: EditText get() = checkNotNull(host.findViewWithTag("name"))
    val button: Button get() = buttonWithCaption(action.label)
    fun buttonWithCaption(caption: String): Button = buttons(host).single { it.text.toString() == caption }

    private fun buttons(view: View): Sequence<Button> = sequence {
        if (view is Button) yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(buttons(view.getChildAt(i)))
    }

    fun present(route: String = "settings", item: NativeItem = field, ready: Boolean = true) {
        runOnDeviceMain { window.present(route, NativePage("Page", listOf(action, item), editorsReady = ready)) }
        instrumentation.waitForIdleSync()
    }

    fun restart() = runOnDeviceMain {
        window.setStarted(false)
        window.setStarted(true)
    }

    fun exercise(test: SourceFocusWindowFixture.() -> Unit) {
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val touchMode = activity.window.decorView.isInTouchMode
        try {
            instrumentation.setInTouchMode(false)
            runOnDeviceMain {
                host = FrameLayout(activity)
                activity.setContentView(host)
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, _ -> actions.add(id) }
                window.setStarted(true)
            }
            present()
            test()
        } finally {
            try {
                runOnDeviceMain { try { if (::window.isInitialized) window.close() } finally { activity.finish() } }
            } finally {
                instrumentation.setInTouchMode(touchMode)
            }
        }
    }
}
