package app.smallthingz.reverb

import smallthingz.ui.util.closePreservingPrimaryFailure

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

internal data class RetentionConfiguration(
    val mode: RetentionMode,
    val oneShotSeconds: Long,
    val oneShotSizeBytes: Long,
    val loopingSeconds: Long,
    val loopingSizeBytes: Long,
)

internal data class RetentionPreferenceValues(
    val modePresent: Boolean,
    val modeCode: Int?,
    val oneShotSeconds: Long?,
    val oneShotSizeBytes: Long?,
    val loopingSeconds: Long?,
    val loopingSizeBytes: Long?,
    val digestPresent: Boolean = false,
    val digest: String? = null,
)

internal enum class RetentionConfigurationSource {
    PREFERENCES,
    RECOVERY,
    DEFAULTS,
}

internal data class ResolvedRetentionConfiguration(
    val configuration: RetentionConfiguration,
    val source: RetentionConfigurationSource,
)

internal enum class RetentionRecoveryReadState {
    MISSING,
    VALID,
    INVALID,
}

internal data class RetentionRecoveryRead(
    val state: RetentionRecoveryReadState,
    val configuration: RetentionConfiguration? = null,
    val matchesPublication: Boolean = false,
)

/** In-process proof of the exact descriptor revision that crossed both write barriers. */
internal class RetentionRecoveryPublication(
    private val baseFile: File,
    private val configuration: RetentionConfiguration,
    private val descriptorIdentity: String,
) {
    fun hasNoPendingFilesAt(path: File): Boolean =
        path == baseFile &&
            storagePathState(File(path.path + ".new")) == StoragePathState.MISSING &&
            storagePathState(File(path.path + ".bak")) == StoragePathState.MISSING

    fun matchesRead(path: File, configuration: RetentionConfiguration, readIdentity: String?): Boolean =
        this.configuration == configuration && descriptorIdentity == readIdentity &&
            hasNoPendingFilesAt(path) && atomicFileReadDescriptorRemainsCurrent(path, descriptorIdentity)
}

internal fun legacyRetentionPreferencesAllowed(recoveryState: RetentionRecoveryReadState): Boolean =
    recoveryState == RetentionRecoveryReadState.MISSING

private val retentionPersistenceLock = Any()

internal fun <T> withRetentionPersistenceLock(block: () -> T): T =
    synchronized(retentionPersistenceLock) { block() }

internal fun persistRetentionTransaction(
    writeNewRecovery: () -> Boolean,
    commitNewPreferences: () -> Boolean,
    restoreRecovery: () -> Boolean,
    restorePreferences: () -> Boolean,
): Boolean = withRetentionPersistenceLock {
    // Rust selects the write/rollback order. Hold the original lock across the
    // complete operation; retain Java throwable identities and suppression order.
    var primary: Throwable? = null
    var rollback: Throwable? = null
    val committed = CapturePolicy.retentionCommit { step ->
        try {
            when (step) {
                0 -> writeNewRecovery()
                1 -> commitNewPreferences()
                2 -> restoreRecovery().also { check(it) { "Retention recovery rollback returned false" } }
                3 -> restorePreferences().also { check(it) { "Retention preferences rollback returned false" } }
                else -> error("Invalid retention operation")
            }
        } catch (error: Throwable) {
            val prior = rollback
            if (step < 2) primary = error
            else if (prior == null) rollback = error
            else if (prior !== error) prior.addSuppressed(error)
            false
        }
    }
    primary?.let { error ->
        rollback?.takeIf { it !== error }?.let { failed ->
            error.addSuppressed(failed)
            failed.suppressed.forEach { if (it !== error && it !== failed) error.addSuppressed(it) }
        }
        throw error
    }
    rollback?.let { throw it }
    committed
}

internal fun defaultRetentionConfiguration(): RetentionConfiguration = RetentionConfiguration(
    mode = RetentionMode.SIZE,
    oneShotSeconds = DEFAULT_RETENTION_SECONDS,
    oneShotSizeBytes = DEFAULT_RETENTION_SIZE_BYTES,
    loopingSeconds = DEFAULT_RETENTION_SECONDS,
    loopingSizeBytes = DEFAULT_RETENTION_SIZE_BYTES,
)

