//! The published 0.1.2 saved UI registry. The Android port keeps Bundle,
//! UUID, exact nullable positions and user-supplied Parcelable objects.
use crate::jni::{Env, Object, Value};

const OPEN: i32 = 0;
const TAKE: i32 = 1;
const PEEK: i32 = 2;
const CONSUME: i32 = 3;
const REJECT: i32 = 4;
const CLOSE: i32 = 5;

const MAIN: i32 = 0;
const SETTINGS: i32 = 1;
const CAPTURE: i32 = 2;
const INCIDENTS: i32 = 3;
const LIBRARY_LIST: i32 = 4;
const LIBRARY_EMPTY: i32 = 5;
const ABOUT_ID: i32 = 6;
const ABOUT_SCROLL: i32 = 7;
const ONBOARDING: i32 = 8;
const ONBOARDING_SCROLL: i32 = 9;

fn restore(flags: i32, call: impl Fn(i32, i32) -> Option<bool>) -> Option<i32> {
    let open = |group, count| call(OPEN, group | (count << 4));
    let close = |group| call(CLOSE, group);
    let read = |effect, group, slot, column| call(effect, group | (slot << 4) | (column << 8));
    let take = |group, slot, column| read(TAKE, group, slot, column);
    let slot = |effect, group, index| call(effect, group | (index << 4));
    let one = |group, column| {
        if !open(group, 1)? { return Some(false); }
        let read = take(group, 0, column)?;
        close(group)?;
        Some(read)
    };
    let mut result = 0;
    if flags & 1 == 0 {
        let mut main = false;
        if open(MAIN, 5)? {
            for i in 0..5 { main |= take(MAIN, i, i)?; }
            close(MAIN)?;
        }
        if open(SETTINGS, 5)? {
            main |= take(SETTINGS, 0, 5)?;
            main |= take(SETTINGS, 2, 7)?;
            main |= take(SETTINGS, 3, 8)?;
            if flags & 2 == 0 {
                // Even a present UUID cannot consume a rejected picker, and
                // a null payload still claims its examined slot for the remainder.
                let picker = read(PEEK, SETTINGS, 1, 6)?;
                let launcher = read(PEEK, SETTINGS, 4, 9)?;
                let paired = picker && launcher;
                let effect = if paired { CONSUME } else { REJECT };
                slot(effect, SETTINGS, 1)?;
                slot(effect, SETTINGS, 4)?;
                if paired { result |= 2; main = true; }
            }
            close(SETTINGS)?;
        }
        main |= one(CAPTURE, 10)?;
        main |= one(INCIDENTS, 11)?;
        let list = one(LIBRARY_LIST, 12)?;
        let empty = one(LIBRARY_EMPTY, 13)?;
        if list || empty { main = true; result |= 16; }
        if open(ABOUT_ID, 1)? {
            if read(PEEK, ABOUT_ID, 0, 25)? {
                if open(ABOUT_SCROLL, 1)? {
                    if take(ABOUT_SCROLL, 0, 14)? {
                        slot(CONSUME, ABOUT_ID, 0)?;
                        main = true;
                    }
                    close(ABOUT_SCROLL)?;
                }
            } else {
                slot(REJECT, ABOUT_ID, 0)?;
            }
            close(ABOUT_ID)?;
        }
        if main { result |= 1; }
    }
    let mut viewport = false;
    if flags & 12 != 12 && open(ONBOARDING, 7)? {
        if flags & 8 == 0 { viewport = take(ONBOARDING, 0, 15)?; }
        if flags & 4 == 0 {
            let mut draft = false;
            for i in 1..7 { draft |= take(ONBOARDING, i, i + 15)?; }
            if draft { result |= 4; }
        }
        close(ONBOARDING)?;
    }
    if flags & 8 == 0 {
        if open(ONBOARDING_SCROLL, 3)? {
            for i in 0..3 { viewport |= take(ONBOARDING_SCROLL, i, i + 22)?; }
            close(ONBOARDING_SCROLL)?;
        }
        if viewport { result |= 8; }
    }
    Some(result)
}

#[export_name = "Java_app_smallthingz_reverb_LibraryRouter_restoreReleasedUi"]
unsafe extern "system" fn restore_jni(env: Env, _: Object, flags: i32, effects: Object) -> i32 {
    if effects.is_null() || flags & !15 != 0 { return 0; }
    let j = &**env;
    let class = (j.get_object_class)(env, effects);
    if class.is_null() { return 0; }
    let apply = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(II)I".as_ptr());
    (j.delete_local_ref)(env, class);
    if apply.is_null() { return 0; }
    restore(flags, |op, slot| {
        let values = [Value { int: op }, Value { int: slot }];
        let returned = (j.call_int_a)(env, effects, apply, values.as_ptr());
        ((j.exception_check)(env) == 0).then_some(returned == 1)
    }).unwrap_or(0)
}
