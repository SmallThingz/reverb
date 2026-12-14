# Runtime capture settings oracle

On Linux with a JDK (JAVA_HOME), Kotlin CLI and the pinned local Rust toolchain, run
`scripts/capture-settings/check.sh` from a checkout with history through 6c59241.
The script compiles both actual Kotlin service apply methods against trace-only Android
and store seams. It compares exits, sample failure, live intent reads, sealing, release,
restart, publication, resume, target/full handling and notification order. Fixtures
include a reentrant stop or intent revocation during sample failure, teardown or lost
authority at retention resolution, and injected exceptions at each observed effect.
Separate checks exhaust lifetime flags, format changes and retention alignment boundaries.

Input effects are decided before reading listening authority. The continuation decision
runs only after resolving retention and observing current store ownership. Combining those
calls would require speculative reads across reentrant operations. Lifetime decisions
use the 128-byte prefix of a Rust table with fresh flags, never cached service state.
Five 8-byte rows encode foreground block and retry transitions; only the service
owns the current word.
No input sample or visualizer callback participates in this policy.

This tests the Linux host DSO, not Android scheduling, permissions, device input,
foreground service delivery or actual storage recovery.
