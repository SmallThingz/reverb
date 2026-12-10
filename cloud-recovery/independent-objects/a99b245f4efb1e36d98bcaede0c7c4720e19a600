# Library edge dismissal and predictive Back host tests

The inventory records 11 edge cases and 34 predictive Back cases in commit `55e14998c2a63c77add8e2495c0de49ecc4b88bd`. Each table follows the original declaration order. The original sources are available with `git show <commit>:<path>`. The tables map source assertions. Common-runner results are recorded separately.

## NativeLibraryEdgeDismissTest

Original and current path: `app/src/test/java/app/smallthingz/reverb/NativeLibraryEdgeDismissTest.kt`. Original blob: `885665ca55c44a40445cda5b611086e3d4734e98`.

Android dispatch supplies child DOWN, CANCEL and UP events. List offset, click delivery, dismissal count and route history expose their effects. The retired renderer's INITIAL/MAIN/FINAL pass notifications and consumed bits are specific to its dispatch machinery. Revoking admission during a pending stream and canceling the owned Android pointer cover the terminal ownership cases.

| Pinned case | Current host case |
| --- | --- |
| `reservedEdgeTapsClickButUpwardAndDownwardDragsCancelDescendantClicks` | `reservedEdgeTapReachesChildButBothDragDirectionsCancelIt` |
| `reservedEdgesBeatIdleAndFlingingChildOnTheActualThreePassTree` | `inclusiveEdgesReserveTheStreamEvenDuringFling` |
| `centerStillInterruptsFlingAndScrollsWithoutEdgeStopOrDismissal` | `centerCanInterruptAFlingAndContinueScrolling` |
| `edgeReservationSurvivesReversalCenterCrossingAndReplacementUntilAllUp` | `replacementInCenterInheritsDistanceWithoutHandingTheDragToScroll` |
| `cancellationAndShortReleaseClearReservationWithoutDismissOrLateChildPickup` | `cancelledDragAndShortReleaseDoNotLeakIntoNextCenterStream` |
| `edgeDismissCountsPostSlopOnlyAndCommitsOnlyOnNormalRelease` | `postSlopThresholdCommitsOnlyOnNormalRelease` |
| `centerAndInsufficientDragNeverDismiss` | `centerCanInterruptAFlingAndContinueScrolling`, `postSlopThresholdCommitsOnlyOnNormalRelease` |
| `consumedFinalBeforeSlopRetiresUntilAllPointersUp` | `lossOfBackAdmissionAtReleaseKeepsLibraryAndCancelsChild`, `focusLossBeforeSlopCannotDismissAfterFocusReturns` |
| `upwardRejectedCrossingResetsSlopAndReversalSubtractsAcceptedDistance` | `reversingAnAcceptedPullSubtractsDistance` |
| `replacementPointerRetainsDistanceButConsumedTerminalDoesNotCommit` | `canceledTerminalOfReplacementCannotCommit` |
| `sourceAndroidSecondaryMouseDownIsAdmittedAndCancellationNeverCommits` | `secondaryMouseDragIsReservedAndCancelDoesNotCommit` |

## NativeLibraryPredictiveBackTest

Original and current path: `app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryPredictiveBackTest.kt`. Original blob: `2b63a9b83cdad1c5f97a114341d6814b949051ce`.

The Activity registers the lifecycle-bound AndroidX callback. NativeScreenMotion tracks the visible fraction of the Library page (1 fully open, 0 closed) and settles with ValueAnimator. The tests drive publication, gesture replacement, animator identity and fractions, route history, accessibility, zero duration scale and lifecycle retirement. The old immediate/queued coroutine combinations, request counts and the inactive controller's last raw sample belong to the pinned clock implementation. The Activity accepts a route pop before the closing animation starts. A late cancellation must preserve that single accepted pop. During a gesture before acceptance, cancellation must preserve the Library route.

