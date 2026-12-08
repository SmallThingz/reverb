package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeOpening
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeSource
import app.smallthingz.nativecomponents.reverb.NativeLibraryRaster

import android.animation.ValueAnimator
import android.app.Application
import android.content.Context
import android.content.Intent
import android.widget.FrameLayout
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class,
    RangeMathLoaderShadow::class, LifetimeWaveformRaster::class, InlineRangeLayersShadow::class, LifetimeWaveformCache::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService", "app.smallthingz.reverb.ReverbAndroidRuntime",
        "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster", "app.smallthingz.nativecomponents.reverb.RangeLayers",
        "app.smallthingz.reverb.RecordingRepository"])
@LooperMode(LooperMode.Mode.PAUSED)
class NativePlaybackOwnerLifetimeTest : HomeDurationFixture() {
    private inline fun <reified T> field(owner: Any, name: String): T = ReflectionHelpers.getField(owner, name)
    private fun scopeJob(owner: Any) = checkNotNull(field<CoroutineScope>(owner, "scope").coroutineContext[Job])

    @Test fun rangeCloseRetiresCollectorsAndLifecycleObserverWithoutFabricatedOpening() {
        val lifecycle = activity.lifecycle as LifecycleRegistry
        val parent = checkNotNull(activity.lifecycleScope.coroutineContext[Job])
        val baseline = lifecycle.observerCount
        openRange(4.0)
        val draft = field<Any>(screen, "draft")
        val range = content()
        val view = field<NativeLibraryRangeView>(range, "view")
        val slot = view.parent as FrameLayout
        val contentJob = scopeJob(range)
        val watcher = field<Job>(draft, "playbackWatch")
        val player = field<TimelineAudioPreviewController>(field<NativeHomeRangePreview>(draft, "preview"), "player")
        val opening = field<NativeHomeRangeOpening>(range, "opening")
        val previousScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            setScale.invoke(null, 1f)
            // A hand-written window coordinate is not an authenticated captured-root body source.
            opening.prepare(NativeHomeRangeSource(40f, 60f, 20f, checkNotNull(view.windowToken)))
            view.layout(0, 0, 260, 96)
            assertTrue(opening.readyToSample())
            assertNull(field<ValueAnimator?>(opening, "animation"))
            assertFalse(opening.blocking)
            assertEquals(1f, view.alpha, 0f)
            assertTrue(watcher.isActive && contentJob.isActive)
            assertTrue(lifecycle.observerCount > baseline)
            assertTrue(parent.children.any { it === watcher })
            var publications = 0
            onInvalidated = { publications++ }
            screen.close()
            screen.close()
            val afterClose = publications
            controller.pause().resume()
            main.idle()
            assertEquals(afterClose, publications)
            assertNull(field<ValueAnimator?>(opening, "animation"))
            assertTrue(watcher.isCancelled && contentJob.isCancelled)
            assertFalse(parent.children.any { it === watcher })
            assertTrue(parent.isActive)
            assertNull(view.parent)
            RangeViewSlots.mount(slot, range.id, 0, 0, 200, 64)
            assertNull(view.parent)
            assertEquals(baseline, lifecycle.observerCount)
            awaitPreviewShutdown(player)
        } finally {
            setScale.invoke(null, previousScale)
            onInvalidated = {}
        }
    }

    @Test fun inlineSameRevisionReusesWaveformAndReplacementCloseRetiresActualOwners() {
        val lifecycle = activity.lifecycle as LifecycleRegistry
        val baseline = lifecycle.observerCount
        val hostView = FrameLayout(activity)
        activity.setContentView(hostView)
        var row = cachedRecording()
        var publications = 0
        val library = NativeLibraryScreen(object : NativeScreenHost {
            override val activity = this@NativePlaybackOwnerLifetimeTest.activity
            override fun navigate(route: String) = error(route)
            override fun invalidate() { publications++ }
            override fun previewTheme(mode: AppThemeMode?) = Unit
            override fun launchPicker(code: Int, intent: Intent) = error("Picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Permissions")
        }, knownRecordings = { listOf(row) }, refreshRecordings = { listOf(row) })
        fun detail() = field<NativeLibraryRange>(library, "range")
        fun mount(range: NativeLibraryRange) {
            RangeViewSlots.mount(hostView, range.id, 0, 0, 240, 64)
            assertTrue(range.view.isAttachedToWindow)
        }
        fun awaitSamples(range: NativeLibraryRange): FloatArray {
            val deadline = HostTestDeadline(5000)
            while (range.loadingWaveform && deadline.hasTimeLeft()) { main.idle(); Thread.sleep(2) }
            assertFalse(range.loadingWaveform)
            return field(range.view, "lastDetail")
        }
        val ordinary = RecordingPlayback.state.value
        val scope = scopeJob(library)
        try {
            library.start()
            main.idle()
            val id = library.page().items.single { it.label == row.displayName }.id
            library.action(id, "")
            val first = detail()
            mount(first)
            RecordingPlayback.pause(row) // Retire the fixture's admitted start before testing controls-only rebinds.
            val firstSamples = awaitSamples(first)
            assertEquals(0, LifetimeWaveformCache.writes)
            val firstLoad = field<Job>(first, "load")
            val firstPreview = field<TimelineAudioPreviewController>(first, "preview")
            val observers = lifecycle.observerCount
            assertTrue(observers > baseline)
            fun refresh() {
                ReflectionHelpers.callInstanceMethod<Unit>(library, "refresh",
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
                main.idle()
            }
            repeat(3) {
                refresh()
                assertSame(first, detail())
                assertSame(firstSamples, awaitSamples(first))
                assertSame(firstLoad, field<Job>(first, "load"))
            }
            row = row.copy(lastSeenAtMillis = row.lastSeenAtMillis + 1)
            refresh()
            val replacement = detail()
            assertNotSame(first, replacement)
            assertNull(first.view.parent)
            assertTrue(firstLoad.isCompleted)
            awaitPreviewShutdown(firstPreview)
            mount(replacement)
            assertNotSame(firstSamples, awaitSamples(replacement))
            assertEquals(observers, lifecycle.observerCount)
            assertEquals(0, LifetimeWaveformCache.writes)

            val watch = field<Job>(library, "watch")
            val load = field<Job>(replacement, "load")
            val replacementPreview = field<TimelineAudioPreviewController>(replacement, "preview")
            val stale = library.page().items.single { it.id.endsWith(".play") }.id
            val released = LifetimeWaveformRaster.releases
            val failure = IllegalStateException("Inline view cleanup")
            LifetimeWaveformRaster.failRelease = failure
            assertSame(failure, assertThrows(IllegalStateException::class.java) { library.close() })
            library.close()
            val afterClose = publications
            controller.pause().resume()
            library.action(stale, "")
            main.idle()
            assertEquals(afterClose, publications)
            assertEquals(released + 1, LifetimeWaveformRaster.releases)
            assertNull(replacement.view.parent)
            assertTrue(load.isCompleted && watch.isCancelled && scope.isCancelled)
            assertEquals(baseline, lifecycle.observerCount)
            assertTrue(checkNotNull(activity.lifecycleScope.coroutineContext[Job]).isActive)
            assertFalse(RecordingPlayback.hasPendingStart())
            assertEquals(ordinary, RecordingPlayback.state.value)
            awaitPreviewShutdown(replacementPreview)
        } finally {
            LifetimeWaveformRaster.failRelease = null
            library.close()
            RecordingPlayback.stop(row)
        }
    }

    private fun cachedRecording(): RecordingEntity {
        val row = RecordingEntity("/fixture/cached.wav", "cached.wav", "audio/wav", 1, 2000, 192044, "PCM",
            RecordingStorageType.FILE, "/fixture", "first", createdAtMillis = 1L, lastSeenAtMillis = 1L)
        return row.copy(waveformRevision = recordingWaveformRevision(row),
            waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { .4f }))
    }

    private fun awaitPreviewShutdown(player: TimelineAudioPreviewController) {
        for (name in listOf("executor", "controlExecutor", "releaseExecutor")) {
            assertTrue(name, field<ExecutorService>(player, name).awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}

/** Let the JVM observe the native handle boundary while keeping the Android view and preview owners real. */
@Implements(NativeLibraryRaster::class, isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
internal class LifetimeWaveformRaster {
    @Implementation fun create() = 1L
    @Implementation fun waveform(handle: Long, coarse: FloatArray, detail: FloatArray) {}
    @Implementation fun bind(handle: Long, duration: Int, start: Int, end: Int, transport: Long, epoch: Long,
        position: Int, sampledAt: Long, playing: Boolean, lower: Int, upper: Int) {}
    @Implementation fun release(handle: Long) {
        releases++
        failRelease?.let { failRelease = null; throw it }
    }

    companion object {
        var releases = 0
            private set
        var failRelease: IllegalStateException? = null
    }
}


@Implements(RecordingRepository::class, isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
internal class LifetimeWaveformCache {
    @Implementation fun cacheWaveform(context: Context, recording: RecordingEntity, data: String,
        revision: String, continuation: Continuation<Boolean>): Any {
        writes++
        return true
    }

    companion object {
        var writes = 0
            private set
    }
}
