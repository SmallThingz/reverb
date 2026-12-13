package app.smallthingz.reverb.nativeui

import smallthingz.ui.reverb.ReverbLibraryLayout

import smallthingz.ui.components.NativeTopBarInsets
import smallthingz.ui.scroll.NativeVerticalNestedHost
import smallthingz.ui.reverb.settings.ReverbSettingsScreenLayout
import smallthingz.ui.input.phase.NativeDragPointerChange
import smallthingz.ui.input.phase.NativeDragPointerEvent
import smallthingz.ui.input.phase.NativePointerPass
import smallthingz.ui.input.phase.NativeViewPhasePointerNode
import smallthingz.ui.text.view.NativeTextSemanticsClip
import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import smallthingz.ui.runtime.MonotonicFrameClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.*
import kotlinx.coroutines.CoroutineScope

/** Remaining ScaffoldDefaults systemBars/displayCutout insets; the window owns consumption. */
internal data class NativeSettingsInsets(val left:Int=0,val top:Int=0,val right:Int=0,val bottom:Int=0)
internal data class NativeSettingsScreenInput(
    val active:Boolean,
    val focusRetention:ReverbService.BufferSlot?=null,
    val insets:NativeSettingsInsets=NativeSettingsInsets(),
)

/**
 * Released SettingsScreen's transparent Scaffold and seven keyed sections. The retained typed owner
 * performs hydration/drafts/persistence; this ordinary ViewGroup only assembles its current Views.
 * Main supplies its existing window pointer, accessibility, frame and nested-scroll owners.
 */
