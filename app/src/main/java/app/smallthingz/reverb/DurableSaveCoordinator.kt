package app.smallthingz.reverb

import app.smallthingz.reverb.CapturePolicy.SaveProgress as Progress
import app.smallthingz.reverb.CapturePolicy.SaveStep as Step
import app.smallthingz.reverb.CapturePolicy.WritingEffect as Replay
import app.smallthingz.reverb.DurablePinProgram.Effect as Pin
import app.smallthingz.reverb.DurablePinProgram.Operation as Publication
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking

/** Disk owns requests; memory retains only bounded UI summaries, never every source graph. */
internal class DurableSaveCoordinator private constructor(private val context: Context) {
    companion object {
        @Volatile private var instance: DurableSaveCoordinator? = null
        fun get(context: Context): DurableSaveCoordinator = instance ?: synchronized(this) {
            instance ?: DurableSaveCoordinator(context.applicationContext).also { instance = it }
        }
    }

    private val journal = DurableSaveJournal(durableSaveJournalRoot(context))
    private val journalLock = Any()
    private val admissionRecoveryLock = Any()
    private val materializerLock = Any()
    private val completed = LinkedHashMap<String, RecordingEntity>()
    private val pendingIds = linkedSetOf<String>()

    init {
        DurableSaveNotifications.start(context) { id ->
            synchronized(journalLock) { DurableSaveJobs.readiness.value.loaded && id !in pendingIds }
        }
    }

    fun setRecoveryRequest(owner: Any, callback: () -> Unit) = DurableSaveJobs.setRecoveryRequest(owner, callback)
    fun clearRecoveryRequest(owner: Any) = DurableSaveJobs.clearRecoveryRequest(owner)
    fun pendingCount(): Int = synchronized(journalLock) { pendingIds.size }

    fun admit(lease: PersistentAudioChunkStore.RangeLease, request: DurableSaveRequest): DurableSaveHandle =
        synchronized(admissionRecoveryLock) { admitLocked(lease, request) }

    private fun admitLocked(lease: PersistentAudioChunkStore.RangeLease, request: DurableSaveRequest): DurableSaveHandle {
        require(request.sampleRate in 1..384000 && request.channelCount in 1..2 && validFlacCompression(request.flacCompression))
        if (request.format == ExportFormat.FLAC && (request.sampleFormat != PcmSampleFormat.PCM_16 ||
                !lease.hasExactPcm16Format(request.sampleRate, request.channelCount))) {
            throw IOException(context.getString(R.string.flac_history_format_mismatch))
        }
        return PinAdmission(UUID.randomUUID().toString(), lease, request).run()
    }

