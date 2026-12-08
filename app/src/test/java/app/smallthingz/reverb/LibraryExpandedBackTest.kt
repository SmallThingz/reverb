package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeInlineTrimSave
import app.smallthingz.nativecomponents.reverb.NativeWindowActionFocus
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import androidx.core.view.descendants
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

class LibraryExpandedBackTest : InlineLibraryPlaybackFixture() {
    private fun player(row: RecordingEntity = a): NativeLibraryRange =
        open(row).also { expectStart(row) }

    private fun detach(range: NativeLibraryRange) {
        (range.view.parent as ViewGroup).removeView(range.view)
        assertFalse(range.view.isAttachedToWindow)
        assertSame(range, detail)
    }

    private fun assertCollapsed() {
        assertNull(detail)
        assertEquals("library", activity.nativeScreenRoute())
    }

    private fun nextBackClosesLibrary() {
        frame()
        press()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals("home", activity.nativeScreenRoute())
    }

    @Test fun currentVisiblePlayer_keepsChildPriorityAndNextBackClosesLibrary() {
        val range = player()
        press()
        val exit = backAnimator()
        exit.pause()
        assertEquals(220L, exit.duration)
        exit.currentPlayTime = 110L
        assertSame(range, detail)
        assertTrue(range.view.isAttachedToWindow)
        assertEquals("library", activity.nativeScreenRoute())
        press()
        assertSame(exit, backAnimator())
        exit.currentPlayTime = 219L
        assertSame(range, detail)
        exit.end()
        assertNull(range.view.parent)
        assertCollapsed()
        nextBackClosesLibrary()
    }

