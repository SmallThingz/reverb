package app.smallthingz.reverb

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSourceFocusEntryTest {
    @Test fun restoreWaitsForTheReadyRouteAndEnabledField() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(item = field.copy(enabled = false), ready = false)
        runOnDeviceMain {
            assertFalse(editor.isEnabled)
            assertFalse(editor.isFocused)
            assertTrue(button.requestFocus())
        }
        present(item = field.copy(enabled = false))
        runOnDeviceMain {
            assertTrue(button.isFocused)
            assertFalse(editor.isEnabled)
            assertFalse(editor.isFocused)
        }
        present()
        runOnDeviceMain {
            assertTrue(editor.isFocused)
            assertEquals(1, editor.selectionStart)
            assertEquals(4, editor.selectionEnd)
            assertTrue(actions.isEmpty())
        }
    }

    @Test fun loadingPageCannotConsumeSelectionBeforeTheDefinitiveDraftArrives() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(item = field.copy(value = "loading"), ready = false)
        runOnDeviceMain { assertTrue(button.requestFocus()) }
        present()
        runOnDeviceMain {
            assertTrue(editor.isFocused)
            assertEquals(1, editor.selectionStart)
            assertEquals(4, editor.selectionEnd)
        }
    }

    @Test fun newRouteCannotInheritSelectionEvenWithIdenticalFieldKeyAndDraft() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(route = "onboarding")
        runOnDeviceMain {
            assertEquals(editor.selectionStart, editor.selectionEnd)
            assertTrue(button.requestFocus())
            assertTrue(editor.requestFocus())
            assertTrue(actions.isEmpty())
        }
    }

    @Test fun focusCallbackReplacingTheLiveEditableKeepsItsSelection() = SourceFocusWindowFixture().exercise {
        for (replace in listOf(false, true)) {
            runOnDeviceMain {
                assertEquals("draft", editor.text.toString())
                assertTrue(editor.requestFocus())
                editor.setSelection(1, 4)
            }
            restart()
            present(ready = false)
            lateinit var root: android.view.View
            var gains = 0
            val listener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, next ->
                if (next is android.widget.EditText && next.tag == field.id) {
                    gains++
                    if (replace) {
                        val original = next.text
                        next.setText("")
                        assertNotSame(original, next.text)
                        next.setSelection(0)
                    }
                }
            }
            runOnDeviceMain {
                assertTrue(button.requestFocus())
                assertFalse(editor.isFocused)
                root = button.rootView
                root.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
            }
            try {
                present()
                runOnDeviceMain {
                    assertEquals(1, gains)
                    assertTrue(editor.isFocused)
                    assertEquals(if (replace) "" else "draft", editor.text.toString())
                    assertEquals(if (replace) 0 else 1, editor.selectionStart)
                    assertEquals(if (replace) 0 else 4, editor.selectionEnd)
                }
            } finally {
                runOnDeviceMain { root.viewTreeObserver.removeOnGlobalFocusChangeListener(listener) }
            }
        }
    }

    @Test fun acceptedRestoreCannotInstallItsRangeAfterFocusTransfers() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(ready = false)
        var gains = 0
        lateinit var recipient: android.widget.EditText
        lateinit var winner: android.widget.Button
        lateinit var root: android.view.View
        val listener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, next ->
            if (next === recipient) {
                gains++
                assertEquals(1, gains)
                assertTrue(recipient.isFocused)
                assertEquals("draft", recipient.text.toString())
                assertTrue(winner.requestFocus())
                assertSame(winner, root.findFocus())
                recipient.setSelection(2)
            }
        }
        runOnDeviceMain {
            recipient = editor
            winner = button
            root = winner.rootView
            assertTrue(winner.requestFocus())
            assertFalse(recipient.isFocused)
            root.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
        }
        try {
            present() // The fixture drains the main queue after real Window presentation.
            runOnDeviceMain {
                assertEquals(1, gains)
                assertSame(recipient, editor)
                assertSame(winner, root.findFocus())
                assertFalse(editor.isFocused)
                assertEquals("draft", editor.text.toString())
                assertFalse(editor.selectionStart == 1 && editor.selectionEnd == 4)
                assertTrue(actions.isEmpty())
            }
        } finally {
            runOnDeviceMain { root.viewTreeObserver.removeOnGlobalFocusChangeListener(listener) }
        }
    }

    @Test fun nestedReadyPageRestoresVerifiedRangeToItsNewPhysicalField() = SourceFocusWindowFixture().exercise {
        runOnDeviceMain {
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(ready = false)
        val target = field.copy(id = "replacement.name")
        val finalTarget = field.copy(id = "latest.name")
        val finalGain = java.util.concurrent.CountDownLatch(1)
        lateinit var middle: android.widget.EditText
        val other = field.copy(editorRestoreKey = "different-entry")
        lateinit var first: android.widget.EditText
        lateinit var root: android.view.View
        var publications = 0
        val listener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, gained ->
            if (gained === first && publications == 0) {
                publications++
                assertEquals(field.value, first.text.toString())
                // Keep the old slot occupied; only the additional physical editor now
                // carries the verified key. No fixture idle wait inside focus dispatch.
                window.present("settings", NativePage("Page", listOf(
                    NativeItem("continue", "Continue"), other, target), editorsReady = true))
            } else if (publications == 1 && gained is android.widget.EditText && gained.tag == target.id) {
                publications++
                middle = gained
                assertNotSame(first, middle)
                assertEquals(field.value, middle.text.toString())
                window.present("settings", NativePage("Page", listOf(
                    NativeItem("continue", "Continue"), other,
                    target.copy(editorRestoreKey = "retired-middle"), finalTarget), editorsReady = true))
            } else if (publications == 2 && gained is android.widget.EditText && gained.tag == finalTarget.id) {
                finalGain.countDown()
            }
        }
        runOnDeviceMain {
            first = editor
            root = first.rootView
            assertTrue(button.requestFocus())
            assertFalse(first.isFocused)
            root.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
        }
        try {
            present() // One outside ready publication; drains the main queue once.
            // Wait off main for real focus delivery. The subsequent main-thread check
            // cannot run until that synchronous focus/selection restore has unwound.
            assertTrue("latest physical editor never gained focus",
                finalGain.await(5, java.util.concurrent.TimeUnit.SECONDS))
            runOnDeviceMain {
                assertEquals(2, publications)
                val live = requireNotNull(root.findViewWithTag<android.widget.EditText>(finalTarget.id))
                assertNotSame(first, live)
                assertNotSame(middle, live)
                assertTrue(live.isAttachedToWindow)
                assertSame(live, root.findFocus())
                assertEquals(field.value, live.text.toString())
                assertEquals(1, live.selectionStart)
                assertEquals(4, live.selectionEnd)
            }
        } finally {
            runOnDeviceMain { root.viewTreeObserver.removeOnGlobalFocusChangeListener(listener) }
        }
    }

    private fun SourceFocusWindowFixture.readyBehindCover() {
        runOnDeviceMain {
            assertFalse(field.editorRestoreKey.isNullOrEmpty())
            assertEquals(field.value, editor.text.toString())
            assertTrue(editor.requestFocus())
            editor.setSelection(1, 4)
        }
        restart()
        present(ready = false)
        runOnDeviceMain {
            assertTrue(button.requestFocus())
            editor.setSelection(2)
            window.setControlsSuppressed(true)
        }
        present()
        runOnDeviceMain {
            assertTrue(editor.hasWindowFocus()) // cover, not loss of activity-window focus
            assertTrue(button.isFocused)
            assertFalse(editor.isFocused)
            assertEquals(2, editor.selectionStart)
            assertEquals(2, editor.selectionEnd)
        }
    }

    private fun SourceFocusWindowFixture.uncover() {
        runOnDeviceMain { window.setControlsSuppressed(false) }
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    @Test fun uncoverRestoresCurrentVerifiedRangeWithoutAnotherPublicationOrReplay() =
        SourceFocusWindowFixture().exercise {
            readyBehindCover()
            lateinit var waiting: android.widget.EditText
            runOnDeviceMain { waiting = editor }
            uncover()
            runOnDeviceMain {
                assertSame(waiting, editor)
                assertTrue(editor.isFocused)
                assertEquals(1, editor.selectionStart)
                assertEquals(4, editor.selectionEnd)
                editor.setSelection(3)
                window.setControlsSuppressed(true)
            }
            uncover()
            runOnDeviceMain {
                assertEquals(3, editor.selectionStart)
                assertEquals(3, editor.selectionEnd)
                assertTrue(actions.isEmpty())
            }
        }

    @Test fun uncoverKeepsAnIndependentlyFocusedEditorsLiveSelection() =
        SourceFocusWindowFixture().exercise {
            readyBehindCover()
            lateinit var live: android.widget.EditText
            runOnDeviceMain {
                live = editor
                assertTrue(live.requestFocus())
                live.setSelection(4, 2)
                assertSame(live, live.rootView.findFocus())
            }
            uncover() // No new page publication is needed or supplied.
            runOnDeviceMain {
                assertSame(live, editor)
                assertSame(live, live.rootView.findFocus())
                assertEquals(4, live.selectionStart)
                assertEquals(2, live.selectionEnd)
                assertTrue(actions.isEmpty())
            }
            restart()
            present()
            runOnDeviceMain {
                assertNotSame(live, editor)
                assertFalse(live.isAttachedToWindow)
                assertTrue(editor.isFocused)
                assertEquals(4, editor.selectionStart)
                assertEquals(2, editor.selectionEnd)
                assertTrue(actions.isEmpty())
            }
        }

    @Test fun stopWhileCoveredRetainsOnlyTheMatchingVerifiedFieldAndDraft() =
        SourceFocusWindowFixture().exercise {
            for (resumed in listOf(field, field.copy(editorRestoreKey = "other-entry"),
                    field.copy(value = "other"))) {
                present() // seed the same verified entry anew for each independent mismatch
                readyBehindCover()
                lateinit var old: android.widget.EditText
                runOnDeviceMain { old = editor }
                restart() // stop while ready, covered, still window-focused, with the button focused
                present(item = resumed, ready = false)
                runOnDeviceMain {
                    assertNotSame(old, editor)
                    assertFalse(old.isAttachedToWindow)
                    assertEquals(resumed.value, editor.text.toString())
                    assertTrue(button.requestFocus())
                    editor.setSelection(2)
                }
                present(item = resumed)
                runOnDeviceMain {
                    assertTrue(button.isFocused)
                    assertFalse(editor.isFocused)
                    assertFalse(editor.selectionStart == 1 && editor.selectionEnd == 4)
                }
                uncover()
                runOnDeviceMain {
                    if (resumed === field) {
                        assertTrue(editor.isFocused)
                        assertEquals(1, editor.selectionStart)
                        assertEquals(4, editor.selectionEnd)
                    } else {
                        assertTrue(button.isFocused)
                        assertFalse(editor.isFocused)
                        assertEquals(resumed.value, editor.text.toString())
                        assertFalse(editor.selectionStart == 1 && editor.selectionEnd == 4)
                    }
                    assertTrue(actions.isEmpty())
                }
            }
        }
}