internal fun readRetentionPreferenceValues(prefs: SharedPreferences): RetentionPreferenceValues =
    RetentionPreferenceValues(
        modePresent = prefs.contains(PrefKey.RETENTION_MODE),
        modeCode = if (prefs.contains(PrefKey.RETENTION_MODE)) {
            prefs.safeInt(PrefKey.RETENTION_MODE, Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE }
        } else null,
        oneShotSeconds = safePreferenceLong(prefs, PrefKey.ONE_SHOT_RETENTION_SECONDS),
        oneShotSizeBytes = safePreferenceLong(prefs, PrefKey.ONE_SHOT_AUDIO_MEMORY_SIZE),
        loopingSeconds = safePreferenceLong(prefs, PrefKey.RETENTION_SECONDS),
        loopingSizeBytes = safePreferenceLong(prefs, PrefKey.AUDIO_MEMORY_SIZE),
        digestPresent = prefs.contains(PrefKey.RETENTION_CONFIG_DIGEST),
        digest = if (prefs.contains(PrefKey.RETENTION_CONFIG_DIGEST)) {
            prefs.safeString(PrefKey.RETENTION_CONFIG_DIGEST)
        } else null,
    )

private fun safePreferenceLong(prefs: SharedPreferences, key: PrefKey): Long? {
    if (!prefs.contains(key)) return null
    return prefs.safeLong(key, Long.MIN_VALUE).takeIf { it >= 0L }
}

/** Cold recovery only. The Android reader supplies detached values; Rust owns fallback and read authority. */
internal object RetentionReadPlan {
    private val rows = CapturePolicy.retentionReadPlans().also { check(it.size == 24) }

    fun row(primary: RetentionConfiguration?, recovery: RetentionConfiguration?) =
        rows[(primary != null).bit(1) or (recovery != null).bit(2) or (primary == recovery).bit(4)].toInt()

    fun source(plan: Int, history: Boolean, display: Boolean) =
        plan ushr (if (!history) 0 else if (display) 4 else 2) and 3
    fun probe(plan: Int, display: Boolean) = plan and (if (display) 128 else 64) != 0

    fun publication(preferences: Boolean, current: Boolean, equal: Boolean, complete: Boolean) =
        rows[8 + (preferences.bit(1) or current.bit(2) or equal.bit(4) or complete.bit(8))].toInt()
}

private fun Boolean.bit(mask: Int) = if (this) mask else 0
// Keep all malformed signed values distinct from absence at the wire boundary.
private fun Long?.retentionField() = this?.coerceAtLeast(-1L) ?: Long.MIN_VALUE

internal fun retentionConfigurationFromPreferences(
    values: RetentionPreferenceValues,
    recoveryFallback: RetentionConfiguration? = null,
    allowLegacyWithoutDigest: Boolean = true,
): RetentionConfiguration? {
    val fields = with(values) {
        CapturePolicy.retentionPreferences(modePresent.bit(1) or digestPresent.bit(2) or allowLegacyWithoutDigest.bit(4),
            modeCode ?: -1, oneShotSeconds.retentionField(), oneShotSizeBytes.retentionField(),
            loopingSeconds.retentionField(), loopingSizeBytes.retentionField(),
            recoveryFallback?.oneShotSeconds ?: DEFAULT_RETENTION_SECONDS, recoveryFallback?.oneShotSizeBytes ?: DEFAULT_RETENTION_SIZE_BYTES,
            recoveryFallback?.loopingSeconds ?: DEFAULT_RETENTION_SECONDS, recoveryFallback?.loopingSizeBytes ?: DEFAULT_RETENTION_SIZE_BYTES)
    } ?: return null
    val mode = checkNotNull(RetentionMode.fromStorageOrNull(fields[0].toInt()))
    val configuration = RetentionConfiguration(mode, fields[1], fields[2], fields[3], fields[4])
    return configuration.takeIf { !values.digestPresent || retentionPreferenceDigestMatches(values, it) }
}

private data class RetentionReadSnapshot(
    val values: RetentionPreferenceValues,
    val recoveryRead: RetentionRecoveryRead,
) {
    val recovery: RetentionConfiguration? get() = recoveryRead.configuration

    fun primaryWithRecoveryFallback(): RetentionConfiguration? = retentionConfigurationFromPreferences(
        values = values,
        recoveryFallback = recovery,
        allowLegacyWithoutDigest = legacyRetentionPreferencesAllowed(recoveryRead.state),
    )
}

private fun retentionReadSnapshot(context: Context): RetentionReadSnapshot = RetentionReadSnapshot(
    values = readRetentionPreferenceValues(getRecorderPreferences(context)),
    recoveryRead = readRetentionRecovery(context),
)

