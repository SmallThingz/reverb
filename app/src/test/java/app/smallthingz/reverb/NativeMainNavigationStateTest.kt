package app.smallthingz.reverb

import smallthingz.ui.reverb.ReverbMainFeedbackLayer
import smallthingz.ui.reverb.ReverbMainLayout
import smallthingz.ui.reverb.ReverbMainFeedbackPlacement
import kotlin.math.roundToInt

import org.junit.Assert.*
import org.junit.Test

class NativeMainNavigationStateTest {
    // The legacy placement object is now a test oracle, never a frame dependency.
    private fun NativeMainNavigationState.feedbackPlacement(progress: Float): ReverbMainFeedbackPlacement {
        val plan = shell(0f, progress, retain = false)
        val geometry = plan.feedbackGeometry
        return ReverbMainFeedbackPlacement(deliveryAllowed,
            ReverbMainFeedbackLayer.entries[(plan.bits.toInt() ushr 2) and 3],
            geometry ushr 13, (geometry ushr 6) and 127, geometry and 32 != 0)
    }

    @Test fun mainFeedbackMatchesPlatformInsetsAndRoundingAcrossLayerChanges() {
        val state = NativeMainNavigationState()
        for (facts in 0..2047) {
            val plan = MainShellPlan(LibraryRouter.navigate(0L, 0x4c590000, facts, 0f, 0f))
            val expected = ReverbMainLayout.feedbackPlacement(facts and 34 != 0, facts and 4 != 0,
                facts and 1 != 0, facts and 8 != 0)
            assertEquals(expected.deliveryAllowed, plan.bits and 16L != 0L)
            for (scale in floatArrayOf(.75f, 1.25f, 2.625f, 3.5f)) for (inset in intArrayOf(0, 89)) {
                val padding = ReverbMainLayout.feedbackBottomPx(expected, inset, scale)
                val side = (expected.horizontalPaddingDp * scale).roundToInt()
                val physicalPadding = state.feedbackPadding(plan, inset, scale)
                assertEquals(padding, physicalPadding.toInt())
                assertEquals(side, (physicalPadding shr 32).toInt())
                // Side insets must not shift this centered physical overlay (including RTL).
                val w = if (facts and 16 != 0) 17 else 1081
                val h = if (facts and 128 != 0) 30 else 2321
                val child = if (facts and 256 != 0) 1084 else 400
                val specs = LibraryRouter.layout(ReverbSlotLayout.MAIN_FEEDBACK, w, h, scale,
                    3, 91, 4, inset, plan.feedbackGeometry, -1, 0)
                assertEquals(Int.MIN_VALUE or (w - 2 * side).coerceAtLeast(0), (specs shr 32).toInt())
                assertEquals(Int.MIN_VALUE or (h - padding).coerceAtLeast(0), specs.toInt())
                val origin = LibraryRouter.layout(ReverbSlotLayout.MAIN_FEEDBACK, w, h, scale,
                    4, 91, 3, inset, plan.feedbackGeometry, child, 103)
                assertEquals(((w - child) * .5f).roundToInt(), (origin shr 32).toInt())
                assertEquals(h - padding - 103, origin.toInt())
            }
        }
    }

    @Test fun densityRebindCanChangeSidesWithoutChangingBottom() {
        val state = NativeMainNavigationState()
        val plan = MainShellPlan((18L shl 13) or (20L shl 6))
        val before = state.feedbackPadding(plan, 0, 324 / 160f)
        val after = state.feedbackPadding(plan, 0, 325 / 160f)
        assertEquals(41, before.toInt())
        assertEquals(41, after.toInt())
        assertEquals(36, (before shr 32).toInt())
        assertEquals(37, (after shr 32).toInt())
    }

    @Test fun restorationKeepsOnlyReleasedSaveableFields() {
        val saved = NativeMainSavedNavigation(true, 1, true, true, true)
        val state = NativeMainNavigationState(saved)
        assertEquals(saved, state.save())
        assertFalse(state.librarySelectionActive)
        assertFalse(state.libraryExpandedRecordingActive)
        assertFalse(state.libraryUndoVisible)
        assertNull(state.dragTarget)
        assertEquals(0f, state.settingsDragProgress, 0f)
    }