| Pinned case | Current host case |
| --- | --- |
| `cancelledGestureClearsActiveWithoutRequestingRollbackFrames` | `cancelAtEitherEndpointOrBeforeFirstFrameKeepsLibrary`, `zeroScalePreservesInteractivePoseAndSnapsOnlyOnRelease` |
| `duplicateCancelAndLateProgressDoNotRepublishOrRequestRollback` | `smoothCancellationOwnsOneAnimatorDespiteLateCancelAndProgress`, `cancelAtEitherEndpointOrBeforeFirstFrameKeepsLibrary` |
| `replacementGestureOwnsStateAfterPriorCancellation` | `replacementBeforeCleanupCannotBeClearedByTheOldAnimator` |
| `ordinaryBackAfterCancellationCommitsOnce` | `ordinaryBackDuringRollbackCommitsOnceFromReleasedPose`, `cancelledReplacementBeforeAnyProgressRestoresLibraryAndCanCommitFreshBack` |
| `disableAfterCancellationResetsWithoutCommitting` | `lifecycleRetirementDuringTrackingOrRollbackRevokesFramesAndLateCallbacks`, `activityAdmitsOnlyLibraryOverHomeAndRetiresOpenStreamsOnStop` |
| `disposalAfterCancellationPublishesNoLaterFramesOrCommit` | `lifecycleRetirementDuringTrackingOrRollbackRevokesFramesAndLateCallbacks`, `terminalPublicationMayRetireItsWindowWithoutLeavingFramesOrCommitting` |
| `cancellationAtEitherEndpointNeverCommits` | `cancelAtEitherEndpointOrBeforeFirstFrameKeepsLibrary` |
| `rapidReplacementBeforeCancellationCleanupKeepsItsOwnerAndChannel` | `replacementBeforeCleanupCannotBeClearedByTheOldAnimator` |
| `cancellationBeforeFirstBodyEntryStillPublishesTerminalCleanup` | `cancelAtEitherEndpointOrBeforeFirstFrameKeepsLibrary`, `terminalPublicationMayRetireItsWindowWithoutLeavingFramesOrCommitting` |
| `replacementCancelledBeforeBodyEntryCannotLeaveTheOldPoseActive` | `cancelledReplacementBeforeAnyProgressRestoresLibraryAndCanCommitFreshBack` |
| `cancellationBeforeBodyEntryCanPublishAReentrantReplacement` | `terminalPublicationCanReentrantlyStartANewGesture` |
| `cancellationCleanupCanSynchronouslyStartAReplacement` | `terminalPublicationCanReentrantlyStartANewGesture` |
| `cancellationCleanupCanSynchronouslyDisableItsCallback` | `terminalPublicationMayRetireItsWindowWithoutLeavingFramesOrCommitting`, `activityAdmitsOnlyLibraryOverHomeAndRetiresOpenStreamsOnStop` |
| `cancellationCleanupCanSynchronouslyCloseItsOwner` | `terminalPublicationMayRetireItsWindowWithoutLeavingFramesOrCommitting` |
| `cancellationWhileCommitWaitsForAFrameCannotPublishTerminalOrBack` | `acceptedCloseIgnoresCancellationAndCanRetireInsideItsTerminalPublication` |
| `initialFrameCanSynchronouslyReplaceItsGesture` | `initialPublicationCanReplaceOrRetireTheGestureSynchronously` |
| `freshOrdinaryBackDoesNotCloseOrDemoteItsReentrantReplacement` | `releaseOfAReplacedOpeningDoesNotCommitItsRetiredOwner`, `acceptedCloseIgnoresCancellationAndCanRetireInsideItsTerminalPublication` |
| `initialFrameCanSynchronouslyCloseItsOwner` | `initialPublicationCanReplaceOrRetireTheGestureSynchronously` |
| `commitCanSynchronouslyStartAReplacementWithoutOldFinallyClearingIt` | `releaseOfAReplacedOpeningDoesNotCommitItsRetiredOwner`, `terminalPublicationCanReentrantlyStartANewGesture` |
| `commitCanSynchronouslyDisableItsCallbackAndRetainCompletion` | `acceptedCloseIgnoresCancellationAndCanRetireInsideItsTerminalPublication` |
| `smoothCancellationKeepsReleasedPoseAndSettlesTheSameProgress` | `smoothCancellationOwnsOneAnimatorDespiteLateCancelAndProgress` |
| `smoothDuplicateCancelAndLateProgressKeepTheOriginalSettle` | `smoothCancellationOwnsOneAnimatorDespiteLateCancelAndProgress` |
| `smoothCancellationCannotRetireANewerGesture` | `restartSamplesTheReleasedPoseAndMapsBothSidesOfRawAnchor`, `replacementBeforeCleanupCannotBeClearedByTheOldAnimator` |
| `ordinaryBackReversesSmoothCancellationFromItsActualPose` | `ordinaryBackDuringRollbackCommitsOnceFromReleasedPose` |
| `smoothCancellationRevokesACommitAlreadyWaitingForFrames` | `acceptedCloseIgnoresCancellationAndCanRetireInsideItsTerminalPublication` |
| `smoothCancellationStopsOnDisableAndDisposal` | `lifecycleRetirementDuringTrackingOrRollbackRevokesFramesAndLateCallbacks`, `terminalPublicationMayRetireItsWindowWithoutLeavingFramesOrCommitting` |
| `zeroScaleSmoothCancellationReachesItsFinalPose` | `zeroScalePreservesInteractivePoseAndSnapsOnlyOnRelease` |
| `restartedPredictiveGestureHoldsMidCancelPoseThenMapsAndReverses` | `restartSamplesTheReleasedPoseAndMapsBothSidesOfRawAnchor` |
| `restartedGestureUsesItsNonzeroRawStartAsAnchorInBothDirections` | `restartSamplesTheReleasedPoseAndMapsBothSidesOfRawAnchor` |
| `repeatedCancellationRestartOwnsOnlyItsNewestPoseAndCleanup` | `repeatedCancelAndRestartAtRawEndpointsLeaveOnlyTheNewestOwner` |
| `restartedGestureAtRawEndpointRemainsFiniteAndCommitFinishes` | `repeatedCancelAndRestartAtRawEndpointsLeaveOnlyTheNewestOwner` |
| `zeroScaleRestartPreservesDirectGestureAndCommitsOnce` | `zeroScalePreservesInteractivePoseAndSnapsOnlyOnRelease` |
| `disabledSmoothChildRetiresOpenStreamBeforeLateTerminal` | `lifecycleRetirementDuringTrackingOrRollbackRevokesFramesAndLateCallbacks`, `activityAdmitsOnlyLibraryOverHomeAndRetiresOpenStreamsOnStop` |
| `smoothReturnTerminalDoesNotKeepRequestingIdleFrames` | `cancelAtEitherEndpointOrBeforeFirstFrameKeepsLibrary`, `terminalPublicationMayRetireItsWindowWithoutLeavingFramesOrCommitting` |