    /** The lease, journal and admission locks are not interchangeable. */
    private inner class PinAdmission(
        private val id: String,
        private val lease: PersistentAudioChunkStore.RangeLease,
        private val request: DurableSaveRequest,
    ) {
        private var owned: DurableSaveRecord? = null
        private var reservation: DurableSaveJournal.DirectoryReservation? = null
        private lateinit var handle: DurableSaveHandle

        fun run(): DurableSaveHandle {
            // An Error originally bypassed coordinator failed-save handling.
            DurablePinProgram.run(Publication.ADMIT, catchErrors = false) storage@ { op, failure ->
                when (op) {
                    Pin.IN_SEALED_LEASE -> lease.withSealedRange(::admitSealed)
                    Pin.QUEUED_DURABLE -> DurableSaveFaultHooks.reached(id, "QUEUED_DURABLE")
                    Pin.PUBLISH_JOB -> {
                        val queued = requireNotNull(owned)
                        synchronized(journalLock) { pendingIds += id }
                        val publication = DurableSaveJobs.publish(queued.pending(SavePhase.QUEUED))
                        handle = DurableSaveHandle(id, publication)
                    }
                    Pin.ADMISSION_OWNERSHIP -> return@storage when {
                        owned != null -> 2
                        reservation != null -> 1
                        else -> 0
                    }
                    Pin.ABANDON_RESERVED -> synchronized(journalLock) {
                        journal.abandonEmptyReservation(requireNotNull(reservation))
                    }
                    Pin.REPORT_OWNED -> reportFailure(requireNotNull(owned), requireNotNull(failure) as Exception)
                    else -> error("Invalid PCM job effect")
                }
                1
            }
            return handle
        }

        private fun admitSealed(range: FrozenPcmRange) {
            lateinit var resolved: DurableSaveRequest
            lateinit var directory: File
            lateinit var pinned: DurablePcmPins.Snapshot
            DurablePinProgram.run(Publication.SEALED) { op, _ ->
                when (op) {
                    Pin.RESOLVE_REQUEST -> {
                        val base = request.name.trim().ifBlank { range.endedAtMillis.toString() }
                        resolved = request.copy(name = normalizeFileRecordingDisplayName("$base.${request.format.extension}"))
                    }
                    Pin.RESERVE -> {
                        directory = synchronized(journalLock) { journal.createDirectory(id) { reservation = it } }
                    }
                    Pin.LINK -> {
                        pinned = DurablePcmPins.link(directory, range) { planned ->
                            val record = DurableSaveRecord(id, DurableSaveStage.PINNING, resolved, planned)
                            persist(record)
                            owned = record
                            DurableSaveFaultHooks.reached(id, "PIN_PLAN_DURABLE")
                        }
                    }
                    Pin.PINS_DURABLE -> DurableSaveFaultHooks.reached(id, "PINS_DURABLE")
                    Pin.WRITE_QUEUE -> {
                        val queued = requireNotNull(owned).copy(stage = DurableSaveStage.QUEUED, source = pinned)
                        persist(queued)
                        owned = queued
                    }
                    else -> error("Invalid sealed PCM admission effect")
                }
                1
            }
        }
    }

    /** Synchronous recovery callers consume the scan immediately. */
    fun recover(ownedJobIds: Set<String> = emptySet()): List<DurableSaveHandle> =
        DurableSaveJobs.adoptRecovery(scanForRecovery(ownedJobIds), ownedJobIds)

    fun scanForRecovery(ownedJobIds: Set<String>): DurableSaveRecoveryScan =
        synchronized(admissionRecoveryLock) {
            synchronized(journalLock) {
                DurableSaveJobs.beginRecoveryScan().also { recoverLocked(ownedJobIds, it) }
            }
        }

    fun hydrateStartup() {
        synchronized(admissionRecoveryLock) {
            synchronized(journalLock) { recoverLocked(emptySet(), null) }
        }
    }