internal fun retentionConfigurationForOperationalRead(context: Context): RetentionConfiguration? =
    withRetentionPersistenceLock {
        val snapshot = retentionReadSnapshot(context)
        val primary = snapshot.primaryWithRecoveryFallback()
        val historyExists = retentionResolutionNeedsHistoryProbe(primary, snapshot.recovery) &&
            hasPersistedBufferHistoryArtifacts(context)
        resolveRetentionConfiguration(primary, snapshot.recovery, historyExists)?.configuration
    }

internal data class RetentionSettingsBaseline(
    val rollbackConfiguration: RetentionConfiguration,
    val matchingConfiguration: RetentionConfiguration?,
)

internal fun retentionConfigurationForRead(context: Context): RetentionConfiguration =
    readRetentionSettingsBaseline(context).rollbackConfiguration

internal fun readRetentionSettingsBaseline(context: Context): RetentionSettingsBaseline =
    withRetentionPersistenceLock {
        val snapshot = retentionReadSnapshot(context)
        val verifiedPrimary = retentionConfigurationFromPreferences(
            values = snapshot.values,
            recoveryFallback = null,
            allowLegacyWithoutDigest = false,
        )
        val plan = RetentionReadPlan.row(verifiedPrimary, snapshot.recovery)
        val historyExists = RetentionReadPlan.probe(plan, display = true) && hasPersistedBufferHistoryArtifacts(context)
        RetentionSettingsBaseline(
            rollbackConfiguration = preferredRetentionConfigurationForRead(verifiedPrimary, snapshot.recovery, historyExists)
                ?: snapshot.primaryWithRecoveryFallback()
                ?: snapshot.recovery
                ?: defaultRetentionConfiguration(),
            matchingConfiguration = verifiedPrimary?.takeIf {
                it == snapshot.recovery && snapshot.values.hasAllRetentionFields()
            },
        )
    }

internal fun RetentionPreferenceValues.hasAllRetentionFields(): Boolean =
    modePresent && modeCode != null && oneShotSeconds != null && oneShotSizeBytes != null &&
        loopingSeconds != null && loopingSizeBytes != null

internal fun preferredRetentionConfigurationForRead(
    verifiedPrimary: RetentionConfiguration?,
    recovery: RetentionConfiguration?,
    historyExists: Boolean,
): RetentionConfiguration? = when (RetentionReadPlan.source(RetentionReadPlan.row(verifiedPrimary, recovery), historyExists, display = true)) {
    1 -> verifiedPrimary
    2 -> recovery
    else -> null
}

internal fun retentionMutationIsSafe(context: Context): Boolean =
    withRetentionPersistenceLock {
        val snapshot = retentionReadSnapshot(context)
        snapshot.primaryWithRecoveryFallback() != null || snapshot.recovery != null ||
            !hasPersistedBufferHistoryArtifacts(context)
    }

internal fun persistedBufferHistoryRootMayContainData(root: File): Boolean {
    val chunks = File(root, BUFFER_CHUNKS_FOLDER_NAME)
    return when (storageDirectoryState(chunks)) {
        StoragePathState.MISSING -> false
        StoragePathState.UNAVAILABLE -> true
        StoragePathState.PRESENT -> try {
            // An existence probe must not allocate an array for a multi-day history.
            Files.newDirectoryStream(chunks.toPath()).use { entries ->
                entries.any { child -> storagePathMayContainData(storagePathState(child.toFile())) }
            }
        } catch (_: Exception) {
            true // An unreadable directory is possible history, never an empty buffer.
        }
    }
}

internal fun hasPersistedBufferHistoryArtifacts(context: Context): Boolean {
    return persistedBufferHistoryRootMayContainData(
        File(context.noBackupFilesDir, BUFFER_CACHE_FOLDER_NAME),
    ) || persistedBufferHistoryRootMayContainData(
        File(context.noBackupFilesDir, ONE_SHOT_BUFFER_CACHE_FOLDER_NAME),
    )
}

internal fun retentionResolutionNeedsHistoryProbe(
    primary: RetentionConfiguration?,
    recovery: RetentionConfiguration?,
): Boolean = RetentionReadPlan.probe(RetentionReadPlan.row(primary, recovery), display = false)

