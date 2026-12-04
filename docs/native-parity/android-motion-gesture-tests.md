# Native Android motion and gesture test migration

Original cases are pinned at Git commit `55e14998c2a63c77add8e2495c0de49ecc4b88bd`. Each table follows the original declaration order. To read any original suite, run `git show 55e14998c2a63c77add8e2495c0de49ecc4b88bd:<path>` using its path below. The mappings identify source coverage. Execution results belong to the common build receipt.

## NativeMainPanelMotionTest

`app/src/test/java/app/smallthingz/reverb/NativeMainPanelMotionTest.kt`
Original Git blob `4331409b2b8e9e37d5894d45996f3cb3e011269e`.

The current host uses Android ValueAnimator. The old immediate/queued coroutine matrix, frame queue sizes and job identities remain in the pinned suite. The Android cases drive the actual animator fraction and check settlement, reversal, cancellation, endpoints and release of animator ownership. The raw starting Back fraction must be forwarded by MainActivity. The repeated-Back case exercises the closing guard used at the dispatcher boundary.

| Pinned case | Native Android case |
| --- | --- |
| `homeRevealTakesOverOrdinaryCloseAtSlopWithPhysicalDeltaAndRelease` | `closeTakeoverSamplesAtSlopAndRetainsThePhysicalDelta` |
| `cancelledPartialRevealCanBeRedraggedReversedAndCancelledFromItsCurrentPose` | `canceledPartialPullCanBeRetakenReversedAndCanceled` |
| `fullyClosedRevealKeepsZeroDefaultAndClearsPriorBackCompletion` | `fullyClosedPullStartsAtZeroBeforeAndAfterCompletedBack` |
| `admittedBackDuringOpeningPreservesTheActualLibraryAndSettingsPose` | `predictiveBackTakesOpeningPoseAndDisownsOldAnimator` |
| `ordinaryAndroidBackDuringOpeningStartsAtTheHeldPoseAndCommitsOnce` | `ordinaryBackDuringOpeningClosesOnceAtHeldPose` |
| `repeatedOrdinaryBackRetargetsItsInFlightCommitWithoutOpeningAgain` | `repeatedRoutePopHasOnlyOneCommitAndNoNewAnimation` |
| `fullyOpenPanelAlsoAnchorsANonzeroInitialRawEvent` | `fullyOpenBackAnchorsNonzeroInitialEvent` |
| `nonzeroRawStartAnchorsTheActualOpeningPose` | `openingBackAnchorsNonzeroRawEventAndCanReverseBelowStart` |
| `cancellationSettlesWithoutResurrectingTheInterruptedOpening` | `libraryCancelCannotResurrectInterruptedOpening` |
| `settingsCancellationHandsItsHeldPoseBackToOrdinaryMotion` | `settingsCancelReturnsFromItsHeldPose` |
| `cancellationBeforeGestureBodyEntryReleasesTheOrdinaryPoseOwner` | `cancelBeforeFirstProgressReleasesGestureOwnership` |
| `routeCloseRevokesWaitingBackAndReopenRetargetsFromTheActualPose` | `routeCloseRevokesPredictiveUpdatesAndReopenRetargetsClosingPose` |
| `zeroScaleAfterTakeoverReachesTheOwnedEndpointWithoutQueuedResurrection` | `zeroScaleAfterTakeoverSnapsBothEndpoints` |

## NativeMainIncidentsMotionAdmissionTest

`app/src/test/java/app/smallthingz/reverb/NativeMainIncidentsMotionAdmissionTest.kt`
Original Git blob `f1e22d4d6f491c84f5ebf7f61a6a1235073fdd87`.

The current cases feed Android touch events through NativeScreenMotion and call the real NativeIncidentsScreen selection, delete and sheet handlers. A replacement history store records accepted mutations. The incident entry host exposes accessibility Back while its descendants are blocked. The old toolbar child positions, private panel nodes and canceled coroutine jobs belong to the pinned fixture.

| Pinned case | Native Android case |
| --- | --- |
| `predictiveCancelKeepsHeaderEffectsBlockedThroughReturnAndRestoresDeletion` | `predictiveCancelBlocksEffectsUntilReturnThenRestoresRealDeletionAndConfirmation` |
| `entryAndExitBlockHeaderEffectsWhileAccessibleBackCanClose` | `accessibleBackClosesEntryWhileOtherHeaderEffectsStayBlockedDuringExit` |

## NativeHomeHorizontalDragTest

