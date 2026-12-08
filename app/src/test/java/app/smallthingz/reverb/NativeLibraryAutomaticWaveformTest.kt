package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryWaveformMotion
import android.animation.ValueAnimator
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.View
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowLooper
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [RangeMathLoaderShadow::class,
    RangeMathRasterShadow::class, AutomaticWaveformLayersShadow::class], instrumentedPackages = [
    "app.smallthingz.reverb.ReverbAndroidRuntime", "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster",
    "app.smallthingz.nativecomponents.reverb.RangeLayers"])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryAutomaticWaveformTest {

    @Test fun viewResetRetiresPendingUploadAndFrameButZeroBuiltLoadingCanRestart() {
        // Use the existing class-level raster/layers shadows, NOT the cache/provider Fixture.
        val activity = visibleWaveformActivity()
        val root = FrameLayout(activity.get())
        val view = app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView(activity.get(),
            R.string.range_export_duration, R.id.native_home_timeline_controls, { _, _ -> }, {}, {})
        val priorScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val layers = AutomaticWaveformLayersShadow
        fun motion(): NativeLibraryWaveformMotion? = ReflectionHelpers.getField(view, "waveformMotion")
        val data = floatArrayOf(.2f, .6f)
        try {
            setScale.invoke(null, 1f)
            activity.get().setContentView(root)
            root.addView(view, 120, 48)
            view.layout(0, 0, 120, 48)
            layers.reset()
            view.waveformProgress(data, 0, data, 0, true, true)
            val old = requireNotNull(motion())
            view.waveformProgress(data, 1, data, 1, true, true)
            assertTrue(old.framePending)
            view.clearWaveformProgress()
            assertNull(motion())
            assertFalse(old.framePending)
            assertEquals(1, layers.retirements)
            view.draw(Canvas())
            assertNull(layers.samples)
            view.clearWaveformProgress()
            assertEquals(1, layers.retirements)

            view.waveformProgress(data, 0, data, 0, true, true)
            assertNotSame(old, requireNotNull(motion()))
            view.waveformProgress(data, 2, data, 1, true, true)
            view.draw(Canvas())
            assertEquals(2 to 1, layers.samples)
            root.removeView(view) // Already retired natively; arrays ordinarily retained for reattach.
            assertEquals(2, layers.retirements)
            view.waveformProgress(data, 0, data, 0, false, false) // Legacy reset sentinel
            assertEquals(2, layers.retirements)
            assertNull(ReflectionHelpers.getField<FloatArray?>(view, "lastDetail"))
            view.close()
            view.waveformProgress(data, 2, data, 2, true, true)
            view.clearWaveformProgress()
            assertNull(motion())
            assertEquals(2, layers.retirements)
        } finally {
            try { view.close() } finally {
                setScale.invoke(null, priorScale)
                activity.pause().stop().destroy()
                layers.reset()
            }
        }
    }

    @Test fun automaticWarmCacheWaitsForProofThenUsesLatestSameRevisionCacheWithoutOpeningReader() =
        Fixture(warmCache = true).use { f ->
            val range = f.range
            assertEquals("", range.row.waveformData)
            assertTrue(f.verified.waveformData.isNotBlank())
            assertEquals(f.verified.copy(waveformData = "", waveformRevision = ""), range.row)
            repeat(3) { f.bindPage() }
            assertTrue(f.controlsVisible())
            assertEquals(1000, range.duration)
            f.assertDeferred()
            f.prove()
            f.assertWaveform(opens = 0, writes = 0)
            assertSame(range, f.range)
            assertEquals(0, f.provider.queries.get())
            val coarse = f.coarse()
            f.refresh(f.verified)
            repeat(3) { f.bindPage() }
            assertSame(coarse, f.coarse())
            assertEquals(0, f.provider.opens.get())
            assertEquals(0, f.cacheWrites())
        }

    @Test fun automaticUncachedProofAdmitsExactlyOneDetailReaderAndRepeatedBindingDoesNotRestartIt() =
        Fixture().use { f ->
            assertTrue(f.controlsVisible())
            f.assertDeferred()
            f.prove()
            f.assertWaveform(1, 1)
            val cached = f.stored()
            assertTrue(isValidRecordingWaveformCache(cached, cached.waveformData, cached.waveformRevision))
            repeat(4) { f.refresh(cached) }
            assertEquals(1, f.provider.opens.get())
            assertEquals(1, f.cacheWrites())
        }

    @Test fun authoritativeLastSeenRevisionReplacementStillUsesOneAutomaticDetailPass() = Fixture().use { f ->
        val old = f.range
        f.assertDeferred()
        val revision = f.verified.copy(lastSeenAtMillis = f.verified.lastSeenAtMillis + 1)
        f.prove(revision)
        assertNotSame(old, f.range)
        assertEquals(revision.lastSeenAtMillis, f.range.row.lastSeenAtMillis)
        f.assertWaveform(1, 1)
    }

    @Test fun automaticOwnerCreatedAfterProofStillUsesOneDetailPass() =
        Fixture(cheapMiss = true, mountAutomaticOnOpen = false).use { f ->
            assertFalse(f.controlsVisible())
            f.prove()
            val owner = f.range
            assertTrue(f.controlsVisible())
            assertFalse(owner.view.isAttachedToWindow)
            f.assertDeferred()
            f.attach(owner)
            f.assertWaveform(1, 1)
            assertSame(owner, f.range)
        }

    @Test fun closingBeforeProofNeverAdmitsReaderOrLateWaveformPublication() = Fixture().use { f ->
        f.assertDeferred()
        f.screen.close()
        val publications = f.publications
        f.prove()
        assertEquals(publications, f.publications)
        f.assertNoReadOrCache()
        f.assertObserversReleased()
    }

    @Test fun proofWhileHiddenOrWithoutCurrentRowOwnerNeverAdmitsReader() {
        for (reason in listOf("hidden", "detached", "stale-owner")) Fixture().use { f ->
            val old = f.range
            when (reason) {
                "hidden" -> f.currentRoute = false
                "detached" -> f.collapse()
            }
            f.prove(if (reason == "stale-owner") f.verified.copy(fileIdentity = "replacement") else f.verified)
            repeat(3) { f.bindPage() }
            assertFalse(reason, old.loadingWaveform)
            assertNull(reason, f.motion(old))
            f.assertNoReadOrCache()
        }
        val io = QueuedDispatcher()
        Fixture(mountAutomaticOnOpen = false, waveformIo = io).use { f ->
            val owner = f.range
            f.prove()
            repeat(3) { f.bindPage() }
            assertEquals(owner.id, f.bindPage().single { it.kind == "library-range" }.id)
            assertFalse(owner.view.isAttachedToWindow)
            assertSame(owner, f.range)
            f.assertDeferred()
            assertTrue("A never-mounted selected range must not enqueue IO", io.tasks.isEmpty())
        }
    }

    @Test fun proofWhileStoppedWaitsForStartedThenAdmitsExactlyOneReader() = Fixture().use { f ->
        val owner = f.range
        f.stopActivity()
        f.prove()
        assertSame(owner, f.range)
        assertTrue(f.controlsVisible() && f.currentRoute)
        f.assertDeferred()
        f.startActivity()
        f.assertWaveform(1, 1)
        f.stopActivity()
        f.startActivity()
        f.settle()
        assertSame(owner, f.range)
        assertEquals(1, f.provider.opens.get())
        assertEquals(1, f.cacheWrites())
    }

    @Test fun closeAfterStoppedProofPreventsReadWhenActivityStartsLater() = Fixture().use { f ->
        f.stopActivity()
        f.prove()
        f.assertDeferred()
        f.screen.close()
        val publications = f.publications
        f.startActivity()
        f.settle()
        assertEquals(publications, f.publications)
        f.assertNoReadOrCache()
        f.assertObserversReleased()
    }

    @Test fun stoppingAfterAdmissionButBeforeQueuedJobRunsDefersReaderUntilNextStart() = Fixture().use { f ->
        f.queueProof(f.verified)
        assertTrue(f.range.loadingWaveform)
        assertTrue(f.ownerQueue.tasks.isNotEmpty())
        f.stopActivity()
        f.settle()
        f.assertDeferred()
        f.startActivity()
        f.assertWaveform(1, 1)
    }

    @Test fun stoppedQueuedIoDoesNotReadOrCacheAndRestartsOnce() {
        for (detach in listOf(false, true)) {
            val io = QueuedDispatcher()
            Fixture(waveformIo = io).use { f ->
                f.prove()
                val owner = f.range
                assertEquals(1, io.tasks.size)
                if (detach) f.detach(owner) else f.stopActivity()
                io.runOneOnIo()
                f.settle()
                f.assertDeferred()
                assertTrue("Revoked IO must wait for eligibility", io.tasks.isEmpty())
                if (detach) f.attach(owner) else f.startActivity()
                f.settle()
                assertSame(owner, f.range)
                assertEquals(1, io.tasks.size)
                io.runOneOnIo()
                f.assertWaveform(1, 1)
            }
        }
    }

    @Test fun queuedIoCannotUseRestoredEligibilityFromALaterBindingOrStart() {
        for (change in listOf("restart", "reattach", "remount view", "restore proof", "new owner", "new revision")) {
            val io = QueuedDispatcher()
            Fixture(waveformIo = io).use { f ->
                f.prove()
                assertEquals(change, 1, io.tasks.size)
                val old = f.range
                when (change) {
                    "restart" -> { f.stopActivity(); f.startActivity() }
                    "reattach" -> { f.screen.stop(); f.screen.start() }
                    "remount view" -> {
                        f.detach(old)
                        f.settle()
                        f.assertDeferred()
                        assertSame(old, f.range)
                        assertEquals(old.id, f.bindPage().single { it.kind == "library-range" }.id)
                        f.attach(old)
                    }
                    "restore proof" -> f.refresh(f.verified)
                    "new owner" -> { f.collapse(); f.screen.stop(); f.screen.start() }
                    "new revision" -> f.refresh(f.verified.copy(lastSeenAtMillis = f.verified.lastSeenAtMillis + 1))
                }
                f.settle()
                if (change == "new owner" || change == "new revision") assertNotSame(change, old, f.range)
                io.runOneOnIo()
                f.settle()
                f.assertNoReadOrCache()
                assertEquals(change, 1, io.tasks.size)
                io.runOneOnIo()
                f.assertWaveform(1, 1)
                assertTrue(change, io.tasks.isEmpty())
            }
        }
    }

    @Test fun manualDefaultStillBuildsCoarseAndDetailWithTwoReaderOpens() = Fixture(automatic = false).use { f ->
        assertTrue(f.controlsVisible())
        f.assertWaveform(2, 1)
        repeat(3) { f.bindPage() }
        assertEquals(2, f.provider.opens.get())
        assertEquals(1, f.cacheWrites())
    }

    private class Fixture(
        warmCache: Boolean = false,
        private val automatic: Boolean = true,
        cheapMiss: Boolean = false,
        mountAutomaticOnOpen: Boolean = true,
        private val waveformIo: CoroutineDispatcher = Dispatchers.IO,
    ) : AutoCloseable {
        private val app: Application = RuntimeEnvironment.getApplication()
        private val activity = visibleWaveformActivity()
        private val mount = FrameLayout(activity.get())
        private val priorScale = ValueAnimator.getDurationScale()
        private val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val ownerQueue = QueuedDispatcher()
        private val database = RecordingDatabase.getInstance(app)
        private val dao = database.recordingDao()
        private val payload = File.createTempFile("automatic-waveform-", ".wav", app.cacheDir).apply {
            val pcm = ByteArray(8_000 * 2) { index -> if (index % 2 == 0) 0 else 0x40 }
            writeBytes(PcmSampleFormat.PCM_16.wavEncoding.header(8_000, 1, pcm.size.toLong()) + pcm)
        }
        val provider = CountingWaveformProvider(payload)
        val verified: RecordingEntity
        private var catalogRow: RecordingEntity
        var currentRoute = true
        var publications = 0
        private val initialObservers = (activity.get().lifecycle as LifecycleRegistry).observerCount
        private var stopped = false
        private var resumed = true
        private var proof = CompletableDeferred<List<RecordingEntity>>()
        private val ranges = mutableListOf<NativeLibraryRange>()
        val range: NativeLibraryRange get() = ranges.last()
        val screen: NativeLibraryScreen

        init {
            activity.get().setContentView(mount)
            setScale.invoke(null, 0f)
            AutomaticWaveformLayersShadow.reset()
            provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
            ShadowContentResolver.registerProviderInternal("media", provider)
            val row = RecordingEntity(provider.uri.toString(), "waveform.wav", "audio/wav", 1L,
                1_000L, payload.length(), "PCM", RecordingStorageType.MEDIASTORE, MEDIA_STORE_DIRECTORY_ID,
                providerRecordingIdentity(RecordingStorageType.MEDIASTORE, provider.uri.toString(), payload.length(), 9L),
                createdAtMillis = 1L, lastSeenAtMillis = 1L)
            verified = if (warmCache) row.copy(waveformRevision = recordingWaveformRevision(row),
                waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { .4f })) else row
            catalogRow = verified
            runBlocking { dao.upsert(verified) }
            assertEquals(verified, stored())
            database.writableDatabase.apply {
                execSQL("CREATE TABLE waveform_test_writes (id TEXT)")
                execSQL("CREATE TRIGGER count_waveform_test_writes AFTER UPDATE OF waveformData ON recordings " +
                    "BEGIN INSERT INTO waveform_test_writes VALUES (NEW.id); END")
            }
            val host = object : NativeScreenHost {
                override val activity = this@Fixture.activity.get()
                override val isCurrentRoute get() = currentRoute
                override fun invalidate() { publications++ }
                override fun navigate(route: String) = error(route)
                override fun previewTheme(mode: AppThemeMode?) = Unit
                override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
                override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
            }
            val playback = if (automatic) RecordingPlaybackState(recording = row, prepared = true,
                playing = true, wantsPlayback = true, durationMillis = 1000) else RecordingPlaybackState()
            screen = NativeLibraryScreen(host,
                knownRecordings = { if (cheapMiss) emptyList() else librarySnapshotWithoutWaveformTrust(listOf(verified)) },
                refreshRecordings = { proof.await() }, playbackState = MutableStateFlow(playback),
                openDetail = { context, recording, id, scope, changed, failed ->
                    NativeLibraryRange(context, recording, id, CoroutineScope(scope.coroutineContext + ownerQueue),
                        changed, failed, waveformIo).also { range ->
                        ranges += range
                        if (automatic && mountAutomaticOnOpen) attach(range)
                    }
                })
            screen.start()
            settle()
            if (!automatic) {
                val rowId = bindPage().single { it.kind == "library-recording" }.id
                screen.action(rowId, "")
                assertFalse(range.view.isAttachedToWindow)
                assertTrue("Manual expansion admits waveform work before attachment", range.loadingWaveform)
                // Manual IO is admitted at expansion. Consume the separate one-shot playback
                // grant at a paused attachment without launching an audio service.
                activity.pause()
                resumed = false
                attach(range)
                settle()
                assertFalse(RecordingPlayback.hasPendingStart())
            }
        }

        fun attach(range: NativeLibraryRange) {
            RangeViewSlots.mount(mount, range.id, 0, 0, 300, 72)
            assertSame(mount, range.view.parent)
            assertTrue(range.view.isAttachedToWindow)
        }

        fun detach(range: NativeLibraryRange) {
            assertSame(mount, range.view.parent)
            mount.removeView(range.view)
            assertFalse(range.view.isAttachedToWindow)
        }

        fun cacheWrites() = database.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM waveform_test_writes WHERE id = ?", arrayOf(verified.id)).use {
            check(it.moveToFirst())
            it.getInt(0)
        }
        fun stored() = runBlocking { checkNotNull(dao.findById(verified.id)) }
        fun coarse(): FloatArray = ReflectionHelpers.getField(range.view, "lastCoarse")
        fun motion(owner: NativeLibraryRange): NativeLibraryWaveformMotion? =
            ReflectionHelpers.getField(owner.view, "waveformMotion")

        fun bindPage(): List<NativeItem> {
            val page = screen.page()
            page.libraryWindow?.let { if (it.slots.isNotEmpty()) it.request(it.revision, 0, it.slots.size) }
            return screen.page().items
        }
        fun controlsVisible() = bindPage().any { it.kind == "library-range" }
        fun collapse() { screen.action(bindPage().single { it.id.endsWith(".collapse") }.id, "") }

        fun queueProof(row: RecordingEntity) {
            catalogRow = row
            runBlocking { dao.upsert(row) }
            check(proof.complete(listOf(row)))
            ShadowLooper.idleMainLooper()
        }
        fun prove(row: RecordingEntity = verified) { queueProof(row); settle() }
        fun refresh(row: RecordingEntity) {
            proof = CompletableDeferred()
            ReflectionHelpers.callInstanceMethod<Unit>(screen, "refresh", ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
            prove(row)
        }
        fun stopActivity() {
            if (resumed) activity.pause()
            activity.stop()
            resumed = false
            stopped = true
        }
        fun startActivity() {
            activity.restart().start()
            stopped = false
        }
        private fun resumeActivity() {
            if (stopped) startActivity()
            if (!resumed) {
                activity.resume().visible().windowFocusChanged(true)
                resumed = true
            }
        }

        fun settle() {
            repeat(30) {
                ownerQueue.drain()
                ShadowLooper.idleMainLooper()
                if (ownerQueue.tasks.isEmpty()) return
            }
            error("Library owner did not settle")
        }

        fun assertNoReadOrCache() {
            assertEquals(0, provider.queries.get())
            assertEquals(0, provider.opens.get())
            assertEquals(0, cacheWrites())
            assertEquals(catalogRow, stored())
        }
        fun assertDeferred() {
            assertNoReadOrCache()
            assertFalse(range.loadingWaveform)
            assertNull("Deferred admission owns no decorative frame clock", motion(range))
        }

        fun assertWaveform(opens: Int, writes: Int) {
            val deadline = HostTestDeadline(8000)
            while (true) {
                settle()
                if (!range.loadingWaveform && cacheWrites() == writes) break
                check(deadline.hasTimeLeft()) { "Waveform worker failed to complete: opens=${provider.opens}, writes=${cacheWrites()}" }
                ownerQueue.tasks.poll(5, TimeUnit.MILLISECONDS)?.run()
            }
            assertEquals(opens, provider.opens.get())
            assertEquals(writes, cacheWrites())
            provider.assertClosed()
            if (writes > 0) {
                val row = stored()
                assertEquals(range.row.lastSeenAtMillis, row.lastSeenAtMillis)
                assertTrue(checkNotNull(decodeRecordingWaveform(row.waveformData)).any { it > 0f })
            }
            val view = range.view
            val waveformMotion = checkNotNull(motion(range)) { "Loaded range has no waveform motion" }
            if (!resumed) {
                assertEquals(Lifecycle.State.STARTED, activity.get().lifecycle.currentState)
                assertFalse("STARTED admits the reader while presentation is paused", view.hostResumed)
                assertFalse(waveformMotion.framePending)
            }
            resumeActivity()
            assertEquals(Lifecycle.State.RESUMED, activity.get().lifecycle.currentState)
            assertEquals(0f, ValueAnimator.getDurationScale(), 0f)
            assertFalse("Zero-scale motion must settle without scheduling a frame", waveformMotion.framePending)
            // Let the real window traverse the mounted slot on the paused main looper.
            ShadowLooper.idleMainLooper(34L, TimeUnit.MILLISECONDS)
            assertSame(view, range.view)
            assertSame(mount, view.parent)
            assertTrue("Range must be attached", view.isAttachedToWindow)
            assertTrue("The Library screen must resume its mounted range", view.hostResumed)
            assertTrue("Range and its ancestors must be shown", view.isShown)
            assertEquals("Range window visibility", View.VISIBLE, view.windowVisibility)
            assertEquals(300, view.measuredWidth)
            assertEquals(72, view.measuredHeight)
            assertEquals(view.measuredWidth, view.width)
            assertEquals(view.measuredHeight, view.height)
            mount.draw(Canvas(Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)))
            val projection = checkNotNull(AutomaticWaveformLayersShadow.samples)
            assertEquals(RANGE_WAVEFORM_COARSE_BUCKETS, projection.first)
            assertEquals(RANGE_WAVEFORM_DETAIL_BUCKETS, projection.second)
            assertTrue(coarse().any { it > 0f })
            val detail = ReflectionHelpers.getField<FloatArray>(range.view, "lastDetail")
            assertEquals(stored().waveformData, encodeRecordingWaveform(detail))
            val frame = checkNotNull(AutomaticWaveformLayersShadow.frames.lastOrNull()) {
                "The visible, resumed range did not publish RangeLayers.motion for the loaded waveform"
            }
            assertEquals(1f, frame.morphProgress, 0f)
            assertEquals(1f, frame.visibleCoarseFraction, 0f)
            assertEquals(1f, frame.visibleDetailFraction, 0f)
            assertFalse(waveformMotion.framePending)
        }

        fun assertObserversReleased() {
            resumeActivity()
            assertEquals(initialObservers, (activity.get().lifecycle as LifecycleRegistry).observerCount)
        }

        override fun close() {
            try {
                val scope = ReflectionHelpers.getField<CoroutineScope>(screen, "scope")
                val parent = checkNotNull(scope.coroutineContext[Job])
                screen.close()
                val deadline = HostTestDeadline(8000)
                while (!parent.isCompleted) {
                    (waveformIo as? QueuedDispatcher)?.let { io -> runBlocking(Dispatchers.IO) { io.drain() } }
                    settle()
                    check(deadline.hasTimeLeft()) { "Library still owns a waveform reader" }
                    if (!parent.isCompleted) ownerQueue.tasks.poll(5, TimeUnit.MILLISECONDS)?.run()
                }
                for (range in ranges) {
                    val preview = ReflectionHelpers.getField<TimelineAudioPreviewController>(range, "preview")
                    for (name in listOf("executor", "controlExecutor", "releaseExecutor")) {
                        val pool = ReflectionHelpers.getField<ExecutorService>(preview, name)
                        assertTrue("Preview $name must terminate", pool.awaitTermination(5, TimeUnit.SECONDS))
                    }
                }
                provider.assertClosed()
            } finally {
                RecordingPlayback.stop(verified)
                resumeActivity()
                activity.pause().stop().destroy()
                setScale.invoke(null, priorScale)
                provider.closeLeaked()
                database.writableDatabase.apply {
                    execSQL("DROP TRIGGER count_waveform_test_writes")
                    execSQL("DROP TABLE waveform_test_writes")
                }
                runBlocking { dao.deleteById(verified.id) }
                RecordingDatabase.resetAfterCorruption()
                check(payload.delete())
            }
        }
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        val tasks = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.add(block) }
        fun runOneOnIo() = runBlocking(Dispatchers.IO) {
            checkNotNull(tasks.poll()) { "Expected a queued waveform IO worker" }.run()
        }
        fun drain() { while (true) (tasks.poll() ?: return).run() }
    }

    private class CountingWaveformProvider(private val payload: File) : ContentProvider() {
        val uri: Uri = Uri.parse("content://media/external/audio/media/731951")
        val opens = AtomicInteger()
        val queries = AtomicInteger()
        private val descriptors = ConcurrentLinkedQueue<Pair<ParcelFileDescriptor, FileDescriptor>>()
        private val cursors = ConcurrentLinkedQueue<Cursor>()
        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            check(uri == this.uri)
            queries.incrementAndGet()
            val columns = requireNotNull(projection)
            val values: Map<String, Any> = mapOf(
                MediaStore.MediaColumns._ID to 731951L,
                MediaStore.MediaColumns.DISPLAY_NAME to "waveform.wav",
                MediaStore.MediaColumns.MIME_TYPE to "audio/wav",
                MediaStore.MediaColumns.SIZE to payload.length(),
                MediaStore.MediaColumns.DATE_MODIFIED to 100L,
                MediaStore.MediaColumns.GENERATION_MODIFIED to 9L,
                MediaStore.MediaColumns.RELATIVE_PATH to "Music/Reverb/",
                MediaStore.MediaColumns.IS_PENDING to 0,
            )
            return MatrixCursor(columns).also { cursor ->
                cursor.addRow(columns.map { checkNotNull(values[it]) { "Unexpected provider column $it" } })
                cursors.add(cursor)
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            check(uri == this.uri && mode == "r")
            opens.incrementAndGet()
            return ParcelFileDescriptor.open(payload, ParcelFileDescriptor.MODE_READ_ONLY).also {
                descriptors.add(it to it.fileDescriptor)
            }
        }

        override fun getType(uri: Uri) = "audio/wav"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Read-only waveform provider")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read-only waveform provider")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Read-only waveform provider")

        fun assertClosed() {
            assertTrue("Waveform reader descriptors must close", descriptors.all { !it.second.valid() })
            assertTrue("Waveform identity cursors must close", cursors.all { it.isClosed })
        }

        fun closeLeaked() {
            descriptors.forEach { (owner, fd) -> if (fd.valid()) owner.close() }
            cursors.forEach { if (!it.isClosed) it.close() }
        }
    }
}

