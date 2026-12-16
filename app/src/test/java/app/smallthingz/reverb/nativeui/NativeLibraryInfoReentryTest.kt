package app.smallthingz.reverb.nativeui

import android.app.Application
import app.smallthingz.reverb.R
import app.smallthingz.reverb.RecordingEntity
import app.smallthingz.reverb.RecordingStorageType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeLibraryInfoReentryTest {
    @Test fun registeredLazyJobCanCompleteInlineWithoutDuplicatingASameKeyBind() {
        val calls = mutableListOf<String>()
        Fixture { row -> calls += row.displayName; "location ${row.displayName}" }.use { f ->
            f.loadingOnce { f.bind("A"); f.bind("A") }
            f.bind("A")
            assertEquals(listOf("A"), calls)
            assertEquals("location A", f.output.last())
            f.lease.setPresentationAttached(false)
            f.bind("A")
            assertEquals(listOf("A"), calls)
            assertEquals("location A", f.output.last())
        }
    }

    @Test fun loadingViewReplacementCannotStartTheOldSameValueTicketInAnAba() {
        val calls = mutableListOf<String>()
        Fixture { row -> calls += row.displayName; "location ${row.displayName}" }.use { f ->
            f.loadingOnce { f.bind("B") }
            f.loadingOnce { f.bind("A") }
            f.bind("A")
            assertEquals(listOf("A"), calls)
            assertEquals(listOf(f.loading, f.loading, f.loading, "location A"), f.output)
        }
    }

    @Test fun synchronouslyCanceledLookupCannotLetItsSupersededCallerStart() {
        val calls = mutableListOf<String>()
        lateinit var fixture: Fixture
        Fixture { row ->
            calls += row.displayName
            if (calls.size == 1) {
                suspendCancellableCoroutine<String> { continuation ->
                    continuation.invokeOnCancellation { fixture.bind("A") }
                }
            } else "location ${row.displayName}"
        }.use { f ->
            fixture = f
            f.bind("A")
            assertEquals(listOf("A"), calls)
            f.bind("B")
            // B retired A but cancellation immediately admitted a replacement A.
            // B never reads or displays over the replacement.
            assertEquals(listOf("A", "A"), calls)
            assertEquals(listOf(f.loading, f.loading, "location A"), f.output)
        }
    }

    private class Fixture(describe: suspend (RecordingEntity) -> String) : AutoCloseable {
        private val context = RuntimeEnvironment.getApplication()
        private val scope = CoroutineScope(Dispatchers.Unconfined)
        private val onLoading = ArrayDeque<() -> Unit>()
        val output = mutableListOf<String>()
        val loading = context.getString(R.string.recording_details_loading)
        val lease = NativeLibraryInfoLease(context, ReverbViewEnvironment(context, false), scope,
            publishRows = { info, rows ->
                info.bind(rows)
                val location = rows.last().second
                output += location
                if (location == loading && onLoading.isNotEmpty()) onLoading.removeFirst()()
            }, describeLocation = describe)

        fun loadingOnce(block: () -> Unit) { onLoading.addLast(block) }

        fun bind(name: String) {
            val recording = RecordingEntity("/synthetic/details.wav", name, "audio/wav", 1L,
                1000L, 32044L, "PCM", RecordingStorageType.FILE, "/synthetic")
            lease.bind(recording, owner = null, expanded = true, screenActive = true, trimRequested = false)
        }

        override fun close() {
            lease.closePresentation()
            scope.cancel()
        }
    }
}
