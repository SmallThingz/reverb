package app.smallthingz.reverb

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import app.smallthingz.reverb.DurablePinProgram.Effect as Pin
import app.smallthingz.reverb.DurablePinProgram.Operation as Publication
import smallthingz.ui.util.closePreservingPrimaryFailure

import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile
import java.lang.ref.WeakReference
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32

/** Reference publication/removal and raw-store mutations share this lock. */
internal object DurablePcmPins {
    val mutationLock = Any()
    const val MAX_OBJECTS = 16_384
    private val sourcePaths = BoundedSourcePathSyntaxCache(MAX_OBJECTS, 4L * 1024 * 1024, ::validateSourcePath)

    data class ObjectProof(
        val name: String,
        val identity: String,
        val payloadOffset: Long,
        val payloadBytes: Long,
        val checksum: Int,
        val sourcePath: String = "",
        val sourceDirectoryIdentity: String = "",
        val storeDirectoryIdentity: String = "",
    )

    data class Snapshot(val range: FrozenPcmRange, val objects: List<ObjectProof>)

    /** The link owner alone builds this backing array; range writers can read it ahead safely. */
    internal class FrozenProofs internal constructor(private val values: ArrayList<ObjectProof>) :
        AbstractList<ObjectProof>(), java.util.RandomAccess {
        override val size get() = values.size
        override fun get(index: Int) = values[index]
    }

    internal fun sourceRecords(source: FrozenPcmRange): List<PersistentAudioChunkStore.ChunkRecord> {
        val records = ArrayList<PersistentAudioChunkStore.ChunkRecord>()
        val seen = HashSet<String>()
        fun add(segments: List<PersistentAudioChunkStore.Segment>) {
            for (segment in segments) {
                val record = segment.record
                if (!seen.add(record.file.absolutePath)) continue
                if (records.size == MAX_OBJECTS) throw IOException("Save source exceeds object limit")
                records += record
            }
        }
        add(source.segments)
        add(source.leadingContext)
        add(source.trailingContext)
        if (records.isEmpty()) throw IOException("Save source exceeds object limit")
        return records
    }

    /** The caller retains the lease monitor and source references; store capture may continue. */
    fun link(
        directory: File,
        source: FrozenPcmRange,
        identityResolver: (File) -> String = ::resolveFileIdentity,
        descriptorMatches: (String, FileDescriptor) -> Boolean = ::descriptorMatches,
        syncFile: (FileDescriptor) -> Unit = FileDescriptor::sync,
        syncDirectory: (File) -> Unit = ::forceRecordingDirectoryDurable,
        beforeLinks: (Snapshot) -> Unit,
    ): Snapshot {
        val originals = sourceRecords(source)
        SaveSegmentWire.requireOwner(directory.name)
        val directoryIdentities = HashMap<File, String>()
        fun directoryIdentity(file: File) = directoryIdentities.getOrPut(file) { resolveDirectoryIdentity(file) }
        val proofs = FrozenProofs(originals.mapIndexedTo(ArrayList(originals.size)) { index, record ->
            if (record.state != PersistentAudioChunkStore.ChunkState.FINALIZED) throw IOException("Save source was not sealed")
            val identity = synchronized(mutationLock) { identityResolver(record.file) }
            if (!identity.startsWith("stat:")) throw IOException("Save source object identity unavailable")
            ObjectProof("pcm-$index", identity, record.payloadOffsetBytes, record.payloadBytes,
                record.payloadChecksum, checkedSourcePath(record.file.absolutePath).absolutePath,
                directoryIdentity(requireNotNull(record.file.parentFile)),
                directoryIdentity(requireNotNull(record.file.parentFile.parentFile)))
        })
        val snapshot = Snapshot(source, proofs)
        beforeLinks(snapshot)
        for ((refsRoot, batch) in proofs.groupBy { referenceRoot(checkedSourcePath(it.sourcePath)) }) {
            BatchPublisher(directory, refsRoot, batch, identityResolver, descriptorMatches, syncFile, syncDirectory).publish()
        }
        return snapshot
    }

