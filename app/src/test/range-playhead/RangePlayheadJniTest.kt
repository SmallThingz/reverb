package app.smallthingz.reverb.nativeui

import smallthingz.ui.common.PlaybackPositionAnchor

/** Run against the same JNI translation unit and Rust crate as the Android library. */
fun main() {
    val line = IntArray(5)
    val sample = PlaybackPositionAnchor(100, 200, true, 1_000, 2, String(charArrayOf('a')))
    val marker = 0x40345678
    RustRangePlayhead().use { model ->
        fun read(now: Long) = model.lineAt(now, 100, 50, 2f, marker, line)
        fun x() = Float.fromBits(line[0])
        model.bind(1f, true, true, sample)
        check(read(600) && x() == 50f)
        check(Float.fromBits(line[1]) == .75f && Float.fromBits(line[2]) == 49.25f)
        check(Float.fromBits(line[3]) == 2f && line[4] == 0xa0345678.toInt())
        check(!model.lineAt(600, 0, 50, 2f, marker, line))
        check(!model.lineAt(600, 100, 50, 2f, marker, IntArray(4)))
        check(model.needsFrameAt(1_099, true) && !model.needsFrameAt(1_099, false))
        check(read(1_100) && x() == 99f && !model.needsFrameAt(1_100, true))

        for (snapshotReady in listOf(true, false)) {
            model.bind(1f, true, true, sample)
            model.bind(1f, snapshotReady, !snapshotReady, sample.copy(transportIdentity = "unready"))
            check(!read(200))
            model.bind(1f, true, true, sample.copy(epoch = 1, transportIdentity = String(charArrayOf('a'))))
            check(!read(200) && !model.needsFrameAt(200, true))
        }
        model.bind(1f, true, true, sample.copy(transportIdentity = "b", epoch = 0,
            positionMillis = 10, startMillis = 300, endMillis = 400))
        check(read(200) && x() == 100f * .3f)
        check(read(Long.MAX_VALUE) && x() == 40f && !model.needsFrameAt(Long.MAX_VALUE, true))
        model.bind(2f, true, true, null)
        check(!read(200))
        model.bind(2f, true, true, sample.copy(playing = false))
        check(read(500) && x() == 5f && !model.needsFrameAt(500, true))
        model.close()
        model.bind(1f, true, true, sample)
        check(!read(600) && !model.needsFrameAt(600, true))
    }
    println("Range playhead JNI integration passed")
}
