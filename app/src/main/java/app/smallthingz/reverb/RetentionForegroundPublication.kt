package app.smallthingz.reverb

internal data class ForegroundNotificationContent(val title: String, val text: String)

/** Fresh primitive facts index immutable Rust policy. Never cache a publication result here. */
@JvmInline
internal value class ForegroundPlan private constructor(private val bits: Int) {
    enum class Role { RECORDING, EXPORT, CLEAR, RETENTION }
    enum class Owner { NONE, MICROPHONE, DATA_SYNC }
    enum class Settlement { KEEP, EXPORT, CLEAR, IDLE }

    val role get() = Role.entries[bits and 3]
    val owner get() = Owner.entries[(bits shr 2) and 3]
    val observeMicrophone get() = bits and 16 != 0
    val offerQuickSave get() = bits and 32 != 0
    val provesClear get() = bits and 64 != 0
    val provesRetention get() = bits and 128 != 0

    companion object {
        private val table = CapturePolicy.foregroundTable()

        fun work(
            microphone: Boolean, exporting: Boolean, clearing: Boolean, retaining: Boolean,
            sync: Boolean = false, onlySync: Boolean = false,
        ): ForegroundPlan {
            var key = if (exporting) 1 else 0
            if (clearing) key = key or 2
            if (retaining) key = key or 4
            if (microphone) key = key or 8
            if (sync) key = key or 16
            if (onlySync) key = key or 32
            return ForegroundPlan(table[key].toInt())
        }

        fun settle(destroying: Boolean, pending: Boolean, capture: Boolean, export: Boolean, clear: Boolean,
                   otherStarted: Boolean = false): Settlement {
            var key = if (destroying) 1 else 0
            if (pending) key = key or 2
            if (capture) key = key or 4
            if (export) key = key or 8
            if (clear) key = key or 16
            if (otherStarted) key = key or 32
            return Settlement.entries[table[96 + key].toInt()]
        }

        const val COLD_EXPORT = 1
        const val MIC_STATUS = 2
        fun allows(effect: Int, destroying: Boolean, timedOut: Boolean, idle: Boolean, mic: Boolean): Boolean {
            var key = if (destroying) 1 else 0
            if (timedOut) key = key or 2
            if (idle) key = key or 4
            if (mic) key = key or 8
            return table[160 + key].toInt() and effect != 0
        }

        fun refresh(idle: Boolean, microphone: Boolean, sync: Boolean, listening: Boolean, higher: Boolean): Int {
            var key = if (idle) 1 else 0
            if (microphone) key = key or 2
            if (sync) key = key or 4
            if (listening) key = key or 8
            if (higher) key = key or 16
            return table[64 + key].toInt()
        }
    }
}

/** Main-owned proof of successful notification publication for retention and Clear. */
internal class RetentionForegroundPublication(private val dataSyncType: Int) {
    private var publishedRetentionContent: ForegroundNotificationContent? = null
    private var publishedBufferClear = false

    fun hasPublishedBufferClear(foregroundServiceTypes: Int): Boolean =
        foregroundServiceTypes and dataSyncType != 0 && publishedBufferClear

    fun publishRetentionIfNeeded(
        retentionOnly: Boolean,
        foregroundServiceTypes: Int,
        content: ForegroundNotificationContent,
        publication: () -> Unit,
    ) {
        if (retentionOnly && foregroundServiceTypes == dataSyncType && publishedRetentionContent == content) return
        publication()
    }

    fun plan(types: Int, microphone: Boolean, exporting: Boolean, clearing: Boolean, retaining: Boolean) =
        ForegroundPlan.work(microphone, exporting, clearing, retaining,
            sync = types and dataSyncType != 0, onlySync = types == dataSyncType)

    fun publish(
        types: Int,
        exporting: Boolean,
        clearing: Boolean,
        retaining: Boolean,
        content: () -> ForegroundNotificationContent,
        publication: (ForegroundNotificationContent) -> Unit,
    ) = publish(plan(types, false, exporting, clearing, retaining), content, publication)

    fun publish(
        plan: ForegroundPlan,
        content: () -> ForegroundNotificationContent,
        publication: (ForegroundNotificationContent) -> Unit,
    ) {
        // A failed or uncertain transition must never reuse the previous owner's proof.
        invalidate()
        val publishedContent = content()
        publication(publishedContent)
        publishedBufferClear = plan.provesClear
        if (plan.provesRetention) {
            publishedRetentionContent = publishedContent
        }
    }

    fun invalidate() {
        publishedRetentionContent = null
        publishedBufferClear = false
    }
}
