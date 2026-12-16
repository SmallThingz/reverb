package app.smallthingz.reverb

import app.smallthingz.reverb.DurablePinProgram.Effect as Pin
import app.smallthingz.reverb.DurablePinProgram.Operation as Publication
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.CRC32

internal class InvalidDurableSaveManifest(message: String, cause: Throwable? = null) : IOException(message, cause)

internal object SaveSegmentWire {
    init { System.loadLibrary("reverb_file_move") }
    const val OWNER = 0
    const val BATCH = 1
    const val PIN = 2
    const val CHUNK = 3
    const val SOURCE = 4
    external fun output(stage: Int, target: Boolean, staged: Boolean, published: Boolean, bytes: Long): Int
    external fun access(stage: Int, action: Int, creation: Boolean, target: Boolean, proof: Boolean): Boolean
    external fun validName(name: String, kind: Int): Boolean
    external fun validProof(name: String, identity: String, offset: Long, bytes: Long,
        directoryLength: Int, storeLength: Int): Boolean
    fun requireOwner(id: String, message: String = "Invalid PCM reference owner") {
        if (!validName(id, OWNER)) throw IOException(message)
    }
    const val BYTES = 114
    const val FIELDS = 18
    external fun encodeTail(bytes: ByteArray, fields: LongArray): Boolean
    external fun decodeTail(bytes: ByteArray, fields: LongArray): Int
    const val SLAB_ROWS = 16
    const val SEGMENT_WORDS = FIELDS + 2
    external fun decodeSegments(bytes: ByteArray, start: Int, limit: Int, remaining: Int, fields: LongArray): Long
}

internal enum class DurableSaveStage(val code: Int) {
    PINNING(1), QUEUED(2), WRITING(3), VERIFIED(4), PUBLISHING(5), PUBLISHED(6), COMPLETE(7), FAILED(8), CANCELLED(9);
    companion object {
        fun decode(code: Int) = entries.firstOrNull { it.code == code }
            ?: throw IOException("Unknown durable save stage")
    }
}

internal data class DurableSaveRequest(
    val name: String, val directoryId: String, val format: ExportFormat, val codec: ExportCodec,
    val sampleRate: Int, val channelCount: Int, val sampleFormat: PcmSampleFormat, val flacCompression: Int,
)

internal data class DurableSaveRecord(
    val id: String, val stage: DurableSaveStage, val request: DurableSaveRequest,
    val source: DurablePcmPins.Snapshot, val error: String = "",
    val output: RecordingOutputTarget? = null, val fingerprint: StableOutputFingerprint? = null,
    val creationName: String = "",
    val materializedDurationMillis: Long = 0L,
) {
    fun pending(phase: SavePhase, progress: Float? = null) = PendingSave(id, request.name,
        source.range.startedAtMillis, (source.range.durationSeconds * 1000.0).toLong(), phase, progress,
        error.takeIf(String::isNotEmpty), output?.takeIf { !it.staging }?.id,
        publishedRecordingIdentity = output?.takeIf { !it.staging }?.publishedIdentity?.takeIf(String::isNotBlank))
}

/** Bounded wire body with one final copy, including the existing big-endian CRC trailer. */
internal class DurableSaveManifestBuffer(
    maxBytes: Int = DurableSaveJournal.MAX_MANIFEST_BYTES,
    private val message: String = "Save manifest too large",
) : ByteArrayOutputStream() {
    private val bodyLimit = maxBytes - 8
    override fun write(value: Int) {
        if (size() >= bodyLimit) throw IOException(message)
        super.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > bodyLimit - size()) throw IOException(message)
        super.write(bytes, offset, length)
    }

    fun finishWithChecksum(): ByteArray {
        if (count > bodyLimit) throw IOException(message)
        val checksum = CRC32().apply { update(buf, 0, count) }.value
        return ByteArray(count + 8).also { result ->
            System.arraycopy(buf, 0, result, 0, count)
            for (index in 0 until 8) result[count + index] = (checksum ushr ((7 - index) * 8)).toByte()
        }
    }
}