    @Test fun eachRevealStartsBothProgressValuesAtZeroAndUsesActualStartBand() {
        val state = NativeMainNavigationState()
        assertEquals(NativeMainPanel.SETTINGS, state.beginVerticalReveal(48f, 100f))
        state.verticalRevealDelta(30f, 100f)
        state.cancelVerticalReveal()
        assertEquals(NativeMainPanel.LIBRARY, state.beginVerticalReveal(52f, 100f))
        assertEquals(0f, state.settingsDragProgress, 0f)
        state.verticalRevealDelta(-20f, 100f)
        state.cancelVerticalReveal()
        assertNull(state.beginVerticalReveal(50f, 100f))
        assertEquals(0f, state.libraryDragProgress, 0f)
    }

    @Test fun exactCommitThresholdAndCancelPreserveReleasedNavigation() {
        val state = NativeMainNavigationState()
        state.beginVerticalReveal(0f, 100f)
        state.verticalRevealDelta(12f, 100f)
        state.endVerticalReveal()
        assertTrue(state.showSettings)
        state.closeSettings()
        state.beginVerticalReveal(100f, 100f)
        state.verticalRevealDelta(-50f, 100f)
        state.cancelVerticalReveal()
        assertFalse(state.showLibrary)
        assertEquals(0f, state.libraryTarget(), 0f)
    }

    @Test fun hiddenPanelsRetainTheirExistingOwnersAfterFirstReveal() {
        val state = NativeMainNavigationState()
        assertFalse(state.shell(0f, 0f).mountSettings)
        state.beginVerticalReveal(0f, 100f)
        assertTrue(state.shell(0f, 0f).mountSettings)
        state.cancelVerticalReveal()
        assertTrue(state.shell(0f, 0f).mountSettings)
        assertFalse(state.shell(0f, 0f).mountLibrary)
        assertTrue(state.shell(0f, .01f).mountLibrary)
        assertTrue(state.shell(0f, 0f).mountLibrary)
    }

    @Test fun selectionAndExpansionBlockOnlyParentLibraryBack() {
        val state = NativeMainNavigationState()
        state.openLibrary()
        assertTrue(state.libraryBackEnabled)
        state.librarySelectionActive = true
        assertFalse(state.libraryBackEnabled)
        assertTrue(state.libraryActive)
        state.librarySelectionActive = false
        state.libraryExpandedRecordingActive = true
        assertFalse(state.libraryBackEnabled)
        assertTrue(state.libraryActive)
    }

    @Test fun closingIncidentMotionRetainsMainGatesUntilItsActualVisibilityBoundary() {
        val state = NativeMainNavigationState()
        state.openLibrary()
        state.openIncidents()
        state.bindIncidentsOverlayVisibility(true)
        state.closeIncidents()
        assertFalse(state.libraryBackEnabled)
        assertFalse(state.libraryActive)
        state.bindIncidentsOverlayVisibility(false)
        assertTrue(state.libraryBackEnabled)
        assertTrue(state.libraryActive)
    }

    @Test fun aboutSuppressesMainBackAndDeliveryWithoutChangingSavedPanelFlags() {
        val state = NativeMainNavigationState()
        state.openSettings(1)
        state.openAbout()
        assertFalse(state.settingsBackEnabled)
        assertFalse(state.settingsPanelActive)
        assertFalse(state.feedbackPlacement(0f).deliveryAllowed)
        state.closeAbout()
        assertTrue(state.settingsBackEnabled)
        assertEquals(1, state.settingsBufferTargetCode)
    }

    @Test fun feedbackReturnsToHomePaddingImmediatelyOnSettingsClose() {
        val state = NativeMainNavigationState()
        state.openSettings()
        assertEquals(ReverbMainFeedbackPlacement(true, ReverbMainFeedbackLayer.SCREEN, 18, 20, false), state.feedbackPlacement(0f))
        state.closeSettings()
        assertEquals(ReverbMainFeedbackPlacement(true, ReverbMainFeedbackLayer.SCREEN, 18, 104, false), state.feedbackPlacement(0f))
        assertFalse(state.shell(.5f, 0f).saveFeedback)
        assertTrue(state.homeVisualizerVisible)
    }

    @Test fun undoDeliveryGateUsesLibraryFlagButLibraryExitStillKeepsPanelPaddingAndZ() {
        val state = NativeMainNavigationState()
        state.openLibrary()
        state.libraryUndoVisible = true
        assertFalse(state.feedbackPlacement(1f).deliveryAllowed)
        state.closeLibrary()
        assertEquals(ReverbMainFeedbackPlacement(true, ReverbMainFeedbackLayer.LIBRARY, 18, 20, true), state.feedbackPlacement(.5f))
        assertEquals(ReverbMainFeedbackPlacement(true, ReverbMainFeedbackLayer.SCREEN, 18, 104, false), state.feedbackPlacement(0f))
    }

