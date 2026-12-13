# Library chrome fixture

Build here with `cargo build --frozen --target wasm32-unknown-unknown --release`
after installing the Rust target. The only dependency is the same `reverb-ui`
crate as Android. No files, Android runtime, recording engine, network or DOM
are required. This is a render model, not a second implementation of widgets.

`library_chrome(selected_count, facts) -> i32` is pure. Inputs are the public
flags in `library_chrome` in `../src/lib.rs`. Keep the caller's count for the
localized `recordings_selected` plural. Decode the low two bits as the list,
loading, failed (`recordings_refresh_failed` + `library_retry`) or empty pose.
Bits 2 and 3 give normal bar visibility at rest and during a positive predictive
Back preview, respectively. Bits 4–8 are selection, incidents alert, inline
Back, selection Back and Undo. Animate locally; do not recompute on each frame.

Selection slots start at bits 10, 15 and 20. Each 5-bit slot contains a
two-bit glyph/label/action token (1 close/`clear_selection`, 2 share/`share_recording`,
3 delete/`delete_recording`), followed by enabled, destructive tone and grouped
surface bits. Use the demo's local mock callbacks only. The model never performs
an action. Android retains its XML locale resources, widget geometry and input owners.
