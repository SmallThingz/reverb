package app.smallthingz.reverb

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.util.ReflectionHelpers
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeRecordingRenameOwnerTest {
    @Test fun sameAssetNameEnrichmentPreservesRawDraftAndValidationState() {
        // Retain the original legacy provider row as well as a revision-verified document.
        checkEnrichment(verified = false)
        checkEnrichment(verified = true)
    }

    private fun checkEnrichment(verified: Boolean) = Fixture(verified).use { f ->
        f.edit("  user draft  ")
        val draft = f.field()
        assertEquals("  user draft  ", draft.value)
        if (verified) assertNotNull(draft.editorRestoreKey)
        assertNull(draft.validationError)
        f.enrich("provider-enriched.wav", "PCM 24")
        assertEquals(draft, f.field())

        f.edit("bad/name")
        f.submit()
        val invalid = f.field()
        assertEquals("bad/name", invalid.value)
        assertEquals(f.illegalName, invalid.validationError)
        f.enrich("later-enrichment.wav", "PCM 24")
        assertEquals(invalid, f.field())
        f.assertValidation()
    }

    @Test fun revokedPresentationCannotEditOrSubmitAndReadmissionRetainsDraft() = Fixture().use { f ->
        f.edit("bad/name")
        val draft = f.field()
        f.admitted = false
        f.submit()
        assertEquals(draft, f.field())
        f.edit("stale connection")
        assertEquals(draft, f.field())
        f.admitted = true
        assertEquals(draft, f.field())
        f.edit("current draft")
        assertEquals("current draft", f.field().value)
        assertEquals(0, f.mutations)
    }

    @Test fun inactiveAndPausedOwnersRejectNewInputWithoutDiscardingTheirDraft() = Fixture().use { f ->
        f.edit("bad/name")
        val draft = f.field()
        f.screen.stop()
        f.edit("inactive")
        f.submit()
        f.screen.start()
        f.idle()
        assertEquals(draft, f.field())

        f.activity.pause()
        assertEquals(Lifecycle.State.STARTED, f.activity.get().lifecycle.currentState)
        f.submit()
        assertEquals(draft, f.field())
        f.edit("paused")
        assertEquals(draft, f.field())
        f.activity.resume()
        assertEquals(Lifecycle.State.RESUMED, f.activity.get().lifecycle.currentState)
        f.submit()
        f.assertValidation()
    }

    private class Fixture(verified: Boolean = true) : AutoCloseable {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
        val illegalName = activity.get().getString(R.string.rename_recording_illegal_chars)
        var admitted = true
        var mutations = 0
        private var scans = 0
        private val uri = "content://fixture/A"
        private var recording = RecordingEntity(uri, "original.wav", "audio/wav", 1L,
            2L, 3L, "PCM", RecordingStorageType.DOCUMENT, "directory",
            fileIdentity = if (verified) providerRecordingIdentity(RecordingStorageType.DOCUMENT, uri, 3L, 1L) else "")
        private val host = object : NativeScreenHost {
            override val activity = this@Fixture.activity.get()
            override val isCurrentRoute get() = admitted
            override fun invalidate() {}
            override fun navigate(route: String) = error(route)
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }
        val screen = NativeLibraryScreen(host, knownRecordings = { listOf(recording) },
            refreshRecordings = { scans++; listOf(recording) }, rowIo = Dispatchers.Main.immediate,
            renameRecording = { _, _, _ -> mutations++; null })
        private val fieldId: String
        private val saveId: String

        init {
            screen.start()
            idle()
            val row = screen.page().items.single { it.kind == "library-recording" && it.label == recording.displayName }
            screen.action(row.id, "long-press")
            val rename = requireNotNull(screen.page().anchoredMenu).actions.single { it.id == row.id + ".rename" }
            assertTrue(rename.enabled)
            screen.action(rename.id, "")
            val editor = field()
            fieldId = editor.id
            saveId = fieldId.removeSuffix(".name-edit") + ".save"
        }

        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        fun field() = screen.page().items.single { it.id.endsWith(".name-edit") }
        fun edit(text: String) { screen.action(fieldId, text); idle() }
        fun submit() { screen.action(saveId, ""); idle() }

        fun enrich(name: String, codec: String) {
            recording = recording.copy(displayName = name, codecSummary = codec)
            val before = scans
            // A fresh playback request refreshes the catalog. The open rename session
            // defers playback and receives the authoritative metadata in place.
            screen.openSavedRecording(RecordingPlaybackRequest("refresh-$name", recording.id,
                recording.storageType, recording.fileIdentity)) { error("Playback bypassed the rename editor") }
            idle()
            assertTrue(scans > before)
            val selected = ReflectionHelpers.getField<Any>(screen, "selected")
            assertEquals(fieldId.removeSuffix(".name-edit"), ReflectionHelpers.getField<String>(selected, "key"))
            assertEquals(recording, ReflectionHelpers.getField<RecordingEntity>(selected, "recording"))
        }

        fun assertValidation() {
            val page = screen.page()
            assertEquals(illegalName, page.items.single { it.id == fieldId }.validationError)
            assertEquals(illegalName, page.items.single { it.id.endsWith(".name-error") }.label)
            assertTrue(page.items.single { it.id == saveId }.enabled)
            assertEquals(0, mutations)
        }

        override fun close() {
            try { screen.close() } finally { activity.pause().stop().destroy() }
        }
    }
}
