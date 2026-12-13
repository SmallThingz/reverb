package app.smallthingz.reverb

internal object RecordingMarkerWire {
    init { System.loadLibrary("reverb_file_move") }
    const val LEGACY = 37
    const val CURRENT = 41
    const val FIELDS = 7
    const val PROCESS_OWNER_BYTES = 20
    const val PROCESS_OWNERS_PER_BLOCK = 64
    external fun encode(
        bytes: ByteArray, armed: Boolean, pid: Int, elapsed: Long, started: Long,
        armedElapsed: Long, packageUpdate: Long, boot: Int,
    ): Boolean
    external fun decode(bytes: ByteArray, hasBoot: Boolean, output: LongArray): Boolean
    external fun selectProcessOwners(block: ByteArray, rows: Int, output: LongArray, previous: Int): Int
}
