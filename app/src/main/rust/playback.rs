//! Saved-file playback intent and the shared, latest-only MediaPlayer seek queue.
//! Per owner: flags, generation, intent revision, queued ms, epoch, position, duration.
//! The main looper owns transport transitions. No VM object or FD is retained.
use crate::jni::{Env, Object};

const ACTIVE: i64 = 1;
const PLAY: i64 = 2;
const PENDING: i64 = 4;
const RESUME: i64 = 8;
const QUEUED: i64 = 16;
const NO_SEEK: i64 = i64::MAX; // all signed Int positions are representable

const PREPARED: i64 = 32;
const PLAYING: i64 = 64;
const EXTERNAL: i64 = 128;
const QUIET: i64 = 256;
const READY: i64 = 512;
const ADVANCING: i64 = 1024;
const TICK_QUEUED: i64 = 2048;
const TICK_RUNNING: i64 = 4096;
const SESSION_SHIFT: u32 = 13;

// Only actionable effects cross back to the platform. All transitions are
// synchronous: no clock, callback, descriptor or delayed closure lives here.
const IGNORE: i64 = 0;
const PUBLISH: i64 = 1;
const RESTORE: i64 = 2;
const SEEK: i64 = 3;
const RESUME_NOW: i64 = 4;
const PAUSE: i64 = 5;
const HOLD: i64 = 6;
const REWIND: i64 = 7;
const START: i64 = 8;
const RETAIN: i64 = 9;
const REARM: i64 = 10;
const FAIL: i64 = 11;
const STOP: i64 = 12;
const POST_TICK: i64 = 13;
const REMOVE_TICK: i64 = 14;

const fn quiet_start(flags: i64) -> bool {
    flags & (PLAY | PREPARED | PENDING | EXTERNAL | QUIET) == (PLAY | PREPARED | QUIET)
}

const fn pause_effects(facts: usize) -> u8 {
    let media = facts & 3 == 3; // playing and prepared
    (media as u8) | (((media && facts & 4 == 0) as u8) << 1) | (((facts & 8 != 0) as u8) << 2)
}

const fn seek_effects(facts: usize) -> u8 {
    let prepared = facts & 2 != 0;
    ((prepared && facts & 4 != 0) as u8) | ((prepared as u8) << 1) | (((facts & 1 == 0) as u8) << 2)
}

const fn plan_flags(facts: usize) -> i64 {
    (if facts & 1 != 0 { PLAY } else { 0 })
        | (if facts & 2 != 0 { PREPARED } else { 0 })
        | (if facts & 4 != 0 { PENDING } else { 0 })
        | (if facts & 8 != 0 { EXTERNAL } else { 0 })
        | (if facts & 16 != 0 { QUIET } else { 0 })
}

const fn control_plans() -> [u8; 60] {
    let mut plans = [0; 60];
    let mut i = 0;
    while i < 32 {
        if i < 16 { plans[i] = pause_effects(i); }
        if i < 8 { plans[16 + i] = seek_effects(i); }
        plans[24 + i] = quiet_start(plan_flags(i)) as u8;
        i += 1;
    }
    plans[56] = 0; // stale denial: there is nothing to release
    plans[57] = 1; // stale grant: release exactly that request
    plans[58] = 2; // current denial: release and pause that transport
    plans[59] = 3; // exact current grant
    plans
}

#[export_name = "Java_app_smallthingz_reverb_PlaybackWire_controlPlans"]
unsafe extern "system" fn platform_control_plans(env: Env, _: Object) -> Object {
    const PLAN: [u8; 60] = control_plans();
    let j = &**env;
    let result = (j.new_byte_array)(env, PLAN.len() as i32);
    if !result.is_null() {
        (j.set_byte_region)(env, result, 0, PLAN.len() as i32, PLAN.as_ptr().cast());
    }
    result
}

