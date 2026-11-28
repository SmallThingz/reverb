# Spring source attribution

The original native spring adaptation follows Reverb v0.1.2, commit
`3e16f8ddb78dca15df4b436d34d330801ce83ffd`, and AndroidX animation 1.11.2.
`PROVENANCE.json` retains source-archive hashes, individual upstream entry hashes
and released Reverb source hashes. Upstream sources retain their Apache-2.0
license.

The released Settings uses are `SettingsScreen.kt:1995–2007` (switch Float,
Color and Dp values), `2229–2233` (segment colors), and `2411` (dropdown color).
These use the default `animateFloatAsState`, `animateDpAsState` and
`animateColorAsState` spring specifications. The provenance records the original
adaptation; it is not a current dependency declaration or runtime qualification.
