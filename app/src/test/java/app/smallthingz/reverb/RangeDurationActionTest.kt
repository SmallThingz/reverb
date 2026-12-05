package app.smallthingz.reverb

import android.app.Application
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

/** Drive the ordinary Home owner with a pinned service snapshot and observe its published endpoints. */
abstract class HomeDurationFixture : HomeRecorderFixture() {
    @get:Rule val temp = TemporaryFolder()
    private val service = recorder()
    internal val callbacks = Shadow.extract<HomeClearServiceShadow>(service)
    private val stores = mutableListOf<PersistentAudioChunkStore>()
    private val mount = FrameLayout(activity)
    private var connected = false

    @After fun releaseSnapshots() {
        try { screen.close() } finally { stores.forEach { it.close() } }
    }

    internal fun openRange(seconds: Double, rate: Int = 8000, channels: ChannelMode = ChannelMode.MONO,
        pcm: PcmSampleFormat = PcmSampleFormat.PCM_16) {
        if (!connected) {
            activity.setContentView(mount)
            getRecorderPreferences(activity).edit().putInt(PrefKey.SAMPLE_RATE, rate)
                .putInt(PrefKey.CHANNEL_MODE, channels.storageCode.toInt())
                .putInt(PrefKey.PCM_SAMPLE_FORMAT, pcm.storageCode.toInt()).commit()
            ReflectionHelpers.setField(service, "cachedConfigSnapshot", ReverbService.RecorderConfigurationSnapshot(
                ExportFormat.WAV, ExportCodec.PCM_16, pcm, rate, AudioSourceMode.defaultMode(), channels, InputRouteMode.AUTO))
            connect(service)
            connected = true
            callbacks.reads.last().state(1, false, ReverbService.BufferSlot.ONE_SHOT, 10f, 10000L,
                0f, 0L, true, false, true, RetentionMode.TIME, false)
        }
        screen.action("home.range.one", "")
        assertEquals(ReverbService.BufferSlot.ONE_SHOT, callbacks.snapshotSlots.last())
        val store = PersistentAudioChunkStore(temp.newFolder(), overwriteOldest = false, directorySync = {})
        stores += store
        callbacks.snapshotReply(ReverbService.TimelineSnapshot(store.RangeLease(store, emptyList(), 0, 1000L, seconds)))
        if (seconds.isFinite() && seconds > 0) {
            RangeViewSlots.mount(mount, content().id, 0, 0, 240, 96)
            assertEquals(1, mount.childCount)
        }
    }

    internal fun endpoint(end: Boolean) = screen.page().items.single {
        it.id == if (end) "range.end" else "range.start"
    }.value.toDouble()

    internal fun select(end: Boolean, value: Double = endpoint(end)) =
        screen.action(if (end) "range.end" else "range.start", value.toString())

    internal fun resize(seconds: Double) = screen.action("range.duration", seconds.toString())

    internal fun content(): NativeHomeRangeContent {
        val draft = ReflectionHelpers.getField<Any>(screen, "draft")
        return ReflectionHelpers.getField(draft, "content")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class RangeDurationActionTest : HomeDurationFixture() {
    @Test fun fractionalReachableCapAndShortTimelineRemainReachable() {
        for (maximum in listOf(12.345, 0.025)) {
            openRange(maximum)
            select(true, maximum / 2)
            resize(100.0)
            assertEquals(maximum, endpoint(true), 0.0)
            assertTrue(screen.back())
        }
        openRange(12.345)
        select(true)
        resize(-10.0)
        assertEquals(0.05f, endpoint(true).toFloat(), 0f)
    }

    @Test fun multiDaySelectionHasNoQuickSaveDayLimit() {
        openRange(172_800.5)
        select(true)
        resize(100_001.25)
        assertEquals(100_001.25, endpoint(true), 0.0)
        resize(200_000.0)
        assertEquals(172_800.5, endpoint(true), 0.0)
    }

    @Test fun unavailableOrMalformedActionsCannotPauseOrChangeSelection() {
        for (maximum in listOf(Double.NaN, 0.0)) {
            openRange(maximum)
            val before = screen.page()
            resize(2.0)
            assertEquals(before, screen.page())
            assertFalse(before.items.any { it.id == "range.submit" })
        }
        openRange(10.0)
        val owner = content()
        owner.onGestureStart = { error("must not begin/pause") }
        select(true)
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY)) resize(value)
        owner.admitsInput = { false }
        resize(2.0)
        assertEquals(0.0, endpoint(false), 0.0)
        assertEquals(10.0, endpoint(true), 0.0)
    }

    @Test fun acceptedActionPinsTargetAndReleasesEditBeforeNextAction() {
        openRange(60.0)
        select(false, 20.0)
        select(true, 30.0)
        var begins = 0
        content().onGestureStart = {
            begins++
            select(false)
        }
        resize(5.5)
        assertEquals(1, begins)
        assertEquals(20.0, endpoint(false), 0.0)
        assertEquals(25.5, endpoint(true), 0.0)
        content().onGestureStart = null
        select(false)
        resize(3.0)
        assertEquals(22.5, endpoint(false), 0.0)
        assertEquals(25.5, endpoint(true), 0.0)
    }

    @Test fun exactWavCapRemainsExportableAfterEndpointRounding() {
        val cap = exportDurationLimitExactSeconds(ExportFormat.WAV, ExportCodec.PCM_16, 8000, 1, PcmSampleFormat.PCM_16)
        openRange(400_000.0)
        for (editEnd in listOf(false, true)) for (start in listOf(0.0, 12345.75)) {
            select(true, start + 300_000)
            select(false, start)
            select(editEnd)
            resize(cap.toFloat().toDouble())
            val lower = endpoint(false).toFloat()
            val upper = endpoint(true).toFloat()
            val length = rangeSelectionDurationExactSeconds(lower, upper)
            assertTrue(length <= cap)
            assertTrue(cap - length < 0.04)
            if (editEnd) assertEquals(start.toFloat(), lower, 0f)
            else assertEquals((start + 300_000).toFloat(), upper, 0f)
        }
    }

    @Test fun failedCommitStillReleasesItsPinnedEdit() {
        openRange(10.0)
        select(true)
        val expected = IllegalStateException("commit failed")
        onInvalidated = { if (endpoint(true) == 3.0) throw expected }
        try {
            assertSame(expected, assertThrows(IllegalStateException::class.java) { resize(3.0) })
        } finally {
            onInvalidated = {}
        }
        select(false)
        resize(2.0)
        assertEquals(1.0, endpoint(false), 0.0)
        assertEquals(3.0, endpoint(true), 0.0)
    }
}
