package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class RetentionResolutionOwnerTest {
    private val size = RetentionMode.SIZE
    private val time = RetentionMode.TIME
    private val recovery = RetentionConfiguration(time, 1L, 1L shl 40, 512L, Long.MAX_VALUE)
    private val defaults = defaultRetentionConfiguration()

    /** A frozen independent nullable-field oracle. Android file access plays no part here. */
    private fun oldMerge(values: RetentionPreferenceValues, fallback: RetentionConfiguration?, legacy: Boolean): RetentionConfiguration? {
        val (explicit, code, a, b, c, d, digest) = values
        if ((!digest && !legacy) || listOf(a, b, c, d).any { it != null && it < 0L }) return null
        val timeComplete = a != null && c != null
        val sizeComplete = b != null && d != null
        val mode = when {
            explicit && code == size.storageCode.toInt() && sizeComplete -> size
            explicit && code == time.storageCode.toInt() && timeComplete -> time
            !explicit && sizeComplete && !timeComplete -> size
            !explicit && timeComplete && !sizeComplete -> time
            else -> return null
        }
        val alternate = fallback ?: defaults
        return RetentionConfiguration(mode, a ?: alternate.oneShotSeconds, b ?: alternate.oneShotSizeBytes,
            c ?: alternate.loopingSeconds, d ?: alternate.loopingSizeBytes)
    }

    @Test fun mergeKeepsEverySignedBoundaryAndExactLegacyQuantity() {
        val samples = listOf<Long?>(null, Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)
        for (explicit in listOf(false, true)) for (mode in listOf(null, -1, 0, 1, 99)) {
            for (a in samples) for (b in samples) for (c in samples) for (d in samples) {
                // The host test exercises the JNI argument order and the sentinel, not redundant disk reads.
                val values = RetentionPreferenceValues(explicit, mode, a, b, c, d)
                for (fallback in listOf(null, recovery)) {
                    assertEquals(oldMerge(values, fallback, legacy = true),
                        retentionConfigurationFromPreferences(values, fallback))
                }
            }
        }
        val legacy = RetentionPreferenceValues(true, size.storageCode.toInt(), null, 8L, null, 16L)
        assertEquals(null, retentionConfigurationFromPreferences(legacy, recovery, allowLegacyWithoutDigest = false))
        val expected = oldMerge(legacy, recovery, legacy = true)!!
        val digest = retentionConfigurationDigest(expected)
        for (text in listOf(null, "", digest.dropLast(1), "g".repeat(64), digest, digest.uppercase())) {
            val raw = legacy.copy(digestPresent = true, digest = text)
            val usable = text == digest || text == digest.uppercase()
            assertEquals(if (usable) expected else null,
                retentionConfigurationFromPreferences(raw, recovery, allowLegacyWithoutDigest = false))
        }
        // Internal callers already validate the recovery decoder, but direct probes cannot turn
        // malformed explicit values into absence or sanitize legacy fallback values by accident.
        val oddFallback = recovery.copy(oneShotSeconds = Long.MIN_VALUE)
        assertEquals(oldMerge(legacy, oddFallback, legacy = true),
            retentionConfigurationFromPreferences(legacy, oddFallback))
    }

    @Test fun exactSourceAndPostProofPlansDoNotConfuseLegacyOrMissingHistory() {
        val first = recovery.copy(mode = size, loopingSizeBytes = 8192L)
        val other = recovery.copy(loopingSizeBytes = 8192L)
        // Distinct-but-equal input assures equality is by value, selection by original reference.
        for (a in listOf(null, first, other)) for (b in listOf(null, first.copy(), other.copy())) {
            val disagree = a != null && b != null && a != b
            val plan = RetentionReadPlan.row(a, b)
            assertEquals((a == null && b == null) || disagree, RetentionReadPlan.probe(plan, display = false))
            assertEquals(disagree, RetentionReadPlan.probe(plan, display = true))
            for (history in listOf(false, true)) {
                val blocked = history && disagree
                val expected = when {
                    blocked -> null
                    a != null -> ResolvedRetentionConfiguration(a, RetentionConfigurationSource.PREFERENCES)
                    b != null -> ResolvedRetentionConfiguration(b, RetentionConfigurationSource.RECOVERY)
                    history -> null
                    else -> ResolvedRetentionConfiguration(defaults, RetentionConfigurationSource.DEFAULTS)
                }
                val actual = resolveRetentionConfiguration(a, b, history)
                assertEquals(expected, actual)
                when (actual?.source) {
                    RetentionConfigurationSource.PREFERENCES -> assertSame(a, actual.configuration)
                    RetentionConfigurationSource.RECOVERY -> assertSame(b, actual.configuration)
                    else -> Unit
                }
                assertSame(if (blocked) b else a ?: b, preferredRetentionConfigurationForRead(a, b, history))
            }
        }
        for (proof in 0 until 16) {
            fun bit(mask: Int) = proof and mask != 0
            val expected = if (!bit(1)) 3 else if (bit(2) && bit(4) && bit(8)) 0 else 1
            assertEquals(expected, RetentionReadPlan.publication(bit(1), bit(2), bit(4), bit(8)))
        }
    }
}
