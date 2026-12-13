@file:Suppress("UNUSED_PARAMETER")
package app.smallthingz.reverb

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory

// Android edges for the extracted real cache. Reentrant submit simulates a listener
// racing between the synchronous Stop publication and the worker accepting its task.
internal object Executors {
    var beforeSubmit: (() -> Unit)? = null
    val jobs = ArrayDeque<Runnable>()
    fun newSingleThreadExecutor(factory: ThreadFactory) = Executor { task ->
        val before = beforeSubmit
        beforeSubmit = null
        before?.invoke()
        jobs.addLast(task)
    }
    fun drain() { while (jobs.isNotEmpty()) jobs.removeFirst().run() }
}

internal class Context {
    val applicationContext get() = this
    var disk = RecordingTileSnapshot(false, ReverbService.BufferSlot.ONE_SHOT, true, false,
        true, 123f, 456f, durationCountersKnown = true)
    var reads = 0
    var writes = 0
    var wakes = 0
    var beforeRead: (() -> Unit)? = null
    var readFailures = 0
    var writeFailure = false
}
internal enum class PrefKey { QUICK_TILE_ONE_SHOT_DURATION_MILLIS, QUICK_TILE_LOOPING_DURATION_MILLIS, QUICK_TILE_ONE_SHOT_FULL }
internal fun getRecorderPreferences(context: Context) = context
internal fun getConfiguredBufferAvailability(context: Context): RecordingTileSnapshot {
    context.reads++
    val before = context.beforeRead
    context.beforeRead = null
    before?.invoke()
    if (context.readFailures > 0) { context.readFailures--; error("read failure") }
    return context.disk
}
internal fun readCaptureBufferSlotPreference(prefs: Context) = prefs.disk.activeBuffer
internal fun Context.safeBoolean(key: PrefKey, fallback: Boolean) = disk.oneShotFull
internal fun Context.safeLong(key: PrefKey, fallback: Long) = quickTileDurationMillis(
    if (key == PrefKey.QUICK_TILE_ONE_SHOT_DURATION_MILLIS) disk.oneShotSeconds else disk.loopingSeconds)
internal fun observeRuntimeOneShotFullLocked(preferences: Context, full: Boolean) {
    preferences.disk = preferences.disk.copy(oneShotFull = full)
}
internal fun Context.edit() = Editor(this)
internal class Editor(private val context: Context) {
    private val values = mutableMapOf<PrefKey, Long>()
    fun putLong(key: PrefKey, value: Long) { values[key] = value }
    fun apply() {
        context.writes++
        if (context.writeFailure) error("write failure")
        context.disk = context.disk.copy(
            oneShotSeconds = values[PrefKey.QUICK_TILE_ONE_SHOT_DURATION_MILLIS]?.let(::cachedTileDurationSeconds) ?: context.disk.oneShotSeconds,
            loopingSeconds = values[PrefKey.QUICK_TILE_LOOPING_DURATION_MILLIS]?.let(::cachedTileDurationSeconds) ?: context.disk.loopingSeconds)
    }
}
internal object RecordingQuickTiles {
    fun refreshCachedSnapshot(context: Context, requestSystemRefresh: Boolean) {
        check(requestSystemRefresh)
        context.wakes++
    }
}

internal fun verifyCacheReads() {
    val cache = RecordingQuickTileStateCache
    val context = Context()
    val owner = Any()
    val disk = context.disk
    val live = disk.copy(listening = true, oneShotSeconds = 0f, loopingSeconds = 23f, commandGeneration = Long.MAX_VALUE)
    val stopped = live.copy(listening = false, commandGeneration = Long.MIN_VALUE)
    fun start() {
        check(Executors.jobs.isEmpty())
        context.disk = disk
        context.reads = 0
        context.writes = 0
        context.wakes = 0
        cache.beginRuntime(owner)
        check(cache.publish(owner, live))
    }
    fun listen() = cache.hydratePersistedAsync(context)
    fun stop() {
        check(cache.markServiceStopped(context, owner) == failClosedRecordingTileSnapshot(live))
        check(!cache.publish(owner, live))
    }

    start()
    Executors.beforeSubmit = { repeat(32) { listen() } }
    stop()
    check(Executors.jobs.size == 1 && context.reads == 0)
    Executors.drain()
    check(context.reads == 1 && context.wakes == 1 && context.disk == stopped)
    check(cache.readNonBlocking() == stopped)

    start()
    Executors.beforeSubmit = { listen(); throw RejectedExecutionException() }
    stop()
    check(Executors.jobs.isEmpty() && cache.readNonBlocking() == failClosedRecordingTileSnapshot(live))
    listen()
    Executors.drain()
    check(context.writes == 0 && cache.readNonBlocking() == stopped)
    listen()
    Executors.drain()
    check(context.wakes == 1) // unchanged replay cannot request another SystemUI wake

    for (failures in 1..2) {
        start()
        context.writeFailure = true
        context.readFailures = failures
        context.beforeRead = { repeat(8) { listen() } }
        stop()
        Executors.drain()
        context.writeFailure = false
        check(context.reads == 2 && context.writes == 1 && context.disk == disk)
        if (failures == 2) {
            check(cache.readNonBlocking() == failClosedRecordingTileSnapshot(live))
            listen()
            Executors.drain()
        }
        check(cache.readNonBlocking() == stopped && context.wakes == 1)
    }

    // A Clear initiated while the owner was live can settle after Stop. Stale
    // hydration must not run, but the Stop still persists both latest counters.
    start()
    val slot = ReverbService.BufferSlot.LOOPING
    check(cache.publish(owner, live.copy(oneShotSeconds = 17f)))
    val clear = checkNotNull(cache.beginBufferClear(owner, slot))
    cache.markServiceStopped(context, owner)
    cache.recordBufferCleared(context, clear)
    check(cache.readNonBlocking().loopingSeconds == 0f)
    Executors.drain()
    check(context.writes == 2 && context.reads == 1)
    check(context.disk == stopped.copy(oneShotSeconds = 17f, loopingSeconds = 0f))
    check(cache.readNonBlocking() == context.disk)

    start()
    cache.publish(owner, failClosedRecordingTileSnapshot())
    cache.markServiceStopped(context, owner)
    Executors.drain()
    check(context.writes == 0 && cache.readNonBlocking() == disk)
    context.disk = disk.copy(loopingSeconds = 13f)
    listen()
    Executors.drain()
    check(cache.readNonBlocking() == context.disk) // unknown counters never become live authority

    start()
    stop()
    val next = Any()
    cache.beginRuntime(next)
    repeat(20) { listen() }
    check(Executors.jobs.size == 2)
    Executors.drain()
    check(context.writes == 0 && context.reads == 1 && cache.readNonBlocking() == disk)
    context.beforeRead = { check(cache.publish(next, live)) }
    listen()
    Executors.drain()
    check(cache.readNonBlocking() === live)
    check(!cache.markTileStartFailed(context, cache.publicationGeneration() - 1))
    check(cache.markServiceStopped(context, owner) === live)
    listen()
    check(Executors.jobs.isEmpty())
    println("PASS terminal priority, rejection, bounded retry, stale reads and replacement authority")
}
