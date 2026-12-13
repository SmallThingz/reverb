package app.smallthingz.reverb

internal object RecordingMarkerWire {
    init { System.loadLibrary("reverb_file_move") }
    const val LEGACY = 37
    const val CURRENT = 41
    const val FIELDS = 7
    external fun encode(
        bytes: ByteArray, armed: Boolean, pid: Int, elapsed: Long, started: Long,
        armedElapsed: Long, packageUpdate: Long, boot: Int,
    ): Boolean
    external fun decode(bytes: ByteArray, hasBoot: Boolean, output: LongArray): Boolean
}
