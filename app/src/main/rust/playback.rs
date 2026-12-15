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