internal fun resolveRetentionConfiguration(
    primary: RetentionConfiguration?,
    recovery: RetentionConfiguration?,
    historyExists: Boolean,
): ResolvedRetentionConfiguration? = when (RetentionReadPlan.source(RetentionReadPlan.row(primary, recovery), historyExists, display = false)) {
    1 -> ResolvedRetentionConfiguration(checkNotNull(primary), RetentionConfigurationSource.PREFERENCES)
    2 -> ResolvedRetentionConfiguration(checkNotNull(recovery), RetentionConfigurationSource.RECOVERY)
    3 -> ResolvedRetentionConfiguration(defaultRetentionConfiguration(), RetentionConfigurationSource.DEFAULTS)
    else -> null
}

internal fun retentionConfigurationDigest(configuration: RetentionConfiguration): String =
    MessageDigest.getInstance("SHA-256")
        .digest(configuration.wireBytes(journal = false))
        .toHexString()

internal fun retentionPreferenceDigestMatches(
    values: RetentionPreferenceValues,
    configuration: RetentionConfiguration,
): Boolean {
    if (!values.digestPresent) return false
    val digest = values.digest?.lowercase()?.takeIf(::isSha256Hex) ?: return false
    return digest == retentionConfigurationDigest(configuration)
}

private fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

private fun RetentionConfiguration.wireBytes(journal: Boolean) = requireNotNull(
    CapturePolicy.retentionBytes(mode.storageCode.toInt(), oneShotSeconds, oneShotSizeBytes,
        loopingSeconds, loopingSizeBytes, journal),
) { "Invalid retention geometry" }

internal fun encodeRetentionRecoveryConfiguration(configuration: RetentionConfiguration): ByteArray =
    configuration.wireBytes(journal = true)

internal fun decodeRetentionRecoveryConfiguration(bytes: ByteArray): RetentionConfiguration? {
    val fields = LongArray(4)
    val mode = RetentionMode.fromStorageOrNull(CapturePolicy.readRetention(bytes, fields)) ?: return null
    return RetentionConfiguration(mode, fields[0], fields[1], fields[2], fields[3])
}

internal fun readBoundedRetentionRecoveryBytes(input: InputStream): ByteArray? {
    val bytes = ByteArray(RETENTION_RECOVERY_FILE_BYTES + 1)
    var offset = 0
    while (offset < bytes.size) {
        val count = input.read(bytes, offset, bytes.size - offset)
        when {
            count < 0 -> break
            count > 0 -> offset += count
            else -> {
                // InputStream permits a zero-length progress result. Force one-byte progress so
                // a malformed/custom stream cannot spin startup recovery forever.
                val value = input.read()
                if (value < 0) break
                bytes[offset++] = value.toByte()
            }
        }
    }
    if (offset > RETENTION_RECOVERY_FILE_BYTES) return null
    return bytes.copyOf(offset)
}

internal fun readRetentionRecovery(
    context: Context,
    publication: RetentionRecoveryPublication? = null,
): RetentionRecoveryRead {
    val baseFile = retentionRecoveryFile(context)
    val atomicFile = AtomicFile(baseFile)
    val eligiblePublication = publication?.takeIf { it.hasNoPendingFilesAt(baseFile) }
    when (atomicFileRegularBackingState(baseFile)) {
        StoragePathState.MISSING -> return RetentionRecoveryRead(RetentionRecoveryReadState.MISSING)
        StoragePathState.UNAVAILABLE -> return RetentionRecoveryRead(RetentionRecoveryReadState.INVALID)
        StoragePathState.PRESENT -> Unit
    }
    var verifiedIdentity: String? = null
    val bytes = try {
        // Let AtomicFile recover a regular backup/new-file state, then bind the descriptor it
        // actually opened back to the recovered regular base before consuming durable authority.
        atomicFile.openRead().use { input ->
            val descriptorIdentity = bindAtomicFileReadDescriptor(baseFile, input.fd)
                ?: return RetentionRecoveryRead(RetentionRecoveryReadState.INVALID)
            val value = readBoundedRetentionRecoveryBytes(input)
                ?: return RetentionRecoveryRead(RetentionRecoveryReadState.INVALID)
            if (!atomicFileReadDescriptorRemainsCurrent(baseFile, descriptorIdentity)) {
                return RetentionRecoveryRead(RetentionRecoveryReadState.INVALID)
            }
            verifiedIdentity = descriptorIdentity
            value
        }
    } catch (_: FileNotFoundException) {
        return RetentionRecoveryRead(
            if (atomicFileRegularBackingState(baseFile) == StoragePathState.MISSING) {
                RetentionRecoveryReadState.MISSING
            } else {
                RetentionRecoveryReadState.INVALID
            },
        )
    } catch (_: Exception) {
        return RetentionRecoveryRead(RetentionRecoveryReadState.INVALID)
    }
    val configuration = decodeRetentionRecoveryConfiguration(bytes)
        ?: return RetentionRecoveryRead(RetentionRecoveryReadState.INVALID)
    return RetentionRecoveryRead(
        RetentionRecoveryReadState.VALID,
        configuration,
        matchesPublication = eligiblePublication?.matchesRead(baseFile, configuration, verifiedIdentity) == true,
    )
}

