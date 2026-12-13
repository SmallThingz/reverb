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

`library_pending(facts)` projects the prefix ahead of the date headers.
Bits 0–6: pending rows, finished rows, recovery loaded, recovery failed,
catalog failed, failed job, interactive. Result bits 0–4: inline Retry,
inline catalog error, recovering, recovery error, current Retry allowed.
Use only synthetic status values. This is not recovery or retry execution.

`library_progress(previous, sample, facts)` selects the pending fill and
row work. Bits 0–4: failed, new owner, unchanged metadata, same formatting,
same group edges. Use zero for an unknown sample. The result's high word
is a raw f32 target; low bits 0–3 mean rebind, reset, retarget, show spinner.
The browser supplies mock values, not real file or recording state.

`recording_menu(facts)` accepts the flags in `recording_menu`. The low two
bits give hide, await layout, show/rebind, or replace, respectively. For the
last two, read six 5-bit slots starting at bit 2. The low three bits of each
slot are a label/glyph/action token: 1 rename, 2 info, 3 share, 4 trim,
5 delete, 6 multi-select. The other two bits are enabled and destructive.
Use synthetic demo rows only. Neither function can invoke recording actions.

`settings_actions(facts)` reuses the six low Settings chrome bits, with bit 6
for a pending directory selection. The low three result bits choose leave,
reset hint, close editor, cancel measurement, or confirm/Undo (0–4). Bits
3–6 report commit blocked, dirty submit, owner preflight, and clean loading
Back. The host must additionally check live tokens, focus and restoration.

`settings_picker(word)` uses bits 0–3 for active panel, outstanding launcher,
retired request and non-null result, plus an event shifted by four: restore,
open, close, begin, retire, callback without/with value, take before/after
hydration (0–8). Keep only low four bits of the result. Bits 4–8 mean
admit callback, selection pending, launch, store, consume. No URI enters Wasm.

`settings_reconcile(facts)` expects initial presentation (0), changes to owner,
active, ready, saving, edit, calibration revision, audio input, directory and
hydrated (1–9), current active/ready, old and new dirty, current hydrated
(10–14). Bits 0–6 reset confirmation, cancel measurement, clear measurement,
release focus, refresh path, clear errors and update Move availability.

`settings_sections(facts)` uses bits 0–12: interaction ready, saving, auto-start
loaded/enabled/pending/unavailable, restart access missing, FLAC, 16-bit PCM,
battery restricted, notifications blocked, movable files, commit blocked.
Output bits 0–3 enable editors, warn about FLAC, enable and check auto-start.
Bits 4–5 select summary, unavailable, pending or missing access. Bits 6–7
show background warnings and enable Move. No platform actions run.

`settings_chrome(facts)` accepts synthetic dirty, saving, calibrating, tile open,
pending duration, pending permission, editors enabled, loading toolbar Back,
active, hydration blocked (bits 0–9). Result bits 0–3: Undo instead of Back,
Done enabled, navigation enabled, intercept system Back. Keep the host callbacks
local to the demo. This is not save authorization.

`onboarding_chrome(facts)` is read-only. Use demo booleans (bits 0–11 as
in `../src/onboarding.rs`); do not request browser permissions. Bits 12–13 and
14–15 are settled and target page (0–2). Bits 16–17 pin a predictive Back
source page + 1, or 0 for no preview. Bits 18–22: finishing, closed, window
ready, Back motion, scrolling. The result gives the page and footer page in
bits 0–1 and 2–3, Continue highlight and Back enabled in bits 4 and 5, and
the interactive page + 1 in bits 6–7 (0 means no page). No permission events,
Android callbacks, microphone or device access are exposed.

`touch_axis(start, end, extent, minimum, outside)` clips one accessibility
axis against its parent in layer coordinates. Pass 1 for outside if either
axis lies wholly beyond the parent. Result: f32 start/end, high word first.

`onboarding_page(facts)` uses bits 0–1 for the page and 2–11 for reset,
controls enabled, interactive, compression available, compression selected,
silence editor enabled, appearance changed, compression changed, silence
changed and progress-only. Output bits 0–7: bind appearance, compression,
silence, refresh audio accessibility, cancel input, enable compression,
enable silence and accept input on the settled page.

