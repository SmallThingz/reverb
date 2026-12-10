package app.smallthingz.reverb

import androidx.test.platform.app.InstrumentationRegistry

internal fun runOnDeviceMain(block: () -> Unit) {
    var outcome: Result<Unit>? = null
    InstrumentationRegistry.getInstrumentation().runOnMainSync { outcome = runCatching(block) }
    checkNotNull(outcome).getOrThrow()
}