#[test]
fn controls_keep_the_platform_effect_order_and_consume_only_live_quiet() {
    let table = control_plans();
    for (i, masks) in table[..16].iter().enumerate() {
        let should_pause = i & 3 == 3;
        assert_eq!(masks & 1 != 0, should_pause);
        assert_eq!(masks & 2 != 0, should_pause && i & 4 == 0);
        assert_eq!(masks & 4 != 0, i & 8 != 0);
    }
    for (i, masks) in table[16..24].iter().enumerate() {
        assert_eq!(masks & 1 != 0, i & 6 == 6);
        assert_eq!(masks & 2 != 0, i & 2 != 0);
        assert_eq!(masks & 4 != 0, i & 1 == 0);
    }
    assert_eq!(&table[56..], &[0, 1, 2, 3]);
    for (i, allow) in table[24..56].iter().enumerate() {
        let mut playback = [plan_flags(i), 17, 28, 0, 8, 9, 10];
        let original = playback;
        assert_eq!(*allow != 0, i == 19);
        assert_eq!(media(&mut playback, 40, 0, false, 0), if *allow != 0 { START } else { IGNORE });
        assert_eq!(&playback[1..], &original[1..]);
        assert_eq!(playback[0], if *allow != 0 { original[0] & !QUIET } else { original[0] });
        assert_eq!(media(&mut playback, 40, 0, false, 0), IGNORE);
    }
}

// The main looper owns one progress callback. A synchronous StateFlow collector
// can change observation while publication is running. Only its final demand
// matters; never fork an immediate tick beside the callback's delayed successor.
fn observe(flags: &mut i64, visible: bool, already_publishing: bool) -> i64 {
    if *flags & TICK_RUNNING != 0 {
        return IGNORE;
    }
    let needed = visible && *flags & (ACTIVE | PLAYING) == ACTIVE | PLAYING;
    match (needed, *flags & TICK_QUEUED != 0) {
        (true, false) => {
            *flags |= TICK_QUEUED;
            if already_publishing { REARM } else { POST_TICK }
        }
        (false, true) => {
            *flags &= !TICK_QUEUED;
            REMOVE_TICK
        }
        _ => IGNORE,
    }
}

