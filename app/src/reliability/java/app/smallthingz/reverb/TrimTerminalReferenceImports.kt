package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.InlineTrimResultReceiver as SupplierTrimResultReceiver
import app.smallthingz.nativecomponents.reverb.RecordingOpenResultDelivery as SupplierOpenResultDelivery
import app.smallthingz.nativecomponents.reverb.deliverTerminalResult as supplierDeliverTerminalResult
import app.smallthingz.nativecomponents.reverb.deliverVisibleTerminalOrFallback as supplierDeliverVisibleTerminalOrFallback

// Same-package names for the byte-pinned reliability sources only.
internal typealias InlineTrimResultReceiver = SupplierTrimResultReceiver<RecordingEntity>
internal typealias RecordingOpenResultDelivery<T> = SupplierOpenResultDelivery<T>

internal inline fun <T> deliverTerminalResult(deliver: () -> T, finish: () -> Unit): T =
    supplierDeliverTerminalResult(deliver, finish)

internal inline fun deliverVisibleTerminalOrFallback(deliverVisible: () -> Boolean, fallback: () -> Unit) =
    supplierDeliverVisibleTerminalOrFallback(deliverVisible, fallback)