/** One bounded atomic manifest owns PCM links and the associated output transaction. */
internal class DurableSaveJournal(
    private val root: File,
    private val descriptorMatches: (String, FileDescriptor) -> Boolean = { identity, descriptor ->
        fileDescriptorIdentityMatches(identity, resolveFileDescriptorIdentity(descriptor))
    },
    private val directorySync: (File) -> Unit = ::forceRecordingDirectoryDurable,
) {
    companion object {
        const val MAX_JOBS = 128
        const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        private const val MAGIC = 0x5256534A
        private const val VERSION = 2
        private const val READ_INTERRUPTED_PINS = 0
        private const val PRESERVE_WRITING = 1
        private const val RETIRE_TERMINAL = 2
    }

    private fun DurableSaveRecord.admits(action: Int) =
        SaveSegmentWire.access(stage.code, action, creationName.isNotEmpty(), output != null, fingerprint != null)

    fun directory(id: String): File {
        SaveSegmentWire.requireOwner(id, "Invalid save identity")
        return File(root, id)
    }

    data class DirectoryReservation(val directory: File, val directoryIdentity: String, val rootIdentity: String)

    fun createDirectory(id: String, onReserved: (DirectoryReservation) -> Unit = {}): File {
        lateinit var rootIdentity: String
        lateinit var directory: File
        DurablePinProgram.run(Publication.RESERVE) { op, _ ->
            when (op) {
                Pin.ROOT_MISSING -> return@run if (storagePathState(root) == StoragePathState.MISSING) 1 else 0
                Pin.CREATE_ROOT -> if (!root.mkdir()) throw IOException("Cannot create save journal")
                Pin.ROOT_IDENTITY -> { rootIdentity = requireDirectory(root) }
                Pin.FORCE_PARENT -> directorySync(root.parentFile ?: throw IOException("Missing journal parent"))
                Pin.CHECK_CAPACITY -> if (rootEntries().size >= MAX_JOBS) throw IOException("Too many pending saves")
                Pin.RESOLVE_DIRECTORY -> { directory = this.directory(id) }
                Pin.EXCLUSIVE_MKDIR -> if (!directory.mkdir()) throw IOException("Cannot reserve save identity")
                Pin.RETURN_RESERVATION -> onReserved(DirectoryReservation(directory, requireDirectory(directory), rootIdentity))
                Pin.FORCE_ROOT -> directorySync(root)
                else -> error("Invalid save-directory reservation effect")
            }
            1
        }
        return directory
    }

    /** Only the current admission's observed exclusive mkdir authorizes this caught-failure cleanup. */
    fun abandonEmptyReservation(reservation: DirectoryReservation) {
        val directory = reservation.directory
        DurablePinProgram.run(Publication.ABANDON) { op, _ ->
            when (op) {
                Pin.CHECK_RESERVATION_PATH -> if (this.directory(directory.name) != directory) {
                    throw IOException("Save reservation parent changed")
                }
                Pin.CHECK_RESERVATION_ROOT -> if (!fileIdentityMatches(reservation.rootIdentity, requireDirectory(root))) {
                    throw IOException("Save reservation parent changed")
                }
                Pin.CHECK_RESERVATION_DIRECTORY -> if (!fileIdentityMatches(reservation.directoryIdentity, requireDirectory(directory))) {
                    throw IOException("Save reservation directory changed")
                }
                Pin.CHECK_EMPTY -> if (Files.newDirectoryStream(directory.toPath()).use { it.iterator().hasNext() }) {
                    throw IOException("Save reservation contains recovery evidence")
                }
                Pin.REPEAT_DIRECTORY_IDENTITY -> if (!fileIdentityMatches(reservation.directoryIdentity, requireDirectory(directory))) {
                    throw IOException("Save reservation changed before retirement")
                }
                Pin.REPEAT_ROOT_IDENTITY -> if (!fileIdentityMatches(reservation.rootIdentity, requireDirectory(root))) {
                    throw IOException("Save reservation changed before retirement")
                }
                Pin.REMOVE_DIRECTORY -> Files.delete(directory.toPath())
                Pin.FORCE_ROOT -> directorySync(root)
                else -> error("Invalid save-directory abandonment effect")
            }
            1
        }
    }

    fun write(record: DurableSaveRecord) {
        val directory = directory(record.id)
        requireDirectory(directory)
        val payload = encode(record)
        validateEncoded(payload, directory)
        val target = File(directory, "manifest")
        when (storagePathState(target)) {
            StoragePathState.MISSING -> Unit
            StoragePathState.PRESENT -> if (resolveFileIdentity(target).isBlank()) {
                throw IOException("Save manifest backing is not a regular file")
            }
            StoragePathState.UNAVAILABLE -> throw IOException("Save manifest backing is unavailable")
        }
        val temporary = File(directory, "manifest.new")
        if (storagePathState(temporary) != StoragePathState.MISSING) throw IOException("Unresolved save manifest publication")
        Files.createFile(temporary.toPath())
        val createdIdentity = resolveFileIdentity(temporary)
        RandomAccessFile(temporary, "rw").use { output ->
            if (!descriptorMatches(createdIdentity, output.fd) || output.length() != 0L) {
                throw IOException("Save manifest object changed before write")
            }
            output.write(payload)
            output.fd.sync()
            val writtenIdentity = resolveFileIdentity(temporary)
            if (!sameFileObjectAcrossRename(createdIdentity, writtenIdentity) ||
                !descriptorMatches(writtenIdentity, output.fd)) {
                throw IOException("Save manifest object changed during write")
            }
        }
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        directorySync(directory)
    }

    /** Keep the pre-retry manifest as evidence, outside the live job and pin indexes. */
    fun preserveWritingManifest(record: DurableSaveRecord) {
        require(record.admits(PRESERVE_WRITING))
        val directory = directory(record.id)
        val manifest = File(directory, "manifest")
        val payload = readManifestBytes(directory, "manifest")
        if (decode(payload, directory) != record) throw IOException("Interrupted save manifest changed before preservation")
        val expected = java.security.MessageDigest.getInstance("SHA-256").digest(payload)
        val archive = preservationDirectory()
        val receipt = File(archive, "${record.id}-${expected.toHexString()}.manifest")
        // Journal updates always replace the manifest atomically. A hard link preserves
        // these exact immutable bytes even if the process dies before requeueing.
        try {
            Files.createLink(receipt.toPath(), manifest.toPath())
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            // Replaying a crash at the link/barrier boundary revalidates the existing receipt.
        }
        val identity = resolveFileIdentity(receipt)
        FileInputStream(receipt).use {
            if (identity.isBlank() || !descriptorMatches(identity, it.fd) || it.channel.size() != payload.size.toLong() ||
                !sha256Exact(it, payload.size.toLong()).sha256.contentEquals(expected) ||
                !fileIdentityMatches(identity, resolveFileIdentity(receipt))
            ) throw IOException("Interrupted staging receipt does not match the job")
        }
        directorySync(archive)
    }

    data class Recovery(val failures: Map<String, String>, val presentIds: Set<String> = emptySet())

    fun recoverEach(onRecord: (DurableSaveRecord) -> Unit): Recovery = recoverEach(onRecord, { _, _ -> })

    /** Ephemeral presentation observer; never persisted and never authoritative for recovery. */
    fun recoverEach(onRecord: (DurableSaveRecord) -> Unit,
        onFailure: (String, Exception) -> Unit): Recovery {
        if (storagePathState(root) == StoragePathState.MISSING) {
            val parent = root.parentFile ?: throw IOException("Missing save journal parent")
            requireDirectory(parent)
            directorySync(parent)
            if (storagePathState(root) != StoragePathState.MISSING) throw IOException("Save journal changed during absence proof")
            return Recovery(emptyMap())
        }
        val rootIdentity = requireDirectory(root)
        directorySync(root)
        val directories = rootEntries()
        if (!fileIdentityMatches(rootIdentity, resolveDirectoryIdentity(root))) throw IOException("Save journal root changed")
        val failures = linkedMapOf<String, String>()
        for (directory in directories) {
            try {
                if (directory(directory.name) != directory) throw IOException("Invalid save journal child")
                val directoryIdentity = requireDirectory(directory)
                val empty = Files.newDirectoryStream(directory.toPath()).use { !it.iterator().hasNext() }
                if (empty) {
                    if (!fileIdentityMatches(directoryIdentity, resolveDirectoryIdentity(directory))) {
                        throw IOException("Empty save directory changed before retirement")
                    }
                    Files.delete(directory.toPath())
                    directorySync(root)
                    continue
                }
                recoverPublication(directory)
                onRecord(read(directory))
            } catch (error: Exception) {
                failures[directory.name] = error.message ?: "Save journal unavailable"
                try { onFailure(directory.name, error) }
                catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
                catch (observerFailure: Exception) {
                    if (observerFailure !== error) error.addSuppressed(observerFailure)
                    try { android.util.Log.w("DurableSaveJournal", "Recovery failure presentation failed", error) }
                    catch (_: Exception) { /* An unavailable diagnostic sink cannot change recovery. */ }
                }
            }
        }
        val presentIds = linkedSetOf<String>()
        for (child in rootEntries()) presentIds.add(child.name)
        directorySync(root)
        if (!fileIdentityMatches(rootIdentity, resolveDirectoryIdentity(root))) throw IOException("Save journal root changed")
        val initialIds = HashSet<String>()
        for (child in directories) initialIds.add(child.name)
        for (id in presentIds) if (id !in initialIds) failures[id] = "Save journal membership changed during recovery"
        failures.keys.retainAll(presentIds)
        return Recovery(failures, presentIds)
    }

    fun read(id: String): DurableSaveRecord {
        val directory = directory(id)
        requireDirectory(directory)
        recoverPublication(directory)
        return read(directory)
    }

    /** Cold store recovery may read a pin plan without publishing or retiring journal state. */
    fun readInterruptedPinPlan(id: String): List<DurablePcmPins.ObjectProof>? {
        val directory = directory(id)
        val rootIdentity = requireDirectory(root)
        val directoryIdentity = requireDirectory(directory)
        val temporary = File(directory, "manifest.new")
        if (storagePathState(temporary) != StoragePathState.MISSING) return null
        val record = read(directory)
        if (!record.admits(READ_INTERRUPTED_PINS) ||
            storagePathState(temporary) != StoragePathState.MISSING ||
            !fileIdentityMatches(rootIdentity, resolveDirectoryIdentity(root)) ||
            !fileIdentityMatches(directoryIdentity, resolveDirectoryIdentity(directory))) return null
        return record.source.objects
    }

    private fun recoverPublication(directory: File) {
        val temporary = File(directory, "manifest.new")
        if (storagePathState(temporary) == StoragePathState.MISSING) return
        try {
            read(directory, "manifest.new")
        } catch (invalid: InvalidDurableSaveManifest) {
            read(directory)
            preserveInvalidCandidate(directory, temporary)
            return
        }
        val target = File(directory, "manifest")
        if (storagePathState(target) != StoragePathState.MISSING) read(directory)
        val preparedIdentity = resolveFileIdentity(temporary)
        RandomAccessFile(temporary, "rw").use {
            if (!descriptorMatches(preparedIdentity, it.fd)) {
                throw IOException("Save manifest changed before recovery barrier")
            }
            it.fd.sync()
            if (!fileIdentityMatches(preparedIdentity, resolveFileIdentity(temporary))) {
                throw IOException("Save manifest changed during recovery barrier")
            }
        }
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        directorySync(directory)
    }

    private fun preservationDirectory(): File {
        val preserved = File(root.parentFile, "durable-save-preserved")
        if (storagePathState(preserved) == StoragePathState.MISSING && !preserved.mkdir()) {
            throw IOException("Cannot preserve interrupted save manifest")
        }
        requireDirectory(preserved)
        directorySync(requireNotNull(preserved.parentFile))
        return preserved
    }

    private fun preserveInvalidCandidate(directory: File, temporary: File) {
        val sourceIdentity = resolveFileIdentity(temporary).takeIf(String::isNotBlank)
            ?: throw IOException("Invalid save candidate identity unavailable")
        RandomAccessFile(temporary, "rw").use { source ->
            if (!descriptorMatches(sourceIdentity, source.fd)) throw IOException("Invalid save candidate changed before preservation")
            source.fd.sync()
            if (!fileIdentityMatches(sourceIdentity, resolveFileIdentity(temporary)) ||
                !descriptorMatches(sourceIdentity, source.fd)) throw IOException("Invalid save candidate changed during preservation")
        }
        val preserved = preservationDirectory()
        val target = File(preserved, "${directory.name}-${UUID.randomUUID()}.manifest")
        Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        if (!sameFileObjectAcrossRename(sourceIdentity, resolveFileIdentity(target)) ||
            storagePathState(temporary) != StoragePathState.MISSING) {
            throw IOException("Interrupted save manifest preservation is uncertain")
        }
        directorySync(preserved)
        directorySync(directory)
    }

    private fun read(directory: File, name: String = "manifest"): DurableSaveRecord =
        decode(readManifestBytes(directory, name), directory)

    private fun readManifestBytes(directory: File, name: String): ByteArray {
        val file = File(directory, name)
        val identity = resolveFileIdentity(file).takeIf(String::isNotBlank)
            ?: throw IOException("Save manifest unavailable")
        return FileInputStream(file).use { input ->
            if (!descriptorMatches(identity, input.fd)) {
                throw IOException("Save manifest changed before read")
            }
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, MAX_MANIFEST_BYTES + 1 - output.size()))
                if (count < 0) break
                output.write(buffer, 0, count)
                if (output.size() > MAX_MANIFEST_BYTES) throw InvalidDurableSaveManifest("Save manifest too large")
            }
            if (!descriptorMatches(identity, input.fd) ||
                !fileIdentityMatches(identity, resolveFileIdentity(file))) throw IOException("Save manifest changed during read")
            output.toByteArray()
        }
    }

    fun retire(record: DurableSaveRecord) {
        releasePins(record)
        retireMetadata(record)
    }

    // Each effect needs its own fresh read. A previous pin release is not metadata authority.
    private fun terminalDirectory(record: DurableSaveRecord): File {
        if (!record.admits(RETIRE_TERMINAL)) throw IOException("Save has no terminal cleanup authority")
        val directory = directory(record.id)
        requireTerminalOwnership(record, read(directory))
        return directory
    }

    fun releasePins(record: DurableSaveRecord) {
        val directory = terminalDirectory(record)
        DurablePcmPins.release(directory, record.source.objects)
    }

    fun retireMetadata(record: DurableSaveRecord) {
        val directory = terminalDirectory(record)
        if (record.source.objects.any { DurablePcmPins.hasReference(directory, it) }) {
            throw IOException("Save source pins remain owned")
        }
        Files.delete(File(directory, "manifest").toPath())
        directorySync(directory)
        Files.delete(directory.toPath())
        directorySync(root)
    }

    private fun requireTerminalOwnership(expected: DurableSaveRecord, durable: DurableSaveRecord) {
        val first = expected.fingerprint
        val second = durable.fingerprint
        val sameFingerprint = if (first == null || second == null) first == null && second == null else
            copyDigestMatches(first.digest, second.digest) && first.fileKey == second.fileKey &&
                first.providerIdentity == second.providerIdentity
        if (expected.id != durable.id || expected.stage != durable.stage || expected.request != durable.request ||
            expected.source.objects != durable.source.objects || expected.output != durable.output || !sameFingerprint) {
            throw IOException("Save cleanup no longer owns the durable terminal record")
        }
    }

    private fun requireDirectory(directory: File): String = resolveDirectoryIdentity(directory).takeIf(String::isNotBlank)
        ?: throw IOException("Save journal is not a trustworthy directory")

    private fun rootEntries(): List<File> {
        val entries = ArrayList<File>()
        Files.newDirectoryStream(root.toPath()).use { stream ->
            for (entry in stream) {
                if (entries.size >= MAX_JOBS) throw IOException("Save journal exceeds job limit")
                entries += entry.toFile()
            }
        }
        return entries
    }

    internal fun encode(record: DurableSaveRecord): ByteArray {
        val body = DurableSaveManifestBuffer()
        DataOutputStream(body).use { out ->
            out.writeInt(MAGIC); out.writeInt(VERSION); out.text(record.id); out.writeByte(record.stage.code)
            with(record.request) {
                out.text(name); out.text(directoryId); out.writeByte(format.storageCode.toInt())
                out.writeByte(codec.storageCode.toInt()); out.writeInt(sampleRate); out.writeInt(channelCount)
                out.writeByte(sampleFormat.storageCode.toInt()); out.writeInt(flacCompression)
            }
            out.text(record.error)
            out.text(record.creationName)
            out.writeLong(record.materializedDurationMillis)
            val sourceCount = record.source.objects.size
            if (sourceCount !in 1..DurablePcmPins.MAX_OBJECTS) throw IOException("Invalid save pin count")
            val sourceDirectory = directory(record.id)
            val sourceNames = HashMap<String, String>(sourceCount * 4 / 3 + 1)
            for (proof in record.source.objects) {
                sourceNames[DurablePcmPins.sourceFile(sourceDirectory, proof).absolutePath] = proof.name
            }
            with(record.source.range) {
                val segmentWire = SegmentWireScratch()
                out.writeLong(startedAtMillis); out.writeLong(endedAtMillis); out.writeDouble(durationSeconds)
                out.segments(segments, sourceNames, segmentWire)
                out.segments(leadingContext, sourceNames, segmentWire)
                out.segments(trailingContext, sourceNames, segmentWire)
            }
            out.writeInt(sourceCount)
            record.source.objects.forEach { proof ->
                out.text(proof.name); out.text(proof.identity); out.writeLong(proof.payloadOffset)
                out.writeLong(proof.payloadBytes); out.writeInt(proof.checksum); out.text(proof.sourcePath); out.text(proof.sourceDirectoryIdentity); out.text(proof.storeDirectoryIdentity)
            }
            out.writeBoolean(record.output != null)
            record.output?.let { target ->
                out.text(target.id); out.text(target.displayName); out.text(target.mimeType)
                out.writeInt(target.storageType.storageCode.toInt()); out.text(target.directoryId); out.writeLong(target.startedAtMillis)
                out.writeBoolean(target.staging); out.text(target.stagingDisplayName); out.text(target.stagingIdentity)
                out.text(target.publishedIdentity)
            }
            out.writeBoolean(record.fingerprint != null)
            record.fingerprint?.let { fingerprint ->
                if (fingerprint.digest.sha256.size != 32) throw IOException("Invalid output digest")
                out.writeLong(fingerprint.digest.byteCount); out.write(fingerprint.digest.sha256)
                out.text(fingerprint.fileKey.orEmpty()); out.text(fingerprint.providerIdentity.orEmpty())
            }
        }
        return body.finishWithChecksum()
    }

    private fun DataOutputStream.text(value: String) {
        if (value.length > 8192) throw IOException("Oversized save field")
        writeUTF(value)
    }

    internal fun decode(bytes: ByteArray, directory: File): DurableSaveRecord =
        requireNotNull(parse(bytes, directory, materialize = true))

    internal fun validateEncoded(bytes: ByteArray, directory: File) {
        parse(bytes, directory, materialize = false)
    }

    private fun parse(bytes: ByteArray, directory: File, materialize: Boolean): DurableSaveRecord? = try {
        decodeChecked(bytes, directory, materialize)
    } catch (invalid: IOException) {
        throw InvalidDurableSaveManifest(invalid.message ?: "Invalid save manifest", invalid)
    } catch (invalid: RuntimeException) {
        throw InvalidDurableSaveManifest("Invalid save manifest", invalid)
    }

    private fun decodeChecked(bytes: ByteArray, directory: File, materialize: Boolean): DurableSaveRecord? {
        if (bytes.size !in 16..MAX_MANIFEST_BYTES) throw IOException("Invalid save manifest size")
        val payloadSize = bytes.size - 8
        val expected = DataInputStream(ByteArrayInputStream(bytes, payloadSize, 8)).readLong()
        if (CRC32().apply { update(bytes, 0, payloadSize) }.value != expected) throw IOException("Save manifest checksum mismatch")
        return DataInputStream(ByteArrayInputStream(bytes, 0, payloadSize)).use { input ->
            if (input.readInt() != MAGIC) throw IOException("Unsupported save manifest")
            val version = input.readInt()
            if (version !in 1..VERSION) throw IOException("Unsupported save manifest")
            val id = input.text()
            if (directory(id) != directory) throw IOException("Save manifest identity mismatch")
            val stage = DurableSaveStage.decode(input.readUnsignedByte())
            val request = DurableSaveRequest(input.text(), input.text(),
                ExportFormat.fromStorageCode(input.readUnsignedByte()) ?: throw IOException("Invalid save format"),
                ExportCodec.fromStorageCode(input.readUnsignedByte()) ?: throw IOException("Invalid save codec"),
                input.readInt(), input.readInt(),
                PcmSampleFormat.fromStorageCode(input.readUnsignedByte()) ?: throw IOException("Invalid save sample format"),
                input.readInt())
            if (request.sampleRate !in 1..384000 || request.channelCount !in 1..2 || !validFlacCompression(request.flacCompression)) {
                throw IOException("Invalid save output geometry")
            }
            val error = input.text()
            val creationName = input.text()
            val materializedDurationMillis = input.readLong()
            if (materializedDurationMillis < 0L) throw IOException("Invalid materialized save duration")
            val start = input.readLong(); val end = input.readLong(); val duration = input.readDouble()
            // Wall clocks can move backwards between chunks; PCM duration is frame-derived.
            if (start < 0 || end < 0 || !duration.isFinite() || duration <= 0) throw IOException("Invalid save time")
            val segmentWire = SegmentWireReader(bytes, payloadSize, directory)
            val encodedRange = FrozenPcmRange(segmentWire.read(input), segmentWire.read(input),
                segmentWire.read(input), start, end, duration)
            if (encodedRange.segments.isEmpty()) throw IOException("Empty save source")
            val count = input.count()
            if (count == 0) throw IOException("Unpinned save source")
            val proofs = List(count) {
                val name = input.text(); DurablePcmPins.pinnedFilePath(directory, name)
                DurablePcmPins.ObjectProof(name, input.text(), input.readLong(), input.readLong(), input.readInt(),
                    if (version >= 2) input.text().also { if (it.isNotEmpty()) DurablePcmPins.checkedSourcePath(it) } else "",
                    if (version >= 2) input.text() else "", if (version >= 2) input.text() else "")
            }
            for (p in proofs) if (p.sourcePath.isNotEmpty() &&
                (p.sourceDirectoryIdentity.isBlank() || p.storeDirectoryIdentity.isBlank()))
                throw IOException("Save source directory proof missing")
            val originalPaths = HashSet<String>()
            val proofByName = HashMap<String, DurablePcmPins.ObjectProof>(count * 4 / 3 + 1)
            for (p in proofs) {
                if (p.sourcePath.isNotEmpty() && !originalPaths.add(p.sourcePath))
                    throw IOException("Duplicate referenced PCM object")
                proofByName[p.name] = p
            }
            if (proofByName.size != count) throw IOException("Duplicate save source")
            val segmentGroups = arrayOf(encodedRange.segments, encodedRange.leadingContext, encodedRange.trailingContext)
            for (group in segmentGroups) for (segment in group) {
                if (segment.record.file.name !in proofByName) throw IOException("Unowned save source")
            }
            val recordsByName = HashMap<String, PersistentAudioChunkStore.ChunkRecord>()
            for (group in segmentGroups) {
                for (segment in group) {
                    val source = segment.record
                    val name = source.file.name
                    val proof = requireNotNull(proofByName[name])
                    if (proof.sourcePath.isNotEmpty() && File(proof.sourcePath).name != source.id.toString()) {
                        throw IOException("Save source id disagrees with original pathname")
                    }
                    if (proof.identity.isBlank() || proof.payloadOffset != source.payloadOffsetBytes ||
                        proof.payloadBytes != source.payloadBytes || proof.checksum != source.payloadChecksum) {
                        throw IOException("Save pin proof disagrees with source geometry")
                    }
                    Math.addExact(proof.payloadOffset, proof.payloadBytes)
                    val previous = recordsByName.putIfAbsent(name, source)
                    if (previous != null && previous != source) throw IOException("Conflicting save object geometry")
                }
            }
            if (recordsByName.keys != proofByName.keys) throw IOException("Save manifest contains unreferenced pins")
            val target = if (input.readBoolean()) {
                val targetId = input.text(); val name = input.text(); val mime = input.text()
                val storage = RecordingStorageType.fromStorageCode(input.readInt()) ?: throw IOException("Invalid output storage")
                val parent = input.text(); val timestamp = input.readLong(); val staging = input.readBoolean()
                if (!recordingStorageIdIsValid(storage, targetId)) throw IOException("Invalid output identity")
                RecordingOutputTarget(targetId, name, mime, storage, parent, timestamp,
                    file = if (storage == RecordingStorageType.FILE) File(targetId) else null,
                    uri = if (storage != RecordingStorageType.FILE) android.net.Uri.parse(targetId) else null,
                    staging = staging, stagingDisplayName = input.text(), stagingIdentity = input.text(), publishedIdentity = input.text())
            } else null
            val fingerprint = if (input.readBoolean()) {
                val size = input.readLong()
                val digest = ByteArray(32).also(input::readFully)
                if (size < 0) throw IOException("Invalid output size")
                StableOutputFingerprint(CopyDigest(size, digest), input.text().takeIf(String::isNotEmpty), input.text().takeIf(String::isNotEmpty))
            } else null
            if (input.read() != -1) throw IOException("Trailing save manifest data")
            // A decoded size is nonnegative. Only an absent proof uses -1.
            when (SaveSegmentWire.output(stage.code, target != null, target?.staging == true,
                !target?.publishedIdentity.isNullOrBlank(), fingerprint?.digest?.byteCount ?: -1L)) {
                0 -> Unit
                1 -> throw IOException("Unmaterialized save has output authority")
                2 -> throw IOException("Partial save references a published asset")
                3 -> throw IOException("Verified save is missing staging authority")
                4 -> throw IOException("Published save is missing output authority")
                else -> throw IOException("Unknown durable save stage")
            }
            fun rebind(segments: List<PersistentAudioChunkStore.Segment>): List<PersistentAudioChunkStore.Segment> {
                val rebound = if (materialize) ArrayList<PersistentAudioChunkStore.Segment>(segments.size) else null
                for (segment in segments) {
                    val proof = requireNotNull(proofByName[segment.record.file.name])
                    // Legacy local pins perform a fresh directory identity check here. Validation
                    // retains every sourceFile call even when the reconstructed graph is unused.
                    val file = DurablePcmPins.sourceFile(directory, proof)
                    rebound?.add(segment.copy(record = segment.record.copy(file = file)))
                }
                return rebound ?: emptyList()
            }
            val segments = rebind(encodedRange.segments)
            val leading = rebind(encodedRange.leadingContext)
            val trailing = rebind(encodedRange.trailingContext)
            if (!materialize) return@use null
            val range = encodedRange.copy(segments = segments, leadingContext = leading, trailingContext = trailing)
            DurableSaveRecord(id, stage, request, DurablePcmPins.Snapshot(range, proofs), error, target, fingerprint,
                creationName, materializedDurationMillis)
        }
    }
    private fun DataInputStream.text(): String = readUTF().also { if (it.length > 8192) throw IOException("Oversized save field") }
    private fun DataInputStream.count(): Int = readInt().also {
        if (it !in 0..DurablePcmPins.MAX_OBJECTS) throw IOException("Invalid save source count")
    }

    private class SegmentWireScratch {
        val bytes = ByteArray(SaveSegmentWire.BYTES)
        val fields = LongArray(SaveSegmentWire.FIELDS)
    }

    private fun DataOutputStream.segments(
        segments: List<PersistentAudioChunkStore.Segment>,
        sourceNames: Map<String, String>,
        wire: SegmentWireScratch,
    ) {
        if (segments.size > DurablePcmPins.MAX_OBJECTS) throw IOException("Too many save segments")
        writeInt(segments.size)
        val fields = wire.fields
        for (segment in segments) {
            with(segment.record) {
                writeLong(id.toLong())
                text(sourceNames[file.absolutePath] ?: throw IOException("Unowned source path"))
                fields[0] = createdAtMillis
                fields[1] = payloadBytes
                fields[2] = sampleFrames
                fields[3] = sampleRate.toLong()
                fields[4] = channelCount.toLong()
                fields[5] = sampleFormat.storageCode.toLong()
                fields[6] = payloadChecksum.toLong()
                fields[7] = headerGeneration
                fields[8] = payloadOffsetBytes
            }
            with(segment) {
                fields[9] = startFrame
                fields[10] = frameCount
                fields[11] = payloadOffsetBytes
                fields[12] = payloadBytesAtAcquire
                fields[13] = payloadChecksumAtAcquire.toLong()
                fields[14] = timelineStartSeconds.toBits()
                fields[15] = timelineEndSeconds.toBits()
                fields[16] = if (continuesPreviousChunkAtAcquire) 1L else 0L
                fields[17] = timelineStartFrame
            }
            if (!SaveSegmentWire.encodeTail(wire.bytes, fields)) throw IOException("Unable to encode PCM geometry")
            write(wire.bytes)
        }
    }

    /**
     * Only materializes validated scalar rows. The platform stream retains its
     * exact position for the subsequent proofs and output records.
     */
    private class SegmentWireReader(
        private val bytes: ByteArray,
        private val payloadSize: Int,
        private val directory: File,
    ) {
        private val fields = LongArray(1 + SaveSegmentWire.SLAB_ROWS * SaveSegmentWire.SEGMENT_WORDS)
        private val name = "pcm-00000".toCharArray()

        fun read(input: DataInputStream): List<PersistentAudioChunkStore.Segment> {
            lateinit var segments: ArrayList<PersistentAudioChunkStore.Segment>
            var remaining = -1 // First slab reads the section count.
            do {
                val at = payloadSize - input.available()
                val progress = SaveSegmentWire.decodeSegments(bytes, at, payloadSize, remaining, fields)
                val end = progress.toInt()
                if (end !in at..payloadSize || input.skipBytes(end - at) != end - at) {
                    throw IOException("Unable to decode PCM geometry")
                }
                when ((progress ushr 56).toInt()) {
                    0 -> Unit
                    1 -> throw EOFException()
                    2 -> {
                        // Reproduce the platform's exact UTFDataFormatException.
                        // This path cannot materialize even one row.
                        val diagnostic = ((progress ushr 32) and 0xffffffL).toInt()
                        DataInputStream(ByteArrayInputStream(bytes, diagnostic, end - diagnostic)).use { it.readUTF() }
                        throw IOException("Unable to decode PCM geometry")
                    }
                    3 -> throw IOException("Oversized save field")
                    4 -> throw IOException("Invalid save source count")
                    5 -> throw IOException("Invalid PCM object id")
                    6 -> throw IOException("Invalid save pin name")
                    7 -> throw IOException("Invalid PCM format")
                    8 -> throw IOException("Invalid pinned PCM geometry")
                    else -> throw IOException("Unable to decode PCM geometry")
                }
                if (remaining < 0) {
                    remaining = fields[0].toInt()
                    segments = ArrayList(remaining)
                }
                val count = minOf(remaining, SaveSegmentWire.SLAB_ROWS)
                repeat(count) { row ->
                    val packed = 1 + row * SaveSegmentWire.SEGMENT_WORDS
                    val id = fields[packed].toUInt()
                    val pin = fields[packed + 1]
                    val length = (pin ushr 40).toInt()
                    for (i in 4 until length) name[i] = ((pin ushr (8 * (i - 4))) and 0xffL).toInt().toChar()
                    // The validated ASCII pin name grants no file identity or
                    // deserialization freshness authority; rebind still proves both.
                    val file = File(directory, String(name, 0, length))
                    val f = packed + 2
                    val record = PersistentAudioChunkStore.ChunkRecord(id, file, PersistentAudioChunkStore.ChunkState.FINALIZED,
                        fields[f], fields[f + 1], fields[f + 2], fields[f + 3].toInt(), fields[f + 4].toInt(),
                        PcmSampleFormat.fromStorageCode(fields[f + 5].toInt()) ?: throw IOException("Invalid PCM format"),
                        fields[f + 6].toInt(), fields[f + 7], fields[f + 8])
                    segments += PersistentAudioChunkStore.Segment(record, fields[f + 9], fields[f + 10],
                        fields[f + 11], fields[f + 12], fields[f + 13].toInt(), Double.fromBits(fields[f + 14]),
                        Double.fromBits(fields[f + 15]), fields[f + 16] != 0L, fields[f + 17])
                }
                remaining -= count
            } while (remaining > 0)
            return segments
        }
    }

}
