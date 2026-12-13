package app.smallthingz.reverb.nativeui

import smallthingz.ui.components.NativeMenuOrigin

import smallthingz.ui.input.phase.NativePointerLayerShape
import smallthingz.ui.components.NativeGroupLayout
import smallthingz.ui.reverb.ReverbActionMenuHost
import smallthingz.ui.reverb.ReverbActionMenuKind
import smallthingz.ui.reverb.ReverbMenuAction
import smallthingz.ui.scroll.NativeVerticalNestedHost
import smallthingz.ui.scroll.NativeVerticalViewport
import smallthingz.ui.text.view.NativeTextSemanticsClip
import android.content.Context
import android.graphics.Path
import smallthingz.ui.reverb.ReverbRecordingSpotlight
import android.view.View
import android.view.ViewGroup
import smallthingz.ui.reverb.ReverbLibraryLayout
import app.smallthingz.reverb.ReverbSlotLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.platform.AccessibilityManager
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.LibraryRouter
import app.smallthingz.reverb.NativeLibraryController
import app.smallthingz.reverb.NativeLibraryInput
import app.smallthingz.reverb.NativeLibraryPresentation
import app.smallthingz.reverb.NativeRecordingRenameCallbacks
import smallthingz.ui.input.phase.NativeViewPhasePointerNode
import app.smallthingz.reverb.RecordingEntity
import app.smallthingz.reverb.RecordingPlaybackRequest
import app.smallthingz.reverb.R
import kotlinx.coroutines.CoroutineScope

/** Already-consumed ScaffoldDefaults.contentWindowInsets; top is owned by the 66dp top bar. */
internal typealias LibraryScaffoldInsets = smallthingz.ui.reverb.ReverbLibraryInsets
internal data class NativeLibraryScreenInput(
    val owner: NativeLibraryInput,
    val hasIncidents: Boolean,
    val showNormalTopBar: Boolean,
    val scaffoldInsets: LibraryScaffoldInsets,
    val brand: () -> Unit,
    val incidents: () -> Unit,
    val settings: () -> Unit,
    val dismiss: () -> Unit,
)

/**
 * Native FilesScreen content and retained operation owner. Its surface is transparent, as released:
 * the parent Library panel alone owns the noise/background and opening/closing translations.
 *
 * Window integration owns one shared pointer dispatcher, system Back and source popup/sheet hosts.
 * This exposes actual leaf nodes and current typed transient state to that existing window instead
 * of adding a parallel rendering model, duplicate storage owner or default Android dialogs.
 */
