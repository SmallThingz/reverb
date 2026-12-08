package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeLibraryRefreshViewport
import app.smallthingz.nativecomponents.reverb.NativeLibraryRefreshPull
import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Checkable
import androidx.lifecycle.lifecycleScope
import app.smallthingz.reverb.*
import java.time.Duration
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeMainLibraryScrollbarGestureTest {
    @Test fun heldThumbExcludesSecondFingerEdgeDismissAndPullRefresh() = CatalogWindowFixture().use { f ->
        val v = f.viewport
        val thumb = f.begin()
        val edge = Contact(19, 8f, 100f)
        val center = edge.copy(x = v.width / 2f)
        val down = center.copy(y = 320f)
        val initial = v.scrollY
        f.touch.event(pointerDown, thumb, edge)
        f.touch.event(MotionEvent.ACTION_MOVE, thumb, edge.copy(y = 300f))
        f.touch.event(pointerUp, thumb, edge.copy(y = 300f))
        assertEquals("library", f.route)
        f.touch.event(pointerDown, thumb, center)
        f.touch.event(MotionEvent.ACTION_MOVE, thumb, down)
        f.settle()
        assertEquals(initial, v.scrollY)
        val refresh = v as NativeLibraryRefreshViewport
        assertEquals(0f, field<NativeLibraryRefreshPull>(refresh, "pull").fraction, 0f)
        val moved = thumb.copy(y = thumb.y + 160f)
        f.touch.event(MotionEvent.ACTION_MOVE, moved, down)
        f.settle()
        assertTrue(v.scrollY > initial)
        f.touch.event(MotionEvent.ACTION_POINTER_UP, moved, down)
        f.settle()
        val after = v.scrollY
        f.touch.event(MotionEvent.ACTION_MOVE, center)
        f.touch.event(MotionEvent.ACTION_UP, center)
        f.settle()
        assertEquals(after, v.scrollY)
        assertFalse("library.refresh" in f.actions)
        assertEquals("library", f.route)

        // At the very same physical x, a fresh body DOWN below the painted thumb owns close.
        v.scrollTo(0, 0)
        val below = f.thumb().copy(y = 200f)
        f.touch.event(MotionEvent.ACTION_DOWN, below)
        assertFalse(v.isThumbDragging)
        val released = below.copy(y = 350f)
        f.touch.event(MotionEvent.ACTION_MOVE, released)
        f.touch.event(MotionEvent.ACTION_UP, released)
        assertEquals("home", f.route)
    }

    @Test fun aSecondFingerOnTheThumbCannotTakeOverAnExistingBodyReservation() {
        for (atEdge in listOf(true, false)) CatalogWindowFixture().use { f ->
            val v = f.viewport
            val thumb = f.thumb().copy(id = 19)
            val body = Contact(7, if (atEdge) 8f else v.width / 2f, 270f)
            val initial = v.scrollY
            f.touch.event(MotionEvent.ACTION_DOWN, body)
            f.touch.event(pointerDown, body, thumb)
            assertFalse(v.isThumbDragging)
            val moved = thumb.copy(y = thumb.y + 160f)
            f.touch.event(MotionEvent.ACTION_MOVE, body, moved)
            f.touch.event(pointerUp, body, moved)
            f.settle()
            assertEquals(initial, v.scrollY)
            val first = body.copy(y = body.y + if (atEdge) 80f else -80f)
            val end = body.copy(y = body.y + if (atEdge) 140f else -140f)
            f.touch.event(MotionEvent.ACTION_MOVE, first)
            f.touch.event(MotionEvent.ACTION_MOVE, end)
            f.touch.event(MotionEvent.ACTION_UP, end)
            assertEquals(if (atEdge) "home" else "library", f.route)
            if (!atEdge) assertTrue(v.scrollY > initial)
        }
    }

    @Test fun incidentsKeepsTheCheckboxAndArbitratesThumbAndListInBothOrders(): Unit = CatalogWindowFixture(0).use { f ->
        val store = FixtureIncidentHistory(f.activity)
        val history = NativeIncidentHistory(IncidentHistoryController(store), f.activity.lifecycleScope)
        f.screen = NativeIncidentsScreen(f.library.host, history)
        f.route = "incidents"
        f.screen.start()
        f.settle()
        val v = f.viewport
        val ids = f.screen.page().items.filter { it.kind == "toggle" }.map { it.id }
        val checks = f.children().filter { it is Checkable }.toList()
        assertEquals(ids.size, checks.size)
        assertTrue(checks.size > 1)
        fun aligned(): Pair<View, Contact> {
            for (offset in 0..v.getChildAt(0).height step 24) {
                v.scrollTo(0, offset)
                val thumb = f.thumb()
                for (check in checks) {
                    val bounds = f.bounds(check)
                    if (thumb.y.toInt() in bounds.top until bounds.bottom) {
                        assertEquals(v.width - 16, bounds.right)
                        return check to Contact(7, bounds.right - 1f, thumb.y)
                    }
                }
            }
            error("No incident occurrence aligned with the painted thumb")
        }
        val (check, press) = aligned()
        val id = ids[checks.indexOf(check)].removePrefix("row.")
        assertFalse((check as Checkable).isChecked)
        f.touch.event(MotionEvent.ACTION_DOWN, press)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getTapTimeout().toLong() + 1))
        assertTrue(check.isPressed)
        assertFalse(v.isThumbDragging)
        f.touch.event(MotionEvent.ACTION_UP, press)
        f.settle()
        assertEquals(listOf(id), store.acknowledgements)
        assertEquals(listOf(id), history.controller.state.history.rows.filter { it.incident.acknowledged }.map { it.key })

        val thumb = f.begin()
        val center = Contact(19, v.width / 2f, 220f)
        val moved = center.copy(y = 120f)
        val initial = v.scrollY
        f.touch.event(pointerDown, thumb, center)
        f.touch.event(MotionEvent.ACTION_MOVE, thumb, moved)
        f.touch.event(pointerUp, thumb, moved)
        f.touch.event(MotionEvent.ACTION_UP, thumb)
        f.settle()
        assertEquals(initial, v.scrollY)

        val second = f.thumb()
        f.touch.event(MotionEvent.ACTION_DOWN, center)
        f.touch.event(pointerDown, center, second)
        assertFalse(v.isThumbDragging)
        f.touch.event(MotionEvent.ACTION_MOVE, center, second.copy(y = second.y + 160))
        f.touch.event(pointerUp, center, second.copy(y = second.y + 160))
        f.settle()
        assertEquals(initial, v.scrollY)
        f.touch.event(MotionEvent.ACTION_MOVE, center.copy(y = 160f))
        f.touch.event(MotionEvent.ACTION_MOVE, moved)
        assertTrue(v.scrollY > initial)
        f.touch.event(MotionEvent.ACTION_UP, moved)
    }

    @Test
    @Config(application = ReverbApplication::class, shadows = [JournalHostIoShadow::class, CatalogApplicationShadow::class],
        instrumentedPackages = ["app.smallthingz.reverb.ReverbApplication"])
    fun hiddenMainKeepsMetadataWhileReopenedLibraryRestoresProvenWaveform() = withCompletedSaveStartup { app ->
        val provider = LibraryScanProvider()
        provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        val id = provider.recordingUri.toString()
        val metadata = RecordingEntity(id, provider.name, "audio/wav", 100_000L, 1_000L,
            provider.size, "PCM", RecordingStorageType.MEDIASTORE, getOutputDirectoryId(app, null),
            fileIdentity = listedProviderRecordingIdentity(RecordingStorageType.MEDIASTORE, id,
                sizeKnown = true, sizeBytes = provider.size, revisionToken = provider.revision))
        val cached = metadata.copy(
            waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.5f }),
            waveformRevision = recordingWaveformRevision(metadata),
        )
        val dao = RecordingDatabase.getInstance(app).recordingDao()
        try {
            runBlocking { dao.upsert(cached) }
            val prefs = getRecorderPreferences(app)
            val prior = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
            try {
                assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
                val controller = Robolectric.buildActivity(MainActivity::class.java)
                controller.create(Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "library")) })
                    .start().resume().visible().windowFocusChanged(true)
                val activity = controller.get()
                fun owners() = field<Map<String, NativeScreen<NativePage>>>(activity, "owners")
                fun visible(): RecordingEntity? {
                    val library = owners()["library"] ?: return null
                    return field<List<LibraryListItem>>(library, "sections")
                        .filterIsInstance<LibraryListItem.Recording>().singleOrNull()?.recording
                }
                fun awaitScan(index: Int) = await("scan ${index + 1}") { provider.entered[index].count == 0L }
                try {
                    awaitScan(0)
                    await("Library presented with the first scan held") { activity.nativeScreenRoute() == "library" }
                    assertEquals(metadata, visible())
                    val library = owners().getValue("library")
                    activity.onBackPressedDispatcher.onBackPressed()
                    if (field<NativeScreenMotion>(activity, "motion").closingToHome) {
                        assertSame(library, owners()["library"])
                        assertNull(field<Job?>(activity, "hiddenLibraryRefresh"))
                    }
                    // Keep the first scan held while the main looper delivers the close animation frames.
                    await("Library close settled on Home") { activity.nativeScreenRoute() == "home" }
                    val hidden = checkNotNull(field<Job?>(activity, "hiddenLibraryRefresh"))
                    assertFalse("library" in owners())
                    provider.release[0].countDown()
                    awaitScan(1)
                    assertEquals(metadata, runBlocking { dao.listMetadata() }.single())
                    assertEquals(cached, runBlocking { dao.findById(id) })
                    provider.release[1].countDown()
                    await("hidden metadata refresh finished on Home") {
                        hidden.isCompleted && activity.nativeScreenRoute() == "home"
                    }
                    assertFalse(hidden.isCancelled)
                    assertEquals(metadata, runBlocking { RecordingRepository.listKnownMetadata(app) }.single())
                    assertEquals(1L, provider.entered[2].count)

                    assertTrue(activity.dispatchNativeAction("nav:library", ""))
                    awaitScan(2)
                    assertNull(field<Job?>(activity, "hiddenLibraryRefresh"))
                    assertEquals(metadata, visible())
                    provider.release[2].countDown()
                    await("reopened Library restored the verified waveform") { visible() == cached }
                    assertEquals(3, provider.scanCount)
                    assertEquals(metadata, runBlocking { dao.listMetadata() }.single())
                    assertEquals(cached, runBlocking { dao.findById(id) })
                } finally {
                    provider.release.forEach { it.countDown() }
                    controller.pause().stop().destroy()
                }
            } finally {
                assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, prior).commit())
            }
        } finally {
            provider.release.forEach { it.countDown() }
            runBlocking { dao.deleteById(id) }
        }
    }

    private fun await(boundary: String, reached: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            if (reached()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        error("Timed out waiting for $boundary")
    }

    private fun withCompletedSaveStartup(test: (Application) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val journal = durableSaveJournalRoot(app)
        check(journal.parentFile?.isDirectory == true && !journal.exists()) { "Expected a fresh app journal" }
        val coordinator = DurableSaveCoordinator::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val previousCoordinator = coordinator.get(null)
        val readiness = field<MutableStateFlow<DurableSaveJobs.Readiness>>(DurableSaveJobs, "mutableReadiness")
        val previousReadiness = readiness.value
        val notifications = field<CoroutineScope>(DurableSaveNotifications, "scope")
        val notificationJob = checkNotNull(notifications.coroutineContext[Job])
        val priorNotificationJobs = notificationJob.children.toSet()
        val started = DurableSaveNotifications::class.java.getDeclaredField("started").apply { isAccessible = true }
        val previousStarted = started.getBoolean(null)
        val previousRoot = ServiceStateOsShadow.fixtureRoot
        check(previousRoot == null)
        JournalHostIoShadow.reset()
        ServiceStateOsShadow.fixtureRoot = checkNotNull(app.filesDir.parentFile).toPath()
        try {
            coordinator.set(null, null)
            DurableSaveCoordinator.get(app).hydrateStartup()
            assertEquals(DurableSaveJobs.Readiness(loaded = true), DurableSaveJobs.readiness.value)
            test(app)
        } finally {
            try {
                runBlocking {
                    withTimeout(5_000) {
                        notificationJob.children.toList().filterNot { it in priorNotificationJobs }
                            .forEach { it.cancelAndJoin() }
                    }
                }
                JournalHostIoShadow.finishFixture()?.let { throw it }
            } finally {
                coordinator.set(null, previousCoordinator)
                started.setBoolean(null, previousStarted)
                readiness.value = previousReadiness
                ServiceStateOsShadow.fixtureRoot = previousRoot
            }
        }
    }

    private class LibraryScanProvider : ContentProvider() {
        private val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val recordingUri: Uri = ContentUris.withAppendedId(collection, 731952L)
        val name = "cached-waveform.wav"
        val size = 32_044L
        val revision = 9L
        val entered = List(3) { CountDownLatch(1) }
        val release = List(3) { CountDownLatch(1) }
        private val scans = AtomicInteger()
        val scanCount get() = scans.get()
        val returnedCursors = AtomicInteger()

        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            check(uri == collection) { "Expected a directory scan of the seeded recording" }
            val scan = scans.getAndIncrement()
            if (scan < entered.size) {
                entered[scan].countDown()
                check(release[scan].await(15, TimeUnit.SECONDS)) { "Library scan ${scan + 1} was never released" }
            }
            val values = mapOf(
                MediaStore.MediaColumns._ID to 731952L,
                MediaStore.MediaColumns.DISPLAY_NAME to name,
                MediaStore.MediaColumns.MIME_TYPE to "audio/wav",
                MediaStore.MediaColumns.SIZE to size,
                MediaStore.MediaColumns.DATE_MODIFIED to 100L,
                MediaStore.MediaColumns.GENERATION_MODIFIED to revision,
                MediaStore.MediaColumns.IS_PENDING to 0,
            )
            val columns = requireNotNull(projection)
            return MatrixCursor(columns).apply {
                addRow(columns.map(values::getValue))
                returnedCursors.incrementAndGet()
            }
        }

        override fun getType(uri: Uri) = "audio/wav"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read-only Library fixture")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read-only Library fixture")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read-only Library fixture")
    }

    private class FixtureIncidentHistory(private val context: Context) : IncidentHistoryAccess {
        override val revisions = MutableStateFlow(0L)
        val acknowledgements = mutableListOf<String>()
        private var incidents = List(25) { index ->
            RecordingIncident(occurredAtMillis = 1_700_000_000_000L + index * 1_000L, pid = index + 1)
        }

        override suspend fun readHistory(zone: ZoneId) =
            prepareIncidentHistory(incidents, zone = zone, resources = context.resources)

        override fun toggleAcknowledgedInBackground(incident: RecordingIncident) {
            val key = recordingIncidentPresentationKey(incident)
            acknowledgements += key
            incidents = incidents.map {
                if (recordingIncidentPresentationKey(it) == key) toggleRecordingIncidentAcknowledgement(it, 1L) else it
            }
            revisions.value++
        }

        override fun deleteInBackground(incidents: List<RecordingIncident>) = error("The gesture fixture never deletes")
    }

    private companion object {
        val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val pointerUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

        inline fun <reified T> field(owner: Any, name: String): T =
            generateSequence<Class<*>>(owner.javaClass) { it.superclass }
                .mapNotNull { type -> type.declaredFields.firstOrNull { it.name == name } }.first()
                .apply { isAccessible = true }.get(owner) as T
    }
}

/** The case runs the real save hydration under its scoped journal before starting MainActivity. */
@Implements(ReverbApplication::class, isInAndroidSdk = false)
class CatalogApplicationShadow : ShadowApplication() {
    @Implementation fun onCreate() = Unit
}