    /** Called with both coordinator locks held. Only lightweight summaries escape the scan. */
    private fun recoverLocked(ownedJobIds: Set<String>, scan: DurableSaveRecoveryScan?) {
        try {
            val presentedFailures = LinkedHashMap<String, String>()
            val result = journal.recoverEach(onRecord = { record ->
                val plan = CapturePolicy.ScanSave.entries[CapturePolicy.scanSave(record.stage.code,
                    record.id in ownedJobIds, scan != null, record.error.isNotEmpty())]
                when (plan) {
                    CapturePolicy.ScanSave.SKIP -> return@recoverEach
                    CapturePolicy.ScanSave.RETIRE -> {
                        val cancelled = record.copy(stage = DurableSaveStage.CANCELLED)
                        journal.write(cancelled)
                        journal.retire(cancelled)
                        pendingIds -= record.id
                        if (scan == null) DurableSaveJobs.remove(record.id) else scan.retiredIds.add(record.id)
                    }
                    else -> {
                        pendingIds += record.id
                        if (plan == CapturePolicy.ScanSave.RECOVER) {
                            checkNotNull(scan).rows.add(record.pending(SavePhase.RECOVERING))
                        } else {
                            val phase = if (plan == CapturePolicy.ScanSave.QUEUE) SavePhase.QUEUED else SavePhase.FAILED
                            DurableSaveJobs.hydrateIfAbsent(
                                record.pending(phase).copy(startupDiscovered = phase == SavePhase.QUEUED),
                            )
                        }
                    }
                }
            }, onFailure = { id, failure ->
                reportUnexpectedRecordingOperationFailure(context, "Recover saved recording", failure)
                presentedFailures[id] = actionableErrorMessage(context,
                    context.getString(R.string.save_jobs_recovery_failed), failure)
            })
            result.failures.forEach { (id, error) ->
                if (id in ownedJobIds) return@forEach
                val message = presentedFailures[id] ?: safeReportedErrorDetail(error, 512)
                    ?: context.getString(R.string.failure_reason_unknown)
                val job = PendingSave(id, "Save recovery", 0, 0, SavePhase.FAILED, error = message)
                if (scan == null) DurableSaveJobs.hydrateIfAbsent(job) else scan.rows.add(job)
            }
            pendingIds.retainAll(result.presentIds)
            if (scan == null) {
                DurableSaveJobs.reconcileAuthoritativeJobs(result.presentIds)
            } else {
                scan.rows.removeAll { it.id !in result.presentIds }
                scan.presentOrOwnedIds = result.presentIds + ownedJobIds
            }
            DurableSaveJobs.recovered(result.failures.entries.firstOrNull()?.let { (id, error) ->
                presentedFailures[id] ?: safeReportedErrorDetail(error, 512) ?: context.getString(R.string.failure_reason_unknown) })
        } catch (failure: Exception) {
            reportUnexpectedRecordingOperationFailure(context, "Recover saved recordings", failure)
            DurableSaveJobs.recovered(actionableErrorMessage(context, context.getString(R.string.save_jobs_recovery_failed), failure))
            throw failure
        }
    }

    /** Serial across Service instances as an old worker may still be unwinding during rebind. */
    fun materialize(
        id: String,
        onFailurePublished: (DurableSavePublicationReceipt) -> Unit = {},
        onReady: (RecordingEntity) -> Unit = {},
        checkActive: () -> Unit,
    ): RecordingEntity {
        val recording = synchronized(materializerLock) {
            // The worker that first completed this job owns terminal delivery, even if its
            // callback has not run yet. Later callers can read the result without replaying it.
            completed[id]?.let { return it }
            materializeLocked(id, onFailurePublished, checkActive)
        }
        onReady(recording)
        return recording
    }

