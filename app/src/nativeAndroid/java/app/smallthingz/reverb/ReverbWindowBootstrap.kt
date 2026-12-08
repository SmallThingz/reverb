package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsSelectorResources
import app.smallthingz.nativecomponents.reverb.ButtonPresentation
import app.smallthingz.nativecomponents.reverb.ReverbWindowBindings
import app.smallthingz.nativecomponents.reverb.TextViewTypography
import app.smallthingz.nativecomponents.reverb.SwitchBinding
import java.util.Collections

// Separate class-initialization boundaries: a text-only caller does not initialize window bindings.
private object TypographyPort {
    val value = TextViewTypography(R.id.native_text_binding, R.id.native_timestamp_measure,
        R.dimen.native_editor_cursor_width, R.integer.native_editor_selection_alpha)
}

private object SwitchPort {
    val value = SwitchBinding(R.string.switch_role, R.string.state_on, R.string.state_off)
}

@get:JvmName("getReverbTypography")
internal val reverbTypography: TextViewTypography get() = TypographyPort.value

@get:JvmName("getReverbSwitchBinding")
internal val reverbSwitchBinding: SwitchBinding get() = SwitchPort.value

internal val reverbButtonPresentation: ButtonPresentation get() = WindowResources.buttons
internal val reverbSettingsSelectorResources: NativeSettingsSelectorResources get() = WindowResources.selectors
internal val reverbWindowBindings: ReverbWindowBindings get() = WindowResources.bindings

private object WindowResources {
    /** The command and footer paths share the same compiled artwork and live Button bindings. */
    val buttons = ButtonPresentation(
        reverbTypography,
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
        R.drawable.reverb_icon_add,
    )

    val selectors = NativeSettingsSelectorResources(
        selectorTag = R.id.native_settings_selectors,
        systemIcon = R.drawable.reverb_theme_system,
        lightIcon = R.drawable.reverb_theme_light,
        darkIcon = R.drawable.reverb_theme_dark,
        themeOptionIds = Collections.unmodifiableList(AppThemeMode.entries.map { "option.theme.$it" }),
    )

    /** Compiled resource bindings only. Each scene measures against its own physical views. */
    val bindings = ReverbWindowBindings(
        reverbTypography,
        reverbSwitchBinding,
        clearanceDialResources,
        buttons,
        R.id.native_settings_selectors,
    )
}
