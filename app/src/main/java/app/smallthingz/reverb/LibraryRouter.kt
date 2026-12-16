package app.smallthingz.reverb

/** Rust UI wire values. Explicit text adapters only, never Android platform handles. */
internal object LibraryRouter {
    const val TAP = 0
    const val LEADING_HOLD = 1
    const val HOLD = 2
    const val SELECT_FROM_MENU = 3

    const val IGNORE = 0
    const val DISMISS_INFO = 1
    const val OPEN_MENU = 2
    const val CLOSE_EXPAND = 3
    const val CLOSE_COLLAPSE = 4
    const val CLOSE_TOGGLE = 5
    const val TOGGLE = 6
    const val CLOSE_COLLAPSE_TOGGLE = 7
    const val CLOSE_COLLAPSE_SELECT = 8

    init { System.loadLibrary("reverb_file_move") }

    external fun calibrationSpectrum(peaks: FloatArray, rate: Int, facts: Int): Int
    external fun focusCandidates(rectangles: FloatArray, count: Int, mode: Int): Int
    external fun route(gesture: Int, flags: Int): Int
    external fun catalogPlans(): ByteArray
    external fun refreshPlans(): ByteArray
    external fun infoPathPlan(file: Boolean, input: String, root: String): Long
    external fun infoPathText(kind: Int, start: Int, input: String, label: String): String?
    external fun firstRunPages(previous: Int, current: Int): Int
    external fun firstRun(state: Int, event: Int, arg: Int): Long
    external fun firstRunDraft(event: Int, a: Int = 0, b: Int = 0, c: Int = 0, facts: Int = 0): Long
    external fun editSettings(frame: LongArray, op: Int, value: Boolean, extra: Boolean, a: Long, b: Long): Int
    external fun pendingProgress(previous: Float, sample: Float, facts: Int): Long

    const val EXPIRED = -1
    const val WAIT = -2
    const val KEEP = -3
    external fun placement(count: Int, keyed: Boolean, index: Int): Int
    external fun save(keyed: Boolean, index: Int, offset: Int, actualIndex: Int, actualOffset: Int): Long

    const val REVEAL_UNCHANGED = 0
    const val REVEAL_START = 1
    const val REVEAL_SUPPRESSED = 2
    const val REVEAL_RETIRE = 3
    const val REVEAL_ACCEPT = 4
    external fun renameName(text: String, seed: Boolean): Long
    external fun reveal(begin: Boolean, matches: Boolean, current: Boolean, suppressed: Boolean): Int

    external fun waveformValid(data: String): Boolean
    external fun waveformRevision(storage: Int, identity: String, size: Long, duration: Long): String?
    external fun waveformProof(
        storage: Int, identity: String, size: Long, duration: Long, revision: String, data: String?,
    ): Boolean
    external fun waveformRebind(
        storage: Int, identity: String, size: Long, duration: Long, revision: String, data: String,
        targetStorage: Int, targetIdentity: String, targetSize: Long, targetDuration: Long,
    ): String?
    external fun waveformProofs(geometry: LongArray, rows: Int, text: String): Long
    external fun waveformEncode(values: FloatArray): String?
    external fun waveformDecode(data: String, overview: FloatArray?): FloatArray?
    external fun waveformCoarse(values: FloatArray): FloatArray
    external fun incident(event: Int, facts: Int, value: Long): Long
    external fun incidentLabel(mode: Int, code: Int, status: Int): String
    external fun homeSnapshot(connection: Long, current: Long, generation: Long, latest: Long, facts: Int): Int
    external fun navigate(state: Long, event: Int, target: Int, a: Float, b: Float): Long
    external fun duration(event: Int, value: Int, maximum: Int, flags: Int): Int
    external fun quickTileDraft(frame: LongArray, op: Int, value: Int, maximum: Int, parent: Long, facts: Int): Int
    external fun quickTileCapacity(matches: Boolean, revision: Long, live: Long, maximum: Int): Int
    external fun quickTileFresh(seconds: Int, maximum: Int, retained: Double, priorMaximum: Int,
        priorRetained: Double, facts: Int): Long
    external fun retentionInput(size: Boolean, raw: String): Long
    external fun retentionAmount(size: Boolean, value: Double): Long
    external fun retentionForm(facts: Int, rate: Int, frame: Int, first: Int, looping: Int,
        firstBytes: Long, loopBytes: Long): Int
    external fun draft(state: Int, event: Int, dirty: Boolean, edited: Boolean, outputChanged: Boolean): Int
    external fun drag(event: Int, state: Long, flags: Int, a: Float, b: Float): Long
    external fun seek(op: Int, duration: Int, start: Int, end: Int, value: Int, aux: Int): Long
    external fun curveControls(previous: Int, hz: Int, next: Int, db: Int): Long
    external fun curveDrag(x: Float, y: Float, dx: Float, dy: Float, slop: Float,
        left: Float, top: Float, width: Float, height: Float): Long
    external fun touchAxis(start: Float, end: Float, extent: Float, minimum: Float, outside: Boolean): Long
    external fun layout(slot: Int, width: Int, height: Int, density: Float, left: Int, top: Int, right: Int,
        bottom: Int, reserved: Int, childWidth: Int, childHeight: Int): Long
}