    private fun materializeLocked(
        id: String,
        onFailurePublished: (DurableSavePublicationReceipt) -> Unit,
        checkActive: () -> Unit,
    ): RecordingEntity {
        var record = synchronized(journalLock) { journal.read(id) }
        var publicationOwner: RecordingOperationToken? = null
        var retired = false
        fun reservePublishedOutput(target: RecordingOutputTarget) {
            if (publicationOwner?.recordingId == target.id) return
            check(publicationOwner == null) { "Save publication changed its owned output" }
            publicationOwner = recordingMutations.tryBegin(target.id)
                ?: throw IOException("Published recording is busy; save completion remains pending")
        }
        fun commit(updated: DurableSaveRecord) {
            // Error reporting must retain the latest observed output/rename identity even if
            // its manifest directory barrier fails; it must not overwrite that receipt with an older URI.
            record = updated
            persist(updated)
        }
        var lastProgressAt = 0L
        fun progress(phase: Progress, done: Long = 0L, total: Double = 1.0) {
            val now = android.os.SystemClock.elapsedRealtime()
            val progress = CapturePolicy.saveProgress(phase.ordinal, now, lastProgressAt, done, total)
            if (progress >= 0f) {
                lastProgressAt = now
                DurableSaveJobs.publish(record.pending(SavePhase.SAVING, progress))
            }
        }
        return try {
            checkActive()
            validateDestination(record)
            DurableSaveJobs.publish(record.pending(
                if (record.stage == DurableSaveStage.QUEUED && record.error.isEmpty()) SavePhase.SAVING else SavePhase.RECOVERING,
            ))
            lateinit var target: RecordingOutputTarget
            lateinit var fingerprint: StableOutputFingerprint
            lateinit var recording: RecordingEntity
            lateinit var registered: RecordingEntity
            lateinit var completion: PublishedSaveCompletionProof
            var catalogEntered = false
            fun verifyPublishedOutput(): StableOutputFingerprint {
                val current = readStableOutputFingerprint(context, target.storageType, target.id, fingerprint.providerIdentity,
                    expectedByteCount = fingerprint.digest.byteCount, allowNativeRevisionDrift = true)
                if (current == null || !verifiedSaveOutputFingerprintMatches(target.storageType, fingerprint, current)) {
                    throw IOException("Published save changed before releasing source pins")
                }
                return current
            }
            fun adoptVerifiedRevision(current: StableOutputFingerprint): Boolean {
                if (stableOutputFingerprintMatches(target.storageType, fingerprint, current)) return false
                val identity = requireNotNull(current.providerIdentity)
                target = target.copy(publishedIdentity = identity)
                fingerprint = current
                recording = recording.copy(fileIdentity = identity)
                commit(record.copy(output = target, fingerprint = fingerprint))
                return true
            }
            fun registerPublishedOutput(): RecordingEntity = try {
                runBlocking { RecordingRepository.registerFromAcceptedOperation(context, recording) }
            } catch (failure: Exception) {
                if (!catalogRegistrationFailureAllowsVerifiedSaveSuccess(failure)) throw failure
                reportUnexpectedRecordingOperationFailure(context, "Save recording catalog", failure)
                recording
            }

            val done = CapturePolicy.saveMaterialize(record.stage.code) { action ->
                val step = Step.entries[action]
                var signal = Step.OK
                when (step) {
                    Step.RESET -> {
                        val partial = record.output
                        var proof = record.fingerprint
                        fun target() = requireNotNull(partial)
                        val reset = CapturePolicy.recoverWriting(
                            record.stage.code, partial?.storageType?.storageCode?.toInt() ?: 0,
                            record.creationName.isNotEmpty(), !partial?.stagingIdentity.isNullOrBlank(), proof != null,
                        ) { op ->
                            when (op) {
                                Replay.ATTEMPT -> if (!durableSaveCreationAttemptIsAbsent(
                                        context, record.request.directoryId, record.creationName)
                                ) {
                                    throw IOException("Output creation was interrupted; its staging attempt remains tracked")
                                }
                                Replay.MISSING -> return@recoverWriting outputCleanupAssetState(
                                    context, target().storageType, target().id) == OutputCleanupAssetState.MISSING
                                Replay.CONFIRM_MISSING -> if (!confirmMissingFileRecordingDurable(requireNotNull(target().file))) {
                                    throw IOException("Interrupted output absence is not durable")
                                }
                                Replay.SLOT -> return@recoverWriting !requireWritingStagingSlot(
                                    record, target())?.providerIdentity.isNullOrBlank()
                                Replay.IDENTIFY -> if (resolveProviderRecordingIdentity(context, target().storageType,
                                        requireNotNull(target().uri)).isBlank()
                                ) throw IOException("Interrupted output still has no stable identity; staging is preserved")
                                Replay.PROVE -> {
                                    proof = proveInterruptedWrite(record, target(), checkActive)
                                    return@recoverWriting proof != null
                                }
                                Replay.RECHECK -> requireWritingStagingSlot(record, target())
                                Replay.PRESERVE -> {
                                    if (!isDurableSaveCopyStagingName(target().stagingDisplayName, target().displayName)) {
                                        throw IOException("Interrupted output may still be published; staging is preserved")
                                    }
                                    journal.preserveWritingManifest(record)
                                    DurableSaveFaultHooks.reached(id, "WRITING_ATTEMPT_PRESERVED")
                                }
                                Replay.PERSIST -> commit(record.copy(fingerprint = requireNotNull(proof)))
                                Replay.CLEANUP -> if (!suppressAndDeleteOutputTarget(context, target(), requireNotNull(proof))) {
                                    throw IOException("Interrupted output cleanup is pending")
                                }
                                Replay.QUEUE -> commit(record.copy(stage = DurableSaveStage.QUEUED, output = null,
                                    fingerprint = null, creationName = "", error = ""))
                                else -> return@recoverWriting false
                            }
                            true
                        }
                        if (!reset) throw IOException("Invalid interrupted save replay")
                    }
                    Step.WRITE -> {
                        // One invocation owns this scratch across both complete verification passes.
                        val verificationScratch = ByteArray(64 * 1024)
                        val directory = journal.directory(id)
                        fun verifySources(phase: Progress) {
                            val objects = record.source.objects
                            objects.forEachIndexed { index, proof ->
                                checkActive()
                                DurablePcmPins.verify(directory, proof, scratch = verificationScratch)
                                progress(phase, index + 1L, objects.size.toDouble())
                            }
                        }
                        verifySources(Progress.SOURCE)
                        val request = record.request
                        val bytesPerSecond = request.sampleRate.toLong() * request.channelCount * request.sampleFormat.bytesPerSample
                        val totalBytes = record.source.range.durationSeconds * bytesPerSecond
                        val tree = canonicalDocumentTreeId(request.directoryId)?.let(Uri::parse)
                        if (tree == null && request.directoryId != getOutputDirectoryId(context, null)) {
                            throw IOException("Saved destination is no longer available")
                        }
                        checkActive()
                        val target = createOutputTargetInDirectory(context, tree, request.name, request.format.outputMimeType,
                            record.source.range.startedAtMillis, StagingOutputKind.COPY, beforeCreate = { name ->
                                commit(record.copy(stage = DurableSaveStage.WRITING, creationName = name, error = ""))
                                DurableSaveFaultHooks.reached(id, "CREATION_INTENT_DURABLE")
                            })
                        DurableSaveFaultHooks.reached(id, "AFTER_CREATE_BEFORE_MANIFEST")
                        commit(record.copy(stage = DurableSaveStage.WRITING, output = target))
                        if (target.stagingIdentity.isBlank()) throw IOException("Output creation has no stable object identity")
                        DurableSaveFaultHooks.reached(id, "BEFORE_WRITER")
                        val writer = createRecordingAudioWriter(context, target, request.format, request.sampleRate,
                            request.channelCount, request.sampleFormat, request.flacCompression)
                        writer.useForDurableSave {
                            record.source.range.readNormalized(request.sampleRate, request.channelCount, request.sampleFormat,
                                exportFrameLimit(request.format, request.codec, request.sampleRate, request.channelCount, request.sampleFormat)) {
                                    bytes, offset, count ->
                                checkActive()
                                writer.write(bytes, offset, count)
                                DurableSaveFaultHooks.reached(id, "PCM_BATCH")
                                progress(Progress.PCM, writer.totalSampleBytesWritten, totalBytes)
                                count
                            }
                            checkActive()
                            if (writer.totalSampleBytesWritten <= 0) throw IOException("Save produced no PCM")
                        }
                        checkActive()
                        progress(Progress.DRAIN)
                        val fingerprint = writer.verify(context, checkActive)
                        progress(Progress.VERIFIED)
                        verifySources(Progress.RECHECK)
                        val duration = (writer.totalSampleBytesWritten * 1000.0 / bytesPerSecond).toLong()
                        commit(record.copy(stage = DurableSaveStage.VERIFIED, fingerprint = fingerprint,
                            materializedDurationMillis = duration))
                        DurableSaveFaultHooks.reached(id, "VERIFIED_DURABLE")
                    }
                    Step.PUBLISH, Step.REPLAY -> {
                        progress(Progress.PUBLISH)
                        val target = record.output ?: throw IOException("Save output manifest is incomplete")
                        val fingerprint = record.fingerprint ?: throw IOException("Save verification manifest is incomplete")
                        if (!putVerifiedExportStaging(context, target, fingerprint, id)) {
                            throw IOException("Unable to persist verified save recovery")
                        }
                        checkActive()
                        val recovered = if (step == Step.REPLAY)
                            recoverDurableSavePublication(context, target, fingerprint) else null
                        val published = recovered ?: finalizeOutputTarget(context, target, fingerprint,
                            publicationProgress = { copied, total ->
                                progress(Progress.COPY, copied, total.toDouble())
                            },
                        ) { exactTarget ->
                            checkActive()
                            commit(record.copy(stage = DurableSaveStage.PUBLISHING, output = exactTarget))
                            DurableSaveFaultHooks.reached(id, "BEFORE_PUBLISH")
                        }
                        record = record.copy(stage = DurableSaveStage.PUBLISHED, output = published,
                            fingerprint = outputCleanupFingerprintForTarget(published, fingerprint))
                        reservePublishedOutput(published)
                        DurableSaveFaultHooks.reached(id, "AFTER_RENAME_BEFORE_MANIFEST")
                        commit(record)
                        progress(Progress.PUBLISHED)
                        DurableSaveFaultHooks.reached(id, "PUBLISHED_DURABLE")
                    }
                    Step.CATALOG -> {
                        target = record.output ?: throw IOException("Published save identity is missing")
                        fingerprint = record.fingerprint ?: throw IOException("Published save proof is missing")
                        reservePublishedOutput(target)
                        val request = record.request
                        recording = buildRecordingEntity(context, target, record.materializedDurationMillis,
                            buildCodecSummary(context, request.format, request.sampleRate, request.channelCount, request.sampleFormat,
                                request.flacCompression), knownSizeBytes = fingerprint.digest.byteCount)
                        catalogEntered = true
                        registered = try {
                            registerPublishedOutput()
                        } catch (failure: RecordingCatalogIdentityChangedException) {
                            // Rebind an older journal identity once, then retry ordinary catalog registration.
                            val candidate = if (target.storageType == RecordingStorageType.MEDIASTORE) {
                                val uri = target.uri ?: throw failure
                                val legacy = fingerprint.providerIdentity ?: throw failure
                                if (target.staging || target.id != uri.toString() ||
                                    !providerRecordingIdentityMatches(target.publishedIdentity, legacy)
                                ) throw failure
                                val observed = resolveProviderCatalogObservation(context, target.storageType, uri) ?: throw failure
                                if (target.displayName != observed.displayName ||
                                    !isLegacyMediaStoreRevisionUpgrade(legacy, observed.identity)
                                ) throw failure
                                observed.identity
                            } else {
                                if (fingerprint.providerIdentity?.let(::parseDocumentNativeIdentity) == null) throw failure
                                null
                            }
                            val current = verifyPublishedOutput()
                            if (candidate != null && !providerRecordingIdentityMatches(candidate, current.providerIdentity.orEmpty())) {
                                throw failure
                            }
                            if (!adoptVerifiedRevision(current)) throw failure
                            registerPublishedOutput()
                        }
                        DurableSaveFaultHooks.reached(id, "AFTER_CATALOG")
                        progress(Progress.CATALOG)
                    }
                    Step.COMMIT -> {
                        commit(record.copy(stage = DurableSaveStage.COMPLETE, error = ""))
                        DurableSaveFaultHooks.reached(id, "COMPLETE_DURABLE")
                    }
                    Step.PROVE -> {
                        completion = readPublishedSaveCompletionProof(context, target, fingerprint)
                            ?: throw IOException("Published save proof or suppression cleanup is pending")
                        if (adoptVerifiedRevision(completion.fingerprint)) signal = Step.REVISED
                    }
                    Step.REBIND -> registered = registerPublishedOutput()
                    Step.UNSUPPRESS -> if (!completion.retireSuppression(context, target)) signal = Step.FAILED
                    Step.UNMARK -> {
                        progress(Progress.CLEANUP)
                        DurableSaveFaultHooks.reached(id, "BEFORE_STAGING_MARKER_RETIREMENT")
                        if (!removeVerifiedExportStagingForJob(context, id, target.storageType, fingerprint)) signal = Step.FAILED
                    }
                    Step.UNPIN -> {
                        DurableSaveFaultHooks.reached(id, "BEFORE_PIN_RELEASE")
                        journal.releasePins(record)
                    }
                    Step.RETIRE -> {
                        synchronized(journalLock) { journal.retireMetadata(record); pendingIds -= id }
                        retired = true
                    }
                    Step.SUPPRESSION_PENDING -> throw IOException("Published save suppression cleanup is pending")
                    Step.MARKER_PENDING -> throw IOException("Verified save recovery-marker cleanup is pending")
                    else -> throw IOException(if (catalogEntered) "Save cannot retire from ${record.stage}"
                        else "Save cannot materialize from ${record.stage}")
                }
                (record.stage.code shl 2) or signal
            }
            check(done) { "Durable save transaction did not reach completion" }
            // This hook retains its post-retirement crash boundary. A hook failure cannot
            // recreate a retryable job after its journal and pending identity are gone.
            DurableSaveFaultHooks.reached(id, "AFTER_PIN_RELEASE")
            completed[id] = registered
            while (completed.size > DurableSaveJournal.MAX_JOBS) completed.remove(completed.keys.first())
            registered
        } catch (failure: Exception) {
            if (!retired) {
                val publication = reportFailure(record, failure)
                try { onFailurePublished(publication) } catch (deliveryFailure: Exception) {
                    if (deliveryFailure !== failure) failure.addSuppressed(deliveryFailure)
                }
            }
            throw failure
        } finally {
            try {
                if (retired) DurableSaveJobs.remove(id)
            } finally {
                publicationOwner?.let(recordingMutations::finish)
            }
        }
    }

