package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbWindowBindings
import app.smallthingz.reverb.nativeui.ReverbAndroidTypography

/** Compiled resource bindings only. Each scene measures against its own physical views. */
internal val reverbWindowBindings = ReverbWindowBindings(
    ReverbAndroidTypography.port(),
    ReverbSwitchPorts.binding(),
    clearanceDialResources,
)
