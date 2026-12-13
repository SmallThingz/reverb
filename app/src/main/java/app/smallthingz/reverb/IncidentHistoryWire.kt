package app.smallthingz.reverb

internal object IncidentHistoryWire {
    init { System.loadLibrary("reverb_file_move") }

    const val HEADER = 7
    const val LEGACY_PREFIX = 9
    const val PREFIX = 73
    const val FIELDS = 13

    external fun header(wire: ByteArray, visible: Int, total: Int): Int
    external fun writeHeader(wire: ByteArray, count: Int, total: Int): Boolean
    external fun decode(wire: ByteArray, version: Int, observation: Long, fields: LongArray): Boolean
    external fun encode(wire: ByteArray, fields: LongArray): Boolean
}
