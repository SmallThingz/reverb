# Library shell source and ownership

The original adaptation follows Reverb v0.1.2, commit
`3e16f8ddb78dca15df4b436d34d330801ce83ffd`, principally `FilesScreen.kt`,
`AppTopBar.kt` and `AppFeedback.kt`. `SHELL-SOURCE.json` retains their hashes and
the upstream Material3 1.4.0 source/archive pins. AndroidX-derived spinner behavior
retains its copyright headers and Apache-2.0 license in `../incidents/APACHE-2.0.txt`.
These records describe the original adaptation, not current build or test results.

`ReverbLibraryToolbarView` receives selection, busy state, callbacks and predictive
Back progress from its owner. It owns neither selection nor Back registration and
adds no status-bar padding. Its normal branch uses `ReverbAppTopBarView`; current
geometry comes from the shared `ReverbLibraryLayout` and toolbar components.
Historical 66dp measurements are not the current geometry contract.

Status presentation preserves the populated list while refreshing. Loading, error
and empty branches use the screen's existing frame clock, scope and input owners.
Undo presentation retains the controller's notice lifetime and intercepts only its
own bounds; callback guards and accepted recording mutations remain controller-owned.

Rebind palette changes and retain window-owned typography and input resources.
Click leaves preserve accessibility hover delivery, rebind callbacks after
reattachment and route activation keys through their input controller. Controller-
declined repeated or unmatched activation keys must not fall through to a second
platform click. Direct clipped shape hits take precedence over expanded near hits.