    private fun persist(record: DurableSaveRecord) = synchronized(journalLock) { journal.write(record) }

    private fun requireWritingStagingSlot(
        record: DurableSaveRecord, target: RecordingOutputTarget,
    ): NewlyCreatedOutputObservation? {
        val name = target.stagingDisplayName
        if (!target.staging || !isStagingOutputName(name) || !isDirectChildBasename(name) ||
            (record.creationName.isNotEmpty() && record.creationName != name)
        ) throw IOException("Interrupted output has no matching staging name")
        if (target.storageType == RecordingStorageType.FILE) {
            if (target.file?.name != name) throw IOException("Interrupted file no longer occupies its staging slot")
            return null
        }
        val uri = target.uri ?: throw IOException("Missing staging URI")
        val mediaStore = target.storageType == RecordingStorageType.MEDIASTORE
        val row = if (mediaStore) queryCreatedMediaStoreOutput(context, uri, name)
            else queryCreatedDocumentOutput(context, Uri.parse(target.directoryId), uri)
        if (uri.toString() != target.id || row == null || !row.isFile || !row.directoryMatches ||
            row.displayName != name || (mediaStore && row.pending != true)
        ) throw IOException("Interrupted output no longer occupies its staging slot")
        return row
    }

    private fun proveInterruptedWrite(record: DurableSaveRecord, target: RecordingOutputTarget,
                                      checkActive: () -> Unit): StableOutputFingerprint? {
        val metadataOnly = target.storageType != RecordingStorageType.FILE &&
            parseDocumentNativeIdentity(target.stagingIdentity) == null
        // A compressed partial cannot be attributed by its encoded length. Leave its
        // bytes untouched and retry from pins without reading the old payload.
        if (metadataOnly && record.request.format == ExportFormat.FLAC) return null
        val created = target.stagingIdentity.takeIf(String::isNotBlank)
            ?: throw IOException("Interrupted output has no creation identity")
        val proof = readStableOutputFingerprint(context, target.storageType, target.id, created)
            ?: return recoverEmptyMediaStoreOutputFingerprint(context, target)
                ?: throw IOException("Interrupted output is unavailable; staging is preserved")
        if (!stagingFingerprintMatchesCreatedObject(target, proof)) {
            throw IOException("Interrupted output ownership is uncertain")
        }
        // Native creation identities bind the inode. Metadata-only identities can identify
        // just the URI across writes, so require independent evidence from this job.
        if (target.storageType == RecordingStorageType.FILE || parseDocumentNativeIdentity(created) != null) return proof
        if (proof.digest.byteCount == 0L && providerRecordingIdentityMatches(created, proof.providerIdentity.orEmpty())) {
            return proof
        }
        val request = record.request
        val size = interruptedWavPrefix(request.sampleRate, request.channelCount, request.sampleFormat, proof.digest.byteCount)
        if (size == 0L) return null
        if (size < 0 || !matchesPinnedWavPrefix(record, target, proof.digest, size.toInt(), checkActive)) {
            throw IOException("Interrupted output does not match a provable partial write")
        }
        return proof
    }

