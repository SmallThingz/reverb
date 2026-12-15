package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.Boundary
import app.smallthingz.reverb.CaptureWriter.Effect
import app.smallthingz.reverb.CaptureWriter.Partial
import app.smallthingz.reverb.CaptureWriter.Retirement
import smallthingz.ui.util.closePreservingPrimaryFailure

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32

/** Sequential chunk IDs share one occupancy word. Sparse recovered IDs allocate only occupied words. */
internal class LiveChunkIds {
    private val words = HashMap<UInt, Long>()

    operator fun contains(id: UInt): Boolean {
        val word = words[id shr 6] ?: return false
        return word and bit(id) != 0L
    }

    fun add(id: UInt): Boolean {
        val key = id shr 6
        val word = words[key] ?: 0L
        val mask = bit(id)
        if (word and mask != 0L) return false
        words[key] = word or mask
        return true
    }

    fun remove(id: UInt): Boolean {
        val key = id shr 6
        val word = words[key] ?: return false
        val mask = bit(id)
        if (word and mask == 0L) return false
        val remaining = word and mask.inv()
        if (remaining == 0L) words.remove(key) else words[key] = remaining
        return true
    }

    private fun bit(id: UInt): Long = 1L shl (id.toInt() and 63)
}

internal fun normalizeRetentionValue(
    retentionMode: RetentionMode,
    requestedRetentionValue: Long,
    frameBytes: Int,
): Long {
    return CaptureWriter.limit(retentionMode.storageCode.toInt(), requestedRetentionValue, frameBytes)
}

internal fun oneShotWritableBytes(
    retentionMode: RetentionMode,
    retentionValue: Long,
    retainedPayloadBytes: Long,
    retainedDurationSeconds: Double,
    sampleRate: Int,
    frameBytes: Int,
): Long = CaptureWriter.available(retentionMode.storageCode.toInt(), retentionValue, retainedPayloadBytes,
    retainedDurationSeconds, sampleRate, frameBytes)

internal fun oneShotRetainedChunkBytesForTime(
    retentionSeconds: Long,
    retainedDurationBeforeChunk: Double,
    chunkSampleFrames: Long,
    sampleRate: Int,
    frameBytes: Int,
): Long = CaptureWriter.trim(CaptureWriter.TIME, retentionSeconds, 0L, retainedDurationBeforeChunk,
    chunkSampleFrames, sampleRate, frameBytes)

private fun forceAudioStoreDirectoryDurable(directory: File) = forceRecordingDirectoryDurable(directory)

internal enum class AtomicChunkReplacementState { ORIGINAL, REPLACEMENT, UNCERTAIN }

internal fun classifyAtomicChunkReplacementAfterFailure(
    original: CopyDigest,
    replacement: CopyDigest,
    observedTarget: CopyDigest?,
): AtomicChunkReplacementState = when {
    observedTarget == null -> AtomicChunkReplacementState.UNCERTAIN
    copyDigestMatches(replacement, observedTarget) -> AtomicChunkReplacementState.REPLACEMENT
    copyDigestMatches(original, observedTarget) -> AtomicChunkReplacementState.ORIGINAL
    else -> AtomicChunkReplacementState.UNCERTAIN
}