internal class ReverbLibraryScreenContent(
    context: Context,
    initialEnvironment: ReverbViewEnvironment,
    initial: NativeLibraryScreenInput,
    private val lifecycleOwner: LifecycleOwner,
    backDispatcher: OnBackPressedDispatcher,
    private val scope: CoroutineScope,
    frames: MonotonicFrameClock,
    durationScale: () -> Float,
    accessibilityManager: AccessibilityManager?,
    private val inputRoot: View,
    nested: NativeVerticalNestedHost,
    private val changedNodes: () -> Unit,
    private val transientStateChanged: (NativeLibraryPresentation) -> Unit,
    restoredScrollPosition: NativeLibrarySavedScrollPosition? = null,
) : ViewGroup(context), AutoCloseable {
    private val animationScope = CoroutineScope(scope.coroutineContext + frames)
    private var environment = initialEnvironment
    private var input = initial
    private var presentation: NativeLibraryPresentation? = null
    private var chrome: LibraryChrome? = null
    private var nodeInput: NativeLibraryScreenInput? = null
    private var closed = false
    private val scrollRestoration = NativeLibraryScrollRestoration(restoredScrollPosition.takeIf { initial.owner.active })
    private val playbackReveal = NativeRecordingRevealRequest(
        scrollRestoration.consumeReveal(), scrollRestoration.consumeCancelledReveal())
    private var pendingRevealNeedsReconciliation = playbackReveal.pendingRecordingId != null
    private var pendingListRevealIsAutomatic = false
    private class RenameLifetime(val recordingId: String, val presentation: NativeLibraryRenamePresentation)
    private var renameHeader: RenameLifetime? = null
    private var startRenamePending = false
    private var revealEditorAfterLayout = false
    private var spotlight: ReverbRecordingSpotlight? = null
    private var spotlightRecordingId: String? = null
    private val spotlightClipPath = Path()
    private val spotlightMotionTransform = android.graphics.Matrix()
    private val spotlightWindowTransform = android.graphics.Matrix()
    private val spotlightWindowLocation = IntArray(2)
    private var inlinePointerId: String? = null
    private var inlinePointerInfo = false
    private var inlinePointerActive = initial.owner.active
    var inlinePointerRevision = 0L
        private set
    private val screenLayout = ReverbSlotLayout()
    private val toolbar = ReverbLibraryToolbarView(context, environment, inputRoot)
    private val body = Body(context)
    private var status: ReverbLibraryStatusView? = null
    private var bodyMode: LibraryBodyMode? = null
    private var listVisible = false
    private var undo: ReverbLibraryUndoCard? = null
    private val leases = LinkedHashSet<NativeLibraryPlayerLease>()
    private val menus = ReverbActionMenuHost(environment.theme, ReverbActionMenuKind.RECORDINGS, frames, scope)
    private class MenuLifetime(val id: String, val anchor: View, val identity: Any = Any())
    private val menuLifetimes = mutableListOf<MenuLifetime>()
    private var activeMenu: MenuLifetime? = null
    private class PointerMenuOrigin(val id: String, val anchor: View, val point: NativeMenuOrigin)
    private var pointerMenuOrigin: PointerMenuOrigin? = null
    private var menuModel = RecordingMenu.Initial

    val owner = NativeLibraryController(context, this, lifecycleOwner, scope, frames,
        accessibilityManager, initial.owner, publish = ::publish)

    private val refresh = { owner.refresh(showSpinner = true, userInitiated = true) }
    private var actions = toolbarActions(initial)
    private val pull = NativeLibraryPullRefreshOwner(animationScope, environment.textDensity,
        initialRefreshing = false, ancestor = nested, onRefresh = refresh)
    private val refreshIndicator = ReverbLibraryPullRefreshIndicator(context, environment, pull,
        frames, animationScope, durationScale)
    val nestedScroll: NativeVerticalNestedHost get() = pull.nested

    // Keep screen fallback and selection registrations before lazily composed player owners.
    private val fallbackBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when {
                renameHeader != null -> renameHeader?.presentation?.owner?.requestDismiss()
                presentation?.infoRecording != null -> owner.dismissInfo()
                else -> owner.fallbackExpandedBack()
            }
        }
    }.also { backDispatcher.addCallback(lifecycleOwner, it) }
    private val selectionBack = NativeLibraryPredictiveBack(backDispatcher, lifecycleOwner,
        scope, frames, ::selectionBackFrame).apply { animateCancellation = true }

    private val list = ReverbLibraryListView(context, environment, animationScope, inputRoot,
        LibraryRecordingRowActions(
            activate = { id -> currentRecording(id)?.let(owner::activate) },
            longClick = { id ->
                pointerMenuOrigin = null
                currentRecording(id)?.let(owner::longClick)
            },
            pointerLongClick = ::pointerLongClick,
            leadingLongClick = { id -> currentRecording(id)?.let(owner::leadingLongClick) }),
        object : LibraryInlineExpansionHost {
            override fun createInfo(context: Context, recordingId: String): LibraryInlineExpansionLease =
                NativeLibraryInfoLease(context, environment, animationScope)
            override fun renameHeader(recordingId: String): View? =
                renameHeader?.takeIf { it.recordingId == recordingId }?.presentation?.view
            override fun create(context: Context, recordingId: String): LibraryInlineExpansionLease {
                val lease = NativeLibraryPlayerLease(context, recordingId, environment, owner,
                    lifecycleOwner, backDispatcher, scope, frames, durationScale, inputRoot, changedNodes)
                leases += lease
                return object : LibraryInlineExpansionLease by lease {
                    override fun closePresentation() {
                        if (leases.remove(lease)) lease.closePresentation()
                    }
                }
            }
        }, onRetryFailedSaves = owner::retryFailedSaves, onRowNodesChanged = {
            if (!closed) { changedNodes(); startInlineEditing() }
        })
    private val makeStatus = {
        ReverbLibraryStatusView(context, environment, frames, animationScope, pull.nested, inputRoot, durationScale)
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        clipChildren = false
        clipToPadding = false
        if (android.os.Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        addView(toolbar)
        addView(body)
        body.addView(refreshIndicator)
        list.onViewportGeometryChanged = { spotlight?.invalidate() }
        list.onDateFormattingChanged = owner::dateFormattingChanged
        list.onPendingRecordingRevealCancelled = {
            owner.cancelPlaybackRestore()
            playbackReveal.cancel()
            pendingRevealNeedsReconciliation = false
        }
    }

    /** Main calls after installing this screen's input and accessibility bindings. */
    fun publishInitialPresentation() = owner.publishInitialPresentation()

    fun bind(next: NativeLibraryScreenInput, nextEnvironment: ReverbViewEnvironment = environment) {
        if (closed) return
        val state = presentation
        val work = LibraryRouter.route(0x4c530003,
            (if (input.owner.active) 1 else 0) or (if (next.owner.active) 2 else 0) or
            (if (input !== next) 4 else 0) or (if (environment !== nextEnvironment) 8 else 0) or
            (if (input.scaffoldInsets != next.scaffoldInsets) 16 else 0) or
            (if (state == null || nodeInput !== input) 32 else 0) or
            (if (state?.menuRecording != null || state?.renameRecording != null ||
                state?.infoRecording != null || state?.list?.expandedOwner != null) 64 else 0) or
            (if (pendingRevealNeedsReconciliation || playbackReveal.pendingRecordingId != null ||
                list.pendingRecordingRevealId != null) 128 else 0))
        if (work == 0) return
        if (work and 1 != 0) list.cancelPendingRecordingReveal()
        if (work and 2 != 0) {
            scrollRestoration.openedFromHome()
            list.openAtTop()
            status?.openAtTop()
        }
        if (input.dismiss !== next.dismiss || input.brand !== next.brand ||
            input.incidents !== next.incidents || input.settings !== next.settings) actions = toolbarActions(next)
        input = next
        environment = nextEnvironment
        if (work and 8 != 0) {
            menus.bindTheme(nextEnvironment.theme)
            renameHeader?.presentation?.bindEnvironment(nextEnvironment)
            spotlight?.bindEnvironment(nextEnvironment)
            refreshIndicator.bindEnvironment(nextEnvironment)
            toolbar.setEnvironment(nextEnvironment)
            list.setEnvironment(nextEnvironment)
            status?.setEnvironment(nextEnvironment)
            leases.forEach { it.setEnvironment(nextEnvironment) }
        }
        owner.bind(next.owner)
        presentation?.let(::publish)
        if (work and 16 != 0) { revealEditorAfterLayout = renameHeader != null; requestLayout() }
    }

    fun saveScrollPosition(): NativeLibrarySavedScrollPosition = scrollRestoration.save(
        currentList = if (listVisible) list.savePosition() else null,
        currentEmpty = if (bodyMode == LibraryBodyMode.EMPTY) status?.emptyScrollPosition else null,
        currentReveal = playbackReveal.pendingRecordingId ?:
            list.pendingRecordingRevealId.takeUnless { pendingListRevealIsAutomatic },
        currentCancelledRevealToken = playbackReveal.cancelledRequestToken,
    )

    fun openSavedRecording(request: RecordingPlaybackRequest, finished: () -> Unit) {
        if (closed || playbackReveal.isPending(request.token)) return
        list.cancelPendingRecordingReveal()
        val revealGeneration = playbackReveal.begin(request.token)
        owner.requestPlayback(request, beforePlayback = {
            leases.toList().forEach { it.prepareOrdinaryPlayback() }
        }) { recording ->
            if (!closed) {
                if (playbackReveal.complete(revealGeneration, recording?.id)) {
                    pendingRevealNeedsReconciliation = false
                    presentation?.let(::publish)
                }
                // Input revokes only the visual jump, not the accepted transport completion.
                finished()
            }
        }
    }

    private fun currentRecording(id: String): RecordingEntity? =
        presentation?.recordings?.firstOrNull { it.id == id }

    private fun toolbarActions(input: NativeLibraryScreenInput) = LibraryToolbarActions(
        input.dismiss, input.brand, input.incidents, input.settings,
        owner::clearSelection, owner::shareSelection, owner::deleteSelected)

    private fun publish(next: NativeLibraryPresentation) {
        if (closed) return
        // Hiding must reach retained players before the owner's queued publication. Keep the
        // clamped snapshot so a quick reopen waits for fresh owner state before admitting playback.
        val value = if (!input.owner.active && next.list.screenActive) {
            next.copy(list = next.list.copy(screenActive = false))
        } else next
        // Progress changes paint, not the paragraph/merged-row membership. A new host input
        // still reconciles admission, toolbar/environment and callbacks through the normal path.
        val progressOnly = nodeInput === input && libraryOnlySaveProgressChanged(presentation, value)
        nodeInput = input
        presentation = value
        // A bare progress tick changes neither leaf membership nor callbacks.
        // Leave deferred reveals and menu/rename work on the complete path.
        if (progressOnly && listVisible && !pendingRevealNeedsReconciliation &&
            playbackReveal.pendingRecordingId == null && value.menuRecording == null &&
            value.renameRecording == null && value.infoRecording == null &&
            list.publishProgress(value.list.items)) {
            transientStateChanged(value)
            return
        }
        val model = LibraryChrome.project(chrome, value.selectedCount, value.selectionHasBusyMutation,
            value.acceptsDeletions, input.hasIncidents, input.showNormalTopBar, value.list.items.isEmpty(),
            value.loadFailed, value.hasLoaded, value.isRefreshing, input.owner.active,
            value.list.expandedOwner != null || value.renameRecording != null || value.infoRecording != null,
            value.undo != null)
        chrome = model
        if (pendingRevealNeedsReconciliation && value.hasLoaded) {
            // Restoring this UI request must never replay the already-consumed transport command.
            if (value.recordings.none { it.id == playbackReveal.pendingRecordingId }) playbackReveal.clearPending()
            pendingRevealNeedsReconciliation = false
        }
        pull.bind(value.isRefreshing)
        renderInline(value)
        fallbackBack.isEnabled = model.inlineBack
        selectionBack.bind(model.selectionBack, actions.clearSelection)
        // Progress does not change toolbar state/actions. Predictive frames bind membership
        // immediately in selectionBackFrame; input/environment changes retain their own bind.
        val toolbarNodesChanged = if (progressOnly) false else {
            toolbar.setActionInsets(input.scaffoldInsets.left, input.scaffoldInsets.right)
            toolbar.bind(model, actions)
        }
        val mode = when (model.body) {
            1 -> LibraryBodyMode.LOADING
            2 -> LibraryBodyMode.FAILED
            3 -> LibraryBodyMode.EMPTY
            else -> null
        }
        if (mode == null) {
            val restoredList = if (!listVisible) scrollRestoration.consumeList() else null
            if (!listVisible) {
                status?.let(body::removeView)
                status = null
                bodyMode = null
                body.addView(list, 0)
                listVisible = true
            }
            list.submit(value.list)
            restoredList?.let { list.restorePosition(it, cancelRecordingReveal = false) }
            // Reopening playback reveals only within this screen lifetime; never persist its key.
            owner.takePlaybackRestoreReveal()?.let { id ->
                if (list.revealRecording(id)) pendingListRevealIsAutomatic = true
            }
            if (!pendingRevealNeedsReconciliation) playbackReveal.pendingRecordingId?.let { id ->
                if (list.revealRecording(id)) {
                    pendingListRevealIsAutomatic = false
                    playbackReveal.clearPending()
                }
            }
        } else {
            if (listVisible) {
                // Real source branch disposal, unlike a hidden retained screen.
                list.clearListComposition()
                body.removeView(list)
                listVisible = false
            }
            val current = status ?: makeStatus().also { status = it; body.addView(it, 0) }
            val restoredEmpty = if (mode == LibraryBodyMode.EMPTY && bodyMode != LibraryBodyMode.EMPTY)
                scrollRestoration.consumeEmpty() else null
            bodyMode = mode
            current.setPresentationActive(value.list.screenActive)
            current.bind(mode, restoredEmpty, refresh)
        }
        if (!model.undo) {
            undo?.let(body::removeView)
            undo = null
        } else {
            val notice = checkNotNull(value.undo)
            val card = undo ?: ReverbLibraryUndoCard(context, environment, inputRoot).also {
                undo = it
                body.addView(it)
            }
            card.bind(environment, notice.message, context.getString(R.string.undo)) { owner.undoDelete(notice.window) }
        }
        renderMenu(value)
        transientStateChanged(value)
        if (toolbarNodesChanged || !progressOnly) changedNodes()
    }

    private fun renderInline(value: NativeLibraryPresentation) {
        val rename = value.renameRecording
        val pointerId = rename?.id ?: value.infoRecording?.id
        val pointerInfo = rename == null && value.infoRecording != null
        if (inlinePointerId != pointerId || inlinePointerInfo != pointerInfo || inlinePointerActive != input.owner.active) {
            inlinePointerId = pointerId
            inlinePointerInfo = pointerInfo
            inlinePointerActive = input.owner.active
            // Detach this Library generation, preserving the root's pressed-pointer history:
            // an old finger's next MOVE must not become a fresh DOWN in the new modal.
            inlinePointerRevision++
            list.scrollView.sourceStopScroll?.invoke()
        }
        if (renameHeader?.recordingId != rename?.id) {
            val previous = renameHeader
            renameHeader = null // Retire before focus/terminal callbacks can reenter.
            startRenamePending = false
            previous?.presentation?.close()
        }
        if (rename != null) {
            val callbacks = NativeRecordingRenameCallbacks(owner::dismissRename,
                { renamed -> owner.renamed(rename, renamed) }, owner::renameUncertain)
            val current = renameHeader
            if (current == null) {
                renameHeader = RenameLifetime(rename.id, NativeLibraryRenamePresentation(this, environment,
                    rename, input.owner.active, lifecycleOwner, animationScope, callbacks, changedNodes,
                    { revealEditorAfterLayout = true }))
                startRenamePending = true
            } else current.presentation.bind(rename, input.owner.active, callbacks)
        }
        val modal = rename != null || value.infoRecording != null
        toolbar.importantForAccessibility = if (modal) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else IMPORTANT_FOR_ACCESSIBILITY_NO
        refreshIndicator.importantForAccessibility = if (modal) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else IMPORTANT_FOR_ACCESSIBILITY_NO
        if (modal) {
            spotlightRecordingId = rename?.id ?: value.infoRecording?.id
            val current = spotlight ?: ReverbRecordingSpotlight(context, environment,
                ::inlineCardPath, animationScope, ::retireSpotlight) { dismissInline() }.also {
                spotlight = it
                it.setOnGenericMotionListener { source, event ->
                    val viewport = listViewport
                    val axis = when {
                        event.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER) -> android.view.MotionEvent.AXIS_VSCROLL
                        event.isFromSource(android.view.InputDevice.SOURCE_ROTARY_ENCODER) -> android.view.MotionEvent.AXIS_SCROLL
                        else -> null
                    }
                    if (!inlineInfoActive || viewport == null || event.actionMasked != android.view.MotionEvent.ACTION_SCROLL ||
                        axis == null || event.getAxisValue(axis) == 0f) {
                        false
                    } else {
                        val transform = spotlightMotionTransform
                        // Both Views belong to this window. Reuse its pinned SDK28 fallback,
                        // sampling inverse(viewportToWindow) * sourceToWindow before dispatch.
                        smallthingz.ui.input.phase.nativeViewMatrixToWindow(viewport,
                            spotlightWindowLocation, spotlightWindowTransform)
                        if (!spotlightWindowTransform.invert(transform)) return@setOnGenericMotionListener true
                        smallthingz.ui.input.phase.nativeViewMatrixToWindow(source,
                            spotlightWindowLocation, spotlightWindowTransform)
                        transform.preConcat(spotlightWindowTransform)
                        val local = android.view.MotionEvent.obtain(event)
                        try {
                            local.transform(transform)
                            viewport.dispatchGenericMotionEvent(local)
                            // RV can consume pixels and return false. Do not deliver twice to
                            // the dimmed body underneath this exclusive backdrop.
                            true
                        } finally { local.recycle() }
                    }
                }
                it.setShown(true)
                addView(it)
                requestLayout()
            }
            current.setShown(true)
        } else {
            spotlight?.setShown(false) // Captures the old card path before its identity retires.
            spotlightRecordingId = null
        }
        spotlight?.invalidate()
    }

    private fun retireSpotlight(view: ReverbRecordingSpotlight) {
        if (spotlight !== view) return
        spotlight = null
        view.close()
        removeView(view)
        if (!closed) {
            presentation?.let(transientStateChanged)
            changedNodes()
        }
    }
    val inlineBackdropVisible: Boolean get() = spotlight != null

    private fun dismissInline() {
        if (renameHeader != null) renameHeader?.presentation?.owner?.requestDismiss() else owner.dismissInfo()
    }
    private fun startInlineEditing() {
        if (!startRenamePending || !input.owner.active) return
        val view = renameHeader?.presentation?.view ?: return
        if (!view.isAttachedToWindow || !view.isLaidOut) return
        startRenamePending = false
        // The editor owns its guarded layout/focus admission and single deferred IME request.
        view.startEditing()
        list.revealRenameHeader(view, view.editor, view.outlinedField,
            validation = renameHeader?.presentation?.owner?.state?.error != null)
    }
    private fun inlineCardPath(out: Path) {
        out.rewind()
        val id = spotlightRecordingId ?: return
        val row = list.attachedRecordingAnchor(id) as? ReverbLibraryRecordingRow ?: return
        val viewport = listViewport ?: return
        val surface = row.summarySurface
        surface.copyVisualPath(out)
        mapSpotlightPath(out, surface)
        // The natural surface can exceed the animated row, and the row can cross the viewport.
        // Intersect AFTER transforming the actual surface, never recreate its joined corners.
        intersectSpotlightClip(out, row)
        intersectSpotlightClip(out, viewport, viewport.paddingLeft, viewport.width - viewport.paddingRight)
    }
    private fun intersectSpotlightClip(out: Path, clip: View, left: Int = 0, right: Int = clip.width) {
        spotlightClipPath.rewind()
        spotlightClipPath.addRect(left.toFloat(), 0f, right.toFloat(), clip.height.toFloat(), Path.Direction.CW)
        mapSpotlightPath(spotlightClipPath, clip)
        if (!out.op(spotlightClipPath, Path.Op.INTERSECT)) out.rewind()
    }
    private fun mapSpotlightPath(path: Path, descendant: View) {
        var current = descendant
        while (current !== this) {
            val parent = current.parent as? View ?: run { path.rewind(); return }
            path.transform(current.matrix)
            path.offset((current.left - parent.scrollX).toFloat(), (current.top - parent.scrollY).toFloat())
            current = parent
        }
    }

    private fun pointerLongClick(id: String, point: NativeMenuOrigin) {
        val recording = currentRecording(id) ?: return
        pointerMenuOrigin = list.attachedRecordingAnchor(id)?.let { PointerMenuOrigin(id, it, point) }
        owner.longClick(recording)
    }

    private fun renderMenu(value: NativeLibraryPresentation) {
        val iterator = menuLifetimes.iterator()
        while (iterator.hasNext()) {
            val lifetime = iterator.next()
            if (!lifetime.anchor.isAttachedToWindow || list.attachedRecordingAnchor(lifetime.id) !== lifetime.anchor) {
                menus.release(lifetime.identity)
                if (activeMenu === lifetime) activeMenu = null
                if (pointerMenuOrigin?.anchor === lifetime.anchor) pointerMenuOrigin = null
                iterator.remove()
            }
        }
        val recording = value.menuRecording
        val anchor = recording?.let { list.attachedRecordingAnchor(it.id) }
        val active = activeMenu
        val laidOut = anchor?.isLaidOut == true
        val existing = if (recording != null && laidOut)
            menuLifetimes.firstOrNull { it.id == recording.id && it.anchor === anchor } else null
        val model = menuModel.project(
            requested = recording != null,
            laidOut = laidOut,
            active = active != null,
            sameLifetime = active != null && active === existing,
            busy = recording != null && (recording.id in value.list.activeMutationIds ||
                recording.id in value.list.localOperationBusyIds),
            canDelete = value.acceptsDeletions,
        )
        menuModel = model
        if (model.hide) {
            pointerMenuOrigin = null
            active?.let { menus.hide(it.identity) }
            activeMenu = null
            return
        }
        if (model.awaitingLayout) return
        checkNotNull(recording)
        checkNotNull(anchor)
        pointerMenuOrigin = pointerMenuOrigin?.takeIf { it.id == recording.id && it.anchor === anchor }
        val lifetime = existing ?: MenuLifetime(recording.id, anchor).also(menuLifetimes::add)
        if (model.replace) menus.hide(checkNotNull(active).identity)
        activeMenu = lifetime
        // Rebind fresh target leases even when the model is unchanged.
        val actions = List(6) { index ->
            val slot = model.slot(index)
            fun item(label: Int, icon: ReverbIcon, action: () -> Unit) =
                ReverbMenuAction(context.getString(label), icon, slot and 16 != 0, slot and 8 != 0, action)
            when (slot and 7) {
                1 -> item(R.string.rename_recording, ReverbIcon.Edit) { owner.rename(recording) }
                2 -> item(R.string.recording_info, ReverbIcon.Info) { owner.info(recording) }
                3 -> item(R.string.share_recording, ReverbIcon.Share) { owner.share(recording) }
                4 -> item(R.string.trim_recording, ReverbIcon.Trim) { owner.trim(recording) }
                5 -> item(R.string.delete_recording, ReverbIcon.Delete) { owner.deleteRecordings(listOf(recording)) }
                6 -> item(R.string.multi_select, ReverbIcon.MultiSelect) { owner.multiSelect(recording) }
                else -> error("Invalid recording menu slot")
            }
        }
        menus.show(lifetime.identity, anchor, actions, origin = pointerMenuOrigin?.point,
            onDismissRequest = owner::dismissMenu)
    }

    /** Parent source selection predictive owner is registered before lazily created row owners. */
    fun selectionBackFrame(active: Boolean, progress: Float, direction: Float) {
        if (toolbar.preview(active, progress, direction)) changedNodes()
    }
    fun activePlayerLeases(): List<NativeLibraryPlayerLease> = leases.toList()
    fun currentState(): NativeLibraryPresentation? = presentation
    fun pointerNodes(view: View): List<NativeViewPhasePointerNode> {
        for (lease in leases) {
            val nodes = lease.pointerNodes(view)
            if (nodes.isNotEmpty()) return nodes
        }
        return emptyList()
    }
    val inlineModalActive: Boolean get() = presentation?.let { it.infoRecording != null || it.renameRecording != null } == true
    val pointerInputActive: Boolean get() = input.owner.active && !closed
    val inlineInfoActive: Boolean get() = pointerInputActive &&
        presentation?.infoRecording != null && presentation?.renameRecording == null
    /** Native source admission and focus must agree with the modal pointer backdrop. */
    fun inlineInputExcluded(view: View): Boolean {
        if (!inlineModalActive) return false
        val id = presentation?.renameRecording?.id ?: presentation?.infoRecording?.id
        var current: View? = view
        while (current != null && current !== this) {
            if (current === toolbar || current === refreshIndicator || current === undo) return true
            if (current.parent === listViewport) return (current as? ReverbLibraryRecordingRow)?.recordingId != id
            current = current.parent as? View
        }
        return false
    }
    val statusViewport: NativeVerticalViewport? get() = status?.statusViewport
    val scrollIndicatorViewport: ReverbLibraryRecyclerView get() = list.scrollView
    val listViewport: ReverbLibraryRecyclerView? get() = scrollIndicatorViewport.takeIf { listVisible }
    val toolbarAccessibilityRoot: ViewGroup get() = toolbar
    fun sourceClip(view:View):NativeTextSemanticsClip {
        var ancestor:View?=view
        while(ancestor!=null && ancestor!==this) {
            when(ancestor) {
                is ReverbAppTopBarView->ancestor.sourceClip(view)?.let{return it}
                is ReverbTopBarIconAction->ancestor.sourceClip(view)?.let{return it}
            }
            ancestor=ancestor.parent as? View
        }
        val rectangle={NativeTextSemanticsClip.Rectangle(smallthingz.ui.geometry.Rect(
            0f,0f,view.width.toFloat(),view.height.toFloat()))}
        return when {
            view===this || view is ReverbLibraryRecordingRow || view is LibraryExpansionViewport -> rectangle()
            view===listViewport || view===statusViewport -> {
                val extra=ReverbLibraryLayout.horizontalOverflowPx(environment.textDensity.density).toFloat()
                val contentLeft = if (view === listViewport) view.paddingLeft else 0
                val contentRight = if (view === listViewport) view.width - view.paddingRight else view.width
                NativeTextSemanticsClip.Rectangle(smallthingz.ui.geometry.Rect(contentLeft - extra, 0f,
                    contentRight + extra, view.height.toFloat()))
            }
            view.parent is NativeGroupLayout && (view.parent as NativeGroupLayout).pointerContent===view -> rectangle()
            view is NativePointerLayerShape && view.clipToOutline -> rectangle()
            else -> NativeTextSemanticsClip.Unclipped
        }
    }
    val bodyPointerView: View get() = body
    val pointerEnvironment: ReverbViewEnvironment get() = environment
    val pointerDismissKey: Any get() = input.dismiss
    fun dismissFromEdge() {
        if (inlineModalActive) dismissInline() else input.dismiss()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val safe = input.scaffoldInsets
        screenLayout.frame(width, height, environment.textDensity.density, safe.left, 0, safe.right, safe.bottom)
        screenLayout.measure(ReverbSlotLayout.HEADER, toolbar)
        screenLayout.measure(ReverbSlotLayout.LIBRARY, body, toolbar.measuredHeight)
        spotlight?.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        setMeasuredDimension(width, height)
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        screenLayout.place(ReverbSlotLayout.HEADER, toolbar)
        screenLayout.place(ReverbSlotLayout.LIBRARY, body, toolbar.measuredHeight)
        spotlight?.layout(0, 0, width, height)
        spotlight?.invalidate()
        startInlineEditing()
        if (revealEditorAfterLayout) {
            revealEditorAfterLayout = false
            val header = renameHeader?.presentation?.view
            header?.post {
                if (!closed && input.owner.active && renameHeader?.presentation?.view === header)
                    list.revealRenameHeader(header, header.editor, header.outlinedField,
                        validation = renameHeader?.presentation?.owner?.state?.error != null)
            }
        }
        if (menuModel.awaitingLayout) presentation?.let(::renderMenu)
    }
    override fun close() {
        if (closed) return
        closed = true
        playbackReveal.cancel()
        list.onViewportGeometryChanged = {}
        var failure: Throwable? = null
        fun release(block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        val previousRename = renameHeader
        renameHeader = null
        startRenamePending = false
        release { previousRename?.presentation?.close() }
        val oldSpotlight = spotlight
        spotlight = null
        spotlightRecordingId = null
        release { oldSpotlight?.close() }
        release(fallbackBack::remove)
        release(selectionBack::close)
        release(menus::close)
        release(pull::close)
        menuLifetimes.clear()
        pointerMenuOrigin = null
        // Match source rows disposing with screen; accepted mutations retain existing background owners.
        release(list::dispose)
        leases.toList().forEach { release(it::closePresentation) }
        leases.clear()
        release(owner::close)
        release(::removeAllViews)
        release(changedNodes)
        failure?.let { throw it }
    }
    private inner class Body(context: Context) : ViewGroup(context) {
        private val bodyLayout = ReverbSlotLayout()
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; clipChildren = false }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = MeasureSpec.getSize(heightMeasureSpec)
            val content = if (listVisible) list else status
            bodyLayout.frame(width, height, environment.textDensity.density)
            bodyLayout.measure(ReverbSlotLayout.FULL, content)
            bodyLayout.measure(ReverbSlotLayout.REFRESH, refreshIndicator)
            bodyLayout.measure(ReverbSlotLayout.UNDO, undo)
            setMeasuredDimension(width, height)
        }
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val content = if (listVisible) list else status
            bodyLayout.place(ReverbSlotLayout.FULL, content)
            bodyLayout.place(ReverbSlotLayout.REFRESH, refreshIndicator)
            bodyLayout.place(ReverbSlotLayout.UNDO, undo)
        }
    }
}
