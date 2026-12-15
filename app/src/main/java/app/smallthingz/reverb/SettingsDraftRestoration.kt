package app.smallthingz.reverb

/** Values only: Activity recreation must not restore jobs, readiness or transaction ownership. */
internal data class SettingsUiDraft(
    val snapshot: SettingsSnapshot,
    val oneShotTimeText: String,
    val oneShotSizeText: String,
    val loopingTimeText: String,
    val loopingSizeText: String,
) {
    fun hasUnsavedChanges(baseline: SettingsSnapshot): Boolean {
        if (snapshot != baseline) return true
        return when (snapshot.retentionMode) {
            RetentionMode.TIME -> parseRetentionTimeSeconds(oneShotTimeText) == null ||
                parseRetentionTimeSeconds(loopingTimeText) == null
            RetentionMode.SIZE -> parseRetentionSizeMib(oneShotSizeText)?.takeIf { it >= 0.0 } == null ||
                parseRetentionSizeMib(loopingSizeText)?.takeIf { it >= 0.0 } == null
        }
    }

    // Primitive saveable values keep byte counts exact and enum identity independent of labels.
    fun save(autoStart: Boolean? = snapshot.autoStartAfterRestart): List<Any> = listOf(
        3,
        snapshot.themeMode.storageCode.toInt(),
        snapshot.retentionMode.storageCode.toInt(),
        snapshot.oneShotRetentionTime,
        snapshot.oneShotRetentionSizeBytes,
        snapshot.loopingRetentionTime,
        snapshot.loopingRetentionSizeBytes,
        snapshot.format?.storageCode?.toInt() ?: -1,
        snapshot.codec?.storageCode?.toInt() ?: -1,
        snapshot.sampleFormat.storageCode.toInt(),
        snapshot.source?.storageCode?.toInt() ?: -1,
        snapshot.channelMode?.storageCode?.toInt() ?: -1,
        snapshot.route?.storageCode?.toInt() ?: -1,
        snapshot.sampleRate,
        snapshot.exportDirectoryUri.orEmpty(),
        false, // Reserved legacy CPU-awake slot; later fields keep their wire positions.
        snapshot.flacCompression,
        snapshot.quickSaveEnabled,
        snapshot.quickSaveSeconds,
        snapshot.silenceGate,
        oneShotTimeText,
        oneShotSizeText,
        loopingTimeText,
        loopingSizeText,
        snapshot.silenceHistogram.orEmpty(),
        autoStart ?: "", // Absent means untouched; join the next durable hydration, not a stale value.
    )

    companion object {
        fun normalized(snapshot: SettingsSnapshot) = SettingsUiDraft(
            snapshot = snapshot,
            oneShotTimeText = formatRetentionTimeInput(snapshot.oneShotRetentionTime.toLong()),
            oneShotSizeText = formatRetentionSizeBytes(snapshot.oneShotRetentionSizeBytes),
            loopingTimeText = formatRetentionTimeInput(snapshot.loopingRetentionTime.toLong()),
            loopingSizeText = formatRetentionSizeBytes(snapshot.loopingRetentionSizeBytes),
        )

        fun restore(saved: List<Any>): SettingsUiDraft? = runCatching {
            require((saved.size == 24 && saved[0] == 1) || (saved.size == 25 && saved[0] == 2) ||
                (saved.size == 26 && saved[0] == 3))
            if (saved[0] == 3) require(saved[25] is Boolean || saved[25] == "")
            require(saved[15] is Boolean)
            fun <T> nullableCode(index: Int, decode: (Int) -> T?): T? {
                val code = saved[index] as Int
                return if (code == -1) null else requireNotNull(decode(code))
            }
            SettingsUiDraft(
                snapshot = SettingsSnapshot(
                    themeMode = requireNotNull(AppThemeMode.fromStorageCode(saved[1] as Int)),
                    retentionMode = requireNotNull(RetentionMode.fromStorageOrNull(saved[2] as Int)),
                    oneShotRetentionTime = saved[3] as Int,
                    oneShotRetentionSizeBytes = saved[4] as Long,
                    loopingRetentionTime = saved[5] as Int,
                    loopingRetentionSizeBytes = saved[6] as Long,
                    format = nullableCode(7, ExportFormat::fromStorageCode),
                    codec = nullableCode(8, ExportCodec::fromStorageCode),
                    sampleFormat = requireNotNull(PcmSampleFormat.fromStorageCode(saved[9] as Int)),
                    source = nullableCode(10) { code ->
                        AudioSourceMode.entries.firstOrNull { it.storageCode.toInt() == code }
                    },
                    channelMode = nullableCode(11, ChannelMode::fromStorageCode),
                    route = nullableCode(12, InputRouteMode::fromStorageCode),
                    sampleRate = saved[13] as Int,
                    exportDirectoryUri = (saved[14] as String).takeIf { it.isNotEmpty() },
                    flacCompression = saved[16] as Int,
                    quickSaveEnabled = saved[17] as Boolean,
                    quickSaveSeconds = saved[18] as Int,
                    silenceGate = saved[19] as String,
                    autoStartAfterRestart = if (saved[0] == 3) saved[25] as? Boolean ?: false else false,
                    silenceHistogram = if (saved[0] != 1) (saved[24] as? String)
                        ?.takeIf { decodeSilenceCalibrationHistogram(it) != null } else null,
                ),
                oneShotTimeText = saved[20] as String,
                oneShotSizeText = saved[21] as String,
                loopingTimeText = saved[22] as String,
                loopingSizeText = saved[23] as String,
            )
        }.getOrNull()
    }
}

