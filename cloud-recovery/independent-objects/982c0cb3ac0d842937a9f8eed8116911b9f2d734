package app.smallthingz.reverb

/** Linux host only. Each record is one real projected contact, in controller dispatch order. */
internal object NativeFineSeekPhaseProbe {
    external fun arm(handle: Long, consumeOnMainId: Long = -1)
    // Pass, contact id, consumed before/after, dragging, horizontal/raw vertical pull, effects, needs frames.
    external fun read(handle: Long): FloatArray
    external fun snapshot(handle: Long): FloatArray
    external fun clear(handle: Long)
}
