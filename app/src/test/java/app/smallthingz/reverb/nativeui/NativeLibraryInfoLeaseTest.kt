package app.smallthingz.reverb.nativeui

import android.app.Application
import android.content.res.Configuration
import android.os.LocaleList
import android.view.View
import app.smallthingz.reverb.R
import app.smallthingz.reverb.RecordingEntity
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryInfoLeaseTest {
    @Test fun detachedPrefetchWaitsForFreshActiveBindAndRetainsCompletedLocation() = Fixture().use { f ->
        val screen = f.screen
        screen.detachLocation()
        screen.open()
        assertEquals(f.loading, f.location)
        assertEquals(0, f.io.pending.size)
        screen.attachLocation()
        screen.library.idle()
        assertEquals(0, f.io.pending.size)
        screen.present()
        screen.present()
        assertEquals(1, f.io.pending.size)
        f.startLookup()
        // The platform has returned on IO. Its UI continuation is still queued.
        f.finish("obsolete location")
        screen.detachLocation()
        screen.present()
        screen.attachLocation()
        screen.present()
        screen.library.idle()
        assertEquals(f.loading, f.location)
        f.startLookup()
        f.finish("fresh location")
        f.render()
        assertEquals("fresh location", f.location)
        screen.detachLocation()
        screen.present()
        screen.attachLocation()
        screen.present()
        f.render()
        assertEquals("fresh location", f.location)
        assertEquals(2, f.requests.size)
        assertTrue(f.io.pending.isEmpty())
    }

    @Test fun changedRecordingAndLocaleReloadOnlyFromAnActiveBinding() = Fixture().use { f ->
        f.screen.open()
        f.startLookup()
        f.finish("first folder")
        f.render()
        assertEquals("first folder", f.location)
        val moved = f.screen.library.a.copy(directoryId = "/moved")
        f.screen.detachLocation()
        f.screen.library.catalog = listOf(moved, f.screen.library.b)
        // The current catalog scan keeps the same verified recording ID and mounted expansion.
        ReflectionHelpers.callInstanceMethod<Unit>(f.screen.library.screen, "refresh",
            ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
        f.screen.library.idle()
        f.screen.present()
        assertEquals(f.loading, f.location)
        assertEquals(1, f.requests.size)
        assertTrue(f.io.pending.isEmpty())
        f.screen.attachLocation()
        f.screen.present()
        f.startLookup()
        assertEquals(moved, f.requests.last())
        f.finish("second folder")
        f.render()
        assertEquals("second folder", f.location)
        f.locale(Locale.FRENCH)
        f.screen.present()
        assertEquals(f.loading, f.location)
        f.startLookup()
        assertEquals(3, f.requests.size)
        f.finish("dossier")
        f.render()
        assertEquals("dossier", f.location)
    }

    @Test fun hidingCollapsingAndClosingSuppressAnAlreadyRunningLookup() = Fixture().use { f ->
        f.screen.open()
        f.startLookup()
        f.screen.location.visibility = View.INVISIBLE
        f.screen.present()
        f.finish("hidden result")
        f.render()
        assertEquals(f.loading, f.location)
        f.screen.location.visibility = View.VISIBLE
        f.screen.present()
        f.startLookup()
        val collapsed = checkNotNull(f.screen.library.page().libraryInfo)
        f.screen.dismiss()
        f.finish("collapsed result")
        f.screen.library.idle()
        assertEquals(f.loading, collapsed.location)
        assertNull(f.screen.library.page().libraryInfo)
        f.screen.open()
        f.startLookup()
        val closed = checkNotNull(f.screen.library.page().libraryInfo)
        f.screen.library.screen.close()
        f.finish("closed result")
        f.screen.library.idle()
        closed.bind(f.screen.library.a)
        closed.mount(f.screen.location)
        assertEquals(3, f.requests.size)
        assertTrue(f.io.pending.isEmpty())
        assertEquals(f.loading, closed.location)
    }

    private class QueuedIo : CoroutineDispatcher() {
        val pending = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.add(block) }
    }

    private class Fixture : AutoCloseable {
        val io = QueuedIo()
        private val worker = Executors.newSingleThreadExecutor()
        private var answer = CompletableFuture<String>()
        private var entered = CompletableFuture<RecordingEntity>()
        private var running: java.util.concurrent.Future<*>? = null
        val requests = mutableListOf<RecordingEntity>()
        val screen = MountedLibraryInfo(io) { _, recording ->
            entered.complete(recording)
            answer.get(5, TimeUnit.SECONDS)
        }
        val loading get() = screen.activity.getString(R.string.recording_details_loading)
        val location get() = screen.location.text.toString()
        private val resources = screen.activity.resources
        private val original = Configuration(resources.configuration)

        fun startLookup() {
            assertNull(running)
            answer = CompletableFuture()
            entered = CompletableFuture()
            running = worker.submit(requireNotNull(io.pending.poll()) { "Expected an admitted location lookup" })
            requests += entered.get(5, TimeUnit.SECONDS)
        }

        fun finish(value: String) {
            answer.complete(value)
            checkNotNull(running).get(5, TimeUnit.SECONDS)
            running = null
        }

        fun render() { screen.library.idle(); screen.present() }

        @Suppress("DEPRECATION")
        fun locale(value: Locale) {
            resources.updateConfiguration(Configuration(resources.configuration).apply { setLocales(LocaleList(value)) },
                resources.displayMetrics)
            assertEquals(value, resources.configuration.locales[0])
        }

        @Suppress("DEPRECATION")
        override fun close() {
            try { screen.close() } finally {
                answer.complete("")
                worker.shutdownNow()
                resources.updateConfiguration(original, resources.displayMetrics)
            }
        }
    }

    @Test fun queuedLocationSurvivesEquivalentCopyButNotRetirementAndReturnToTheSameRevision() = Fixture().use { f ->
        f.screen.open()
        val owner = requireNotNull(f.screen.library.page().libraryInfo)
        val anchor = f.screen.location
        f.startLookup()
        val original = f.requests.single()
        val copy = original.copy(durationMillis = original.durationMillis + 1)
        f.finish("equivalent revision")
        // Resolver has returned, UI delivery is still queued. Duration is not a location input.
        owner.bind(copy)
        owner.mount(anchor)
        f.screen.library.idle()
        assertEquals("equivalent revision", owner.location)
        assertTrue(f.io.pending.isEmpty())

        val changed = copy.copy(codecSummary = copy.codecSummary + " (new)")
        owner.bind(changed)
        assertEquals(f.loading, owner.location)
        owner.mount(anchor)
        f.startLookup()
        assertSame(changed, f.requests.last())
        f.finish("retired result")
        // Same attached View and even the same row object at delivery, but not the same admission.
        f.screen.detachLocation()
        owner.bind(copy)
        owner.bind(changed)
        f.screen.attachLocation()
        owner.mount(anchor)
        f.screen.library.idle()
        assertEquals(f.loading, owner.location)
        assertEquals(1, f.io.pending.size)
        f.startLookup()
        assertSame(changed, f.requests.last())
        f.finish("new admission")
        f.screen.library.idle()
        assertEquals("new admission", owner.location)
        assertEquals(3, f.requests.size)
        assertTrue(f.io.pending.isEmpty())
    }
}