private fun visibleWaveformActivity() = run {
    // Legacy graphics reads ADD_FLAG_APP_VISIBLE when setup registers the decor.
    val option = "robolectric.areWindowsMarkedVisible"
    val previous = System.setProperty(option, "true")
    try {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
    } finally {
        if (previous == null) System.clearProperty(option) else System.setProperty(option, previous)
    }
}

/** Record the values the Android range actually supplies to its native renderer. */
@Implements(className = "app.smallthingz.nativecomponents.reverb.RangeLayers", isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
internal class AutomaticWaveformLayersShadow {
    @Implementation fun bindDisplay(handle: Long, duration: Int, start: Int, end: Int, owner: Long, epoch: Long,
        position: Int, sampledAt: Long, playing: Boolean, lower: Int, upper: Int, active: Boolean, now: Long) {}
    @Implementation fun displayActive(handle: Long, active: Boolean, now: Long) {}

    @Implementation fun progress(handle: Long, coarse: FloatArray, coarseBuilt: Int, detail: FloatArray, detailBuilt: Int) {
        assertTrue(coarseBuilt in 0..coarse.size && detailBuilt in 0..detail.size)
        samples = coarseBuilt to detailBuilt
    }
    @Implementation fun motion(handle: Long, morph: Float, coarse: Float, detail: Float, phase: Float) {
        frames += NativeWaveformFrame(morph, coarse, detail, phase)
    }
    @Implementation fun body(handle: Long, w: Int, h: Int, density: Float, ink: Int, accent: Int): ByteBuffer? = null
    @Implementation fun libraryBody(handle: Long, w: Int, h: Int, density: Float, primary: Int, track: Int, tertiary: Int): ByteBuffer? = null
    @Implementation fun prepareBody(handle: Long, w: Int, h: Int, packet: FloatArray): Int = 0 // Same refusal as null legacy body; not a graphics implementation.
    @Implementation fun releaseBody(handle: Long) {}
    @Implementation fun retireWaveform(handle: Long) { retirements++ }

    companion object {
        var samples: Pair<Int, Int>? = null
        val frames = mutableListOf<NativeWaveformFrame>()
        var retirements = 0
        fun reset() { samples = null; frames.clear(); retirements = 0 }
    }
}
