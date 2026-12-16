//! In-memory Library publication plans. The host retains opaque recordings,
//! platform identity proofs and the actual callback/view lifetimes.
pub const BEFORE: i32 = 1;
pub const AFTER: i32 = 2;
pub const PROOF: i32 = 4;
pub const METADATA: i32 = 8;
pub const SAME_ROW_KEY: i32 = 16;
const NEXT: i32 = 32;

pub const fn same_action(before: bool, after: bool, proof: bool, metadata: bool) -> bool {
    if before && after { proof } else { !before && !after && metadata }
}

const fn repair(facts: i32) -> u8 {
    if facts & NEXT == 0 {
        0 // missing
    } else if facts & SAME_ROW_KEY != 0 && same_action(facts & BEFORE != 0,
        facts & AFTER != 0, facts & PROOF != 0, facts & METADATA != 0)
    {
        2 // exact action ownership survives; refresh only its payload
    } else {
        1 // a replacement never inherits an owner from this key
    }
}

const VISIBLE: u8 = 1;
const DATES: u8 = 2;
const PREFIX: u8 = 4;
const EFFECT: u8 = 8;

const fn frame(state: u8, event: usize, fact: bool) -> u8 {
    match event {
        0 => state | VISIBLE,
        1 => state | DATES,
        2 => state | PREFIX,
        3 if !fact || state & VISIBLE != 0 => (state & !VISIBLE) | EFFECT, // start visible projection
        4 if fact => state | DATES | EFFECT, // install changed visible snapshot before callbacks
        5 if state & DATES != 0 => (state & !DATES) | EFFECT,
        6 if state & PREFIX != 0 => (state & !PREFIX) | EFFECT,
        _ => state,
    }
}

const fn identities(facts: usize) -> u8 {
    if facts & 1 == 0 {
        0
    } else if facts & 2 != 0 {
        1
    } else {
        2 | if facts & 4 != 0 { 4 } else { 0 }
    }
}

const fn plans() -> [u8; 184] {
    let mut result = [0; 184];
    let mut i = 0;
    while i < 64 {
        result[i] = repair(i as i32);
        i += 1;
    }
    i = 0;
    while i < 112 {
        result[64 + i] = frame((i & 7) as u8, i >> 4, i & 8 != 0);
        i += 1;
    }
    i = 0;
    while i < 8 {
        result[176 + i] = identities(i);
        i += 1;
    }
    result
}

pub static PLANS: [u8; 184] = plans();
