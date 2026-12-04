# Android unit-test migration inventory

The audited worktree contained 82 files under `app/src/test/java` with a direct import beginning with `smallthingz.ui` or `androidx.compose`. These files contain 497 line-leading JUnit test annotations. Each row links the complete original suite and gives its test count. The baseline column identifies its fixture or implementation-specific assertions. The last column identifies behavior the current owners still need to exercise. Only entries explicitly marked baseline-only describe assertions specific to retired machinery. A related test or owner is a lead for verification, not a pass result.

| Original suite | Tests | Baseline dependency or assertion | Current coverage obligation |
| --- | ---: | --- | --- |
| [IncidentsPanelMotionTest](../../app/src/test/java/app/smallthingz/reverb/IncidentsPanelMotionTest.kt) | 10 | Panel offset curve and frame ownership | Open, close and cancellation must keep visible and interactive states consistent. |
| [MaterialSwitchMotionLifecycleTest](../../app/src/test/java/app/smallthingz/reverb/MaterialSwitchMotionLifecycleTest.kt) | 4 | Legacy motion sampler | Switch detach, interrupted retarget and scale. Compare ReverbSwitchSpringTest and ReverbSwitchBindingTest. |
| [NativeCaptureBufferRestorationTest](../../app/src/test/java/app/smallthingz/reverb/NativeCaptureBufferRestorationTest.kt) | 6 | Old Home fixture, reflected poll and connection plumbing | Viewed buffer and invalid wire code ported to NativeReleasedScreenOwnerStateTest. First-running-snapshot policy, bounded polling and stale callbacks still need service-driven evidence. |
| [NativeCaptureRangeHandoffTest](../../app/src/test/java/app/smallthingz/reverb/NativeCaptureRangeHandoffTest.kt) | 3 | Renderer-to-editor transition geometry | Home lease release/reacquisition and stale epoch rejection across range handoff. |
| [NativeClickKeyboardCancellationTest](../../app/src/test/java/app/smallthingz/reverb/NativeClickKeyboardCancellationTest.kt) | 1 | Old key/press interaction objects | Cancelled key-up must never activate an action. |
| [NativeDirectionalFocusTest](../../app/src/test/java/app/smallthingz/reverb/NativeDirectionalFocusTest.kt) | 5 | Beam search algorithm, scoring and tie breaks | Directional focus order with actual Android fields and controls. |
| [NativeDropdownTest](../../app/src/test/java/app/smallthingz/reverb/NativeDropdownTest.kt) | 1 | Popup view and selected-text binding | Current selection, availability and stale-action rejection in Settings choices. |
| [NativeHomeHorizontalDragTest](../../app/src/test/java/app/smallthingz/reverb/NativeHomeHorizontalDragTest.kt) | 7 | Three-pass pointer stream and slop accounting | Horizontal buffer switch respects cancellation, pointer transfer and child ownership. |
| [NativeHomeNestedPointerTest](../../app/src/test/java/app/smallthingz/reverb/NativeHomeNestedPointerTest.kt) | 5 | Nested pointer arbitration pipeline | Home tap/drag produces one destination or action; cancelled streams retire ownership. |
| [NativeIncidentsScreenOwnerTest](../../app/src/test/java/app/smallthingz/reverb/NativeIncidentsScreenOwnerTest.kt) | 5 | Retained panel motion lifecycle | Back commits once; closing must retire reads and visible interactions. |
| [NativeLabeledFieldWindowOwnershipTest](../../app/src/test/java/app/smallthingz/reverb/NativeLabeledFieldWindowOwnershipTest.kt) | 1 | Retained labeled-field window node | Reattach, focus, validation and unchanged draft across remount. |
| [NativeLibraryAutomaticWaveformTest](../../app/src/test/java/app/smallthingz/reverb/NativeLibraryAutomaticWaveformTest.kt) | 12 | Old inline waveform mounting and warm-cache probe | Verify recording identity/revision before opening a reader and suppress duplicate work. |
| [NativeLibraryControllerLifetimeTest](../../app/src/test/java/app/smallthingz/reverb/NativeLibraryControllerLifetimeTest.kt) | 9 | Old controller and inline row ownership | Deletion consent, Undo, accepted work and detached callbacks. |
| [NativeLibraryEdgeDismissTest](../../app/src/test/java/app/smallthingz/reverb/NativeLibraryEdgeDismissTest.kt) | 11 | Three-pass edge and fling ownership | Edge dismiss must not click children or steal center scrolling. |
| [NativeLibraryPlaybackStateTest](../../app/src/test/java/app/smallthingz/reverb/NativeLibraryPlaybackStateTest.kt) | 32 | Old Library row/controller fixture | Notification playback requires verified identity and a live eligible owner; deletion/Undo can defer it. |
| [NativeLibraryShareRenameTest](../../app/src/test/java/app/smallthingz/reverb/NativeLibraryShareRenameTest.kt) | 6 | Old collector/chooser fixture | Share and rename outcomes are scoped to the current recording and retained request. |
| [NativeLibraryTrimSaveOwnershipTest](../../app/src/test/java/app/smallthingz/reverb/NativeLibraryTrimSaveOwnershipTest.kt) | 3 | Inline row lock implementation | Accepted trim completion survives disposal; stale expansions cannot commit. |
| [NativeMainIncidentsMotionAdmissionTest](../../app/src/test/java/app/smallthingz/reverb/NativeMainIncidentsMotionAdmissionTest.kt) | 2 | Main panel progress and predictive return | Header actions and accessibility Back remain correctly admitted during transitions. |
| [NativeMainMinimumTouchClipTest](../../app/src/test/java/app/smallthingz/reverb/NativeMainMinimumTouchClipTest.kt) | 4 | Legacy semantic clip coordinate calculations | Touch-target expansion must respect clipping, including offscreen controls. |
| [NativeMainNavigationStateTest](../../app/src/test/java/app/smallthingz/reverb/NativeMainNavigationStateTest.kt) | 11 | Old panel flags and drag progress | Restoration, route callers, hidden owners and Back. NativeSavedStateMigrationTest covers restored flags/caller only. |
| [NativeMainPanelMotionTest](../../app/src/test/java/app/smallthingz/reverb/NativeMainPanelMotionTest.kt) | 13 | Legacy spring, slop and frame-continuity traces | Interrupted/cancelled and committed panel navigation require distinct results. |
| [NativeMainSettingsRetainedShellTest](../../app/src/test/java/app/smallthingz/reverb/NativeMainSettingsRetainedShellTest.kt) | 2 | Retained settings shell count and its disposal | Back during hydration and screen owner retirement. |
| [NativeMaterialButtonViewTest](../../app/src/test/java/app/smallthingz/reverb/NativeMaterialButtonViewTest.kt) | 3 | Old button metrics and view implementation | Input and accessibility obey availability, clipping and terminal teardown. |
| [NativeOnboardingPagerTest](../../app/src/test/java/app/smallthingz/reverb/NativeOnboardingPagerTest.kt) | 18 | Pager measure, rounding, offset and physical geometry | Restored page and step, focus/resize and end navigation. Wire page has partial coverage. |
| [NativeOnboardingRenderedRecoveryTest](../../app/src/test/java/app/smallthingz/reverb/NativeOnboardingRenderedRecoveryTest.kt) | 1 | Former rendered owner fixture | Failed load/finish can recover to Home and retire Onboarding. |
| [NativeOnboardingTouchBoundsTest](../../app/src/test/java/app/smallthingz/reverb/NativeOnboardingTouchBoundsTest.kt) | 4 | Old clipping/expansion arithmetic | Offscreen rows must not become tappable after scroll. |
| [NativePagerBringIntoViewTest](../../app/src/test/java/app/smallthingz/reverb/NativePagerBringIntoViewTest.kt) | 9 | Exact retired pager snap/overflow calculations | Baseline-only for these algorithm assertions; independently audit onboarding focus visibility. |
| [NativePagerDragChannelTest](../../app/src/test/java/app/smallthingz/reverb/NativePagerDragChannelTest.kt) | 2 | Ordering inside the retired pager drag channel | Baseline-only for channel scheduling; page change and cancel remain UX checks. |
| [NativePlainTextGeometryTest](../../app/src/test/java/app/smallthingz/reverb/NativePlainTextGeometryTest.kt) | 1 | Pinned preview pivot and operation order | Baseline-only for this old preview implementation. |
| [NativePlaybackOwnerLifetimeTest](../../app/src/test/java/app/smallthingz/reverb/NativePlaybackOwnerLifetimeTest.kt) | 2 | Old inline retained owners | Range close and revision replacement retire callbacks, frames and waveform work. |
| [NativeProgressPresetsTest](../../app/src/test/java/app/smallthingz/reverb/NativeProgressPresetsTest.kt) | 2 | Old preset measurement/accessibility leases | Progress updates, frame ownership and visible accessible progress. |
| [NativeRangeEndpointActionsTest](../../app/src/test/java/app/smallthingz/reverb/NativeRangeEndpointActionsTest.kt) | 5 | Legacy accessibility delegate and endpoint owners | Stale, detached or disabled endpoints cannot edit; focus return must admit the current action. |
| [NativeSettingsAutoStartDraftTest](../../app/src/test/java/app/smallthingz/reverb/NativeSettingsAutoStartDraftTest.kt) | 10 | Old rendered auto-start section | Draft survives recreation; permission return, Undo and Done cannot commit stale values. |
| [NativeSettingsDropdownLifecycleTest](../../app/src/test/java/app/smallthingz/reverb/NativeSettingsDropdownLifecycleTest.kt) | 1 | Popup window-lifecycle fixture | Transient focus loss must not discard a live choice. |
| [NativeSettingsForegroundCoverageTest](../../app/src/test/java/app/smallthingz/reverb/NativeSettingsForegroundCoverageTest.kt) | 7 | Legacy section layout and constructor fixtures | Foreground permissions, old activations, current notification and restart rows. |
| [NativeSettingsPublicationOwnerTest](../../app/src/test/java/app/smallthingz/reverb/NativeSettingsPublicationOwnerTest.kt) | 4 | Wheel and per-section retained owners | Child actions must follow current revision; retirement and post-commit publication. |
| [NativeSettingsRenderedRecoveryTest](../../app/src/test/java/app/smallthingz/reverb/NativeSettingsRenderedRecoveryTest.kt) | 9 | Retained shell, old pointer and accessibility tree | Back/reopen during loading, retry, stale editor and focus admission. |
| [NativeThemeMappingTest](../../app/src/test/java/app/smallthingz/reverb/NativeThemeMappingTest.kt) | 4 | Former palette implementation | Committed theme vs preview, system night transitions and launch mirror. |
| [NativeToggleRowTest](../../app/src/test/java/app/smallthingz/reverb/NativeToggleRowTest.kt) | 6 | Retained toggle view/semantics authority | Keyboard cancellation, accessible checked state and exactly-once activation. |
| [PredictiveBackMotionTest](../../app/src/test/java/app/smallthingz/reverb/PredictiveBackMotionTest.kt) | 13 | Old toolbar glyph/panel progress machinery | Cancel and commit preserve caller and interaction authority. |
| [RangeExportEditorMathTest](../../app/src/test/java/app/smallthingz/reverb/RangeExportEditorMathTest.kt) | 25 | Old shuttle/editor rendering dependencies | Export math, source closure, queue rejection and preview lifecycle need core/range coverage. |
| [RangeUiStateNotificationsTest](../../app/src/test/java/app/smallthingz/reverb/RangeUiStateNotificationsTest.kt) | 7 | Legacy storage wrapper identity, boxing and invalidation scheduler | Retained edits publish latest committed range without losing updates. |
| [ReverbGrainPolicyTest](../../app/src/test/java/app/smallthingz/reverb/ReverbGrainPolicyTest.kt) | 3 | Old palette/preset and grain propagation objects | Material appearance in light/dark controls; compare native appearance tests. |
| [ReverbLightSurfaceGrainTest](../../app/src/test/java/app/smallthingz/reverb/ReverbLightSurfaceGrainTest.kt) | 1 | Old shared recipe identities | About and confirmation surface appearance after renderer change. |
| [HomeDragInputOwnershipTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/HomeDragInputOwnershipTest.kt) | 8 | Drag return spring and key changes | Save, detach and late pointer-up retire a previously accepted Home gesture. |
| [InlineFineSeekCompactGeometryTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/InlineFineSeekCompactGeometryTest.kt) | 2 | Puck dimensions and logical gain calculation | Fine seek gesture gain in compact layouts. |
| [InlineWaveformHitTargetTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/InlineWaveformHitTargetTest.kt) | 5 | Waveform expanded hit-test tree | Endpoints are reachable while siblings keep their own hit targets. |
| [InlineWaveformPointerOwnerTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/InlineWaveformPointerOwnerTest.kt) | 10 | Legacy pointer passes and owner replacement | One terminal seek; stale owner cannot resume or commit. |
| [LibraryMenuPointerOriginTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/LibraryMenuPointerOriginTest.kt) | 2 | Old popup origin storage | Recycled rows and keyboard actions cannot inherit old pointer location. |
| [NativeCaptureControlSurfaceLayoutTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeCaptureControlSurfaceLayoutTest.kt) | 2 | Legacy row measurement and rebind | Density/RTL layout and actions across appearance change. |
| [NativeCaptureDiscardSheetTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeCaptureDiscardSheetTest.kt) | 1 | Old animated footer lifetime | Discard confirmation retires on Back; stale destructive actions must fail. |
| [NativeFeedbackVisibilityMotionTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeFeedbackVisibilityMotionTest.kt) | 6 | Legacy offset/alpha curves and exit frames | Entry replacement and removal do not replay, retain or drop the wrong feedback. |
| [NativeIncidentsSavedPositionTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeIncidentsSavedPositionTest.kt) | 4 | Old enter/leave list state object | Save-before-placement is exercised by NativeReleasedScreenOwnerStateTest. NativeIncidentViewportStateTest covers pending, shrink, backfill and retirement. NativeIncidentViewportPlacementTest exercises physical placement and reopen on device. |
| [NativeInlineWaveformMotionTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeInlineWaveformMotionTest.kt) | 7 | Earlier waveform spring and frame scheduler | Zero duration scale and stable frames, cancellation and replacement waveform. |
| [NativeLibraryAutomaticRevealSavedStateTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryAutomaticRevealSavedStateTest.kt) | 3 | Legacy row reveal and placement fixture | Automatic vs explicit reveal, cancellation and no transport replay across recreation. |
| [NativeLibraryExpansionPlacementTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryExpansionPlacementTest.kt) | 3 | Old card measurement/recycler placement | Expanded controls remain reachable; user scrolling cancels deferred reveals. |
| [NativeLibraryInfoLeaseTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryInfoLeaseTest.kt) | 3 | Old info-prefetch lease | Changed recording/locale loads once and disposal suppresses late completion. |
| [NativeLibraryInfoWheelTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryInfoWheelTest.kt) | 2 | Old backdrop wheel mapping and scratch | Dismissal must retire stale input/fling actions. |
| [NativeLibraryPredictiveBackTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryPredictiveBackTest.kt) | 34 | Old rollback frame publication | Predictive cancellation, new gesture ownership and exactly-once commit. |
| [NativeLibraryPredictiveToolbarMembershipTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryPredictiveToolbarMembershipTest.kt) | 2 | Per-frame legacy toolbar membership bookkeeping | Input membership must follow navigation/rebind; performance needs current-scene evidence. |
| [NativeLibraryProgressWorkTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryProgressWorkTest.kt) | 9 | Old catalog scan/lease counters | Playback updates must scale with the visible work and preserve row state. |
| [NativeLibraryPullRefreshTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryPullRefreshTest.kt) | 7 | Old tension/threshold/nested-scroll implementation | Refresh fires once, respects scrolling and preserves unrelated gestures. |
| [NativeLibraryRecyclerPlacementTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryRecyclerPlacementTest.kt) | 4 | Recycler insert/backfill algorithm | Keep anchor across catalog refresh, prepends, time-zone changes and reveal. |
| [NativeLibraryRowIdentityGestureTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryRowIdentityGestureTest.kt) | 3 | Old recycled row pointer owner | Same-ID replacement invalidates the old tap; same asset may keep ownership. |
| [NativeLibraryScrollIndicatorTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryScrollIndicatorTest.kt) | 5 | Legacy scrollbar thumb, viewport and pending placement | Correct scrolling, cancellation and input when contents change. |
| [NativeLibraryScrollOwnerTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeLibraryScrollOwnerTest.kt) | 3 | Old semantic animation and fling scheduler | Scaled accessibility scrolling and direct drag. |
| [NativeMainLibraryEdgeCancellationTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeMainLibraryEdgeCancellationTest.kt) | 5 | Old nested edge pointer routing | Cancelled gestures cannot dismiss; nonowner pointers do not commit navigation. |
| [NativeMainLibraryScrollbarGestureTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeMainLibraryScrollbarGestureTest.kt) | 4 | Old shared scrollbar/panel pointer owner | Thumb, edge and list gestures remain exclusive across Home, Library and Incidents. |
| [NativeRangeFineSeekStateTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeRangeFineSeekStateTest.kt) | 8 | Old fine-seek pointer pass and radial pickup | Tap/drag, cancellation and stale generation must not issue stray playback. |
| [NativeRangeTimelineAppearanceTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeRangeTimelineAppearanceTest.kt) | 1 | Old timeline measurements and pixel geometry | Waveform hit areas and reported times remain consistent. |
| [NativeRenameFieldMetricsTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeRenameFieldMetricsTest.kt) | 6 | Legacy field padding, intrinsic height and typography formulas | Editor accessibility, clipping, IME metadata and large-font reachability. |
| [NativeSettingsTileDeleteScrollTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeSettingsTileDeleteScrollTest.kt) | 3 | Old tile sheet layout/window | Destructive actions stay reachable and require the current focused confirmation. |
| [NativeSliderContinuousContractTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeSliderContinuousContractTest.kt) | 3 | Old continuous slider runtime | Finite range, accessible steps, pending keyboard edit and authoritative rebind. |
| [NativeSpringFineSeekStateTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/NativeSpringFineSeekStateTest.kt) | 22 | Retired fine-seek spring/accumulator implementation | Child taps, resize and cancellation must not cause unintended transport. |
| [ParagraphDrawForwardingTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/ParagraphDrawForwardingTest.kt) | 1 | Old measured paragraph draw forwarding | Baseline-only for the old forwarding call; current text clipping needs renderer evidence. |
| [PlayerTrimButtonsTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/PlayerTrimButtonsTest.kt) | 3 | Old player controls and heading geometry | Trim actions stay readable; revision and busy state revoke obsolete controls. |
| [RangeFineSeekScreenCoordinatesTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/RangeFineSeekScreenCoordinatesTest.kt) | 2 | Old coordinate transformation fixture | Physical reverse and forward gestures map to correct shuttle rates. |
| [SettingsCalibrationGestureTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/SettingsCalibrationGestureTest.kt) | 9 | Old nested gesture fixture | Tap-to-time, hold-to-finish and cancellation release calibration exactly once. |
| [SettingsControlConfigurationTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/SettingsControlConfigurationTest.kt) | 3 | Old audio row/typography binding | Localized labels, current toggle authority and rejection of stale audio choices. |
| [SettingsRetentionValueAccessibilityTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/SettingsRetentionValueAccessibilityTest.kt) | 3 | Old focused field and IME batch fixture | Selection, raw numeric input and stale batch rejection across mode changes. |
| [SettingsSelectorAppearanceTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/SettingsSelectorAppearanceTest.kt) | 6 | Old selector/gutter/paragraph object binding | Translated labels, font and palette updates across rebind. |
| [SettingsVisualAppearanceTest](../../app/src/test/java/app/smallthingz/reverb/nativeui/SettingsVisualAppearanceTest.kt) | 3 | Legacy recipes and fixed section geometry | Retained edits, reachable tile actions and responsive layout. |

