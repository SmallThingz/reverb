package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Test

class PreviewQuietLedgerTest {
    @Test fun nativeLedgerRejectsMalformedOrExhaustedClaimsWithoutWrapping() {
        val full = (Int.MAX_VALUE.toLong() shl 33) or 1L
        assertEquals(full, ShuttlePcmNative.retirement(full, -1, 1))
        val lastUnsafe = ShuttlePcmNative.retirement(full, 1, 2)
        assertEquals(full + 5, lastUnsafe)
        assertEquals(full - (1L shl 33), ShuttlePcmNative.retirement(lastUnsafe, 2, 0))
        // Unsafe without an owner, empty marked pending, or a pending owner marked quiet.
        for (invalid in longArrayOf(6, 1, 1L shl 33)) {
            assertEquals(invalid, ShuttlePcmNative.retirement(invalid, 2, 0))
            assertEquals(invalid, ShuttlePcmNative.retirement(invalid, -1, 1))
        }
    }
}
