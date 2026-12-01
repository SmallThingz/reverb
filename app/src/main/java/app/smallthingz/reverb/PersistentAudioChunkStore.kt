package app.smallthingz.reverb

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
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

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
    val nonNegative = requestedRetentionValue.coerceAtLeast(0L)
    if (retentionMode != RetentionMode.SIZE) return nonNegative
    if (frameBytes <= 0) return 0L
    return nonNegative - nonNegative % frameBytes.toLong()
}

internal fun oneShotWritableBytes(
    retentionMode: RetentionMode,
    retentionValue: Long,
    retainedPayloadBytes: Long,
    retainedDurationSeconds: Double,
    sampleRate: Int,
    frameBytes: Int,
): Long {
    if (retentionValue <= 0L || sampleRate <= 0 || frameBytes <= 0) return 0L
    val remaining = when (retentionMode) {
        RetentionMode.SIZE -> (retentionValue - retainedPayloadBytes).coerceAtLeast(0L)
        RetentionMode.TIME -> {
            val targetFrames = retentionValue.toDouble() * sampleRate.toDouble()
            val retainedFrames = retainedDurationSeconds.coerceAtLeast(0.0) * sampleRate.toDouble()
            val rawRemainingFrames = targetFrames - retainedFrames
            // Summing durations from chunks with different sample rates necessarily uses
            // floating point. Recover only the tiny error band around an integer frame;
            // the 0.25-frame cap prevents the tolerance from extending retention.
            val roundingTolerance = minOf(
                0.25,
                8.0 * (Math.ulp(targetFrames) + Math.ulp(retainedFrames)),
            )
            val remainingFrames = floor((rawRemainingFrames + roundingTolerance).coerceAtLeast(0.0)).toLong()
            if (remainingFrames > Long.MAX_VALUE / frameBytes.toLong()) Long.MAX_VALUE
            else remainingFrames * frameBytes.toLong()
        }
    }
    return remaining - remaining % frameBytes.toLong()
}

internal fun oneShotRetainedChunkBytes(
    retentionValue: Long,
    retainedBeforeChunk: Long,
    chunkPayloadBytes: Long,
    frameBytes: Int,
): Long {
    if (retentionValue <= retainedBeforeChunk || chunkPayloadBytes <= 0L || frameBytes <= 0) return 0L
    val available = minOf(retentionValue - retainedBeforeChunk, chunkPayloadBytes)
    return available - available % frameBytes.toLong()
}

internal fun loopingDropChunkBytesForSize(
    excessBytes: Long,
    chunkPayloadBytes: Long,
    frameBytes: Int,
): Long {
    if (excessBytes <= 0L || chunkPayloadBytes <= 0L || frameBytes <= 0) return 0L
    val frame = frameBytes.toLong()
    // Bound before rounding up. Rounding an unbounded Long.MAX_VALUE excess to a whole frame
    // can overflow the multiplication and turn a positive trim into a negative byte count.
    val wholeChunkBytes = chunkPayloadBytes - chunkPayloadBytes % frame
    if (wholeChunkBytes <= 0L) return 0L
    val boundedExcess = minOf(excessBytes, wholeChunkBytes)
    val dropFrames = (boundedExcess - 1L) / frame + 1L
    return dropFrames * frame
}

internal fun oneShotRetainedChunkBytesForTime(
    retentionSeconds: Long,
    retainedDurationBeforeChunk: Double,
    chunkSampleFrames: Long,
    sampleRate: Int,
    frameBytes: Int,
): Long {
    if (retentionSeconds <= 0L || chunkSampleFrames <= 0L || sampleRate <= 0 || frameBytes <= 0) return 0L
    val targetFrames = retentionSeconds.toDouble() * sampleRate.toDouble()
    val retainedFrames = retainedDurationBeforeChunk.coerceAtLeast(0.0) * sampleRate.toDouble()
    val rawRemainingFrames = targetFrames - retainedFrames
    if (rawRemainingFrames <= 0.0) return 0L
    val roundingTolerance = minOf(
        0.25,
        8.0 * (Math.ulp(targetFrames) + Math.ulp(retainedFrames)),
    )
    val keepFrames = floor(rawRemainingFrames + roundingTolerance).toLong()
        .coerceIn(0L, chunkSampleFrames)
    return keepFrames * frameBytes.toLong()
}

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
): Boolean = (looping.needsMore || oneShot.needsMore) &&
    (!looping.needsMore || (looping.blocked && !looping.progressed && looping.blockedOnLease)) &&
    (!oneShot.needsMore || (oneShot.blocked && !oneShot.progressed && oneShot.blockedOnLease))

/** Exact half-frame accounting when all nonempty runs share one source rate.
 * Mixed source rates retain a bounded Double fractional carry, not exact rational arithmetic. */
internal class TargetFrameAccumulator(private val targetSampleRate: Int) {
    init { require(targetSampleRate > 0) }

    private var wholeFrames = 0L
    private var activeSampleRate = 0
    private var activeRemainder = 0L
    private var earlierRateFraction = 0.0

    fun feed(sourceFrames: Long, sourceSampleRate: Int): Long {
        require(sourceFrames >= 0L)
        require(sourceSampleRate > 0)
        if (sourceFrames == 0L) return roundedBoundary()

        if (activeSampleRate != sourceSampleRate) {
            if (activeSampleRate != 0 && activeRemainder != 0L) {
                val fraction = earlierRateFraction +
                    activeRemainder.toDouble() / activeSampleRate.toDouble()
                val carry = fraction.toLong() // Nonnegative floor, at most two.
                wholeFrames = Math.addExact(wholeFrames, carry)
                earlierRateFraction = fraction - carry.toDouble()
            }
            activeSampleRate = sourceSampleRate
            activeRemainder = 0L
        }

        // Quotient/remainder prevents sourceFrames * targetSampleRate overflow.
        // The remainder product fits Long: both factors are positive Int bounds.
        val scaledRemainder = (sourceFrames % sourceSampleRate) * targetSampleRate
        val wholeDelta = Math.addExact(
            Math.multiplyExact(sourceFrames / sourceSampleRate, targetSampleRate.toLong()),
            scaledRemainder / sourceSampleRate
        )
        val remainderSum = activeRemainder + scaledRemainder % sourceSampleRate
        wholeFrames = Math.addExact(
            wholeFrames,
            Math.addExact(wholeDelta, remainderSum / sourceSampleRate)
        )
        activeRemainder = remainderSum % sourceSampleRate
        return roundedBoundary()
    }

