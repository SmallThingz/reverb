package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import app.smallthingz.nativecomponents.reverb.InlineTrimResultReceiver
import app.smallthingz.nativecomponents.reverb.InlineTrimUiCallbackGate
import app.smallthingz.nativecomponents.reverb.NativeInlineTrimSave
import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

class InlineTrimTerminalTest : InlineLibraryPlaybackFixture() {
    private fun acceptAndRetire(): InlineTrimWriterShadow.Write {
        open(a)
        expectStart(a)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        action("start", "250")
        action("end", "1750")
        action("save")
        val write = requireNotNull(InlineTrimWriterShadow.held)
        assertEquals(a, write.row)
        assertEquals(250 to 1750, write.from to write.until)
        write.acquireReservation()
        val ownerField = library.javaClass.declaredFields.single { it.type == NativeInlineTrimSave::class.java }
        ownerField.isAccessible = true
        val slot = ownerField.get(library) as NativeInlineTrimSave<*>
        val receiver = requireNotNull(slot.active)
        val gate = ReflectionHelpers.getField<InlineTrimUiCallbackGate<*>>(receiver, "uiCallbacks")
        library.close() // Cancels the real screen scope while the provider owns the source.
        assertTrue(slot.active == null)
        assertFalse("Accepted trim still retains an Activity callback", gate.javaClass.declaredFields.any {
            it.isAccessible = true
            it.get(gate) is Function<*>
        })
        assertTrue(recordingMutations.isActive(a.id))
        return write
    }

    private fun recording() = RecordingEntity(
        id = "/recordings/trim.wav",
        displayName = "trim.wav",
        mimeType = "audio/wav",
        startedAtMillis = 1L,
        durationMillis = 2L,
        sizeBytes = 3L,
        codecSummary = "PCM",
        storageType = RecordingStorageType.FILE,
        directoryId = "/recordings",
        fileIdentity = "stat:test",
    )