    private fun <T : Any> awaitMount(description: String, read: () -> T?): T {
        repeat(40) {
            read()?.let { return it }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(17))
        }
        error("Library did not mount $description")
    }

    private fun awaitControl(id: String): View = awaitMount(id) {
        activity.window.decorView.findViewWithTag<View>(id)?.takeIf {
            it.isAttachedToWindow && it.width > 0 && it.height > 0
        }
    }

    private fun awaitRecordingButton(id: String): Button {
        val window = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
        val focus = ReflectionHelpers.getField<NativeWindowActionFocus>(window, "actionFocus")
        return awaitMount("visible, enabled recording Button for $id") {
            val viewport = activity.nativeLibraryViewport() as? ScrollView ?: return@awaitMount null
            viewport.descendants.filterIsInstance<Button>().singleOrNull { focus.owns(it, "library", id) }?.takeIf {
                it.isAttachedToWindow && it.isShown && it.isEnabled && it.isClickable && it.getGlobalVisibleRect(Rect())
            }
        }
    }

    private fun startLibraryRenderer() {
        System.loadLibrary("reverb_ui")
        val window = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
        window.setStarted(true)
        window.present("library", checkNotNull(activity.nativeScreenPage()))
    }

    private fun openRenderedPlayer(id: String): NativeLibraryRange {
        val button = awaitRecordingButton(id)
        assertEquals(id, rowId(a))
        assertTrue("Activate mounted recording $id", button.performClick())
        val player = checkNotNull(detail)
        assertEquals(a, player.row)
        assertSame(player.view, awaitControl(player.id))
        expectStart(a)
        return player
    }

    @Test
    @Config(qualifiers = "en-w400dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun hardwareBackPaintsTheMountedTrimAndPlayerBeforeEachTerminal() {
        val id = rowId(a)
        startLibraryRenderer()
        val player = openRenderedPlayer(id)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(player.duration)
        frame()
        val start = awaitControl(actionId("start"))
        press()
        val trimExit = backAnimator()
        trimExit.pause()
        trimExit.currentPlayTime = 110L
        assertTrue(player.trimming)
        assertTrue(player.view.translationX > 0f)
        assertTrue(start.alpha > 0f && start.alpha < 1f)
        trimExit.end()
        assertSame(player, detail)
        assertFalse(player.trimming)
        awaitControl(actionId("collapse"))
        assertEquals(0f, player.view.translationX, 0f)
        press()
        val playerExit = backAnimator()
        playerExit.pause()
        playerExit.currentPlayTime = 110L
        assertSame(player, detail)
        assertTrue(player.view.alpha > 0f && player.view.alpha < 1f)
        assertTrue(player.view.scaleY < 1f)
        press()
        assertSame(playerExit, backAnimator())
        playerExit.end()
        awaitRecordingButton(id)
        assertCollapsed()
    }

    @Test
    @Config(qualifiers = "en-w400dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun expandedToolbarBackClosesLibraryWhileSystemBackLeavesThePlayerOpenAfterTrim() {
        val preceding = (1..96).map { index ->
            a.copy(id = "/fixture/track-$index.wav", displayName = "Track $index.wav", fileIdentity = "inode-$index")
        }
        refreshCatalog(preceding + a)
        startLibraryRenderer()
        val headerIds = listOf("nav:back", "nav:about", "nav:settings")
        fun visibleBounds(id: String): Rect {
            val control = awaitControl(id)
            val rect = Rect()
            assertTrue("$id must be visible", control.getGlobalVisibleRect(rect))
            assertEquals("$id toolbar width at mdpi", 46, control.width)
            assertEquals("$id visible width", control.width, rect.width())
            assertEquals("$id visible height", control.height, rect.height())
            return rect
        }
        val initialBounds = headerIds.associateWith(::visibleBounds)
        val viewport = checkNotNull(activity.nativeLibraryViewport()) as ScrollView
        val catalog = checkNotNull(library.page().libraryWindow)
        val last = catalog.slots.lastIndex
        assertTrue(last >= preceding.size && last >= catalog.endExclusive)
        val body = awaitMount("full scroll height for ${catalog.slots.size} slots") {
            viewport.getChildAt(0)?.takeIf { viewport.height > 0 && it.height > viewport.height * 4 }
        }
        viewport.scrollTo(0, body.height)
        val player = openRenderedPlayer(catalog.slots[last].id)
        assertTrue(viewport.scrollY > viewport.height * 3)
        val parent = player.view.parent
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(player.duration)
        frame()
        awaitControl(actionId("start"))
        assertTrue(library.admitsToolbarDismiss())
        pressAttachedDetailBack()
        awaitControl(actionId("collapse"))
        assertSame(player, detail)
        assertFalse(player.trimming)
        assertEquals("library", activity.nativeScreenRoute())

        val page = checkNotNull(activity.nativeScreenPage())
        val current = checkNotNull(page.libraryWindow)
        assertEquals(catalog.slots[last].id, current.slots[current.itemRows.getValue(player.id)].id)
        val navigation = page.items.filter { it.id.startsWith("nav:") }
        assertEquals(headerIds, navigation.map { it.id })
        assertTrue(navigation.all { it.enabled && awaitControl(it.id).isEnabled })
        assertSame(parent, player.view.parent)
        assertSame(player.view, awaitControl(player.id))
        assertTrue("Expanded recording must still be far down the catalog", viewport.scrollY > viewport.height * 3)
        val viewportBounds = Rect()
        assertTrue(viewport.getGlobalVisibleRect(viewportBounds))
        val pinnedBounds = headerIds.associateWith(::visibleBounds)
        assertEquals(initialBounds, pinnedBounds)
        assertTrue(pinnedBounds.values.all { it.top in viewportBounds.top until viewportBounds.top + 56 })

        val back = awaitControl("nav:back")
        val visible = Rect()
        assertTrue("Expanded toolbar Back must have a physical hit target", back.getLocalVisibleRect(visible))
        val decor = activity.window.decorView
        val origin = IntArray(2).also(decor::getLocationInWindow)
        val position = IntArray(2).also(back::getLocationInWindow)
        val x = visible.exactCenterX() + position[0] - origin[0]
        val y = visible.exactCenterY() + position[1] - origin[1]
        val input = NativeMotionEvents(decor::dispatchTouchEvent)
        assertTrue("Toolbar touch DOWN", input.one(MotionEvent.ACTION_DOWN, x, y))
        assertSame(player, detail)
        assertTrue("Toolbar touch UP", input.one(MotionEvent.ACTION_UP, x, y))
        idle()
        val routes = ReflectionHelpers.getField<NativeRouteStack>(activity, "routes")
        assertEquals(listOf("home"), routes.snapshot())
    }

    @Test fun priorToolbarCannotDismissLibraryAfterSelectionStartsBeforeTheNextFrame() {
        val shown = checkNotNull(activity.nativeScreenPage())
        val toolbar = shown.items.filter { it.id.startsWith("nav:") }
        assertEquals(listOf("nav:back", "nav:about", "nav:settings"), toolbar.map { it.id })
        assertTrue(toolbar.all { it.enabled })
        library.action(rowId(a), "select")
        assertSame(shown, activity.nativeScreenPage())
        assertFalse(library.admitsToolbarDismiss())
        toolbar.forEach { assertFalse(it.id, activity.dispatchNativeAction(it.id, "")) }
        frame()
        assertEquals("library", activity.nativeScreenRoute())
        assertTrue(checkNotNull(activity.nativeScreenPage()).items.any { it.id == "library.selection.clear" })
    }

    @Test fun zeroScaleHardwareBackFinishesEachAttachedChildSynchronously() {
        val player = player()
        action("trim")
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val previous = ValueAnimator.getDurationScale()
        try {
            setScale.invoke(null, 0f)
            press()
            assertSame(player, detail)
            assertFalse(player.trimming)
            press()
            assertCollapsed()
        } finally {
            setScale.invoke(null, previous)
        }
    }

    @Test fun scrollDisposesExpandedRow_fallbackCollapsesOwnerBeforeLibraryBack() {
        val range = player()
        detach(range)
        assertTrue(activity.onBackPressedDispatcher.hasEnabledCallbacks())
        press()
        assertCollapsed()
        nextBackClosesLibrary()
    }

    @Test fun visibleTrim_keepsChildActionThenOffscreenFallbackRetiresExpansion() {
        val range = player()
        assertTrue(library.admitsBodyDismiss())
        action("trim")
        assertTrue(library.admitsBodyDismiss())
        pressAttachedDetailBack()
        assertSame(range, detail)
        assertFalse(range.trimming)
        detach(range)
        press()
        assertCollapsed()
    }

    @Test fun reattachedRow_restoresChildPriorityWithoutReregisteringFallback() {
        val range = player()
        detach(range)
        mount(range)
        action("trim")
        pressAttachedDetailBack()
        assertSame(range, detail)
        assertFalse(range.trimming)
        pressAttachedDetailBack()
        assertCollapsed()
        noStart()
    }

    @Test fun hardwareTerminalCannotCrossDetachAndRemountOfTheSameTrimEditor() {
        val range = player()
        action("trim")
        press()
        val old = backAnimator()
        old.pause()
        detach(range)
        mount(range)
        old.end()
        assertSame(range, detail)
        assertTrue(range.trimming)
        assertEquals("library", activity.nativeScreenRoute())
        pressAttachedDetailBack()
        assertSame(range, detail)
        assertFalse(range.trimming)
    }

    @Test fun hardwareTerminalCannotCollapsePlayerAfterUserCancelledTrim() {
        val range = player()
        action("trim")
        press()
        val old = backAnimator()
        old.pause()
        action("cancel")
        old.end()
        assertSame(range, detail)
        assertFalse(range.trimming)
        pressAttachedDetailBack()
        assertCollapsed()
    }

    @Test fun aToBToA_staleRowDisposalCannotRetireReopenedOwnerOrItsFallback() {
        val first = player()
        val firstClaim = checkNotNull(library.currentDetailBack())
        val second = player(b)
        val secondClaim = checkNotNull(library.currentDetailBack())
        val reopened = player()
        action("trim")
        assertNotSame(first, reopened)
        for ((range, claim) in listOf(first to firstClaim, second to secondClaim)) {
            library.commitDetailBack(claim)
            library.cancelDetailBack(claim)
            range.close()
        }
        assertSame(reopened, detail)
        assertTrue(reopened.trimming)
        pressAttachedDetailBack()
        assertFalse(reopened.trimming)
        assertSame(reopened, detail)
        detach(reopened)
        press()
        assertCollapsed()
    }

    @Test fun committedTrimAfterRowDisposal_blocksBackUntilLiveReservationFinishes() {
        val range = player()
        action("trim")
        val save = checkNotNull(recordingMutations.tryBegin(a.id))
        try {
            detach(range)
            press()
            assertTrue(range.trimming)
            assertSame(range, detail)
            assertEquals("library", activity.nativeScreenRoute())
        } finally { recordingMutations.finish(save) }
        press()
        assertCollapsed()
    }

    @Test fun reattachedRow_localSavingResetCannotBypassPendingTrimReservation() {
        val original = player()
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        action("save")
        val write = checkNotNull(InlineTrimWriterShadow.held)
        assertFalse(library.admitsBodyDismiss())
        assertFalse(library.admitsToolbarDismiss())
        val toolbar = library.page().items.filter { it.id.startsWith("nav:") }
        assertEquals(listOf("nav:back", "nav:about", "nav:settings"), toolbar.map { it.id })
        assertTrue(toolbar.none { it.enabled })
        val local = ReflectionHelpers.getField<NativeInlineTrimSave<RecordingEntity>>(library, "trimSave")
        assertNotNull(local.active)
        refreshCatalog(b)
        assertNull(original.view.parent)
        assertNull(local.active)
        refreshCatalog(a)
        val reopened = player()
        assertNotSame(original, reopened)
        write.acquireReservation()
        try {
            reattach(reopened)
            assertFalse(reopened.trimming)
            assertNull(local.active)
            press()
            assertSame(reopened, detail)
            assertEquals("library", activity.nativeScreenRoute())
        } finally { write.releaseReservation() }
        pressAttachedDetailBack()
        assertCollapsed()
    }

    @Test fun reattachedRow_predictiveCommitRechecksPendingReservationAtSettlement() {
        val range = player()
        reattach(range)
        gesture(.4f)
        press()
        val settle = backAnimator()
        settle.pause()
        val save = checkNotNull(recordingMutations.tryBegin(a.id))
        try {
            settle.end()
            assertSame(range, detail)
            assertEquals("library", activity.nativeScreenRoute())
        } finally { recordingMutations.finish(save) }
        pressAttachedDetailBack()
        assertCollapsed()
    }

    @Test fun reattachedRow_oldPredictiveCommitCannotCollapseReopenedOwnerAfterSaveFinishes() {
        val old = player()
        reattach(old)
        gesture(.5f)
        press()
        val settle = backAnimator()
        settle.pause()
        val save = checkNotNull(recordingMutations.tryBegin(a.id))
        try {
            player(b)
        } finally { recordingMutations.finish(save) }
        val reopened = player()
        assertNotSame(old, reopened)
        settle.end()
        assertSame(reopened, detail)
        pressAttachedDetailBack()
        assertCollapsed()
    }

    @Test fun unrelatedReservation_preservesVisibleTrimThenPlayerBack() {
        val range = player()
        action("trim")
        val save = checkNotNull(recordingMutations.tryBegin(b.id))
        try {
            pressAttachedDetailBack()
            assertSame(range, detail)
            assertFalse(range.trimming)
            pressAttachedDetailBack()
            assertCollapsed()
        } finally { recordingMutations.finish(save) }
    }

    @Test fun staleEnabledFallback_rechecksHiddenSelectionAndExactOwnerBeforeCollapsing() {
        val first = player()
        val hidden = checkNotNull(library.currentDetailBack())
        controller.pause()
        try {
            library.commitDetailBack(hidden)
            assertSame(first, detail)
            assertNull(library.currentDetailBack())
        } finally { controller.resume() }
        val beforeSelection = checkNotNull(library.currentDetailBack())
        library.action(rowId(b), "select")
        assertNull(detail)
        assertTrue(library.page().items.any { it.id == "library.selection.clear" })
        assertNull(library.currentDetailBack())
        library.commitDetailBack(beforeSelection)
        assertTrue(library.page().items.any { it.id == "library.selection.clear" })
        library.action("library.selection.clear", "")
        val reopened = player()
        library.commitDetailBack(beforeSelection)
        library.commitDetailBack(hidden)
        assertSame(reopened, detail)
        assertEquals("library", activity.nativeScreenRoute())
    }
}