    private fun matchesPinnedWavPrefix(record: DurableSaveRecord, target: RecordingOutputTarget,
                                       observed: CopyDigest, headerSize: Int, checkActive: () -> Unit): Boolean {
        val request = record.request
        if (request.format != ExportFormat.WAV) return false
        val format = request.sampleFormat
        val header = ByteArray(headerSize)
        val uri = target.uri ?: return false
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return false
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { DataInputStream(it).readFully(header) }
        val dataSize = interruptedWavPrefix(request.sampleRate, request.channelCount, format, observed.byteCount, header)
        if (dataSize <= 0) return false

        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(header)
        var remaining = dataSize
        // readNormalized's frame limit keeps the newest frames. Use the original export
        // limit and stop after its prefix, exactly as the interrupted writer consumed it.
        val prefixComplete = IOException("Reached partial WAV boundary")
        try {
            record.source.range.readNormalized(request.sampleRate, request.channelCount, format,
                exportFrameLimit(request.format, request.codec, request.sampleRate, request.channelCount, format)) {
                    bytes, offset, count ->
                checkActive()
                val used = minOf(remaining, count.toLong()).toInt()
                digest.update(bytes, offset, used)
                remaining -= used
                if (remaining == 0L) throw prefixComplete
                count
            }
        } catch (error: IOException) {
            if (error !== prefixComplete) throw error
        }
        if (remaining != 0L) return false
        if (observed.byteCount - headerSize > dataSize) digest.update(0.toByte())
        return digest.digest().contentEquals(observed.sha256)
    }

