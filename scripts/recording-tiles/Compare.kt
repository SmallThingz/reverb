package app.smallthingz.reverb

fun main() {
    val slots = ReverbService.BufferSlot.entries
    val owners = slots + null
    val flags = listOf(false, true)
    val generations = listOf(Long.MIN_VALUE, -1L, 0L, 1L, 1L shl 32, Long.MAX_VALUE)
    var states = 0
    var projections = 0
    var transitions = 0
    for (input in generations) for (command in generations) for (allowed in flags) for (native in flags) {
        check(recordingTileCaptureState(allowed, native, input, command).name ==
            oracle.recordingTileCaptureState(allowed, native, input, command).name)
        check(recordingTileSnapshotMayPublish(!allowed, input, command) ==
            oracle.recordingTileSnapshotMayPublish(!allowed, input, command))
        states++
    }
    for (bits in 0..127) for (owner in owners) {
        fun f(mask: Int) = bits and mask != 0
        val current = recordingTileSnapshot(f(1), f(2), owner, f(4), f(8), f(16), Float.NaN, -1f, 0L, f(32), f(64))
        check(current == oracle.recordingTileSnapshot(f(1), f(2), owner, f(4), f(8), f(16), Float.NaN, -1f, 0L, f(32), f(64)))
        for (slot in slots) {
            check(recordingTileUiState(slot, current).name == oracle.recordingTileUiState(slot, current).name)
            check(recordingTileRefreshPriority(slot, current) == oracle.recordingTileRefreshPriority(slot, current))
            check(recordingTileShowsDuration(slot, current) == oracle.recordingTileShowsDuration(slot, current))
            check(recordingTileClickAction(slot, current).name == oracle.recordingTileClickAction(slot, current).name)
            for (accepted in owners) {
                check(recordingTileQueuedClickAction(slot, current, accepted).name ==
                    oracle.recordingTileQueuedClickAction(slot, current, accepted).name)
                projections++
            }
        }
    }
    for (source in slots) for (target in slots) for (owner in owners) for (listening in flags) for (pending in flags) {
        for (command in generations) for (sample in generations) for (cache in generations) {
            val snapshot = RecordingTileSnapshot(listening, owner, true, false, true,
                commandGeneration = sample, captureGenerationPending = pending)
            val before = oracle.RecordingTileHandoff(source, target, 1L, 0L, command)
            val after = RecordingTileHandoff(source, target, 1L, 0L, command)
            check(before.shouldRetireFor(snapshot, cache) == after.shouldRetireFor(snapshot, cache))
            check(before.awaitsSourceRefresh(snapshot, cache) == after.awaitsSourceRefresh(snapshot, cache))
            for (slot in slots) {
                check(before.suppressesRecordingState(slot, snapshot) == after.suppressesRecordingState(slot, snapshot))
                check(before.acknowledgesSource(slot, snapshot) == after.acknowledgesSource(slot, snapshot))
            }
            transitions++
        }
    }
    verifyCacheReads()
    println("PASS $states capture states, $projections tile projections and commands, $transitions handoffs")
}