internal data class SettingsDraftHydration(
    val baseline: SettingsSnapshot,
    val displayed: SettingsUiDraft,
    val restored: Boolean,
) {
    val hasUnsavedChanges: Boolean get() = displayed.hasUnsavedChanges(baseline)
    val themePreview: AppThemeMode? get() = displayed.snapshot.themeMode.takeIf { it != baseline.themeMode }
}

/** Pending restored values remain inert until a complete, current durable hydration succeeds. */
internal class SettingsDraftRestoration(
    private var pending: SettingsUiDraft? = null,
    pendingAutoStart: Boolean? = pending?.snapshot?.autoStartAfterRestart,
) {
    // Sole backing store of reverb_ui::settings::draft::Draft. Not a saved-state
    // format. Android owns the underlying immutable objects, never native handles.
    private val frame = LongArray(7)
    internal val phase get() = frame[0].toInt()
    internal val edit get() = frame[1]
    internal val output get() = frame[2]
    internal val calibration get() = frame[3].toInt()
    internal val dirty get() = frame[4] != 0L
    internal val activation get() = frame[5]

    internal fun send(op: Int, value: Boolean = false, extra: Boolean = false, a: Long = 0, b: Long = 0): Int =
        LibraryRouter.editSettings(frame, op, value, extra, a, b).also { check(it >= 0) }

    init {
        if (pending != null) send(0, a = when (pendingAutoStart) { null -> 1L; false -> 2L; true -> 3L })
    }

    internal fun release() { pending = null }

    fun save(panelActive: Boolean, hydrated: Boolean, persisting: Boolean, baseline: SettingsSnapshot,
        currentDraft: () -> SettingsUiDraft): List<Any> {
        if (!panelActive) return emptyList()
        val draft = (if (hydrated) currentDraft() else pending) ?: return emptyList()
        val value = draft.snapshot
        var changes = if (persisting) 1L else 0L
        if (hydrated) {
            if (value != baseline) changes = changes or 2L
            if (changes == 0L && draft != SettingsUiDraft.normalized(value)) changes = 4L
            if (value.autoStartAfterRestart != baseline.autoStartAfterRestart) changes = changes or 8L
            if (value.autoStartAfterRestart) changes = changes or 16L
        }
        return when (send(13, panelActive, hydrated, changes)) {
            1 -> draft.save(null)
            2 -> draft.save(false)
            3 -> draft.save(true)
            else -> emptyList()
        }
    }

    internal fun bind(decision: Int, baseline: SettingsUiDraft): SettingsDraftHydration {
        val restored = when (decision) {
            2 -> null
            3, 14 -> checkNotNull(pending).let {
                it.copy(snapshot = it.snapshot.copy(autoStartAfterRestart = decision == 14))
            }
            else -> error("Unknown draft binding")
        }
        release()
        return SettingsDraftHydration(baseline.snapshot, restored ?: baseline, restored != null)
    }

    // Frozen renderer compatibility: do not sample the host's values on stale reads.
    fun hydrate(expectedEditRevision: Long, currentEditRevision: Long,
        readBaseline: () -> SettingsUiDraft): SettingsDraftHydration? {
        if (send(16, a = expectedEditRevision, b = currentEditRevision) == 0) return null
        val baseline = readBaseline()
        return bind(send(14, baseline.snapshot.autoStartAfterRestart), baseline)
    }

    fun discard() { send(15); release() }

    companion object {
        fun restore(saved: List<Any>) = SettingsDraftRestoration(SettingsUiDraft.restore(saved),
            if (saved.firstOrNull() == 3) saved.getOrNull(25) as? Boolean else null)
    }
}
