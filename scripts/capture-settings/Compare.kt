package app.smallthingz.reverb

fun main() {
    val base = ReverbService.RecorderConfigurationSnapshot(ExportFormat.WAV, ExportCodec.PCM_16,
        PcmSampleFormat.PCM_16, 48000, AudioSourceMode.MIC, ChannelMode.MONO, InputRouteMode.AUTO)
    val configs = listOf(null, base, base.copy(format = ExportFormat.FLAC), base.copy(flacCompression = 8),
        base.copy(sampleRate = 44100), base.copy(sampleFormat = PcmSampleFormat.PCM_FLOAT),
        base.copy(sourceMode = AudioSourceMode.DEFAULT), base.copy(channelMode = ChannelMode.STEREO),
        base.copy(routeMode = InputRouteMode.BUILTIN_MIC))
    for (old in configs) for (next in configs.filterNotNull()) {
        val changed = oracleChanged(old, next)
        val plan = captureSettingsPlan(old, next)
        check(plan.invalidateSample == changed && plan.restartLive == changed && plan.holdInput == changed)
    }
    for (bits in 0..127) {
        fun flag(mask: Int) = bits and mask != 0
        val enabled = flag(1)
        val blocked = flag(2)
        val timeout = flag(4)
        val failed = flag(8)
        val destroying = flag(16)
        val ui = flag(32)
        val retry = flag(64)
        check(settingsRuntimeKeepaliveShouldBeSticky(enabled, blocked, timeout, failed) ==
            oracleSticky(enabled, blocked, timeout, failed))
        check(CaptureLifetime.startupAllowsAutomaticListening(enabled, destroying, blocked, failed) ==
            oracleAuto(enabled, destroying, blocked, failed))
        check(shouldRetrySuspendedListeningWithForegroundUi(enabled, destroying, ui, blocked, timeout, failed, retry) ==
            oracleRetry(enabled, destroying, ui, blocked, timeout, failed, retry))
        for (state in 0..1) {
            check(CaptureLifetime.startupShouldRequeue(enabled, state, destroying, blocked, failed) ==
                oracleEnsure(enabled, state, destroying, blocked, failed))
            check(serviceHasHealthyListeningLifetime(state, enabled, blocked, timeout, failed) ==
                oracleHealthy(state, enabled, blocked, timeout, failed))
            check(serviceHasPendingCaptureInitializationLifetime(state == 1, enabled, blocked, timeout, failed) ==
                oraclePending(state == 1, enabled, blocked, timeout, failed))
        }
    }
    val limits = longArrayOf(Long.MIN_VALUE, -1, 0, 1, 3, 4, 7, 8, Long.MAX_VALUE)
    var checks = 0
    for (frame in intArrayOf(-1, 0, 1, 2, 4, 8, Int.MAX_VALUE)) for (mode in RetentionMode.entries) {
        for (a in limits) for (b in limits) for (bits in 0..63) {
            val retention = RetentionConfiguration(mode, a, b, b, a)
            fun f(mask: Int) = bits and mask != 0
            check(captureSettingsMayResumeLoopingInput(retention, f(1), f(2), frame, f(4), f(8), f(16), f(32)) ==
                oracleResume(retention, f(1), f(2), frame, f(4), f(8), f(16), f(32)))
            checks++
        }
    }
    var traces = 0
    fun compare(bits: Int, failure: String = "") {
        val before = ServiceTrace(bits, failure).run(true)
        val after = ServiceTrace(bits, failure).run(false)
        check(before == after) { "$bits/$failure: $before != $after" }
        traces++
    }
    for (bits in 0 until (1 shl 19)) compare(bits)
    for (bits in listOf(0, 1, 3, 515, 8195, 131075, 262147)) {
        for (event in listOf("gate", "read", "fail1", "intent", "seal", "release", "starttrue",
                "reload", "publish", "begin", "matchSIZE1024", "resume", "end", "target", "writable",
                "full", "tile", "notify")) compare(bits, event)
    }
    println("PASS 72 configuration pairs, 128 lifetime states, $checks continuity decisions, $traces apply traces")
}