`app/src/test/java/app/smallthingz/reverb/NativeHomeHorizontalDragTest.kt`
Original Git blob `8aabe073b815791194691d7a5fe86c497e4ccfd0`.

NativeMeasuredBlob publishes absolute seek fractions and release endpoints. The old source emitted consumed physical deltas after horizontal slop, admitted secondary mouse input with mouse-specific slop, and transferred a lifted controlling finger. The current blob requires primary mouse input and cancels on secondary contact. The corresponding cases below exercise those native semantics. Pointer-pass consumption and restart callbacks remain pinned. The different mouse and multi-contact outcomes are behavioral differences, not evidence of equivalent behavior.

| Pinned case | Native Android case |
| --- | --- |
| `consumedDownStillStartsAndFirstDeltaExcludesOnlyHorizontalSlop` | `acceptedDownWaitsForSlopAndReleasesOnceAtPhysicalEndpoints` |
| `secondaryMouseDownUsesAndroidAwaitFirstDownAdmission` | `secondaryMouseIsRejectedWhilePrimaryCanCommit` |
| `finalPassConsumptionLosesGestureWithoutDraggablePickup` | `canceledSlopCandidateCannotPickUpUntilFreshDown` |
| `slopPointerHandoffPreservesAccumulatedDistance` | `replacementFingerBeforeSlopCannotSwitchBuffer` |
| `dragHandoffIgnoresConsumedLiftBeforeCheckingNextPointersMovement` | `replacementFingerDuringDragCannotInheritRelease` |
| `consumedStationaryFrameDoesNotCancelUntilAnAwaitedHorizontalMoveOrFinalUp` | `stationaryFrameRetainsDragAndCanceledTerminalUpCannotCommit` |
| `keyRestartDoesNotInventCancelButActualCanceledStreamDoes` | `ownerRetirementAndPlatformCancelSuppressLateUp` |

## NativeHomeNestedPointerTest

`app/src/test/java/app/smallthingz/reverb/NativeHomeNestedPointerTest.kt`
Original Git blob `99c340ee76dc0c491dfa63b22d3886882406750b`.

Android sends ACTION_CANCEL to the child on parent takeover. The current host excludes the blob hit rectangle, so a vertical pull beginning on the blob cannot navigate. The old vertical-over-blob case is retained at the pin. The current tests cover takeover of an eligible child, equal-axis blob arbitration, tap delivery, real cancellation and retirement before late UP.

| Pinned case | Native Android case |
| --- | --- |
| `verticalRevealCancelsBlobClickAndHorizontalSlopInFinal` | `acceptedVerticalRevealCancelsChildOnceAndCommitsOnePanel` |
| `horizontalChildWinsWhenBothAxesCrossSlopInSameMainPass` | `diagonalBlobDragAndVerticalBlobStreamNeverBecomePanelGestures` |
| `childButtonTapSurvivesConsumedDownAndDoesNotRevealEitherPanel` | `buttonTapSurvivesParentObservationExactlyOnce` |
| `actualStreamCancellationCancelsOneActiveParentDrag` | `canceledParentStreamCannotCommitOrClick` |
| `pointerInputKeyReplacementDoesNotInventDragCancellationCallback` | `retirementAfterClaimCannotProduceASecondChildCancelOrCommit` |

## NativeMainLibraryEdgeCancellationTest

`app/src/test/java/app/smallthingz/reverb/nativeui/NativeMainLibraryEdgeCancellationTest.kt`
Original Git blob `f8f529426a27c812726f7e3a53002867f48f83a1`.

The tests send the original five owner/nonowner lift and cancellation sequences through NativeLibraryPanelViewport with noncontiguous Android pointer IDs. They check navigation, list offset, independent toolbar activation and a fresh gesture after cancellation. An additional case checks center scrolling and physical scrollbar ownership. The former fixture’s view-tree lookup, coordinate transforms and Kotlin pointer masks remain at the pin.

| Pinned case | Native Android case |
| --- | --- |
| `canceledEdgePointerUpKeepsLibraryAndOutsideToolbarPointer` | `canceledEdgePointerUpKeepsLibraryAndOutsideToolbarPointer` |
| `ordinaryEdgePointerUpDismissesWithOutsidePointer` | `ordinaryEdgePointerUpDismissesWithOutsidePointer` |
| `canceledOutsidePointerLeavesEdgeOwnerAbleToDismiss` | `canceledOutsidePointerLeavesEdgeOwnerAbleToDismiss` |
| `canceledNonOwnerBodyPointerLeavesEdgeOwnerAbleToDismiss` | `canceledNonOwnerBodyPointerLeavesEdgeOwnerAbleToDismiss` |
| `canceledEdgeOwnerCannotTransferDismissToRemainingBodyPointer` | `canceledEdgeOwnerCannotTransferDismissToRemainingBodyPointer` |
| Additional native case | `centerScrollAndPhysicalThumbRemainOwnedByCatalog` |

