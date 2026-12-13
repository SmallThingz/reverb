package app.smallthingz.reverb.nativeui

import smallthingz.ui.text.view.NativeSourceAccessibilityNode
import smallthingz.ui.text.view.NativeTextSemanticsClipPolicy
import android.view.View
import smallthingz.ui.scroll.NativeWindowScrollAccessibilityEvents

/** Finite Settings leases on Main's existing cursor; no second accessibility window owner. */
internal class NativeSettingsAccessibilityBinding(
    private val content:NativeSettingsScreenContent,
    private val window:NativeWindowTextAccessibilityOwner,
    private val sourceNode:(View)->NativeSourceAccessibilityNode,
    private val scrollEvents:NativeWindowScrollAccessibilityEvents,
    private val admitChildren:((ArrayList<View>,Int,(View)->View?)->Unit)?=null,
):AutoCloseable {
    private val clips=NativeTextSemanticsClipPolicy(content::sourceClip)
    private val availableNode:(View)->NativeSourceAccessibilityNode={view->
        if(content.inputAllowed)sourceNode(view) else NativeSourceAccessibilityNode.absent()
    }
    private val topBar=window.bindSettingsTopBar(content.topBar,content,clips) {view->
        if(content.admitsSurfaceInput(view))sourceNode(view) else NativeSourceAccessibilityNode.absent()
    }
    private var sectionView:SettingsSectionListView?=null
    private var sections:NativePageTextAccessibilityOwner?=null
    private var listViewport:ReverbLibraryRecyclerView?=null
    private var listScroll:NativeLibraryRecyclerAccessibility?=null
    private var closed=false
    fun refresh() {
        if(closed)return
        // Calibration exposes progress on the merged button itself, not on a second leaf.
        val next=content.sectionContent
        if(sectionView!==next) {
            sections?.close()
            sectionView=next
            sections=next?.let {window.bindContent(it,clips,availableNode) {view->
                content.inputAllowed&&!sourceNode(view).hidden
            }}
        }else sections?.refresh()
        // Settings has only the hydrated LazyColumn. Its pre-hydration Box has no scroll node.
        val nextViewport=content.listViewport
        if(listViewport!==nextViewport) {
            listScroll?.close();listScroll=null
            listViewport=nextViewport
            listScroll=nextViewport?.let {NativeLibraryRecyclerAccessibility(it,availableNode,scrollEvents,admitChildren)}
        }
    }
    override fun close() {
        if(closed)return
        closed=true
        var failure:Throwable?=null
        fun release(action:()->Unit){try{action()}catch(error:Throwable){
            if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)
        }}
        release(topBar::close);release {sections?.close()};sections=null;sectionView=null
        release {listScroll?.close()};listScroll=null;listViewport=null
        failure?.let {throw it}
    }
}
