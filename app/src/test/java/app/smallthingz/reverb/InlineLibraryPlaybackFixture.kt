package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.InlinePlaybackSeekQueue
import app.smallthingz.nativecomponents.reverb.RecordingPlaybackOwnership
import app.smallthingz.nativecomponents.reverb.NativeLibraryDetailBack
import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import android.animation.ValueAnimator
import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** The Activity registers its ordinary Back callback and constructs its actual Library screen.
 * Supply catalog rows and control media delivery at their IO boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [RangeMathLoaderShadow::class, RangeMathRasterShadow::class,
    InlineRangeLayersShadow::class, InlineRecordingPreviewShadow::class, InlineTrimWriterShadow::class], instrumentedPackages = [
    "app.smallthingz.reverb.ReverbAndroidRuntime", "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster",
    "app.smallthingz.nativecomponents.reverb.RangeLayers", "app.smallthingz.reverb.TimelineAudioPreviewController",
    "app.smallthingz.reverb.RecordingTrimKt",
])
@LooperMode(LooperMode.Mode.PAUSED)
abstract class InlineLibraryPlaybackFixture : InlineLibraryPlaybackEnvironment() {
    @Before fun openLibrary() = startLibraryEnvironment()
    @After fun closeLibrary() = stopLibraryEnvironment()
}

/** Shared Library setup for fixtures that supply their own JUnit runner and lifecycle. */
abstract class InlineLibraryPlaybackEnvironment {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    protected lateinit var controller: ActivityController<MainActivity>
        private set
    internal val activity get() = controller.get()
    internal lateinit var library: NativeLibraryScreen
    internal val detail: NativeLibraryRange? get() = ReflectionHelpers.getField(library, "range")
    internal val live get() = RecordingPlayback.state.value
    private val priorTransport = RecordingPlayback.state.value
    private val setAnimatorScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
        .apply { isAccessible = true }
    private var previousScale = 1f
    private var restorePreference: () -> Unit = {}
    private lateinit var mount: FrameLayout
    internal val a = row("A")
    internal val b = row("B")

    private var catalogRows = listOf(a, b)

    private fun row(name: String) = RecordingEntity("/fixture/$name.wav", "$name.wav", "audio/wav",
        1, 2000, 32044, "PCM", RecordingStorageType.FILE, "/fixture", "inode-$name")

