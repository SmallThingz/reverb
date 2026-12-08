package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import app.smallthingz.nativecomponents.reverb.LibraryDetailMode
import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.app.PendingIntent
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.util.ReflectionHelpers

/** The screen gets independent first-paint and storage completions. Only a call to page()
 * represents a rendered frame, so a test can change transport before viewport consumption. */
internal open class PlaybackStateLibraryFixture(
    var catalog: List<RecordingEntity>,
    initial: RecordingPlaybackState = RecordingPlaybackState(),
    plan: suspend (Context, List<RecordingEntity>) -> RecordingDeletionPlan = RecordingDeletionConsent::planDeletion,
    prompt: (List<RecordingDeletionConsentTarget>) -> Deferred<Unit> = RecordingDeletionConsent::enqueueImmediate,
    submit: (Context, List<RecordingEntity>) -> Deferred<RecordingDeletionBatchResult> = RecordingRepository::deleteInBackground,
    stop: (RecordingEntity) -> Unit = RecordingPlayback::stop,
) : AutoCloseable {
    val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
    val app: Application = owner.get().application
    private val mount = FrameLayout(owner.get())
    val main = shadowOf(Looper.getMainLooper())
    private val priorPlayback = RecordingPlayback.state.value
    private val priorFeedback = AppFeedbackCenter.events.value.toList()
    private val publisher = Robolectric.buildService(RecordingPlaybackService::class.java).get()
    private var cheap = CompletableDeferred<List<RecordingEntity>>()
    private var scan = CompletableDeferred<List<RecordingEntity>>()
    private var startedScan: Deferred<List<RecordingEntity>>? = null
    var readKnown: suspend (Context) -> List<RecordingEntity> = { cheap.await() }
    private var observerGate: CompletableDeferred<Unit>? = null
    var knownReads = 0
        private set
    var scans = 0
        private set
    var publications = 0
        private set
    var onInvalidate: () -> Unit = {}
    val placements = mutableListOf<Pair<String, Int>>()
    val launches = mutableListOf<RecordingEntity>()
    val details = mutableListOf<Opened>()
    var rename: suspend (Context, RecordingEntity, String) -> RecordingEntity? =
        { context, row, name -> RecordingRepository.rename(context, row, name) }

    class Opened(val row: RecordingEntity, val detail: LibraryScreenFixture.Detail, val changed: () -> Unit) :
        NativeLibraryDetail by detail {
        val samples = mutableListOf<RecordingPlaybackState>()
        val automaticReads = mutableListOf<Boolean>()
        override fun loadWaveform(recording: RecordingEntity) {
            automaticReads += false
            detail.loadWaveform(recording)
        }
        override fun loadWaveform(recording: RecordingEntity, automatic: Boolean) {
            automaticReads += automatic
            detail.loadWaveform(recording, automatic)
        }
        override fun playback(state: RecordingPlaybackState) {
            samples += state
            detail.playback(state)
        }
        override fun close() {
            detail.close()
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private val observed = object : StateFlow<RecordingPlaybackState> by RecordingPlayback.state {
        override suspend fun collect(collector: FlowCollector<RecordingPlaybackState>): Nothing =
            RecordingPlayback.state.collect(FlowCollector { value ->
                observerGate?.await()
                collector.emit(value)
            })
    }
    private val host = object : NativeScreenHost {
        override val activity = owner.get()
        override fun invalidate() { publications++; onInvalidate() }
        override fun restoreViewport(rows: List<String>, index: Int, offset: Int) { placements += rows[index] to offset }
        override fun navigate(route: String) = error(route)
        override fun previewTheme(mode: AppThemeMode?) = Unit
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
    }
    val screen = NativeLibraryScreen(host, knownRecordings = { knownReads++; readKnown(it) },
        refreshRecordings = { scans++; scan.also { startedScan = it }.await() }, playbackState = observed, stopPlayback = stop,
        planDeletion = plan, enqueuePrompt = prompt, submitDeletion = submit,
        playSaved = { context, row ->
            launches += row
            assertTrue(RecordingPlayback.play(context, row))
        },
        openDetail = { context, row, id, _, changed, _ ->
            check(details.all { it.detail.closed })
            Opened(row, LibraryScreenFixture.Detail(id, View(context), row.durationMillis.toInt()), changed)
                .also(details::add)
        }, rowIo = Dispatchers.Main.immediate, describeLocation = { _, row -> row.id },
        renameRecording = { context, row, name -> rename(context, row, name) })

    init {
        grantDeclaredReceiverPermission(owner.get())
        owner.get().setContentView(mount)
        RecordingPlayback.attach(publisher)
        emit(initial)
    }

    val opened get() = details.singleOrNull { !it.detail.closed }
    val sections: List<LibraryListItem> get() = ReflectionHelpers.getField(screen, "sections")
    val records get() = sections.filterIsInstance<LibraryListItem.Recording>().map { it.recording }
    fun page() = screen.page()
    fun row(record: RecordingEntity) = page().items.single { it.kind.startsWith("library-recording") && it.label == record.displayName }
    fun window() = checkNotNull(page().libraryWindow)
    fun showAll() {
        val window = window()
        if (window.slots.isNotEmpty()) window.request(window.revision, 0, window.slots.size)
    }
    fun idle() { main.idle() }
    fun awaitOwner(description: String, ready: () -> Boolean) {
        val deadline = HostTestDeadline(5000L)
        while (!ready() && deadline.hasTimeLeft()) {
            idle()
            if (!ready()) Thread.sleep(2L)
        }
        assertTrue(description, ready())
    }
    fun emit(state: RecordingPlaybackState) { RecordingPlayback.publish(publisher, state); idle() }
    fun holdObserver() { check(observerGate == null); observerGate = CompletableDeferred() }
    fun releaseObserver() {
        val gate = requireNotNull(observerGate)
        observerGate = null
        check(gate.complete(Unit))
        idle()
    }

    fun beginOpen() {
        cheap = CompletableDeferred()
        holdScan()
        val before = knownReads
        screen.start()
        idle()
        assertEquals(before + 1, knownReads)
    }
    fun finishCheap(rows: List<RecordingEntity> = catalog) {
        val before = scans
        assertTrue(cheap.complete(rows))
        idle()
        assertEquals("Cheap read must admit the storage scan", before + 1, scans)
    }
    fun holdScan() { scan = CompletableDeferred() }
    fun finishScan(rows: List<RecordingEntity> = catalog) {
        assertSame("No storage scan is awaiting these rows", scan, startedScan)
        assertTrue(scan.complete(rows))
        idle()
    }
    fun failScan() {
        assertSame(scan, startedScan)
        assertTrue(scan.completeExceptionally(IOException("Recording directory unavailable")))
        idle()
    }
    fun open() { beginOpen(); finishCheap(); finishScan(); showAll() }
    fun hide() { screen.stop(); idle() }
    fun focus(value: Boolean) {
        owner.windowFocusChanged(value)
        idle()
        assertEquals(value, owner.get().window.decorView.hasWindowFocus())
    }
    fun dateChanged() {
        val before = publications
        app.contentResolver.notifyChange(Settings.System.getUriFor(Settings.System.TIME_12_24), null)
        idle()
        assertTrue("Library did not receive the time-format change", publications > before)
    }
    fun tap(id: String, value: String = "") {
        val page = page()
        val menu = page.anchoredMenu
        assertTrue("Missing or disabled action $id", if (menu == null) page.items.any { it.id == id && it.enabled }
            else id == menu.dismissId || menu.actions.any { it.id == id && it.enabled })
        screen.action(id, value)
        idle()
    }
    fun control(suffix: String, value: String = "") = tap(page().items.single { it.id.endsWith(".$suffix") }.id, value)
    fun menu(record: RecordingEntity, option: String) {
        val id = row(record).id
        tap(id, "long-press")
        tap("$id.$option")
    }
    fun attach(opened: Opened) {
        check(!opened.detail.closed)
        mount.addView(opened.view)
        assertTrue(opened.view.isAttachedToWindow)
        idle()
    }
    fun detach(opened: Opened) {
        mount.removeView(opened.view)
        assertFalse(opened.view.isAttachedToWindow)
    }
    fun completeDetail(opened: Opened) {
        opened.detail.prepared = true
        if (opened.detail.waveformReads.isNotEmpty()) opened.detail.loadingWaveform = false
        opened.changed()
        idle()
    }
    fun takeStart(row: RecordingEntity) {
        val intent = requireNotNull(shadowOf(app).nextStartedService) { "Expected playback start for ${row.id}" }
        assertEquals(RecordingPlaybackService::class.java.name, intent.component?.className)
        val start = requireNotNull(RecordingPlayback.takeStart(intent.getLongExtra(RecordingPlaybackService.EXTRA_REQUEST, -1)))
        assertEquals(row, start.recording)
    }
    fun noStart() {
        assertNull(shadowOf(app).nextStartedService)
        assertFalse(RecordingPlayback.hasPendingStart())
    }
    fun assertControls(row: RecordingEntity): Opened {
        val current = requireNotNull(opened)
        assertTrue(samePlaybackRecording(row, current.row))
        val page = page()
        assertEquals(current.id, page.items.single { it.kind == "library-range" }.id)
        assertEquals(row.displayName, page.items.single { it.id.endsWith(".name") }.label)
        return current
    }
    fun assertControlsOnly(row: RecordingEntity): Opened {
        val current = assertControls(row)
        val before = RecordingPlayback.state.value
        val cursor = current.detail.cursor
        if (!current.view.isAttachedToWindow) attach(current)
        completeDetail(current)
        assertTrue(current.detail.seeks.isEmpty())
        assertEquals(cursor, current.detail.cursor)
        assertEquals(before, RecordingPlayback.state.value)
        noStart()
        return current
    }
    fun assertNoControls() {
        assertNull(opened)
        assertFalse(page().items.any { it.kind == "library-range" })
    }
    fun assertInfo(row: RecordingEntity) {
        assertNoControls()
        assertNotNull(page().libraryInfo)
        assertEquals(LibraryDetailMode.INFO, page().detailTarget?.mode)
        assertEquals(row.id, screen.saveState().getString("id"))
        assertEquals(row.displayName, page().items.single { it.id.endsWith(".name") }.label)
    }

    override fun close() {
        try {
            onInvalidate = {}
            val scope = ReflectionHelpers.getField<CoroutineScope>(screen, "scope")
            val job = requireNotNull(scope.coroutineContext[Job])
            screen.close()
            observerGate?.complete(Unit)
            awaitOwner("Library owner still has pending work") { job.isCompleted }
            idle()
            assertTrue(details.all { it.detail.closed })
        } finally {
            try {
                for (row in launches + details.map { it.row }) RecordingPlayback.stop(row)
                RecordingPlayback.publish(publisher, priorPlayback)
                RecordingPlayback.detach(publisher)
                val previousIds = priorFeedback.mapTo(hashSetOf()) { it.id }
                AppFeedbackCenter.events.value.filterNot { it.id in previousIds }
                    .forEach(AppFeedbackCenter::acknowledgeDisplayed)
                assertEquals(priorFeedback, AppFeedbackCenter.events.value)
            } finally {
                owner.pause().stop().destroy()
            }
        }
    }
}
/** The DB captures its managed FILE roots at construction. Use this method's application for
 * both SQLite and repository reads, and return any pre-existing helper to its owner afterwards. */
internal fun withPlaybackFileCatalog(app: Application, rows: List<RecordingEntity>, test: (RecordingDao) -> Unit) {
    val singleton = RecordingDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
    val (previous, database) = synchronized(RecordingDatabase) {
        val saved = singleton.get(null)
        singleton.set(null, null)
        try {
            saved to RecordingDatabase.getInstance(app)
        } catch (failure: Throwable) {
            singleton.set(null, saved)
            throw failure
        }
    }
    try {
        val sqlite = database.writableDatabase
        assertEquals(app.getDatabasePath(DATABASE_FILE_NAME).canonicalFile, File(sqlite.path).canonicalFile)
        val directory = getSavedRecordingsDirectory(app).absolutePath
        val managed = ReflectionHelpers.getField<Set<String>>(database, "managedFileDirectoryIds")
        assertTrue("FILE directory $directory outside database roots $managed", directory in managed)
        val expected = rows.associate { row ->
            assertEquals(RecordingStorageType.FILE, row.storageType)
            assertEquals(directory, row.directoryId)
            assertEquals(directory, File(row.id).parent)
            row.id to row.directoryId
        }
        fun storedLocations(): Map<String, String> = sqlite.rawQuery("SELECT id, directoryId FROM recordings", null).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(cursor.getString(0), cursor.getString(1))
            }
        }
        assertEquals("Raw SQLite rows before seeding", emptyMap<String, String>(), storedLocations())
        val dao = database.recordingDao()
        try {
            runBlocking {
                for (row in rows) assertNull(dao.findById(row.id))
                dao.applyChanges(rows, emptyList())
            }
            assertEquals("Raw SQLite FILE locations", expected, storedLocations())
            assertEquals("FILE rows decoded by the production DAO", rows.toSet(), runBlocking { dao.listAll() }.toSet())
            test(dao)
        } finally {
            runBlocking { dao.applyChanges(emptyList(), expected.keys.toList()) }
        }
    } finally {
        synchronized(RecordingDatabase) {
            check(singleton.get(null) === database)
            try { RecordingDatabase.resetAfterCorruption() } finally { singleton.set(null, previous) }
        }
    }
}

