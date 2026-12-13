//! Saved-file playback intent and the shared, latest-only MediaPlayer seek queue.
//! Four words per owner: flags, lifetime generation, intent revision, queued ms.
//! The main looper owns transport transitions. No VM object or FD is retained.
use crate::jni::{Env, Object};

const ACTIVE: i64 = 1;
const PLAY: i64 = 2;
const PENDING: i64 = 4;
const RESUME: i64 = 8;
const QUEUED: i64 = 16;
const NO_SEEK: i64 = i64::MAX; // all signed Int positions are representable

fn transition(words: &mut [i64; 4], event: i32, value: i64, resume: bool) -> i64 {
    let [flags, generation, revision, queued] = words;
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
            if event == 5 {
                *flags = 0;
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
) -> i64 {
    let j = &**env;
    if state.is_null() || (j.get_array_length)(env, state) != 4 {
        return NO_SEEK;
    }
    let mut words = [0; 4];
    (j.get_long_region)(env, state, 0, 4, words.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        return NO_SEEK;
    }
    let target = transition(&mut words, event, value, resume != 0);
    (j.set_long_region)(env, state, 0, 4, words.as_ptr());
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