    internal fun startLibraryEnvironment() {
        val prefs = getRecorderPreferences(app)
        val prior = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        restorePreference = { assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, prior).commit()) }
        assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
        previousScale = ValueAnimator.getDurationScale()
        setAnimatorScale.invoke(null, 1f)
        // Legacy graphics reads ADD_FLAG_APP_VISIBLE when the decor is registered.
        val option = "robolectric.areWindowsMarkedVisible"
        val previous = System.setProperty(option, "true")
        try {
            openLibraryWindow()
        } finally {
            if (previous == null) System.clearProperty(option) else System.setProperty(option, previous)
        }
        mount = FrameLayout(activity)
        ReflectionHelpers.getField<FrameLayout>(activity, "root").addView(mount)
        idle()
        frame()
        assertEquals("library", activity.nativeScreenRoute())
        assertEquals("Library Activity window visibility", android.view.View.VISIBLE, mount.windowVisibility)
    }

    private fun openLibraryWindow() {
        controller = Robolectric.buildActivity(MainActivity::class.java)
        controller.create(Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "library")) })
        library = ReflectionHelpers.callInstanceMethod(activity, "owner", ClassParameter.from(String::class.java, "library"))
        val catalog: suspend (Context) -> List<RecordingEntity> = { catalogRows }
        ReflectionHelpers.setField(library, "knownRecordings", catalog)
        ReflectionHelpers.setField(library, "refreshRecordings", catalog)
        // Suppress the unrelated background waveform read. All range, seek and trim methods stay real.
        val detailFactory: (Context, RecordingEntity, String, CoroutineScope, () -> Unit, (Throwable) -> Unit) -> NativeLibraryDetail =
            { context, row, id, scope, changed, failed ->
                val inactive = CoroutineScope(scope.coroutineContext + Job().also { it.cancel() })
                NativeLibraryRange(context, row, id, inactive, changed, failed)
            }
        ReflectionHelpers.setField(library, "openDetail", detailFactory)
        controller.start().resume()
        ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer").setStarted(false)
        ReflectionHelpers.getField<NativeWindowInsetsFrame>(activity, "insetHost").setMaterialTheme(null)
        controller.visible().windowFocusChanged(true)
    }

    internal fun idle() { shadowOf(Looper.getMainLooper()).idle() }

    internal fun frame() { ReflectionHelpers.getField<Runnable>(activity, "renderFrame").run() }

    internal fun actionId(suffix: String) = library.page().items.single { it.id.endsWith(".$suffix") }.id

    internal fun action(suffix: String, value: String = "") {
        val item = library.page().items.single { it.id.endsWith(".$suffix") }
        assertTrue(item.id, item.enabled)
        library.action(item.id, value)
        frame()
    }

    internal fun rowId(row: RecordingEntity) = library.page().items.single {
        it.label == row.displayName && it.kind == "library-recording"
    }.id

    internal fun open(row: RecordingEntity): NativeLibraryRange {
        val id = rowId(row)
        library.action(id, "")
        frame()
        val range = checkNotNull(detail)
        assertEquals(row, range.row)
        mount(range)
        return range
    }

    internal fun openFromNotification(row: RecordingEntity) {
        controller.newIntent(RecordingPlaybackRequest.intentFor(activity, row))
    }

    /** Deliver a catalog refresh while the expanded row owns its range. */
    internal fun refreshCatalog(row: RecordingEntity) = refreshCatalog(listOf(row))

    internal fun refreshCatalog(rows: List<RecordingEntity>) {
        catalogRows = rows
        ReflectionHelpers.callInstanceMethod<Unit>(library, "refresh",
            ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
        idle()
        frame()
    }

    internal fun mount(range: NativeLibraryRange) {
        RangeViewSlots.mount(mount, range.id, 0, 0, 1000, 64)
        assertSame(mount, range.view.parent)
        range.view.layout(0, 0, 1000, 64)
    }

    internal fun reattach(range: NativeLibraryRange) {
        mount.removeView(range.view)
        assertNull(range.view.parent)
        mount(range)
        frame()
        assertSame(range, detail)
    }

    internal fun touch(range: NativeLibraryRange, action: Int, x: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val e = MotionEvent.obtain(now, now, action, x, 20f, 0)
        return try { range.view.dispatchTouchEvent(e) } finally { e.recycle() }
    }

    internal fun publish(state: RecordingPlaybackState) {
        // Feed the real process-wide transport. A detached, idle cursor has no service-owned MediaPlayer.
        val publisher = RecordingPlaybackService()
        RecordingPlayback.attach(publisher)
        try { RecordingPlayback.publish(publisher, state) } finally { RecordingPlayback.detach(publisher) }
        idle()
    }

    internal fun retained(row: RecordingEntity, position: Int, generation: Long = 7) =
        RecordingPlaybackState(recording = row, positionMillis = position, durationMillis = 2000, generation = generation)

    internal fun nextIntent(): Intent? {
        val shadow = shadowOf(app)
        while (true) {
            val intent = shadow.nextStartedService ?: return null
            if (intent.component?.className == RecordingPlaybackService::class.java.name) return intent
        }
    }

    internal fun takeStart(intent: Intent) =
        RecordingPlayback.takeStart(intent.getLongExtra(RecordingPlaybackService.EXTRA_REQUEST, -1L))

    internal fun expectStart(row: RecordingEntity): RecordingPlayback.Start {
        val start = checkNotNull(takeStart(checkNotNull(nextIntent()) { "Expected a playback launch for ${row.id}" }))
        assertEquals(row, start.recording)
        return start
    }

    internal fun noStart() {
        assertNull("Unexpected playback service launch", nextIntent())
        assertFalse(RecordingPlayback.hasPendingStart())
    }

    internal fun withPlayer(exercise: (RecordingEntity, NativeLibraryRange, ShadowMediaPlayer, InlinePlaybackSeekQueue) -> Unit) =
        withPlayer(2000, exercise)

    /** Keep the service's registered MediaPlayer listeners and seek queue; delay only Android's callbacks. */
    internal fun withPlayer(durationMillis: Int,
        exercise: (RecordingEntity, NativeLibraryRange, ShadowMediaPlayer, InlinePlaybackSeekQueue) -> Unit) {
        require(durationMillis > 0)
        val dataBytes = durationMillis * 8L * PcmSampleFormat.PCM_16.bytesPerSample // 8 mono frames per millisecond
        val header = PcmSampleFormat.PCM_16.wavEncoding.header(8000, 1, dataBytes)
        val file = File.createTempFile("inline-authority-", ".wav", app.cacheDir)
        val controller = Robolectric.buildService(RecordingPlaybackService::class.java)
        val service = controller.get()
        val job = checkNotNull(ReflectionHelpers.getField<CoroutineScope>(service, "scope").coroutineContext[Job])
        var recording: RecordingEntity? = null
        try {
            RandomAccessFile(file, "rw").use { out ->
                out.write(header)
                out.setLength(header.size + dataBytes)
            }
            PlaybackSessionOsShadow.targetPath = file.absolutePath
            val row = a.copy(id = file.absolutePath, directoryId = checkNotNull(file.parent),
                durationMillis = durationMillis.toLong(), sizeBytes = file.length(), fileIdentity = resolveFileIdentity(file))
            recording = row
            assertTrue(row.fileIdentity.isNotBlank())
            catalogRows = listOf(row, b)
            library.stop()
            library.start()
            idle()
            ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(durationMillis, 120_000) }
            shadowOf(app.getSystemService(AudioManager::class.java))
                .setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            controller.create()
            val range = open(row)
            controller.withIntent(checkNotNull(nextIntent())).startCommand(0, 1)
            val media = prepareServicePlayer(service)
            assertEquals(durationMillis, live.durationMillis)
            val ownership = ReflectionHelpers.getField<RecordingPlaybackOwnership>(service, "ownership")
            exercise(row, range, media, ownership.seeks)
        } finally {
            recording?.let(RecordingPlayback::stop)
            controller.destroy()
            val deadline = HostTestDeadline(8000)
            while (!job.isCompleted && deadline.hasTimeLeft()) { idle(); Thread.sleep(5) }
            check(job.isCompleted) { "Playback worker still owns its source" }
            PlaybackSessionOsShadow.targetPath = ""
            ShadowMediaPlayer.resetStaticState()
            check(file.delete())
        }
    }

    internal fun prepareServicePlayer(service: RecordingPlaybackService): ShadowMediaPlayer {
        val deadline = HostTestDeadline(8000)
        fun player(): MediaPlayer? = ReflectionHelpers.getField(service, "player")
        while (player() == null && deadline.hasTimeLeft()) { idle(); Thread.sleep(5) }
        val media = Shadow.extract<ShadowMediaPlayer>(checkNotNull(player()) { "No registered service MediaPlayer" })
        assertTrue(live.wantsPlayback)
        assertFalse(live.prepared || live.playing || media.isReallyPlaying)
        media.setSeekDelay(-1)
        media.invokePreparedListener()
        idle()
        assertTrue(live.playing && media.isReallyPlaying)
        return media
    }

    internal fun gesture(progress: Float) {
        val dispatcher = activity.onBackPressedDispatcher
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT))
        dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT))
    }

    internal fun press() { activity.onBackPressedDispatcher.onBackPressed() }

    internal fun pressAttachedDetailBack() {
        val original = checkNotNull(detail)
        val trimming = original.trimming
        assertTrue(original.view.isAttachedToWindow)
        press()
        val exit = backAnimator()
        assertEquals(220L, exit.duration)
        exit.pause()
        exit.currentPlayTime = 219L
        assertSame(original, detail)
        assertEquals(trimming, original.trimming)
        exit.end()
    }

    internal fun backAnimator(): ValueAnimator {
        val back = checkNotNull(ReflectionHelpers.getField<NativeLibraryDetailBack<NativeLibraryDetailBackTarget>?>(
            activity, "libraryDetailBack"))
        return checkNotNull(ReflectionHelpers.getField<ValueAnimator?>(back, "animator")) {
            "Activity did not establish the Library detail animator"
        }
    }

    internal fun stopLibraryEnvironment() {
        try {
            InlineTrimWriterShadow.complete()
            // A controller can exist even when Activity.onCreate failed before installing the root.
            if (::controller.isInitialized) controller.close()
        } finally {
            InlineRecordingPreviewShadow.reset()
            try {
                RecordingPlayback.stop(a)
                RecordingPlayback.stop(b)
                publish(priorTransport)
            } finally {
                setAnimatorScale.invoke(null, previousScale)
                restorePreference()
            }
        }
    }
}

