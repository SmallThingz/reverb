package app.smallthingz.reverb.nativeui

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeSettingsTopBarGeometryTest {
    @Test fun everyToolbarAndBackOwnerCombinationMatchesTheOriginalBinding() {
        var previous: SettingsChrome? = null
        for (flags in 0..1023) {
            fun has(mask: Int) = flags and mask != 0
            val changed = has(1)
            val saving = has(2)
            val calibration = has(4)
            val tile = has(8)
            val duration = has(16)
            val permission = has(32)
            val editors = has(64)
            val loadingBack = has(128)
            val active = has(256)
            val blocked = has(512)
            fun bind() = SettingsChrome.project(changed, saving, calibration, tile, duration,
                permission, editors, loadingBack, active, blocked, previous)
            val bar = bind()
            assertEquals(changed, bar.undo)
            assertEquals(editors && changed && !saving && !calibration && !tile && !duration && !permission,
                bar.doneEnabled)
            assertEquals(editors || loadingBack, bar.navigationEnabled)
            assertEquals(blocked || active && (changed || saving || tile || calibration || duration),
                bar.interceptBack)
            assertEquals((flags and 127) or (if (editors || loadingBack) 128 else 0), bar.toolbarKey)
            previous = bar
            assertEquals(bar, bind())
        }
    }
}