fn media(words: &mut [i64; 7], event: i32, value: i64, option: bool, requested: i32) -> i64 {
    let [flags, _, _, _, epoch, position, duration] = words;
    match event {
        10 => {
            // A catalog position may exceed the estimate. Clamp only after preparation.
            *position = requested.max(0) as i64;
            *duration = value.clamp(1, i32::MAX as i64);
        }
        11 => *epoch = epoch.wrapping_add(1), // change the clock before revoking a delayed start
        12 => {
            // MediaPlayer prepared
            *flags |= PREPARED;
            *duration = value.clamp(1, i32::MAX as i64);
            *position = (*position).clamp(0, *duration);
            return match (*flags & EXTERNAL != 0, *position > 0) {
                (true, true) => RESTORE, // preserve position but not the superseded resume intent
                (false, true) => SEEK,
                (false, false) if *flags & PLAY != 0 => RESUME_NOW,
                _ => PUBLISH,
            };
        }
        13 => {
            // last seek completed
            *position = value.clamp(0, (*duration).max(0));
            let restart = *flags & (RESUME | PLAY) == RESUME | PLAY;
            *flags &= !RESUME;
            return if restart { RESUME_NOW } else { PUBLISH };
        }
        14 => {
            // natural EOF; an in-flight scrub keeps its key and focus
            *position = *duration;
            *flags &= !PLAYING;
            if *flags & EXTERNAL != 0 {
                return PUBLISH;
            }
            if !option {
                return PAUSE;
            }
            *epoch = epoch.wrapping_add(1);
            *flags &= !(PLAY | RESUME);
            return HOLD;
        }
        15 => *flags &= !EXTERNAL, // exact posted command was revalidated by the looper
        16 if *flags & EXTERNAL == 0 => {
            // resume
            if *flags & ACTIVE != 0 {
                *flags |= PLAY;
            }
            if *flags & PENDING != 0 {
                *flags |= RESUME;
            }
            return if *flags & (PREPARED | PENDING) != PREPARED {
                PUBLISH
            } else if *position >= *duration {
                REWIND
            } else {
                START
            };
        }
        17 => *flags |= QUIET, // waiting for previous preview to go quiet
        18 if *flags & (PLAY | EXTERNAL | PREPARED | PENDING) == PLAY | PREPARED => return START,
        19 => *flags &= !QUIET,
        20 => {
            *flags |= PLAYING;
            // The successful start publishes a fresh anchor synchronously.
            return observe(flags, option, true);
        }
        21 => {
            // gesture handoff, before cancelling the pending seek's resume
            let suppresses = *flags & PLAYING != 0
                || *flags & (PENDING | RESUME | PLAY) == PENDING | RESUME | PLAY
                || (option && *position == *duration);
            *flags &= !(PLAY | RESUME);
            if value != 0 && *flags & PREPARED != 0 && suppresses {
                return HOLD;
            }
        }
        22 => {
            // pause acknowledgement; never replace a pending target with stale player time
            if option {
                *position = value;
            }
            *flags &= !PLAYING;
        }
        23 => *position = value.clamp(0, (*duration).max(1)), // requested seek
        24 => *position = value.clamp(0, (*duration).max(0)), // observed advancing player
        25 => *flags &= !(PREPARED | PLAYING),                // detached before hardware release
        26 => {
            *position = 0;
            *duration = 0;
        }
        27 if *flags & (ACTIVE | PLAY | PLAYING) == ACTIVE => {
            return if option { REARM } else { RETAIN }
        }
        28 => {
            return if *flags & PLAY == 0 {
                RETAIN
            } else if option {
                STOP
            } else {
                FAIL
            }
        }
        29 => *flags &= !(EXTERNAL | QUIET), // cancel jobs ahead of retirement
        // Superseded Android foreground start still needs timely promotion.
        30 if *flags & ACTIVE == 0 && !option => return STOP,
        30 if *flags & (ACTIVE | PLAY) == ACTIVE => return PAUSE,
        30 => return START,
        // A rename may keep a pinned stream, but cannot finish opening an old location.
        31 if *flags & PREPARED == 0 && !option => {
            return if *flags & PLAY != 0 { START } else { PAUSE }
        }
        31 => return PUBLISH,
        32 => return observe(flags, option, false),
        33 if *flags & TICK_QUEUED != 0 => {
            *flags &= !TICK_QUEUED;
            if option && *flags & (ACTIVE | PLAYING) == ACTIVE | PLAYING {
                *flags |= TICK_RUNNING;
                return PUBLISH;
            }
        }
        34 if *flags & TICK_RUNNING != 0 => {
            *flags &= !TICK_RUNNING;
            return observe(flags, option, true);
        }
        // Freeze the external command before publishing. A MediaSession seek
        // is an unbounded Long (even MAX is a seek); a start supplies an exact
        // signed Int, or NO_SEEK. Never consult a later intent at delivery.
        38 | 39 => {
            transition(words, 3, 0, false);
            if event == 38 && value == NO_SEEK {
                return 1 << 32; // play without seeking
            }
            let target = if event == 39 { value.clamp(0, i32::MAX as i64) } else { value };
            return ((2 + i64::from(option)) << 32) | i64::from(target as u32);
        }
        // The host has returned from the AudioFocus request and still owns
        // the exact job/player/revision. Consume that one quiet permit.
        40 if quiet_start(*flags) => {
            *flags &= !QUIET;
            return START;
        }
        41 => { // a direct seek supersedes posted delivery, not the scrub revision
            *epoch = epoch.wrapping_add(1);
            *flags &= !(EXTERNAL | QUIET);
        }
        35 => *flags &= !TICK_QUEUED, // main Handler rejected the post
        _ => (),
    }
    IGNORE
}