## Other source sets

The same scan found two debug suites that use the exact released Parcelable class names. Their compatibility readers are production code under `src/nativeCompatibility`. The legacy file declares two JUnit classes. Schedule `LegacyReverbSavedStateTest`, `LegacyReverbSavedStateParcelTest` and `NativeSavedStateMigrationTest` explicitly.

The 18 reliability files below depend on the separate oracle/QA source set. Keep them visible in that lane. They do not supply a production-native pass by themselves.

- [InlineWaveformCancellationTest](../../app/src/testReliability/java/app/smallthingz/reverb/InlineWaveformCancellationTest.kt)
- [LegacyIncidentsPanelSnapshotTest](../../app/src/testReliability/java/app/smallthingz/reverb/LegacyIncidentsPanelSnapshotTest.kt)
- [NativeDragPointerRouterTest](../../app/src/testReliability/java/app/smallthingz/reverb/NativeDragPointerRouterTest.kt)
- [RangePointerReleaseTest](../../app/src/testReliability/java/app/smallthingz/reverb/RangePointerReleaseTest.kt)
- [CaptureSaveStatusMotionTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/CaptureSaveStatusMotionTest.kt)
- [FineSeekColorPaletteReferenceTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/FineSeekColorPaletteReferenceTest.kt)
- [HomeBufferContrastTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/HomeBufferContrastTest.kt)
- [LibraryRowMotionTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/LibraryRowMotionTest.kt)
- [NativeFloatDecayOracleParityTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/NativeFloatDecayOracleParityTest.kt)
- [NativeHomeLayoutMathTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/NativeHomeLayoutMathTest.kt)
- [NativePrimitiveOracleParityTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/NativePrimitiveOracleParityTest.kt)
- [NativeRuntimeOracleParityTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/NativeRuntimeOracleParityTest.kt)
- [NativeTextConstraintsFitParityTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/NativeTextConstraintsFitParityTest.kt)
- [ReverbAboutRepositoryColorTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/ReverbAboutRepositoryColorTest.kt)
- [ReverbButtonElevationTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/ReverbButtonElevationTest.kt)
- [ReverbPaletteTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/ReverbPaletteTest.kt)
- [ReverbParagraphStylesTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/ReverbParagraphStylesTest.kt)
- [SettingsSelectionContrastTest](../../app/src/testReliability/java/app/smallthingz/reverb/nativeui/SettingsSelectionContrastTest.kt)

