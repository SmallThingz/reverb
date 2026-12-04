package app.smallthingz.reverb

/** One published page owns its actions, including the exact incident or tile revision shown. */
internal class NativeFormEntries(private val title: String) {
    private val items = mutableListOf<NativeItem>()
    private var sheet: NativeConfirmationSheet? = null
    private val handlers = mutableMapOf<String, (String) -> Unit>()

    fun text(id: String, label: String, value: String = "", heading: Boolean = false) {
        items += NativeItem(id, label, value, if (heading) "heading" else "text")
    }

    fun button(id: String, label: String, value: String = "", enabled: Boolean = true, click: () -> Unit) {
        items += NativeItem(id, label, value, enabled = enabled)
        if (enabled) handlers[id] = { click() }
    }

    fun toggle(id: String, label: String, checked: Boolean, enabled: Boolean = true,
               value: String = "", change: (Boolean) -> Unit) {
        items += NativeItem(id, label, value, "toggle", enabled, checked)
        if (enabled) handlers[id] = { change(!checked) }
    }

    fun choice(id: String, label: String, checked: Boolean, enabled: Boolean, select: () -> Unit) {
        items += NativeItem(id, label, kind = "choice", enabled = enabled, checked = checked)
        if (enabled) handlers[id] = { select() }
    }

    fun edit(id: String, label: String, value: String, enabled: Boolean = true,
             validationError: String? = null, change: (String) -> Unit) {
        items += NativeItem(id, label, value, "edit", enabled, validationError = validationError)
        if (enabled) handlers[id] = change
    }

    fun interactive(item: NativeItem, handler: (String) -> Unit) {
        items += item
        if (item.enabled) handlers[item.id] = handler
    }

    fun confirmation(
        title: String,
        message: String,
        actions: List<Pair<NativeItem, () -> Unit>>,
        dismissId: String,
        destructiveId: String? = null,
    ) {
        val controls = actions.map { it.first }
        require(controls.any { it.id == dismissId })
        require(controls.distinctBy { it.id }.size == controls.size)
        require(destructiveId == null || controls.any { it.id == destructiveId })
        sheet = NativeConfirmationSheet(title, message, controls, dismissId, destructiveId = destructiveId)
        for ((item, callback) in actions) if (item.enabled) handlers[item.id] = { callback() }
    }

    fun action(id: String, value: String) {
        val modal = sheet
        if (modal != null && modal.actions.none { it.id == id && it.enabled }) return
        handlers[id]?.invoke(value)
    }
    fun page(editorsReady: Boolean = true) = NativePage(title, items.toList(), editorsReady, sheet)
}