#[inline(always)]
fn transition(words: &mut [i64; 7], event: i32, value: i64, resume: bool) -> i64 {
    let [flags, generation, revision, queued, ..] = words;
    match event {
        0 => {
            // replace
            *generation = value;
            *flags = ACTIVE | PLAY;
            *queued = 0;
        }
        1 if *flags & ACTIVE != 0 => *flags |= PLAY,
        // External commands revoke gesture authority, even on a second pause.
        // A gesture suspension keeps its own revision and any outstanding seek.
        2..=5 => {
            if event != 2 {
                *revision = revision.wrapping_add(1);
            }
            if event != 3 {
                *flags &= !(PLAY | RESUME);
            }
            if event == 3 {
                *flags |= EXTERNAL;
            }
            if event == 4 {
                *flags &= !EXTERNAL;
            }
            if event == 5 {
                *flags &= PREPARED | PLAYING;
                *queued = 0;
            }
        }
        6 => {
            // request
            *flags = (*flags & !RESUME) | if resume { RESUME } else { 0 };
            if *flags & PENDING == 0 {
                *flags |= PENDING;
                return value;
            }
            *flags |= QUEUED;
            *queued = value;
        }
        7 if *flags & QUEUED != 0 => {
            // issue only the newest pending target
            *flags &= !QUEUED;
            return core::mem::take(queued);
        }
        7 => *flags &= !PENDING,
        8 => {
            *flags &= !(PENDING | RESUME | QUEUED);
            *queued = 0;
        }
        9 => *flags = (*flags & !RESUME) | if resume { RESUME } else { 0 },
        _ => (),
    }
    NO_SEEK
}

#[export_name = "Java_app_smallthingz_reverb_PlaybackWire_step"]
unsafe extern "system" fn step(
    env: Env,
    _: Object,
    state: Object,
    event: i32,
    value: i64,
    resume: u8,
    requested: i32,
) -> i64 {
    let j = &**env;
    if state.is_null() || (j.get_array_length)(env, state) != 7 {
        return NO_SEEK;
    }
    let mut words = [0; 7];
    (j.get_long_region)(env, state, 0, 7, words.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        return NO_SEEK;
    }
    // Distinct inline row, never the service's asynchronous MediaPlayer queue.
    if event & !255 == 0x4900 {
        let result = reverb_ui::seek::inline::step(&mut words, event & 255, value, resume != 0, requested);
        if event != 0x4914 {
            (j.set_long_region)(env, state, 0, 7, words.as_ptr());
        }
        return result;
    }
    // No platform operation may interleave either command pair. Cancellation,
    // foreground promotion, and the actual asynchronous seek keep their own boundaries.
    let event = match event {
        36 => { // controls pause: advance the display epoch before revoking intent
            words[4] = words[4].wrapping_add(1);
            4
        }
        37 => { // seek: commit playback intent before clamping the cursor
            transition(&mut words, if resume != 0 { 1 } else { 4 }, 0, false);
            23
        }
        _ => event,
    };
    let target = if event < 10 {
        transition(&mut words, event, value, resume != 0)
    } else {
        media(&mut words, event, value, resume != 0, requested)
    };
    let flags = &mut words[0];
    // PlaybackState minus PAUSED (2): zero-filled transports start paused.
    // PLAYING wins even after intent revocation, until the player pauses.
    let phase = match *flags & (PLAY | PLAYING) { 0 => 0i64, PLAY => 4, _ => 1 };
    *flags &= !(READY | ADVANCING | (7 << SESSION_SHIFT));
    *flags |= phase << SESSION_SHIFT;
    // Pause, EOF and retirement also remove the service Runnable. A late end
    // from an interrupted publication must not touch a replacement's timer.
    if *flags & (ACTIVE | PLAYING) != ACTIVE | PLAYING {
        *flags &= !(TICK_QUEUED | TICK_RUNNING);
    }
    if *flags & (PREPARED | EXTERNAL | QUIET) == PREPARED {
        *flags |= READY;
        if *flags & (PLAYING | PENDING) == PLAYING {
            *flags |= ADVANCING;
        }
    }
    (j.set_long_region)(env, state, 0, 7, words.as_ptr());
    target
}

