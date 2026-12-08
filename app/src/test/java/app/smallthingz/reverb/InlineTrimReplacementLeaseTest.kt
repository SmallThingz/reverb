package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeInlineTrimSave
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class InlineTrimReplacementLeaseTest {
    @Test fun oldTerminalCannotFinishReplacementAcceptedBeforeOrDuringDelivery() {
        val output = RecordingEntity("A", "synthetic.wav", "audio/wav", 1L, 2L, 3L,
            "PCM", RecordingStorageType.FILE, "dir")
        val failure = IllegalStateException("synthetic B")
        for (duringDelivery in listOf(false, true)) {
            val slot = NativeInlineTrimSave<RecordingEntity>()
            val events = mutableListOf<String>()
            var replacement = slot.active
            fun replace() {
                slot.detach()
                replacement = checkNotNull(slot.begin(true,
                    { error("B received A's success") },
                    { assertSame(failure, it); events += "B failed" },
                    { error("unexpected B fallback") }, { error("unexpected B fallback") },
                    { assertNull(slot.active); events += "B finished" }))
            }
            val a = checkNotNull(slot.begin(true,
                {
                    check(duringDelivery)
                    assertSame(output, it)
                    events += "A saved"
                    replace()
                },
                { error("unexpected A failure") },
                {
                    assertSame(output, it)
                    events += "A fallback"
                },
                { error("unexpected A failure") },
                { error("retired A finish callback") }))
            if (!duringDelivery) replace()
            a.terminal(Result.success(output))
            val b = checkNotNull(slot.active)
            assertSame(replacement, b)
            check(b !== a)
            a.terminal(Result.failure(failure))
            assertSame(b, slot.active)
            b.terminal(Result.failure(failure))
            b.terminal(Result.failure(failure))
            assertNull(slot.active)
            val expected = if (duringDelivery) listOf("A saved", "A fallback") else listOf("A fallback")
            assertEquals(expected + listOf("B failed", "B finished"), events)
        }
    }
}
