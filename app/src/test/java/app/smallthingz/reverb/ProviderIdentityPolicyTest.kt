package app.smallthingz.reverb

import java.util.Base64
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderIdentityPolicyTest {
    private data class Ref(val type: Int, val id: String, val size: Long, val revision: Long, val tag: String?) {
        fun source(): String? = tag ?: if (legacyDate(revision)) null else "generation"
        fun canonical(): Boolean = runCatching {
            Base64.getUrlDecoder().decode(id).let {
                it.isNotEmpty() && Base64.getUrlEncoder().withoutPadding().encodeToString(it) == id
            }
        }.getOrDefault(false)
    }

    private companion object {
        fun legacyDate(token: Long) = token > 0L && (token % 1000L == 0L || token == Long.MAX_VALUE)

        fun parse(raw: String): Ref? {
            val parts = raw.split(':')
            if (parts.size !in 5..6 || parts[0] != "provider") return null
            val tag = parts.getOrNull(5)
            if (tag != null && tag != "date" && tag != "generation") return null
            val type = parts[1].toIntOrNull()?.let(RecordingStorageType::fromStorageCode)
                ?: RecordingStorageType.fromLegacyName(parts[1]) ?: return null
            if (type == RecordingStorageType.FILE || parts[2].isBlank()) return null
            val size = parts[3].toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val revision = parts[4].toLongOrNull()?.takeIf { it > 0 } ?: return null
            if (tag != null && type != RecordingStorageType.MEDIASTORE) return null
            if (tag == "generation" && !legacyDate(revision)) return null
            return Ref(type.storageCode.toInt(), parts[2], size, revision, tag)
        }
    }

    @Test fun legacyProviderSemanticsAndLongTokens() {
        val types = arrayOf("2", "3", "MEDIASTORE", "DOCUMENT", "FILE", "2.0", "+003", "２", "-2", "2 ", "")
        val ids = arrayOf("QQ", "QUJC", "ABw", "A", "a-b_cA", "QR", "QQ==", "QQ/", "", "か", "\u001f", "\u00a0",
            "x".repeat(766) + "AA", "\ud800".repeat(400))
        val nums = arrayOf("0", "+0", "-0", "1", "-1", "1000", "１０００", "٩", "9223372036854775807",
            "9223372036854775808", "-9223372036854775808", "", " 1", "1f", "002", "00".repeat(256) + "1")
        val tags = arrayOf("", ":date", ":generation", ":unknown", ":date:date", ":")
        val r = Random(252)
        repeat(12_288) {
            val kind = types.random(r)
            val id = ids.random(r)
            val size = nums.random(r)
            val revision = nums.random(r)
            val before = "provider:$kind:$id:$size:$revision${tags.random(r)}"
            val after =
                if (r.nextBoolean()) "provider:$kind:$id:$size:$revision${tags.random(r)}"
                else "provider:${types.random(r)}:${ids.random(r)}:${nums.random(r)}:${nums.random(r)}"
            val a = parse(before)
            val b = parse(after)
            assertEquals(a?.canonical() == true, ProviderIdentityPolicy.valid(before))
            val document = ProviderIdentityPolicy.documentId(before)
            assertEquals(a?.takeIf { it.type == 2 }?.id, if (document < 0) null
                else before.substring((document ushr 32).toInt(), document.toInt()))
            val both = a != null && b != null
            val expected = booleanArrayOf(
                both && a == b,
                both && a!!.type == b!!.type && a.id == b.id,
                a?.type == 3 && b?.type == 3 && a.source() != b.source(),
                a?.type == 3 && a.tag == null && b?.tag != null && legacyDate(a.revision) && a == b.copy(tag = null),
                both && a != b && a!!.canonical() && b!!.canonical(),
            )
            for (op in expected.indices) {
                assertEquals("operation $op: $before // $after", expected[op],
                    ProviderIdentityPolicy.compare(op, before, after))
            }
        }
    }
}