    private fun roundedBoundary(): Long {
        val rounding = if (earlierRateFraction == 0.0) {
            // Includes empty input; activeSampleRate==0 must not round to one.
            if (activeSampleRate != 0 && activeRemainder * 2L >= activeSampleRate) 1L else 0L
        } else {
            (earlierRateFraction + activeRemainder.toDouble() / activeSampleRate).roundToLong()
        }
        return Math.addExact(wholeFrames, rounding)
    }
}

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
    private var activePayloadCrc = CRC32()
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

        val validFormat = requestedSampleRate > 0 && requestedChannelCount in 1..MAX_CHANNEL_COUNT
        val normalizedSampleRate = if (validFormat) requestedSampleRate else 0
        val normalizedChannelCount = if (validFormat) requestedChannelCount else 0
        val normalizedFrameBytes = if (validFormat) {
            normalizedChannelCount * sampleFormat.bytesPerSample
        } else {
            0
        }
        val normalizedRetention = normalizeRetentionValue(
            requestedRetentionMode,
            requestedRetentionValue,
            normalizedFrameBytes,
        )
        val formatChanged =
            configuredSampleRate != normalizedSampleRate ||
                configuredChannelCount != normalizedChannelCount ||
                configuredSampleFormat != sampleFormat

        var finalizedForConfiguration = false
        if (formatChanged || normalizedRetention == 0L) {
            finalizedForConfiguration = activeRecord != null
            finalizeActiveLocked()
        }

        retentionMode = requestedRetentionMode
        retentionValue = normalizedRetention
        deferredRetentionCleanup = deferRetentionCleanup
        configuredSampleRate = normalizedSampleRate
        configuredChannelCount = normalizedChannelCount
        configuredSampleFormat = sampleFormat

        if (overwriteOldest && activeRecord != null && retentionExceededLocked()) {
            finalizeActiveLocked()
            finalizedForConfiguration = true
        }
        val cleaned = when {
            normalizedRetention == 0L -> {
                // Retention zero means this capture buffer is disabled, not cleared. History
                // remains exportable until an explicit Clear or a later non-zero shrink.
                pendingOneShotRetentionTruncation = false
                pendingLoopingRetentionTruncation = false
                false
            }
            deferRetentionCleanup -> {
                markRetentionMaintenancePendingLocked()
                false
            }
            overwriteOldest -> cleanupRetentionLocked(exactBoundary = true)
            else -> truncateOneShotRetentionLocked()
        }
        // The index stores chunk geometry, not capture settings. Loading already checkpointed
        // recovery; changing an idle format or leaving a buffer Off does not change that index.
        if (cleaned || finalizedForConfiguration) {
            writeIndexLocked()
        }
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
    @Synchronized
    fun appendCapturedAt(
        array: ByteArray,
        offset: Int,
        count: Int,
        startedAtMillis: Long?,
        chunkStartMillisAtFrame: ((Int) -> Long)? = null,
    ): Int {
        require(startedAtMillis == null || startedAtMillis >= 0)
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
                val storeAvailable = writableBytesLocked(frameBytes)
                if (storeAvailable <= 0L) break

                var record = activeRecord
                if (record == null) {
                    val firstFrame = (sourceOffset - offset) / frameBytes
                    val chunkStartMillis = chunkStartMillisAtFrame?.invoke(firstFrame)?.also {
                        require(it >= 0L) { "Recording timestamp must be non-negative" }
                    } ?: startedAtMillis?.let {
                        recordingTimestampWithOffset(it, firstFrame * 1000L / configuredSampleRate)
                    }
                    record = createActiveChunkLocked(chunkStartMillis)
                    if (record == null) break
                }

                val limit = chunkPayloadLimitLocked(frameBytes)
                if (limit <= 0L) break
                val available = limit - record.payloadBytes
                if (available <= 0L) {
                    finalizeActiveLocked(continuingCapture = true)
                    cleanupRetentionAfterCaptureLocked()
                    continue
                }

                val writeCount = minOf(remaining.toLong(), available, storeAvailable).toInt()
                val alignedWriteCount = writeCount - writeCount % frameBytes
                if (alignedWriteCount <= 0) {
                    finalizeActiveLocked(continuingCapture = true)
                    cleanupRetentionAfterCaptureLocked()
                    continue
                }

                val access = requireNotNull(activeAccess)
                val writeStart = record.payloadOffsetBytes + record.payloadBytes
                val physicalLength = access.length()
                if (physicalLength != writeStart) {
                    throw markActiveAppendBoundaryFailureLocked(
                        IOException(
                            "Active chunk length no longer matches tracked payload: " +
                                "expected=$writeStart actual=$physicalLength",
                        ),
                    )
                }
                access.seek(writeStart)
                try {
                    access.write(array, sourceOffset, alignedWriteCount)
                } catch (error: IOException) {
                    recoverPartialAppendAfterFailureLocked(
                        record = record,
                        access = access,
                        array = array,
                        sourceOffset = sourceOffset,
                        requestedBytes = alignedWriteCount,
                        frameBytes = frameBytes,
                    )?.let { recoveryError ->
                        if (recoveryError !== error) error.addSuppressed(recoveryError)
                    }
                    throw error
                }
                commitAppendedFramesLocked(
                    record = record,
                    array = array,
                    sourceOffset = sourceOffset,
                    count = alignedWriteCount,
                    frameBytes = frameBytes,
                )

                sourceOffset += alignedWriteCount
                remaining -= alignedWriteCount

                // Finalize a full replacement before evicting anything it displaced. For a
                // partial active chunk, force its payload durable before retiring an older
                // chunk so sudden power loss cannot lose both the old and replacement audio.
                if (record.payloadBytes >= limit) {
                    finalizeActiveLocked(continuingCapture = true)
                }
                if (overwriteOldest) {
                    cleanupRetentionAfterCaptureLocked()
                }
            }
        } catch (error: Exception) {
            pendingCaptureContinuationId = null
            throw error
        }
        return count - remaining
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
        val observedEnd = try {
            access.filePointer
        } catch (error: Exception) {
            return markActiveAppendBoundaryFailureLocked(
                IOException("Unable to inspect active chunk after failed append", error),
            )
        }
        val observedBytes = observedEnd - writeStart
        if (observedBytes !in 0L..requestedBytes.toLong()) {
            return markActiveAppendBoundaryFailureLocked(
                IOException(
                    "Active chunk position is outside failed append bounds: " +
                        "start=$writeStart end=$observedEnd requested=$requestedBytes",
                ),
            )
        }

        val completeBytes = observedBytes - observedBytes % frameBytes.toLong()
        if (completeBytes > 0L) {
            commitAppendedFramesLocked(
                record = record,
                array = array,
                sourceOffset = sourceOffset,
                count = completeBytes.toInt(),
                frameBytes = frameBytes,
            )
        }

        val accountedEnd = writeStart + completeBytes
        if (observedEnd != accountedEnd) {
            try {
                // Preserve even an undecodable torn frame before trimming it, matching crash
                // recovery's no-silent-destruction rule. Chunks are capped at 1 MiB.
                preserveTornFrameLocked(record.file, access, accountedEnd, observedEnd, frameBytes, "partial-append")
            } catch (error: Exception) {
                return markActiveAppendBoundaryFailureLocked(
                    IOException("Unable to preserve torn partial append", error),
                )
            }
        }

        return try {
            requireUnpinnedMutationLocked(record.file)
            access.setLength(accountedEnd)
            access.seek(accountedEnd)
            val restoredLength = access.length()
            val restoredPosition = access.filePointer
            if (restoredLength != accountedEnd || restoredPosition != accountedEnd) {
                throw IOException(
                    "Unable to restore active chunk append boundary: " +
                        "expected=$accountedEnd length=$restoredLength position=$restoredPosition",
                )
            }
            null
        } catch (error: Exception) {
            markActiveAppendBoundaryFailureLocked(
                IOException("Unable to restore active chunk after failed append", error),
            )
        }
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
        return writableBytesLocked(frameBytes) < frameBytes.toLong()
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
        val requestedStartFrame = floor(start * frameRate).toLong()
        val requestedEndFrame = if (end == totalDuration) timelineFrames else ceil(end * frameRate).toLong()
        val segments = ArrayList<Segment>()
        var cursor = 0.0
        var cursorFrames = 0L
        var startedAtMillis = 0L
        var endedAtMillis = 0L
        var leaseDuration = 0.0
        var leaseFrames = 0L
        val preceding = ArrayDeque<ChunkRecord>()
        val following = ArrayList<ChunkRecord>()
        var precedingFrames = 0L
        var followingFrames = 0L

        for (record in chunks) {
            if (record.sampleFrames <= 0L || record.sampleRate <= 0) continue
            val chunkDuration = record.sampleFrames.toDouble() / record.sampleRate.toDouble()
            val chunkStartFrame = cursorFrames
            val chunkStart = if (frameRate > 0) cursorFrames.toDouble() / frameRate else cursor
            if (frameRate > 0) cursorFrames += record.sampleFrames
            val chunkEnd = if (frameRate > 0) cursorFrames.toDouble() / frameRate else cursor + chunkDuration
            cursor = chunkEnd
            if (if (frameRate > 0) requestedEndFrame <= chunkStartFrame else end <= chunkStart) {
                following += record
                followingFrames += record.sampleFrames
                if (followingFrames >= PCM_MAX_FILTER_RADIUS.toLong()) break
                continue
            }
            if (if (frameRate > 0) requestedStartFrame >= cursorFrames else start >= chunkEnd) {
                preceding.addLast(record)
                precedingFrames += record.sampleFrames
                while (precedingFrames - preceding.peekFirst().sampleFrames >= PCM_MAX_FILTER_RADIUS.toLong()) {
                    precedingFrames -= preceding.removeFirst().sampleFrames
                }
                continue
            }

            val overlapStart = maxOf(start, chunkStart)
            val overlapEnd = minOf(end, chunkEnd)
            val localStartSeconds = overlapStart - chunkStart
            val localEndSeconds = overlapEnd - chunkStart
            val startFrame = (if (frameRate > 0) requestedStartFrame - chunkStartFrame
                else floor(localStartSeconds * record.sampleRate).toLong())
                .coerceIn(0L, record.sampleFrames)
            val endFrame = (if (frameRate > 0) requestedEndFrame - chunkStartFrame
                else ceil(localEndSeconds * record.sampleRate).toLong())
                .coerceIn(startFrame, record.sampleFrames)
            val frameCount = endFrame - startFrame
            if (frameCount <= 0L) continue

            acquireRecordLocked(record)
            val selectedSegmentDuration = frameCount.toDouble() / record.sampleRate.toDouble()
            segments += Segment(
                record = record,
                startFrame = startFrame,
                frameCount = frameCount,
                payloadOffsetBytes = record.payloadOffsetBytes,
                payloadBytesAtAcquire = record.payloadBytes,
                payloadChecksumAtAcquire = record.payloadChecksum,
                timelineStartSeconds = leaseDuration,
                timelineEndSeconds = if (frameRate > 0) (leaseFrames + frameCount).toDouble() / frameRate
                    else leaseDuration + selectedSegmentDuration,
                timelineStartFrame = if (frameRate > 0) leaseFrames else -1L,
            )
            if (segments.size == 1) {
                startedAtMillis = safeAdd(
                    record.createdAtMillis, startFrame * 1000L / record.sampleRate.coerceAtLeast(1),
                )
            }
            endedAtMillis = safeAdd(
                record.createdAtMillis, endFrame * 1000L / record.sampleRate.coerceAtLeast(1),
            )
            if (frameRate > 0) leaseFrames += frameCount
            leaseDuration = if (frameRate > 0) leaseFrames.toDouble() / frameRate
                else leaseDuration + selectedSegmentDuration
        }

        if (segments.isEmpty()) return null
        return acquireRangeLeaseLocked(
            segments = segments,
            startedAtMillis = startedAtMillis,
            endedAtMillis = endedAtMillis,
            durationSeconds = leaseDuration,
            leadingCandidates = preceding.descendingIterator().asSequence().map(::snapshotFullSegment).iterator(),
            trailingCandidates = following.asSequence().map(::snapshotFullSegment).iterator(),
        )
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
        try {
            leading = acquireOuterContextLocked(segments.first(), true, leadingCandidates)
            trailing = acquireOuterContextLocked(segments.last(), false, trailingCandidates)
            return RangeLease(this, segments, startedAtMillis, endedAtMillis, durationSeconds, leading, trailing)
        } catch (failure: Throwable) {
            releaseFailedAcquisitionLocked(segments, failure)
            releaseFailedAcquisitionLocked(leading, failure)
            releaseFailedAcquisitionLocked(trailing, failure)
            throw failure
        }
    }

    private fun releaseFailedAcquisitionLocked(segments: List<Segment>, failure: Throwable) {
        for (segment in segments) {
            try { releaseRecordLocked(segment.record) }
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
        val snapshot = synchronized(this) {
            if (closed) return 0L
            ensureLoadedLocked()
            activeAppendBoundaryFailure?.let { failure ->
                throw IOException("Cannot sync active chunk with an uncertain append boundary", failure)
            }
            // Gap chunks already have forced FINALIZED headers. The index orders
            // chunk files on restart, and does not certify any active payload bytes.
            if (captureGapIndexPending) writeIndexLocked()
            val record = activeRecord ?: return 0L
            if (record.payloadBytes <= activeDurablePayloadBytes) return 0L
            ActivePayloadSyncSnapshot(
                identity = RetiredChunkIdentity(
                    id = record.id,
                    createdAtMillis = record.createdAtMillis,
                    sampleRate = record.sampleRate,
                    channelCount = record.channelCount,
                    sampleFormat = record.sampleFormat,
                ),
                file = record.file,
                payloadBytes = record.payloadBytes,
            )
        }

        try {
            // WRITE without CREATE cannot resurrect a chunk that was finalized and
            // retired after the snapshot, while force(true) flushes its file data/metadata.
            FileChannel.open(snapshot.file.toPath(), StandardOpenOption.WRITE).use { channel ->
                channel.force(true)
            }
        } catch (error: NoSuchFileException) {
            synchronized(this) {
                // Only a superseded snapshot can disappear through retirement. A missing
                // still-current active chunk is storage loss, not a completed sync.
                val record = activeRecord
                if (record != null && snapshot.identity.matches(record)) throw error
            }
            return 0L
        }

        synchronized(this) {
            val record = activeRecord
            if (record != null && snapshot.identity.matches(record)) {
                activeDurablePayloadBytes = maxOf(
                    activeDurablePayloadBytes,
                    minOf(snapshot.payloadBytes, record.payloadBytes),
                )
            }
        }
        return snapshot.payloadBytes
    }

    @Synchronized
    fun checkpoint() {
        ensureLoadedLocked()
        writeActiveHeaderLocked()
        retryRetiredDeletesLocked()
        retryRetirementTombstoneRemovalDurabilityLocked()
        writeIndexLocked()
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
        if (deferredRetentionCleanup) {
            // Pinned retirements must not starve unrelated cleanup or visible retention.
            val iterator = eligibleRetiredById.values.iterator()
            var eligible: ChunkRecord? = null
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                if (!durableSaveProtectsLocked(candidate.file)) {
                    eligible = candidate
                    break
                }
                iterator.remove()
                durablePinBlockedRetiredIds += candidate.id
            }
            eligible?.let { record ->
                val progressed = tryDeleteRetiredRecordLocked(record, failOnCleanupError = true)
                return RetentionMaintenanceStep(progressed, retentionMaintenanceNeededLocked(), !progressed)
            }
        }
        if (!retentionMaintenanceNeededLocked()) {
            pendingOneShotRetentionTruncation = false
            pendingLoopingRetentionTruncation = false
            return RetentionMaintenanceStep(progressed = false, needsMore = false, blocked = false)
        }

        val outcome = if (overwriteOldest) {
            cleanupLoopingRetentionStepLocked()
        } else {
            truncateOneShotRetentionStepLocked()
        }
        val progressed = outcome == RetentionStepOutcome.PROGRESSED
        val needsMore = retentionMaintenanceNeededLocked()
        if (needsMore) {
            markRetentionMaintenancePendingLocked()
        } else {
            pendingOneShotRetentionTruncation = false
            pendingLoopingRetentionTruncation = false
            if (progressed) writeIndexLocked()
        }
        return RetentionMaintenanceStep(
            progressed = progressed,
            needsMore = needsMore,
            blocked = needsMore && !progressed,
            blockedOnLease = needsMore && outcome == RetentionStepOutcome.LEASE_BLOCKED,
        )
    }

    @Synchronized
    fun clear() {
        pendingCaptureContinuationId = null
        ensureLoadedLocked()
        while (chunks.isNotEmpty()) {
            removeFirstChunkAndRetireLocked()
        }
        finishClearStateLocked()
        writeIndexLocked()
    }

    @Synchronized
    fun clearOneChunk(): ClearStep {
        pendingCaptureContinuationId = null
        ensureLoadedLocked()
        if (chunks.isEmpty()) {
            finishClearStateLocked()
            return ClearStep(0L, 0L, 0, complete = true)
        }
        val beforeBytes = retainedPayloadBytes
        removeFirstChunkAndRetireLocked()
        val complete = chunks.isEmpty()
        if (complete) {
            finishClearStateLocked()
            writeIndexLocked()
        }
        return ClearStep(
            removedPayloadBytes = (beforeBytes - retainedPayloadBytes).coerceAtLeast(0L),
            remainingPayloadBytes = retainedPayloadBytes,
            remainingChunkCount = chunks.size,
            complete = complete,
        )
    }

    private fun finishClearStateLocked() {
        pendingOneShotRetentionTruncation = false
        pendingLoopingRetentionTruncation = false
        lastWriteAtMillis = 0L
    }

    @Synchronized
    override fun close() {
        pendingCaptureContinuationId = null
        if (closed) return
        try {
            terminalStorageFailure?.let { terminal ->
                closeActiveAccessLocked()?.let { closeError ->
                    if (closeError !== terminal) terminal.addSuppressed(closeError)
                }
                closed = true
                throw terminal
            }
            var failure: Exception? = null
            fun recordFailure(error: Exception) {
                val previous = failure
                if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
            }
            try {
                retryRecoveryPreservationCommitLocked()
            } catch (error: Exception) {
                recordFailure(error)
            }
            if (loaded) {
                try {
                    writeActiveHeaderLocked()
                } catch (error: Exception) {
                    recordFailure(error)
                }
                try {
                    retryRetiredDeletesLocked(force = true)
                } catch (error: Exception) {
                    recordFailure(error)
                }
                try {
                    retryRetirementTombstoneRemovalDurabilityLocked(force = true)
                } catch (error: Exception) {
                    recordFailure(error)
                }
                try {
                    writeIndexLocked()
                } catch (error: Exception) {
                    recordFailure(error)
                }
                closeActiveAccessLocked()?.let(::recordFailure)
            }
            closed = true
            failure?.let { throw it }
        } finally {
            releaseDirectoryAfterTerminalLocked()
        }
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
                val selected = ArrayList<Segment>()
                var selectedStartedAtMillis = 0L
                var selectedEndedAtMillis = 0L
                var selectedDuration = 0.0
                var selectedFrames = 0L
                val frameRate = if (segments.first().timelineStartFrame >= 0L) segments.first().record.sampleRate else 0
                val requestedStartFrame = floor(start * frameRate).toLong()
                val requestedEndFrame = if (end == durationSeconds && frameRate > 0)
                    segments.last().timelineStartFrame + segments.last().frameCount
                    else ceil(end * frameRate).toLong()
                var firstSelectedIndex = -1
                var lastSelectedIndex = -1
                // On a frame clock, lookup and rounding share the same integer axis.
                for (index in segmentIndexAt(start, if (frameRate > 0) requestedStartFrame else null)..segments.lastIndex) {
                    val segment = segments[index]
                    val rate = segment.record.sampleRate
                    if (rate <= 0 || segment.frameCount <= 0L) continue
                    val segmentStart = segment.timelineStartSeconds
                    val segmentEnd = segment.timelineEndSeconds
                    val prefix = segment.timelineStartFrame
                    if (if (prefix >= 0L) requestedEndFrame <= prefix else end <= segmentStart) break
                    if (if (prefix >= 0L) requestedStartFrame >= prefix + segment.frameCount else start >= segmentEnd) continue

                    val localStart = maxOf(start, segmentStart) - segmentStart
                    val localEnd = minOf(end, segmentEnd) - segmentStart
                    val firstFrame = (if (prefix >= 0L) requestedStartFrame - prefix else floor(localStart * rate).toLong())
                        .coerceIn(0L, segment.frameCount)
                    val lastFrame = (if (prefix >= 0L) requestedEndFrame - prefix else ceil(localEnd * rate).toLong())
                        .coerceIn(firstFrame, segment.frameCount)
                    val childFrames = lastFrame - firstFrame
                    if (childFrames <= 0L) continue

                    acquireRecordLocked(segment.record)
                    if (firstSelectedIndex < 0) firstSelectedIndex = index
                    lastSelectedIndex = index
                    val absoluteStartFrame = segment.startFrame + firstFrame
                    val childDuration = childFrames.toDouble() / rate.toDouble()
                    selected += segment.copy(
                        startFrame = absoluteStartFrame,
                        frameCount = childFrames,
                        timelineStartSeconds = selectedDuration,
                        timelineEndSeconds = if (frameRate > 0) (selectedFrames + childFrames).toDouble() / frameRate
                            else selectedDuration + childDuration,
                        timelineStartFrame = if (frameRate > 0) selectedFrames else -1L,
                    )
                    if (selected.size == 1) {
                        selectedStartedAtMillis = safeAdd(
                            segment.record.createdAtMillis, absoluteStartFrame * 1000L / rate,
                        )
                    }
                    selectedEndedAtMillis = safeAdd(
                        segment.record.createdAtMillis, (absoluteStartFrame + childFrames) * 1000L / rate,
                    )
                    if (frameRate > 0) selectedFrames += childFrames
                    selectedDuration = if (frameRate > 0) selectedFrames.toDouble() / frameRate
                        else selectedDuration + childDuration
                }
                if (selected.isEmpty()) return null
                return acquireRangeLeaseLocked(
                    segments = selected,
                    startedAtMillis = selectedStartedAtMillis,
                    endedAtMillis = selectedEndedAtMillis,
                    durationSeconds = selectedDuration,
                    leadingCandidates = sequence {
                        for (index in firstSelectedIndex - 1 downTo 0) yield(segments[index])
                        for (index in leadingContext.lastIndex downTo 0) yield(leadingContext[index])
                    }.iterator(),
                    trailingCandidates = sequence {
                        for (index in lastSelectedIndex + 1..segments.lastIndex) yield(segments[index])
                        yieldAll(trailingContext)
                    }.iterator(),
                )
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
            onBucket: (bucketIndex: Int, magnitude: Float) -> Boolean,
        ): FloatArray {
            check(!closedLease) { "RangeLease is closed" }
            val buckets = bucketCount.coerceIn(16, 512)
            val probes = probesPerBucket.coerceIn(1, 16)
            val frames = framesPerProbe.coerceIn(1, 64)
            val envelope = FloatArray(buckets)
            if (durationSeconds <= 0.0 || segments.isEmpty()) return envelope

            val scratch = ByteArray(frames * MAX_CHANNEL_COUNT * PcmSampleFormat.PCM_FLOAT.bytesPerSample)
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
                        access.readFully(scratch, 0, readBytes)
                        var offset = 0
                        repeat(readFrames) {
                            repeat(record.channelCount) {
                                peak = maxOf(peak, waveformSampleMagnitude(scratch, offset, record.sampleFormat))
                                offset += record.sampleFormat.bytesPerSample
                            }
                        }
                    }
                    val value = peak.coerceIn(0f, 1f)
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

    private data class RetiredChunkIdentity(
        val id: UInt,
        val createdAtMillis: Long,
        val sampleRate: Int,
        val channelCount: Int,
        val sampleFormat: PcmSampleFormat,
        val payloadBytes: Long? = null,
        val sampleFrames: Long? = null,
        val payloadChecksum: Int? = null,
        val headerGeneration: Long? = null,
        val fileIdentity: String? = null,
    ) {
        fun matches(record: ChunkRecord): Boolean =
            id == record.id &&
                createdAtMillis == record.createdAtMillis &&
                sampleRate == record.sampleRate &&
                channelCount == record.channelCount &&
                sampleFormat == record.sampleFormat &&
                (payloadBytes == null || payloadBytes == record.payloadBytes) &&
                (sampleFrames == null || sampleFrames == record.sampleFrames) &&
                (payloadChecksum == null || payloadChecksum == record.payloadChecksum) &&
                (headerGeneration == null || headerGeneration == record.headerGeneration)
    }

    private data class LoadedIndex(
        val generation: Long,
        val nextChunkId: UInt,
        val records: List<IndexRecord>,
    )

    private data class IndexRecord(
        val id: UInt,
        val state: ChunkState,
        val createdAtMillis: Long,
        val payloadBytes: Long,
        val sampleFrames: Long,
        val sampleRate: Int,
        val channelCount: Int,
        val sampleFormat: PcmSampleFormat,
        val payloadChecksum: Int,
    )

    private data class ParsedHeader(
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
        val payloadOffsetBytes: Long,
        val continuesPreviousChunk: Boolean,
    )

    private data class ParsedMutableSlot(
        val generation: Long,
        val state: ChunkState,
        val payloadChecksum: Int,
        val payloadBytes: Long,
        val sampleFrames: Long,
    )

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
        val secondIndex = readIndex(indexB)
        val restoredIndex = listOfNotNull(firstIndex, secondIndex).maxByOrNull { it.generation }
        recoveredTornBatches = DurablePcmPins.recoverTornBatches(rootDirectory)
        val retirementTombstones = readRetirementTombstonesLocked()
        // Cleanup can consume the marker before index reconciliation.
        val explainedMissingIds = retirementTombstones.keys.toMutableSet()
        val scanned = scanChunkFilesLocked(retirementTombstones, explainedMissingIds)
        cleanupAbsentRetirementTombstonesLocked(retirementTombstones)

        if (restoredIndex != null) {
            restoreFromIndexLocked(restoredIndex, scanned, explainedMissingIds)
        } else {
            restoreWithoutIndexLocked(scanned.values.toList())
        }

        // Deferred recovery still owns these IDs even though they are not live audio.
        // A lost/stale index must not restart allocation on an abandoned lease's ID and
        // block fresh capture until cleanup finishes. Preserve the modulo sequence while
        // advancing only past the recovered, journal-owned retirement tail.
        var furthestRetired = -1L
        for (id in retiredById.keys) {
            val distance = unsignedDistance(nextChunkId, id)
            if (distance < UINT32_HALF_RANGE && distance > furthestRetired) furthestRetired = distance
        }
        if (furthestRetired >= 0L) nextChunkId += (furthestRetired + 1L).toUInt()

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
        val body = buildString {
            append("v3|")
            append(record.id).append('|')
            append(record.createdAtMillis).append('|')
            append(record.sampleRate).append('|')
            append(record.channelCount).append('|')
            append(record.sampleFormat.storageCode.toInt()).append('|')
            append(record.payloadBytes).append('|').append(record.sampleFrames).append('|')
            append(record.payloadChecksum).append('|').append(record.headerGeneration).append('|')
            append(Base64.getUrlEncoder().withoutPadding().encodeToString(identity.toByteArray(Charsets.UTF_8)))
        }
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val payload = "$body|${CRC32().apply { update(bodyBytes) }.value}".toByteArray(Charsets.UTF_8)
        if (payload.size > MAX_RETIREMENT_TOMBSTONE_BYTES) throw IOException("Retirement identity exceeds wire bound")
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
            val identity = parseRetirementTombstone(raw)
            result[filenameId] = identity?.takeIf { it.id == filenameId }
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

    private fun parseRetirementTombstone(raw: String): RetiredChunkIdentity? {
        val parts = raw.trim().split('|')
        val v3 = parts.firstOrNull() == "v3"
        if (parts.size != if (v3) 12 else 6) return null
        val id = parts[1].toUIntOrNull() ?: return null
        val createdAtMillis = parts[2].toLongOrNull() ?: return null
        val sampleRate = parts[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val channelCount = parts[4].toIntOrNull()?.takeIf { it in 1..MAX_CHANNEL_COUNT } ?: return null
        val sampleFormat = retirementSampleFormatFromWire(parts[0], parts[5]) ?: return null
        if (v3) {
            val body = raw.trim().substringBeforeLast('|').toByteArray(Charsets.UTF_8)
            if (parts[11].toLongOrNull() != CRC32().apply { update(body) }.value) return null
            val payloadBytes = parts[6].toLongOrNull()?.takeIf { it in 0L..CHUNK_PAYLOAD_BYTES.toLong() } ?: return null
            val frames = parts[7].toLongOrNull()?.takeIf { it >= 0L } ?: return null
            val frameBytes = channelCount * sampleFormat.bytesPerSample
            if (payloadBytes % frameBytes != 0L || frames != payloadBytes / frameBytes) return null
            val checksum = parts[8].toIntOrNull() ?: return null
            val generation = parts[9].toLongOrNull()?.takeIf { it > 0L } ?: return null
            val identity = runCatching { String(Base64.getUrlDecoder().decode(parts[10]), Charsets.UTF_8) }
                .getOrNull()?.takeIf { sameFileObjectAcrossRename(it, it) } ?: return null
            return RetiredChunkIdentity(id, createdAtMillis, sampleRate, channelCount, sampleFormat,
                payloadBytes, frames, checksum, generation, identity)
        }
        return RetiredChunkIdentity(id, createdAtMillis, sampleRate, channelCount, sampleFormat)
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

    private fun readStartupChunk(file: File): StartupChunkRead? {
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
        val id = file.name.toUIntOrNull()?.takeIf { file.name == it.toString() }
        return StartupChunkRead(file, id, if (id == null) null else
            readChunkHeaderSnapshot(file, allowCached = true, observedStat = native))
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
        forEachOrderedStartupRead(files, parallelism, read = ::readStartupChunk) { startup ->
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
                    readChunkRecord(file, id, startup.header.takeIf { it.header.state == ChunkState.FINALIZED })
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
        val identity = retirement.fileIdentity ?: return false // Legacy markers have no claim-object authority.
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
        if (!finishRetiredDeletionClaimLocked(record, PendingRetiredDeletionClaim(file, verifiedIdentity))) {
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

    private fun restoreFromIndexLocked(
        index: LoadedIndex,
        scanned: MutableMap<UInt, ChunkRecord>,
        explainedMissingIds: Set<UInt>,
    ) {
        for (indexed in index.records) {
            val record = scanned[indexed.id] ?: continue
            if (!indexRecordMatchesChunk(indexed, record)) {
                restoreWithoutIndexLocked(scanned.values.toList())
                return
            }
        }

        // A late preservation failure must leave live bookkeeping unpublished. The same store
        // can retry loading after I/O recovers; already preserved files stay on disk independently.
        val restored = ArrayList<ChunkRecord>()
        var restoredNextChunkId = index.nextChunkId
        var pendingMissing = 0
        var interiorMissing = 0
        for (indexed in index.records) {
            val record = scanned.remove(indexed.id)
            if (record == null) {
                if (restored.isNotEmpty() && indexed.id !in explainedMissingIds) pendingMissing++
                continue
            }
            // Only another matching indexed row closes the gap. An orphan tail cannot.
            interiorMissing += pendingMissing
            pendingMissing = 0
            restored += record
        }

        val orphanTail = scanned.values
            .mapNotNull { record ->
                val distance = unsignedDistance(restoredNextChunkId, record.id)
                if (distance < UINT32_HALF_RANGE) distance to record else null
            }
            .sortedBy { it.first }
        if (orphanTail.isNotEmpty()) {
            for ((_, orphan) in orphanTail) {
                scanned.remove(orphan.id)
                restored += orphan
            }
            val furthestDistance = orphanTail.last().first
            restoredNextChunkId += (furthestDistance + 1L).toUInt()
        }

        // The index says these chunks are no longer in the live timeline, but a crash can
        // make that metadata newer than the user's last recoverable audio. Preserve rather
        // than delete; intentional retention cleanup only destroys chunks while the store is live.
        for (stale in scanned.values) {
            preserveUnrecognizedChunkLocked(stale.file, "stale-index")
            onUnexpectedRecovery("Recovered index-excluded audio chunk ${stale.id}")
        }

        if (interiorMissing > 0) {
            onUnexpectedRecovery("Missing indexed audio chunks between recovered chunks: $interiorMissing")
        }

        // Preservation is complete before publishing the timeline and its counters.
        indexGeneration = index.generation
        nextChunkId = restoredNextChunkId
        restored.forEach(::addChunkLastLocked)
    }

    private fun restoreWithoutIndexLocked(records: List<ChunkRecord>) {
        indexGeneration = 0L
        if (records.isEmpty()) {
            nextChunkId = 0u
            return
        }
        val ordered = orderModuloUInt32(records)
        for (record in ordered) addChunkLastLocked(record)
        nextChunkId = ordered.last().id + 1u
    }

    private fun orderModuloUInt32(records: List<ChunkRecord>): List<ChunkRecord> {
        if (records.size <= 1) return records
        val sorted = records.sortedBy { it.id.toLong() }
        var largestGap = -1L
        var startIndex = 0
        for (index in sorted.indices) {
            val current = sorted[index].id
            val next = sorted[(index + 1) % sorted.size].id
            val gap = unsignedDistance(current, next)
            if (gap > largestGap) {
                largestGap = gap
                startIndex = (index + 1) % sorted.size
            }
        }
        return List(sorted.size) { offset -> sorted[(startIndex + offset) % sorted.size] }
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
        val diskHeader = prefetchedFinalizedHeader ?: readChunkHeaderSnapshot(file, allowCached = true) ?: return null
        val header = diskHeader.header
        if (header.id != filenameId) return null
        if (header.sampleRate <= 0 || header.channelCount !in 1..MAX_CHANNEL_COUNT) return null
        val frameBytesLong = header.channelCount.toLong() * header.sampleFormat.bytesPerSample.toLong()
        if (frameBytesLong <= 0L || frameBytesLong > Int.MAX_VALUE.toLong()) return null
        val frameBytes = frameBytesLong.toInt()

        val actualPayload = (diskHeader.length - header.payloadOffsetBytes).coerceAtLeast(0L)
        if (actualPayload > CHUNK_PAYLOAD_BYTES.toLong()) return null
        val alignedActualPayload = actualPayload - actualPayload % frameBytes.toLong()
        if (alignedActualPayload <= 0L) {
            // No complete frame can be recovered, but preserve the bytes for forensic/future
            // recovery instead of silently deleting a crash-torn write.
            return null
        }

        val sampleFrames = alignedActualPayload / frameBytes
        val checksum = if (header.state == ChunkState.FINALIZED) {
            if (
                actualPayload != alignedActualPayload ||
                header.payloadBytes != actualPayload ||
                header.sampleFrames != sampleFrames
            ) {
                return null
            }
            header.payloadChecksum
        } else {
            // ACTIVE metadata can lag the payload after a crash, but the latest valid mutable
            // slot describes a prefix that already crossed a successful fsync. Never bless that
            // known-durable prefix again from whatever bytes happen to occupy the file now: prove
            // its geometry/checksum first. Bytes appended after that checkpoint have no prior CRC,
            // so they remain best-effort crash recovery once the authoritative prefix is intact.
            requireUnpinnedMutationLocked(File(chunksDirectory, filenameId.toString()))
            if (
                header.payloadBytes < 0L ||
                header.payloadBytes % frameBytes.toLong() != 0L ||
                header.sampleFrames != header.payloadBytes / frameBytes.toLong() ||
                alignedActualPayload < header.payloadBytes
            ) {
                return null
            }
            if (header.payloadBytes > 0L) {
                val checkpointChecksum = crc32FilePayload(file, header.payloadOffsetBytes, header.payloadBytes)
                if (checkpointChecksum != header.payloadChecksum) return null
            }

            // If the crash tore the final frame, preserve the original bytes before aligning the
            // live copy; even undecodable trailing bytes are never silently destroyed.
            RandomAccessFile(file, "rw").use { access ->
                val alignedEnd = header.payloadOffsetBytes + alignedActualPayload
                if (actualPayload != alignedActualPayload) {
                    preserveTornFrameLocked(file, access, alignedEnd, diskHeader.length, frameBytes, "partial-frame")
                }
                access.setLength(alignedEnd)
            }
            crc32FilePayload(file, header.payloadOffsetBytes, alignedActualPayload)
        }
        val record = ChunkRecord(
            id = header.id,
            file = file,
            state = ChunkState.FINALIZED,
            createdAtMillis = header.createdAtMillis,
            payloadBytes = alignedActualPayload,
            sampleFrames = sampleFrames,
            sampleRate = header.sampleRate,
            channelCount = header.channelCount,
            sampleFormat = header.sampleFormat,
            payloadChecksum = checksum,
            headerGeneration = header.generation,
            payloadOffsetBytes = header.payloadOffsetBytes,
            continuesPreviousChunk = header.continuesPreviousChunk,
        )
        if (header.state == ChunkState.ACTIVE) {
            writeMutableChunkSlot(record, forceToDisk = true)
        }
        return record
    }

    private fun indexRecordMatchesChunk(indexed: IndexRecord, record: ChunkRecord): Boolean {
        return indexed.id == record.id &&
            indexed.createdAtMillis == record.createdAtMillis &&
            indexed.sampleRate == record.sampleRate &&
            indexed.channelCount == record.channelCount &&
            indexed.sampleFormat == record.sampleFormat
    }

    private fun createActiveChunkLocked(startedAtMillis: Long? = null): ChunkRecord? {
        val predecessor = pendingCaptureContinuationId
        pendingCaptureContinuationId = null
        val frameBytes = configuredFrameBytesLocked()
        if (frameBytes <= 0 || chunkPayloadLimitLocked(frameBytes) <= 0L) return null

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
            writeMutableChunkSlot(record, access = activeAccess, forceToDisk = true)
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
        writeMutableChunkSlot(record, access = activeAccess, forceToDisk = true)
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
        if (overwriteOldest && retentionCleanupWillRetireChunkLocked()) syncActivePayloadLocked()
        return cleanupRetentionLocked()
    }

    private fun cleanupLoopingRetentionStepLocked(): RetentionStepOutcome {
        if (!overwriteOldest || retentionValue <= 0L || !retentionExceededLocked()) return RetentionStepOutcome.BLOCKED
        if (retentionCleanupWillRetireChunkLocked()) syncActivePayloadLocked()
        val oldest = chunks.peekFirst() ?: return RetentionStepOutcome.BLOCKED
        if (oldest === activeRecord) {
            pendingLoopingRetentionTruncation = true
            return RetentionStepOutcome.BLOCKED
        }
        val dropBytes = loopingDropBytesLocked(oldest)
        if (dropBytes <= 0L) return RetentionStepOutcome.BLOCKED
        if (dropBytes >= oldest.payloadBytes) {
            removeFirstChunkForRetentionLocked(failOnCleanupError = true)
            return RetentionStepOutcome.PROGRESSED
        }
        if (rangeProtectedLocked(oldest)) {
            pendingLoopingRetentionTruncation = true
            return RetentionStepOutcome.LEASE_BLOCKED
        }

        truncateLoopingChunkLocked(oldest, dropBytes)
        return RetentionStepOutcome.PROGRESSED
    }

    private fun truncateOneShotRetentionStepLocked(): RetentionStepOutcome {
        if (overwriteOldest || retentionValue <= 0L || !retentionExceededLocked()) return RetentionStepOutcome.BLOCKED
        finalizeActiveLocked()
        val newest = chunks.peekLast() ?: return RetentionStepOutcome.BLOCKED
        val keepBytes = when (retentionMode) {
            RetentionMode.SIZE -> oneShotRetainedChunkBytes(
                retentionValue = retentionValue,
                retainedBeforeChunk = (retainedPayloadBytes - newest.payloadBytes).coerceAtLeast(0L),
                chunkPayloadBytes = newest.payloadBytes,
                frameBytes = newest.frameBytes,
            )
            RetentionMode.TIME -> retainedTimeBoundaryBytesLocked(newest)
        }
        if (keepBytes >= newest.payloadBytes) return RetentionStepOutcome.BLOCKED
        if (keepBytes > 0L) {
            if (rangeProtectedLocked(newest)) {
                pendingOneShotRetentionTruncation = true
                return RetentionStepOutcome.LEASE_BLOCKED
            }
            truncateFinalizedChunkLocked(newest, keepBytes)
        } else {
            removeNewestChunkAndRetireLocked(newest, failOnCleanupError = true)
        }
        lastWriteAtMillis = chunks.peekLast()?.let { currentNewest ->
            safeAdd(currentNewest.createdAtMillis, (currentNewest.durationSeconds * 1000.0).toLong())
        } ?: 0L
        return RetentionStepOutcome.PROGRESSED
    }

    private fun truncateOneShotRetentionLocked(): Boolean {
        if (overwriteOldest) {
            pendingOneShotRetentionTruncation = false
            return false
        }
        if (!retentionExceededLocked()) {
            pendingOneShotRetentionTruncation = false
            return false
        }

        finalizeActiveLocked()
        val current = chunks.toList()
        var retainedBytesBeforeChunk = 0L
        var retainedDurationBeforeChunk = 0.0
        var cutoffIndex = current.size
        var partialRecord: ChunkRecord? = null
        var partialPayloadBytes = 0L

        for ((index, record) in current.withIndex()) {
            val keepBytes = when (retentionMode) {
                RetentionMode.SIZE -> oneShotRetainedChunkBytes(
                    retentionValue = retentionValue,
                    retainedBeforeChunk = retainedBytesBeforeChunk,
                    chunkPayloadBytes = record.payloadBytes,
                    frameBytes = record.frameBytes,
                )
                RetentionMode.TIME -> oneShotRetainedChunkBytesForTime(
                    retentionSeconds = retentionValue,
                    retainedDurationBeforeChunk = retainedDurationBeforeChunk,
                    chunkSampleFrames = record.sampleFrames,
                    sampleRate = record.sampleRate,
                    frameBytes = record.frameBytes,
                )
            }
            if (keepBytes == record.payloadBytes) {
                retainedBytesBeforeChunk += record.payloadBytes
                retainedDurationBeforeChunk += record.durationSeconds
                continue
            }
            cutoffIndex = index
            if (keepBytes > 0L) {
                partialRecord = record
                partialPayloadBytes = keepBytes
            }
            break
        }

        if (partialRecord != null && rangeProtectedLocked(partialRecord)) {
            pendingOneShotRetentionTruncation = true
            return false
        }

        // Retire the newest suffix durably before shortening its predecessor. A crash
        // or failed replacement sync must never leave a valid successor continuation
        // marker pointing through the removed tail of the cutoff chunk.
        val firstRetiredIndex = cutoffIndex + if (partialRecord != null) 1 else 0
        for (index in current.lastIndex downTo firstRetiredIndex) {
            removeNewestChunkAndRetireLocked(current[index])
        }
        if (partialRecord != null) {
            truncateFinalizedChunkLocked(partialRecord, partialPayloadBytes)
        }

        lastWriteAtMillis = chunks.peekLast()?.let { newest ->
            safeAdd(newest.createdAtMillis, (newest.durationSeconds * 1000.0).toLong())
        } ?: 0L
        pendingOneShotRetentionTruncation = retentionExceededLocked()
        return true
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
        output: RandomAccessFile,
        retainedChecksum: CRC32,
    ): CopyDigest = RandomAccessFile(record.file, "r").use { input ->
        val fileBytes = record.payloadOffsetBytes + record.payloadBytes
        if (input.length() != fileBytes) throw IOException("Retention source chunk size changed: ${record.id}")
        val digest = MessageDigest.getInstance("SHA-256")
        val payloadChecksum = CRC32()
        val headerSize = Math.toIntExact(record.payloadOffsetBytes)
        val scratch = retentionBufferFor(maxOf(record.payloadBytes, record.payloadOffsetBytes))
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
        copySection(record.payloadBytes - offset - count, false)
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
        require(payloadBytes in 1 until record.payloadBytes) { "Invalid truncated payload size: $payloadBytes" }
        require(payloadBytes % record.frameBytes.toLong() == 0L) { "Truncated payload must be frame aligned" }
        require(sourcePayloadOffsetBytes >= 0L) { "Invalid source payload offset" }
        require(sourcePayloadOffsetBytes % record.frameBytes.toLong() == 0L) { "Source offset must be frame aligned" }
        require(sourcePayloadOffsetBytes + payloadBytes <= record.payloadBytes) { "Truncated payload exceeds source" }
        val preservesTail = sourcePayloadOffsetBytes > 0L && sourcePayloadOffsetBytes + payloadBytes == record.payloadBytes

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
            val originalFileDigest = copyVerifiedRetentionRange(record, sourcePayloadOffsetBytes, payloadBytes, output, checksum)
            replacement.payloadBytes = payloadBytes
            replacement.sampleFrames = payloadBytes / replacement.frameBytes.toLong()
            replacement.payloadChecksum = checksum.value.toInt()
            replacement.state = ChunkState.FINALIZED
            writeMutableChunkSlot(replacement, access = output, forceToDisk = true)
            val closing = output
            output = null
            closing.close()
            val replacementFileDigest = FileInputStream(temp).use(::sha256)
            try {
                invalidateChunkHeaderCache(record.file)
                atomicChunkReplace(temp, record.file)
            } catch (moveError: Exception) {
                val observedTarget = runCatching { FileInputStream(record.file).use(::sha256) }.getOrNull()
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

    private fun cleanupRetentionLocked(
        exactBoundary: Boolean = pendingLoopingRetentionTruncation,
    ): Boolean {
        if (!overwriteOldest) return false
        var changed = false
        if (exactBoundary) pendingLoopingRetentionTruncation = false
        if (retentionValue <= 0L) {
            // Zero retention disables capture. It is never an implicit destructive clear.
            // Explicit clear() is the only operation allowed to remove all retained history.
            return false
        }

        while (retentionExceededLocked() && chunks.isNotEmpty()) {
            val oldest = chunks.getFirst()
            if (oldest === activeRecord) {
                if (exactBoundary) pendingLoopingRetentionTruncation = true
                break
            }
            val dropBytes = loopingDropBytesLocked(oldest)
            if (dropBytes <= 0L) break
            if (dropBytes >= oldest.payloadBytes || !exactBoundary) {
                removeFirstChunkForRetentionLocked()
                changed = true
                continue
            }
            if (rangeProtectedLocked(oldest)) {
                pendingLoopingRetentionTruncation = true
                break
            }

            truncateLoopingChunkLocked(oldest, dropBytes)
            changed = true
        }
        return changed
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

    private fun loopingDropBytesLocked(record: ChunkRecord): Long = when (retentionMode) {
        RetentionMode.SIZE -> loopingDropChunkBytesForSize(
            excessBytes = (retainedPayloadBytes - retentionValue).coerceAtLeast(0L),
            chunkPayloadBytes = record.payloadBytes,
            frameBytes = record.frameBytes,
        )
        RetentionMode.TIME -> record.payloadBytes - retainedTimeBoundaryBytesLocked(record)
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

    private fun retentionCleanupWillRetireChunkLocked(): Boolean {
        if (!overwriteOldest || !retentionExceededLocked()) return false
        val oldest = chunks.peekFirst() ?: return false
        if (oldest === activeRecord) return false
        val activeDirty = activeRecord?.payloadBytes?.let { it > activeDurablePayloadBytes } == true
        if (!activeDirty) return false
        if (pendingLoopingRetentionTruncation && rangeProtectedLocked(oldest)) {
            val dropBytes = loopingDropBytesLocked(oldest)
            if (dropBytes in 1 until oldest.payloadBytes) return false
        }
        return true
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
                    if (retentionCleanupWillRetireChunkLocked()) syncActivePayloadLocked()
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

    private fun deleteRetiredRecordLocked(record: ChunkRecord, failOnCleanupError: Boolean): Boolean {
        return synchronized(DurablePcmPins.mutationLock) {
            deleteRetiredRecordWithoutPinMutationLocked(record, failOnCleanupError)
        }
    }

    private fun deleteRetiredRecordWithoutPinMutationLocked(record: ChunkRecord, failOnCleanupError: Boolean): Boolean {
        if (durableSaveProtectsLocked(File(chunksDirectory, record.id.toString()))) {
            deferDurablyPinnedRetirementLocked(record)
            return false
        }
        // Lease release and close can enter without ensureLoadedLocked(), including after close.
        retryRecoveryPreservationCommitLocked()
        if (record.id in retirementTombstoneDurabilityPending) {
            val markerDurable = try {
                forceDirectoryDurable(retiredDirectory)
                true
            } catch (error: Exception) {
                retiredCleanupFailed(error, failOnCleanupError)
            }
            if (!markerDurable) {
                rememberRetiredRecordLocked(record)
                return false
            }
            retirementTombstoneDurabilityPending.remove(record.id)
        }

        retiredDeletionClaims[record.id]?.let { pendingClaim ->
            val claimDurable = try {
                forceDirectoryDurable(chunksDirectory)
                true
            } catch (error: Exception) {
                retiredCleanupFailed(error, failOnCleanupError)
            }
            if (!claimDurable) {
                rememberRetiredRecordLocked(record)
                return false
            }
            return finishRetiredDeletionClaimLocked(record, pendingClaim, failOnCleanupError)
        }

        when (storagePathState(record.file)) {
            StoragePathState.MISSING -> {
                val absenceDurable = try {
                    forceDirectoryDurable(chunksDirectory)
                    true
                } catch (error: Exception) {
                    retiredCleanupFailed(error, failOnCleanupError)
                }
                if (!absenceDurable) {
                    rememberRetiredRecordLocked(record)
                    return false
                }
                return finishRetiredRecordMarkerLocked(record, failOnCleanupError)
            }
            StoragePathState.UNAVAILABLE -> {
                rememberRetiredRecordLocked(record)
                return retiredCleanupFailed(IOException("Unable to inspect retired chunk ${record.id}"), failOnCleanupError)
            }
            StoragePathState.PRESENT -> Unit
        }
        if (!record.file.isFile) {
            rememberRetiredRecordLocked(record)
            return retiredCleanupFailed(IOException("Retired chunk is not a regular file: ${record.id}"), failOnCleanupError)
        }

        val verifiedIdentity = try {
            verifiedRetiredChunkIdentityLocked(record)
        } catch (error: IOException) {
            rememberRetiredRecordLocked(record)
            return retiredCleanupFailed(error, failOnCleanupError)
        } catch (error: SecurityException) {
            rememberRetiredRecordLocked(record)
            return retiredCleanupFailed(error, failOnCleanupError)
        }
        val retirementIdentity = record.retirementFileIdentity
        if (verifiedIdentity == null || retirementIdentity == null ||
            !sameFileObjectAcrossRename(retirementIdentity, verifiedIdentity)
        ) {
            return preserveChangedRetiredChunkLocked(record, failOnCleanupError)
        }
        val claimed = claimChunkPathForDeletionLocked(
            record.file, "retired-delete", failOnCleanupError = failOnCleanupError,
        ) ?: run {
            rememberRetiredRecordLocked(record)
            return false
        }
        val pendingClaim = PendingRetiredDeletionClaim(
            file = claimed.file,
            expectedIdentity = verifiedIdentity,
        )
        // Own the claimed path before any verification/unlink/barrier can fail. A retry must
        // finish this exact claim rather than mistake the absent numeric path for completed cleanup.
        retiredDeletionClaims[record.id] = pendingClaim
        if (claimed.durabilityFailure != null) {
            rememberRetiredRecordLocked(record)
            throw claimed.durabilityFailure
        }
        return finishRetiredDeletionClaimLocked(record, pendingClaim, failOnCleanupError)
    }

    private fun finishRetiredDeletionClaimLocked(
        record: ChunkRecord,
        pendingClaim: PendingRetiredDeletionClaim,
        failOnCleanupError: Boolean = false,
    ): Boolean {
        if (durableSaveProtectsLocked(File(chunksDirectory, record.id.toString()))) {
            deferDurablyPinnedRetirementLocked(record)
            return false
        }
        val claim = pendingClaim.file
        invalidateChunkHeaderCache(claim)
        invalidateChunkHeaderCache(File(chunksDirectory, record.id.toString()))
        when (storagePathState(claim)) {
            StoragePathState.MISSING -> {
                val absenceDurable = try {
                    forceDirectoryDurable(chunksDirectory)
                    true
                } catch (error: Exception) {
                    retiredCleanupFailed(error, failOnCleanupError)
                }
                if (!absenceDurable) {
                    rememberRetiredRecordLocked(record)
                    return false
                }
                retiredDeletionClaims.remove(record.id)
                return finishRetiredRecordMarkerLocked(record, failOnCleanupError)
            }
            StoragePathState.UNAVAILABLE -> {
                rememberRetiredRecordLocked(record)
                return retiredCleanupFailed(IOException("Unable to inspect retired chunk ${record.id}"), failOnCleanupError)
            }
            StoragePathState.PRESENT -> Unit
        }

        val claimedIdentity = try {
            verifiedRetiredChunkIdentityLocked(record, claim)
        } catch (error: IOException) {
            if (failOnCleanupError) throw error
            null
        } catch (error: SecurityException) {
            if (failOnCleanupError) throw error
            null
        }
        val removedSafely = if (
            claimedIdentity != null &&
            sameFileObjectAcrossRename(pendingClaim.expectedIdentity, claimedIdentity)
        ) {
            deleteClaimedChunkDurablyLocked(claim, failOnCleanupError, File(chunksDirectory, record.id.toString()))
        } else {
            moveClaimedChunkToPreservedLocked(
                claim = claim,
                originalName = record.file.name,
                reason = "retired-delete-race",
                failOnCleanupError = failOnCleanupError,
            )
        }
        if (!removedSafely) {
            rememberRetiredRecordLocked(record)
            return false
        }
        retiredDeletionClaims.remove(record.id)
        return finishRetiredRecordMarkerLocked(record, failOnCleanupError)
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

    private fun preserveChangedRetiredChunkLocked(record: ChunkRecord, failOnCleanupError: Boolean): Boolean {
        val preserved = try {
            preserveUnrecognizedChunkLocked(record.file, "retired-changed")
            true
        } catch (error: Exception) {
            rememberRetiredRecordLocked(record)
            if (failOnCleanupError || rootDirectoryDurabilityPending || pendingRecoveryPreservationCommit != null) throw error
            false
        }
        if (!preserved) {
            rememberRetiredRecordLocked(record)
            return false
        }
        return finishRetiredRecordMarkerLocked(record, failOnCleanupError)
    }

    private fun finishRetiredRecordMarkerLocked(record: ChunkRecord, failOnCleanupError: Boolean): Boolean {
        val markerDeletedDurably = deleteRetirementTombstoneLocked(record.id, failOnCleanupError)
        if (markerDeletedDurably) {
            retiredById.remove(record.id)
            eligibleRetiredById.remove(record.id)
            durablePinBlockedRetiredIds.remove(record.id)
        } else {
            // The PCM is already durably absent, but the marker-removal barrier is not. Keep
            // owning this retired id so checkpoint/close retries the marker cleanup and chunk-id
            // reuse cannot race an old tombstone that may reappear after a crash.
            rememberRetiredRecordLocked(record)
        }
        return markerDeletedDurably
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

    private fun chunkPayloadLimitLocked(frameBytes: Int): Long {
        if (frameBytes <= 0 || retentionValue <= 0L) return 0L
        val retentionBound = when (retentionMode) {
            RetentionMode.SIZE -> retentionValue
            RetentionMode.TIME -> {
                val bytesPerSecond = configuredSampleRate.toLong() * frameBytes.toLong()
                if (bytesPerSecond <= 0L) 0L
                else if (retentionValue > Long.MAX_VALUE / bytesPerSecond) Long.MAX_VALUE
                else retentionValue * bytesPerSecond
            }
        }
        // Retention evicts whole immutable chunks. If a small retention window were
        // represented by one chunk, the first frame of the next chunk would evict
        // essentially the entire history. Keep several chunks inside small windows so
        // rollover only drops a small fraction of the requested retention at a time.
        val retentionGranularityBound = if (retentionBound == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            (retentionBound / MIN_CHUNKS_PER_RETENTION).coerceAtLeast(frameBytes.toLong())
        }
        val rawLimit = minOf(CHUNK_PAYLOAD_BYTES.toLong(), retentionGranularityBound)
        return (rawLimit / frameBytes.toLong()) * frameBytes.toLong()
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
        val bytes = ByteArray(CHUNK_HEADER_BYTES)
        writeIntLE(bytes, 0, CHUNK_MAGIC)
        writeIntLE(bytes, 4, CHUNK_VERSION)
        writeIntLE(bytes, 8, record.id.toInt())
        writeIntLE(bytes, 12, CHUNK_HEADER_BYTES)
        writeLongLE(bytes, 16, record.createdAtMillis)
        writeIntLE(bytes, 24, record.sampleRate)
        writeIntLE(bytes, 28, record.channelCount)
        writeIntLE(bytes, 32, sampleFormatCode(record.sampleFormat))
        // Optional v2 extension in an existing CRC-covered reserved word. Old readers
        // ignore it; legacy zero and unknown values never establish continuity.
        writeIntLE(bytes, 36, if (record.continuesPreviousChunk) CHUNK_CONTINUES_PREVIOUS else 0)
        writeIntLE(bytes, 40, crc32(bytes, 0, CHUNK_IMMUTABLE_CRC_OFFSET))
        writeIntLE(bytes, 44, 0)

        // Slot A starts at generation 1. Slot B remains all zeroes until the first
        // checkpoint/finalization. Immutable metadata is never rewritten afterward.
        record.headerGeneration = 1L
        writeMutableSlotBytes(bytes, CHUNK_SLOT_A_OFFSET, record)

        access.seek(0L)
        access.write(bytes)
        access.setLength(CHUNK_HEADER_BYTES.toLong())
        access.fd.sync()
        access.seek(CHUNK_HEADER_BYTES.toLong())
    }

    private fun writeMutableChunkSlot(
        record: ChunkRecord,
        access: RandomAccessFile? = null,
        forceToDisk: Boolean,
    ) {
        requireUnpinnedMutationLocked(record.file)
        val nextGeneration = if (record.headerGeneration == Long.MAX_VALUE) 1L else record.headerGeneration + 1L
        val slotOffset = if ((nextGeneration and 1L) == 0L) CHUNK_SLOT_B_OFFSET else CHUNK_SLOT_A_OFFSET
        val bytes = ByteArray(CHUNK_SLOT_BYTES)
        val previousGeneration = record.headerGeneration
        record.headerGeneration = nextGeneration
        try {
            writeMutableSlotBytes(bytes, 0, record)
            if (access != null) {
                access.seek(slotOffset.toLong())
                access.write(bytes)
                access.seek(record.payloadOffsetBytes + record.payloadBytes)
                if (forceToDisk) mutableSlotSync(access.fd)
            } else {
                RandomAccessFile(record.file, "rw").use { opened ->
                    opened.seek(slotOffset.toLong())
                    opened.write(bytes)
                    if (forceToDisk) mutableSlotSync(opened.fd)
                }
            }
        } catch (error: Exception) {
            record.headerGeneration = previousGeneration
            throw error
        }
    }

    private fun writeMutableSlotBytes(
        bytes: ByteArray,
        offset: Int,
        record: ChunkRecord,
    ) {
        writeLongLE(bytes, offset, record.headerGeneration)
        writeIntLE(bytes, offset + 8, record.state.code.toInt())
        writeIntLE(bytes, offset + 12, record.payloadChecksum)
        writeLongLE(bytes, offset + 16, record.payloadBytes)
        writeLongLE(bytes, offset + 24, record.sampleFrames)
        writeIntLE(bytes, offset + 32, crc32(bytes, offset, CHUNK_SLOT_CRC_OFFSET))
        writeIntLE(bytes, offset + 36, 0)
    }

    private data class ChunkHeaderSnapshot(val header: ParsedHeader, val length: Long)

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

    private data class CachedChunkHeader(val stamp: ChunkHeaderStamp, val snapshot: ChunkHeaderSnapshot)

    /** A failed mutation may lose a cache hit, never storage or retirement authority. */
    private fun invalidateChunkHeaderCache(file: File) {
        val key = file.absolutePath
        synchronized(chunkHeaderCache) { chunkHeaderCache.remove(key) }
    }

    // Destructive verification deliberately bypasses the startup cache.
    private fun readChunkHeader(file: File): ParsedHeader? =
        readChunkHeaderSnapshot(file, allowCached = false)?.header

    private fun readChunkHeaderSnapshot(
        file: File,
        allowCached: Boolean,
        observedStat: StructStat? = null,
    ): ChunkHeaderSnapshot? {
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                val before = observedStat ?: Os.lstat(file.path)
                if (!OsConstants.S_ISREG(before.st_mode) || before.st_size < CHUNK_HEADER_BYTES) return null
                val stamp = ChunkHeaderStamp(before)
                val key = file.absolutePath
                if (allowCached) {
                    val cached = synchronized(chunkHeaderCache) { chunkHeaderCache[key] }
                    if (cached?.stamp == stamp) return cached.snapshot
                }
                val bytes = ByteArray(CHUNK_HEADER_BYTES)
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
                    parseChunkHeader(bytes)?.let { ChunkHeaderSnapshot(it, stamp.size) }
                }
                if (allowCached && snapshot?.header?.state == ChunkState.FINALIZED) {
                    synchronized(chunkHeaderCache) {
                        chunkHeaderCache[key] = CachedChunkHeader(stamp, snapshot)
                        if (chunkHeaderCache.size > MAX_CACHED_CHUNK_HEADERS) {
                            val oldest = chunkHeaderCache.entries.iterator()
                            oldest.next(); oldest.remove()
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
        val bytes = ByteArray(CHUNK_HEADER_BYTES)
        return RandomAccessFile(file, "r").use { access ->
            val length = access.length()
            if (length < bytes.size) return@use null
            access.readFully(bytes)
            parseChunkHeader(bytes)?.let { ChunkHeaderSnapshot(it, length) }
        }
    }

    private fun parseChunkHeader(bytes: ByteArray): ParsedHeader? {
        if (readIntLE(bytes, 0) != CHUNK_MAGIC || readIntLE(bytes, 4) != CHUNK_VERSION) return null
        if (readIntLE(bytes, 12) != CHUNK_HEADER_BYTES) return null
        if (readIntLE(bytes, 40) != crc32(bytes, 0, CHUNK_IMMUTABLE_CRC_OFFSET)) return null

        val sampleFormat = sampleFormatFromCode(readIntLE(bytes, 32)) ?: return null
        val first = readMutableSlot(bytes, CHUNK_SLOT_A_OFFSET)
        val second = readMutableSlot(bytes, CHUNK_SLOT_B_OFFSET)
        val mutable = when {
            first == null -> second
            second == null -> first
            first.generation >= second.generation -> first
            else -> second
        } ?: return null

        return ParsedHeader(
            id = readIntLE(bytes, 8).toUInt(),
            state = mutable.state,
            generation = mutable.generation,
            createdAtMillis = readLongLE(bytes, 16),
            payloadBytes = mutable.payloadBytes,
            sampleFrames = mutable.sampleFrames,
            sampleRate = readIntLE(bytes, 24),
            channelCount = readIntLE(bytes, 28),
            sampleFormat = sampleFormat,
            payloadChecksum = mutable.payloadChecksum,
            payloadOffsetBytes = CHUNK_HEADER_BYTES.toLong(),
            continuesPreviousChunk = readIntLE(bytes, 36) == CHUNK_CONTINUES_PREVIOUS,
        )
    }

    private fun readMutableSlot(bytes: ByteArray, offset: Int): ParsedMutableSlot? {
        if (readIntLE(bytes, offset + 32) != crc32(bytes, offset, CHUNK_SLOT_CRC_OFFSET)) return null
        val generation = readLongLE(bytes, offset)
        if (generation <= 0L) return null
        val state = ChunkState.fromCode(readIntLE(bytes, offset + 8)) ?: return null
        val payloadBytes = readLongLE(bytes, offset + 16)
        val sampleFrames = readLongLE(bytes, offset + 24)
        if (payloadBytes < 0L || sampleFrames < 0L) return null
        return ParsedMutableSlot(
            generation = generation,
            state = state,
            payloadChecksum = readIntLE(bytes, offset + 12),
            payloadBytes = payloadBytes,
            sampleFrames = sampleFrames,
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
        val bytes = ByteArray(minOf(indexBytes, INDEX_WRITE_BLOCK_BYTES))
        val checksum = CRC32()
        writeIntLE(bytes, 0, INDEX_MAGIC)
        writeIntLE(bytes, 4, INDEX_VERSION)
        writeLongLE(bytes, 8, generation)
        writeIntLE(bytes, 16, nextChunkId.toInt())
        writeIntLE(bytes, 20, recordCount)
        var offset = INDEX_HEADER_BYTES
        for (record in chunks) {
            if (offset + INDEX_RECORD_BYTES + INDEX_CRC_BYTES > bytes.size) {
                checksum.update(bytes, 0, offset)
                output.write(bytes, 0, offset)
                offset = 0
            }
            writeIntLE(bytes, offset, record.id.toInt())
            writeIntLE(bytes, offset + 4, record.state.code.toInt())
            writeLongLE(bytes, offset + 8, record.createdAtMillis)
            writeLongLE(bytes, offset + 16, record.payloadBytes)
            writeLongLE(bytes, offset + 24, record.sampleFrames)
            writeIntLE(bytes, offset + 32, record.sampleRate)
            writeIntLE(bytes, offset + 36, record.channelCount)
            writeIntLE(bytes, offset + 40, sampleFormatCode(record.sampleFormat))
            writeIntLE(bytes, offset + 44, record.payloadChecksum)
            offset += INDEX_RECORD_BYTES
        }
        checksum.update(bytes, 0, offset)
        writeIntLE(bytes, offset, checksum.value.toInt())
        output.write(bytes, 0, offset + INDEX_CRC_BYTES)
    }

    private fun readIndex(file: File): LoadedIndex? {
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
        val bytes = try {
            val size = fileLength.toInt()
            ByteArray(size).also { buffer ->
                FileInputStream(file).use { input ->
                    var offset = 0
                    while (offset < size) {
                        val count = input.read(buffer, offset, size - offset)
                        if (count < 0) throw IOException("Unexpected EOF reading ${file.name}")
                        offset += count
                    }
                }
            }
        } catch (error: FileNotFoundException) {
            if (storagePathState(file) == StoragePathState.MISSING) return null
            throw IOException("Unable to read chunk index: ${file.absolutePath}", error)
        } catch (error: IOException) {
            throw IOException("Unable to read chunk index: ${file.absolutePath}", error)
        } catch (error: SecurityException) {
            throw IOException("Unable to read chunk index: ${file.absolutePath}", error)
        }
        if (bytes.size < INDEX_HEADER_BYTES + INDEX_CRC_BYTES) return null
        if (readIntLE(bytes, 0) != INDEX_MAGIC || readIntLE(bytes, 4) != INDEX_VERSION) return null
        val count = readIntLE(bytes, 20)
        if (count < 0) return null
        val expectedSize = INDEX_HEADER_BYTES.toLong() + count.toLong() * INDEX_RECORD_BYTES + INDEX_CRC_BYTES
        if (expectedSize != bytes.size.toLong()) return null
        if (readIntLE(bytes, bytes.size - INDEX_CRC_BYTES) != crc32(bytes, 0, bytes.size - INDEX_CRC_BYTES)) return null

        val generation = readLongLE(bytes, 8)
        if (generation <= 0L) return null

        val records = ArrayList<IndexRecord>(count)
        val ids = HashSet<UInt>(count)
        var offset = INDEX_HEADER_BYTES
        repeat(count) {
            val id = readIntLE(bytes, offset).toUInt()
            if (!ids.add(id)) return null
            val state = ChunkState.fromCode(readIntLE(bytes, offset + 4)) ?: return null
            val sampleFormat = sampleFormatFromCode(readIntLE(bytes, offset + 40)) ?: return null
            val payloadBytes = readLongLE(bytes, offset + 16)
            val sampleFrames = readLongLE(bytes, offset + 24)
            val sampleRate = readIntLE(bytes, offset + 32)
            val channelCount = readIntLE(bytes, offset + 36)
            if (
                payloadBytes < 0L || payloadBytes > CHUNK_PAYLOAD_BYTES.toLong() ||
                sampleFrames < 0L || sampleRate <= 0 || channelCount !in 1..MAX_CHANNEL_COUNT
            ) {
                return null
            }
            records += IndexRecord(
                id = id,
                state = state,
                createdAtMillis = readLongLE(bytes, offset + 8),
                payloadBytes = payloadBytes,
                sampleFrames = sampleFrames,
                sampleRate = sampleRate,
                channelCount = channelCount,
                sampleFormat = sampleFormat,
                payloadChecksum = readIntLE(bytes, offset + 44),
            )
            offset += INDEX_RECORD_BYTES
        }
        for (index in 1 until records.size) {
            val distance = unsignedDistance(records[index - 1].id, records[index].id)
            if (distance == 0L || distance >= UINT32_HALF_RANGE) return null
        }
        if (records.isNotEmpty()) {
            val distanceToEndCap = unsignedDistance(records.last().id, readIntLE(bytes, 16).toUInt())
            if (distanceToEndCap == 0L || distanceToEndCap >= UINT32_HALF_RANGE) return null
        }
        return LoadedIndex(
            generation = generation,
            nextChunkId = readIntLE(bytes, 16).toUInt(),
            records = records,
        )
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
        scratch: ByteArray = ByteArray(64 * 1024),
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

    private data class ActivePayloadSyncSnapshot(
        val identity: RetiredChunkIdentity,
        val file: File,
        val payloadBytes: Long,
    )

    companion object {
        private const val RECOVERY_RETIREMENT_BATCH = 64
        private const val MAX_CACHED_CHUNK_HEADERS = 32_768
        private val chunkHeaderCache = LinkedHashMap<String, CachedChunkHeader>(256, 0.75f, true)
        private const val CHUNK_MAGIC = 0x52564348 // RVCH
        private const val CHUNK_VERSION = 2
        private const val CHUNK_HEADER_BYTES = 128
        private const val CHUNK_IMMUTABLE_CRC_OFFSET = 40
        private const val CHUNK_CONTINUES_PREVIOUS = 1
        private const val CHUNK_SLOT_A_OFFSET = 48
        private const val CHUNK_SLOT_B_OFFSET = 88
        private const val CHUNK_SLOT_BYTES = 40
        private const val CHUNK_SLOT_CRC_OFFSET = 32
        private const val CHUNK_PAYLOAD_BYTES = 1024 * 1024
        private const val MIN_CHUNKS_PER_RETENTION = 16L
        private const val MAX_CHANNEL_COUNT = 2
        private const val UINT32_HALF_RANGE = 0x8000_0000L
        private const val MAX_RETIREMENT_TOMBSTONE_BYTES = 256

        private const val INDEX_MAGIC = 0x52564958 // RVIX
        private const val INDEX_VERSION = 2
        private const val INDEX_WRITE_BLOCK_BYTES = 64 * 1024
        private const val INDEX_HEADER_BYTES = 24
        private const val INDEX_RECORD_BYTES = 48
        private const val INDEX_CRC_BYTES = 4
        private const val MAX_INDEX_BYTES = 64L * 1024L * 1024L

        private fun sampleFormatCode(format: PcmSampleFormat): Int = format.storageCode.toInt()

        private fun sampleFormatFromCode(code: Int): PcmSampleFormat? = PcmSampleFormat.fromStorageCode(code)

        private fun unsignedDistance(from: UInt, to: UInt): Long {
            return (to.toLong() - from.toLong()) and 0xffff_ffffL
        }

        private fun safeAdd(a: Long, b: Long): Long {
            return if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
        }

        private fun crc32(bytes: ByteArray, offset: Int, count: Int): Int {
            val crc = CRC32()
            crc.update(bytes, offset, count)
            return crc.value.toInt()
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

        private fun writeLongLE(bytes: ByteArray, offset: Int, value: Long) {
            for (index in 0 until 8) {
                bytes[offset + index] = (value ushr (index * 8)).toByte()
            }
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

internal fun retirementSampleFormatFromWire(version: String, value: String): PcmSampleFormat? = when (version) {
    "v1" -> PcmSampleFormat.entries.firstOrNull { it.name == value }
    "v2", "v3" -> value.toIntOrNull()?.let(PcmSampleFormat::fromStorageCode)
    else -> null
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
