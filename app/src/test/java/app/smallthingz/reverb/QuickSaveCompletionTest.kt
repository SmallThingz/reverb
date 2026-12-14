package app.smallthingz.reverb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickSaveCompletionTest {
    @Test fun shortenedSaveUsesFinalDurationAndToleratesOnlyMillisecondQuantization() {
        assertFalse(quickSaveWasShortened(120, 120_000L))
        assertFalse(quickSaveWasShortened(120, 119_999L))
        assertTrue(quickSaveWasShortened(120, 119_998L))
        assertTrue(quickSaveWasShortened(120, 32_500L))
        assertTrue(quickSaveWasShortened(86_400, 0L))
        assertFalse(quickSaveWasShortened(120, Long.MAX_VALUE))
    }

    @Test fun ordinaryExportsAndInvalidRequestedDurationsDoNotClaimAQuickSaveShortfall() {
        for (requested in listOf(Int.MIN_VALUE, -1, 0, 86_401, Int.MAX_VALUE)) {
            assertFalse(validQuickSaveSeconds(requested))
            assertFalse(quickSaveWasShortened(requested, 10_000L))
        }
        assertFalse(quickSaveWasShortened(120, -1L))
        assertFalse(quickSaveWasShortened(120, Long.MIN_VALUE))
    }

    @Test fun admissionAndCompletionAgreeAtEveryWholeSecondBoundary() {
        for (seconds in 1..86_400) {
            assertTrue(validQuickSaveSeconds(seconds))
            val millis = seconds * 1_000L
            assertTrue(quickSaveWasShortened(seconds, millis - 2))
            assertFalse(quickSaveWasShortened(seconds, millis - 1))
            assertFalse(quickSaveWasShortened(seconds, millis))
        }
    }
}