internal inline fun atomicWriteFailureResult(
    primary: Exception,
    rollback: () -> Unit,
): Boolean {
    try {
        rollback()
    } catch (rollbackError: Exception) {
        if (rollbackError !== primary) primary.addSuppressed(rollbackError)
        throw primary
    }
    return false
}

internal fun writeRetentionRecoveryConfiguration(
    context: Context,
    configuration: RetentionConfiguration,
    onPublication: ((RetentionRecoveryPublication) -> Unit)? = null,
): Boolean {
    val baseFile = retentionRecoveryFile(context)
    if (atomicFileRegularBackingState(baseFile) == StoragePathState.UNAVAILABLE) return false
    val atomicFile = AtomicFile(baseFile)
    val bytes = runCatching { encodeRetentionRecoveryConfiguration(configuration) }.getOrNull() ?: return false
    var output: java.io.FileOutputStream? = null
    return try {
        val activeOutput = atomicFile.startWrite()
        output = activeOutput
        activeOutput.write(bytes)
        finishDurableAtomicWrite(
            baseFile = baseFile,
            output = activeOutput,
            finishWrite = atomicFile::finishWrite,
            syncDirectory = { syncRetentionRecoveryDirectory(context) },
            onPublicationStarted = { output = null },
            onPublishedIdentity = onPublication?.let { publish ->
                { identity: String -> publish(RetentionRecoveryPublication(baseFile, configuration, identity)) }
            },
        )
        true
    } catch (error: Exception) {
        val failedOutput = output
        atomicWriteFailureResult(error) {
            if (failedOutput != null) atomicFile.failWrite(failedOutput)
        }
    }
}

@SuppressLint("UseKtx") // commit() Boolean is required by the retention transaction.
internal fun restoreRetentionConfigurationToPreferences(
    prefs: SharedPreferences,
    configuration: RetentionConfiguration,
): Boolean = prefs.edit()
    .putInt(PrefKey.RETENTION_MODE, configuration.mode.storageCode.toInt())
    .putLong(PrefKey.ONE_SHOT_RETENTION_SECONDS, configuration.oneShotSeconds)
    .putLong(PrefKey.ONE_SHOT_AUDIO_MEMORY_SIZE, configuration.oneShotSizeBytes)
    .putLong(PrefKey.RETENTION_SECONDS, configuration.loopingSeconds)
    .putLong(PrefKey.AUDIO_MEMORY_SIZE, configuration.loopingSizeBytes)
    .putString(PrefKey.RETENTION_CONFIG_DIGEST, retentionConfigurationDigest(configuration))
    .commit()

private fun retentionRecoveryFile(context: Context): File =
    File(context.noBackupFilesDir, RETENTION_RECOVERY_FILE_NAME)

internal inline fun durableBarrierAndCloseSucceeded(
    barrier: () -> Unit,
    close: () -> Unit,
): Boolean {
    var failure: Throwable? = null
    try {
        barrier()
    } catch (error: Throwable) {
        failure = error
    }
    failure = closePreservingPrimaryFailure(failure, close)
    return failure == null
}

private fun syncRetentionRecoveryDirectory(context: Context): Boolean {
    val directory = context.noBackupFilesDir
    val descriptor = runCatching {
        Os.open(directory.absolutePath, OsConstants.O_RDONLY, 0)
    }.getOrNull() ?: return false
    return durableBarrierAndCloseSucceeded(
        barrier = { Os.fsync(descriptor) },
        close = { Os.close(descriptor) },
    )
}

private const val RETENTION_RECOVERY_FILE_NAME = "retention-config.v1"
private const val RETENTION_RECOVERY_FILE_BYTES = 48
