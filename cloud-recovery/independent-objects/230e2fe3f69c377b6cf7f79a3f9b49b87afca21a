package app.smallthingz.reverb

/** The two labels on the stationary Home surface share the same formatter inputs. */
internal class NativeHomeReadouts {
    private var mode: RetentionMode? = null
    private var disabled = false
    private var secondsBits = 0
    private var bytes = 0L
    private var disabledLabel = ""
    private var cached: List<NativeItem>? = null

    fun items(mode: RetentionMode?, disabled: Boolean, seconds: Float, bytes: Long, disabledLabel: String): List<NativeItem> {
        val bits = seconds.toBits()
        val previous = cached
        if (previous != null && this.mode == mode && this.disabled == disabled && secondsBits == bits &&
            this.bytes == bytes && this.disabledLabel == disabledLabel) return previous

        val readout = captureBufferReadout(mode, disabled, seconds, bytes, disabledLabel)
        val items = listOf(NativeItem("home.primary", readout.primary, kind = "text"),
            NativeItem("home.secondary", readout.secondary.orEmpty(), kind = "text"))
        this.mode = mode
        this.disabled = disabled
        this.secondsBits = bits
        this.bytes = bytes
        this.disabledLabel = disabledLabel
        cached = items
        return items
    }

    fun invalidate() { cached = null }
}