// Route state is empty, waiting for fresh catalog proof, or proven. A
// duplicate token preserves proof. The caller holds the route monitor.
#[export_name = "Java_app_smallthingz_reverb_PlaybackWire_route"]
extern "system" fn route(_: Env, _: Object, state: i32, event: i32, matches: u8) -> i32 {
    const ACCEPT: i32 = 4;
    const ADVANCE: i32 = 8;
    match event {
        0 if matches == 0 => 1 | ACCEPT | ADVANCE, // new notification
        1 => (state != 0) as i32 | ACCEPT | ADVANCE, // revoke proof
        2 if state != 0 && matches != 0 => 2 | ACCEPT, // observed exact token and generation
        3 if state == 2 && matches != 0 => ACCEPT | ADVANCE, // foreground delivery
        4 => ACCEPT | ADVANCE,                     // clear
        _ => state,
    }
}

// Android keeps a single immutable pending Start (including its recording
// object). Reduce against that exact slot, never a duplicate token or a
// process-global native reference. A rename preserves its delivery token
// but changes object identity: a late rejection cannot cancel that rebind.
#[export_name = "Java_app_smallthingz_reverb_PlaybackWire_transfer"]
extern "system" fn transfer(
    _: Env,
    _: Object,
    event: i32,
    current: i64,
    offered: i64,
    matches: u8,
    owner: u8,
) -> i64 {
    const REMOVE: i64 = 1;
    const REBIND: i64 = 2;
    match event {
        // A supplied position wins, even if zero. Never restore a live player's stale time.
        0 if offered != NO_SEEK => offered,
        0 if matches != 0 && owner == 0 => current,
        0 => NO_SEEK,
        1 if current == offered => REMOVE, // service delivery
        2 if current == offered && matches != 0 => REMOVE, // rejected Android start
        3 if matches != 0 && owner != 0 => REMOVE, // environmental pause or matching stop
        4 if matches != 0 => REBIND,       // verified rename
        _ => IGNORE,
    }
}

// No cursor key needs allocating for canScrub, a retained pause/seek, or
// each check of a lease already held by the UI.
#[export_name = "Java_app_smallthingz_reverb_PlaybackWire_scrub"]
extern "system" fn scrub(
    _: Env,
    _: Object,
    duration: i32,
    matches: u8,
    owner: u8,
    pending: u8,
    prepared: u8,
    playing: u8,
    wants: u8,
) -> i32 {
    match (prepared != 0, owner != 0, playing != 0 || wants != 0) {
        _ if matches == 0 || pending != 0 || duration <= 0 => 0,
        (true, true, false) => 1,
        (true, true, true) => 2,
        (false, false, false) => 3,
        _ => 0,
    }
}

// The OS adapters retain the exact Intent, MediaPlayer, pinned source and
// session. This cold-path producer chooses the next operation after each
// synchronous effect; it never drives the progress tick or holds JNI state.
#[repr(i32)]
#[cfg_attr(test, derive(Clone, Copy, Debug, Eq, PartialEq))]
enum ServiceEffect {
    TakeStart, StartRequest, HasTicket, Superseded, StopDelivery, MatchControl, Control,
    PauseControl, StopControl, Foreground, ResumeIntent, QueueCurrent, Active, PendingStart,
    ClearRetainedPause, RemoveIdle, MatchRecording, QueuePosition, CloseSession,
    Select, OpenSession, Publish, Provider, Deadline, OpenSource,
    RevokeScrub, CancelQuiet, Retire, CancelOpen, RemoveProgress, DetachMedia,
    ReleasePlayer, CloseSource, AbandonFocus, Retain, SetRetainedPause, Finished,
    Destroyed, PublishTerminal, StopForeground, CancelNotice, StopService,
    RetainedPause, MarkDestroyed, DetachService, CancelScope, UnregisterNoisy, PauseCurrent,
}

