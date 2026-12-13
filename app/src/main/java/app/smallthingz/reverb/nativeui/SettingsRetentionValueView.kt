package app.smallthingz.reverb.nativeui

import android.content.Context
import android.view.View
import app.smallthingz.reverb.R
import app.smallthingz.reverb.RetentionMode
import smallthingz.ui.reverb.settings.ReverbRetentionValueView

internal class SettingsRetentionValueView(
    context: Context,
    glyph: ReverbIcon,
    label: String,
    editor: View,
    environment: ReverbViewEnvironment,
) : ReverbRetentionValueView(context, glyph, label, context.getString(R.string.retention_mib_unit), editor, environment) {
    fun bind(mode: RetentionMode, readout: String, next: ReverbViewEnvironment) {
        val label = if (mode == RetentionMode.TIME) R.string.retention_size_estimate else R.string.retention_time_estimate
        bind(mode.toReverbRetentionMode(), context.getString(label, readout), next)
    }
}