internal class NativeSettingsScreenContent(
    context:Context,
    val owner:NativeSettingsOwner,
    initial:NativeSettingsScreenInput,
    initialEnvironment:ReverbViewEnvironment,
    lifecycleOwner:LifecycleOwner,
    backDispatcher:OnBackPressedDispatcher,
    val inputRoot:View,
    frames:MonotonicFrameClock,
    private val animationScope:CoroutineScope,
    val nestedScroll:NativeVerticalNestedHost,
    parentInterested:(NativeDragPointerChange)->Boolean,
    restoredPosition:SettingsListSavedPosition?=null,
    private val changedNodes:()->Unit,
):ReverbSettingsScreenLayout(context, initialEnvironment.forSettings(), frames, animationScope),
    AutoCloseable, NativeSourceFocusEntryBoundary, NativeSurfaceInputAdmission {
    private val lifecycle=lifecycleOwner.lifecycle
    private var input=initial
    private var sourceEnvironment=initialEnvironment
    private var environment=initialEnvironment.forSettings()
    private var closed=false
    private var started=false
    private var publishing=false
    private var republish=false
    private var lastSections:SectionValues?=null
    private var insets = NativeTopBarInsets(0, 0, 0)
    private var lastTopBar:TopBarValues?=null
    private val tileEditorPublication=SettingsTileEditorPublication()
    private var list:SettingsSectionListView?=null
    private var listGateNodes=emptyList<NativeViewPhasePointerNode>()
    private var savedPosition=restoredPosition
    private var pendingRetentionFocus=false
    private var focusKeyInitialized=false
    private var previousFocusBuffer:ReverbService.BufferSlot?=null
    val topBar=ReverbSettingsTopBarView(context,environment,animationScope) {inputRoot}
    private val deleteSheet=NativeSettingsTileDeleteSheet(this) {environment}
    private val sections=NativeSettingsSections(context,owner,{environment},lifecycleOwner.lifecycle,
        {inputRoot},animationScope,parentInterested,{input.focusRetention},
        deleteSheet::bind,::structureChanged)
    private val editorBack=object:OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {owner.navigateBack(owner.state.activation)}
    }.also {backDispatcher.addCallback(lifecycleOwner,it)}

    val pointerEnvironment get()=environment
    val sectionContent:SettingsSectionListView? get()=list
    val listViewport:ReverbLibraryRecyclerView? get()=list?.viewport
    val inputAllowed:Boolean get()=owner.acceptsInput()
    private val hydrationBackAllowed:Boolean get()=owner.canUseHydrationToolbarBack()
    override val sourceFocusEntryAllowed:Boolean get()=inputAllowed||hydrationBackAllowed
    val gateNode=inputGate(this) {sourceFocusEntryAllowed}

    override fun admitsSurfaceInput(descendant: View): Boolean {
        if (inputAllowed) return true
        val back = topBar.navigation.visual
        return (descendant === back || descendant.parent === back) && hydrationBackAllowed
    }

    private fun inputGate(target:View,allowed:()->Boolean):NativeViewPhasePointerNode =
        object:NativeViewPhasePointerNode {
            override val view:View get()=target
            override fun dispatch(event:NativeDragPointerEvent,pass:NativePointerPass) {
                if(pass==NativePointerPass.INITIAL&&!allowed())event.changes.forEach {it.consume()}
            }
            override fun cancel()=Unit
        }

    init { installTopBar(topBar) }

    /** Start only after Main has installed its shared input/accessibility and Activity Result route. */
    fun start() {
        if(closed||started)return
        started=true
        owner.start(::publish)
    }
    fun bind(next:NativeSettingsScreenInput,nextEnvironment:ReverbViewEnvironment=sourceEnvironment) {
        if(closed)return
        if(!next.active||input.focusRetention!=next.focusRetention)dismissAudioChoices()
        input=next
        if(sourceEnvironment!==nextEnvironment) {
            sourceEnvironment=nextEnvironment
            environment=nextEnvironment.forSettings()
            listViewport?.sourceOverscroll?.setGlowColor(ReverbLibraryLayout.overscrollGlowColor(environment.palette))
        }
        owner.setActive(next.active)
        if(started)publish()
    }
    fun dismissAudioChoices() = sections.dismissAudioChoices()
    fun savePosition():SettingsListSavedPosition = list?.savePosition()
        ?:savedPosition?:SettingsListSavedPosition(0,0)

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (started && owner.ownsHydrationBack) publish()
    }

    private fun publish() {
        if(closed)return
        if(publishing) {republish=true;return}
        publishing=true
        try {
            do {
                republish=false
                render()
            } while(republish&&!closed)
        } finally {publishing=false}
    }
    private fun render() {
        val state=owner.state
        val editorsEnabled=inputAllowed
        val loadingBack=hydrationBackAllowed
        if(!editorsEnabled||!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))dismissAudioChoices()
        // Clean loading keeps Main's predictive Back. Pending restored work waits for hydration.
        val chrome=SettingsChrome.project(state.hasUnsavedChanges,state.persisting,
            owner.calibration.running,owner.quickTileEditorState.editorOpen,
            owner.notificationDurationInteraction.pending,owner.autoStartPermissionPending,
            editorsEnabled,loadingBack,state.active,
            owner.ownsHydrationBack&&!owner.canNavigateWhileHydrating(state.activation),lastTopBar?.chrome)
        editorBack.isEnabled=chrome.interceptBack
        val focusBuffer=input.focusRetention
        if(!focusKeyInitialized||previousFocusBuffer!=focusBuffer) {
            focusKeyInitialized=true
            previousFocusBuffer=focusBuffer
            if(input.focusRetention!=null)pendingRetentionFocus=true
        }
        val last=lastTopBar
        val activation=state.activation
        val hint=owner.backHint
        val rebind=last==null||last.activation!=activation||last.backHint!=hint||last.environment!=environment
        if(rebind||last?.chrome!==chrome) lastTopBar=TopBarValues(activation,chrome,hint,environment)
        if(rebind||last?.chrome?.toolbarKey!=chrome.toolbarKey)
            topBar.bind(environment,chrome,{owner.navigationAction(activation)},{owner.done(activation)},hint)
        val next = input.insets
        if (insets.left != next.left || insets.top != next.top || insets.right != next.right)
            insets = NativeTopBarInsets(next.left, next.top, next.right)
        topBar.setRemainingWindowInsets(insets)
        bindSettingsSurface(environment, insets, input.insets.bottom, inputAllowed = editorsEnabled,
            pending = state.hydrationPending, loadingBackAllowed = loadingBack)
        if(!state.hydrated) {
            list?.let {
                savedPosition = it.savePosition()
                setSettingsList(null)
                it.close()
            }
            list=null
            listGateNodes=emptyList()
            lastSections=null
            tileEditorPublication.reset()
            structureChanged()
            return
        }
        val currentList=list?:SettingsSectionListView(context,sections,environment,
            true,savedPosition,::structureChanged).also {
            // The whole list stays locked even when the panel gate admits toolbar Back.
            listGateNodes=listOf(inputGate(it) {inputAllowed})
            list=it;setSettingsList(it);lastSections=null;structureChanged()
        }
        val controls = sections.controls()
        val previous = lastSections
        val tileEditorChanged = tileEditorPublication.changed(owner.quickTileEditorState)
        if (previous == null || previous.state != state || previous.errors != owner.errors ||
            previous.path != owner.exportPathText || previous.controls != controls ||
            previous.allFilesAllowed != owner.allFilesAllowed || previous.audioReadAllowed != owner.audioReadAllowed ||
            previous.environment != environment || previous.focus != input.focusRetention) {
            lastSections = SectionValues(state, owner.errors, owner.exportPathText, controls, owner.allFilesAllowed,
                owner.audioReadAllowed, environment, input.focusRetention)
            // Cached switches must receive the palette before they can animate it on attach.
            if (previous?.environment !== environment) sections.bindDetachedRecordingSections()
            currentList.bind(controls.showBackground, environment)
        } else {
            // Back can close the child without changing the parent draft or firing the tile owner.
            if(tileEditorChanged)currentList.bindSection(SettingsSectionKey.QUICK_TILES)
            sections.refreshCalibration()
        }
        if(pendingRetentionFocus) {
            pendingRetentionFocus=false
            currentList.focusRetention()
        }
    }
    private fun structureChanged() {
        if(closed)return
        changedNodes()
    }
    fun pointerNodes(view:View):List<NativeViewPhasePointerNode> =
        if(view===list)listGateNodes else sections.pointerNodes(view)
    fun sourceClip(view: View): NativeTextSemanticsClip = topBar.sourceClip(view) ?: settingsSourceClip(view)

    override fun onSettingsLayoutChanged() = structureChanged()

    override fun addFocusables(views:ArrayList<View>,direction:Int,focusableMode:Int) {
        if(inputAllowed)super.addFocusables(views,direction,focusableMode)
        else if(hydrationBackAllowed)topBar.navigation.addFocusables(views,direction,focusableMode)
    }
    override fun onRequestFocusInDescendants(direction:Int,previouslyFocusedRect:Rect?):Boolean =
        if(inputAllowed)super.onRequestFocusInDescendants(direction,previouslyFocusedRect)
        else hydrationBackAllowed&&topBar.navigation.visual.requestFocus(direction)

    override fun close() {
        if(closed)return
        closed=true
        editorBack.remove()
        var failure:Throwable?=null
        fun retire(action:()->Unit) {try{action()}catch(error:Throwable){
            if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)
        }}
        retire(deleteSheet::close)
        retire { list?.close() };list=null
        listGateNodes=emptyList()
        retire(topBar::close)
        retire(::releaseSettingsSurface)
        retire(owner::close)
        failure?.let {throw it}
    }
    private class SectionValues(val state:SettingsDraftPresentation,val errors:NativeSettingsRetentionErrors,
        val path:String,val controls:SectionChrome,val allFilesAllowed:Boolean,val audioReadAllowed:Boolean,
        val environment:ReverbViewEnvironment,
        val focus:ReverbService.BufferSlot?)
    private class TopBarValues(val activation:Any,val chrome:SettingsChrome,
        val backHint:Any?,val environment:ReverbViewEnvironment)
}
