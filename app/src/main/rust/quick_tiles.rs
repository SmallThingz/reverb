//! v1 Quick Save definitions and installation observations. Offsets are into
//! the original UTF-16 string, so no ID is ever hashed, truncated or re-encoded.
use crate::jni::{Env, Object};
use crate::utf16::{equal_ascii, number, utf16};
use core::ptr::null_mut;

const SLOTS: usize = 8;
const WIDTH: usize = 5;
const UNITS: [&[u8]; 3] = [b"SECONDS", b"MINUTES", b"HOURS"];
const STATES: [&[u8]; 3] = [b"ADDED", b"NOT_ADDED", b"UNKNOWN"];

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileSeconds"]
pub extern "system" fn seconds(_: Env, _: Object, amount: i32, unit: i32) -> i32 {
    duration(amount, unit).unwrap_or(0)
}

fn duration(amount: i32, unit: i32) -> Option<i32> {
    if !(1..=999).contains(&amount) {
        return None;
    }
    let seconds = amount * [1, 60, 3600].get(unit as usize)?;
    valid_seconds(seconds).then_some(seconds)
}

fn valid_seconds(seconds: i32) -> bool {
    (1..=86_400).contains(&seconds)
}

// Admission has no final duration yet. A negative (unknown) duration must
// never claim a shortfall; allow a millisecond of timestamp quantization.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickSaveStatus"]
pub extern "system" fn save_status(_: Env, _: Object, seconds: i32, millis: i64) -> i32 {
    if !valid_seconds(seconds) {
        0
    } else if millis >= 0 && millis < i64::from(seconds) * 1_000 - 1 {
        2
    } else {
        1
    }
}

// Unlock, asynchronous add results, and service observation all require a
// live owner, unchanged generation and the exact still-current definition.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileCurrent"]
pub extern "system" fn current(
    _: Env,
    _: Object,
    expected: i64,
    actual: i64,
    live: u8,
    matches: u8,
    failed: u8,
) -> u8 {
    (live != 0 && expected == actual && matches != 0 && failed == 0) as u8
}

fn id(chars: &[u16]) -> bool {
    chars.len() == 32 && chars.iter().all(|&c| matches!(c, 48..=57 | 97..=102))
}

