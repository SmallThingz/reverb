package app.smallthingz.reverb.nativeui

import smallthingz.ui.components.NativeGroupEdges
import smallthingz.ui.interaction.view.readCachedAnimatorDurationScale
import app.smallthingz.reverb.safeReportedErrorDetail
import android.content.Context
import android.view.View
import smallthingz.ui.animation.smoothProgressSpring
import smallthingz.ui.animation.view.ViewSpringDriver
import smallthingz.ui.animation.core.AnimationVector1D
import app.smallthingz.reverb.LibraryRouter
import app.smallthingz.reverb.PendingSave
import app.smallthingz.reverb.R
import app.smallthingz.reverb.SavePhase
import app.smallthingz.reverb.formatRecordingStartTimestamp
import app.smallthingz.reverb.formatSavedRecordingDuration
import kotlinx.coroutines.CoroutineScope
import smallthingz.ui.runtime.MonotonicFrameClock

/** Presentation only: a job uses the normal row without acquiring recording actions or authority. */
internal class LibraryPendingSaveRowPresentation(
    private val context: Context,
    environment: ReverbViewEnvironment,
    scope: CoroutineScope,
    inputRoot: View,
) : AutoCloseable {
    val row = ReverbLibraryRecordingRow(context, environment, scope, inputRoot)
    private val progressStyle = environment.appearance.listDecorations.pendingSave
    private val progress = ReverbIncidentLoadingView(context, progressStyle.spinnerColor(environment.palette),
        checkNotNull(scope.coroutineContext[MonotonicFrameClock]), scope,
        { readCachedAnimatorDurationScale(context) }, strokeWidthDp = progressStyle.spinnerStrokeDp)
    private val noActions = LibraryRecordingRowActions(null, null, null)
    private val fill = smoothProgressSpring()
    private var driver: ViewSpringDriver<Float, AnimationVector1D>? = null
    private var boundSave: PendingSave? = null
    private var boundEdges: NativeGroupEdges? = null
    private var boundFormatting = -1L
    private var target = 0f
    private var active = false
    private var overlayColor = progressStyle.overlayColor(environment.palette)

    init {
        row.onPresentationVisibilityChanged = { updateMotion() }
        row.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { updateMotion() }
            override fun onViewDetachedFromWindow(view: View) {
                stopMotion()
                fill.snapTo(target)
                paint()
            }
        })
    }

    private fun paint() = row.summarySurface.setBackgroundProgress(fill.value, overlayColor)
    private fun stopMotion() { driver?.close(); driver = null }
    private fun updateMotion() {
        if (!active || !row.isAttachedToWindow || !row.isShown || row.windowVisibility != View.VISIBLE) {
            stopMotion()
            fill.snapTo(target)
            paint()
            return
        }
        val motion = driver ?: ViewSpringDriver(row, fill, { paint() }).also { driver = it }
        motion.retarget(target)
    }

    fun bind(save: PendingSave, environment: ReverbViewEnvironment, edges: NativeGroupEdges? = null) {
        // A standalone row has no formatting observer; always refresh its text.
        bindRow(save, environment, edges, -1L)
    }

    /** Returns true when native text, slots or geometry were rebound. */
    fun bindRow(save: PendingSave, environment: ReverbViewEnvironment, edges: NativeGroupEdges?,
        formattingRevision: Long): Boolean {
        val previous = boundSave
        val plan = LibraryRouter.pendingProgress(target, save.progress ?: 0f,
            (if (save.phase == SavePhase.FAILED) 1 else 0) or
            (if (previous?.id != save.id) 2 else 0) or
            (if (previous != null && pendingSaveOnlyProgressChanged(previous, save)) 4 else 0) or
            (if (formattingRevision >= 0 && boundFormatting == formattingRevision) 8 else 0) or
            (if (boundEdges == edges) 16 else 0))
        val rebind = plan and 1L != 0L
        if (rebind) {
            row.setEnvironment(environment)
            progress.setColor(progressStyle.spinnerColor(environment.palette))
            row.setSummarySlots(if (plan and 8L != 0L) progress else null, null)
            row.bind(pendingSaveRecordingRow(context, save, edges), noActions)
            overlayColor = progressStyle.overlayColor(environment.palette)
            boundEdges = edges
            boundFormatting = formattingRevision
        }
        boundSave = save
        if (plan and 2L != 0L) {
            stopMotion()
            fill.snapTo(0f)
        }
        if (plan and 4L != 0L) {
            target = Float.fromBits((plan ushr 32).toInt())
            updateMotion()
            paint()
        }
        return rebind
    }

    fun setPresentationActive(active: Boolean) {
        if (this.active == active && boundSave != null) return
        this.active = active
        progress.setPresentationActive(active)
        updateMotion()
    }

    override fun close() {
        active = false
        stopMotion()
        boundSave = null
        boundEdges = null
        target = 0f
        fill.snapTo(0f)
        paint()
        // Removing the spinner also retires its frame job and platform scale observer.
        row.setSummarySlots(null, null)
        row.unbind()
    }
}

internal fun pendingSaveRecordingRow(
    context: Context,
    save: PendingSave,
    edges: NativeGroupEdges? = null,
): LibraryRecordingRow {
    val phase = context.getString(when (save.phase) {
        SavePhase.QUEUED -> R.string.save_job_queued
        SavePhase.SAVING -> R.string.save_job_materializing
        SavePhase.RECOVERING -> R.string.save_job_recovering
        SavePhase.FAILED -> R.string.save_job_failed
    })
    val subtitle = listOf(phase, safeReportedErrorDetail(save.error, 512).orEmpty(), formatSavedRecordingDuration(context, save.durationMillis),
        save.codecSummary).filter { it.isNotBlank() }.joinToString(" \u2022 ")
    return LibraryRecordingRow(
        recordingId = "save-job:" + save.id,
        title = save.displayName,
        subtitle = subtitle,
        timestamp = formatRecordingStartTimestamp(context, save.startedAtMillis),
        selected = false,
        selectionActive = false,
        interactionsEnabled = false,
        edges = edges,
    )
}