`tile_section(count, limit, facts)` and `tile_editor(seconds, maximum, facts)`
share bits 0–3: interaction ready, resumed, idle, duration editing allowed.
Use -1 for an unloaded count or maximum. Section bits 4–7: active, current
revision, editor open, load failed. Result bits 0–5: retry enabled, rows
enabled, show creation, creation enabled, loading, prompt to apply changes.
Section bits 8–23 optionally supply eight two-bit observations in slot order:
absent, added, not added, unknown. Bits 24–31 mark matching revisions. Result
bits 8–15 show pin actions, bits 16–23 use Add rather than Setup. A mismatched
revision always shows Setup for a present slot. These are not action approvals.
For the editor, bits 4–8: interactive (not exiting), capacity fresh, pending
gesture, message present, shortened duration confirmation. Shift the quantized
wheel maximum left 9. Result bits 0–8: controls enabled, show wheel, enable
wheel, enable Save, enable Cancel, loading, unavailable, reduce duration,
Save anyway. Use synthetic values only; neither function creates a tile.

`layout(slot, width, height, density, left, top, right, bottom, reserved, childWidth, childHeight)`
is the same two-pass physical-pixel geometry Android uses. Supply safe insets
and use a negative child width to measure. Split the returned i64 into high
(width) and low (height) words; their top two bits indicate fixed (01) or
maximum (10) extent. Supply the measured size to get signed x and y instead.
Slot numbers 0–11: full, range editor, save cue, spinner, first-run feedback,
onboarding page, footer, library header, library body, refresh, undo and Main feedback.
Use the measured footer height as reserved for page and footer placement;
use the header height for library body measurement and placement. For Main
feedback pass `main_layers(facts) & 0x3ffe0` as reserved and the navigation
inset as bottom; child width -2 queries side/bottom padding instead, -1
measures. Pass zero for other reservations. Native text and paint stay with the rendering host.

`drag(event, state, flags, a, b)` is a pure calculation, not an event listener.
For an edge stream, start with event 0 (x, viewport width); supply that i64
to event 1 for the initial Main pass and subsequent Y deltas. Flags 0–3:
already consumed, lifted, replacement, missing. Use slop as b, or dismissal
distance on release. Low three state bits are idle, outside, slop, dragging,
waiting for all contacts; bits 4–7 request a final consumption check,
consumption, pointer transfer or dismissal. Event 2 takes the threshold in
flags and the held distance and delta in a/b; high/low words give raw float
bits for total distance and visible offset. Event 3 re-anchors predictive
Back with the raw float bits of progress in flags and held/anchor in a/b.

Event 4 retargets a panel given its last accepted goal, visible/dragging/
committed/Back-owned/running flags and drag/presented fractions in a/b.
The high word gives the target; low bit selects snap. Bits 1–2 request
retain, retire, coalesce or replace. Event 5 takes enabled, panel, animated
cancel, cancelling, active, nonzero, predictive channel and committed flags.
Bit pairs 0–1 and 4–5 choose start and press origins (fresh, held, panel,
finish channel). Bits 2–3 cancel, ignore or settle. Bit 6 retires on disable.
Event 6 holds Settings/Library fractions in the high/low words. Flags 0–2
select Settings, Library or initial pose sampling; a/b give delta and height.

Event 7 owns interrupted Incidents progress. Pass the previous state, the
sub-event in flags and settled/Back fractions in a/b. Bind (0–3: requested
open and Back-enabled bits), start (4), commit (5), finish (6), abort (7)
return state with captured pose in the high word. Bits 0–3 are open, enabled,
active and committed; 4–6 request reset, revoke or retarget. Read-only 8
returns the painted fraction in the high word and overlay/header admission
in bits 0 and 1. Never feed a read-only result back as state.

`activity(facts)` uses bits 0–9: onboarding, loaded page, denied, restart
invitation, mounted main, mounted pager, shown pager, attached, unchanged
environment and mounted feedback. Low bits 0–1 return Main, loading,
onboarding or retained page. Bits 2–4 show denial, restart or entrance fade.

`main_navigate(state, event, target, a, b)` accepts a packed i64 returned by
its previous call. Restore (0) reads saved Settings, Library, Incidents and
About bits 0–3 plus the signed Settings target. Toggle those flags by sending
a positive (enable) or negative (disable) flag value. Other flags: 16 incident
motion, 32 selection, 64 expansion, 128 undo. Composite events 1001–1003:
saved recording, Library to Settings or Incidents. Events 1004–1006: begin
reveal (Y, height), end (Settings, Library progress), or cancel.

`main_surfaces(state, facts)` takes that navigation state and bits 0–3 for
inline modal, positive Settings and Library reveals and both settled at zero.
Carry forward only bits 8–9 (mounted Settings and Library) from prior output.
Result bits 0–3 admit Home, Settings, Library and toolbar input; bits 4–7
mark Settings, Library, About and Incidents visually shown. Bit 10 permits
save feedback. Revealed but uncommitted destinations do not take focus.

