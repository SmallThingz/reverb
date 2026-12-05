package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ButtonPresentation
import app.smallthingz.nativecomponents.reverb.ReverbWindowBindings
import app.smallthingz.reverb.nativeui.ReverbAndroidTypography

/** The command and footer paths share the same compiled artwork and live Button bindings. */
internal val reverbButtonPresentation = ButtonPresentation(
    ReverbAndroidTypography.port(),
    R.id.reverb_toolbar_icon_binding,
    R.id.native_settings_storage,
    R.drawable.reverb_icon_warning,
    R.drawable.reverb_icon_settings,
    R.drawable.reverb_icon_format_list_bulleted,
    R.drawable.reverb_icon_arrow_back,
    R.drawable.reverb_icon_save,
    R.drawable.reverb_icon_export_range,
    R.drawable.reverb_icon_delete,
    R.drawable.reverb_icon_close,
    R.drawable.reverb_icon_check,
    R.drawable.reverb_icon_undo,
    R.drawable.reverb_icon_share,
    R.drawable.reverb_icon_select_all,
    R.drawable.reverb_icon_info,
    R.drawable.reverb_icon_edit,
    R.drawable.reverb_icon_content_cut,
    R.drawable.reverb_icon_folder,
    R.drawable.reverb_icon_restart_alt,
    R.drawable.reverb_brand_plate,
    R.drawable.ic_launcher_foreground,
    R.color.reverb_brand_outline,
)

/** Compiled resource bindings only. Each scene measures against its own physical views. */
internal val reverbWindowBindings = ReverbWindowBindings(
    ReverbAndroidTypography.port(),
    ReverbSwitchPorts.binding(),
    clearanceDialResources,
    reverbButtonPresentation,
)