/** A single foreign MediaStore row. Production snapshots its descriptor, builds the Android
 * write request and owns the receipt and journal through the user's actual consent result. */
internal class PlaybackConsentMedia(private val app: Application, template: RecordingEntity, writable: Boolean = false) : AutoCloseable {
    private val file = File.createTempFile("playback-consent-", ".wav", app.cacheDir)
    private val uri = Uri.parse("content://media/external/audio/media/42")
    private val previousPath = PlaybackSessionOsShadow.targetPath
    val row: RecordingEntity
    private val dao = RecordingDatabase.getInstance(app).recordingDao()
    private val ops = requireNotNull(app.getSystemService(AppOpsManager::class.java))
    private val priorOps = listOf(Manifest.permission.MANAGE_EXTERNAL_STORAGE, Manifest.permission.MANAGE_MEDIA).map {
        val op = checkNotNull(AppOpsManager.permissionToOp(it))
        op to ops.unsafeCheckOpNoThrow(op, app.applicationInfo.uid, app.opPackageName)
    }
    val context = object : ContextWrapper(app) {
        override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int) =
            PackageManager.PERMISSION_DENIED
        override fun checkContentUriPermissionFull(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
            check(uri == this@PlaybackConsentMedia.uri && modeFlags == Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            return if (writable) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
    }
    private val previousProvider = app.contentResolver.acquireContentProviderClient(uri)?.use { it.localContentProvider }
    val requests = mutableListOf<List<Uri>>()
    private val provider = object : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "audio/wav"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            require(uri == this@PlaybackConsentMedia.uri)
            val columns = requireNotNull(projection)
            val values = mapOf("_id" to 42L, "_display_name" to template.displayName, "_size" to file.length(),
                "date_modified" to 100L, "generation_modified" to 9L, "relative_path" to "Music/Reverb/",
                "mime_type" to "audio/wav", "owner_package_name" to "fixture.foreign", "is_pending" to 0)
            return MatrixCursor(columns).apply {
                if (file.exists()) addRow(columns.map(values::getValue))
            }
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            check(uri == this@PlaybackConsentMedia.uri && mode == "r")
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method != "create_write_request") return super.call(method, arg, extras)
            val clip = requireNotNull(extras?.getParcelable("clip_data", ClipData::class.java))
            requests += (0 until clip.itemCount).map { requireNotNull(clip.getItemAt(it).uri) }
            val sender = PendingIntent.getActivity(app, 42, Intent("reverb.test.PLAYBACK_CONSENT"),
                PendingIntent.FLAG_IMMUTABLE)
            return Bundle().apply { putParcelable("result", sender) }
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            check(uri == this@PlaybackConsentMedia.uri && file.delete())
            return 1
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?,
            selectionArgs: Array<out String>?) = error("Unexpected update")
        override fun insert(uri: Uri, values: ContentValues?) = error("Unexpected insert")
    }
    init {
        val bytes = ByteArray(32_000)
        file.outputStream().use {
            it.write(PcmSampleFormat.PCM_16.wavEncoding.header(8000, 1, bytes.size.toLong()))
            it.write(bytes)
        }
        row = template.copy(id = uri.toString(), sizeBytes = file.length(), storageType = RecordingStorageType.MEDIASTORE,
            directoryId = MEDIA_STORE_DIRECTORY_ID, fileIdentity = providerRecordingIdentity(
                RecordingStorageType.MEDIASTORE, uri.toString(), file.length(), 9L))
        runBlocking { check(dao.findById(row.id) == null); dao.upsert(row) }
        provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        ShadowEnvironment.addExternalDir("playback-state")
        for ((op, _) in priorOps) shadowOf(ops).setMode(op, app.applicationInfo.uid, app.opPackageName, AppOpsManager.MODE_IGNORED)
        PlaybackSessionOsShadow.targetPath = file.absolutePath
    }
    val payloadPresent get() = file.isFile
    fun catalogRow() = runBlocking { dao.findById(row.id) }
    override fun close() {
        try {
            runBlocking { dao.deleteById(row.id) }
        } finally {
            PlaybackSessionOsShadow.targetPath = previousPath
            for ((op, mode) in priorOps) shadowOf(ops).setMode(op, app.applicationInfo.uid, app.opPackageName, mode)
            ShadowContentResolver.registerProviderInternal("media", previousProvider)
            if (file.exists()) check(file.delete())
        }
    }
}
