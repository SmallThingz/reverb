# Settings audio dropdown source contract

The original adaptation follows Reverb v0.1.2, commit
`3e16f8ddb78dca15df4b436d34d330801ce83ffd`, `SettingsScreen.kt:2397–2486`.
Upstream references are the Google Maven source artifacts
`androidx.compose.material3:material3-android:1.4.0`,
`androidx.compose.ui:ui-android:1.11.2` and
`androidx.compose.animation:animation-core-android:1.11.2`.
Source-derived files retain their Apache-2.0 attribution.

| Source | Contract |
| --- | --- |
| AndroidMenu.android.kt:40–89 | Popup lifetime follows current OR target expanded state. Initial-entry cancellation and completed exit preserve their distinct transition lifetimes. |
| Menu.kt:359–415,419–520 | FastSpatial(.9,1400) scale .8→1 and FastEffects(1,3800) alpha 0→1; released 18dp surface, raised color, 0dp tonal elevation, 3dp shadow, 8dp vertical padding and inner scrolling. |
| SettingsScreen.kt:2397–2486 | labelLarge; selected ink and decorative primary check; 16dp horizontal/8dp vertical padding, 48dp minimum height, 112–280dp width and 12dp item clip. |
| MenuPosition.kt | Ordered horizontal start/end/window and vertical below/above/center/window candidates; 48dp margin, separately rounded bias alignment and overlap-based transform origin. |
| AndroidPopup.android.kt:603–1139 | Focusable application sub-panel, WATCH_OUTSIDE_TOUCH, inherited SECURE, 8dp shadow allocation, anchor-window coordinates, visible-frame measurement, outside dismissal and Back/Escape handling. |
| Transition.kt:1035–1108,1176–1194,1381–1387,1458–1489,1559–1579 | Shared clock, Double division/roundToLong duration scaling, retained Float velocity and delayed-child interruption. |

Popup presentation owns expansion and per-choice scroll state. Durable validation,
raw drafts and commit barriers remain with Settings' typed owners. Scroll state
survives close/reopen; removing a conditional choice drops that choice's saved
state. Selection invokes the current callback before dismissal, preserving exception
ordering.

Lifecycle, store and saved-state owners inherit from the anchor. Pointer hit tests
follow the surface and scroll clips. Explicit close releases window, pointer, frame
and font ownership while preserving primary and suppressed cleanup failures.
Reattachment rebinds callbacks; hover still reaches accessibility handling, and
activation keys remain controller-owned. Idle frame callbacks avoid unchanged
position queries; layout/inset changes remain explicit positioning inputs.
