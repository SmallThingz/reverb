package app.smallthingz.reverb

import java.nio.ByteBuffer
import java.security.MessageDigest

/** A retained field belongs to a catalog-verified asset revision; action IDs belong to a screen instance. */
internal class NativeLibraryEditors private constructor(private val revision: String?, val ready: Boolean) {
    fun key(field: String): String? {
        require(field in fields)
        return if (ready && revision != null) "library.$revision.$field" else null
    }

    companion object {
        private val fields = setOf("rename", "start", "end", "seek")

        fun forPage(verifiedRevision: String?, session: String?, catalogReady: Boolean, rangeLoading: Boolean) =
            NativeLibraryEditors(verifiedRevision?.let { revision -> session?.let { "$revision.$it" } },
                catalogReady && !rangeLoading)

        fun verifiedRevision(id: String, storage: Byte, identity: String, bytes: Long, durationMillis: Long): String? {
            if (id.isBlank() || identity.isBlank()) return null
            val digest = MessageDigest.getInstance("SHA-256")
            // URI/path is part of the locator, while storage, identity, size and duration distinguish replacements.
            for (part in listOf(id, identity)) {
                val utf8 = part.toByteArray(Charsets.UTF_8)
                digest.update(ByteBuffer.allocate(4).putInt(utf8.size).array())
                digest.update(utf8)
            }
            digest.update(storage)
            digest.update(ByteBuffer.allocate(16).putLong(bytes).putLong(durationMillis).array())
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
        }
    }
}
