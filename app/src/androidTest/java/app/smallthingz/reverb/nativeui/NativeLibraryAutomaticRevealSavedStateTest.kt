package app.smallthingz.reverb.nativeui

import android.os.Bundle
import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.reverb.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeLibraryAutomaticRevealSavedStateTest {
    private val records = List(32, ::placementRecord)
    // Keep room below this off-screen target for physical leading-edge placement.
    private val target = records[23]
    private val playing = RecordingPlaybackState(recording = target, prepared = true, playing = true,
        wantsPlayback = true, durationMillis = 2000, positionMillis = 350)
    private val serviceState = RecordingPlayback.state.value
    private val startRevision = RecordingPlayback.startRequestRevision

    private fun assertServiceUntouched() {
        assertEquals(serviceState, RecordingPlayback.state.value)
        assertEquals(startRevision, RecordingPlayback.startRequestRevision)
        assertFalse(RecordingPlayback.hasPendingStart())
    }

    private fun position(saved: Bundle) = checkNotNull(saved.getBundle("library_position"))
    private fun snapshot(mount: LibraryPlacementMount): Bundle {
        assertServiceUntouched()
        val state = mount.screen.saveState()
        val p = Parcel.obtain()
        return try {
            p.writeBundle(state)
            p.setDataPosition(0)
            checkNotNull(p.readBundle(javaClass.classLoader))
        } finally { p.recycle() }
    }

    @Test fun automaticPendingLayoutKeyIsNotSavedOrReplayedAfterPauseOrCompletion() {
        for (millis in listOf(700, 2000)) {
            lateinit var saved: Bundle
            withLibraryPlacement(records, playing, beforeFirstFrame = {
                val request = requests.single()
                assertTrue(request.active)
                assertNull(request.recordingIdToSave)
                assertEquals(checkNotNull(page.detailTarget).key + ".open", request.rowId)
                saved = snapshot(this)
                assertNull(position(saved).getString("pending_reveal"))
                assertArrayEquals(intArrayOf(0, 0), position(saved).getIntArray("list"))
                assertTrue(starts.isEmpty())
            }) {
                runOnDeviceMain {
                    assertFalse(requests.single().active)
                    assertEquals(0, top(checkNotNull(tag(checkNotNull(page.detailTarget).key + ".name"))))
                    assertTrue(starts.isEmpty())
                }
            }
            val after = if (millis == 2000) records.map { if (it === target) it.copy(fileIdentity = "replacement") else it }
                else records
            withLibraryPlacement(after, playing.copy(playing = false, wantsPlayback = false, positionMillis = millis), saved) {
                runOnDeviceMain {
                    assertNull(page.detailTarget)
                    assertTrue(requests.isEmpty())
                    assertTrue(starts.isEmpty())
                    assertEquals(0, viewport.scrollY)
                    assertArrayEquals(position(saved).getIntArray("list"), position(snapshot(this)).getIntArray("list"))
                    assertNull(position(snapshot(this)).getString("pending_reveal"))
                }
            }
        }
    }

    @Test fun explicitCompletionAfterAutomaticRevealPersistsIncludingSameIdSupersession() {
        for (requested in listOf(target, records[7])) {
            lateinit var saved: Bundle
            withLibraryPlacement(records, playing, beforeFirstFrame = {
                val automatic = requests.single()
                assertTrue(automatic.active)
                assertNull(position(snapshot(this)).getString("pending_reveal"))
                explicit(requested)
                val explicit = requests.last()
                assertNotSame(automatic, explicit)
                assertFalse(automatic.active)
                assertTrue(explicit.active)
                saved = snapshot(this)
                assertEquals(requested.id, position(saved).getString("pending_reveal"))
                assertArrayEquals(intArrayOf(0, 0), position(saved).getIntArray("list"))
                assertEquals(listOf(requested), starts)
            }) {
                runOnDeviceMain {
                    assertFalse(requests.last().active)
                    assertNull(position(snapshot(this)).getString("pending_reveal"))
                    assertEquals(listOf(requested), starts)
                }
            }
            withLibraryPlacement(records, saved = saved, beforeFirstFrame = {
                assertNull(page.detailTarget)
                assertTrue(requests.single().active)
                assertEquals(requested.id, position(snapshot(this)).getString("pending_reveal"))
                assertTrue(starts.isEmpty())
            }) {
                runOnDeviceMain {
                    assertFalse(requests.single().active)
                    assertEquals(0, top(rowButton(requested)))
                    assertNull(position(snapshot(this)).getString("pending_reveal"))
                    assertTrue(starts.isEmpty())
                }
            }
        }
    }

    @Test fun cancellingAutomaticRevealPreservesSubsequentNumericSavedPosition() {
        lateinit var saved: Bundle
        withLibraryPlacement(records) {
            runOnDeviceMain {
                // Reopen a measured Library with actual live playback. Cancel between publication
                // and the next placement frame, when the physical scrollbar can accept input.
                screen.stop()
                transport.value = playing
                screen.start()
                present()
                val automatic = requests.single()
                assertTrue(automatic.active)
                dragThumb(.2f)
                assertFalse(automatic.active)
                restore(7, 23)
            }
            settle()
            runOnDeviceMain {
                assertArrayEquals(intArrayOf(7, 23), window.viewportPosition("library", ids))
                saved = snapshot(this)
                assertArrayEquals(intArrayOf(7, 23), position(saved).getIntArray("list"))
                assertNull(position(saved).getString("pending_reveal"))
                assertTrue(starts.isEmpty())
            }
        }
        withLibraryPlacement(records, saved = saved) {
            runOnDeviceMain {
                assertArrayEquals(intArrayOf(7, 23), window.viewportPosition("library", ids))
                assertEquals(-23, top(rowButton(records[6])))
                assertTrue(requests.isEmpty())
                assertTrue(starts.isEmpty())
            }
        }
    }
}