/** A Choreographer frame may draw the physically reattached range while the page renderer is headless. */
@Implements(className = "app.smallthingz.nativecomponents.reverb.RangeLayers", isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
internal class InlineRangeLayersShadow {
    data class DisplayBind(val handle: Long, val duration: Int, val start: Int, val end: Int,
        val owner: Long, val epoch: Long, val position: Int, val sampledAt: Long, val playing: Boolean,
        val lower: Int, val upper: Int, val active: Boolean, val now: Long)
    var observeBind: ((DisplayBind) -> Unit)? = null
    var binds = 0
        private set
    @Implementation fun bindDisplay(handle: Long, duration: Int, start: Int, end: Int, owner: Long, epoch: Long,
        position: Int, sampledAt: Long, playing: Boolean, lower: Int, upper: Int, active: Boolean, now: Long) {
        binds++
        observeBind?.invoke(DisplayBind(handle, duration, start, end, owner, epoch, position,
            sampledAt, playing, lower, upper, active, now))
    }
    @Implementation fun displayActive(handle: Long, active: Boolean, now: Long) {}

    @Implementation fun progress(handle: Long, coarse: FloatArray, coarseBuilt: Int, detail: FloatArray, detailBuilt: Int) {}
    @Implementation fun motion(handle: Long, morph: Float, coarse: Float, detail: Float, phase: Float) {}
    @Implementation fun retireWaveform(handle: Long) {}
    @Implementation fun body(handle: Long, width: Int, height: Int, density: Float, ink: Int, accent: Int): ByteBuffer? = null
    @Implementation fun libraryBody(handle: Long, w: Int, h: Int, density: Float, primary: Int, track: Int, tertiary: Int): ByteBuffer? = null
    @Implementation fun prepareBody(handle: Long, w: Int, h: Int, packet: FloatArray): Int = 0 // Same refusal as null legacy body; not a graphics implementation.
    @Implementation fun releaseBody(handle: Long) {}
}

@Implements(TimelineAudioPreviewController::class, isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
internal class InlineRecordingPreviewShadow {
    data class Preparation(val row: RecordingEntity, val ready: (Int) -> Unit, val failed: (Throwable) -> Unit)
    data class Preview(val row: RecordingEntity, val from: Int, val until: Int, val progress: (PreviewPlaybackSample) -> Unit,
        val finished: () -> Unit, val failed: (Throwable) -> Unit, val started: () -> Unit)

    data class Shuttle(val recording: RecordingEntity, val initialSeconds: Double,
        val authority: RecordingScrubAuthority?, val started: () -> Unit, val failedAfterStart: () -> Unit) {
        var stopped = false
        val updates = mutableListOf<Pair<Double, Float>>()
    }

    var onStopOnce: (() -> Unit)? = null
    private var activeShuttle: Shuttle? = null
    var startFault: Exception? = null
    var stopFault: Throwable? = null

    @Implementation fun startRecordingShuttle(context: Context, recording: RecordingEntity,
        atSeconds: Double, rate: Float, onStarted: () -> Unit, onFailureAfterStart: () -> Unit,
        onSourceCloseFailure: ((Throwable) -> Unit)?, fromSeconds: Double, untilSeconds: Double,
        ordinaryAuthority: RecordingScrubAuthority?) {
        activeShuttle?.stopped = true
        activeShuttle = Shuttle(recording, atSeconds, ordinaryAuthority, onStarted, onFailureAfterStart)
            .also(shuttles::add)
        startFault?.let { startFault = null; throw it }
    }

    @Implementation fun updateShuttle(atSeconds: Double, rate: Float, fromSeconds: Double, untilSeconds: Double) {
        activeShuttle?.updates?.add(atSeconds to rate)
    }

    @Implementation fun stopShuttle() {
        activeShuttle?.stopped = true
        activeShuttle = null
        stopFault?.let { stopFault = null; throw it }
        onStopOnce?.let { callback -> onStopOnce = null; callback() }
    }

    @Implementation fun prepareRecording(context: Context, recording: RecordingEntity, onPrepared: (Int) -> Unit,
        onError: (Throwable) -> Unit, onSourceCloseFailure: (Throwable) -> Unit) {
        preparations += Preparation(recording, onPrepared, onError)
    }

    @Implementation fun playRecording(context: Context, recording: RecordingEntity, fromMillis: Int, untilMillis: Int,
        onProgress: (PreviewPlaybackSample) -> Unit, onStarted: () -> Unit, onFinished: () -> Unit,
        onError: (Throwable) -> Unit): Boolean {
        previews += Preview(recording, fromMillis, untilMillis, onProgress, onFinished, onError, onStarted)
        if (!deferPreviewStart) onStarted()
        return true
    }

    companion object {
        val preparations = mutableListOf<Preparation>()
        var deferPreviewStart = false
        val previews = mutableListOf<Preview>()
        val shuttles = mutableListOf<Shuttle>()
        fun reset() { deferPreviewStart = false; preparations.clear(); previews.clear(); shuttles.clear() }
    }
}

// Hold the actual accepted screen commit at its output writer, without writing a recording.
@Implements(className = "app.smallthingz.reverb.RecordingTrimKt", isInAndroidSdk = false)
internal class InlineTrimWriterShadow {
    class Write internal constructor(
        val context: Context,
        val row: RecordingEntity,
        val from: Int,
        val until: Int,
        internal val continuation: Continuation<RecordingEntity>,
    ) {
        private var token: RecordingOperationToken? = null
        private var acquired = false

        fun acquireReservation() {
            check(held === this && !acquired)
            token = checkNotNull(recordingMutations.tryBegin(row.id))
            acquired = true
        }

        fun releaseReservation() {
            val owned = checkNotNull(token)
            token = null
            recordingMutations.finish(owned)
        }

        fun succeed(copy: RecordingEntity = row.copy(id = row.id + ".trim", displayName = "trim.wav")) =
            finish(Result.success(copy))

        fun fail(error: Throwable) = finish(Result.failure(error))

        private fun finish(outcome: Result<RecordingEntity>) {
            check(held === this)
            if (!acquired && outcome.isSuccess) acquireReservation()
            held = null
            if (token != null) releaseReservation()
            continuation.resumeWith(outcome)
        }
    }

    companion object {
        var held: Write? = null
            private set
        val pending: Continuation<RecordingEntity>? get() = held?.continuation
        @JvmStatic @Implementation fun saveTrimmedRecordingCopy(context: Context, row: RecordingEntity,
            start: Int, end: Int, continuation: Continuation<RecordingEntity>): Any {
            check(held == null && end > start)
            held = Write(context, row, start, end, continuation)
            return COROUTINE_SUSPENDED
        }
        fun complete() {
            held?.succeed()
        }
    }
}
