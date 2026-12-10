package app.smallthingz.reverb.nativeui

import android.content.Context
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.smallthingz.reverb.NativeQuickSettingsTilesOwner
import app.smallthingz.reverb.QuickSettingsTileDeleteTarget
import app.smallthingz.reverb.R
import smallthingz.ui.components.NativeButtonInputPolicy
import smallthingz.ui.components.NativeMaterialButtonView
import smallthingz.ui.text.view.ParagraphView
import smallthingz.ui.util.closePreservingPrimaryFailure

/** Actual tile-delete sheet content, retaining one target identity and accepted owner mutation. */
internal class QuickTileDeleteContent(
    context: Context,
    private val owner: NativeQuickSettingsTilesOwner,
    val target: QuickSettingsTileDeleteTarget,
    private var environment: ReverbViewEnvironment,
    inputRoot: () -> View?,
    private val sheetLifecycle: Lifecycle,
    private val sheetView: () -> View,
    private val hasWindowFocus: () -> Boolean,
) : AutoCloseable {
    private val message = context.getString(R.string.tiles_ui_delete_confirmation)
    private val cancelLabel = context.getString(R.string.cancel)
    private val deleteLabel = context.getString(R.string.delete_recording)
    val body = ParagraphView(context, environment.appearance.typography.defaultTextStyle, environment.textDensity,
        environment.sharedFontResolver, environment.palette.onSurface).also { it.setText(message) }
    private val input = NativeButtonInputPolicy(inputRoot = inputRoot)
    private val cancel = NativeMaterialButtonView(context, environment.appearance.buttons.text,
        environment.textDensity, environment.sharedFontResolver, input) { owner.dismissDelete(target) }
    private val confirm = NativeMaterialButtonView(context, environment.appearance.buttons.text,
        environment.textDensity, environment.sharedFontResolver, input) {
        val view = sheetView()
        owner.confirmDelete(target, sheetLifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            view.isAttachedToWindow && view.isShown && hasWindowFocus())
    }
    val actions = TileDeleteInspectionFooter(context, listOf(cancel, confirm), environment,
        context.getString(R.string.tiles_ui_delete), message, cancelLabel, deleteLabel)
    private var iconDensity = 0f
    private var closed = false
    private val lifecycleObserver = LifecycleEventObserver { _, _ -> bind(environment) }
    init {
        try {
            sheetLifecycle.addObserver(lifecycleObserver)
            bind(environment)
        } catch (failure: Throwable) {
            throw checkNotNull(closePreservingPrimaryFailure(failure, ::close))
        }
    }
    fun bind(next: ReverbViewEnvironment) {
        if (closed) return
        environment = next
        body.setTypography(next.appearance.typography.defaultTextStyle, next.textDensity, next.sharedFontResolver)
        body.animateTextColor(next.palette.onSurface)
        val density = next.textDensity.density
        if (density != iconDensity) {
            cancel.setLeadingIcon(ReverbIconDrawable(ReverbIcon.Close, density, next.palette.primary))
            confirm.setLeadingIcon(ReverbIconDrawable(ReverbIcon.Delete, density, next.palette.primary))
            iconDensity = density
        }
        cancel.bindTypography(next.textDensity, next.sharedFontResolver)
        confirm.bindTypography(next.textDensity, next.sharedFontResolver)
        cancel.bind(cancelLabel, !owner.editorState.deletingBusy, next.palette.buttonPalette)
        confirm.bind(deleteLabel, owner.canConfirmDelete(target,
            hasWindowFocus() && sheetLifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)), next.palette.buttonPalette)
        actions.bindEnvironment(next)
    }
    override fun close() {
        if (closed) return
        closed = true
        captureReleaseAll(listOf({ sheetLifecycle.removeObserver(lifecycleObserver) },
            actions::close, cancel::close, confirm::close))
    }
}