fn service(event: i32, option: bool, effect: impl Fn(ServiceEffect) -> Option<i32>) -> Option<()> {
    use ServiceEffect::*;
    macro_rules! perform {
        ($($op:ident),+) => {
            $(effect($op)?;)+
        };
    }
    let release = || {
        // Invalidate tickets and detach both objects before calling platform
        // release/close, which can synchronously reenter player callbacks.
        perform!(RevokeScrub, CancelQuiet, RemoveIdle, Retire, CancelOpen, RemoveProgress,
                 DetachMedia, ReleasePlayer, CloseSource, AbandonFocus);
        Some(())
    };
    let finish = |retain: bool| {
        if retain { perform!(Retain); }
        perform!(SetRetainedPause);
        release()?;
        perform!(Finished);
        if effect(Destroyed)? == 0 { perform!(PublishTerminal); }
        perform!(CloseSession, StopForeground, CancelNotice);
        if effect(PendingStart)? == 0 { perform!(StopService); }
        Some(())
    };
    match event {
        0 => {
            // A stale PendingIntent cannot take focus or act on a newer transport.
            if effect(TakeStart)? != 0 {
                perform!(StartRequest);
            } else if effect(HasTicket)? != 0 {
                match i64::from(effect(Superseded)?) {
                    STOP => { perform!(StopDelivery); }
                    START => { perform!(Foreground); }
                    PAUSE => { perform!(Foreground, PauseCurrent); }
                    _ => {}
                }
            } else if effect(MatchControl)? != 0 {
                match effect(Control)? {
                    1 => { perform!(PauseControl); }
                    2 => { perform!(StopControl); }
                    3 => { perform!(Foreground, ResumeIntent, QueueCurrent); }
                    _ => {}
                }
            } else if effect(Active)? == 0 && effect(PendingStart)? == 0 {
                perform!(StopDelivery);
            }
        }
        1 => {
            perform!(ClearRetainedPause, RemoveIdle);
            if effect(MatchRecording)? != 0 {
                if option { perform!(Foreground); }
                perform!(ResumeIntent, QueuePosition);
            } else {
                release()?;
                perform!(CloseSession, Select, OpenSession);
                // API 35+ may grant focus only to the promoted transport.
                if option { perform!(Foreground); }
                perform!(Publish);
                if effect(Provider)? != 0 { perform!(Deadline); }
                perform!(OpenSource);
            }
        }
        2 => finish(option)?,
        3 => {
            if effect(RetainedPause)? != 0 { release()?; }
            else { finish(false)?; }
            perform!(MarkDestroyed, DetachService, CancelScope, UnregisterNoisy);
        }
        _ => return None,
    }
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_PlaybackWire_service"]
unsafe extern "system" fn service_jni(env: Env, _: Object, event: i32, option: u8, callback: Object) {
    use crate::jni::Value;
    if callback.is_null() { return; }
    let j = &**env;
    let class = (j.get_object_class)(env, callback);
    if class.is_null() { return; }
    let apply = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(I)I".as_ptr());
    (j.delete_local_ref)(env, class);
    if !apply.is_null() {
        let _ = service(event, option != 0, |step| {
            let result = (j.call_int_a)(env, callback, apply, &Value { int: step as i32 });
            ((j.exception_check)(env) == 0).then_some(result)
        });
    }
}

#[cfg(test)]
mod service_tests {
    use super::*;
    use ServiceEffect::*;
    use std::cell::RefCell;

    fn trace(event: i32, option: bool, facts: &[(ServiceEffect, i32)], expected: &[ServiceEffect]) {
        for cut in 0..=expected.len() {
            let seen = RefCell::new(Vec::new());
            let finished = service(event, option, |op| {
                let mut seen = seen.borrow_mut();
                seen.push(op);
                (seen.len() <= cut).then(|| facts.iter().find(|(kind, _)| *kind == op).map_or(0, |(_, value)| *value))
            });
            assert_eq!(finished.is_some(), cut == expected.len());
            assert_eq!(seen.into_inner(), expected[..expected.len().min(cut + 1)]);
        }
    }

    #[test]
    fn started_ticket_is_exclusive_and_never_retargets_replacement() {
        trace(0, false, &[(TakeStart, 1)], &[TakeStart, StartRequest]);
        trace(0, false, &[(HasTicket, 1), (Superseded, STOP as i32)], &[TakeStart, HasTicket, Superseded, StopDelivery]);
        trace(0, false, &[(HasTicket, 1), (Superseded, START as i32)], &[TakeStart, HasTicket, Superseded, Foreground]);
        // This deadline-only path must not call PauseControl, which cancels a later owner's ticket.
        trace(0, false, &[(HasTicket, 1), (Superseded, PAUSE as i32)],
            &[TakeStart, HasTicket, Superseded, Foreground, PauseCurrent]);
        trace(0, false, &[(MatchControl, 1), (Control, 1)], &[TakeStart, HasTicket, MatchControl, Control, PauseControl]);
        trace(0, false, &[(MatchControl, 1), (Control, 2)], &[TakeStart, HasTicket, MatchControl, Control, StopControl]);
        trace(0, false, &[(MatchControl, 1), (Control, 3)],
            &[TakeStart, HasTicket, MatchControl, Control, Foreground, ResumeIntent, QueueCurrent]);
        trace(0, false, &[(MatchControl, 1)], &[TakeStart, HasTicket, MatchControl, Control]);
        trace(0, false, &[(Active, 1)], &[TakeStart, HasTicket, MatchControl, Active]);
        trace(0, false, &[(PendingStart, 1)], &[TakeStart, HasTicket, MatchControl, Active, PendingStart]);
        trace(0, false, &[], &[TakeStart, HasTicket, MatchControl, Active, PendingStart, StopDelivery]);
    }

    const RELEASE: &[ServiceEffect] = &[
        RevokeScrub, CancelQuiet, RemoveIdle, Retire, CancelOpen, RemoveProgress, DetachMedia,
        ReleasePlayer, CloseSource, AbandonFocus,
    ];

    #[test]
    fn replacement_promotes_before_open_and_teardown_retires_exact_handles() {
        trace(1, true, &[(MatchRecording, 1)],
            &[ClearRetainedPause, RemoveIdle, MatchRecording, Foreground, ResumeIntent, QueuePosition]);
        trace(1, false, &[(MatchRecording, 1)],
            &[ClearRetainedPause, RemoveIdle, MatchRecording, ResumeIntent, QueuePosition]);
        let mut start = vec![ClearRetainedPause, RemoveIdle, MatchRecording];
        start.extend(RELEASE);
        start.extend([CloseSession, Select, OpenSession]);
        let mut file = start.clone();
        file.extend([Publish, Provider, OpenSource]);
        trace(1, false, &[], &file);
        start.extend([Foreground, Publish, Provider, Deadline, OpenSource]);
        trace(1, true, &[(Provider, 1)], &start);

        let mut retained = vec![Retain, SetRetainedPause];
        retained.extend(RELEASE);
        retained.extend([Finished, Destroyed, PublishTerminal, CloseSession, StopForeground, CancelNotice, PendingStart]);
        trace(2, true, &[(PendingStart, 1)], &retained);
        retained.push(StopService);
        trace(2, true, &[], &retained);
        let mut destroyed = vec![SetRetainedPause];
        destroyed.extend(RELEASE);
        destroyed.extend([Finished, Destroyed, CloseSession, StopForeground, CancelNotice, PendingStart, StopService]);
        trace(2, false, &[(Destroyed, 1)], &destroyed);
        let tail = [MarkDestroyed, DetachService, CancelScope, UnregisterNoisy];
        let mut idle = vec![RetainedPause];
        idle.extend(RELEASE);
        idle.extend(tail);
        trace(3, false, &[(RetainedPause, 1)], &idle);
        let mut fresh = vec![RetainedPause, SetRetainedPause];
        fresh.extend(RELEASE);
        fresh.extend([Finished, Destroyed, PublishTerminal, CloseSession, StopForeground, CancelNotice, PendingStart, StopService]);
        fresh.extend(tail);
        trace(3, false, &[], &fresh);
    }
}

// Low two bits are the worker-visible phase. Higher bits are exact Android
// handle effects. There is no JNI call on attach, revoke, publication or PCM.
const fn scrub_lease_table() -> [u8; 64] {
    let mut table = [0; 64];
    let mut i = 0;
    while i < 32 {
        let phase = (i & 3) as u8;
        let active = phase & 1 != 0;
        let matching = i & 4 != 0;
        table[i] = match i / 8 {
            0 if active && matching => phase | (1 << 2), // attach exact registration
            0 => phase | (2 << 2), // retire/quiet incoming registration, not the owner
            1 if matching => phase | (3 << 2), // detach without requesting quiet
            2 if active => phase | 2, // matching playback acknowledged suspension
            3 if active => (phase & !1) | (4 << 2), // revoke before retiring current registration
            _ => phase,
        };
        i += 1;
    }
    table[33] = 1; // published full key has value identity
    table[40 + 13] = 1; // prepared, live, same generation and intent revision
    table[63] = 1; // service teardown does not own an independent retained cursor
    table
}

#[export_name = "Java_app_smallthingz_reverb_PlaybackWire_scrubLeaseTable"]
unsafe extern "system" fn scrub_lease_policy(env: Env, _: Object) -> Object {
    let j = &**env;
    let table = scrub_lease_table();
    let out = (j.new_byte_array)(env, table.len() as i32);
    if !out.is_null() {
        (j.set_byte_region)(env, out, 0, table.len() as i32, table.as_ptr().cast());
    }
    out
}

#[cfg(test)]
mod scrub_lease_tests {
    use super::scrub_lease_table;

    #[test]
    fn every_lease_transition_preserves_revocation_and_handle_identity() {
        let table = scrub_lease_table();
        for phase in 0..4 {
            for same in [false, true] {
                let active = phase & 1 != 0;
                let step = |event: usize| table[event * 8 + phase + if same { 4 } else { 0 }];
                assert_eq!(step(0), phase as u8 + if active && same { 4 } else { 8 });
                assert_eq!(step(1), phase as u8 + if same { 12 } else { 0 });
                assert_eq!(step(2), if active { phase as u8 | 2 } else { phase as u8 });
                assert_eq!(step(3), if active { (phase as u8 & !1) | 16 } else { phase as u8 });
            }
        }

        // A revocation never permits a later acknowledgement or attachment.
        let suspended = table[16 + 1] & 3;
        let retired = table[24 + suspended as usize] & 3;
        assert_eq!(retired, 2);
        assert_eq!(table[4 + retired as usize] >> 2, 2);
        assert_eq!(table[16 + retired as usize], retired);
    }

    #[test]
    fn a_live_publication_cannot_adopt_retained_or_stale_authority() {
        let table = scrub_lease_table();
        assert_eq!(&table[32..34], &[0, 1]);
        for facts in 0..16 {
            let exact = facts & 7 == 5 && facts & 8 != 0;
            assert_eq!(table[40 + facts], exact as u8);
        }
        assert_eq!(&table[62..64], &[0, 1]);
    }
}