    private fun validateDestination(record: DurableSaveRecord) {
        val directory = record.request.directoryId
        val tree = canonicalDocumentTreeId(directory)
        if (directory != getOutputDirectoryId(context, null) && tree != directory) {
            throw IOException("Saved destination is not managed")
        }
        record.output?.let { target ->
            if (target.directoryId != directory) throw IOException("Save output destination changed")
            val valid = when (target.storageType) {
                RecordingStorageType.FILE -> directory == getSharedMusicRecordingsDirectory().absolutePath &&
                    File(target.id).parentFile?.absolutePath == directory
                RecordingStorageType.MEDIASTORE -> directory == MEDIA_STORE_DIRECTORY_ID
                RecordingStorageType.DOCUMENT -> tree == directory && documentRecordingBelongsToTree(target.id, directory)
            }
            if (!valid) throw IOException("Save output location is not owned")
        }
    }

    private fun reportFailure(record: DurableSaveRecord, failure: Exception): DurableSavePublicationReceipt {
        val failed = record.copy(error = actionableErrorMessage(context, context.getString(R.string.save_failed), failure))
        try { persist(failed) } catch (journalFailure: Exception) {
            if (journalFailure !== failure) failure.addSuppressed(journalFailure)
        }
        return requireNotNull(DurableSaveJobs.publish(failed.pending(SavePhase.FAILED)))
    }
}
