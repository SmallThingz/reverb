//! Process-only Android prompt ownership. No permission, identity, deletion
//! proof or request is stored in Rust. A matching token alone cannot revive
//! a consumed prompt, a queued batch or a previous process.
use crate::jni::{Env, Object};

const EMPTY: i32 = 0;
const PREPARING: i32 = 1;
const CREATING: i32 = 2;
const READY: i32 = 3;
const AWAITING: i32 = 4;
const RETRYING: i32 = 5;
const SETTLING: i32 = 6;

#[export_name = "Java_app_smallthingz_reverb_ConsentWire_advance"]
extern "system" fn advance(_: Env, _: Object, phase: i32, event: i32, matches: u8) -> i32 {
    if matches == 0 {
        return -1;
    }
    // Checked and committed while holding the same coordinator monitor
    // as the FIFO and the exact batch/prompt objects. No IO in this call.
    match (phase, event) {
        (EMPTY, 0) => PREPARING,
        (PREPARING, 1) => CREATING,
        (CREATING, 2) => READY,
        (READY, 3) => AWAITING,
        (AWAITING, 4) => RETRYING,
        (RETRYING | CREATING, 5) => PREPARING, // approved retry or failed factory
        (PREPARING..=RETRYING, 6) => SETTLING, // reserve through journal/feedback
        (PREPARING..=SETTLING, 7) => EMPTY,
        (AWAITING, 8) => AWAITING, // host proof, not a new launch
        _ => -1,
    }
}