`main_layers(facts)` projects the retained shell, not continuous motion. Bits
0–10 are Settings shown, Library shown, incidents overlay, feedback permitted,
selection active, positive Library reveal, predictive Back preview, Settings
retained, Library retained, inline modal, and backdrop still painted.
Result bits 0–1: mount toolbar, Library above Home. Bits 2–3: feedback layer
(screen, library, incidents); bits 4–5: delivery allowed, include navigation
bottom inset. Bits 6–12 and 13–17: bottom and side padding in dp. Decode six
3-bit slots each at bits 18 and 36 for paint and input order (back to front).
Tokens: 0 end, 1 Settings, 2 Home, 3 feedback, 4 Library, 5 toolbar, 6 incidents.

`seek(op, duration, start, end, value, aux)` accepts synthetic waveform state
in milliseconds. Add 0 (playhead), 1 (start), or 2 (end) to the operation:
0 absolute trim, 4 relative step, 8 cursor (value plus aux), 12 choose handle
(value = pointer, aux = threshold), 16 preview position, 20 limits, 24 exact
accessible endpoint (value = raw f32 seconds, result = raw f64 milliseconds),
28 pointer move (value/aux = raw f32 x/width). Read paired bounds high word
first. A playhead move returns the cursor instead. No playback is available.

Seek operation 32 (plus target) projects a fractional millisecond sample.
Supply the previous sample as raw f64 high and low words instead of start
and end, or NaN after a reset/target/duration change. The last two words
are current milliseconds and f32 delta seconds. Only commit the returned
f64 bits on input, not when previewing pending movement.

Range editor seek operations 36 (move), 40 (resize), 44 (repair a collapsed
selection) and 48 (limits) accept target 0 for start or 1 for end. All five
inputs are raw f32 seconds: duration, start, end, request, minimum gap. Result
words are f32 start and end. Invalid limits return -1. They never export files.

`player_chrome(facts)` uses sample UI state, never actual audio. Bits 0–12:
prepared, trim mode, saving, released, visible, resumed, scrubbing, shuttle,
Back preview, trim starting, playing, ordinary preparing, ordinary scrub
available. Bits 0–2 of the result enable trim controls, active display and
preparing indicator. Bits 3–4 select no clock, trim clock or ordinary clock.
Bits 5–7 set seek readiness, fine-seek enablement and the playing indicator.

`player_binding(facts)` extends that projection with error presence (bit 13),
target (bits 14–15: playhead, start, end) and bits 16–18 from the previous
result, initially zero for each recording revision. The low byte is unchanged.
Bits 8–10 identify the pointer tree; bits 11–12 retain the interaction key (0),
switch to the selected trim target (1) or use playhead plus prepared state (2).
Apply these instructions only when the low 16 input bits change.

`player_source(facts)` accepts synthetic matched, prepared, playing, requested,
trim, dragging, visible, resumed, waveform authorized, deferred, owned and
started flags (bits 0–11). Bits 0–5 select ready, offer pause, preparing,
adopt position, observe position and admit waveform. No file or timer APIs.

`player_controls(facts)` uses the same low bits, with visibility including
live row ownership, plus bits 13 and 14 for trim request and pending start.
Result bits 0–5 permit ordinary and trim playback, shuttle, arming the
expansion, retiring it and consuming an initial start, respectively. This
is an input model only. Use mock state, never an actual recording.

`curve_controls(previous, hz, next, db)` takes neighbouring frequencies (0
at an endpoint). Low bits 0–5: previous, next, lower Hz, higher Hz, raise
cutoff, lower cutoff. The 16-bit fields at 16 and 32 give inclusive Hz limits.
`curve_drag(x, y, dx, dy, slop, left, top, width, height)` takes the original
point centre and travel since DOWN. Use negative slop once crossed. A result
of -1 means below threshold; otherwise read a normalized log-axis position
(raw f32 high word) and signed dB cutoff (low word). Use synthetic points,
not microphone data.

`retention_amount(size, value)` converts already parsed numeric MiB or
decimal minutes to bytes or seconds. Invalid minutes return -1. Reject
invalid or negative MiB in the host before conversion.
`retention_form(facts, rate, frameBytes, firstTime, loopTime, firstBytes, loopBytes)`
presents validation for synthetic fields. A negative time is invalid.
Flags 0–4: size mode, newly selected FLAC, PCM16, invalid first size, invalid
loop size. If result bit 4 is set, a real platform must check codec support
first. The low nibble is silent rejection (0), FLAC format warning (1),
invalid first/loop time (2/3), invalid first/loop size (4/5), both disabled
in time/size mode (6/7), or valid input (8). No settings are saved.