    @Test fun shellLayerOrderRetainsEveryPresentLayerAcrossOverlayStates() {
        fun order(settings: String?, library: String?, toolbar: String?, visible: Boolean,
                  layer: ReverbMainFeedbackLayer) = ReverbMainLayout.drawOrder(
            settings, "home", "feedback", library, toolbar, "incidents", visible, layer,
        )
        assertEquals(listOf("home", "feedback", "incidents"),
            order(null, null, null, false, ReverbMainFeedbackLayer.SCREEN))
        assertEquals(listOf("library", "settings", "home", "feedback", "incidents"),
            order("settings", "library", null, false, ReverbMainFeedbackLayer.SCREEN))
        assertEquals(listOf("settings", "home", "library", "toolbar", "feedback", "incidents"),
            order("settings", "library", "toolbar", true, ReverbMainFeedbackLayer.LIBRARY))
        assertEquals(listOf("settings", "home", "library", "toolbar", "incidents", "feedback"),
            order("settings", "library", "toolbar", true, ReverbMainFeedbackLayer.INCIDENTS))
    }

    @Test fun libraryHeaderNavigationClosesLibraryWithoutResettingUnrelatedFlags() {
        val state = NativeMainNavigationState()
        state.openLibrary()
        state.openSettingsFromLibrary()
        assertFalse(state.showLibrary)
        assertTrue(state.showSettings)
        assertEquals(-1, state.settingsBufferTargetCode)
        state.closeSettings()
        state.openLibrary()
        state.openIncidentsFromLibrary()
        assertFalse(state.showLibrary)
        assertTrue(state.showIncidents)
    }

    @Test fun notificationDuringDragClosesOtherPanelsButKeepsIncidentExitAndSelectionGates() {
        val state = NativeMainNavigationState(NativeMainSavedNavigation(true, Int.MIN_VALUE, true, true, false))
        assertEquals(Int.MIN_VALUE, state.settingsBufferTargetCode)
        state.librarySelectionActive = true
        state.libraryUndoVisible = true
        state.beginVerticalReveal(88f, 100f)
        state.openSavedRecordingLibrary()
        assertEquals(NativeMainSavedNavigation(showLibrary = true), state.save())
        assertNull(state.dragTarget)
        assertFalse(state.libraryActive)
        assertTrue(state.feedbackPlacement(0f).deliveryAllowed)
        state.bindIncidentsOverlayVisibility(false)
        assertTrue(state.libraryActive)
        assertFalse(state.feedbackPlacement(0f).deliveryAllowed)
        assertFalse(state.libraryBackEnabled)
        state.librarySelectionActive = false
        assertTrue(state.libraryBackEnabled)
        state.openSettings(Int.MAX_VALUE)
        state.openIncidentsFromLibrary()
        assertEquals(Int.MAX_VALUE, state.settingsBufferTargetCode)
        assertTrue(state.incidentsBackEnabled)
    }

    @Test fun measuringAPreviewDoesNotLeaseItsPanelAndRetainedAdmissionNeverLeaksIntoHitOrder() {
        val state = NativeMainNavigationState()
        assertTrue(state.shell(.2f, 0f, retain = false).mountSettings)
        assertFalse(state.shell(0f, 0f).mountSettings)
        state.openLibrary()
        val open = state.shell(0f, 1f, hasLibrary = true)
        assertTrue(open.toolbarInput)
        val modal = state.shell(0f, 1f, hasLibrary = true, modal = true, backdrop = true)
        assertFalse(modal.toolbarInput)
        val dismissed = state.shell(0f, 1f, hasLibrary = true, backdrop = true)
        assertEquals(modal.paint, dismissed.paint)
        assertEquals(open.input, dismissed.input)
        assertTrue(dismissed.toolbarInput)
        state.closeLibrary()
        val closing = state.shell(0f, .2f, hasLibrary = true)
        assertTrue(closing.home)
        assertFalse(closing.saveFeedback)
        assertFalse(closing.toolbarInput)
        state.openLibrary()
        assertEquals(open, state.shell(0f, .2f, hasLibrary = true))
        state.closeLibrary()
        val home = state.shell(0f, 0f, hasLibrary = true)
        assertTrue(home.saveFeedback)
        assertTrue(home.mountLibrary)
        assertFalse(NativeMainNavigationState(state.save()).shell(0f, 0f).mountLibrary)
    }
}