### IncidentsPanelMotionTest

Baseline source blob at bde0eb48 is `9da5da4540ce30a685d45697660dc4cddf628607`. Each row follows the same navigation checkpoints through the native compositor.

| Baseline method | Native method |
|---|---|
| `overlayLifetime_retainsThePartialPanelUntilTheClosedBoundary` | `overlayLifetime_retainsPartialFramesUntilClosed` |
| `closedEndpoint_hasNoVisibleRemainderBeforeRemoval` | `closedEndpoint_hasNoVisibleRemainder` |
| `openEndpoint_coversTheViewportWithoutOffset` | `openEndpoint_coversEveryPixel` |
| `revealAndReverse_traverseTheFullViewportContinuously` | `revealAndReverse_traverseFullWidth` |
| `cancelledReverse_returnsFromCurrentPositionToFullyOpen` | `cancelledReverse_returnsToOpen` |
| `committedReverse_staysOffscreenWhenNavigationDropsThePanel` | `committedReverse_staysOffscreen` |
| `backDuringOpening_startsAtTheActualPoseAndStopsForwardMotion` | `backDuringOpening_stopsForwardClock` |
| `cancelledBackDuringOpening_resumesFromCapturedPoseWithoutJump` | `cancelledBackDuringOpening_resumesWithoutJump` |
| `newBackDuringCancelledReturn_ownsTheCurrentPose` | `newBackDuringCancelledReturn_ownsVisibleFrame` |
| `disabledBack_resumesClosingFromTheVisiblePose` | `revokedPreview_continuesAcceptedClose` |

### PredictiveBackMotionTest

Baseline source blob at bde0eb48 is `02140d633d0722023d9e2dfa6a90a2d3ee721107`. Each row follows the same navigation checkpoints through the native compositor.

The first eight baseline methods also specify an independently drawn toolbar glyph. Its exact fractions are retained in the pinned source. The native renderer moves that toolbar with the page. Accepted Back publishes Home immediately and guards input until the remaining visual travel completes.

| Baseline method | Native method |
|---|---|
| `libraryToolbar_backBeforeTheFirstOpeningFrameKeepsTheHomeEndpointThroughCancellation` | `backBeforeFirstLibraryFrame_cancelsFromHome` |
| `libraryToolbar_partialOpeningHandsItsBackGlyphToPredictiveMotionWithoutASwap` | `partialOpening_predictiveReversalThenCancel` |
| `libraryToolbar_partialOpeningAcceptedCloseReopenAndPreviewShareTheHeldGlyph` | `partialAcceptedClose_reopenAndPreviewKeepPose` |
| `libraryToolbar_previewCleanupDoesNotResetAnIntermediateGlyph` | `previewCleanup_keepsIntermediateFrame` |
| `libraryToolbar_acceptedOrdinaryCloseMorphsToHomeAndRetiresItsLatch` | `ordinaryClose_retiresAtHome` |
| `libraryToolbar_interruptedCloseReopensAlongTheSameMorph` | `interruptedClose_reopensFromHeldFrame` |
| `libraryToolbar_initialAndCancelledOpeningNeverStartACloseMorph` | `cancelledOpening_remainsAtHomeBeforeAcceptedOpen` |
| `libraryToolbar_predictiveReversalAndCancellationKeepTheirExistingProgress` | `predictiveReversal_cancelsAtOpenAndCommitsAtHome` |
| `committedRelease_continuesToTerminalBeforeLogicalBack` | `committedRelease_guardsRouteUntilTerminal` |
| `commitContinuationDuration_scalesWithRemainingDistanceAndClamps` | `continuationDuration_scalesAndClamps` |
| `retainedPanel_newForwardMotionClearsCompletedDismissal` | `forwardMotion_clearsCompletedDismissal` |
| `retainedPanel_predictiveCommitNeverFallsBackToOpenSettledState` | `committedDismissal_neverFallsBackToOpen` |
| `retainedPanel_commitMarkerDoesNotSuppressAVisibleReopen` | `completedDismissal_admitsVisibleReopen` |
