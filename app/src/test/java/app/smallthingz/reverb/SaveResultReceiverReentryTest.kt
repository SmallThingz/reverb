package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SaveUiCallbackGate
import app.smallthingz.reverb.CaptureSaveStatus.Saved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class SaveResultReceiverReentryTest {
    @Test fun detachBeforeOrInsideSavedStatusUsesExactlyOneTerminalRoute() =
        checkRoutes(success = true)

    @Test fun detachBeforeOrInsideErrorUsesExactlyOneTerminalRoute() =
        checkRoutes(success = false)

    private fun checkRoutes(success: Boolean) {
        val row = RecordingEntity("opaque", "synthetic.wav", "audio/wav", 1L, 1L, 1L,
            "pcm", RecordingStorageType.FILE, "dir")
        val cause = IllegalStateException("synthetic")
        for (early in listOf(true, false)) {
            val calls = mutableListOf<String>()
            lateinit var receiver: SaveResultReceiver
            val gate = SaveUiCallbackGate<RecordingEntity, CaptureSaveStatus>(
                setSaving = {
                    assertFalse(it)
                    calls += "saving"
                    if (!success && early) receiver.detachUi()
                },
                onStatus = {
                    if (it is Saved) {
                        assertSame(row, it.recording)
                        calls += "status:saved"
                        receiver.detachUi()
                    } else {
                        assertEquals(null, it)
                        calls += "status:null"
                    }
                },
                onError = {
                    assertEquals("default failure", it)
                    calls += "error"
                    receiver.detachUi()
                },
                onSaved = { calls += "onSaved" },
                canDisplay = {
                    calls += "query"
                    if (success && early) receiver.detachUi()
                    true
                },
                savedStatus = ::Saved,
            )
            receiver = SaveResultReceiver(gate, object : ReverbService.AudioFileReceiver {
                override fun fileReady(recording: RecordingEntity) {
                    assertSame(row, recording)
                    calls += "fallback:saved"
                }
                override fun fileFailed(message: String, error: Throwable?) {
                    assertEquals("", message) // Fallback receives the original, not the UI default.
                    assertSame(cause, error)
                    calls += "fallback:error"
                }
            }, { "default failure" }, onCommitted = {
                assertSame(row, it)
                calls += "commit"
            }, onTerminal = {
                assertSame(receiver, it)
                calls += "terminal"
            }, onUiTerminal = { calls += "retired UI terminal" })
            if (success) receiver.fileReady(row) else receiver.fileFailed("", cause)
            receiver.fileReady(row)
            receiver.fileFailed("late", null)
            receiver.fileCancelled()
            val expected = when {
                success && early -> listOf("commit", "query", "fallback:saved", "terminal")
                success -> listOf("commit", "query", "status:saved", "terminal")
                early -> listOf("query", "saving", "fallback:error", "terminal")
                else -> listOf("query", "saving", "status:null", "error", "terminal")
            }
            assertEquals(expected, calls)
            assertFalse(gate.attached)
        }
    }
}
