package app.smallthingz.reverb

/** Audio-thread only. Explicit user-action failures never pass through this gate. */
internal class RecorderStateReadErrorGate {
    // Lazily allocated once per failure episode. Keep only descriptions, not Throwables or
    // stacks. Stage the next eight pairs separately in case a malformed cause getter throws.
    private var descriptions: Array<String?>? = null
    private var depth = 0

    fun shouldReportFailure(error: Throwable): Boolean {
        val pairs = descriptions ?: arrayOfNulls<String>(32).also { descriptions = it }
        var cause: Throwable? = error
        var equal = 0
        var end = 0
        try {
            while (cause != null && end < 16) {
                val type = cause.javaClass.name
                val message = cause.message
                if (type == pairs[end] && message == pairs[end + 1]) equal = equal or (1 shl (end / 2))
                pairs[16 + end++] = type
                pairs[16 + end++] = message
                if (end < 16) cause = cause.cause
            }
            val start = ServiceWire.failureSuffix(depth, end / 2, equal)
            if (start < 0) return false
            pairs.copyInto(pairs, start, 16 + start, 16 + end)
            if (end < depth * 2) pairs.fill(null, end, depth * 2)
            depth = end / 2
            return true
        } finally {
            pairs.fill(null, 16, 16 + end)
        }
    }

    fun readSucceeded() {
        if (descriptions == null) return
        descriptions = null
        depth = 0
    }
}
