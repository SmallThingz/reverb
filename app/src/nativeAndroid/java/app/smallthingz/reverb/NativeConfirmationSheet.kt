package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeConfirmationSheet as PlatformConfirmationSheet
import app.smallthingz.nativecomponents.reverb.NativeConfirmationWindow

internal typealias NativeConfirmationSheet = PlatformConfirmationSheet<NativeItem>

internal val confirmationWindowResources = NativeConfirmationWindow.Resources(
    darkTheme = R.style.NativeConfirmationDark, lightTheme = R.style.NativeConfirmationLight,
    layout = R.layout.native_confirmation_sheet, titleId = R.id.confirm_title,
    messageId = R.id.confirm_message, surfaceId = R.id.confirm_surface,
    actionsId = R.id.confirm_actions, handleId = R.id.confirm_handle,
    deleteIcon = R.drawable.reverb_icon_delete, closeIcon = R.drawable.reverb_icon_close,
    progressTypography = { reverbTypography },
)
