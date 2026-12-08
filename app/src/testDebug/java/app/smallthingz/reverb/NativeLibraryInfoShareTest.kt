package app.smallthingz.reverb

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore.MediaColumns
import java.io.IOException
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryInfoShareTest {
    private class RowIo : CoroutineDispatcher() {
        private val pending = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        val queued get() = pending.size
        fun runNext() { pending.removeFirst().run() }
    }

    @Test fun failedLocationShowsTheSelectedFilePathOrDocumentUri() {
        val io = RowIo()
        val lookedUp = mutableListOf<String>()
        LibraryScreenFixture(io) { _, row ->
            lookedUp += row.id
            throw IOException("Provider could not describe this location")
        }.use { f ->
            val document = f.b.copy(id = "content://documents/document/audio%3A42", storageType = RecordingStorageType.DOCUMENT)
            f.catalog = listOf(f.a, document)
            f.start()
            for (record in f.catalog) {
                f.menu(record, "info")
                fun location() = f.page().items.single { it.id.endsWith(".location") }.value
                assertEquals(f.host.activity.getString(R.string.recording_details_loading), location())
                assertEquals(0, io.queued)
                f.mountInfoLocation()
                f.idle()
                assertEquals("Only the mounted Info row starts a lookup", 1, io.queued)
                io.runNext()
                f.idle()
                assertEquals(record.id, location())
                assertNull(f.page().sheet)
                assertTrue(f.screen.back())
            }
            assertEquals(listOf(f.a.id, document.id), lookedUp)
        }
    }

    private class MediaRowProvider : ContentProvider() {
        val source = Uri.parse("content://media/external/audio/media/731952")
        val size = 8000L
        val generation = 7L
        var reads = 0
        override fun onCreate() = true
        override fun getType(uri: Uri) = "audio/wav"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
            check(uri == source)
            val columns = requireNotNull(projection)
            val metadata = mapOf(MediaColumns.SIZE to size, MediaColumns.DATE_MODIFIED to 100L,
                MediaColumns.GENERATION_MODIFIED to generation, MediaColumns.RELATIVE_PATH to "Music/Reverb/")
            reads++
            return MatrixCursor(columns).apply { addRow(columns.map(metadata::getValue)) }
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read-only provider")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read-only provider")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Read-only provider")
    }

    private fun prepareOffWindowShare(f: LibraryScreenFixture, provider: MediaRowProvider): RecordingEntity {
        provider.attachInfo(f.host.activity, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        val id = provider.source.toString()
        val storage = RecordingStorageType.MEDIASTORE
        val recording = f.a.copy(id = id, storageType = storage, directoryId = MEDIA_STORE_DIRECTORY_ID,
            sizeBytes = provider.size, fileIdentity = providerRecordingIdentity(storage, id, provider.size, provider.generation))
        f.catalog = listOf(recording) + List(100) { f.recording("row$it") }
        f.start()
        val open = f.row(recording).id
        f.tap(open, "long-press")
        val initial = checkNotNull(f.page().libraryWindow)
        initial.request(initial.revision, 80, 95)
        val page = f.page()
        val pinned = checkNotNull(page.libraryWindow)
        val menu = checkNotNull(page.anchoredMenu)
        assertEquals(open, menu.anchorId)
        assertTrue(pinned.itemRows.getValue(open) !in pinned.first until pinned.endExclusive)
        val share = menu.actions.single { it.id == "$open.share" && it.enabled }.id
        assertFalse(page.items.any { it.id == share })
        f.tap(share)
        assertNull(f.page().anchoredMenu)
        assertFalse(f.page().items.any { it.id == open || it.id == share })
        assertNull(shadowOf(f.host.activity).nextStartedActivity)
        return recording
    }

    @Test fun pinnedMenuShareDeliversOneReadGrantForTheAcceptedRevisionAfterUnmount() {
        val io = RowIo()
        LibraryScreenFixture(io).use { f ->
            val provider = MediaRowProvider()
            val row = prepareOffWindowShare(f, provider)
            io.runNext()
            f.idle()
            assertTrue(provider.reads > 0)
            assertNull(f.page().sheet)
            val activity = shadowOf(f.host.activity)
            val chooser = requireNotNull(activity.nextStartedActivity)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals(row.mimeType, send.type)
            assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            val stream = requireNotNull(send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            assertEquals(stream, send.clipData?.getItemAt(0)?.uri)
            val grant = requireNotNull(decodeVerifiedProviderPathSegments(stream.pathSegments))
            assertEquals(row.id, grant.sourceId)
            assertEquals(row.fileIdentity, grant.expectedIdentity)
            assertNull(activity.nextStartedActivity)
        }
    }

    @Test fun replacingThePinnedRecordingWhileShareIsPreparingRevokesDelivery() {
        val io = RowIo()
        LibraryScreenFixture(io).use { f ->
            val provider = MediaRowProvider()
            val row = prepareOffWindowShare(f, provider)
            val replacement = row.copy(fileIdentity = providerRecordingIdentity(row.storageType, row.id,
                row.sizeBytes, provider.generation + 1))
            f.catalog = listOf(replacement) + f.catalog.drop(1)
            f.tap("library.refresh")
            // The provider still returns the original revision. Delivery must also agree with the live catalog.
            io.runNext()
            f.idle()
            assertTrue(provider.reads > 0)
            assertNull(f.page().sheet)
            assertNull(shadowOf(f.host.activity).nextStartedActivity)
        }
    }

    @Test fun localeNotificationMountingAnotherVisibleAnchorWinsOverReturningOuterMount() {
        val io = RowIo()
        LibraryScreenFixture(io).use { f ->
            val activity = f.host.activity
            val group = android.widget.FrameLayout(activity)
            val a = android.widget.TextView(activity)
            val b = android.widget.TextView(activity)
            group.addView(a)
            group.addView(b)
            activity.setContentView(group)
            assertTrue(listOf(a, b).all { it.isAttachedToWindow && it.isShown &&
                it.windowVisibility == android.view.View.VISIBLE })

            // Switch only this owner's Resources between two genuine configuration contexts.
            // Do not mutate Activity/application Resources, Locale.default or device settings.
            fun resources(locale: java.util.Locale) = activity.createConfigurationContext(
                android.content.res.Configuration(activity.resources.configuration).apply { setLocale(locale) }
            ).resources
            var local = resources(java.util.Locale.ENGLISH)
            val context = object : android.content.ContextWrapper(activity) {
                override fun getResources(): android.content.res.Resources = local
            }
            val job = kotlinx.coroutines.Job()
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate + job)
            var replace = false
            var notifications = 0
            var reads = 0
            lateinit var owner: app.smallthingz.nativecomponents.reverb.NativeLibraryInfoPresentation<RecordingEntity>
            owner = app.smallthingz.nativecomponents.reverb.NativeLibraryInfoPresentation(context, scope, io,
                R.string.recording_details_loading, { first, second -> first === second }, { it.id },
                { _, row -> assertSame(f.a, row); reads++; "synthetic-$reads" }, {
                    notifications++
                    if (replace) {
                        replace = false
                        owner.mount(b)
                    }
                })
            try {
                owner.bind(f.a)
                owner.mount(a)
                f.idle()
                assertEquals(1, io.queued)
                io.runNext()
                f.idle()
                assertEquals("synthetic-1", owner.location)
                assertEquals(1, notifications)

                local = resources(java.util.Locale.FRENCH)
                replace = true
                owner.mount(a) // Locale change notifies synchronously; the callback mounts B on the same row.
                assertFalse(replace)
                assertEquals(2, notifications)
                group.removeView(a)
                assertFalse(a.isAttachedToWindow)
                assertTrue(b.isAttachedToWindow && b.isShown)
                f.idle()
                assertEquals(context.getString(R.string.recording_details_loading), owner.location)
                assertEquals(1, io.queued)
                io.runNext()
                f.idle()
                assertEquals("synthetic-2", owner.location)
                assertEquals(2, reads)
                assertEquals(3, notifications)
                assertEquals(0, io.queued)
            } finally {
                try { owner.close() } finally { job.cancel() }
            }
        }
    }
}