    @Test
    fun committedTrim_survivesOwnerCancellationAndDeliversTerminalSuccess() = runBlocking {
        val saveStarted = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val terminal = CompletableDeferred<Result<RecordingEntity>>()
        val saved = recording()

        val owner = launch {
            runCommittedInlineTrim(
                save = {
                    saveStarted.complete(Unit)
                    releaseSave.await()
                    saved
                },
                onTerminal = { result -> terminal.complete(result) },
            )
        }

        saveStarted.await()
        owner.cancel()
        releaseSave.complete(Unit)
        owner.join()

        assertSame(saved, terminal.await().getOrThrow())

        val manager = requireNotNull(activity.getSystemService(NotificationManager::class.java))
        val notifications = shadowOf(manager)
        val app = activity.application
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val granted = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        val enabled = manager.areNotificationsEnabled()
        val copy = a.copy(id = "content://fixture/document/trimmed", storageType = RecordingStorageType.DOCUMENT,
            displayName = "Provider copy.wav", fileIdentity = "provider-copy")
        val tag = recordingSavedNotificationTag(copy.id)
        try {
            shadowOf(app).grantPermissions(permission)
            notifications.setNotificationsEnabled(true)
            acceptAndRetire().succeed(copy)
            val deadline = HostTestDeadline(5000)
            while (manager.activeNotifications.none { it.tag == tag } && deadline.hasTimeLeft()) {
                idle()
                Thread.sleep(5)
            }
            val notice = manager.activeNotifications.single { it.tag == tag }.notification
            assertEquals(copy.displayName, notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            val intent = Intent(shadowOf(notice.contentIntent).savedIntent)
            assertTrue(requireNotNull(RecordingPlaybackRequest.consume(intent)).matches(copy))
            assertFalse(recordingMutations.isActive(a.id))
        } finally {
            manager.activeNotifications.filter { it.tag == tag }.forEach { manager.cancel(tag, it.id) }
            notifications.setNotificationsEnabled(enabled)
            if (!granted) shadowOf(app).denyPermissions(permission)
        }
    }

    @Test
    fun committedTrim_survivesOwnerCancellationAndDeliversTerminalFailure() = runBlocking {
        val saveStarted = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val terminal = CompletableDeferred<Result<RecordingEntity>>()
        val expected = IOException("trim unavailable")

        val owner = launch {
            runCommittedInlineTrim(
                save = {
                    saveStarted.complete(Unit)
                    releaseSave.await()
                    throw expected
                },
                onTerminal = { result -> terminal.complete(result) },
            )
        }

        saveStarted.await()
        owner.cancel()
        releaseSave.complete(Unit)
        owner.join()

        assertSame(expected, terminal.await().exceptionOrNull())

        val previous = AppFeedbackCenter.events.value.map { it.id }.toSet()
        acceptAndRetire().fail(expected)
        idle()
        val feedback = AppFeedbackCenter.events.value.single { it.id !in previous }
        try {
            assertEquals(FeedbackTone.ERROR, feedback.tone)
            assertEquals(recordingTrimFailureMessage(activity, expected), feedback.message)
            assertFalse(recordingMutations.isActive(a.id))
        } finally { AppFeedbackCenter.acknowledge(feedback.id) }
    }

    @Test
    fun detachedTrimUiGate_rejectsTerminalUiDelivery() {
        var failed = false
        val gate = InlineTrimUiCallbackGate<RecordingEntity>(
            onSaved = { error("unexpected save") },
            onFailed = { failed = true },
            visible = true,
        )
        val error = IOException("trim failed")

        assertTrue(gate.failed(error))
        assertTrue(failed)

        gate.setVisible(false)
        failed = false
        assertFalse(gate.failed(error))
        assertTrue(failed)

        gate.detach()
        assertFalse("Detached trim gate retains a UI callback",
            gate.javaClass.declaredFields.any { field ->
                field.isAccessible = true
                field.get(gate) is Function<*>
            })
        failed = false
        assertFalse(gate.failed(error))
        assertFalse(failed)
    }
    @Test
    fun throwingVisibleTrimCallback_runsFallbackThenPreservesPrimaryFailure() {
        val saved = recording()
        val primary = IllegalStateException("ui callback failed")
        val events = mutableListOf<String>()
        lateinit var receiver: InlineTrimResultReceiver<RecordingEntity>
        receiver = InlineTrimResultReceiver<RecordingEntity>(
            onSaved = {
                events += "visible"
                throw primary
            },
            onFailed = { error("unexpected failure") },
            uiVisible = true,
            onDetachedSuccess = { events += "fallback" },
            onDetachedFailure = { error("unexpected detached failure") },
            onTerminal = { events += "finish" },
        )

        var observed: Throwable? = null
        try {
            receiver.terminal(Result.success(saved))
        } catch (error: Throwable) {
            observed = error
        }

        assertSame(primary, observed)
        assertEquals(listOf("visible", "fallback", "finish"), events)
    }

    @Test
    fun throwingTrimFallback_isSuppressedOnVisibleCallbackFailure() {
        val saved = recording()
        val primary = IllegalStateException("ui callback failed")
        val fallback = IllegalArgumentException("fallback failed")
        val slot = NativeInlineTrimSave<RecordingEntity>()
        val finished = mutableListOf<Boolean>()
        val receiver = requireNotNull(slot.begin(
            visible = true,
            onSaved = { assertTrue(slot.active != null); throw primary },
            onFailed = { error("unexpected failure") },
            onDetachedSuccess = { assertTrue(slot.active != null); throw fallback },
            onDetachedFailure = { error("unexpected detached failure") },
            onFinished = { finished += slot.active == null },
        ))

        var observed: Throwable? = null
        try {
            receiver.terminal(Result.success(saved))
        } catch (error: Throwable) {
            observed = error
        }

        assertSame(primary, observed)
        assertEquals(listOf(fallback), primary.suppressed.toList())
        receiver.terminal(Result.success(saved))
        assertEquals(listOf(true), finished)
    }

    @Test
    fun detachedTrimReceiver_usesFallbackAndFinishesOnlyOnce() {
        val saved = recording()
        val events = mutableListOf<String>()
        lateinit var receiver: InlineTrimResultReceiver<RecordingEntity>
        receiver = InlineTrimResultReceiver<RecordingEntity>(
            onSaved = { error("unexpected visible success") },
            onFailed = { error("unexpected visible failure") },
            uiVisible = true,
            onDetachedSuccess = { events += "fallback" },
            onDetachedFailure = { error("unexpected detached failure") },
            onTerminal = { events += "finish" },
        )
        receiver.detachUi()

        receiver.terminal(Result.success(saved))
        receiver.terminal(Result.success(saved))

        assertEquals(listOf("fallback", "finish"), events)
    }

    @Test
    fun detachedAcceptedTrim_survivesOwnerCancellationAndReportsFailureOnce() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val failure = IOException("accepted trim failed")
        val events = mutableListOf<String>()
        val receiver = InlineTrimResultReceiver<RecordingEntity>(
            onSaved = { error("retired UI received success") },
            onFailed = { error("retired UI received failure") },
            uiVisible = true,
            onDetachedSuccess = { error("unexpected detached success") },
            onDetachedFailure = { assertSame(failure, it); events += "fallback" },
            onTerminal = { events += "terminal" },
        )
        val owner = launch {
            runCommittedInlineTrim(
                save = { started.complete(Unit); release.await(); throw failure },
                onTerminal = receiver::terminal,
            )
        }
        started.await()
        receiver.detachUi()
        owner.cancel()
        release.complete(Unit)
        owner.join()
        receiver.terminal(Result.failure(failure))

        assertEquals(listOf("fallback", "terminal"), events)
    }

    @Test
    fun terminalCallbackVisibilityChange_controlsFallbackAfterCallbackReturns() {
        for (success in listOf(true, false)) for (visibleAfterCallback in listOf(true, false)) {
            val events = mutableListOf<String>()
            val saved = recording()
            val failure = IOException("trim failed")
            lateinit var receiver: InlineTrimResultReceiver<RecordingEntity>
            fun callback() {
                events += "callback"
                // A busy-state callback can synchronously rebind the retained row.
                receiver.setUiVisible(visibleAfterCallback)
            }
            receiver = InlineTrimResultReceiver<RecordingEntity>(
                onSaved = { assertSame(saved, it); callback() },
                onFailed = { assertSame(failure, it); callback() },
                uiVisible = !visibleAfterCallback,
                onDetachedSuccess = { assertSame(saved, it); events += "fallback" },
                onDetachedFailure = { assertSame(failure, it); events += "fallback" },
                onTerminal = { events += "terminal" },
            )
            val result = if (success) Result.success(saved) else Result.failure(failure)
            receiver.terminal(result)
            receiver.terminal(result)

            assertEquals(
                if (visibleAfterCallback) listOf("callback", "terminal")
                else listOf("callback", "fallback", "terminal"),
                events,
            )
        }
    }

}