## Scope and runner handoff

Reproduce the 82-file scope with `rg -l "^import (smallthingz\.ui|androidx\.compose)" app/src/test/java`. A removed import alone gives no evidence that a behavior passed. The corresponding main revision `142bae74` had 92 matching files. At audit time these ten no longer matched the import scan:

- BrandAssetsTest ([current source](../../app/src/test/java/app/smallthingz/reverb/BrandAssetsTest.kt))
- CaptureSaveFeedbackVisibilityTest ([current source](../../app/src/test/java/app/smallthingz/reverb/CaptureSaveFeedbackVisibilityTest.kt))
- CloseableOwnershipTest ([current source](../../app/src/test/java/app/smallthingz/reverb/CloseableOwnershipTest.kt))
- ExplicitPaletteHostThemeTest ([current source](../../app/src/test/java/app/smallthingz/reverb/ExplicitPaletteHostThemeTest.kt))
- FeedbackAccessibilityTimeoutTest ([current source](../../app/src/test/java/app/smallthingz/reverb/FeedbackAccessibilityTimeoutTest.kt))
- LegacyMediaStorePublishedReplayTest ([current source](../../app/src/test/java/app/smallthingz/reverb/LegacyMediaStorePublishedReplayTest.kt))
- LocalFeedbackTimeoutTest ([current source](../../app/src/test/java/app/smallthingz/reverb/LocalFeedbackTimeoutTest.kt))
- MetadataLessSafDurableCompletionTest ([current source](../../app/src/test/java/app/smallthingz/reverb/MetadataLessSafDurableCompletionTest.kt))
- RecordingPlaybackServiceCallbackBoundaryTest ([current source](../../app/src/test/java/app/smallthingz/reverb/RecordingPlaybackServiceCallbackBoundaryTest.kt))
- StartupSplashThemeResourcesTest ([current source](../../app/src/test/java/app/smallthingz/reverb/StartupSplashThemeResourcesTest.kt))

## Migration ports

- `NativeSavedStateMigrationTest` exercises both released mutable-state Parcelable wire types through registry restoration into native Home and Settings bundles, restores About through its exact dialog UUID, preserves unrelated registry state on another save, and replays a retired directory result into its original transaction after registry recreation.
- `NativeReleasedScreenOwnerStateTest` sends valid and invalid saved buffer codes through the native Home owner before recorder delivery, and carries an unplaced incident position through a second screen owner. The service, placement and gesture obligations beyond those two boundaries remain open.
- Keep `NativeScreenResultHostTest` and `NativeScreenRequestsTest` in the common runner for cross-route result ownership. The compatibility ports supplement the original assertions. This inventory changes no test source set or filter.