fn parse(raw: &[u16], history: bool, rows: &mut [[i32; WIDTH]; SLOTS]) -> Option<usize> {
    let mut lines = raw.split(|&c| c == 10);
    if !equal_ascii(lines.next()?, b"1") {
        return None;
    }
    let mut count = 0;
    let mut occupied = 0u8;
    for line in lines {
        let mut fields = line.split(|&c| c == 124);
        let slot = usize::try_from(number(fields.next()?)?).ok()?;
        if slot >= SLOTS || occupied & (1 << slot) != 0 {
            return None;
        }
        occupied |= 1 << slot;
        let revision = fields.next()?;
        let mut row = [slot as i32, 0, 0, 0, 0];
        if history && equal_ascii(revision, b"USED") {
            // A tombstone is a used slot, never a current installation.
        } else {
            if !id(revision) {
                return None;
            }
            let start = (revision.as_ptr() as usize - raw.as_ptr() as usize) / 2;
            row[1] = start as i32;
            let third = fields.next()?;
            if history {
                if !id(third) {
                    return None;
                }
                let state = fields.next()?;
                row[2] = STATES.iter().position(|s| equal_ascii(state, s))? as i32;
            } else {
                let buffer = number(third)?;
                if !(0..=1).contains(&buffer) {
                    return None;
                }
                row[2] = buffer as i32;
                row[3] = i32::try_from(number(fields.next()?)?).ok()?;
                let unit = fields.next()?;
                row[4] = UNITS.iter().position(|u| equal_ascii(unit, u))? as i32;
                duration(row[3], row[4])?;
            }
            for prior in &rows[..count] {
                let offset = prior[1] as usize;
                if offset != 0
                    && (revision == &raw[offset..offset + 32]
                        || history && third == &raw[offset + 33..offset + 65])
                {
                    return None;
                }
            }
        }
        if fields.next().is_some() {
            return None;
        }
        rows[count] = row;
        count += 1;
    }
    if !history {
        rows[..count].sort_unstable_by_key(|r| r[0]);
    }
    Some(count)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileRows"]
pub unsafe extern "system" fn rows(env: Env, _: Object, raw: Object, history: u8) -> Object {
    let j = &**env;
    if raw.is_null() || (j.get_string_length)(env, raw) > 1024 {
        return null_mut();
    }
    let mut out = [[0; WIDTH]; SLOTS];
    let Some(n) = utf16(env, raw, |s| parse(s, history != 0, &mut out)).flatten() else {
        return null_mut();
    };
    let len = (n * WIDTH) as i32;
    let result = (j.new_int_array)(env, len);
    if len != 0 && !result.is_null() {
        (j.set_int_region)(env, result, 0, len, out.as_ptr().cast());
    }
    result
}

// Compact UTF-16 JNI records, not a storage format. Each includes a slot and
// tag, then zero or two IDs for history, one ID and two scalars for a tile.
// Sorting is a fixed slot walk. Tombstones occupy a slot but own no identity.
const TOMBSTONE: u16 = 3;
const FIELD_LIMIT: usize = SLOTS * 66;
const WIRE_LIMIT: usize = 1 + SLOTS * 78; // newline + slot + 3 bars + two IDs + NOT_ADDED

fn encode(mut fields: &[u16], history: bool, wire: &mut [u16; WIRE_LIMIT]) -> Option<usize> {
    let mut slots = [None; SLOTS];
    while !fields.is_empty() {
        let (&slot, body) = fields.split_first()?;
        let width = if !history { 35 } else if *body.first()? == TOMBSTONE { 1 } else { 65 };
        let (row, tail) = body.split_at_checked(width)?;
        if slots.get_mut(slot as usize)?.replace(row).is_some() {
            return None;
        }
        fields = tail;
    }
    let mut out = wire.iter_mut();
    let mut emit = |ch| {
        *out.next()? = ch;
        Some(())
    };
    emit(49)?; // version 1
    for slot in 0..SLOTS {
        let Some(row) = slots[slot] else { continue };
        emit(10)?;
        emit(48 + slot as u16)?;
        emit(124)?;
        if row.len() == 1 {
            for &c in b"USED" { emit(c as u16)?; }
            continue;
        }
        let revision = &row[1..33];
        if !id(revision) || history && !id(&row[33..]) {
            return None;
        }
        // Revision and lifetime are separate namespaces, as on legacy reads.
        for prior in slots[..slot].iter().flatten() {
            if prior.len() != 1 && (revision == &prior[1..33] || history && row[33..] == prior[33..]) {
                return None;
            }
        }
        for &c in revision { emit(c)?; }
        emit(124)?;
        let tag = row[0] as usize;
        let label = if history {
            for &c in &row[33..] { emit(c)?; }
            STATES.get(tag)?
        } else {
            let (buffer, amount) = (row[33], row[34]);
            if buffer > 1 { return None; }
            duration(amount.into(), row[0].into())?;
            emit(48 + buffer)?;
            emit(124)?;
            if amount >= 100 { emit(48 + amount / 100)?; }
            if amount >= 10 { emit(48 + amount / 10 % 10)?; }
            emit(48 + amount % 10)?;
            UNITS.get(tag)?
        };
        emit(124)?;
        for &c in *label { emit(c as u16)?; }
    }
    Some(WIRE_LIMIT - out.len())
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileWire"]
unsafe extern "system" fn wire(env: Env, _: Object, fields: Object, history: u8) -> Object {
    let mut output = [0; WIRE_LIMIT];
    let Some(n) = crate::utf16::utf16_bounded(env, fields, FIELD_LIMIT, |s| {
        encode(s, history != 0, &mut output)
    }).flatten() else {
        return null_mut();
    };
    ((**env).new_string)(env, output.as_ptr(), n as i32)
}

// Inputs carry exact equality observations, never a lossy fingerprint.
// Matching history wins; continuity may retain only installation identity.
const fn history_choice(editing: bool, facts: u8) -> i32 {
    if facts & 1 != 0 {
        0 // durable evidence
    } else if !editing && facts & 2 != 0 {
        1 // continuity, unknown state
    } else if editing && facts & 4 != 0 {
        2 // existing slot without durable proof; keep its prior identity
    } else if editing && facts & 8 == 0 {
        4 // never-used slot, provably not yet added
    } else {
        3 // legacy/reused or stale, never claim absence
    }
}

fn history_plan(count: i32, editing: bool, facts: u64) -> i32 {
    if !(0..=SLOTS as i32).contains(&count) {
        return -1;
    }
    let mut result = 0;
    for i in 0..count {
        result |= history_choice(editing, ((facts >> (i * 4)) & 15) as u8) << (i * 3);
    }
    result
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileHistory"]
extern "system" fn history(_: Env, _: Object, count: i32, editing: u8, facts: i64) -> i32 {
    history_plan(count, editing != 0, facts as u64)
}

fn slots(occupied: u8, previous: u8) -> i32 {
    // Removed slots may be reused, but replacement invalidates the old
    // SystemUI observer. A definition edit alone retains its generation.
    ((!occupied).trailing_zeros() as i32) | (i32::from(occupied ^ previous) << 8)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileSlots"]
extern "system" fn slots_jni(_: Env, _: Object, occupied: i32, previous: i32) -> i32 {
    slots(occupied as u8, previous as u8)
}

fn components(
    occupied: u8, default: i32, enabled: i32, disabled: i32,
    mut effect: impl FnMut(i32, i32) -> Option<i32>,
) -> Option<()> {
    for slot in 0..SLOTS as i32 {
        let present = occupied & (1 << slot) != 0;
        let desired = if present { enabled } else { disabled };
        let observed = effect(slot, -1)?;
        if observed != desired && (present || observed != default) {
            effect(slot, desired)?;
        }
    }
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileComponents"]
unsafe extern "system" fn components_jni(
    env: Env, _: Object, occupied: i32, default: i32, enabled: i32, disabled: i32, owner: Object,
) {
    use crate::jni::Value;
    if owner.is_null() {
        return;
    }
    let j = &**env;
    let class = (j.get_object_class)(env, owner);
    if class.is_null() {
        return;
    }
    let apply = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(II)I".as_ptr());
    (j.delete_local_ref)(env, class);
    if !apply.is_null() {
        let _ = components(occupied as u8, default, enabled, disabled, |slot, state| {
            let result = (j.call_int_a)(env, owner, apply, [Value { int: slot }, Value { int: state }].as_ptr());
            ((j.exception_check)(env) == 0).then_some(result)
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn history_plan_preserves_lifetimes_and_never_infers_legacy_absence() {
        for editing in [false, true] {
            for offset in 0..16 {
                let mut packed = 0u64;
                let mut expected = [0i32; SLOTS];
                for i in 0..SLOTS {
                    let facts = (offset + i) & 15;
                    let matched = facts & 1 != 0;
                    let continuity = facts & 2 != 0;
                    let prior = facts & 4 != 0;
                    let used = facts & 8 != 0;
                    expected[i] = match (editing, matched, continuity, prior, used) {
                        (_, true, _, _, _) => 0,
                        (false, false, true, _, _) => 1,
                        (false, false, false, _, _) => 3,
                        (true, false, _, true, _) => 2,
                        (true, false, _, false, true) => 3,
                        (true, false, _, false, false) => 4,
                    };
                    packed |= (facts as u64) << (4 * i);
                }
                for count in 0..=SLOTS {
                    let plan = history_plan(count as i32, editing, packed);
                    for i in 0..SLOTS {
                        assert_eq!((plan >> (3 * i)) & 7, if i < count { expected[i] } else { 0 });
                    }
                }
            }
        }
        assert_eq!(history_plan(-1, false, u64::MAX), -1);
        assert_eq!(history_plan(9, true, u64::MAX), -1);
    }

    #[test]
    fn only_removed_and_recreated_slots_advance_system_ui_generation() {
        for old in u8::MIN..=u8::MAX {
            for new in u8::MIN..=u8::MAX {
                let plan = slots(new, old);
                let free = (0..8).find(|i| new & (1 << i) == 0).unwrap_or(8);
                assert_eq!(plan & 255, free);
                for i in 0..8 {
                    let membership_changed = (new & (1 << i) != 0) != (old & (1 << i) != 0);
                    assert_eq!(plan & (1 << (8 + i)) != 0, membership_changed);
                }
            }
        }
    }

    #[test]
    fn pm_writes_only_required_states_and_stops_exactly_at_failure() {
        let current = [0, 1, 2, 3, 4, 2, 1, 0];
        let occupied = 0b_1010_1010;
        let expected = [
            (0,-1), (1,-1), (2,-1), (3,-1), (3,1), (4,-1), (4,2),
            (5,-1), (5,1), (6,-1), (6,2), (7,-1), (7,1),
        ];
        for cut in 0..=expected.len() {
            let mut seen = Vec::new();
            let result = components(occupied, 0, 1, 2, |slot, state| {
                seen.push((slot,state));
                (seen.len() <= cut).then_some(current[slot as usize])
            });
            assert_eq!(result.is_some(), cut == expected.len());
            assert_eq!(seen, expected[..expected.len().min(cut + 1)]);
        }
    }

    #[test]
    fn unchanged_version_one_legacy_tombstone_and_definitions_stay_valid() {
        let a = "a".repeat(32);
        let b = "b".repeat(32);
        let wire: Vec<_> = format!("1\n6|USED\n2|{a}|{b}|UNKNOWN").encode_utf16().collect();
        let mut rows = [[0; WIDTH]; SLOTS];
        assert_eq!(parse(&wire, true, &mut rows), Some(2));
        assert_eq!(rows[0], [6, 0, 0, 0, 0]);
        assert_eq!(rows[1][0], 2);
        assert_eq!(rows[1][2], 2);
        let definitions: Vec<_> = format!("1\n4|{a}|0|2|MINUTES\n0|{b}|1|12|SECONDS").encode_utf16().collect();
        assert_eq!(parse(&definitions, false, &mut rows), Some(2));
        assert_eq!(&rows[0][2..], &[1, 12, 0]);
        assert_eq!(&rows[1][2..], &[0, 2, 1]);
    }

    #[test]
    fn wire_normalizes_order_and_checks_every_capacity_boundary() {
        let mut wire = [0; WIRE_LIMIT];
        let mut fields = Vec::new();
        let mut expected = String::from("1");
        for slot in 0..8 {
            expected.push_str(&format!("\n{slot}|{slot:032x}|{:032x}|NOT_ADDED", slot + 1));
        }
        for slot in (0u16..8).rev() {
            fields.extend([slot, 1]);
            fields.extend(format!("{slot:032x}{:032x}", slot + 1).encode_utf16());
        }
        assert_eq!(fields.len(), FIELD_LIMIT);
        assert_eq!(encode(&fields, true, &mut wire), Some(WIRE_LIMIT));
        assert_eq!(String::from_utf16(&wire).unwrap(), expected);
        // A prefix ending at a row boundary is a different valid transaction.
        for end in 0..fields.len() {
            assert_eq!(encode(&fields[..end], true, &mut wire).is_some(), end % 66 == 0);
        }
        for bad in [vec![8, 3], vec![0, 3, 0, 3], vec![1, 4]] {
            assert_eq!(encode(&bad, true, &mut wire), None);
        }
        for index in [0, 1, 2, 34] {
            let mut bad = fields.clone();
            bad[index] = match index {
                0 => 6, // duplicate slot
                1 => 4, // invalid state
                2 => 0xd800, // non-ID
                _ => b'X' as u16,
            };
            assert_eq!(encode(&bad, true, &mut wire), None);
        }
        for off in [2, 34] {
            let mut duplicate = fields.clone();
            duplicate.copy_within(off..off + 32, off + 66);
            assert_eq!(encode(&duplicate, true, &mut wire), None);
        }
    }

    #[test]
    fn writer_matches_legacy_decimal_and_rejects_partial_or_invalid_definitions() {
        let mut wire = [0; WIRE_LIMIT];
        let mut row = vec![7, 0];
        row.extend([97; 32]);
        row.extend([1, 1]);
        for end in 1..row.len() {
            assert_eq!(encode(&row[..end], false, &mut wire), None);
        }
        for (tag, unit) in ["SECONDS", "MINUTES", "HOURS"].iter().enumerate() {
            row[1] = tag as u16;
            for amount in 0u16..=1000 {
                row[35] = amount;
                let n = encode(&row, false, &mut wire);
                if amount == 0 || amount > (if tag == 2 { 24 } else { 999 }) {
                    assert_eq!(n, None);
                } else {
                    let text = String::from_utf16(&wire[..n.unwrap()]).unwrap();
                    assert_eq!(text, format!("1\n7|{}|1|{amount}|{unit}", "a".repeat(32)));
                }
            }
        }
        row[35] = 1;
        row[34] = 2;
        assert_eq!(encode(&row, false, &mut wire), None);
        row[34] = 0;
        row[1] = 3;
        assert_eq!(encode(&row, false, &mut wire), None);
    }
}
