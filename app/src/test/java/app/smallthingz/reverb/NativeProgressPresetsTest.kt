package app.smallthingz.reverb

import android.animation.ValueAnimator
import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeProgressPresetsTest {
    @Test fun pendingSaveUsesAppearanceOverlayWithoutChangingAcceptedProgress() {
        LibraryScreenFixture().use { f ->
            val job = PendingSave("preset-readout", "Local recording", 0L, 20_000L, SavePhase.SAVING)
            val id = "save-job:" + job.id
            val context = f.host.activity
            val saving = context.getString(R.string.save_job_materializing)
            fun percent(value: Int) = context.getString(R.string.save_job_progress, saving, value)
            fun read(sample: Float?, phase: SavePhase = SavePhase.SAVING): String {
                DurableSaveJobs.publish(job.copy(progress = sample, phase = phase))
                f.idle()
                var page = f.page()
                val window = requireNotNull(page.libraryWindow)
                val slot = window.slots.indexOfFirst { it.id == id }
                assertTrue("Published job $id is missing from the catalog", slot >= 0)
                if (slot !in window.first until window.endExclusive) {
                    window.request(window.revision, slot, slot + 1)
                    f.idle()
                    page = f.page()
                }
                assertEquals(slot, requireNotNull(page.libraryWindow).itemRows.getValue(id))
                val item = page.items.single { it.id == id }
                assertEquals(job.displayName, item.label)
                return item.value
            }
            val original = ValueAnimator.getDurationScale()
            val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
                .apply { isAccessible = true }
            try {
                f.start()
                for (scale in listOf(1f, 0f, 2f)) {
                    setScale.invoke(null, scale)
                    assertEquals(scale, ValueAnimator.getDurationScale(), 0f)
                    assertEquals(saving, read(null))
                    assertEquals(percent(50), read(.5f))
                    for (stale in listOf(.25f, null, Float.NaN)) assertEquals(percent(50), read(stale))
                    assertEquals(percent(99), read(1f))
                    assertEquals(context.getString(R.string.save_job_failed), read(.99f, SavePhase.FAILED))
                    assertEquals(percent(5), read(.05f))
                    DurableSaveJobs.remove(job.id)
                    f.idle()
                    val afterRemoval = f.page()
                    assertFalse(requireNotNull(afterRemoval.libraryWindow).slots.any { it.id == id })
                    assertFalse(afterRemoval.items.any { it.id == id })
                }
            } finally {
                setScale.invoke(null, original)
                DurableSaveJobs.remove(job.id)
            }
        }
    }
}
