package app.smallthingz.reverb

import smallthingz.ui.reverb.ReverbMainFeedbackLayer
import smallthingz.ui.reverb.ReverbMainLayout

import org.junit.Assert.*
import org.junit.Test

class NativeMainNavigationStateTest {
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
        assertFalse(state.surfaces(0f, 0f).mountSettings)
        state.beginVerticalReveal(0f, 100f)
        assertTrue(state.surfaces(0f, 0f).mountSettings)
        state.cancelVerticalReveal()
        assertTrue(state.surfaces(0f, 0f).mountSettings)
        assertFalse(state.surfaces(0f, 0f).mountLibrary)
        assertTrue(state.surfaces(0f, .01f).mountLibrary)
        assertTrue(state.surfaces(0f, 0f).mountLibrary)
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
        assertEquals(NativeMainFeedbackPlacement(true, ReverbMainFeedbackLayer.SCREEN, 18, 20, false), state.feedbackPlacement(0f))
        state.closeSettings()
        assertEquals(NativeMainFeedbackPlacement(true, ReverbMainFeedbackLayer.SCREEN, 18, 104, false), state.feedbackPlacement(0f))
        assertFalse(state.surfaces(.5f, 0f).saveFeedback)
        assertTrue(state.homeVisualizerVisible)
    }

    @Test fun undoDeliveryGateUsesLibraryFlagButLibraryExitStillKeepsPanelPaddingAndZ() {
        val state = NativeMainNavigationState()
        state.openLibrary()
        state.libraryUndoVisible = true
        assertFalse(state.feedbackPlacement(1f).deliveryAllowed)
        state.closeLibrary()
        assertEquals(NativeMainFeedbackPlacement(true, ReverbMainFeedbackLayer.LIBRARY, 18, 20, true), state.feedbackPlacement(.5f))
        assertEquals(NativeMainFeedbackPlacement(true, ReverbMainFeedbackLayer.SCREEN, 18, 104, false), state.feedbackPlacement(0f))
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
}
