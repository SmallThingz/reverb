package app.smallthingz.reverb

import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.function.Consumer
import java.util.function.IntFunction

internal object IncidentHistoryWire {
    init { System.loadLibrary("reverb_file_move") }
    const val FIELDS = 13

    external fun read(input: DataInputStream, visible: Int, total: Int, fields: LongArray,
        receiver: Consumer<String?>): Int
    external fun write(output: DataOutputStream, count: Int, total: Int, fields: LongArray,
        source: IntFunction<String>): Boolean
}