`home_snapshot(connection, current, generation, latest, facts)` takes four
synthetic i64 sequence numbers and flags (bits 0–9): resolved, once enabled,
full, loop enabled, established baseline, page chosen, previously listening,
listening, active, changed buffer. Returns -1 for a stale sample; otherwise
bits 1–3 are normalized flags, 4 means follow active, 5 means initial default.
Input bits 10/11 indicate export/attached receipt. Bits 12–13 are empty,
saving, locked, saved (0–3). Result bits 6–7 keep, discover, check for
lock or clear; bit 8 shows busy. No actual recording is supplied.
`home_clock(facts)` takes live owner, resumed, attached view, connected service
and fresh connection. Result zero parks both UI timers. Otherwise the low
two 10-bit fields give normal and active-clear milliseconds, bit 20 requests
an immediate refresh. No browser timer is required.
`home_poses()` packs two-bit poses (ready, recording, filled, disabled) indexed
by enabled, active recording, one-shot and full in bits 0–3 respectively.
`home_surface(facts)` takes range, saving range, visible, changed slot, mounted
Home, same state, same environment, alive, attached, blob mounted, connected.
It returns range Back, entering, freeze source bounds, unchanged Home and
visualization eligibility in bits 0–4. The mounted observer supplies effective
visibility at bit 2, connected at bit 10, then resumed, focused and registered
at bits 11–13. Result bits 5 and 6 request register or release on edges only.
Use mock data only; no capture APIs.

`library_delta(changes)` takes change bits 0–12: first publication, catalog,
selection IDs, blocked IDs, selection mode, active, info, rename, expansion,
owner identity, trim, waveform proof and playing. Result bits 0–2: rediff
catalog, touch all visible rows, advance binding revision. Bits 3–9 mark
selection, blocked, expanded, trim, info, rename and playing IDs to refresh.

`library_reopen(facts)` takes synthetic active, playing, matching source,
generation and intent, existing expansion, rename, info, menu, selection,
trim, same catalog and completed refresh bits, in that order. Returns wait
(0), cancel (1), inspect provisional rows (2), inspect final rows (3).
This can only restore a row, never initiate playback.

`library_host(facts)` takes previous active, active, replaced host input,
changed environment, changed insets, unpublished input, transient presentation
and pending reveal bits. Zero retains the tree untouched; result bits 0–4
cancel a reveal, reset scroll on open, reconcile, retheme and remeasure.

`library_lookup(counts)` takes catalog size and lookup owners in the high
and low 16 bits, each capped at 65535. Results 0–2 choose a direct scan,
sparse or full index. IDs and deletion authority never cross this boundary.

`library_publication(facts)` takes catalog and job loaded, catalog and job
failed, trash permitted, consent check, prompt, automatic player open,
waveform proof. Bits 0–3 return ready, failed, trash and waveform enabled.

`library_undo(word)` models the notice only. Bits 0–1: idle, open,
foreground, background; bit 2: exact revision match (pending rows for
handoff); bits 3–4: checking, left during check. Event above bit 4:
extend, deadline, Undo, handoff, settled receipt, empty scan, finished
foreground. Result -1 rejects; otherwise the next phase. Publish the
settled phase only after successful synchronous reconciliation.

`library_binding(facts)` takes Info shown/here, rename shown/here, open
player, blocked, fresh waveform proof, active and trim requested. Output bits
0–7: Info, rename, hidden by modal, expanded, enabled, waveform permitted,
preview on attachment, trim requested. This is UI state, not a playback API.
For a mounted holder, set bit 9. Bits 10–15 then report a format-preserving
refresh, unchanged binding revision, unchanged playing state, same recording
object, same row key and existing expansion lease. Pass the previous low
result byte in bits 16–23. Output bits 8–12: skip, reuse formatted text,
retire holder, verify same-key asset, replace expansion role. Failed asset
verification retires the holder instead of replacing just its expansion.

`incident(event, facts, value)` takes synthetic codes only. Event 0 uses
kind 1–3 (shutdown, error, observation) and bits 2–7 for pending recovery,
policy silencing, live observation, known session, tombstone and capacity.
Value is elapsed milliseconds or -1. Low 54 bits return seconds; bits 54–56,
57–58, 59–60 and 61–62 select summary, duration, identity and row admission.
Event 1 uses current status (0 loading, 1 ready, 2 unavailable), empty bit 2,
and update in bits 3–4 (read, start, fail, succeed). Output status is followed
by mutation, empty-state and replace-history bits. Event 2 projects the next
retry delay, in milliseconds. No actual storage, mutation or timer is exposed.
