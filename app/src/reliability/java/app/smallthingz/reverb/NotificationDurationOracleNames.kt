package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.notificationDurationStepSeconds as supplierNotificationDurationStepSeconds

// Frozen reference sources resolve these names from their own package. This file is QA-only.
internal typealias NotificationDurationCommit = app.smallthingz.nativecomponents.reverb.NotificationDurationCommit
internal typealias NotificationDurationInteractionState = app.smallthingz.nativecomponents.reverb.NotificationDurationInteractionState

internal fun notificationDurationStepSeconds(seconds: Int, maximum: Int, forward: Boolean): Int =
    supplierNotificationDurationStepSeconds(seconds, maximum, forward)