internal fun replaceAudioChunkAtomically(source: File, target: File) {
    try {
        Files.move(
            source.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (error: AtomicMoveNotSupportedException) {
        throw IOException("Atomic audio-chunk replacement is unavailable", error)
    }
}

internal fun publishAudioIndex(
    target: File,
    write: (OutputStream) -> Unit,
    publish: (File, File) -> Unit = ::replaceAudioIndex,
) {
    val temp = File(target.parentFile, target.name + ".tmp")
    // The directory has a single store owner. An interrupted checkpoint can leave this slot
    // populated. Discard its unpublished entry and open a new file for this attempt.
    val path = temp.toPath()
    fun create() = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    val output = try {
        create()
    } catch (exists: FileAlreadyExistsException) {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw exists
        Files.delete(path)
        create()
    }
    output.use { channel ->
        write(Channels.newOutputStream(channel))
        channel.force(true)
    }
    publish(temp, target)
}

private fun replaceAudioIndex(source: File, target: File) {
    try {
        Files.move(
            source.toPath(), target.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
        )
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun moveAudioChunkForPreservation(source: File, target: File) {
    Files.move(source.toPath(), target.toPath())
}

/** One leased store must never park runnable or unclassified work in the other store. */
internal fun retentionPassWaitsOnlyForLeases(
    looping: PersistentAudioChunkStore.RetentionMaintenanceStep,
    oneShot: PersistentAudioChunkStore.RetentionMaintenanceStep,
): Boolean = retentionPassSummary(looping, oneShot) and CapturePolicy.LEASE_ONLY != 0

internal fun retentionPassSummary(
    looping: PersistentAudioChunkStore.RetentionMaintenanceStep,
    oneShot: PersistentAudioChunkStore.RetentionMaintenanceStep,
): Int = CapturePolicy.retentionSummary(
    looping.needsMore, looping.blocked, looping.progressed, looping.blockedOnLease,
    oneShot.needsMore, oneShot.blocked, oneShot.progressed, oneShot.blockedOnLease,
)

/**
 * Disk-backed append-only PCM timeline.
 *
 * Completed chunks are immutable. The only mutable audio file is the newest ACTIVE chunk.
 * Chronology lives in [chunks], not in numeric filename ordering, so UInt32 wrap is harmless.
 */
internal class PersistentAudioChunkStore internal constructor(
    private val rootDirectory: File,
    @Suppress("UNUSED_PARAMETER") legacyDirectory: File?,
    private val overwriteOldest: Boolean,
    private val directorySync: (File) -> Unit = ::forceAudioStoreDirectoryDurable,
    private val atomicChunkReplace: (File, File) -> Unit = ::replaceAudioChunkAtomically,
    private val onUnexpectedRecovery: (String) -> Unit = {},
    private val onMaintenanceNeeded: () -> Unit = {},
    private val directoryOwnership: AudioStoreDirectoryOwnership? = null,
    private val requireDirectoryAdmission: Boolean = false,
    private val preservationFileIdentity: (File) -> String = ::resolveFileIdentity,
    private val preservationPathState: (File) -> StoragePathState = ::storagePathState,
    private val preservationMove: (File, File) -> Unit = ::moveAudioChunkForPreservation,
    private val mutableSlotSync: (java.io.FileDescriptor) -> Unit = { it.sync() },
) : Closeable {
    constructor(
        context: Context,
        cacheFolderName: String = BUFFER_CACHE_FOLDER_NAME,
        legacyCacheFolderName: String? = LEGACY_BUFFER_CACHE_FOLDER_NAME,
        overwriteOldest: Boolean = true,
        onUnexpectedRecovery: (String) -> Unit = {},
        onMaintenanceNeeded: () -> Unit = {},
    ) : this(
        rootDirectory = File(context.noBackupFilesDir, cacheFolderName),
        legacyDirectory = legacyCacheFolderName?.let { File(context.noBackupFilesDir, it) },
        overwriteOldest = overwriteOldest,
        onUnexpectedRecovery = onUnexpectedRecovery,
        onMaintenanceNeeded = onMaintenanceNeeded,
        directoryOwnership = processAudioStoreDirectoryOwnership,
        requireDirectoryAdmission = true,
    )

    internal constructor(
        rootDirectory: File,
        overwriteOldest: Boolean = true,
        directorySync: (File) -> Unit = ::forceAudioStoreDirectoryDurable,
        atomicChunkReplace: (File, File) -> Unit = ::replaceAudioChunkAtomically,
        onMaintenanceNeeded: () -> Unit = {},
        directoryOwnership: AudioStoreDirectoryOwnership? = null,
        requireDirectoryAdmission: Boolean = false,
        preservationFileIdentity: (File) -> String = ::resolveFileIdentity,
        preservationPathState: (File) -> StoragePathState = ::storagePathState,
        preservationMove: (File, File) -> Unit = ::moveAudioChunkForPreservation,
        mutableSlotSync: (java.io.FileDescriptor) -> Unit = { it.sync() },
    ) : this(
        rootDirectory,
        legacyDirectory = null,
        overwriteOldest = overwriteOldest,
        directorySync = directorySync,
        atomicChunkReplace = atomicChunkReplace,
        onUnexpectedRecovery = {},
        onMaintenanceNeeded = onMaintenanceNeeded,
        directoryOwnership = directoryOwnership,
        requireDirectoryAdmission = requireDirectoryAdmission,
        preservationFileIdentity = preservationFileIdentity,
        preservationPathState = preservationPathState,
        preservationMove = preservationMove,
        mutableSlotSync = mutableSlotSync,
    )

    private val chunksDirectory = File(rootDirectory, BUFFER_CHUNKS_FOLDER_NAME)
    private val indexA = File(rootDirectory, BUFFER_INDEX_A_FILE_NAME)
    private val indexB = File(rootDirectory, BUFFER_INDEX_B_FILE_NAME)
    private val quarantineDirectory = File(rootDirectory, "preserved")
    private val retiredDirectory = File(rootDirectory, "retired")

    private val chunks = ArrayDeque<ChunkRecord>()
    private val liveChunkIds = LiveChunkIds()
    private val retiredById = HashMap<UInt, ChunkRecord>()
    // Only unleased retirees are eligible. Keep this subset at ownership transitions so
    // each maintenance pass does not rescan all the retirees pinned by a history lease.
    private val eligibleRetiredById = LinkedHashMap<UInt, ChunkRecord>()
    private val durablePinBlockedRetiredIds = HashSet<UInt>()
    private val retiredDeletionClaims = HashMap<UInt, PendingRetiredDeletionClaim>()
    private val retirementTombstoneDurabilityPending = HashSet<UInt>()
    private val retirementTombstoneRemovalDurabilityPending = HashSet<UInt>()

    private var directoryOwner: Closeable? = null
    private var directoryAdmission: DirectoryAdmission? = null
    private var activeRangeLeases = 0
    @Volatile private var rangeLeaseCloseFailed = false

    // Release failures may be reported by an owner without escaping its successful work.
    internal fun hasRangeLeaseCloseFailure(): Boolean = rangeLeaseCloseFailed

    private var loaded = false
    private var closed = false
    private var recoveredTornBatches: DurablePcmPins.RecoveredTornBatches? = null
    private var indexGeneration = 0L
    private var captureGapIndexPending = false
    private var nextChunkId = 0u
    private var retainedPayloadBytes = 0L
    private var retainedDurationSeconds = 0.0
    private var retainedDurationCompensation = 0.0
    private var pendingOneShotRetentionTruncation = false
    private var pendingLoopingRetentionTruncation = false
    private var deferredRetentionCleanup = false

    private var retentionMode = RetentionMode.SIZE
    private var retentionValue = Long.MAX_VALUE
    private var configuredSampleRate = 0
    private var configuredChannelCount = 0
    private var configuredSampleFormat = PcmSampleFormat.PCM_16

    private var activeRecord: ChunkRecord? = null
    // Set only after a successful payload-limit rollover, never recovered across a capture restart.
    private var pendingCaptureContinuationId: UInt? = null
    private var activeAccess: RandomAccessFile? = null
    // Retention reads run under the store monitor and consume each block before reading the next.
    private var retentionReadBuffer: ByteArray? = null
    // Slot writes are serialized by this store; the descriptor consumes the array synchronously.
    private val chunkSlotBytes = ByteArray(CHUNK_SLOT_BYTES)
    private val chunkHeaderBytes = ByteArray(CHUNK_HEADER_BYTES)
    private var activePayloadCrc = CRC32()
    private val writerMode: Int get() = retentionMode.storageCode.toInt() or
        (if (overwriteOldest) CaptureWriter.LOOPING else 0)
    private var writerGrant = 0L
    private var oneShotInterior = 0L
    private var activeDurablePayloadBytes = 0L
    private var activeAppendBoundaryFailure: IOException? = null
    private var terminalStorageFailure: IOException? = null
    private var pendingRecoveryPreservationCommit: PendingRecoveryPreservationCommit? = null
    private var initialDirectoryBarriersStarted = false
    private var rootParentDirectoryDurabilityPending = false
    private var rootDirectoryDurabilityPending = false
    private var preservedDirectoryRecoveryComplete = false
    private var lastWriteAtMillis = 0L

    data class Snapshot(
        val filledBytes: Long,
        val durationSeconds: Double,
        val chunkCount: Int,
        val currentSampleRate: Int,
        val currentChannelCount: Int,
        val currentSampleFormat: PcmSampleFormat,
        val lastWriteAtMillis: Long,
    )

    data class ReadResult(
        val sampleBytes: Long,
        val durationSeconds: Double,
    )

    data class ClearStep(
        val removedPayloadBytes: Long,
        val remainingPayloadBytes: Long,
        val remainingChunkCount: Int,
        val complete: Boolean,
    )

    data class RetentionMaintenanceStep(
        val progressed: Boolean,
        val needsMore: Boolean,
        val blocked: Boolean,
        val blockedOnLease: Boolean = false,
    )

    private enum class RetentionStepOutcome { PROGRESSED, LEASE_BLOCKED, BLOCKED }

    fun interface Consumer {
        fun consume(array: ByteArray, offset: Int, count: Int): Int
    }

    /** Select the Service's cleanup policy before a history probe can trigger recovery. */
    @Synchronized
    fun enableDeferredRetentionCleanup() {
        check(!closed) { "PersistentAudioChunkStore is closed" }
        deferredRetentionCleanup = true
    }

    @Synchronized
    fun configure(
        requestedRetentionMode: RetentionMode,
        requestedRetentionValue: Long,
        requestedSampleRate: Int,
        requestedChannelCount: Int,
        sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
        deferRetentionCleanup: Boolean = false,
    ) {
        pendingCaptureContinuationId = null
        // The service's background-maintenance policy also applies to restart recovery.
        // Reconstruct the live timeline first; do not synchronously hash/unlink every old
        // range lease before the first recorder state can be delivered.
        if (!loaded) deferredRetentionCleanup = deferRetentionCleanup
        ensureLoadedLocked()

        boundary(Boundary.CONFIGURE, requestedRetentionMode, requestedRetentionValue, requestedSampleRate,
            requestedChannelCount, sampleFormat, deferRetentionCleanup)
    }

    @Synchronized
    fun append(
        array: ByteArray,
        offset: Int,
        count: Int,
    ): Int = appendCapturedAt(array, offset, count, null)

    /**
     * Optional source timestamps preserve omitted spans. The mapper is called synchronously
     * at new chunk starts, using a frame offset relative to the submitted slice.
     */
    fun appendCapturedAt(
        array: ByteArray,
        offset: Int,
        count: Int,
        startedAtMillis: Long?,
        chunkStartMillisAtFrame: ((Int) -> Long)? = null,
    ): Int = appendCapturedAt(array, offset, count, startedAtMillis != null, startedAtMillis ?: 0L,
        chunkStartMillisAtFrame)

    // Keep the per-packet wall anchor primitive. Only a new chunk needs a nullable timestamp.
    @Synchronized
    fun appendCapturedAt(
        array: ByteArray, offset: Int, count: Int, timed: Boolean, startedAtMillis: Long,
        chunkStartMillisAtFrame: ((Int) -> Long)?,
    ): Int {
        require(startedAtMillis >= 0)
        require(offset >= 0 && count >= 0 && offset <= array.size - count) {
            "Invalid PCM range offset=$offset count=$count size=${array.size}"
        }
        if (count == 0) return 0
        ensureLoadedLocked()

        activeAppendBoundaryFailure?.let { failure ->
            throw IOException("Active chunk append boundary is uncertain", failure)
        }

        val frameBytes = configuredFrameBytesLocked()
        if (frameBytes <= 0 || retentionValue <= 0L) return 0
        require(count % frameBytes == 0) {
            "PCM append must be frame aligned: count=$count frameBytes=$frameBytes"
        }

        var sourceOffset = offset
        var remaining = count
        try {
            while (remaining > 0) {
                var record = activeRecord
                if (record == null) {
                    if (writableBytesLocked(frameBytes) <= 0L) break
                    val firstFrame = (sourceOffset - offset) / frameBytes
                    val chunkStartMillis = chunkStartMillisAtFrame?.invoke(firstFrame)?.also {
                        require(it >= 0L) { "Recording timestamp must be non-negative" }
                    } ?: if (timed) {
                        recordingTimestampWithOffset(startedAtMillis, firstFrame * 1000L / configuredSampleRate)
                    } else null
                    record = createActiveChunkLocked(chunkStartMillis)
                    if (record == null) break
                }

                // Only frame-aligned inner writes use the grant. Every edge, including
                // an already-full chunk after a resize, goes through Rust settlement.
                val cap = if (writerGrant >= 0L) writerGrant else if (oneShotInterior > 0L &&
                    belowLiveBound(oneShotInterior ushr 21)) oneShotInterior and 0x1fffff else 0L
                val plan = if (record.payloadBytes in 0L until (cap - remaining)) remaining
                    else CaptureWriter.plan(remaining, writerMode, retentionValue, retainedPayloadBytes,
                        retainedDurationSeconds, configuredSampleRate, frameBytes, record.payloadBytes)
                if (plan == 0) break
                val alignedWriteCount = if (plan < 0) plan.inv() else plan
                if (alignedWriteCount > 0) {
                    writeActivePayloadLocked(record, array, sourceOffset, alignedWriteCount, frameBytes)
                }
                sourceOffset += alignedWriteCount
                remaining -= alignedWriteCount

                // Finalize a full replacement before evicting anything it displaced. For a
                // partial active chunk, force its payload durable before retiring an older
                // chunk so sudden power loss cannot lose both the old and replacement audio.
                if (plan < 0) finalizeActiveLocked(continuingCapture = true)
                if (overwriteOldest || alignedWriteCount == 0) {
                    cleanupRetentionAfterCaptureLocked()
                }
            }
        } catch (error: Exception) {
            pendingCaptureContinuationId = null
            throw error
        }
        return count - remaining
    }

    /** Apply the native decision to the existing descriptor. Never reopen a path or pin PCM over I/O. */
    private fun writeActivePayloadLocked(
        record: ChunkRecord, array: ByteArray, offset: Int, count: Int, frameBytes: Int,
    ) {
        val access = requireNotNull(activeAccess)
        val start = record.payloadOffsetBytes + record.payloadBytes
        val length = access.length()
        if (length != start) {
            throw markActiveAppendBoundaryFailureLocked(IOException(
                "Active chunk length no longer matches tracked payload: expected=$start actual=$length",
            ))
        }
        access.seek(start)
        try {
            access.write(array, offset, count)
        } catch (error: IOException) {
            recoverPartialAppendAfterFailureLocked(record, access, array, offset, count, frameBytes)
                ?.let { if (it !== error) error.addSuppressed(it) }
            throw error
        }
        commitAppendedFramesLocked(record, array, offset, count, frameBytes)
    }

    private fun commitAppendedFramesLocked(
        record: ChunkRecord,
        array: ByteArray,
        sourceOffset: Int,
        count: Int,
        frameBytes: Int,
    ) {
        if (count <= 0) return
        require(count % frameBytes == 0) { "Committed append must be frame aligned" }
        activePayloadCrc.update(array, sourceOffset, count)
        record.payloadBytes += count.toLong()
        val writtenFrames = count.toLong() / frameBytes.toLong()
        record.sampleFrames += writtenFrames
        record.payloadChecksum = activePayloadCrc.value.toInt()
        retainedPayloadBytes = safeAdd(retainedPayloadBytes, count.toLong())
        addRetainedDurationLocked(writtenFrames.toDouble() / record.sampleRate.toDouble())
        lastWriteAtMillis = System.currentTimeMillis()
    }

    private fun recoverPartialAppendAfterFailureLocked(
        record: ChunkRecord,
        access: RandomAccessFile,
        array: ByteArray,
        sourceOffset: Int,
        requestedBytes: Int,
        frameBytes: Int,
    ): IOException? {
        val writeStart = record.payloadOffsetBytes + record.payloadBytes
        var phase = Partial.OBSERVE
        var observed = 0L
        var length = 0L
        var position = 0L
        var expected = 0L
        val result = try {
            CaptureWriter.partial(writeStart, requestedBytes, frameBytes) { step, value ->
                phase = Partial.entries[step.toInt()]
                when (phase) {
                    Partial.OBSERVE -> access.filePointer.also { observed = it }
                    Partial.COMMIT -> {
                        commitAppendedFramesLocked(record, array, sourceOffset, value.toInt(), frameBytes)
                        0L
                    }
                    Partial.PRESERVE -> {
                        preserveTornFrameLocked(record.file, access, value, observed, frameBytes, "partial-append")
                        0L
                    }
                    Partial.RESTORE -> {
                        expected = value
                        requireUnpinnedMutationLocked(record.file)
                        access.setLength(value)
                        access.seek(value)
                        0L
                    }
                    Partial.LENGTH -> access.length().also { length = it }
                    Partial.POSITION -> access.filePointer.also { position = it }
                }
            }
        } catch (error: Exception) {
            val message = when (phase) {
                Partial.OBSERVE -> "Unable to inspect active chunk after failed append"
                Partial.COMMIT -> throw error
                Partial.PRESERVE -> "Unable to preserve torn partial append"
                else -> "Unable to restore active chunk after failed append"
            }
            return markActiveAppendBoundaryFailureLocked(IOException(message, error))
        }
        if (result == 1) return null
        val error = if (result == 0) IOException("Active chunk position is outside failed append bounds: " +
            "start=$writeStart end=$observed requested=$requestedBytes")
        else IOException("Unable to restore active chunk after failed append",
            IOException("Unable to restore active chunk append boundary: " +
                "expected=$expected length=$length position=$position"))
        return markActiveAppendBoundaryFailureLocked(error)
    }

    private fun markActiveAppendBoundaryFailureLocked(error: IOException): IOException {
        val previous = activeAppendBoundaryFailure
        if (previous == null) {
            activeAppendBoundaryFailure = error
            return error
        }
        if (error !== previous) previous.addSuppressed(error)
        return previous
    }

    @Synchronized
    fun peekSnapshot(): Snapshot? {
        ensureLoadedLocked()
        if (chunks.isEmpty()) return null
        return Snapshot(
            filledBytes = totalPayloadBytesLocked(),
            durationSeconds = totalDurationSecondsLocked(),
            chunkCount = chunks.size,
            currentSampleRate = configuredSampleRate,
            currentChannelCount = configuredChannelCount,
            currentSampleFormat = configuredSampleFormat,
            lastWriteAtMillis = lastWriteAtMillis,
        )
    }

    @Synchronized
    fun isFull(): Boolean {
        ensureLoadedLocked()
        if (overwriteOldest) return retentionValue <= 0L
        val frameBytes = configuredFrameBytesLocked()
        if (frameBytes <= 0 || retentionValue <= 0L) return true
        if (writerGrant < 0L && belowLiveBound(writerGrant.inv())) return false
        return writableBytesLocked(frameBytes) < frameBytes.toLong()
    }

    // Never cache live totals. Resize replaces both native bounds under this monitor.
    private fun belowLiveBound(bound: Long) = when (retentionMode) {
        RetentionMode.SIZE -> retainedPayloadBytes in 0L until bound
        RetentionMode.TIME -> retainedDurationSeconds >= 0.0 && retainedDurationSeconds < bound.toDouble()
    }

    @Synchronized
    internal fun retentionConfigurationMatches(mode: RetentionMode, value: Long): Boolean =
        retentionMode == mode && retentionValue == normalizeRetentionValue(mode, value, configuredFrameBytesLocked())

    @Synchronized
    fun hasData(): Boolean {
        ensureLoadedLocked()
        return retainedPayloadBytes > 0L
    }

    @Synchronized
    fun countFilledBytes(): Long {
        ensureLoadedLocked()
        return totalPayloadBytesLocked()
    }

    @Synchronized
    fun durationSeconds(): Double {
        ensureLoadedLocked()
        return totalDurationSecondsLocked()
    }

    /** The callback only selects and acquires a range; preparation and export stay outside. */
    @Synchronized
    fun acquireRangeFromCurrentDuration(acquire: (Double) -> RangeLease?): RangeLease? =
        acquire(durationSeconds())

    /**
     * Acquires a chronological range where offsets are measured from the oldest retained sample.
     * Referenced chunks cannot be physically deleted until the lease closes.
     */
    @Synchronized
    fun acquireRange(
        startOffsetSeconds: Double,
        endOffsetSeconds: Double,
    ): RangeLease? {
        ensureLoadedLocked()
        if (!startOffsetSeconds.isFinite() || !endOffsetSeconds.isFinite()) return null
        // Quantize a single-rate timeline before subtracting chunk prefixes, just as
        // for one contiguous chunk. Mixed-rate timelines retain their local clocks.
        // Fall back above Double's exact integer range; never overflow a frame prefix.
        var frameRate = 0
        var timelineFrames = 0L
        for (record in chunks) {
            if (record.sampleFrames <= 0L || record.sampleRate <= 0) continue
            if ((frameRate != 0 && frameRate != record.sampleRate) ||
                record.sampleFrames > 9_007_199_254_740_992L - timelineFrames) {
                frameRate = 0
                break
            }
            frameRate = record.sampleRate
            timelineFrames += record.sampleFrames
        }
        val totalDuration = if (frameRate > 0) timelineFrames.toDouble() / frameRate else totalDurationSecondsLocked()
        if (totalDuration <= 0.0) return null
        val start = startOffsetSeconds.coerceIn(0.0, totalDuration)
        val end = endOffsetSeconds.coerceIn(start, totalDuration)
        if (end <= start) return null
        if (frameRate > 0 && start == 0.0 && end == totalDuration) {
            return snapshotTimelineLocked(frameRate, totalDuration)
        }
        return selectWindowLocked(start, end, frameRate, if (end == totalDuration) timelineFrames else -1L)
    }

    // One bounded scalar scratch for windows and retention under the store
    // monitor. Callers consume all outputs before invoking any callbacks.
    private var catalogTile: LongArray? = null

    private fun beginCatalogTile(): LongArray {
        val tile = catalogTile ?: LongArray(CATALOG_STATE + WINDOW_ROWS * WINDOW_STRIDE).also { catalogTile = it }
        tile.fill(0L, 0, CATALOG_STATE)
        return tile
    }

    // Whole, single-rate catalogs require only (frames, timestamp) per input
    // row. This packs three times the rows without increasing the scratch.
    private fun snapshotTimelineLocked(rate: Int, duration: Double): RangeLease? {
        val tile = beginCatalogTile()
        val segments = ArrayList<Segment>(chunks.size)
        val input = chunks.iterator()
        val output = chunks.iterator()
        var left = 0.0
        var remaining = chunks.size
        while (remaining > 0) {
            val rows = minOf(remaining, (tile.size - CATALOG_STATE) / 2)
            for (i in 0 until rows) {
                val record = input.next()
                val p = CATALOG_STATE + 2 * i
                tile[p] = if (record.sampleRate > 0) record.sampleFrames else 0L
                tile[p + 1] = record.createdAtMillis
            }
            if (!CaptureWriter.window(tile, rows, WINDOW_FULL, rate, 0.0, duration, -1L)) {
                throw IOException("Unable to snapshot retained audio")
            }
            for (i in 0 until rows) {
                val record = output.next()
                val p = CATALOG_STATE + 2 * i
                if (tile[p] < 0L) continue
                val right = Double.fromBits(tile[p + 1])
                segments += Segment(
                    record, 0L, record.sampleFrames, record.payloadOffsetBytes, record.payloadBytes,
                    record.payloadChecksum, left, right, timelineStartFrame = tile[p],
                )
                left = right
            }
            remaining -= rows
        }
        if (segments.isEmpty()) return null
        val none = emptyList<Segment>().iterator()
        return acquireRangeLeaseLocked(segments, tile[4], tile[5], left, none, none)
    }

    private fun selectWindowLocked(
        start: Double, end: Double, rate: Int, endCap: Long,
        parent: List<Segment>? = null, from: Int = 0,
        leading: List<Segment> = emptyList(), trailing: List<Segment> = emptyList(),
    ): RangeLease? {
        val tile = beginCatalogTile()
        val mode = if (parent == null) WINDOW_LIVE else WINDOW_NESTED
        val size = parent?.size ?: chunks.size
        val segments = ArrayList<Segment>()
        val preceding = if (parent == null) ArrayDeque<ChunkRecord>() else null
        val following = if (parent == null) ArrayList<ChunkRecord>() else null
        var precedingFrames = 0L
        var followingFrames = 0L
        var firstIndex = -1
        var lastIndex = -1

        // Parallel cursors over the same locked deque keep references out of
        // JNI. Frozen leases instead start at their binary-searched row.
        val input = if (parent == null) chunks.iterator() else null
        val output = if (parent == null) chunks.iterator() else null
        var base = from
        batches@ while (base < size) {
            val rows = minOf(WINDOW_ROWS, size - base)
            for (i in 0 until rows) {
                val source = parent?.get(base + i)
                val record = source?.record ?: input!!.next()
                val p = CATALOG_STATE + i * WINDOW_STRIDE
                tile[p] = source?.frameCount ?: record.sampleFrames
                tile[p + 1] = record.sampleRate.toLong()
                tile[p + 2] = source?.startFrame ?: 0L
                tile[p + 3] = record.createdAtMillis
                if (source != null) {
                    tile[p + 4] = if (rate > 0) source.timelineStartFrame else source.timelineStartSeconds.toRawBits()
                    tile[p + 5] = source.timelineEndSeconds.toRawBits()
                }
            }
            if (!CaptureWriter.window(tile, rows, mode, rate, start, end, endCap)) {
                throw IOException("Unable to select retained audio window")
            }
            for (i in 0 until rows) {
                val source = parent?.get(base + i)
                val record = source?.record ?: output!!.next()
                val p = CATALOG_STATE + i * WINDOW_STRIDE
                val frames = tile[p + 1]
                when (frames) {
                    0L -> continue
                    WINDOW_AFTER -> {
                        if (following == null) break@batches
                        following += record
                        followingFrames += record.sampleFrames
                        if (followingFrames >= PCM_MAX_FILTER_RADIUS) break@batches
                        continue
                    }
                    WINDOW_BEFORE -> {
                        if (preceding == null) continue
                        preceding.addLast(record)
                        precedingFrames += record.sampleFrames
                        while (precedingFrames - preceding.first.sampleFrames >= PCM_MAX_FILTER_RADIUS) {
                            precedingFrames -= preceding.removeFirst().sampleFrames
                        }
                        continue
                    }
                }
                if (segments.isEmpty()) firstIndex = base + i
                lastIndex = base + i
                segments += Segment(
                    record, tile[p], frames,
                    source?.payloadOffsetBytes ?: record.payloadOffsetBytes,
                    source?.payloadBytesAtAcquire ?: record.payloadBytes,
                    source?.payloadChecksumAtAcquire ?: record.payloadChecksum,
                    Double.fromBits(tile[p + 2]), Double.fromBits(tile[p + 3]),
                    timelineStartFrame = tile[p + 4],
                    continuesPreviousChunkAtAcquire = source?.continuesPreviousChunkAtAcquire ?: record.continuesPreviousChunk,
                )
            }
            base += rows
        }
        if (segments.isEmpty()) return null
        val before = if (parent == null) {
            preceding!!.descendingIterator().asSequence().map(::snapshotFullSegment).iterator()
        } else sequence {
            for (i in firstIndex - 1 downTo 0) yield(parent[i])
            for (i in leading.lastIndex downTo 0) yield(leading[i])
        }.iterator()
        val after = if (parent == null) {
            following!!.asSequence().map(::snapshotFullSegment).iterator()
        } else sequence {
            for (i in lastIndex + 1..parent.lastIndex) yield(parent[i])
            yieldAll(trailing)
        }.iterator()
        return acquireRangeLeaseLocked(segments, tile[4], tile[5], segments.last().timelineEndSeconds, before, after)
    }

    private fun snapshotFullSegment(record: ChunkRecord) = Segment(
        record, 0L, record.sampleFrames, record.payloadOffsetBytes, record.payloadBytes,
        record.payloadChecksum, 0.0, 0.0,
    )

    private fun acquireRangeLeaseLocked(
        segments: List<Segment>, startedAtMillis: Long, endedAtMillis: Long, durationSeconds: Double,
        leadingCandidates: Iterator<Segment>, trailingCandidates: Iterator<Segment>,
    ): RangeLease {
        var leading: List<Segment> = emptyList()
        var trailing: List<Segment> = emptyList()
        // Selection and context construction share the same monitor. Publish
        // no refcounts until every native tile and Segment allocation succeeded.
        var acquired = 0
        try {
            for (segment in segments) {
                acquireRecordLocked(segment.record)
                acquired++
            }
            leading = acquireOuterContextLocked(segments.first(), true, leadingCandidates)
            trailing = acquireOuterContextLocked(segments.last(), false, trailingCandidates)
            return RangeLease(this, segments, startedAtMillis, endedAtMillis, durationSeconds, leading, trailing)
        } catch (failure: Throwable) {
            releaseFailedAcquisitionLocked(segments, failure, acquired)
            releaseFailedAcquisitionLocked(leading, failure)
            releaseFailedAcquisitionLocked(trailing, failure)
            throw failure
        }
    }

    private fun releaseFailedAcquisitionLocked(segments: List<Segment>, failure: Throwable, count: Int = segments.size) {
        for (i in 0 until count) {
            try { releaseRecordLocked(segments[i].record) }
            catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
        }
    }

    /** Context owns only bounded frozen neighbors; it never adds selected timeline frames. */
    private fun acquireOuterContextLocked(endpoint: Segment, before: Boolean, candidates: Iterator<Segment>): List<Segment> {
        val ownContext = if (before) endpoint.startFrame else
            endpoint.payloadBytesAtAcquire / endpoint.record.frameBytes - endpoint.startFrame - endpoint.frameCount
        var remaining = (PCM_MAX_FILTER_RADIUS.toLong() - ownContext).coerceAtLeast(0L)
        if (remaining == 0L) return emptyList()
        val result = ArrayList<Segment>()
        var adjacent = endpoint
        try {
            while (remaining > 0L && candidates.hasNext()) {
                if ((result.size and 255) == 0) checkPcmConversionNotInterrupted()
                val candidate = candidates.next()
                val previous = if (before) candidate else adjacent
                val next = if (before) adjacent else candidate
                if (!recordsAreContinuous(previous, next)) break
                val available = candidate.payloadBytesAtAcquire / candidate.record.frameBytes
                if (available <= 0L) break
                val count = minOf(remaining, available)
                val context = candidate.copy(startFrame = if (before) available - count else 0L,
                    frameCount = count, timelineStartSeconds = 0.0, timelineEndSeconds = 0.0,
                    timelineStartFrame = -1L)
                acquireRecordLocked(candidate.record)
                try { result += context } catch (failure: Throwable) {
                    try { releaseRecordLocked(candidate.record) }
                    catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                    throw failure
                }
                remaining -= count
                adjacent = candidate
            }
            if (before) result.reverse()
            return result
        } catch (failure: Throwable) {
            releaseFailedAcquisitionLocked(result, failure)
            throw failure
        }
    }

    private fun recordsAreContinuous(previous: Segment, next: Segment): Boolean =
        next.continuesPreviousChunkAtAcquire && next.record.id == previous.record.id + 1u &&
            previous.record.sampleRate == next.record.sampleRate &&
            previous.record.channelCount == next.record.channelCount &&
            previous.record.sampleFormat == next.record.sampleFormat

    fun syncActivePayloadToDisk(): Long {
        // Each active lifetime installs a fresh record. Keep its exact owner and
        // capture the watermark once; appends can continue during the force.
        val owner: ChunkRecord
        val watermark: Long
        synchronized(this) {
            if (closed) return 0L
            ensureLoadedLocked()
            activeAppendBoundaryFailure?.let { failure ->
                throw IOException("Cannot sync active chunk with an uncertain append boundary", failure)
            }
            // Gap chunks already have forced FINALIZED headers. The index orders
            // chunk files on restart, and does not certify any active payload bytes.
            if (captureGapIndexPending) writeIndexLocked()
            owner = activeRecord ?: return 0L
            watermark = owner.payloadBytes
            if (watermark <= activeDurablePayloadBytes) return 0L
        }

        try {
            // WRITE without CREATE cannot resurrect a chunk that was finalized and
            // retired after the snapshot, while force(true) flushes its file data/metadata.
            FileChannel.open(owner.file.toPath(), SYNC_EXISTING).use { channel ->
                channel.force(true)
            }
        } catch (error: NoSuchFileException) {
            synchronized(this) {
                // Only a superseded snapshot can disappear through retirement. A missing
                // still-current active chunk is storage loss, not a completed sync.
                if (activeRecord === owner) throw error
            }
            return 0L
        }

        synchronized(this) {
            if (activeRecord === owner) {
                activeDurablePayloadBytes = maxOf(activeDurablePayloadBytes, minOf(watermark, owner.payloadBytes))
            }
        }
        return watermark
    }

    @Synchronized
    fun checkpoint() {
        ensureLoadedLocked()
        boundary(Boundary.CHECKPOINT)
    }

    /**
     * Ends the current capture span without discarding history. The next append creates
     * a fresh chunk with a fresh wall-clock timestamp even when the PCM format is unchanged.
     */
    @Synchronized
    fun sealActiveChunk() = sealActiveChunkLocked(deferGapIndex = false)

    /** Keep a durable discontinuity at each omitted span and publish the index on the capture sync cadence. */
    @Synchronized
    internal fun sealCaptureGap() = sealActiveChunkLocked(deferGapIndex = true)

    private fun sealActiveChunkLocked(deferGapIndex: Boolean) {
        pendingCaptureContinuationId = null
        ensureLoadedLocked()
        if (activeRecord == null) {
            retryRetirementTombstoneRemovalDurabilityLocked()
            if (!deferGapIndex && captureGapIndexPending) writeIndexLocked()
            return
        }
        finalizeActiveLocked()
        if (deferGapIndex) captureGapIndexPending = true
        val retentionChanged = cleanupRetentionAfterCaptureLocked()
        retryRetiredDeletesLocked()
        retryRetirementTombstoneRemovalDurabilityLocked()
        if (!deferGapIndex || retentionChanged) writeIndexLocked()
    }

    /** Advisory only. Never load or reopen a store on the payload sync worker. */
    @Synchronized
    fun hasLoadedRetentionBacklog(): Boolean = loaded && !closed && retentionMaintenanceNeededLocked()

    @Synchronized
    fun retentionMaintenanceNeeded(): Boolean {
        ensureLoadedLocked()
        return retentionMaintenanceNeededLocked()
    }

    /** Marker release never mutates through a closed store's retired directory ownership. */
    internal fun onDurableSavePinsReleased() {
        val wake = synchronized(this) {
            if (closed || !loaded) return@synchronized false
            for (id in durablePinBlockedRetiredIds) {
                retiredById[id]?.takeIf { it.refCount == 0 }?.let { eligibleRetiredById[id] = it }
            }
            durablePinBlockedRetiredIds.clear()
            true
        }
        if (wake) {
            try { onMaintenanceNeeded() }
            catch (_: java.util.concurrent.RejectedExecutionException) {
                // A retired Service scheduler is not failure of the already-released references.
            }
        }
    }

    private fun durableSaveProtectsLocked(file: File): Boolean =
        DurablePcmPins.isProtected(file, recoveredTornBatches = recoveredTornBatches)

    private fun rangeProtectedLocked(record: ChunkRecord): Boolean =
        record.refCount > 0 || durableSaveProtectsLocked(record.file)

    private fun requireUnpinnedMutationLocked(file: File) {
        if (durableSaveProtectsLocked(file)) throw IOException("Audio is retained by a durable save: ${file.name}")
    }

    private fun deferDurablyPinnedRetirementLocked(record: ChunkRecord) {
        retiredById[record.id] = record
        eligibleRetiredById.remove(record.id)
        durablePinBlockedRetiredIds += record.id
    }

    @Synchronized
    fun performRetentionMaintenanceStep(): RetentionMaintenanceStep {
        ensureLoadedLocked()
        val flags = boundary(Boundary.MAINTAIN)
        return RetentionMaintenanceStep(flags and 1 != 0, flags and 2 != 0, flags and 4 != 0, flags and 8 != 0)
    }

    // Keep eligibility iteration under the store monitor. Pinned items are
    // parked without starving unrelated cleanup or visible retention.
    private fun cleanupEligible(): Long {
        val iterator = eligibleRetiredById.values.iterator()
        while (iterator.hasNext()) {
            val record = iterator.next()
            if (!durableSaveProtectsLocked(record.file)) {
                return if (tryDeleteRetiredRecordLocked(record, failOnCleanupError = true)) 1 else 0
            }
            iterator.remove()
            durablePinBlockedRetiredIds += record.id
        }
        return -1
    }

    @Synchronized
    fun clear() {
        pendingCaptureContinuationId = null
        ensureLoadedLocked()
        boundary(Boundary.CLEAR)
    }

    @Synchronized
    fun clearOneChunk(): ClearStep {
        pendingCaptureContinuationId = null
        ensureLoadedLocked()
        val before = retainedPayloadBytes
        val step = boundary(Boundary.CLEAR_ONE)
        return if (step == 2) ClearStep(0, 0, 0, complete = true)
        else ClearStep((before - retainedPayloadBytes).coerceAtLeast(0), retainedPayloadBytes, chunks.size, step == 1)
    }

    @Synchronized
    override fun close() {
        pendingCaptureContinuationId = null
        if (closed) return
        try {
            boundary(Boundary.CLOSE)
        } finally {
            releaseDirectoryAfterTerminalLocked()
        }
    }

    /** Only store transitions enter this adapter, not packet admission or payload writes.
     * Ordinary operations stop at the first thrown effect. Close must try all remaining
     * barriers and keep the first failure as primary, including a pre-existing poison. */
    private fun boundary(
        kind: Boundary, mode: RetentionMode = retentionMode, requested: Long = retentionValue,
        rate: Int = configuredSampleRate, channels: Int = configuredChannelCount,
        format: PcmSampleFormat = configuredSampleFormat, defer: Boolean = deferredRetentionCleanup,
    ): Int {
        val closing = kind == Boundary.CLOSE
        var geometry = 0L
        var failure: Exception? = if (closing) terminalStorageFailure else null
        val flags = mode.storageCode.toInt() or (if (overwriteOldest) CaptureWriter.LOOPING else 0) or
            (if (failure != null) CaptureWriter.TERMINAL else 0)
        fun Boolean.bit() = if (this) 1L else 0L
        val result = CaptureWriter.boundary(kind.ordinal, flags, requested, rate, channels,
            format.bytesPerSample, defer) effect@{ step, value ->
            try {
                when (Effect.entries[step.toInt()]) {
                    Effect.CHANGED -> {
                        geometry = value
                        return@effect (configuredSampleRate != (value ushr 32).toInt() ||
                            configuredChannelCount != value.toInt() || configuredSampleFormat != format).bit()
                    }
                    Effect.ACTIVE -> return@effect (activeRecord != null).bit()
                    Effect.FINALIZE -> finalizeActiveLocked()
                    Effect.APPLY -> {
                        writerGrant = 0L
                        oneShotInterior = 0L
                        retentionMode = mode
                        retentionValue = value
                        deferredRetentionCleanup = defer
                        configuredSampleRate = (geometry ushr 32).toInt()
                        configuredChannelCount = geometry.toInt()
                        configuredSampleFormat = format
                    }
                    Effect.GRANT -> writerGrant = value
                    Effect.INTERIOR -> oneShotInterior = value
                    Effect.EXCEEDED -> return@effect retentionExceededLocked().bit()
                    Effect.CLEAR_PENDING -> {
                        pendingOneShotRetentionTruncation = false
                        pendingLoopingRetentionTruncation = false
                    }
                    Effect.MARK_PENDING -> markRetentionMaintenancePendingLocked()
                    Effect.TRIM_LOOP -> return@effect cleanupRetentionLocked(exactBoundary = true).bit()
                    Effect.TRIM_SINGLE -> return@effect truncateOneShotRetentionLocked().bit()
                    Effect.ACTIVE_HEADER -> writeActiveHeaderLocked()
                    Effect.RETRY_RECORDS -> retryRetiredDeletesLocked(force = closing)
                    Effect.RETRY_MARKERS -> retryRetirementTombstoneRemovalDurabilityLocked(force = closing)
                    Effect.INDEX -> writeIndexLocked()
                    Effect.PRESERVATION -> retryRecoveryPreservationCommitLocked()
                    Effect.LOADED -> return@effect loaded.bit()
                    Effect.CLOSE_ACCESS -> closeActiveAccessLocked()?.let { throw it }
                    Effect.CLOSED -> closed = true
                    Effect.ELIGIBLE -> return@effect cleanupEligible()
                    Effect.NEEDS_MORE -> return@effect retentionMaintenanceNeededLocked().bit()
                    Effect.LOOP_STEP -> return@effect applyLoopingRetentionLocked(exact = true, deferred = true).ordinal.toLong()
                    Effect.SINGLE_STEP -> return@effect applyOneShotRetentionLocked(deferred = true).ordinal.toLong()
                    Effect.EMPTY -> return@effect chunks.isEmpty().bit()
                    Effect.REMOVE_FIRST -> removeFirstChunkAndRetireLocked()
                    Effect.FINISH_CLEAR -> lastWriteAtMillis = 0L
                }
            } catch (error: Exception) {
                if (!closing) throw error
                val primary = failure
                if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
            }
            0L
        }
        failure?.let { throw it }
        if (result < 0) throw IOException("Unable to settle audio store transition")
        return result
    }

    internal inner class RangeLease internal constructor(
        private val store: PersistentAudioChunkStore,
        private val segments: List<Segment>,
        val startedAtMillis: Long,
        val endedAtMillis: Long,
        val durationSeconds: Double,
        private val leadingContext: List<Segment> = emptyList(),
        private val trailingContext: List<Segment> = emptyList(),
    ) : Closeable {
        private var closedLease = false
        private var cachedChannelCount = 0

        init { store.activeRangeLeases++ }

        /** One stable output layout for this frozen range, including historical mono/stereo spans. */
        @Synchronized
        fun maximumChannelCount(): Int {
            check(!closedLease) { "RangeLease is closed" }
            if (cachedChannelCount != 0) return cachedChannelCount
            for ((index, segment) in segments.withIndex()) {
                if ((index and 255) == 0) checkPcmConversionNotInterrupted()
                if (segment.record.channelCount == 2) {
                    cachedChannelCount = 2
                    return 2
                }
            }
            cachedChannelCount = 1
            return 1
        }

        @Synchronized
        fun hasExactPcm16Format(sampleRate: Int, channelCount: Int): Boolean {
            check(!closedLease) { "RangeLease is closed" }
            return segments.all { segment ->
                segment.record.sampleRate == sampleRate && segment.record.channelCount == channelCount &&
                    segment.record.sampleFormat == PcmSampleFormat.PCM_16
            }
        }

        @Synchronized
        fun acquireSubRange(
            startOffsetSeconds: Double,
            endOffsetSeconds: Double,
        ): RangeLease? {
            check(!closedLease) { "RangeLease is closed" }
            if (!startOffsetSeconds.isFinite() || !endOffsetSeconds.isFinite()) return null
            val start = startOffsetSeconds.coerceIn(0.0, durationSeconds)
            val end = endOffsetSeconds.coerceIn(start, durationSeconds)
            if (end <= start || segments.isEmpty()) return null

            synchronized(store) {
                val first = segments.first()
                val rate = if (first.timelineStartFrame >= 0L) first.record.sampleRate else 0
                // Identity on a canonical frame clock needs no new selection.
                // Only the immutable snapshots are shared, never the pins or close state.
                if (rate > 0 && start == 0.0 && end == durationSeconds) {
                    return acquireRangeLeaseLocked(
                        segments, startedAtMillis, endedAtMillis, durationSeconds,
                        leadingContext.asReversed().iterator(), trailingContext.iterator(),
                    )
                }
                val endCap = if (end == durationSeconds && rate > 0) {
                    segments.last().timelineStartFrame + segments.last().frameCount
                } else -1L
                val from = segmentIndexAt(start, if (rate > 0) (start * rate).toLong() else null)
                return selectWindowLocked(start, end, rate, endCap, segments, from, leadingContext, trailingContext)
            }
        }

        fun readNormalized(
            targetSampleRate: Int,
            targetChannelCount: Int,
            targetSampleFormat: PcmSampleFormat,
            consumer: Consumer,
        ): ReadResult = readNormalized(targetSampleRate, targetChannelCount, targetSampleFormat,
            Long.MAX_VALUE, consumer = consumer)

        /**
         * Caps after source-frame rounding and rate conversion, preserving the newest output frames.
         * Smaller output batches feed real-time consumers without resetting the conversion phase.
         */
        @Synchronized
        fun readNormalized(
            targetSampleRate: Int,
            targetChannelCount: Int,
            targetSampleFormat: PcmSampleFormat,
            maximumOutputFrames: Long,
            maximumOutputBatchBytes: Int = PcmNormalizer.DEFAULT_OUTPUT_BATCH_BYTES,
            allowOutsideRangeContext: Boolean = true,
            consumer: Consumer,
        ): ReadResult {
            check(!closedLease) { "RangeLease is closed" }
            return frozenRange().readNormalized(targetSampleRate, targetChannelCount, targetSampleFormat,
                maximumOutputFrames, maximumOutputBatchBytes, allowOutsideRangeContext, consumer)
        }

        private fun frozenRange() = FrozenPcmRange(segments, leadingContext, trailingContext,
            startedAtMillis, endedAtMillis, durationSeconds)

        /** Caller retains this lease until the durable manifest is published. */
        @Synchronized
        internal fun <T> withSealedRange(action: (FrozenPcmRange) -> T): T {
            check(!closedLease) { "RangeLease is closed" }
            val frozen = synchronized(store) {
                val closeFailure = try {
                    store.terminalStorageFailure?.let { throw it }
                    if (store.activeRecord != null) store.finalizeActiveWithCloseResultLocked(true) else null
                } catch (error: Exception) {
                    val poison = store.terminalStorageFailure ?: IOException(
                        "Persistent audio seal state is uncertain", error,
                    ).also { store.terminalStorageFailure = it }
                    throw SaveSealFailure(store, persistenceUncertain = true, cause = poison)
                }
                closeFailure?.let { throw SaveSealFailure(store, persistenceUncertain = false, cause = it) }
                val records = java.util.IdentityHashMap<ChunkRecord, ChunkRecord>()
                fun freeze(source: List<Segment>): List<Segment> = source.map { segment ->
                    segment.copy(record = records.getOrPut(segment.record) {
                        segment.record.copy(refCount = 0, pendingDelete = false)
                    })
                }
                FrozenPcmRange(freeze(segments), freeze(leadingContext), freeze(trailingContext),
                    startedAtMillis, endedAtMillis, durationSeconds)
            }
            // The lease monitor keeps every original object pinned while durable reference
            // metadata is written; capture only waits for sealing and the immutable snapshot.
            return action(frozen)
        }

        /**
         * Samples a fixed PCM budget across the leased timeline, left to right. The amount
         * of audio read depends only on the bucket/probe configuration, not retained duration.
         * Returning false from [onBucket] cancels the remaining construction.
         */
        @Synchronized
        fun sampleWaveformEnvelopeProgressive(
            bucketCount: Int,
            probesPerBucket: Int = 2,
            framesPerProbe: Int = 24,
            accessFactory: (File) -> RandomAccessFile = { file -> RandomAccessFile(file, "r") },
            accessCloser: (RandomAccessFile) -> Unit = RandomAccessFile::close,
            shaped: Boolean = false,
            onBucket: WaveformBucketSink,
        ): FloatArray {
            check(!closedLease) { "RangeLease is closed" }
            val buckets = bucketCount.coerceIn(16, 512)
            val probes = probesPerBucket.coerceIn(1, 16)
            val frames = framesPerProbe.coerceIn(1, 64)
            val envelope = FloatArray(buckets)
            if (durationSeconds <= 0.0 || segments.isEmpty()) return envelope

            // Bound the borrowed JNI slice to 512 bytes. Concatenate adjacent
            // probes of one width, never readings from separate buckets.
            val scratch = ByteArray(minOf(512, probes * frames * MAX_CHANNEL_COUNT * PcmSampleFormat.PCM_FLOAT.bytesPerSample))
            var currentFile: File? = null
            var currentAccess: RandomAccessFile? = null
            fun closeCurrentAccess(primaryFailure: Throwable? = null): Throwable? {
                val access = currentAccess ?: return primaryFailure
                // Transfer ownership out before close. A failed close is terminal for this handle
                // and must never be retried from finally against uncertain ownership.
                currentAccess = null
                currentFile = null
                return closePreservingPrimaryFailure(primaryFailure) { accessCloser(access) }
            }
            var primaryFailure: Throwable? = null
            try {
                for (bucket in 0 until buckets) {
                    val bucketStart = durationSeconds * bucket.toDouble() / buckets.toDouble()
                    val bucketEnd = durationSeconds * (bucket + 1).toDouble() / buckets.toDouble()
                    var peak = 0f
                    var buffered = 0
                    var format = PcmSampleFormat.PCM_16
                    repeat(probes) { probe ->
                        val timelineSeconds = bucketStart +
                            (bucketEnd - bucketStart) * (probe.toDouble() + 0.5) / probes.toDouble()
                        val segmentIndex = segmentIndexAt(timelineSeconds)
                        val segment = segments[segmentIndex]
                        val record = segment.record
                        if (record.sampleRate <= 0 || record.frameBytes <= 0 || segment.frameCount <= 0L) {
                            return@repeat
                        }
                        val localSeconds = (timelineSeconds - segment.timelineStartSeconds).coerceAtLeast(0.0)
                        val centerFrame = (localSeconds * record.sampleRate.toDouble()).toLong()
                            .coerceIn(0L, segment.frameCount - 1L)
                        val readFrames = minOf(frames.toLong(), segment.frameCount).toInt()
                        val localStartFrame = (centerFrame - readFrames / 2L)
                            .coerceIn(0L, segment.frameCount - readFrames.toLong())
                        val absoluteStartFrame = segment.startFrame + localStartFrame
                        val byteOffset = absoluteStartFrame * record.frameBytes.toLong()
                        val readBytes = readFrames * record.frameBytes
                        if (
                            byteOffset < 0L ||
                            byteOffset + readBytes.toLong() > segment.payloadBytesAtAcquire
                        ) {
                            return@repeat
                        }

                        if (currentFile != record.file) {
                            closeCurrentAccess()?.let { throw it }
                            currentFile = record.file
                            currentAccess = accessFactory(record.file)
                        }
                        val access = currentAccess ?: return@repeat
                        access.seek(segment.payloadOffsetBytes + byteOffset)
                        if (buffered > 0 && (format != record.sampleFormat || buffered + readBytes > scratch.size)) {
                            peak = PcmTile.probePeak(scratch, buffered, format, previous = peak)
                            buffered = 0
                        }
                        format = record.sampleFormat
                        access.readFully(scratch, buffered, readBytes)
                        buffered += readBytes
                    }
                    val value = if (buffered == 0) 0f else
                        PcmTile.probePeak(scratch, buffered, format, previous = peak, shaped = shaped)
                    envelope[bucket] = value
                    if (!onBucket(bucket, value)) break
                }
            } catch (error: Throwable) {
                primaryFailure = error
                throw error
            } finally {
                val terminalFailure = closeCurrentAccess(primaryFailure)
                if (primaryFailure == null && terminalFailure != null) throw terminalFailure
            }
            return envelope
        }

        /** The parent holds the verified PCM references throughout this bounded worker read. */
        @Synchronized
        internal fun <T> readShuttleSegments(start: Double, end: Double, read: (List<Segment>) -> T): T? {
            check(!closedLease) { "RangeLease is closed" }
            if (segments.isEmpty() || end <= start) return null
            val from = (segmentIndexAt(start) - 1).coerceAtLeast(0)
            val until = (segmentIndexAt(end) + 1).coerceAtMost(segments.lastIndex) + 1
            return read(segments.subList(from, until))
        }

        private fun segmentIndexAt(seconds: Double, frame: Long? = null): Int {
            var low = 0
            var high = segments.lastIndex
            while (low < high) {
                val middle = (low + high) ushr 1
                val segment = segments[middle]
                val beforeEnd = if (frame != null && segment.timelineStartFrame >= 0L)
                    frame < segment.timelineStartFrame + segment.frameCount else seconds < segment.timelineEndSeconds
                if (beforeEnd) high = middle else low = middle + 1
            }
            return low.coerceIn(0, segments.lastIndex)
        }



        private fun releaseSegmentsLocked(owned: List<Segment>, previousFailure: Exception?): Exception? {
            var failure = previousFailure
            for (segment in owned) {
                try { store.releaseRecordLocked(segment.record) }
                catch (error: Exception) {
                    val previous = failure
                    if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
                }
            }
            return failure
        }

        @Synchronized
        override fun close() {
            try {
                closeOwnedRange()
            } catch (failure: Throwable) {
                store.rangeLeaseCloseFailed = true
                throw failure
            }
        }

        private fun closeOwnedRange() {
            var needsMaintenance = false
            synchronized(store) {
                if (closedLease) return
                closedLease = true
                try {
                    var failure = releaseSegmentsLocked(leadingContext, null)
                    failure = releaseSegmentsLocked(segments, failure)
                    failure = releaseSegmentsLocked(trailingContext, failure)
                    needsMaintenance = !store.closed && store.retentionMaintenanceNeededLocked()
                    failure?.let { throw it }
                } finally {
                    check(store.activeRangeLeases > 0) { "Range ownership underflow" }
                    store.activeRangeLeases--
                    store.releaseDirectoryAfterTerminalLocked()
                }
            }
            // Lease release must not serialize a whole history's disk work while holding
            // the capture-store lock. The existing service maintenance owner drains it.
            if (needsMaintenance) store.onMaintenanceNeeded()
        }
    }

    internal data class Segment(
        val record: ChunkRecord,
        val startFrame: Long,
        val frameCount: Long,
        val payloadOffsetBytes: Long,
        val payloadBytesAtAcquire: Long,
        val payloadChecksumAtAcquire: Int,
        val timelineStartSeconds: Double,
        val timelineEndSeconds: Double,
        val continuesPreviousChunkAtAcquire: Boolean = record.continuesPreviousChunk,
        val timelineStartFrame: Long = -1L,
    )

    internal data class ChunkRecord(
        val id: UInt,
        val file: File,
        var state: ChunkState,
        var createdAtMillis: Long,
        var payloadBytes: Long,
        var sampleFrames: Long,
        val sampleRate: Int,
        val channelCount: Int,
        val sampleFormat: PcmSampleFormat,
        var payloadChecksum: Int,
        var headerGeneration: Long,
        val payloadOffsetBytes: Long,
        var refCount: Int = 0,
        var pendingDelete: Boolean = false,
        var continuesPreviousChunk: Boolean = false,
    ) {
        // Numeric retirement authority belongs to this owner, not geometry-only copies.
        var retirementFileIdentity: String? = null

        val frameBytes: Int
            get() = channelCount * sampleFormat.bytesPerSample

        val durationSeconds: Double
            get() = if (sampleRate > 0) sampleFrames.toDouble() / sampleRate.toDouble() else 0.0
    }

    internal enum class ChunkState(val code: Byte) {
        ACTIVE(1),
        FINALIZED(2),
        ;

        companion object {
            fun fromCode(code: Int): ChunkState? = when (code) {
                ACTIVE.code.toInt() -> ACTIVE
                FINALIZED.code.toInt() -> FINALIZED
                else -> null
            }
        }
    }

    // Keep the projection returned by the v3 decoder; no boxed nullable
    // geometry or extra field copies survive a startup scan.
    private class RetiredChunkIdentity(private val fields: LongArray, val fileIdentity: String) {
        fun matches(r: ChunkRecord) = CaptureWriter.matchesRetirement(fields, r.id.toLong(), r.createdAtMillis,
            r.sampleRate, r.channelCount, r.sampleFormat.storageCode.toInt(), r.payloadBytes,
            r.sampleFrames, r.payloadChecksum, r.headerGeneration)
    }

    // Detached metadata only: neither the lane scratch nor a descriptor escapes the read.
    // The tooling fallback has no platform stamp and never enters the Android cache.
    private class ChunkHeaderSnapshot(
        val length: Long,
        val stamp: ChunkHeaderStamp?,
        val id: UInt,
        val state: ChunkState,
        val generation: Long,
        val createdAtMillis: Long,
        val payloadBytes: Long,
        val sampleFrames: Long,
        val sampleRate: Int,
        val channelCount: Int,
        val sampleFormat: PcmSampleFormat,
        val payloadChecksum: Int,
        val continuesPreviousChunk: Boolean,
    ) {
        val payloadOffsetBytes: Long get() = CHUNK_HEADER_BYTES.toLong()
    }

    private fun releaseDirectoryAfterTerminalLocked() {
        if (!closed || activeRangeLeases != 0) return
        val owner = directoryOwner ?: return
        directoryOwner = null
        owner.close()
    }

    private class DirectoryAdmission {
        @Volatile var ready = false
    }

    private fun ensureLoadedLocked() {
        check(!closed) { "PersistentAudioChunkStore is closed" }
        terminalStorageFailure?.let { failure ->
            throw IOException("Persistent audio store state is uncertain", failure)
        }
        if (loaded) {
            retryRecoveryPreservationCommitLocked()
            return
        }
        if (directoryAdmission?.ready == false || (requireDirectoryAdmission && directoryOwner == null)) {
            throw IOException("Audio buffers are waiting for storage admission")
        }
        // Nonblocking fallback for direct callers. Service initialization awaits both keys before
        // touching a store monitor, so UI commands can never wait behind another Service's leases.
        if (directoryOwnership != null && directoryOwner == null) {
            directoryOwner = directoryOwnership.tryAcquire(rootDirectory)
                ?: throw IOException("Previous audio work still owns this buffer")
        }
        DurablePcmPins.registerStore(rootDirectory, this)

        ensureDirectoryEntryNoFollow(rootDirectory)
        if (!initialDirectoryBarriersStarted) {
            // Existing entries may survive a previous owner's failed creation barrier.
            rootParentDirectoryDurabilityPending = true
            rootDirectoryDurabilityPending = true
            initialDirectoryBarriersStarted = true
        }
        if (ensureDirectoryEntryNoFollow(chunksDirectory)) rootDirectoryDurabilityPending = true
        retryRootDirectoryDurabilityLocked()
        if (!preservedDirectoryRecoveryComplete) {
            // A previous owner may have reported a failed close after a preservation rename.
            // Finish both surviving namespace barriers before recovery can retire any marker.
            when (storageDirectoryState(quarantineDirectory)) {
                StoragePathState.MISSING -> Unit
                StoragePathState.UNAVAILABLE -> throw IOException("Unable to inspect preserved audio directory")
                StoragePathState.PRESENT -> {
                    forceDirectoryDurable(quarantineDirectory)
                    forceDirectoryDurable(chunksDirectory)
                }
            }
            preservedDirectoryRecoveryComplete = true
        }
        retryRecoveryPreservationCommitLocked()

        // Never delete an older buffer format automatically. Even if this version cannot
        // decode it, those bytes may be the only surviving copy after a downgrade/upgrade.
        // A future explicit migration can consume it; user data must not be cleanup collateral.
        runCatching { File(rootDirectory, indexA.name + ".tmp").delete() }
        runCatching { File(rootDirectory, indexB.name + ".tmp").delete() }

        val firstIndex = readIndex(indexA)
        val restoredIndex = readIndex(indexB, firstIndex?.let { readLongLE(it, 0) }) ?: firstIndex
        recoveredTornBatches = DurablePcmPins.recoverTornBatches(rootDirectory)
        val retirementTombstones = readRetirementTombstonesLocked()
        // Cleanup can consume the marker before index reconciliation.
        val explainedMissingIds = retirementTombstones.keys.toMutableSet()
        val scanned = scanChunkFilesLocked(retirementTombstones, explainedMissingIds)
        cleanupAbsentRetirementTombstonesLocked(retirementTombstones)

        if (!CaptureWriter.reconcile(restoredIndex, StartupChunks(restoredIndex, scanned, explainedMissingIds))) {
            throw IOException("Unable to reconcile recovered audio chunks")
        }

        lastWriteAtMillis = chunks.peekLast()?.let { newest ->
            safeAdd(newest.createdAtMillis, (newest.durationSeconds * 1000.0).toLong())
        } ?: 0L
        // Recovery has produced a complete in-memory timeline at this point. Mark it
        // loaded before checkpointing so a checkpoint failure cannot make a later call
        // reconstruct the same files into an already-populated deque.
        loaded = true
        writeIndexLocked()
    }

    private fun retirementTombstoneFile(id: UInt): File = File(retiredDirectory, id.toString())

    private fun persistRetirementTombstoneLocked(record: ChunkRecord): Exception? {
        return synchronized(DurablePcmPins.mutationLock) {
            persistRetirementTombstoneWithoutPinMutationLocked(record)
        }
    }

    private fun persistRetirementTombstoneWithoutPinMutationLocked(record: ChunkRecord): Exception? {
        ensureRetiredDirectoryDurableLocked()
        val target = retirementTombstoneFile(record.id)
        val temp = File(retiredDirectory, "${record.id}.tmp")
        val identity = resolveFileIdentity(record.file).takeIf { it.isNotBlank() }
            ?: throw IOException("Unable to bind retirement to its chunk object")
        val payload = CapturePolicy.retirementMarkerBytes(record.id.toLong(), record.createdAtMillis,
            record.sampleRate, record.channelCount, record.sampleFormat.storageCode.toInt(), record.payloadBytes,
            record.sampleFrames, record.payloadChecksum, record.headerGeneration,
            Base64.getUrlEncoder().withoutPadding().encodeToString(identity.toByteArray(Charsets.UTF_8)))
            ?: throw IOException("Retirement identity exceeds wire bound")
        val tempPath = temp.toPath()
        fun createTemp() = FileChannel.open(tempPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        val tempChannel = try {
            createTemp()
        } catch (exists: java.nio.file.FileAlreadyExistsException) {
            // A previous attempt can leave a partial regular file at this writer-owned name.
            if (!observeStoragePath(temp).isRegularFile) throw exists
            Files.delete(tempPath)
            createTemp()
        }
        tempChannel.use { channel ->
            java.nio.channels.Channels.newOutputStream(channel).write(payload)
            channel.force(true)
        }
        publishRetirementTombstoneAtomically(temp, target)
        // The marker is visible even if its directory barrier fails. Keep the exact
        // published object binding while the existing pending-barrier owner retries.
        record.retirementFileIdentity = identity
        return try {
            forceDirectoryDurable(retiredDirectory)
            null
        } catch (error: Exception) {
            // The atomic rename is already visible. Runtime state must follow that visible
            // retirement, but the chunk itself cannot be deleted until the marker directory
            // has crossed a successful durability barrier.
            error
        }
    }

    private fun readRetirementTombstonesLocked(): MutableMap<UInt, RetiredChunkIdentity?> {
        val result = LinkedHashMap<UInt, RetiredChunkIdentity?>()
        when (storageDirectoryState(retiredDirectory)) {
            StoragePathState.MISSING -> return result
            StoragePathState.UNAVAILABLE -> throw IOException(
                "Unable to inspect retired chunk directory: ${retiredDirectory.absolutePath}",
            )
            StoragePathState.PRESENT -> Unit
        }
        val files = retiredDirectory.listFiles()
            ?: throw IOException("Unable to list retired chunk directory: ${retiredDirectory.absolutePath}")
        for (file in files) {
            val observation = observeStoragePath(file)
            when (observation.state) {
                StoragePathState.MISSING -> continue
                StoragePathState.UNAVAILABLE -> throw IOException(
                    "Unable to inspect retirement marker: ${file.absolutePath}",
                )
                StoragePathState.PRESENT -> if (!observation.isRegularFile) continue
            }
            if (file.name.endsWith(".tmp")) {
                val stem = file.name.removeSuffix(".tmp")
                if (stem.toUIntOrNull()?.toString() == stem) {
                    runCatching { Files.deleteIfExists(file.toPath()) }
                }
                continue
            }
            val filenameId = file.name.toUIntOrNull() ?: continue
            if (file.name != filenameId.toString()) continue
            val raw = try {
                readRetirementTombstoneText(file)
            } catch (error: IOException) {
                throw IOException("Unable to read retirement marker: ${file.absolutePath}", error)
            } catch (error: SecurityException) {
                throw IOException("Unable to read retirement marker: ${file.absolutePath}", error)
            }
            // The key alone still explains a missing row and prevents resurrection.
            // Only a matching v3 entry can prove the original object.
            result[filenameId] = parseRetirementTombstone(raw, filenameId)
        }
        return result
    }

    private fun readRetirementTombstoneText(file: File): String {
        val bytes = ByteArray(MAX_RETIREMENT_TOMBSTONE_BYTES + 1)
        var offset = 0
        FileInputStream(file).use { input ->
            while (offset < bytes.size) {
                val count = input.read(bytes, offset, bytes.size - offset)
                if (count < 0) break
                if (count == 0) {
                    val byte = input.read()
                    if (byte < 0) break
                    bytes[offset++] = byte.toByte()
                } else {
                    offset += count
                }
            }
        }
        if (offset > MAX_RETIREMENT_TOMBSTONE_BYTES) {
            throw IOException("Retirement marker exceeds $MAX_RETIREMENT_TOMBSTONE_BYTES bytes")
        }
        return String(bytes, 0, offset, Charsets.UTF_8)
    }

    private fun parseRetirementTombstone(raw: String, id: UInt): RetiredChunkIdentity? {
        val text = raw.trim()
        val fields = CapturePolicy.readRetirementMarker(text) ?: return null
        if (fields.size != 10 || fields[0] != id.toLong()) return null
        val encoded = text.substring((fields[9] ushr 32).toInt(), fields[9].toInt())
        val identity = runCatching { String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8) }
            .getOrNull()?.takeIf { sameFileObjectAcrossRename(it, it) } ?: return null
        return RetiredChunkIdentity(fields, identity)
    }

    private fun cleanupAbsentRetirementTombstonesLocked(
        retirementTombstones: MutableMap<UInt, RetiredChunkIdentity?>,
    ) {
        val absent = ArrayList<UInt>(RECOVERY_RETIREMENT_BATCH)
        for (id in retirementTombstones.keys.toList()) {
            // A recovered claim still owns its retirement marker until maintenance has
            // verified and removed/preserved that exact claim, even though the numeric path is gone.
            if (id in retiredDeletionClaims) continue
            val chunk = File(chunksDirectory, id.toString())
            if (durableSaveProtectsLocked(chunk)) continue
            when (storagePathState(chunk)) {
                StoragePathState.PRESENT -> Unit
                StoragePathState.UNAVAILABLE -> throw IOException(
                    "Unable to prove retired chunk absence: ${chunk.absolutePath}",
                )
                StoragePathState.MISSING -> {
                    // Make the positively observed absence durable before forgetting why that
                    // chunk must remain absent. Unavailable storage is never deletion evidence.
                    absent += id
                    if (absent.size >= RECOVERY_RETIREMENT_BATCH) {
                        finishRecoveredRetirementsLocked(absent, retirementTombstones)
                        absent.clear()
                    }
                }
            }
        }
        finishRecoveredRetirementsLocked(absent, retirementTombstones)
    }

    private fun finishRecoveredRetirementsLocked(
        ids: List<UInt>,
        tombstones: MutableMap<UInt, RetiredChunkIdentity?>,
    ) {
        if (ids.isEmpty()) return
        // One barrier covers every preceding unlink in this bounded batch. Never remove a
        // tombstone before this succeeds: power loss can then recover either old path/claim.
        forceDirectoryDurable(chunksDirectory)
        val removed = ArrayList<UInt>(ids.size)
        for (id in ids) {
            if (durableSaveProtectsLocked(File(chunksDirectory, id.toString()))) continue
            if (storagePathState(File(chunksDirectory, id.toString())) != StoragePathState.MISSING) continue
            Files.deleteIfExists(retirementTombstoneFile(id).toPath())
            retirementTombstoneRemovalDurabilityPending += id
            removed += id
        }
        if (removed.isNotEmpty()) forceDirectoryDurable(retiredDirectory)
        for (id in removed) {
            retirementTombstoneRemovalDurabilityPending.remove(id)
            tombstones.remove(id)
        }
    }

    private fun deleteRetirementTombstoneLocked(
        id: UInt,
        failOnCleanupError: Boolean = false,
    ): Boolean = synchronized(DurablePcmPins.mutationLock) {
        if (durableSaveProtectsLocked(File(chunksDirectory, id.toString()))) return@synchronized false
        deleteUnpinnedRetirementTombstoneLocked(id, failOnCleanupError)
    }

    private fun deleteUnpinnedRetirementTombstoneLocked(id: UInt, failOnCleanupError: Boolean): Boolean = try {
        val marker = retirementTombstoneFile(id)
        if (Files.deleteIfExists(marker.toPath())) {
            // The namespace mutation is visible before its parent directory is durable. Keep an
            // explicit owner so a retry can still fsync after the marker has become visibly absent.
            retirementTombstoneRemovalDurabilityPending += id
        }
        forceDirectoryDurable(retiredDirectory)
        retirementTombstoneRemovalDurabilityPending.remove(id)
        retirementTombstoneDurabilityPending.remove(id)
        true
    } catch (error: Exception) {
        retiredCleanupFailed(error, failOnCleanupError)
    }

    private fun deleteChunkFileDurablyLocked(file: File): Boolean = synchronized(DurablePcmPins.mutationLock) {
        if (durableSaveProtectsLocked(file)) return@synchronized false
        runCatching {
            Files.deleteIfExists(file.toPath())
            forceDirectoryDurable(chunksDirectory)
            true
        }.getOrDefault(false)
    }

    private data class ClaimedChunkPath(
        val file: File,
        val durabilityFailure: IOException? = null,
    )

    private data class PendingRetiredDeletionClaim(
        val file: File,
        val expectedIdentity: String,
    )

    private fun claimChunkPathForDeletionLocked(
        file: File,
        reason: String,
        syncDirectory: Boolean = true,
        failOnCleanupError: Boolean = false,
    ): ClaimedChunkPath? = synchronized(DurablePcmPins.mutationLock) {
        if (durableSaveProtectsLocked(file)) return@synchronized null
        claimUnpinnedChunkPathForDeletionLocked(file, reason, syncDirectory, failOnCleanupError)
    }

    private fun claimUnpinnedChunkPathForDeletionLocked(
        file: File,
        reason: String,
        syncDirectory: Boolean,
        failOnCleanupError: Boolean,
    ): ClaimedChunkPath? {
        val claim = File(chunksDirectory, ".reverb-$reason-${UUID.randomUUID()}.pending")
        var moved = false
        try {
            invalidateChunkHeaderCache(file)
            Files.move(file.toPath(), claim.toPath(), StandardCopyOption.ATOMIC_MOVE)
            moved = true
            val durabilityFailure = try {
                if (syncDirectory) forceDirectoryDurable(chunksDirectory)
                null
            } catch (error: Exception) {
                IOException(
                    "Chunk deletion claim is visible but not durably synced: ${claim.absolutePath}",
                    error,
                )
            }
            return ClaimedChunkPath(claim, durabilityFailure)
        } catch (error: AtomicMoveNotSupportedException) {
            if (failOnCleanupError) throw error
            return null
        } catch (error: Exception) {
            if (moved || failOnCleanupError) throw error
            return null
        }
    }

    private fun deleteClaimedChunkDurablyLocked(
        claim: File,
        failOnCleanupError: Boolean = false,
        original: File = claim,
    ): Boolean = synchronized(DurablePcmPins.mutationLock) {
        if (durableSaveProtectsLocked(original)) return@synchronized false
        try {
            Files.deleteIfExists(claim.toPath())
            forceDirectoryDurable(chunksDirectory)
            true
        } catch (error: Exception) {
            retiredCleanupFailed(error, failOnCleanupError)
        }
    }

    private fun moveClaimedChunkToPreservedLocked(
        claim: File,
        originalName: String,
        reason: String,
        failOnCleanupError: Boolean = false,
    ): Boolean = synchronized(DurablePcmPins.mutationLock) {
        requireUnpinnedMutationLocked(File(chunksDirectory, originalName))
        moveUnpinnedClaimedChunkToPreservedLocked(claim, originalName, reason, failOnCleanupError)
    }

    private fun moveUnpinnedClaimedChunkToPreservedLocked(
        claim: File,
        originalName: String,
        reason: String,
        failOnCleanupError: Boolean,
    ): Boolean {
        ensureQuarantineDirectoryDurableLocked()
        val target = File(
            quarantineDirectory,
            "$originalName.$reason-${UUID.randomUUID()}",
        )
        try {
            Files.move(claim.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            forceDirectoryDurable(chunksDirectory)
            forceDirectoryDurable(quarantineDirectory)
            return true
        } catch (error: AtomicMoveNotSupportedException) {
            return retiredCleanupFailed(error, failOnCleanupError)
        } catch (error: Exception) {
            val uncertain = IOException(
                "Unable to durably preserve claimed chunk: ${claim.absolutePath}",
                error,
            )
            terminalStorageFailure = uncertain
            throw uncertain
        }
    }

    private data class StartupChunkRead(val file: File, val id: UInt?, val header: ChunkHeaderSnapshot?)

    private fun readStartupChunk(file: File, bytes: ByteArray): StartupChunkRead? {
        val native = if (Build.VERSION.SDK_INT >= 28) {
            try {
                Os.lstat(file.path)
            } catch (error: android.system.ErrnoException) {
                if (error.errno == OsConstants.ENOENT) return null
                throw IOException("Unable to inspect chunk path: ${file.name}", error)
            }
        } else null
        if (native != null) {
            if (!OsConstants.S_ISREG(native.st_mode)) return null
        } else {
            val observation = observeStoragePath(file)
            when (observation.state) {
                StoragePathState.MISSING -> return null
                StoragePathState.UNAVAILABLE -> throw IOException("Unable to inspect chunk path: ${file.name}")
                StoragePathState.PRESENT -> if (!observation.isRegularFile) return null
            }
        }
        val name = file.name
        val id = name.toUIntOrNull()?.takeIf { name == it.toString() }
        return StartupChunkRead(file, id, if (id == null) null else
            readChunkHeaderSnapshot(file, allowCached = true, observedStat = native, bytes = bytes))
    }

    private fun scanChunkFilesLocked(
        retirementTombstones: MutableMap<UInt, RetiredChunkIdentity?>,
        explainedMissingIds: MutableSet<UInt>,
    ): MutableMap<UInt, ChunkRecord> {
        val result = LinkedHashMap<UInt, ChunkRecord>()
        val recoveredRetirements = ArrayList<UInt>(RECOVERY_RETIREMENT_BATCH)
        val files = chunksDirectory.listFiles()
            ?: throw IOException("Unable to list chunks directory: ${chunksDirectory.absolutePath}")
        val parallelism = if (files.size >= 512) minOf(4, Runtime.getRuntime().availableProcessors()) else 1
        // The owner runs lane zero; workers finish before ordered recovery mutates any file.
        val headers = Array(parallelism) { if (it == 0) chunkHeaderBytes else ByteArray(CHUNK_HEADER_BYTES) }
        forEachOrderedStartupRead(files, parallelism, read = { file, lane ->
            readStartupChunk(file, headers[lane])
        }) { startup ->
            if (startup == null) return@forEachOrderedStartupRead
            val file = startup.file
            val id = startup.id
            if (id == null) {
                if (recoverRetiredDeletionClaimLocked(file, retirementTombstones)) return@forEachOrderedStartupRead
                preserveUnrecognizedChunkLocked(file, "unrecognized")
                return@forEachOrderedStartupRead
            }
            val record = try {
                if (startup.header == null) null else {
                    // Only immutable finalized geometry is prefetched. ACTIVE crash recovery
                    // reopens on this thread before validating or modifying its payload.
                    readChunkRecord(file, id, startup.header.takeIf { it.state == ChunkState.FINALIZED })
                }
            } catch (error: IOException) {
                // A transient filesystem/provider failure is not evidence of corruption.
                // Abort recovery rather than deleting or forgetting audio we could not read.
                throw IOException("Unable to inspect chunk ${file.absolutePath}", error)
            }
            if (record == null) {
                preserveUnrecognizedChunkLocked(file, "corrupt")
                explainedMissingIds.add(id)
                onUnexpectedRecovery("Recovered malformed audio chunk ${file.name}")
                return@forEachOrderedStartupRead
            }
            if (retirementTombstones.containsKey(id)) {
                val retiredIdentity = retirementTombstones[id]
                val retiredFileIdentity = retiredIdentity?.fileIdentity
                if (retiredIdentity?.matches(record) == true &&
                    retiredFileIdentity != null &&
                    sameFileObjectAcrossRename(retiredFileIdentity, resolveFileIdentity(file))
                ) {
                    record.retirementFileIdentity = retiredFileIdentity
                    if (durableSaveProtectsLocked(file)) {
                        record.pendingDelete = true
                        deferDurablyPinnedRetirementLocked(record)
                        return@forEachOrderedStartupRead
                    }
                    durablePinBlockedRetiredIds.remove(id)
                    if (deferredRetentionCleanup) {
                        record.pendingDelete = true
                        rememberRetiredRecordLocked(record)
                        return@forEachOrderedStartupRead
                    }
                    val beforeIdentity = resolveFileIdentity(file)
                    if (beforeIdentity.isBlank()) throw IOException("Unable to identify recovered retirement")
                    val claimed = claimChunkPathForDeletionLocked(file, "retired-delete", syncDirectory = false)
                        ?: throw IOException("Unable to claim recovered retirement")
                    val claimedIdentity = verifiedRetiredChunkIdentityLocked(record, claimed.file)
                    if (claimedIdentity != null &&
                        sameFileObjectAcrossRename(retiredFileIdentity, claimedIdentity) &&
                        sameFileObjectAcrossRename(beforeIdentity, claimedIdentity)
                    ) {
                        synchronized(DurablePcmPins.mutationLock) {
                            requireUnpinnedMutationLocked(file)
                            Files.delete(claimed.file.toPath())
                        }
                    } else if (!moveClaimedChunkToPreservedLocked(claimed.file, file.name, "retired-recovery-changed")) {
                        throw IOException("Unable to preserve changed recovered retirement")
                    }
                    recoveredRetirements += id
                    if (recoveredRetirements.size >= RECOVERY_RETIREMENT_BATCH) {
                        finishRecoveredRetirementsLocked(recoveredRetirements, retirementTombstones)
                        recoveredRetirements.clear()
                    }
                    return@forEachOrderedStartupRead
                }
                // A numeric tombstone is durable evidence that this id was retired. If its
                // payload is malformed, lacks original object identity (legacy), or no longer
                // matches the chunk, recovery is ambiguous:
                // preserve the bytes outside the live timeline rather than resurrecting data
                // the user explicitly cleared. Legitimate id reuse clears stale markers before
                // creating the replacement chunk.
                preserveUnrecognizedChunkLocked(file, "retired-ambiguous")
                onUnexpectedRecovery("Recovered retirement-ambiguous audio chunk ${file.name}")
                if (deleteRetirementTombstoneLocked(id)) retirementTombstones.remove(id)
                return@forEachOrderedStartupRead
            }
            if (result.put(id, record) != null) {
                throw IOException("Duplicate chunk id on disk: $id")
            }
        }
        finishRecoveredRetirementsLocked(recoveredRetirements, retirementTombstones)
        return result
    }

    private fun recoverRetiredDeletionClaimLocked(
        file: File,
        tombstones: MutableMap<UInt, RetiredChunkIdentity?>,
    ): Boolean {
        return synchronized(DurablePcmPins.mutationLock) {
            recoverRetiredDeletionClaimWithoutPinMutationLocked(file, tombstones)
        }
    }

    private fun recoverRetiredDeletionClaimWithoutPinMutationLocked(
        file: File,
        tombstones: MutableMap<UInt, RetiredChunkIdentity?>,
    ): Boolean {
        val prefix = ".reverb-retired-delete-"
        if (!file.name.startsWith(prefix) || !file.name.endsWith(".pending")) return false
        val token = file.name.removePrefix(prefix).removeSuffix(".pending")
        if (runCatching { UUID.fromString(token).toString() }.getOrNull() != token) return false
        val header = readChunkHeader(file)?.takeIf { it.state == ChunkState.FINALIZED } ?: return false
        val retirement = tombstones[header.id] ?: return false
        val identity = retirement.fileIdentity
        if (storagePathState(File(chunksDirectory, header.id.toString())) != StoragePathState.MISSING) return false
        val record = readChunkRecord(file, header.id) ?: return false
        if (!retirement.matches(record)) return false
        if (durableSaveProtectsLocked(File(chunksDirectory, header.id.toString()))) {
            if (!sameFileObjectAcrossRename(identity, resolveFileIdentity(file))) return false
            val retired = record.copy(file = File(chunksDirectory, record.id.toString()), pendingDelete = true)
            retiredDeletionClaims[record.id] = PendingRetiredDeletionClaim(file, identity)
            deferDurablyPinnedRetirementLocked(retired)
            return true
        }
        durablePinBlockedRetiredIds.remove(record.id)
        if (deferredRetentionCleanup) {
            if (!sameFileObjectAcrossRename(identity, resolveFileIdentity(file))) return false
            val retired = record.copy(file = File(chunksDirectory, record.id.toString()), pendingDelete = true)
            rememberRetiredRecordLocked(retired)
            retiredDeletionClaims[record.id] = PendingRetiredDeletionClaim(file, identity)
            // Full header/payload verification is still mandatory in the one-unit worker.
            // Keep the journal now, and never let this claim enter the live timeline.
            return true
        }
        val verifiedIdentity = verifiedRetiredChunkIdentityLocked(record) ?: return false
        if (!sameFileObjectAcrossRename(identity, verifiedIdentity)) return false
        // The durable v3 marker, complete PCM checksum and original object jointly own this
        // old process's hidden claim. Never authorize cleanup from its age or name alone.
        if (!CaptureWriter.retire(true, RetirementIo(record, false, PendingRetiredDeletionClaim(file, verifiedIdentity)))) {
            throw IOException("Unable to complete recovered retired-chunk claim")
        }
        tombstones.remove(record.id)
        return true
    }

    private fun preserveUnrecognizedChunkLocked(file: File, reason: String) {
        synchronized(DurablePcmPins.mutationLock) {
            requireUnpinnedMutationLocked(file)
            preserveUnpinnedUnrecognizedChunkLocked(file, reason)
        }
    }

    private fun preserveUnpinnedUnrecognizedChunkLocked(file: File, reason: String) {
        // Never replace an earlier exact-object obligation with a second preservation.
        retryRecoveryPreservationCommitLocked()
        // Both directories are beneath the private store. A same-filesystem rename preserves
        // the exact bytes without copying/hashing gigabytes of uncertain history on startup.
        // Cross-filesystem or positively unchanged failures retain the verified-copy fallback.
        ensureQuarantineDirectoryDurableLocked()
        val originalIdentity = preservationFileIdentity(file).takeIf { it.isNotBlank() }
            ?: throw IOException("Unable to identify audio for preservation")
        FileInputStream(file).use { input ->
            if (Build.VERSION.SDK_INT >= 28 &&
                !fileDescriptorIdentityMatches(originalIdentity, resolveFileDescriptorIdentity(input.fd))
            ) throw IOException("Audio changed while opening preservation source")
            input.fd.sync()
        }
        if (!fileIdentityMatches(originalIdentity, preservationFileIdentity(file))) {
            throw IOException("Audio changed before preservation move")
        }
        val movedTarget = File(quarantineDirectory, "${file.name}.$reason-${UUID.randomUUID()}")
        // A move may commit before its outcome can be observed. Own that exact-object
        // obligation before mutation, including while either path observation is unavailable.
        pendingRecoveryPreservationCommit = PendingRecoveryPreservationCommit(file, movedTarget, originalIdentity)
        var moveFailure: Exception? = null
        try {
            invalidateChunkHeaderCache(file)
            preservationMove(file, movedTarget)
        } catch (error: Exception) {
            moveFailure = error
        }
        if (sameFileObjectAcrossRename(originalIdentity, preservationFileIdentity(movedTarget)) &&
            preservationPathState(file) == StoragePathState.MISSING
        ) {
            forceDirectoryDurable(quarantineDirectory)
            forceDirectoryDurable(chunksDirectory)
            if (!sameFileObjectAcrossRename(originalIdentity, preservationFileIdentity(movedTarget))) {
                throw IOException("Preserved audio identity changed at directory commit")
            }
            pendingRecoveryPreservationCommit = null
            return
        }
        if (preservationPathState(movedTarget) != StoragePathState.MISSING ||
            !fileIdentityMatches(originalIdentity, preservationFileIdentity(file))
        ) {
            throw IOException("Audio preservation move is uncertain; all artifacts retained", moveFailure)
        }
        // Only a positively unchanged source and absent target allow the copy fallback.
        pendingRecoveryPreservationCommit = null
        val target = reserveQuarantinePathLocked(file, reason)
        val sourceAuthority = try {
            copyPreservedChunkAndVerifyLocked(file, target)
        } catch (error: Exception) {
            runCatching { Files.deleteIfExists(target.toPath()) }
            throw error
        }
        if (!removePreservedSourceLocked(file, sourceAuthority)) {
            // Both copies are intentionally retained if source removal cannot be made
            // durable; abort recovery rather than pretending quarantine was exclusive.
            throw IOException("Unable to durably remove preserved chunk source: ${file.absolutePath}")
        }
    }

    private data class PendingRecoveryPreservationCommit(
        val source: File,
        val target: File,
        val identity: String,
    )

    private fun retryRecoveryPreservationCommitLocked() {
        retryRootDirectoryDurabilityLocked()
        val pending = pendingRecoveryPreservationCommit ?: return
        if (preservationPathState(pending.source) == StoragePathState.PRESENT &&
            preservationPathState(pending.target) == StoragePathState.MISSING &&
            fileIdentityMatches(pending.identity, preservationFileIdentity(pending.source))
        ) {
            // A failed move can become observable as a no-op after transient inspection errors.
            // Only the unchanged source revision and positively absent target release this claim.
            pendingRecoveryPreservationCommit = null
            return
        }
        fun requirePreservedObject() {
            if (preservationPathState(pending.source) != StoragePathState.MISSING ||
                !sameFileObjectAcrossRename(pending.identity, preservationFileIdentity(pending.target))
            ) throw IOException("Pending preserved audio identity changed; all artifacts retained")
        }
        requirePreservedObject()
        forceDirectoryDurable(quarantineDirectory)
        forceDirectoryDurable(chunksDirectory)
        requirePreservedObject()
        pendingRecoveryPreservationCommit = null
    }

    private fun preserveTornFrameLocked(
        file: File, access: RandomAccessFile, alignedEnd: Long, physicalEnd: Long, frameBytes: Int, reason: String,
    ) {
        val tornBytes = physicalEnd - alignedEnd
        if (tornBytes !in 1L until frameBytes.toLong() || access.length() != physicalEnd) {
            throw IOException("Torn frame no longer matches the observed append boundary")
        }
        val identity = resolveFileIdentity(file)
        if (identity.isBlank()) throw IOException("Unable to identify torn chunk")
        try {
            preserveFileCopyLocked(file, reason)
            return
        } catch (full: IOException) {
            if (!isTornCopyOutOfSpace(full)) throw full
            try {
                preserveTornSuffixLocked(file, access, alignedEnd, physicalEnd, tornBytes.toInt(), identity)
            } catch (failure: Exception) {
                if (failure !== full) failure.addSuppressed(full)
                throw failure
            }
        }
    }

    private fun preserveTornSuffixLocked(
        file: File, access: RandomAccessFile, alignedEnd: Long, physicalEnd: Long, count: Int, identity: String,
    ) {
        // Without a complete forensic copy, the original must itself be durable before truncation.
        access.fd.sync()
        fun requireSourceIdentity() {
            if (!fileIdentityMatches(identity, resolveFileIdentity(file)) ||
                (identity.startsWith("stat:") &&
                    !fileDescriptorIdentityMatches(identity, resolveFileDescriptorIdentity(access.fd)))
            ) throw IOException("Torn chunk changed during preservation")
        }
        requireSourceIdentity()
        access.seek(0)
        val original = sha256Exact(java.nio.channels.Channels.newInputStream(access.channel), physicalEnd)
        val suffix = ByteArray(count)
        access.seek(alignedEnd)
        access.readFully(suffix)

        ensureQuarantineDirectoryDurableLocked()
        // Exclusive creation publishes all evidence in one directory entry. If a crash leaves
        // the entry visible, retry can verify it without allocating another inode or data block.
        val name = "${file.name}.torn-suffix-$alignedEnd-${original.sha256.toHexString()}-${suffix.toHexString()}"
        val marker = File(quarantineDirectory, name)
        try {
            Files.createFile(marker.toPath())
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            // Revalidate the existing marker under the same checks as a new one.
        }
        fun markerIdentity(): String {
            val current = preservationFileIdentity(marker) // Only regular, non-symlink entries have identity.
            if (current.isBlank() || Files.size(marker.toPath()) != 0L) {
                throw IOException("Invalid torn frame marker: $marker")
            }
            return current
        }
        val reserved = markerIdentity()
        forceDirectoryDurable(quarantineDirectory)
        val readBack = ByteArray(count)
        access.seek(alignedEnd)
        access.readFully(readBack)
        if (!readBack.contentEquals(suffix) || access.length() != physicalEnd ||
            !copyDigestMatches(original, FileInputStream(file).use { sha256Exact(it, physicalEnd) }) ||
            !fileIdentityMatches(reserved, markerIdentity())
        ) throw IOException("Torn chunk or marker changed before truncation")
        requireSourceIdentity()
    }

    private fun isTornCopyOutOfSpace(error: IOException): Boolean {
        var cause: Throwable? = error
        repeat(16) {
            val current = cause ?: return false
            if (current is android.system.ErrnoException) return current.errno == OsConstants.ENOSPC
            // Unix NIO reports the OS reason separately; plain Java file writes may expose only strerror.
            if (current is java.nio.file.FileSystemException && current.reason == "No space left on device" ||
                current.javaClass == IOException::class.java && current.message == "No space left on device"
            ) return true
            cause = current.cause
        }
        return false
    }

    private fun preserveFileCopyLocked(file: File, reason: String) {
        val target = reserveQuarantinePathLocked(file, reason)
        try {
            copyPreservedChunkAndVerifyLocked(file, target)
        } catch (error: Exception) {
            runCatching { Files.deleteIfExists(target.toPath()) }
            throw error
        }
    }

    private fun reserveQuarantinePathLocked(file: File, reason: String): File {
        ensureQuarantineDirectoryDurableLocked()
        var suffix = 0
        while (true) {
            val suffixText = if (suffix == 0) "" else ".$suffix"
            val target = File(quarantineDirectory, "${file.name}.$reason$suffixText")
            val reserved = try {
                target.createNewFile()
            } catch (error: Exception) {
                throw IOException("Unable to reserve preserved chunk path: ${target.absolutePath}", error)
            }
            if (reserved) return target
            suffix++
        }
    }

    private data class PreservedSourceAuthority(
        val identity: String,
        val digest: CopyDigest,
    )

    private fun copyPreservedChunkAndVerifyLocked(
        source: File,
        target: File,
    ): PreservedSourceAuthority {
        val sourceIdentityBefore = resolveFileIdentity(source)
        if (sourceIdentityBefore.isBlank()) {
            throw IOException("Unable to identify chunk before preservation: ${source.absolutePath}")
        }
        val copiedDigest = FileInputStream(source).use { input ->
            FileOutputStream(target, false).use { output ->
                val digest = copyWithSha256(input, output)
                output.fd.sync()
                digest
            }
        }
        val targetDigest = FileInputStream(target).use(::sha256)
        if (!copyDigestMatches(copiedDigest, targetDigest)) {
            throw IOException("Preserved chunk copy verification failed: ${source.absolutePath}")
        }
        val sourceAfterCopy = FileInputStream(source).use(::sha256)
        if (!copyDigestMatches(copiedDigest, sourceAfterCopy)) {
            throw IOException("Chunk changed while being preserved: ${source.absolutePath}")
        }
        val sourceIdentityAfter = resolveFileIdentity(source)
        if (!fileIdentityMatches(sourceIdentityBefore, sourceIdentityAfter)) {
            throw IOException("Chunk identity changed while being preserved: ${source.absolutePath}")
        }
        forceDirectoryDurable(quarantineDirectory)
        return PreservedSourceAuthority(sourceIdentityAfter, copiedDigest)
    }

    private fun removePreservedSourceLocked(
        source: File,
        authority: PreservedSourceAuthority,
    ): Boolean {
        val claimed = claimChunkPathForDeletionLocked(source, "preserve-delete") ?: return false
        claimed.durabilityFailure?.let { throw it }
        val claim = claimed.file
        val beforeIdentity = resolveFileIdentity(claim)
        val currentDigest = runCatching { FileInputStream(claim).use(::sha256) }.getOrNull()
        val afterIdentity = resolveFileIdentity(claim)
        val stillOwned = currentDigest != null &&
            sameFileObjectAcrossRename(authority.identity, beforeIdentity) &&
            fileIdentityMatches(beforeIdentity, afterIdentity) &&
            sameFileObjectAcrossRename(authority.identity, afterIdentity) &&
            copyDigestMatches(authority.digest, currentDigest)
        if (!stillOwned) {
            return moveClaimedChunkToPreservedLocked(
                claim = claim,
                originalName = source.name,
                reason = "preserve-race",
            )
        }
        return deleteClaimedChunkDurablyLocked(claim, original = source)
    }

    /** The map and ordered prefix are private to this load. Even a late
     * preservation failure must not expose a partial live deque on retry. */
    private inner class StartupChunks(
        private val projection: ByteArray?,
        private val scanned: MutableMap<UInt, ChunkRecord>,
        private val explained: Set<UInt>,
    ) : ChunkRecovery {
        private var offset = 12
        private var ordered: ArrayList<ChunkRecord>? = null
        private var retiring: Iterator<UInt>? = null

        override fun evidence(buffer: ByteArray, start: Int, length: Int) {
            val index = checkNotNull(projection)
            for (at in start until start + length step 21) {
                val id = readIntLE(index, offset).toUInt()
                offset += 20
                val r = scanned[id]
                if (r == null) {
                    buffer[at] = if (id in explained) 1 else 0
                    continue
                }
                buffer[at] = 2
                writeIntLE(buffer, at + 1, r.id.toInt())
                writeIntLE(buffer, at + 5, r.createdAtMillis.toInt())
                writeIntLE(buffer, at + 9, (r.createdAtMillis ushr 32).toInt())
                writeIntLE(buffer, at + 13, r.sampleRate)
                writeIntLE(buffer, at + 17, r.channelCount or (sampleFormatCode(r.sampleFormat) shl 8))
            }
        }

        override fun partition(indexed: Boolean): IntArray {
            if (indexed) {
                val index = checkNotNull(projection)
                val live = ArrayList<ChunkRecord>(minOf(scanned.size, (index.size - 12) / 20))
                for (at in 12 until index.size step 20) scanned.remove(readIntLE(index, at).toUInt())?.let(live::add)
                ordered = live
            }
            val ids = IntArray(scanned.size)
            var i = 0
            for (id in scanned.keys) ids[i++] = id.toInt()
            return ids
        }

        override fun preserve(ids: IntArray, count: Int, gaps: Int) {
            val live = checkNotNull(ordered)
            for (i in 0 until count) live += checkNotNull(scanned.remove(ids[i].toUInt()))
            for (stale in scanned.values) {
                preserveUnrecognizedChunkLocked(stale.file, "stale-index")
                onUnexpectedRecovery("Recovered index-excluded audio chunk ${stale.id}")
            }
            if (gaps > 0) onUnexpectedRecovery("Missing indexed audio chunks between recovered chunks: $gaps")
        }

        override fun retired(buffer: ByteArray): Int {
            val ids = retiring ?: retiredById.keys.iterator().also { retiring = it }
            var count = 0
            while (count < buffer.size / 4 && ids.hasNext()) writeIntLE(buffer, 4 * count++, ids.next().toInt())
            return count
        }

        override fun publish(ids: IntArray, generation: Long, next: Int) {
            indexGeneration = generation
            nextChunkId = next.toUInt()
            val live = ordered
            if (live != null) live.forEach(::addChunkLastLocked)
            else for (id in ids) addChunkLastLocked(scanned.getValue(id.toUInt()))
        }
    }

    private fun readChunkRecord(
        file: File,
        filenameId: UInt,
        prefetchedFinalizedHeader: ChunkHeaderSnapshot? = null,
    ): ChunkRecord? = synchronized(DurablePcmPins.mutationLock) {
        readChunkRecordWithoutPinMutationLocked(file, filenameId, prefetchedFinalizedHeader)
    }

    private fun readChunkRecordWithoutPinMutationLocked(
        file: File,
        filenameId: UInt,
        prefetchedFinalizedHeader: ChunkHeaderSnapshot?,
    ): ChunkRecord? {
        val header = prefetchedFinalizedHeader ?: readChunkHeaderSnapshot(file, allowCached = true) ?: return null
        if (header.id != filenameId) return null
        if (header.sampleRate <= 0 || header.channelCount !in 1..MAX_CHANNEL_COUNT) return null
        val frameBytesLong = header.channelCount.toLong() * header.sampleFormat.bytesPerSample.toLong()
        if (frameBytesLong <= 0L || frameBytesLong > Int.MAX_VALUE.toLong()) return null
        val frameBytes = frameBytesLong.toInt()

        val actualPayload = (header.length - header.payloadOffsetBytes).coerceAtLeast(0L)
        val finalized = header.state == ChunkState.FINALIZED
        val alignedActualPayload = CaptureWriter.recover(
            actualPayload, frameBytes, finalized, header.payloadBytes, header.sampleFrames,
        )
        if (alignedActualPayload == 0L) return null
        val checksum = if (finalized) {
            header.payloadChecksum
        } else {
            // ACTIVE metadata can lag the payload after a crash, but the latest valid mutable
            // slot describes a prefix that already crossed a successful fsync. Never bless that
            // known-durable prefix again from whatever bytes happen to occupy the file now: prove
            // its geometry/checksum first. Bytes appended after that checkpoint have no prior CRC,
            // so they remain best-effort crash recovery once the authoritative prefix is intact.
            requireUnpinnedMutationLocked(File(chunksDirectory, filenameId.toString()))
            if (alignedActualPayload < 0L) return null
            // Reuse storage only. Reopen and recompute the full CRC after any torn-tail repair.
            val scratch = ByteArray(minOf(alignedActualPayload, 64L * 1024).toInt())
            if (header.payloadBytes > 0L) {
                val checkpointChecksum = crc32FilePayload(file, header.payloadOffsetBytes, header.payloadBytes, scratch)
                if (checkpointChecksum != header.payloadChecksum) return null
            }

            // If the crash tore the final frame, preserve the original bytes before aligning the
            // live copy; even undecodable trailing bytes are never silently destroyed.
            RandomAccessFile(file, "rw").use { access ->
                val alignedEnd = header.payloadOffsetBytes + alignedActualPayload
                if (actualPayload != alignedActualPayload) {
                    preserveTornFrameLocked(file, access, alignedEnd, header.length, frameBytes, "partial-frame")
                }
                access.setLength(alignedEnd)
            }
            crc32FilePayload(file, header.payloadOffsetBytes, alignedActualPayload, scratch)
        }
        val record = ChunkRecord(
            id = header.id,
            file = file,
            state = ChunkState.FINALIZED,
            createdAtMillis = header.createdAtMillis,
            payloadBytes = alignedActualPayload,
            sampleFrames = alignedActualPayload / frameBytes,
            sampleRate = header.sampleRate,
            channelCount = header.channelCount,
            sampleFormat = header.sampleFormat,
            payloadChecksum = checksum,
            headerGeneration = header.generation,
            payloadOffsetBytes = header.payloadOffsetBytes,
            continuesPreviousChunk = header.continuesPreviousChunk,
        )
        if (header.state == ChunkState.ACTIVE) {
            writeMutableChunkSlot(record)
        }
        return record
    }

    private fun createActiveChunkLocked(startedAtMillis: Long? = null): ChunkRecord? {
        val predecessor = pendingCaptureContinuationId
        pendingCaptureContinuationId = null
        if (writerGrant == 0L) return null

        val id = nextChunkId
        val file = File(chunksDirectory, id.toString())
        // A missing numeric path with durable references must never be reused for new PCM.
        requireUnpinnedMutationLocked(file)
        val liveCollision = id in liveChunkIds || retiredById.containsKey(id)
        if (liveCollision) {
            throw IOException("Chunk id collision with live data: $id")
        }
        when (storagePathState(file)) {
            StoragePathState.PRESENT -> throw IOException(
                "Unexpected chunk id collision on disk: ${file.absolutePath}",
            )
            StoragePathState.UNAVAILABLE -> throw IOException(
                "Unable to prove chunk id is unused: ${file.absolutePath}",
            )
            StoragePathState.MISSING -> Unit
        }
        val staleRetirement = retirementTombstoneFile(id)
        when (storagePathState(staleRetirement)) {
            StoragePathState.MISSING -> {
                if (id in retirementTombstoneRemovalDurabilityPending &&
                    !deleteRetirementTombstoneLocked(id)
                ) {
                    throw IOException("Unable to durably clear stale retirement marker for chunk id $id")
                }
            }
            StoragePathState.UNAVAILABLE -> throw IOException(
                "Unable to inspect retirement marker for chunk id $id",
            )
            StoragePathState.PRESENT -> {
                // A prior delete may have removed the chunk in memory but not reached stable
                // storage. Force the positively observed chunk absence before removing its tombstone.
                forceDirectoryDurable(chunksDirectory)
                if (!deleteRetirementTombstoneLocked(id)) {
                    throw IOException("Unable to durably clear stale retirement marker for chunk id $id")
                }
            }
        }

        val record = ChunkRecord(
            id = id,
            file = file,
            state = ChunkState.ACTIVE,
            createdAtMillis = startedAtMillis ?: System.currentTimeMillis(),
            continuesPreviousChunk = predecessor != null && predecessor + 1u == id &&
                chunks.peekLast()?.let { previous ->
                    previous.id == predecessor && previous.sampleRate == configuredSampleRate &&
                        previous.channelCount == configuredChannelCount && previous.sampleFormat == configuredSampleFormat
                } == true,
            payloadBytes = 0L,
            sampleFrames = 0L,
            sampleRate = configuredSampleRate,
            channelCount = configuredChannelCount,
            sampleFormat = configuredSampleFormat,
            payloadChecksum = 0,
            headerGeneration = 0L,
            payloadOffsetBytes = CHUNK_HEADER_BYTES.toLong(),
        )
        var openedAccess: RandomAccessFile? = null
        var createdFile = false
        val access = try {
            if (!file.createNewFile()) {
                throw IOException("Unable to create chunk file: ${file.absolutePath}")
            }
            createdFile = true
            openedAccess = RandomAccessFile(file, "rw")
            writeInitialChunkHeader(record, access = requireNotNull(openedAccess))
            forceDirectoryDurable(chunksDirectory)
            requireNotNull(openedAccess)
        } catch (error: Exception) {
            closePreservingPrimaryFailure(error) { openedAccess?.close() }
            if (createdFile && !deleteChunkFileDurablyLocked(file)) {
                error.addSuppressed(
                    IOException("Unable to durably clean failed chunk creation: ${file.absolutePath}"),
                )
            }
            throw error
        }

        nextChunkId += 1u
        addChunkLastLocked(record)
        activeRecord = record
        activePayloadCrc = CRC32()
        activeDurablePayloadBytes = 0L
        activeAppendBoundaryFailure = null
        activeAccess = access
        return record
    }

    internal class SaveSealFailure(
        val sourceStore: PersistentAudioChunkStore,
        val persistenceUncertain: Boolean,
        cause: Exception,
    ) : IOException("Save could not seal its source audio", cause) {
        internal fun dispatchCaptureFailure(
            loopingStore: PersistentAudioChunkStore?,
            oneShotStore: PersistentAudioChunkStore?,
            pauseCapture: () -> Unit,
            recordIncident: () -> Unit,
        ) {
            try {
                if (persistenceUncertain && (sourceStore === loopingStore || sourceStore === oneShotStore)) {
                    pauseCapture()
                } else {
                    recordIncident()
                }
            } catch (reportingFailure: Exception) {
                if (reportingFailure !== this) addSuppressed(reportingFailure)
            }
        }
    }

    private fun finalizeActiveLocked(continuingCapture: Boolean = false) {
        finalizeActiveWithCloseResultLocked(continuingCapture)?.let { throw it }
    }

    /** Returns only a terminal close failure after all persistence work succeeded. */
    private fun finalizeActiveWithCloseResultLocked(continuingCapture: Boolean): Exception? {
        terminalStorageFailure?.let { throw it }
        pendingCaptureContinuationId = null
        val record = activeRecord ?: return null
        activeAppendBoundaryFailure?.let { failure ->
            throw IOException("Cannot finalize active chunk with an uncertain append boundary", failure)
        }
        if (record.payloadBytes <= 0L) {
            val closeFailure = closeActiveAccessLocked()
            try {
                removeChunkLocked(record)
                clearActiveRecordStateLocked()
                record.pendingDelete = true
                tryDeleteRetiredRecordLocked(record)
            } catch (error: Exception) {
                closeFailure?.let { if (it !== error) error.addSuppressed(it) }
                throw error
            }
            return closeFailure
        }

        record.state = ChunkState.FINALIZED
        record.payloadChecksum = activePayloadCrc.value.toInt()
        try {
            writeMutableChunkSlot(record, access = activeAccess)
        } catch (error: Exception) {
            // Once finalization has started, do not append to this file again. The on-disk
            // header may be complete, partial, or merely unsynced depending on the failure.
            closeActiveAccessLocked()?.let { closeError ->
                if (closeError !== error) error.addSuppressed(closeError)
            }
            clearActiveRecordStateLocked()
            terminalStorageFailure = IOException("Persistent audio seal state is uncertain", error)
            throw error
        }
        val closeFailure = closeActiveAccessLocked()
        clearActiveRecordStateLocked()
        if (continuingCapture) pendingCaptureContinuationId = record.id
        return closeFailure
    }

    private fun clearActiveRecordStateLocked() {
        activeRecord = null
        activePayloadCrc = CRC32()
        activeDurablePayloadBytes = 0L
        activeAppendBoundaryFailure = null
    }

    private fun syncActivePayloadLocked() {
        val record = activeRecord ?: return
        activeAppendBoundaryFailure?.let { failure ->
            throw IOException("Cannot sync active chunk with an uncertain append boundary", failure)
        }
        if (record.payloadBytes <= activeDurablePayloadBytes) return
        requireNotNull(activeAccess).fd.sync()
        activeDurablePayloadBytes = record.payloadBytes
    }

    private fun writeActiveHeaderLocked() {
        val record = activeRecord ?: return
        activeAppendBoundaryFailure?.let { failure ->
            throw IOException("Cannot checkpoint active chunk with an uncertain append boundary", failure)
        }
        record.payloadChecksum = activePayloadCrc.value.toInt()
        writeMutableChunkSlot(record, access = activeAccess)
        activeDurablePayloadBytes = record.payloadBytes
    }

    private fun closeActiveAccessLocked(): Exception? {
        val access = activeAccess
        activeAccess = null
        return try {
            access?.close()
            null
        } catch (error: Exception) {
            error
        }
    }

    private fun retentionMaintenanceNeededLocked(): Boolean =
        deferredRetentionCleanup && ((retentionValue > 0L && retentionExceededLocked()) ||
            eligibleRetiredById.isNotEmpty())

    private fun markRetentionMaintenancePendingLocked() {
        val needed = retentionValue > 0L && retentionExceededLocked()
        if (overwriteOldest) {
            pendingLoopingRetentionTruncation = needed
            pendingOneShotRetentionTruncation = false
        } else {
            pendingOneShotRetentionTruncation = needed
            pendingLoopingRetentionTruncation = false
        }
    }

    private fun cleanupRetentionAfterCaptureLocked(): Boolean {
        if (deferredRetentionCleanup) {
            markRetentionMaintenancePendingLocked()
            return false
        }
        return cleanupRetentionLocked()
    }

    private fun truncateOneShotRetentionLocked(): Boolean =
        applyOneShotRetentionLocked(deferred = false) == RetentionStepOutcome.PROGRESSED

    private fun applyOneShotRetentionLocked(deferred: Boolean): RetentionStepOutcome {
        if (overwriteOldest || retentionValue <= 0L || !retentionExceededLocked()) {
            if (!deferred) pendingOneShotRetentionTruncation = false
            return RetentionStepOutcome.BLOCKED
        }
        finalizeActiveLocked()
        val tile = beginCatalogTile()
        val retire = planOneShotSuffixLocked(tile, deferred)
        if (deferred && retire < 0) return RetentionStepOutcome.BLOCKED
        val keep = tile[2]

        // Snapshot only the retiring suffix by identity. Check the cutoff pin
        // before retiring or trimming any of these records.
        val newest = chunks.descendingIterator()
        val suffix = if (retire > 1) List(retire) { newest.next() } else emptyList()
        val single = if (retire == 1) newest.next() else null
        val partial = if (keep > 0L) newest.next() else null
        if (partial != null && rangeProtectedLocked(partial)) {
            pendingOneShotRetentionTruncation = true
            return RetentionStepOutcome.LEASE_BLOCKED
        }

        // Tombstone successors newest first. A failure cannot leave a live
        // continuation marker pointing through a shortened predecessor.
        if (single != null) removeNewestChunkAndRetireLocked(single, failOnCleanupError = deferred)
        for (record in suffix) removeNewestChunkAndRetireLocked(record)
        if (partial != null) truncateFinalizedChunkLocked(partial, keep)
        lastWriteAtMillis = chunks.peekLast()?.let { last ->
            safeAdd(last.createdAtMillis, (last.durationSeconds * 1000.0).toLong())
        } ?: 0L
        if (!deferred) pendingOneShotRetentionTruncation = retentionExceededLocked()
        return RetentionStepOutcome.PROGRESSED
    }

    /** Returns whole suffix length or -1 if everything fits. Tile[2] is the partial prefix, if any. */
    private fun planOneShotSuffixLocked(tile: LongArray, deferred: Boolean): Int {
        val records = if (deferred) chunks.descendingIterator() else chunks.iterator()
        var remaining = if (deferred) minOf(1, chunks.size) else chunks.size
        if (deferred) {
            tile[0] = retainedPayloadBytes
            tile[1] = retainedDurationSeconds.toRawBits()
        }
        while (remaining > 0) {
            val rows = minOf(remaining, (tile.size - CATALOG_STATE) / 4)
            for (i in 0 until rows) {
                val record = records.next()
                val p = CATALOG_STATE + i * 4
                tile[p] = record.payloadBytes
                tile[p + 1] = record.sampleFrames
                tile[p + 2] = record.sampleRate.toLong()
                tile[p + 3] = record.frameBytes.toLong()
            }
            val retire = CaptureWriter.oneShotSuffix(tile, remaining, writerMode, retentionValue, deferred)
            if (retire >= 0) return retire
            if (retire != -1) throw IOException("Invalid one-shot retention catalog")
            remaining -= rows
        }
        return -1
    }

    private fun requireFinalizedChunkPayloadIntegrityLocked(record: ChunkRecord) {
        if (record.state != ChunkState.FINALIZED) {
            throw IOException("Retention source chunk is not finalized: ${record.id}")
        }
        val actualPayloadBytes = (Files.size(record.file.toPath()) - record.payloadOffsetBytes).coerceAtLeast(0L)
        if (actualPayloadBytes != record.payloadBytes) {
            throw IOException("Retention source chunk size changed: ${record.id}")
        }
        val actualChecksum = crc32FilePayload(record.file, record.payloadOffsetBytes, record.payloadBytes, retentionBufferFor(record.payloadBytes))
        if (actualChecksum != record.payloadChecksum) {
            throw IOException("Retention source chunk checksum changed: ${record.id}")
        }
    }

    private fun truncateFinalizedChunkLocked(
        record: ChunkRecord,
        payloadBytes: Long,
        sourcePayloadOffsetBytes: Long = 0L,
        replacementCreatedAtMillis: Long = record.createdAtMillis,
    ) {
        synchronized(DurablePcmPins.mutationLock) {
            truncateFinalizedChunkWithoutPinMutationLocked(record, payloadBytes, sourcePayloadOffsetBytes,
                replacementCreatedAtMillis)
        }
    }

    /** Verify every source byte while staging the retained PCM, including audio outside the kept range. */
    private fun copyVerifiedRetentionRange(
        record: ChunkRecord,
        offset: Long,
        count: Long,
        suffix: Long,
        scratch: ByteArray,
        output: RandomAccessFile,
        retainedChecksum: CRC32,
    ): CopyDigest = RandomAccessFile(record.file, "r").use { input ->
        val fileBytes = record.payloadOffsetBytes + record.payloadBytes
        if (input.length() != fileBytes) throw IOException("Retention source chunk size changed: ${record.id}")
        val digest = MessageDigest.getInstance("SHA-256")
        val payloadChecksum = CRC32()
        val headerSize = Math.toIntExact(record.payloadOffsetBytes)
        input.readFully(scratch, 0, headerSize)
        digest.update(scratch, 0, headerSize)
        fun copySection(length: Long, retain: Boolean) {
            var remaining = length
            while (remaining > 0L) {
                val size = minOf(remaining, scratch.size.toLong()).toInt()
                input.readFully(scratch, 0, size)
                digest.update(scratch, 0, size)
                payloadChecksum.update(scratch, 0, size)
                if (retain) {
                    output.write(scratch, 0, size)
                    retainedChecksum.update(scratch, 0, size)
                }
                remaining -= size
            }
        }
        copySection(offset, false)
        copySection(count, true)
        copySection(suffix, false)
        if (input.read() != -1) throw IOException("Retention source chunk size changed: ${record.id}")
        if (payloadChecksum.value.toInt() != record.payloadChecksum) {
            throw IOException("Retention source chunk checksum changed: ${record.id}")
        }
        CopyDigest(fileBytes, digest.digest())
    }

    private fun truncateFinalizedChunkWithoutPinMutationLocked(
        record: ChunkRecord,
        payloadBytes: Long,
        sourcePayloadOffsetBytes: Long,
        replacementCreatedAtMillis: Long,
    ) {
        requireUnpinnedMutationLocked(record.file)
        val previousContinuation = pendingCaptureContinuationId
        pendingCaptureContinuationId = null
        require(record.refCount == 0) { "Cannot truncate a referenced chunk" }
        val suffix = CaptureWriter.trimSuffix(record.payloadBytes, sourcePayloadOffsetBytes, payloadBytes, record.frameBytes)
        require(suffix >= 0L) { "Invalid retained PCM span" }
        val preservesTail = suffix == 0L

        if (record === activeRecord) finalizeActiveLocked()
        if (record.state != ChunkState.FINALIZED) throw IOException("Retention source chunk is not finalized: ${record.id}")
        if (!preservesTail && retirementTombstoneDurabilityPending.isNotEmpty()) {
            // A prior failed retirement may already have removed a successor from
            // the live list. Its marker must be durable before a retry can shorten
            // this predecessor, or a crash could restore the old successor link.
            forceDirectoryDurable(retiredDirectory)
            retirementTombstoneDurabilityPending.clear()
        }
        val temp = File(chunksDirectory, "${record.id}.truncate.tmp")
        if (temp.exists()) {
            preserveUnrecognizedChunkLocked(temp, "stale-truncation")
        }

        val replacement = ChunkRecord(
            id = record.id,
            file = temp,
            state = ChunkState.ACTIVE,
            createdAtMillis = replacementCreatedAtMillis,
            continuesPreviousChunk = sourcePayloadOffsetBytes == 0L && record.continuesPreviousChunk,
            payloadBytes = 0L,
            sampleFrames = 0L,
            sampleRate = record.sampleRate,
            channelCount = record.channelCount,
            sampleFormat = record.sampleFormat,
            payloadChecksum = 0,
            headerGeneration = 0L,
            payloadOffsetBytes = CHUNK_HEADER_BYTES.toLong(),
        )
        var output: RandomAccessFile? = null
        try {
            if (!temp.createNewFile()) throw IOException("Unable to create truncation artifact: ${temp.absolutePath}")
            output = RandomAccessFile(temp, "rw")
            writeInitialChunkHeader(replacement, output)
            val checksum = CRC32()
            // The store monitor serializes these full reads. Reuse only the bytes, never a digest.
            val scratch = retentionBufferFor(maxOf(record.payloadBytes, record.payloadOffsetBytes))
            val originalFileDigest = copyVerifiedRetentionRange(
                record, sourcePayloadOffsetBytes, payloadBytes, suffix, scratch, output, checksum,
            )
            replacement.payloadBytes = payloadBytes
            replacement.sampleFrames = payloadBytes / replacement.frameBytes.toLong()
            replacement.payloadChecksum = checksum.value.toInt()
            replacement.state = ChunkState.FINALIZED
            writeMutableChunkSlot(replacement, access = output)
            val closing = output
            output = null
            closing.close()
            fun digest(file: File) = FileInputStream(file).use { transferWithSha256(it, null, scratch) }
            val replacementFileDigest = digest(temp)
            try {
                invalidateChunkHeaderCache(record.file)
                atomicChunkReplace(temp, record.file)
            } catch (moveError: Exception) {
                val observedTarget = runCatching { digest(record.file) }.getOrNull()
                when (
                    classifyAtomicChunkReplacementAfterFailure(
                        original = originalFileDigest,
                        replacement = replacementFileDigest,
                        observedTarget = observedTarget,
                    )
                ) {
                    AtomicChunkReplacementState.REPLACEMENT -> Unit
                    AtomicChunkReplacementState.ORIGINAL -> throw moveError
                    AtomicChunkReplacementState.UNCERTAIN -> {
                        val uncertain = IOException(
                            "Audio chunk replacement result is uncertain for ${record.id}",
                            moveError,
                        )
                        terminalStorageFailure = uncertain
                        throw uncertain
                    }
                }
            }
        } catch (error: Exception) {
            closePreservingPrimaryFailure(error) { output?.close() }
            // If the replacement boundary itself is uncertain, the temp artifact may be the
            // only provable copy of either side. Preserve it and poison this store instance so
            // no stale in-memory geometry can touch storage again before recovery reopens it.
            if (terminalStorageFailure !== error) runCatching { temp.delete() }
            throw error
        }

        val oldDuration = record.durationSeconds
        val removedBytes = record.payloadBytes - replacement.payloadBytes
        // The atomic rename already changed the live object. Update runtime metadata before
        // the directory fsync barrier so an fsync failure cannot leave this process reading
        // the shorter replacement through stale pre-replacement geometry. Recovery can still
        // observe either old or new directory state after sudden power loss.
        record.state = replacement.state
        record.createdAtMillis = replacement.createdAtMillis
        record.continuesPreviousChunk = replacement.continuesPreviousChunk
        record.payloadBytes = replacement.payloadBytes
        record.sampleFrames = replacement.sampleFrames
        record.payloadChecksum = replacement.payloadChecksum
        record.headerGeneration = replacement.headerGeneration
        retainedPayloadBytes = (retainedPayloadBytes - removedBytes).coerceAtLeast(0L)
        addRetainedDurationLocked(record.durationSeconds - oldDuration)
        forceDirectoryDurable(chunksDirectory)
        // Background looping retention can trim an unrelated oldest prefix between
        // two continuous capture appends. Restore only after successful durability,
        // when the original newest predecessor remains present and its tail is intact.
        if (preservesTail && previousContinuation != null &&
            chunks.peekLast()?.let { newest ->
                newest.id == previousContinuation && newest.state == ChunkState.FINALIZED &&
                    newest.sampleRate == configuredSampleRate && newest.channelCount == configuredChannelCount &&
                    newest.sampleFormat == configuredSampleFormat && !newest.pendingDelete
            } == true
        ) {
            pendingCaptureContinuationId = previousContinuation
        }
    }

    private fun cleanupRetentionLocked(exactBoundary: Boolean = pendingLoopingRetentionTruncation): Boolean =
        overwriteOldest && applyLoopingRetentionLocked(exactBoundary, deferred = false) == RetentionStepOutcome.PROGRESSED

    private fun applyLoopingRetentionLocked(exact: Boolean, deferred: Boolean): RetentionStepOutcome {
        var outcome = RetentionStepOutcome.BLOCKED
        while (true) {
            val oldest = chunks.peekFirst()
            // Disabled retention preserves all history. Avoid JNI for ordinary below-limit size writes.
            if (oldest == null || retentionValue <= 0L ||
                (retentionMode == RetentionMode.SIZE && retainedPayloadBytes <= retentionValue)
            ) {
                if (!deferred) pendingLoopingRetentionTruncation = false
                return outcome
            }
            val cut = CaptureWriter.loopCut(
                retentionMode.storageCode.toInt(), retentionValue, retainedPayloadBytes, retainedDurationSeconds,
                oldest.sampleFrames, oldest.sampleRate, oldest.frameBytes, oldest === activeRecord, exact,
            )
            if (cut == 0L || cut == CaptureWriter.ACTIVE_BOUNDARY) {
                if (!deferred) pendingLoopingRetentionTruncation = exact && cut == CaptureWriter.ACTIVE_BOUNDARY
                return outcome
            }

            // Do not clear pending work before a successful force. A protected partial
            // cut waits without forcing; a whole retirement keeps its pinned object.
            if (activeRecord?.payloadBytes?.let { it > activeDurablePayloadBytes } == true &&
                !(pendingLoopingRetentionTruncation && rangeProtectedLocked(oldest) && cut > 0L)
            ) syncActivePayloadLocked()
            if (!deferred) pendingLoopingRetentionTruncation = false
            if (cut == CaptureWriter.RETIRE) {
                removeFirstChunkForRetentionLocked(failOnCleanupError = deferred)
            } else if (rangeProtectedLocked(oldest)) {
                pendingLoopingRetentionTruncation = true
                return if (deferred) RetentionStepOutcome.LEASE_BLOCKED else outcome
            } else {
                truncateLoopingChunkLocked(oldest, cut)
            }
            outcome = RetentionStepOutcome.PROGRESSED
            if (deferred) return outcome
        }
    }

    private fun truncateLoopingChunkLocked(record: ChunkRecord, dropBytes: Long) {
        val droppedFrames = dropBytes / record.frameBytes.toLong()
        val advancedMillis = droppedFrames * 1000L / record.sampleRate.coerceAtLeast(1).toLong()
        truncateFinalizedChunkLocked(
            record = record,
            payloadBytes = record.payloadBytes - dropBytes,
            sourcePayloadOffsetBytes = dropBytes,
            replacementCreatedAtMillis = safeAdd(record.createdAtMillis, advancedMillis),
        )
    }

    private fun retainedTimeBoundaryBytesLocked(record: ChunkRecord): Long = oneShotRetainedChunkBytesForTime(
        retentionSeconds = retentionValue,
        retainedDurationBeforeChunk = (retainedDurationSeconds - record.durationSeconds).coerceAtLeast(0.0),
        chunkSampleFrames = record.sampleFrames,
        sampleRate = record.sampleRate,
        frameBytes = record.frameBytes,
    )

    private fun retentionExceededLocked(): Boolean = when (retentionMode) {
        RetentionMode.SIZE -> totalPayloadBytesLocked() > retentionValue
        RetentionMode.TIME -> {
            val boundary = if (overwriteOldest) chunks.peekFirst() else chunks.peekLast()
            when {
                boundary == null -> false
                // An empty active tail must still be finalized before an over-limit older
                // timeline can be trimmed. It has no frames to use for the boundary decision.
                boundary.payloadBytes == 0L -> totalDurationSecondsLocked() > retentionValue.toDouble()
                // Batch accumulation and whole-chunk removal can leave a sub-frame residual.
                // Admission and mutation must agree on which actual boundary frames fit, using
                // the existing frame-rounding tolerance rather than an unrelated duration epsilon.
                else -> retainedTimeBoundaryBytesLocked(boundary) < boundary.payloadBytes
            }
        }
    }

    private fun writableBytesLocked(frameBytes: Int): Long {
        if (overwriteOldest) return Long.MAX_VALUE
        return oneShotWritableBytes(
            retentionMode = retentionMode,
            retentionValue = retentionValue,
            retainedPayloadBytes = retainedPayloadBytes,
            retainedDurationSeconds = retainedDurationSeconds,
            sampleRate = configuredSampleRate,
            frameBytes = frameBytes,
        )
    }

    private fun removeFirstChunkForRetentionLocked(failOnCleanupError: Boolean = false): ChunkRecord {
        val record = chunks.getFirst()
        requireFinalizedChunkPayloadIntegrityLocked(record)
        return removeFirstChunkAndRetireLocked(failOnCleanupError)
    }

    private fun removeFirstChunkAndRetireLocked(failOnCleanupError: Boolean = false): ChunkRecord {
        val record = chunks.getFirst()
        // A leased ACTIVE chunk must not later be mistaken for changed/uncertain audio.
        // Seal its exact payload before durable retirement, without invalidating the lease.
        val sealFailure = if (record === activeRecord && record.payloadBytes > 0L) {
            try { finalizeActiveLocked(); null } catch (error: Exception) { error }
        } else null
        val durabilityFailure = try {
            persistRetirementTombstoneLocked(record)
        } catch (error: Exception) {
            sealFailure?.let(error::addSuppressed)
            throw error
        }
        val rawCloseFailure = if (record === activeRecord) {
            closeActiveAccessLocked().also { clearActiveRecordStateLocked() }
        } else {
            null
        }
        val closeFailure = sealFailure?.also { first -> rawCloseFailure?.let(first::addSuppressed) } ?: rawCloseFailure
        val removed = removeFirstChunkLocked()
        check(removed === record) { "Unexpected chunk retirement ordering" }
        retirePreparedRecordLocked(
            record, tombstoneDurable = durabilityFailure == null, failOnCleanupError = failOnCleanupError,
        )
        retirementFailureLocked(record, durabilityFailure, closeFailure)?.let { throw it }
        return record
    }

    private fun removeNewestChunkAndRetireLocked(
        record: ChunkRecord,
        failOnCleanupError: Boolean = false,
    ): Boolean {
        // Both retention callers retire the newest suffix. Do not search the whole timeline
        // twice for each tail chunk while holding the capture-store monitor.
        if (chunks.peekLast() !== record) return false
        requireFinalizedChunkPayloadIntegrityLocked(record)
        val durabilityFailure = persistRetirementTombstoneLocked(record)
        val closeFailure = if (record === activeRecord) {
            closeActiveAccessLocked().also { clearActiveRecordStateLocked() }
        } else {
            null
        }
        if (!removeNewestChunkLocked(record)) {
            if (!deleteRetirementTombstoneLocked(record.id)) {
                val rollbackFailure = IOException("Unable to roll back retirement marker for chunk ${record.id}")
                closeFailure?.let(rollbackFailure::addSuppressed)
                throw rollbackFailure
            }
            closeFailure?.let { throw it }
            return false
        }
        retirePreparedRecordLocked(
            record, tombstoneDurable = durabilityFailure == null, failOnCleanupError = failOnCleanupError,
        )
        retirementFailureLocked(record, durabilityFailure, closeFailure)?.let { throw it }
        return true
    }

    private fun retirementFailureLocked(
        record: ChunkRecord,
        durabilityFailure: Exception?,
        closeFailure: Exception?,
    ): Exception? {
        val primary = durabilityFailure?.let { error ->
            IOException(
                "Retirement marker is visible but not durably synced for chunk ${record.id}",
                error,
            )
        }
        return when {
            primary == null -> closeFailure
            closeFailure == null -> primary
            else -> primary.also { it.addSuppressed(closeFailure) }
        }
    }

    private fun retirePreparedRecordLocked(
        record: ChunkRecord,
        tombstoneDurable: Boolean,
        failOnCleanupError: Boolean = false,
    ) {
        record.pendingDelete = true
        if (!tombstoneDurable) {
            retirementTombstoneDurabilityPending += record.id
            rememberRetiredRecordLocked(record)
            return
        }
        retirementTombstoneDurabilityPending.remove(record.id)
        if (record.refCount <= 0) {
            tryDeleteRetiredRecordLocked(record, failOnCleanupError)
        } else {
            rememberRetiredRecordLocked(record)
        }
    }

    private fun rememberRetiredRecordLocked(record: ChunkRecord) {
        retiredById[record.id] = record
        if (record.refCount == 0 && record.id !in durablePinBlockedRetiredIds) {
            eligibleRetiredById[record.id] = record
        } else {
            eligibleRetiredById.remove(record.id)
        }
    }

    private fun acquireRecordLocked(record: ChunkRecord) {
        eligibleRetiredById.remove(record.id)
        record.refCount++
    }

    private fun releaseRecordLocked(record: ChunkRecord) {
        check(record.refCount > 0) { "Chunk refCount underflow for ${record.id}" }
        record.refCount--
        if (record.refCount == 0 && retiredById[record.id] === record) {
            eligibleRetiredById[record.id] = record
        }
        if (terminalStorageFailure != null) return
        if (record.refCount == 0 && record.pendingDelete && (!deferredRetentionCleanup || closed)) {
            tryDeleteRetiredRecordLocked(record)
        }
        if (!closed && record.refCount == 0) {
            if (deferredRetentionCleanup) {
                markRetentionMaintenancePendingLocked()
            } else {
                var changed = false
                if (pendingOneShotRetentionTruncation) {
                    changed = truncateOneShotRetentionLocked() || changed
                }
                if (pendingLoopingRetentionTruncation) {
                    changed = cleanupRetentionLocked(exactBoundary = true) || changed
                }
                if (changed) writeIndexLocked()
            }
        }
    }

    /** Maintenance errors are terminal for its scheduler generation; caller-owned cleanup retains its policy. */
    private fun tryDeleteRetiredRecordLocked(
        record: ChunkRecord,
        failOnCleanupError: Boolean = false,
    ): Boolean = try {
        val complete = deleteRetiredRecordLocked(record, failOnCleanupError)
        if (!complete && failOnCleanupError && record.id !in durablePinBlockedRetiredIds) {
            throw IOException("Unable to complete retired chunk cleanup: ${record.id}")
        }
        complete
    } catch (error: Exception) {
        rememberRetiredRecordLocked(record)
        throw error
    }

    private fun retiredCleanupFailed(error: Exception, failOnCleanupError: Boolean): Boolean {
        if (failOnCleanupError) throw error
        return false
    }

    private fun deleteRetiredRecordLocked(record: ChunkRecord, failOnCleanupError: Boolean): Boolean =
        synchronized(DurablePcmPins.mutationLock) {
            CaptureWriter.retire(false, RetirementIo(record, failOnCleanupError))
        }

    /** Invocation-local effects under both store and DurablePcmPins monitors.
     * A visible claim belongs in the persistent owner map even if its sync failed. */
    private inner class RetirementIo(
        private val record: ChunkRecord,
        private val strict: Boolean,
        private var pending: PendingRetiredDeletionClaim? = null,
    ) : java.util.function.IntUnaryOperator {
        private val original = File(chunksDirectory, record.id.toString())
        private var verified: String? = null
        private val claim get() = checkNotNull(pending).file
        private fun Boolean.code() = if (this) 1 else 0
        private fun force(directory: File): Int = try {
            forceDirectoryDurable(directory)
            1
        } catch (error: Exception) {
            retiredCleanupFailed(error, strict).code()
        }

        private fun proof(file: File, claimed: Boolean): Int {
            verified = try {
                verifiedRetiredChunkIdentityLocked(record, file)
            } catch (error: Exception) {
                if (error !is IOException && error !is SecurityException) throw error
                if (!claimed) rememberRetiredRecordLocked(record)
                if (strict) throw error
                return -1
            }
            val current = verified ?: return 0
            val expected = (if (claimed) checkNotNull(pending).expectedIdentity else record.retirementFileIdentity)
                ?: return 0
            return sameFileObjectAcrossRename(expected, current).code()
        }

        private fun acquire(): Int {
            val moved = claimChunkPathForDeletionLocked(record.file, "retired-delete", failOnCleanupError = strict)
                ?: return 0
            pending = PendingRetiredDeletionClaim(moved.file, checkNotNull(verified))
            retiredDeletionClaims[record.id] = checkNotNull(pending)
            moved.durabilityFailure?.let { rememberRetiredRecordLocked(record); throw it }
            return 1
        }

        private fun preserveSource(): Int = try {
            preserveUnrecognizedChunkLocked(record.file, "retired-changed")
            1
        } catch (error: Exception) {
            rememberRetiredRecordLocked(record)
            if (strict || rootDirectoryDurabilityPending || pendingRecoveryPreservationCommit != null) throw error
            0
        }

        override fun applyAsInt(step: Int): Int = when (Retirement.entries[step]) {
            Retirement.PINNED -> durableSaveProtectsLocked(original).code()
            Retirement.DEFER -> { deferDurablyPinnedRetirementLocked(record); 1 }
            Retirement.RECOVER -> { retryRecoveryPreservationCommitLocked(); 1 }
            Retirement.PENDING_MARKER -> (record.id in retirementTombstoneDurabilityPending).code()
            Retirement.FORCE_MARKER -> force(retiredDirectory)
            Retirement.CLEAR_BARRIER -> { retirementTombstoneDurabilityPending.remove(record.id); 1 }
            Retirement.EXISTING_CLAIM -> { pending = retiredDeletionClaims[record.id]; (pending != null).code() }
            Retirement.FORCE_CHUNKS -> force(chunksDirectory)
            Retirement.SOURCE_STATE -> storagePathState(record.file).ordinal
            Retirement.REGULAR -> record.file.isFile.code()
            Retirement.PROOF -> proof(record.file, false)
            Retirement.PRESERVE_SOURCE -> preserveSource()
            Retirement.ACQUIRE -> acquire()
            Retirement.INVALIDATE -> { invalidateChunkHeaderCache(claim); invalidateChunkHeaderCache(original); 1 }
            Retirement.CLAIM_STATE -> storagePathState(claim).ordinal
            Retirement.CLAIM_PROOF -> proof(claim, true)
            Retirement.UNLINK -> deleteClaimedChunkDurablyLocked(claim, strict, original).code()
            Retirement.PRESERVE_CLAIM -> moveClaimedChunkToPreservedLocked(claim, record.file.name,
                "retired-delete-race", strict).code()
            Retirement.FORGET_CLAIM -> { retiredDeletionClaims.remove(record.id); 1 }
            Retirement.REMOVE_MARKER -> deleteRetirementTombstoneLocked(record.id, strict).code()
            Retirement.RELEASE -> {
                retiredById.remove(record.id)
                eligibleRetiredById.remove(record.id)
                durablePinBlockedRetiredIds.remove(record.id)
                1
            }
            Retirement.REMEMBER -> { rememberRetiredRecordLocked(record); 1 }
            Retirement.UNAVAILABLE -> retiredCleanupFailed(IOException("Unable to inspect retired chunk ${record.id}"), strict).code()
            Retirement.NOT_REGULAR -> retiredCleanupFailed(IOException("Retired chunk is not a regular file: ${record.id}"), strict).code()
        }
    }

    private fun verifiedRetiredChunkIdentityLocked(
        record: ChunkRecord,
        file: File = record.file,
    ): String? {
        if (record.state != ChunkState.FINALIZED) return null
        val beforeIdentity = resolveFileIdentity(file)
        if (beforeIdentity.isBlank()) {
            throw IOException("Unable to identify retired chunk ${record.id}")
        }
        val header = readChunkHeader(file) ?: return null
        if (
            header.id != record.id ||
            header.state != ChunkState.FINALIZED ||
            header.generation != record.headerGeneration ||
            header.createdAtMillis != record.createdAtMillis ||
            header.payloadBytes != record.payloadBytes ||
            header.sampleFrames != record.sampleFrames ||
            header.sampleRate != record.sampleRate ||
            header.channelCount != record.channelCount ||
            header.sampleFormat != record.sampleFormat ||
            header.continuesPreviousChunk != record.continuesPreviousChunk ||
            header.payloadChecksum != record.payloadChecksum ||
            header.payloadOffsetBytes != record.payloadOffsetBytes
        ) {
            return null
        }
        val expectedLength = Math.addExact(record.payloadOffsetBytes, record.payloadBytes)
        if (Files.size(file.toPath()) != expectedLength) return null
        if (crc32FilePayload(file, record.payloadOffsetBytes, record.payloadBytes, retentionBufferFor(record.payloadBytes)) != record.payloadChecksum) {
            return null
        }
        val afterIdentity = resolveFileIdentity(file)
        if (afterIdentity.isBlank() || !fileIdentityMatches(beforeIdentity, afterIdentity)) return null
        return afterIdentity
    }

    private fun retryRetiredDeletesLocked(force: Boolean = false) {
        if (deferredRetentionCleanup && !force) return
        val retry = eligibleRetiredById.values.toList()
        for (record in retry) {
            tryDeleteRetiredRecordLocked(record)
        }
    }

    private fun retryRetirementTombstoneRemovalDurabilityLocked(force: Boolean = false) {
        val pending = retirementTombstoneRemovalDurabilityPending.toList()
        for (id in pending) {
            // A failed worker still owns this retired id. Service failure sealing/checkpoint
            // must not retry its removal; unrelated stale-id barriers and terminal close remain mandatory.
            if (deferredRetentionCleanup && !force && retiredById.containsKey(id)) continue
            if (!deleteRetirementTombstoneLocked(id)) {
                throw IOException("Unable to persist retirement marker removal for chunk id $id")
            }
        }
    }

    private fun addChunkLastLocked(record: ChunkRecord) {
        check(liveChunkIds.add(record.id)) { "Duplicate live chunk id ${record.id}" }
        chunks.addLast(record)
        retainedPayloadBytes = safeAdd(retainedPayloadBytes, record.payloadBytes)
        addRetainedDurationLocked(record.durationSeconds)
    }

    private fun removeFirstChunkLocked(): ChunkRecord {
        val record = chunks.removeFirst()
        removeChunkTotalsLocked(record)
        return record
    }

    private fun removeChunkLocked(record: ChunkRecord): Boolean {
        if (!chunks.remove(record)) return false
        removeChunkTotalsLocked(record)
        return true
    }

    private fun removeNewestChunkLocked(record: ChunkRecord): Boolean {
        if (chunks.peekLast() !== record) return false
        chunks.removeLast()
        removeChunkTotalsLocked(record)
        return true
    }

    private fun removeChunkTotalsLocked(record: ChunkRecord) {
        check(liveChunkIds.remove(record.id)) { "Missing live chunk id ${record.id}" }
        retainedPayloadBytes = (retainedPayloadBytes - record.payloadBytes).coerceAtLeast(0L)
        addRetainedDurationLocked(-record.durationSeconds)
        if (chunks.isEmpty()) {
            retainedDurationSeconds = 0.0
            retainedDurationCompensation = 0.0
        } else if (retainedDurationSeconds < 0.0) {
            retainedDurationSeconds = 0.0
            retainedDurationCompensation = 0.0
        }
    }

    private fun addRetainedDurationLocked(deltaSeconds: Double) {
        val adjusted = deltaSeconds - retainedDurationCompensation
        val updated = retainedDurationSeconds + adjusted
        retainedDurationCompensation = (updated - retainedDurationSeconds) - adjusted
        retainedDurationSeconds = updated
    }

    private fun configuredFrameBytesLocked(): Int {
        if (configuredSampleRate <= 0 || configuredChannelCount !in 1..MAX_CHANNEL_COUNT) return 0
        val frameBytes = configuredChannelCount.toLong() * configuredSampleFormat.bytesPerSample.toLong()
        return frameBytes.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt() ?: 0
    }

    private fun totalPayloadBytesLocked(): Long {
        return retainedPayloadBytes
    }

    private fun totalDurationSecondsLocked(): Double {
        return retainedDurationSeconds
    }

    private fun writeInitialChunkHeader(
        record: ChunkRecord,
        access: RandomAccessFile,
    ) {
        requireUnpinnedMutationLocked(record.file)
        val bytes = chunkHeaderBytes
        if (!CaptureWriter.encodeChunkHeader(
                bytes, record.id.toInt(), record.createdAtMillis, record.sampleRate,
                record.channelCount, sampleFormatCode(record.sampleFormat), record.continuesPreviousChunk,
                record.state.code.toInt(), record.payloadChecksum, record.payloadBytes, record.sampleFrames,
            )) throw IOException("Unable to encode chunk header")
        record.headerGeneration = 1L

        access.seek(0L)
        access.write(bytes)
        access.setLength(CHUNK_HEADER_BYTES.toLong())
        access.fd.sync()
        access.seek(CHUNK_HEADER_BYTES.toLong())
    }

    private fun writeMutableChunkSlot(
        record: ChunkRecord,
        access: RandomAccessFile? = null,
    ) {
        requireUnpinnedMutationLocked(record.file)
        val previous = record.headerGeneration
        val slot = CaptureWriter.advanceSlot(chunkSlotBytes, previous, record.state.code.toInt(),
            record.payloadChecksum, record.payloadBytes, record.sampleFrames)
        if (slot < 0) throw IOException("Unable to encode chunk checkpoint")
        record.headerGeneration = readLongLE(chunkSlotBytes, 0)
        fun write(file: RandomAccessFile) {
            file.seek(slot.toLong())
            file.write(chunkSlotBytes)
            if (access != null) file.seek(record.payloadOffsetBytes + record.payloadBytes)
            mutableSlotSync(file.fd)
        }
        try {
            if (access != null) write(access) else RandomAccessFile(record.file, "rw").use { write(it) }
        } catch (error: Exception) {
            record.headerGeneration = previous
            throw error
        }
    }

    private data class ChunkHeaderStamp(
        val device: Long,
        val inode: Long,
        val size: Long,
        val changedSeconds: Long,
        val changedNanos: Long,
    ) {
        constructor(stat: StructStat) : this(
            stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec,
        )

        fun matches(stat: StructStat): Boolean = device == stat.st_dev && inode == stat.st_ino &&
            size == stat.st_size && changedSeconds == stat.st_ctim.tv_sec && changedNanos == stat.st_ctim.tv_nsec
    }

    /** A failed mutation may lose a cache hit, never storage or retirement authority. */
    private fun invalidateChunkHeaderCache(file: File) {
        val key = file.absolutePath
        synchronized(chunkHeaderCacheLock) { chunkHeaderCache.remove(key) }
    }

    // Destructive verification deliberately bypasses the startup cache.
    private fun readChunkHeader(file: File): ChunkHeaderSnapshot? =
        readChunkHeaderSnapshot(file, allowCached = false)

    private fun readChunkHeaderSnapshot(
        file: File,
        allowCached: Boolean,
        observedStat: StructStat? = null,
        bytes: ByteArray = chunkHeaderBytes,
    ): ChunkHeaderSnapshot? {
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                val before = observedStat ?: Os.lstat(file.path)
                if (!OsConstants.S_ISREG(before.st_mode) || before.st_size < CHUNK_HEADER_BYTES) return null
                val key = if (allowCached) file.absolutePath else null
                val cacheEpoch = if (key != null) synchronized(chunkHeaderCacheLock) {
                    val cached = chunkHeaderCache[key]
                    if (cached?.stamp?.matches(before) == true) return cached
                    chunkHeaderCacheEpoch
                } else 0L
                val stamp = ChunkHeaderStamp(before)
                val descriptor = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
                val snapshot = withOwnedResource(descriptor, release = { Os.close(it) }) { opened ->
                    if (!stamp.matches(Os.fstat(opened))) throw IOException("Chunk replaced before header read")
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = Os.read(opened, bytes, offset, bytes.size - offset)
                        if (count <= 0) throw IOException("Truncated chunk header")
                        offset += count
                    }
                    if (!stamp.matches(Os.fstat(opened)) || !stamp.matches(Os.lstat(file.path))
                    ) throw IOException("Chunk changed during header read")
                    parseChunkHeader(bytes, stamp.size, stamp)
                }
                if (key != null && snapshot?.state == ChunkState.FINALIZED) {
                    synchronized(chunkHeaderCacheLock) {
                        if (chunkHeaderCacheEpoch == cacheEpoch) {
                            chunkHeaderCache[key] = snapshot
                            if (chunkHeaderCache.size > MAX_CACHED_CHUNK_HEADERS) {
                                val oldest = chunkHeaderCache.entries.iterator()
                                oldest.next(); oldest.remove()
                            }
                        }
                    }
                }
                return snapshot
            } catch (error: android.system.ErrnoException) {
                throw IOException("Unable to inspect chunk header: ${file.name}", error)
            }
        }
        // JVM tests and non-Android tooling: sample geometry through the descriptor already
        // used for the header rather than opening the path for separate length queries.
        return RandomAccessFile(file, "r").use { access ->
            val length = access.length()
            if (length < bytes.size) return@use null
            access.readFully(bytes)
            parseChunkHeader(bytes, length, null)
        }
    }

    private fun parseChunkHeader(
        bytes: ByteArray, length: Long, stamp: ChunkHeaderStamp?,
    ): ChunkHeaderSnapshot? {
        val slot = CaptureWriter.checkpoint(bytes)
        if (slot < 0) throw IOException("Unable to access chunk checkpoint")
        if (slot == 0) return null
        return ChunkHeaderSnapshot(
            length = length,
            stamp = stamp,
            id = readIntLE(bytes, 8).toUInt(),
            state = ChunkState.fromCode(readIntLE(bytes, slot + 8)) ?: return null,
            generation = readLongLE(bytes, slot),
            createdAtMillis = readLongLE(bytes, 16),
            payloadBytes = readLongLE(bytes, slot + 16),
            sampleFrames = readLongLE(bytes, slot + 24),
            sampleRate = readIntLE(bytes, 24),
            channelCount = readIntLE(bytes, 28),
            sampleFormat = sampleFormatFromCode(readIntLE(bytes, 32)) ?: return null,
            payloadChecksum = readIntLE(bytes, slot + 12),
            continuesPreviousChunk = readIntLE(bytes, 36) == CHUNK_CONTINUES_PREVIOUS,
        )
    }

    private fun writeIndexLocked() {
        if (!loaded && chunksDirectory.exists().not()) return
        val recordCount = chunks.size
        val indexBytes =
            INDEX_HEADER_BYTES.toLong() + recordCount.toLong() * INDEX_RECORD_BYTES.toLong() + INDEX_CRC_BYTES
        if (indexBytes > MAX_INDEX_BYTES) {
            throw IOException("Chunk index exceeds supported size: $indexBytes bytes")
        }
        val nextGeneration = if (indexGeneration == Long.MAX_VALUE) 1L else indexGeneration + 1L
        val target = if ((nextGeneration and 1L) == 0L) indexA else indexB
        publishAudioIndex(target, write = { output ->
            writeIndexBytesLocked(output, indexBytes.toInt(), recordCount, nextGeneration)
        })
        indexGeneration = nextGeneration
        captureGapIndexPending = false
    }

    private fun writeIndexBytesLocked(output: OutputStream, indexBytes: Int, recordCount: Int, generation: Long) {
        // The JNI transport uses one word for state/channel/format. Rust
        // expands each 40-byte input row in place before platform CRC and I/O.
        // publishAudioIndex consumes each block synchronously under the store monitor.
        // Borrow the completed retention read's scratch; never enlarge it for a checkpoint.
        val capacity = minOf(indexBytes, INDEX_WRITE_BLOCK_BYTES)
        val bytes = retentionReadBuffer?.takeIf { it.size in capacity..INDEX_WRITE_BLOCK_BYTES } ?: ByteArray(capacity)
        val packet = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val checksum = CRC32()
        val records = chunks.iterator()
        var first = 0
        do {
            val header = if (first == 0) INDEX_HEADER_BYTES else 0
            val rows = minOf(recordCount - first, (bytes.size - header - INDEX_CRC_BYTES) / INDEX_RECORD_BYTES)
            packet.clear()
            repeat(rows) {
                val r = records.next()
                val codes = r.state.code.toInt() or (r.channelCount shl 8) or (sampleFormatCode(r.sampleFormat) shl 16)
                packet.putInt(r.id.toInt()).putInt(codes)
                    .putLong(r.createdAtMillis).putLong(r.payloadBytes).putLong(r.sampleFrames)
                    .putInt(r.sampleRate).putInt(r.payloadChecksum)
            }
            val size = CaptureWriter.encodeIndex(bytes, first, recordCount, generation, nextChunkId.toInt())
            if (size != header + rows * INDEX_RECORD_BYTES) throw IOException("Unable to serialize chunk index")
            checksum.update(bytes, 0, size)
            first += rows
            if (first == recordCount) {
                writeIntLE(bytes, size, checksum.value.toInt())
                output.write(bytes, 0, size + INDEX_CRC_BYTES)
            } else {
                output.write(bytes, 0, size)
            }
        } while (first < recordCount)
    }

    private fun readIndex(file: File, supersedeGeneration: Long? = null): ByteArray? {
        val observation = observeStoragePath(file)
        when (observation.state) {
            StoragePathState.MISSING -> return null
            StoragePathState.UNAVAILABLE -> throw IOException("Unable to inspect chunk index: ${file.absolutePath}")
            StoragePathState.PRESENT -> if (!observation.isRegularFile) {
                throw IOException("Chunk index path is not a regular file: ${file.absolutePath}")
            }
        }
        val fileLength = try {
            Files.size(file.toPath())
        } catch (_: NoSuchFileException) {
            return null
        } catch (error: IOException) {
            throw IOException("Unable to read chunk index size: ${file.absolutePath}", error)
        } catch (error: SecurityException) {
            throw IOException("Unable to read chunk index size: ${file.absolutePath}", error)
        }
        if (
            fileLength < INDEX_HEADER_BYTES + INDEX_CRC_BYTES ||
            fileLength > MAX_INDEX_BYTES
        ) {
            return null
        }
        return try {
            FileInputStream(file).use { input ->
                CaptureWriter.readIndex(ChunkIndexInput(input, file.name), fileLength.toInt(), supersedeGeneration ?: -1L)
            }
        } catch (error: FileNotFoundException) {
            if (storagePathState(file) == StoragePathState.MISSING) return null
            throw IOException("Unable to read chunk index: ${file.absolutePath}", error)
        } catch (error: IOException) {
            throw IOException("Unable to read chunk index: ${file.absolutePath}", error)
        } catch (error: SecurityException) {
            throw IOException("Unable to read chunk index: ${file.absolutePath}", error)
        }
    }

    private fun retentionBufferFor(bytes: Long): ByteArray {
        val needed = bytes.coerceIn(CHUNK_HEADER_BYTES.toLong(), 64L * 1024).toInt()
        val current = retentionReadBuffer
        if (current != null && current.size >= needed) return current
        // Round up on growth so successively larger partial chunks cannot allocate on every read.
        return ByteArray(Integer.highestOneBit(needed - 1) * 2).also { retentionReadBuffer = it }
    }

    private fun crc32FilePayload(
        file: File,
        payloadOffsetBytes: Long,
        payloadBytes: Long,
        scratch: ByteArray,
    ): Int {
        val crc = CRC32()
        RandomAccessFile(file, "r").use { input ->
            input.seek(payloadOffsetBytes)
            var remaining = payloadBytes
            while (remaining > 0L) {
                val count = minOf(scratch.size.toLong(), remaining).toInt()
                input.readFully(scratch, 0, count)
                crc.update(scratch, 0, count)
                remaining -= count.toLong()
            }
        }
        return crc.value.toInt()
    }

    private fun ensureRetiredDirectoryDurableLocked() {
        if (ensureDirectoryEntryNoFollow(retiredDirectory)) rootDirectoryDurabilityPending = true
        retryRootDirectoryDurabilityLocked()
    }

    private fun ensureQuarantineDirectoryDurableLocked() {
        if (ensureDirectoryEntryNoFollow(quarantineDirectory)) rootDirectoryDurabilityPending = true
        retryRootDirectoryDurabilityLocked()
    }

    private fun retryRootDirectoryDurabilityLocked() {
        if (rootParentDirectoryDurabilityPending) {
            // Match admission's parent-alias resolution without following the managed root leaf.
            val parent = rootDirectory.absoluteFile.parentFile?.canonicalFile
                ?: throw IOException("Chunk storage root has no parent: ${rootDirectory.absolutePath}")
            forceDirectoryDurable(parent)
            rootParentDirectoryDurabilityPending = false
        }
        if (rootDirectoryDurabilityPending) {
            forceDirectoryDurable(rootDirectory)
            rootDirectoryDurabilityPending = false
        }
    }

    private fun forceDirectoryDurable(directory: File) {
        directorySync(directory)
    }

    companion object {
        private val SYNC_EXISTING = setOf(StandardOpenOption.WRITE)
        private const val WINDOW_LIVE = 0
        private const val WINDOW_NESTED = 1
        private const val WINDOW_FULL = 2
        private const val CATALOG_STATE = 6
        private const val WINDOW_ROWS = 32
        private const val WINDOW_STRIDE = 6
        private const val WINDOW_BEFORE = -1L
        private const val WINDOW_AFTER = -2L
        private const val RECOVERY_RETIREMENT_BATCH = 64
        private const val MAX_CACHED_CHUNK_HEADERS = 32_768
        private val chunkHeaderCacheLock = Any()
        private var chunkHeaderCacheEpoch = 0L
        private var chunkHeaderCache = emptyChunkHeaderCache()

        private fun emptyChunkHeaderCache() = LinkedHashMap<String, ChunkHeaderSnapshot>(256, 0.75f, true)

        // Derived startup cache only. Actual chunk owners, retained ranges and
        // retirement proofs do not depend on this map. Drop the table in one
        // step, including its path and header backing objects; a read that was
        // already in flight cannot repopulate the retired generation.
        // Post-recovery signals can overlap (last owner, unbind, input restart).
        // An empty generation needs no second trim. Memory pressure still fences
        // in-flight readers even when no header has reached the table yet.
        internal fun dropRecoveredHeaders() = synchronized(chunkHeaderCacheLock) {
            if (chunkHeaderCache.isNotEmpty()) trimChunkHeaderCache()
        }

        internal fun trimChunkHeaderCache() = synchronized(chunkHeaderCacheLock) {
            chunkHeaderCacheEpoch++
            if (chunkHeaderCache.isNotEmpty()) chunkHeaderCache = emptyChunkHeaderCache()
        }
        private const val CHUNK_HEADER_BYTES = 128
        private const val CHUNK_CONTINUES_PREVIOUS = 1
        private const val CHUNK_SLOT_BYTES = 40
        private const val CHUNK_PAYLOAD_BYTES = 1024 * 1024
        private const val MAX_CHANNEL_COUNT = 2
        private const val MAX_RETIREMENT_TOMBSTONE_BYTES = 256

        private const val INDEX_WRITE_BLOCK_BYTES = 64 * 1024
        private const val INDEX_HEADER_BYTES = 24
        private const val INDEX_RECORD_BYTES = 48
        private const val INDEX_CRC_BYTES = 4
        private const val MAX_INDEX_BYTES = 64L * 1024L * 1024L

        private fun sampleFormatCode(format: PcmSampleFormat): Int = format.storageCode.toInt()

        private fun sampleFormatFromCode(code: Int): PcmSampleFormat? = PcmSampleFormat.fromStorageCode(code)

        private fun safeAdd(a: Long, b: Long): Long {
            return if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
        }

        private fun readIntLE(bytes: ByteArray, offset: Int): Int {
            return (bytes[offset].toInt() and 0xff) or
                ((bytes[offset + 1].toInt() and 0xff) shl 8) or
                ((bytes[offset + 2].toInt() and 0xff) shl 16) or
                ((bytes[offset + 3].toInt() and 0xff) shl 24)
        }

        private fun writeIntLE(bytes: ByteArray, offset: Int, value: Int) {
            bytes[offset] = value.toByte()
            bytes[offset + 1] = (value ushr 8).toByte()
            bytes[offset + 2] = (value ushr 16).toByte()
            bytes[offset + 3] = (value ushr 24).toByte()
        }

        private fun readLongLE(bytes: ByteArray, offset: Int): Long {
            var value = 0L
            for (index in 0 until 8) {
                value = value or ((bytes[offset + index].toLong() and 0xffL) shl (index * 8))
            }
            return value
        }

        /** Atomic pair admission never waits under a store monitor or publishes a partial pair. */
        internal fun awaitDirectoryOwnership(stores: List<PersistentAudioChunkStore>, cancelled: () -> Boolean) {
            val registry = stores.firstOrNull()?.directoryOwnership ?: return
            require(stores.distinct().size == stores.size) { "Duplicate raw-buffer store" }
            require(stores.all { it.directoryOwnership === registry })
            val admission = DirectoryAdmission()
            val prepared = ArrayList<PersistentAudioChunkStore>(stores.size)
            var owners: List<Closeable> = emptyList()
            try {
                for (store in stores) synchronized(store) {
                    check(!store.closed && !store.loaded && store.directoryOwner == null && store.directoryAdmission == null)
                    store.directoryAdmission = admission
                    prepared += store
                }
                owners = registry.awaitAll(stores.map { it.rootDirectory }, cancelled)
                if (cancelled()) throw AudioStoreAdmissionCancelledException()
                stores.forEachIndexed { index, store ->
                    synchronized(store) {
                        check(!store.closed && store.directoryAdmission === admission)
                        store.directoryOwner = owners[index]
                    }
                }
                if (cancelled()) throw AudioStoreAdmissionCancelledException()
                // All tokens exist before any entrypoint can recover either directory.
                admission.ready = true
            } finally {
                prepared.forEachIndexed { index, store ->
                    synchronized(store) {
                        if (!admission.ready && store.directoryOwner === owners.getOrNull(index)) {
                            store.directoryOwner = null
                        }
                        if (store.directoryAdmission === admission) store.directoryAdmission = null
                    }
                }
                if (!admission.ready) owners.forEach(Closeable::close)
            }
        }

    }
}

internal fun publishRetirementTombstoneAtomically(
    temp: File,
    target: File,
    atomicMove: (File, File) -> Unit = { source, destination ->
        Files.move(
            source.toPath(),
            destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    },
) {
    try {
        atomicMove(temp, target)
    } catch (error: AtomicMoveNotSupportedException) {
        throw IOException("Atomic retirement-tombstone publication is unavailable", error)
    }
}