    /** File, descriptor, and lock effects for one store cohort. */
    private class BatchPublisher(
        private val directory: File,
        private val refsRoot: File,
        private val batch: List<ObjectProof>,
        private val identityResolver: (File) -> String,
        private val descriptorMatches: (String, FileDescriptor) -> Boolean,
        private val syncFile: (FileDescriptor) -> Unit,
        private val syncDirectory: (File) -> Unit,
    ) {
        private val marker = DurablePcmBatchReferences.file(refsRoot, directory.name)
        private val temporary = File(refsRoot, marker.name + ".pending")
        private val key = temporary.absolutePath
        private val prepared = DurablePcmBatchReferences.Prepared.create(directory.name, batch)
        private lateinit var createdIdentity: String
        private lateinit var writtenIdentity: String
        private lateinit var opened: RandomAccessFile
        private lateinit var live: LivePublication

        fun publish() = DurablePinProgram.run(Publication.BATCH) { op, _ ->
            when (op) {
                Pin.CHECK_OLD_OBJECTS -> checkObjects("Save source changed before referencing")
                Pin.CLAIM -> claim()
                Pin.WRITE_OWNED -> writeOwned()
                Pin.UNREGISTER -> synchronized(mutationLock) {
                    if (livePublications[key] === live) livePublications.remove(key)
                    Unit
                }
                Pin.CHECK_NEW_OBJECTS -> checkObjects("Save source changed while being referenced")
                Pin.LAST_AUTHORITY -> synchronized(mutationLock) { validateSourceAuthority(directory, batch.first()) }
                Pin.FORCE_REFS -> syncDirectory(refsRoot)
                Pin.FORCE_STORE -> syncDirectory(requireNotNull(refsRoot.parentFile))
                Pin.FORCE_CHUNKS -> syncDirectory(requireNotNull(checkedSourcePath(batch.first().sourcePath).parentFile))
                else -> error("Invalid PCM batch effect")
            }
            1
        }

        // The owner still holds the range, but capture must be able to proceed
        // between individual observations, as well as during the file sync.
        private fun checkObjects(message: String) {
            for (proof in batch) synchronized(mutationLock) {
                if (!sameFileObjectAcrossRename(proof.identity, identityResolver(checkedSourcePath(proof.sourcePath)))) {
                    throw IOException(message)
                }
            }
        }

        private fun requireAbsentMarker() {
            if (storagePathState(marker) != StoragePathState.MISSING) throw IOException("PCM reference already exists")
        }

        private fun checkCandidate(ok: Boolean) {
            if (!ok) throw IOException("PCM reference candidate changed")
        }

        private fun claim() = synchronized(mutationLock) {
            DurablePinProgram.run(Publication.CLAIM) { op, failure ->
                when (op) {
                    Pin.BATCH_AUTHORITY -> validateBatchSourceAuthority(directory, batch)
                    Pin.INVALIDATE_MEMBERSHIP -> {
                        // Ctime can collide across creates, including setup failures.
                        referenceRootChecks.remove(refsRoot.absolutePath)
                    }
                    Pin.ENSURE_REFS -> ensureDirectory(refsRoot)
                    Pin.MARKER_ABSENT -> requireAbsentMarker()
                    Pin.PENDING_UNOWNED -> if (key in livePublications) throw IOException("PCM reference publication already active")
                    Pin.CREATE_PENDING -> Files.createFile(temporary.toPath())
                    Pin.IDENTIFY_PENDING -> { createdIdentity = resolveFileIdentity(temporary) }
                    Pin.OPEN_PENDING -> { opened = RandomAccessFile(temporary, "rw") }
                    Pin.BIND_PENDING_FD -> checkCandidate(descriptorMatches(createdIdentity, opened.fd))
                    Pin.EMPTY_PENDING -> checkCandidate(opened.length() == 0L)
                    Pin.INSTALL_OWNER -> {
                        live = LivePublication(createdIdentity, resolveDirectoryIdentity(refsRoot), directory, batch.first(),
                            prepared.proofs.keys, opened)
                        livePublications[key] = live
                    }
                    Pin.CLOSE_FAILED_CLAIM -> closePreservingPrimaryFailure(requireNotNull(failure), opened::close)
                    else -> error("Invalid PCM claim effect")
                }
                1
            }
        }

        private fun writeOwned() = live.output.use { output ->
            DurablePinProgram.run(Publication.WRITE) { op, _ ->
                when (op) {
                    Pin.WRITE_BYTES -> prepared.writeTo(output)
                    Pin.FORCE_FILE -> syncFile(output.fd)
                    Pin.PROVE_WRITTEN -> {
                        writtenIdentity = resolveFileIdentity(temporary)
                        if (!sameFileObjectAcrossRename(live.identity, writtenIdentity) ||
                            !descriptorMatches(writtenIdentity, output.fd)) throw IOException("PCM reference changed")
                    }
                    Pin.COMMIT -> commit()
                    else -> error("Invalid PCM writer effect")
                }
                1
            }
        }

        private fun commit() = synchronized(mutationLock) {
            DurablePinProgram.run(Publication.COMMIT) { op, _ ->
                when (op) {
                    Pin.MARKER_ABSENT -> requireAbsentMarker()
                    Pin.RENAME -> Files.move(temporary.toPath(), marker.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    Pin.PROVE_PUBLISHED -> {
                        if (!sameFileObjectAcrossRename(writtenIdentity, resolveFileIdentity(marker)) ||
                            DurablePcmBatchReferences.readPublished(marker, descriptorMatches, prepared) != prepared.proofs) {
                            throw IOException("PCM reference publication changed")
                        }
                    }
                    Pin.BATCH_AUTHORITY -> validateBatchSourceAuthority(directory, batch)
                    else -> error("Invalid PCM commit effect")
                }
                1
            }
        }
    }

    /** Never persisted or cached as reference-root membership. All access uses mutationLock. */
    private class LivePublication(
        val identity: String,
        val rootIdentity: String,
        val directory: File,
        val authority: ObjectProof,
        val sourcePaths: Set<String>,
        val output: RandomAccessFile,
    )
    private val livePublications = HashMap<String, LivePublication>()

    private fun livePublicationExcludes(marker: File, file: File): Boolean {
        val live = livePublications[marker.absolutePath] ?: return false
        if (file.absolutePath in live.sourcePaths ||
            file.parentFile != checkedSourcePath(live.authority.sourcePath).parentFile ||
            !fileIdentityMatches(live.rootIdentity, resolveDirectoryIdentity(marker.parentFile))) return false
        validateSourceAuthority(live.directory, live.authority)
        // The descriptor was bound before registration and remains open through writing.
        // Its live inode cannot be recycled. Ignore write-induced size/ctime revisions,
        // but never excuse a replacement path, lost descriptor, or changed directory.
        return live.output.fd.valid() && pendingObjectMatches(live.identity, marker)
    }

    /** Unlike revision identity, this must tolerate the owner's concurrent write/ctime update. */
    private fun pendingObjectMatches(identity: String, file: File): Boolean = runCatching {
        val parts = identity.split(':')
        when {
            parts.size == 6 && parts[0] == "stat" -> {
                val stat = android.system.Os.lstat(file.absolutePath)
                android.system.OsConstants.S_ISREG(stat.st_mode) && stat.st_ino != 0L &&
                    parts[1] == stat.st_dev.toString() && parts[2] == stat.st_ino.toString()
            }
            parts.size == 3 && parts[0] == "nio" -> {
                val attributes = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)
                val key = attributes.fileKey()?.toString().orEmpty()
                attributes.isRegularFile && key.isNotBlank() && parts[1] ==
                    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray(Charsets.UTF_8))
            }
            else -> false
        }
    }.getOrDefault(false)

    private val verificationHolds = HashMap<String, Int>()
    private val batchRemovalBarriers = HashMap<String, File>()

    /** Scratch belongs to this caller and must not be shared by concurrent verifications. */
    fun verify(
        directory: File,
        proof: ObjectProof,
        descriptorMatches: (String, FileDescriptor) -> Boolean = ::descriptorMatches,
        identityResolver: (File) -> String = ::resolveFileIdentity,
        afterBinding: () -> Unit = {},
        accessCloser: (RandomAccessFile) -> Unit = RandomAccessFile::close,
        scratch: ByteArray = ByteArray(64 * 1024),
    ) {
        require(scratch.isNotEmpty()) { "PCM verification scratch must not be empty" }
        if (proof.sourcePath.isEmpty()) {
            // Legacy local-link verification still shares its destructive release lock.
            synchronized(mutationLock) {
                verifySource(directory, proof, descriptorMatches, identityResolver, afterBinding, accessCloser, scratch)
            }
        } else {
            verifySource(directory, proof, descriptorMatches, identityResolver, afterBinding, accessCloser, scratch)
        }
    }

    private fun verifySource(
        directory: File,
        proof: ObjectProof,
        descriptorMatches: (String, FileDescriptor) -> Boolean,
        identityResolver: (File) -> String,
        afterBinding: () -> Unit,
        accessCloser: (RandomAccessFile) -> Unit,
        scratch: ByteArray,
    ) {
        val file = sourceFile(directory, proof)
        var input: RandomAccessFile? = null
        var heldMarker: String? = null
        var primaryFailure: Throwable? = null
        try {
            val before = synchronized(mutationLock) {
                val marker = if (proof.sourcePath.isNotEmpty()) {
                    validateSourceAuthority(directory, proof)
                    referenceFile(directory, proof).also {
                        requireReference(it, directory, proof, descriptorMatches)
                    }
                } else null
                val identity = identityResolver(file)
                if (!sameFileObjectAcrossRename(proof.identity, identity)) throw IOException("Pinned PCM object changed")
                val opened = RandomAccessFile(file, "r")
                input = opened
                if (!descriptorMatches(identity, opened.fd) || proof.payloadOffset < 0L || proof.payloadBytes <= 0L ||
                    opened.length() != Math.addExact(proof.payloadOffset, proof.payloadBytes)) {
                    throw IOException("Pinned PCM geometry changed")
                }
                marker?.absolutePath?.let { key ->
                    verificationHolds[key] = Math.addExact(verificationHolds[key] ?: 0, 1)
                    heldMarker = key
                }
                identity
            }
            val source = requireNotNull(input)
            afterBinding()
            source.seek(proof.payloadOffset)
            val crc = CRC32()
            val bytes = scratch
            var remaining = proof.payloadBytes
            while (remaining > 0L) {
                val count = source.read(bytes, 0, minOf(remaining, bytes.size.toLong()).toInt())
                if (count <= 0) throw IOException("Pinned PCM truncated")
                crc.update(bytes, 0, count)
                remaining -= count
            }
            synchronized(mutationLock) {
                if (proof.sourcePath.isNotEmpty()) {
                    validateSourceAuthority(directory, proof)
                    requireReference(referenceFile(directory, proof), directory, proof, descriptorMatches)
                }
                if (crc.value.toInt() != proof.checksum || !descriptorMatches(before, source.fd) ||
                    !fileIdentityMatches(before, identityResolver(file))) {
                    throw IOException("Pinned PCM changed during verification")
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            var terminalFailure = primaryFailure
            try {
                input?.let(accessCloser)
            } catch (close: Throwable) {
                if (terminalFailure == null) terminalFailure = close
                else if (close !== terminalFailure) terminalFailure.addSuppressed(close)
            }
            // The marker remains non-releasable through the descriptor's one terminal close.
            try {
                synchronized(mutationLock) {
                    heldMarker?.let { key ->
                        val count = checkNotNull(verificationHolds[key])
                        check(count > 0)
                        if (count == 1) verificationHolds.remove(key) else verificationHolds[key] = count - 1
                    }
                }
            } catch (cleanup: Throwable) {
                if (terminalFailure == null) terminalFailure = cleanup
                else if (cleanup !== terminalFailure) terminalFailure.addSuppressed(cleanup)
            }
            if (primaryFailure == null) terminalFailure?.let { throw it }
        }
    }

    /** Terminal authority removes only this job's exact reference; legacy links remain supported. */
    fun release(directory: File, proofs: List<ObjectProof>,
        descriptorMatches: (String, FileDescriptor) -> Boolean = ::descriptorMatches,
        syncDirectory: (File) -> Unit = ::forceRecordingDirectoryDurable) {
        val affectedRoots = linkedSetOf<String>()
        var primaryFailure: Throwable? = null
        try {
            val releasedBatches = HashSet<File>()
            for ((root, batch) in proofs.filter { it.sourcePath.isNotEmpty() }
                .groupBy { referenceRoot(checkedSourcePath(it.sourcePath)) }) synchronized(mutationLock) {
                val marker = DurablePcmBatchReferences.file(root, directory.name)
                val pending = File(root, marker.name + ".pending")
                validateBatchSourceAuthority(directory, batch)
                affectedRoots += root.parentFile.absolutePath
                if (storagePathState(marker) == StoragePathState.MISSING &&
                    storagePathState(pending) == StoragePathState.MISSING) {
                    // After process death an unlink may be visible but not directory-durable.
                    // A nonempty legacy child cannot supply the missing batch-parent barrier.
                    val rootState = storagePathState(root)
                    val barrier = when (rootState) {
                        StoragePathState.PRESENT -> root
                        StoragePathState.MISSING -> requireNotNull(root.parentFile)
                        StoragePathState.UNAVAILABLE -> throw IOException("PCM batch absence unavailable")
                    }
                    requireDirectory(barrier)
                    val barrierIdentity = resolveDirectoryIdentity(barrier)
                    // New-format jobs have no per-chunk legacy directories. Prove their
                    // absence across this same parent barrier instead of syncing it once
                    // per proof on an idempotent release or failed-unlink retry.
                    val legacyAbsent = batchLegacyReferencesAbsent(root, directory.name, batch)
                    batchRemovalBarriers[marker.absolutePath] = root
                    // A missing marker must not redirect a still-held batch verification
                    // to an unrelated legacy key or retire its protection before close.
                    if ((verificationHolds[marker.absolutePath] ?: 0) != 0) {
                        throw IOException("PCM reference verification is still active; cleanup must retry")
                    }
                    syncDirectory(barrier)
                    if (!fileIdentityMatches(barrierIdentity, resolveDirectoryIdentity(barrier)) ||
                        (rootState == StoragePathState.MISSING && storagePathState(root) != StoragePathState.MISSING) ||
                        storagePathState(marker) != StoragePathState.MISSING ||
                        storagePathState(pending) != StoragePathState.MISSING) {
                        throw IOException("PCM batch references changed during absence proof")
                    }
                    if (legacyAbsent) {
                        // The per-proof legacy loop normally refreshes this authority.
                        validateBatchSourceAuthority(directory, batch)
                        if (!batchLegacyReferencesAbsent(root, directory.name, batch)) {
                            throw IOException("PCM legacy references changed during absence proof")
                        }
                    }
                    batchRemovalBarriers.remove(marker.absolutePath)
                    DurablePcmBatchReferences.invalidate(marker)
                    DurablePcmBatchReferences.invalidate(pending)
                    if (legacyAbsent) releasedBatches += root
                    // Present or uncertain legacy directories retain exact per-proof cleanup.
                    return@synchronized
                }
                if ((verificationHolds[marker.absolutePath] ?: 0) != 0) {
                    throw IOException("PCM reference verification is still active; cleanup must retry")
                }
                val expected = batch.associateBy { it.sourcePath }
                // Validate both candidates before removing either: a torn candidate preserves
                // the entire batch, even if the final marker itself is valid.
                val candidates = listOf(marker, pending).filter { storagePathState(it) != StoragePathState.MISSING }
                    .map { candidate ->
                        val identity = resolveFileIdentity(candidate)
                        if (DurablePcmBatchReferences.read(candidate, descriptorMatches, useCache = false) != expected ||
                            !fileIdentityMatches(identity, resolveFileIdentity(candidate))) {
                            throw IOException("PCM batch reference proof mismatch")
                        }
                        candidate to identity
                    }
                batchRemovalBarriers[marker.absolutePath] = root
                for ((candidate, identity) in candidates) {
                    if (!fileIdentityMatches(identity, resolveFileIdentity(candidate))) throw IOException("PCM batch changed before retirement")
                    Files.delete(candidate.toPath())
                }
                requireDirectory(root)
                syncDirectory(root)
                batchRemovalBarriers.remove(marker.absolutePath)
                DurablePcmBatchReferences.invalidate(marker)
                DurablePcmBatchReferences.invalidate(pending)
                releasedBatches += root
            }
            for (proof in proofs) synchronized(mutationLock) {
                if (proof.sourcePath.isEmpty()) {
                    val file = ownedFile(directory, proof.name)
                    if (storagePathState(file) != StoragePathState.MISSING) {
                        verify(directory, proof)
                        Files.delete(file.toPath())
                    }
                    forceRecordingDirectoryDurable(directory)
                } else {
                    if (referenceRoot(checkedSourcePath(proof.sourcePath)) in releasedBatches) return@synchronized
                    validateSourceAuthority(directory, proof)
                    val source = checkedSourcePath(proof.sourcePath)
                    affectedRoots += source.parentFile.parentFile.absolutePath
                    val marker = referenceFile(directory, proof)
                    if ((verificationHolds[marker.absolutePath] ?: 0) != 0) {
                        throw IOException("PCM reference verification is still active; cleanup must retry")
                    }
                    val parent = requireNotNull(marker.parentFile)
                    if (storagePathState(parent) == StoragePathState.MISSING) {
                        val refsRoot = requireNotNull(parent.parentFile)
                        val barrier = when (storagePathState(refsRoot)) {
                            StoragePathState.PRESENT -> refsRoot
                            StoragePathState.MISSING -> requireNotNull(refsRoot.parentFile)
                            StoragePathState.UNAVAILABLE -> throw IOException("PCM reference absence unavailable")
                        }
                        requireDirectory(barrier)
                        forceRecordingDirectoryDurable(barrier)
                        if (storagePathState(parent) != StoragePathState.MISSING) throw IOException("PCM references changed during absence proof")
                        return@synchronized
                    }
                    requireDirectory(parent)
                    val parentIdentity = resolveDirectoryIdentity(parent)
                    val expected = markerBytes(directory.name, proof)
                    for (candidate in listOf(marker, File(parent, marker.name + ".pending"))) {
                        if (storagePathState(candidate) == StoragePathState.MISSING) continue
                        requireMarker(candidate, expected, descriptorMatches)
                        Files.delete(candidate.toPath())
                    }
                    forceRecordingDirectoryDurable(parent)
                    if (Files.newDirectoryStream(parent.toPath()).use { !it.iterator().hasNext() }) {
                        if (!fileIdentityMatches(parentIdentity, resolveDirectoryIdentity(parent))) {
                            throw IOException("PCM reference directory changed before retirement")
                        }
                        Files.delete(parent.toPath())
                        forceRecordingDirectoryDurable(requireNotNull(parent.parentFile))
                    }
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            // A later reference failure must not strand earlier unprotected retired audio.
            // Notification only schedules fresh store checks; it grants no deletion authority.
            try {
                notifyReleased(affectedRoots)
            } catch (notificationFailure: Throwable) {
                if (primaryFailure == null) throw notificationFailure
                if (notificationFailure !== primaryFailure) primaryFailure.addSuppressed(notificationFailure)
            }
        }
    }

    /** Caller holds mutationLock; neither unavailable paths nor live verification permit the fast path. */
    private fun batchLegacyReferencesAbsent(root: File, jobId: String, proofs: List<ObjectProof>): Boolean {
        if ((verificationHolds[DurablePcmBatchReferences.file(root, jobId).absolutePath] ?: 0) != 0) return false
        return proofs.all { proof ->
            val parent = File(root, checkedSourcePath(proof.sourcePath).name)
            (verificationHolds[File(parent, jobId).absolutePath] ?: 0) == 0 &&
                storagePathState(parent) == StoragePathState.MISSING
        }
    }

    private val stores = mutableMapOf<String, MutableList<WeakReference<PersistentAudioChunkStore>>>()
    fun registerStore(root: File, store: PersistentAudioChunkStore) = synchronized(stores) {
        val entries = stores.getOrPut(root.absolutePath) { mutableListOf() }
        entries.removeAll { it.get() == null }
        if (entries.none { it.get() === store }) entries += WeakReference(store)
    }
    private fun notifyReleased(roots: Set<String>) {
        val listeners = synchronized(stores) { roots.flatMap { stores[it].orEmpty().mapNotNull { ref -> ref.get() } } }
        var failure: Throwable? = null
        for (listener in listeners) {
            try {
                listener.onDurableSavePinsReleased()
            } catch (error: Throwable) {
                if (failure == null) failure = error
                else if (error !== failure) failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    fun sourceFile(directory: File, proof: ObjectProof): File =
        if (proof.sourcePath.isEmpty()) ownedFile(directory, proof.name) else checkedSourcePath(proof.sourcePath)

    fun hasReference(directory: File, proof: ObjectProof): Boolean = if (proof.sourcePath.isEmpty()) {
        storagePathState(ownedFile(directory, proof.name)) != StoragePathState.MISSING
    } else {
        val marker = referenceFile(directory, proof)
        synchronized(mutationLock) {
            marker.absolutePath in batchRemovalBarriers || storagePathState(marker) != StoragePathState.MISSING ||
                storagePathState(File(marker.parentFile, marker.name + ".pending")) != StoragePathState.MISSING
        }
    }

    internal class RecoveredTornBatches internal constructor(
        internal val batches: Map<String, RecoveredTornBatch>,
    )

    internal class RecoveredTornBatch internal constructor(
        private val marker: File,
        private val revision: TornBatchRevision,
        private val storeIdentity: String,
        private val chunksIdentity: String,
        private val sourceIds: IntArray,
    ) {
        fun protects(file: File): Boolean {
            val id = file.name.toUIntOrNull() ?: return true
            if (sourceIds.binarySearch(id.toInt()) >= 0) return true
            val chunks = requireNotNull(file.parentFile)
            return livePublications.containsKey(marker.absolutePath) ||
                !fileIdentityMatches(chunksIdentity, resolveDirectoryIdentity(chunks)) ||
                !fileIdentityMatches(storeIdentity, resolveDirectoryIdentity(requireNotNull(chunks.parentFile))) ||
                tornBatchRevision(marker) != revision
        }
    }

    internal data class TornBatchRevision(
        val device: Long,
        val inode: Long,
        val size: Long,
        val changedSeconds: Long,
        val changedNanos: Long,
    )

    private fun regularBatchRevision(stat: StructStat): TornBatchRevision? =
        if (OsConstants.S_ISREG(stat.st_mode) && stat.st_ino != 0L) {
            TornBatchRevision(stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec)
        } else null

    private fun tornBatchRevision(marker: File): TornBatchRevision? = try {
        regularBatchRevision(Os.lstat(marker.path))
    } catch (_: ErrnoException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /**
     * Cold store open resolves the only kind of torn batch whose full membership can be
     * recovered: an exact unpublished prefix of its durable job's pin plan. This read
     * grants no release authority and leaves the marker and journal unchanged.
     */
    fun recoverTornBatches(store: File): RecoveredTornBatches? {
        val storeRoot = store.absoluteFile
        val parent = requireNotNull(storeRoot.parentFile)
        val refs = File(storeRoot, "durable-pcm-refs")
        if (storageDirectoryState(refs) != StoragePathState.PRESENT) return null
        val candidates = try {
            Files.newDirectoryStream(refs.toPath()).use { entries ->
                entries.asSequence().map { it.toFile() }.filter { file ->
                    file.name.endsWith(".pending") && DurablePcmBatchReferences.isBatchName(file.name.removeSuffix(".pending"))
                }.take(DurableSaveJournal.MAX_JOBS + 1).toList()
            }
        } catch (_: IOException) {
            return null
        } catch (_: DirectoryIteratorException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        if (candidates.isEmpty() || candidates.size > DurableSaveJournal.MAX_JOBS) return null
        val journal = DurableSaveJournal(File(parent, "durable-saves"))
        val chunks = File(storeRoot, BUFFER_CHUNKS_FOLDER_NAME)
        val batches = candidates.mapNotNull { marker ->
            val proof = try {
                recoverTornBatch(journal, chunks, marker)
            } catch (_: IOException) {
                null
            } catch (_: ErrnoException) {
                null
            } catch (_: SecurityException) {
                null
            }
            proof?.let { marker.absolutePath to it }
        }.toMap()
        return if (batches.isEmpty()) null else RecoveredTornBatches(batches)
    }

    private fun recoverTornBatch(journal: DurableSaveJournal, chunks: File, marker: File): RecoveredTornBatch? {
        val committed = File(marker.parentFile, marker.name.removeSuffix(".pending"))
        if (storagePathState(committed) != StoragePathState.MISSING) return null
        val revision = tornBatchRevision(marker) ?: return null
        val id = committed.name.removePrefix("batch-")
        // The prefix must at least identify the batch: magic, version, UTF UUID and count.
        if (revision.size < 8 + 2 + id.length + 4) return null
        val plan = journal.readInterruptedPinPlan(id) ?: return null
        val batch = plan.filter { it.sourcePath.isNotEmpty() && checkedSourcePath(it.sourcePath).parentFile == chunks }
        if (batch.isEmpty()) return null
        validateBatchSourceAuthority(journal.directory(id), batch)
        val expected = DurablePcmBatchReferences.encode(id, batch)
        if (revision.size >= expected.size.toLong()) return null
        RandomAccessFile(marker, "r").use { input ->
            if (regularBatchRevision(Os.fstat(input.fd)) != revision) return null
            val prefix = ByteArray(revision.size.toInt())
            input.readFully(prefix)
            if (prefix.indices.any { prefix[it] != expected[it] } ||
                regularBatchRevision(Os.fstat(input.fd)) != revision ||
                tornBatchRevision(marker) != revision ||
                storagePathState(committed) != StoragePathState.MISSING) return null
        }
        val sourceIds = batch.map { checkedSourcePath(it.sourcePath).name.toUInt().toInt() }.toIntArray()
        sourceIds.sort()
        return RecoveredTornBatch(marker, revision, batch.first().storeDirectoryIdentity,
            batch.first().sourceDirectoryIdentity, sourceIds)
    }

    /** Unknown/orphan partial markers veto mutation; owned writers and recovered prefixes protect exact membership. */
    fun isProtected(file: File,
        descriptorMatches: (String, FileDescriptor) -> Boolean = ::descriptorMatches): Boolean =
        isProtected(file, recoveredTornBatches = null, descriptorMatches = descriptorMatches)

    fun isProtected(file: File, recoveredTornBatches: RecoveredTornBatches?,
        descriptorMatches: (String, FileDescriptor) -> Boolean = ::descriptorMatches): Boolean = synchronized(mutationLock) {
        val root = referenceRoot(file)
        if (batchRemovalBarriers.values.any { it == root }) return@synchronized true
        when (storagePathState(root)) {
            StoragePathState.MISSING -> false
            StoragePathState.UNAVAILABLE -> throw IOException("PCM reference root unavailable")
            StoragePathState.PRESENT -> {
                requireDirectory(root)
                val liveTarget = if (livePublications.keys.any { File(it).parentFile == root }) file else null
                val membership = referenceRootCheck(root, liveTarget, recoveredTornBatches)
                if (membership.unknown) return@synchronized true
                if (membership.tornBatches.any { it.protects(file) }) return@synchronized true
                for (batch in membership.batches) {
                    val proofs = try { DurablePcmBatchReferences.read(batch, descriptorMatches) }
                    catch (_: IOException) { return@synchronized true }
                    if (file.absolutePath in proofs) return@synchronized true
                }
                val refs = File(root, file.name)
                when (storagePathState(refs)) {
                    StoragePathState.MISSING -> false
                    StoragePathState.UNAVAILABLE -> throw IOException("PCM references unavailable")
                    StoragePathState.PRESENT -> {
                        requireDirectory(refs)
                        Files.newDirectoryStream(refs.toPath()).use { it.iterator().hasNext() }
                    }
                }
            }
        }
    }
    private data class ReferenceRootCheck(
        val revision: String?, val unknown: Boolean, val batches: List<File>,
        val recovered: RecoveredTornBatches?, val tornBatches: List<RecoveredTornBatch>,
    )
    private val referenceRootChecks = mutableMapOf<String, ReferenceRootCheck>()
    private fun referenceRootCheck(root: File, liveTarget: File?, recovered: RecoveredTornBatches?): ReferenceRootCheck {
        val identity = resolveDirectoryIdentity(root)
        val revision = referenceRootRevision(root, identity)
        val cached = referenceRootChecks[root.absolutePath]
        // A live writer can retire without changing the directory (failed sync). Never
        // reuse or publish a cache result that depended on that process-local exception.
        if (liveTarget == null && revision != null && cached != null && cached.revision == revision &&
            cached.recovered === recovered) return cached
        val batches = ArrayList<File>()
        val tornBatches = ArrayList<RecoveredTornBatch>()
        var batchEntries = 0
        val unknown = Files.newDirectoryStream(root.toPath()).use { entries ->
            entries.any { entry ->
                val name = entry.fileName.toString()
                if (DurablePcmBatchReferences.isBatchName(name)) {
                    batches += entry.toFile()
                    ++batchEntries > DurableSaveJournal.MAX_JOBS || resolveFileIdentity(entry.toFile()).isBlank()
                } else if (name.endsWith(".pending") && DurablePcmBatchReferences.isBatchName(name.removeSuffix(".pending"))) {
                    val marker = entry.toFile()
                    val known = recovered?.batches?.get(marker.absolutePath)
                    if (liveTarget != null && livePublicationExcludes(marker, liveTarget)) {
                        ++batchEntries > DurableSaveJournal.MAX_JOBS
                    } else if (known != null && !livePublications.containsKey(marker.absolutePath)) {
                        tornBatches += known
                        ++batchEntries > DurableSaveJournal.MAX_JOBS
                    } else true
                } else !SaveSegmentWire.validName(name, SaveSegmentWire.CHUNK) || resolveDirectoryIdentity(entry.toFile()).isBlank()
            }
        }
        if (!fileIdentityMatches(identity, resolveDirectoryIdentity(root)) ||
            (revision != null && revision != referenceRootRevision(root, identity))) {
            throw IOException("PCM reference membership changed")
        }
        if (referenceRootChecks.size >= DurableSaveJournal.MAX_JOBS && root.absolutePath !in referenceRootChecks) referenceRootChecks.clear()
        val result = ReferenceRootCheck(revision, unknown, batches, recovered, tornBatches)
        if (liveTarget == null) referenceRootChecks[root.absolutePath] = result
        return result
    }
    private fun referenceRootRevision(root: File, identity: String): String? = runCatching {
        val stat = android.system.Os.lstat(root.absolutePath)
        if (stat.st_ino == 0L) null else "$identity:${stat.st_ctim.tv_sec}:${stat.st_ctim.tv_nsec}"
    }.getOrNull()

    internal fun referenceFile(directory: File, proof: ObjectProof): File = synchronized(mutationLock) {
        SaveSegmentWire.requireOwner(directory.name)
        val source = checkedSourcePath(proof.sourcePath)
        val batch = DurablePcmBatchReferences.file(referenceRoot(source), directory.name)
        if (storagePathState(batch) != StoragePathState.MISSING ||
            storagePathState(File(batch.parentFile, batch.name + ".pending")) != StoragePathState.MISSING ||
            batch.absolutePath in batchRemovalBarriers) return@synchronized batch
        File(File(referenceRoot(source), source.name), directory.name)
    }
    private fun referenceRoot(source: File): File = File(requireNotNull(source.parentFile.parentFile), "durable-pcm-refs")
    private fun markerBytes(jobId: String, proof: ObjectProof): ByteArray =
        ("reverb-pcm-reference-v1\n$jobId\n${proof.name}\n${proof.sourcePath}\n${proof.identity}\n" +
            "${proof.payloadOffset}\n${proof.payloadBytes}\n${proof.checksum}\n${proof.sourceDirectoryIdentity}\n${proof.storeDirectoryIdentity}\n").toByteArray(Charsets.UTF_8)
    private fun requireReference(file: File, directory: File, proof: ObjectProof,
        descriptorMatches: (String, FileDescriptor) -> Boolean) {
        if (DurablePcmBatchReferences.isBatchName(file.name)) {
            if (DurablePcmBatchReferences.read(file, descriptorMatches)[proof.sourcePath] != proof) {
                throw IOException("PCM batch reference proof mismatch")
            }
        } else requireMarker(file, markerBytes(directory.name, proof), descriptorMatches)
    }
    private fun requireMarker(file: File, expected: ByteArray,
        descriptorMatches: (String, FileDescriptor) -> Boolean = ::descriptorMatches) {
        val identity = resolveFileIdentity(file).takeIf(String::isNotBlank) ?: throw IOException("PCM reference unavailable")
        RandomAccessFile(file, "r").use { input ->
            if (input.length() != expected.size.toLong() || !descriptorMatches(identity, input.fd)) throw IOException("PCM reference changed")
            val bytes = ByteArray(expected.size)
            input.readFully(bytes)
            if (!bytes.contentEquals(expected) || !fileIdentityMatches(identity, resolveFileIdentity(file)) ||
                !descriptorMatches(identity, input.fd)) throw IOException("PCM reference proof mismatch")
        }
    }
    internal fun trimSourcePathCache() = sourcePaths.trim()

    internal fun checkedSourcePath(path: String): File = sourcePaths.resolve(path)

    private fun validateSourcePath(path: String): File {
        if (!SaveSegmentWire.validName(path, SaveSegmentWire.SOURCE)) throw IOException("Invalid PCM source path")
        return File(path)
    }
    internal fun validateSourceAuthority(directory: File, proof: ObjectProof) {
        val source = checkedSourcePath(proof.sourcePath)
        val chunks = requireNotNull(source.parentFile)
        val store = requireNotNull(chunks.parentFile)
        val journalParent = requireNotNull(directory.parentFile.parentFile)
        val allowedParents = if (journalParent.name == "no_backup") {
            setOf(journalParent, File(journalParent.parentFile, "files"))
        } else setOf(journalParent)
        if (store.parentFile !in allowedParents ||
            !fileIdentityMatches(proof.sourceDirectoryIdentity, resolveDirectoryIdentity(chunks)) ||
            !fileIdentityMatches(proof.storeDirectoryIdentity, resolveDirectoryIdentity(store))) {
            throw IOException("PCM source directory authority changed")
        }
    }

    private fun validateBatchSourceAuthority(directory: File, proofs: List<ObjectProof>) {
        val first = proofs.first()
        val chunks = checkedSourcePath(first.sourcePath).parentFile
        if (proofs.any { checkedSourcePath(it.sourcePath).parentFile != chunks ||
                it.sourceDirectoryIdentity != first.sourceDirectoryIdentity ||
                it.storeDirectoryIdentity != first.storeDirectoryIdentity }) {
            throw IOException("PCM batch directory authorities disagree")
        }
        validateSourceAuthority(directory, first)
    }

    private fun descriptorMatches(identity: String, fd: FileDescriptor): Boolean =
        fileDescriptorIdentityMatches(identity, resolveFileDescriptorIdentity(fd))

    private fun requireDirectory(directory: File) {
        if (resolveDirectoryIdentity(directory).isBlank()) throw IOException("PCM reference directory unavailable")
    }
    private fun ensureDirectory(directory: File) {
        if (storagePathState(directory) == StoragePathState.MISSING && !directory.mkdir()) throw IOException("Cannot create PCM references")
        requireDirectory(directory)
    }

    internal fun ownedFile(directory: File, name: String): File {
        val file = pinnedFilePath(directory, name)
        if (resolveDirectoryIdentity(directory).isBlank()) throw IOException("Save directory unavailable")
        return file
    }

    internal fun pinnedFilePath(directory: File, name: String): File {
        if (!SaveSegmentWire.validName(name, SaveSegmentWire.PIN)) throw IOException("Invalid save pin name")
        return File(directory, name)
    }
}

/** Caches only lexical validation; every file/directory identity observation remains fresh. */
internal class BoundedSourcePathSyntaxCache(
    private val maxEntries: Int,
    private val maxPathBytes: Long,
    private val validate: (String) -> File,
) {
    init { require(maxEntries > 0 && maxPathBytes > 0) }
    private val lock = Any()
    private var paths = LinkedHashMap<String, File>(16, 0.75f, true)
    private var retainedPathBytes = 0L

    private var trimGeneration = 0L

    fun trim() = synchronized(lock) {
        // Drop the table itself. Clearing all entries would retain its high-water capacity.
        if (paths.isNotEmpty()) paths = LinkedHashMap(16, 0.75f, true)
        retainedPathBytes = 0
        trimGeneration++
        Unit
    }

    fun resolve(path: String): File {
        val generation = synchronized(lock) {
            paths[path]?.let { return it }
            trimGeneration
        }
        // No normalization, callbacks, storage observations or mutation-lock acquisition
        // run while holding the cache lock.
        val file = validate(path)
        val bytes = retainedBytes(path, file)
        if (bytes > maxPathBytes) return file
        return synchronized(lock) {
            if (generation != trimGeneration) return@synchronized file
            paths[path]?.let { return@synchronized it }
            while (paths.size >= maxEntries || retainedPathBytes > maxPathBytes - bytes) {
                val iterator = paths.entries.iterator()
                val oldest = iterator.next()
                retainedPathBytes -= retainedBytes(oldest.key, oldest.value)
                iterator.remove()
            }
            paths[path] = file
            retainedPathBytes += bytes
            file
        }
    }

    private fun retainedBytes(path: String, file: File): Long =
        path.length.toLong() * 2L + if (file.path === path) 0L else file.path.length.toLong() * 2L
}
