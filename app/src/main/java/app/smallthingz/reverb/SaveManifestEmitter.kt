package app.smallthingz.reverb

import java.io.File
import java.io.IOException
import java.util.function.LongBinaryOperator

/** Borrowed facts and platform I/O only. Rust admits, orders and emits every v2 field. */
internal class SaveManifestEmitter(
    private val record: DurableSaveRecord,
    private val resolveDirectory: (String) -> File,
    private val maximumBytes: Int,
) : LongBinaryOperator {
    private enum class Effect {
        HEADER, PIN_COUNT, BIND_SOURCES, GROUP_COUNT, SEGMENT_ROWS, DEFERRED_PATH,
        PROOF_ROWS, TARGET, FINGERPRINT, WRITE, CHECKSUM, FINISH, RERAISE,
    }

    private companion object {
        const val ROWS = 16
        const val SEGMENT_WORDS = 1 + SaveSegmentWire.FIELDS
        const val PROOF_WORDS = 3
        const val PROOF_TEXTS = 5
        const val OUTPUT_BYTES = 2048
        const val CONTINUE = 0L
        const val DEFER_PATH = 1L
        const val FAILED = 2L
        const val END = 3L
    }

    private val body = DurableSaveManifestBuffer(maximumBytes)
    private val bytes = ByteArray(OUTPUT_BYTES)
    private val words = LongArray(ROWS * SEGMENT_WORDS)
    private val texts = arrayOfNulls<String>(ROWS * PROOF_TEXTS)
    private var pinCount = 0
    private lateinit var sourceNames: Map<String, String>
    private lateinit var activeGroup: List<PersistentAudioChunkStore.Segment>
    private var segmentIterator: Iterator<PersistentAudioChunkStore.Segment>? = null
    private var proofs: Iterator<DurablePcmPins.ObjectProof>? = null
    private var deferred: PersistentAudioChunkStore.Segment? = null
    private var failure: Throwable? = null
    private lateinit var result: ByteArray

    fun encode(): ByteArray {
        val presence = (if (record.output != null) 1 else 0) or (if (record.fingerprint != null) 2 else 0)
        if (!SaveSegmentWire.writeManifest(words, texts, bytes, record.fingerprint?.digest?.sha256,
                maximumBytes - 8, presence, this)) throw IOException("Unable to encode durable save manifest")
        return result
    }

    override fun applyAsLong(operation: Long, arg: Long): Long {
        when (Effect.entries[operation.toInt()]) {
            Effect.HEADER -> header()
            Effect.PIN_COUNT -> return record.source.objects.size.also { pinCount = it }.toLong()
            Effect.BIND_SOURCES -> bindSources()
            Effect.GROUP_COUNT -> {
                activeGroup = with(record.source.range) {
                    when (arg) {
                        0L -> segments
                        1L -> leadingContext
                        2L -> trailingContext
                        else -> error("Invalid PCM segment group")
                    }
                }
                segmentIterator = null
                return if (activeGroup === emptyList<PersistentAudioChunkStore.Segment>()) -1L else activeGroup.size.toLong()
            }
            Effect.SEGMENT_ROWS -> return segmentRows(arg.toInt())
            Effect.DEFERRED_PATH -> {
                val row = arg.toInt()
                val segment = requireNotNull(deferred)
                deferred = null
                texts[row] = sourceNames[segment.record.file.absolutePath]
                segmentFields(segment, row * SEGMENT_WORDS + 1)
            }
            Effect.PROOF_ROWS -> return proofRows(arg.toInt())
            Effect.TARGET -> target()
            Effect.FINGERPRINT -> fingerprint()
            Effect.WRITE -> body.write(bytes, 0, arg.toInt())
            // Keep the JVM/Android accelerated primitive. Rust orders the
            // covered flush, verifies its width, and emits the BE trailer.
            Effect.CHECKSUM -> {
                if (body.size().toLong() != arg) throw IOException("Unable to encode durable save manifest")
                return body.checksumBody()
            }
            Effect.FINISH -> { result = body.withNativeTrailer(bytes) }
            Effect.RERAISE -> throw requireNotNull(failure)
        }
        return 0L
    }

    private fun header() {
        texts[0] = record.id
        texts[3] = record.error
        texts[4] = record.creationName
        words[0] = record.stage.code.toLong()
        with(record.request) {
            texts[1] = name
            texts[2] = directoryId
            words[1] = format.storageCode.toLong()
            words[2] = codec.storageCode.toLong()
            words[3] = sampleRate.toLong()
            words[4] = channelCount.toLong()
            words[5] = sampleFormat.storageCode.toLong()
            words[6] = flacCompression.toLong()
        }
        words[7] = record.materializedDurationMillis
        with(record.source.range) {
            words[8] = startedAtMillis
            words[9] = endedAtMillis
            words[10] = durationSeconds.toBits()
        }
    }

    private fun bindSources() {
        val directory = resolveDirectory(record.id)
        val names = HashMap<String, String>(pinCount * 4 / 3 + 1)
        for (proof in record.source.objects) {
            // The same fresh File/directory authority calls in the same order.
            names[DurablePcmPins.sourceFile(directory, proof).absolutePath] = proof.name
        }
        sourceNames = names
    }

    private fun status(rows: Int, issue: Long) = (rows.toLong() shl 2) or issue

    private fun segmentRows(requested: Int): Long {
        var row = 0
        try {
            val input = segmentIterator ?: activeGroup.iterator().also { segmentIterator = it }
            // Arbitrary List observers must not be read ahead of checked bytes.
            // The native lease and journal reader both produce plain ArrayLists.
            val cap = if (activeGroup.javaClass == ArrayList::class.java) requested else 1
            while (row < cap) {
                if (!input.hasNext()) return status(row, END)
                val segment = input.next()
                val at = row * SEGMENT_WORDS
                words[at] = segment.record.id.toLong()
                val file = segment.record.file
                // Android/libcore UnixFileSystem.resolve returns the existing
                // path of a plain absolute File. This lookup is lexical only.
                // Relative or subclass observers run at the exact old point,
                // after Rust can commit the preceding segment's ID bytes.
                if (file.javaClass != File::class.java || !file.isAbsolute) {
                    deferred = segment
                    return status(row, DEFER_PATH)
                }
                texts[row] = sourceNames[file.path]
                segmentFields(segment, at + 1)
                row++
                if (texts[row - 1] == null) break // Native rejects before the tail.
            }
            return status(row, CONTINUE)
        } catch (error: Throwable) {
            failure = error
            return status(row, FAILED)
        }
    }

    private fun segmentFields(segment: PersistentAudioChunkStore.Segment, at: Int) {
        with(segment.record) {
            words[at] = createdAtMillis
            words[at + 1] = payloadBytes
            words[at + 2] = sampleFrames
            words[at + 3] = sampleRate.toLong()
            words[at + 4] = channelCount.toLong()
            words[at + 5] = sampleFormat.storageCode.toLong()
            words[at + 6] = payloadChecksum.toLong()
            words[at + 7] = headerGeneration
            words[at + 8] = payloadOffsetBytes
        }
        with(segment) {
            words[at + 9] = startFrame
            words[at + 10] = frameCount
            words[at + 11] = payloadOffsetBytes
            words[at + 12] = payloadBytesAtAcquire
            words[at + 13] = payloadChecksumAtAcquire.toLong()
            words[at + 14] = timelineStartSeconds.toBits()
            words[at + 15] = timelineEndSeconds.toBits()
            words[at + 16] = if (continuesPreviousChunkAtAcquire) 1L else 0L
            words[at + 17] = timelineStartFrame
        }
    }

    private fun proofRows(requested: Int): Long {
        var row = 0
        try {
            val source = record.source.objects
            val input = proofs ?: source.iterator().also { proofs = it }
            // Unknown collections can have observable iterator failures.
            // Only the owned frozen list or a plain materialized list batches.
            val cap = if (source is DurablePcmPins.FrozenProofs || source.javaClass == ArrayList::class.java) requested else 1
            while (row < cap) {
                if (!input.hasNext()) return status(row, END)
                val proof = input.next()
                val text = row * PROOF_TEXTS
                val field = row * PROOF_WORDS
                texts[text] = proof.name
                texts[text + 1] = proof.identity
                texts[text + 2] = proof.sourcePath
                texts[text + 3] = proof.sourceDirectoryIdentity
                texts[text + 4] = proof.storeDirectoryIdentity
                words[field] = proof.payloadOffset
                words[field + 1] = proof.payloadBytes
                words[field + 2] = proof.checksum.toLong()
                row++
            }
            return status(row, CONTINUE)
        } catch (error: Throwable) {
            failure = error
            return status(row, FAILED)
        }
    }

    private fun target() {
        val target = requireNotNull(record.output)
        texts[0] = target.id
        texts[1] = target.displayName
        texts[2] = target.mimeType
        texts[3] = target.directoryId
        texts[4] = target.stagingDisplayName
        texts[5] = target.stagingIdentity
        texts[6] = target.publishedIdentity
        words[0] = target.storageType.storageCode.toLong()
        words[1] = target.startedAtMillis
        words[2] = if (target.staging) 1L else 0L
    }

    private fun fingerprint() {
        val fingerprint = requireNotNull(record.fingerprint)
        words[0] = fingerprint.digest.byteCount
        texts[0] = fingerprint.fileKey.orEmpty()
        texts[1] = fingerprint.providerIdentity.orEmpty()
    }
}
