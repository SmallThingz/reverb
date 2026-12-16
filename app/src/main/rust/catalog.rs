//! A scan may repair display metadata without proving that an old selection,
//! cached waveform or destructive action still refers to the same bytes.
use crate::jni::{Env, Object};
use crate::utf16::{equal_ascii, number, utf16};

const SAME_ASSET: i32 = 1;
const SAME_ACTION: i32 = 2;
const KEEP_METADATA: i32 = 4;
const KEEP_SEEN: i32 = 8;
const CHECK_WAVEFORM: i32 = 16;
const REUSE_ROW: i32 = 32;

// Rows already share id and storage. A provider's identity comparison includes
// native document proofs, so the platform supplies that result exactly once.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_project"]
extern "system" fn project(
    _: Env,
    _: Object,
    file: u8,
    old: u8,
    new: u8,
    proof: u8,
    metadata: u8,
    missing: u8,
    same_row: u8,
    waveform: u8,
    revision: u8,
) -> i32 {
    let action = reverb_ui::library_catalog::same_action(old != 0, new != 0, proof != 0, metadata != 0);
    let mut policy = match (old != 0, new != 0) {
        (true, true) if action => SAME_ASSET | KEEP_METADATA,
        (true, true) => 0,
        (false, false) if action => SAME_ASSET | KEEP_METADATA,
        (false, _) => SAME_ASSET | KEEP_METADATA, // bootstrap
        (true, false) if file != 0 => SAME_ASSET | KEEP_METADATA, // transient stat failure
        (true, false) => KEEP_METADATA,           // provider cannot prove the previous revision
    };
    if action {
        policy |= SAME_ACTION;
        if waveform != 0 && revision != 0 {
            policy |= CHECK_WAVEFORM;
        }
    }
    if missing == 0 && policy & KEEP_METADATA != 0 {
        policy |= KEEP_SEEN;
        // The platform scan may hand back the same immutable row. A partial
        // cache still needs clearing and a complete one still needs validation.
        if same_row != 0 && ((waveform == 0 && revision == 0) || policy & CHECK_WAVEFORM != 0) {
            policy |= REUSE_ROW;
        }
    }
    policy
}

// Absence records its first observation only. Unavailability never edits the
// catalog or admits a waveform/identity check as though the row were present.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_observe"]
extern "system" fn observe(_: Env, _: Object, present: u8, missing: u8, was_missing: u8) -> i32 {
    match (present != 0, missing != 0, was_missing != 0) {
        (true, false, false) => 1,
        (true, false, true) => 2,
        (false, true, false) => 3,
        _ => 0,
    }
}

// Preserve field spelling (including leading signs and zeroes). Path, catalog,
// rename and descriptor checks deliberately have different proof requirements.
fn fields<'a, const N: usize>(text: &'a [u16], prefix: &[u8]) -> Option<[&'a [u16]; N]> {
    let mut parts = text.split(|&c| c == 58);
    if !equal_ascii(parts.next()?, prefix) {
        return None;
    }
    let mut values: [&[u16]; N] = [&[]; N];
    for field in &mut values {
        *field = parts.next()?;
    }
    parts.next().is_none().then_some(values)
}

const CATALOG: i32 = 0;
const PATH: i32 = 1;
const RENAME: i32 = 2;
const DESCRIPTOR: i32 = 3;
const PLATFORM_DECIMAL: i32 = -1;

pub(crate) fn compare(mode: i32, before: &[u16], after: &[u16]) -> i32 {
    if mode == RENAME && fields::<2>(before, b"nio").is_some() {
        return (before == after) as i32;
    }
    let Some(a) = fields::<5>(before, b"stat") else {
        return 0;
    };
    if mode == DESCRIPTOR {
        return fields::<4>(after, b"statfd").is_some_and(|fd| a[..4] == fd) as i32;
    }
    let Some(b) = fields::<5>(after, b"stat") else {
        return 0;
    };
    if a[..2] != b[..2] {
        return 0;
    }
    if mode != RENAME && (a[2..4] != b[2..4] || (a[4] != [48] && b[4] != [48])) {
        return 0;
    }
    // Non-ASCII numbers use the running Android version's Character.digit table.
    let decimal = |s: &[u16]| s.iter().all(|&c| c < 128);
    if !decimal(a[4]) || !decimal(b[4]) {
        return PLATFORM_DECIMAL;
    }
    let (x, y) = (number(a[4]), number(b[4]));
    match mode {
        RENAME => {
            // Rename alone tolerates unknown/legacy birth times and ctime changes.
            let (x, y) = (x.unwrap_or(0), y.unwrap_or(0));
            (x == 0 || y == 0 || x == y) as i32
        }
        CATALOG | PATH if x.is_some() && y.is_some() => {
            if mode == CATALOG {
                for key in &a[..4] {
                    if !decimal(key) {
                        return PLATFORM_DECIMAL;
                    }
                    if number(key).is_none() {
                        return 0;
                    }
                }
            }
            1
        }
        _ => 0,
    }
}

#[export_name = "Java_app_smallthingz_reverb_CatalogWire_compare"]
unsafe extern "system" fn compare_file(
    env: Env,
    _: Object,
    mode: i32,
    a: Object,
    b: Object,
) -> i32 {
    utf16(env, a, |left| {
        utf16(env, b, |right| compare(mode, left, right))
    })
    .flatten()
    .unwrap_or(0)
}

// Schema v2 introduced two ordered changes. Later versions add one each.
// Reject unknown versions rather than silently projecting a partial schema.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_migration"]
extern "system" fn migration(_: Env, _: Object, old: i32, new: i32) -> i32 {
    if old <= 0 {
        return -1;
    }
    if new < old {
        return -2;
    }
    if new > 5 {
        return -3;
    }
    [2, 2, 3, 4, 5]
        .into_iter()
        .enumerate()
        .fold(0, |steps, (index, version)| {
            steps | (i32::from(old < version && version <= new) << index)
        })
}

#[export_name = "Java_app_smallthingz_reverb_CatalogWire_core"]
extern "system" fn core_fields(
    _: Env,
    _: Object,
    named: u8,
    started: i64,
    duration: i64,
    bytes: i64,
    created: i64,
    seen: i64,
    missing: i64,
) -> u8 {
    // The sign bit also catches untyped required fields mapped to -1.
    (named != 0 && (started | duration | bytes | created | seen | missing) >= 0) as u8
}

// A missing legacy spelling is fine. A malformed one is not, even with a
// valid new code: never choose an authority for a contradictory catalog row.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_storage"]
unsafe extern "system" fn storage(env: Env, _: Object, code: i32, legacy: Object) -> i32 {
    let known = (1..=3).contains(&code);
    if legacy.is_null() {
        return if known { code } else { 0 };
    }
    utf16(env, legacy, |value| {
        let old = if equal_ascii(value, b"FILE") {
            1
        } else if equal_ascii(value, b"DOCUMENT") {
            2
        } else if equal_ascii(value, b"MEDIASTORE") {
            3
        } else if value.iter().any(|&c| c >= 128) {
            return PLATFORM_DECIMAL;
        } else {
            match number(value) {
                Some(n @ 1..=3) => n as i32,
                _ => return 0,
            }
        };
        if known && old != code {
            0
        } else {
            old
        }
    })
    .unwrap_or(0)
}

// Static SQL syntax only; directory values are still bound by SQLite.
// Produce one string without a list, intermediate placeholders or builder.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_outside"]
unsafe extern "system" fn outside(env: Env, _: Object, count: i32) -> Object {
    if !(1..=900).contains(&count) {
        return core::ptr::null_mut();
    }
    const PREFIX: &[u8] = b"directoryId NOT IN (";
    let mut sql = [b'?' as u16; PREFIX.len() + 900 * 3];
    for (unit, byte) in sql.iter_mut().zip(PREFIX) {
        *unit = u16::from(*byte);
    }
    let end = PREFIX.len() + count as usize * 3;
    for arg in sql[PREFIX.len()..end].chunks_exact_mut(3) {
        arg[1] = b',' as u16;
        arg[2] = b' ' as u16;
    }
    sql[end - 2] = b')' as u16;
    ((**env).new_string)(env, sql.as_ptr(), (end - 1) as i32)
}

// A pinned descriptor proof requires exactly five signed decimal stat fields,
// including the timestamps. Do not conflate rename compatibility with authority.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_pinned"]
unsafe extern "system" fn pinned(env: Env, _: Object, raw: Object) -> i32 {
    utf16(env, raw, |value| {
        let Some(parts) = fields::<5>(value, b"stat") else {
            return 0;
        };
        if value.iter().any(|&c| c >= 128) {
            return PLATFORM_DECIMAL;
        }
        i32::from(parts.into_iter().all(|part| number(part).is_some()))
    })
    .unwrap_or(0)
}

// Missing, present and unknown must remain distinct. Positive evidence permits
// a replay attempt, not deletion: every effect still requires fresh authority.
#[export_name = "Java_app_smallthingz_reverb_DeletionWire_replay"]
extern "system" fn replay(_: Env, _: Object, present: u8, missing: u8, evidence: u8) -> i32 {
    match (present != 0, missing != 0, evidence != 0) {
        (true, false, true) => 1,
        (false, true, _) => 2,
        _ => 0,
    }
}

const HEX: &[u8; 16] = b"0123456789abcdef";

fn digits(byte: u8) -> [u8; 2] {
    [HEX[(byte >> 4) as usize], HEX[(byte & 15) as usize]]
}

// Fixed scratch covers digests in one call, with no temporary JVM CharArray.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_hex"]
unsafe extern "system" fn hex(
    env: Env,
    _: Object,
    bytes: Object,
    offset: i32,
    count: i32,
) -> Object {
    let j = &**env;
    if bytes.is_null()
        || !(0..=128).contains(&count)
        || offset < 0
        || offset > (j.get_array_length)(env, bytes) - count
    {
        return core::ptr::null_mut();
    }
    let mut raw = [0u8; 128];
    if count != 0 {
        (j.get_byte_region)(env, bytes, offset, count, raw.as_mut_ptr().cast());
        if (j.exception_check)(env) != 0 {
            return core::ptr::null_mut();
        }
    }
    let mut out = [0u16; 256];
    for (i, &byte) in raw[..count as usize].iter().enumerate() {
        let [hi, lo] = digits(byte);
        out[2 * i] = u16::from(hi);
        out[2 * i + 1] = u16::from(lo);
    }
    (j.new_string)(env, out.as_ptr(), count * 2)
}

// Compare the stable read directly against the stored spelling. A malformed
// length is never a match. Non-ASCII case folding stays with the platform.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_digest"]
unsafe extern "system" fn digest(env: Env, _: Object, expected: Object, bytes: Object) -> i32 {
    let j = &**env;
    if expected.is_null()
        || bytes.is_null()
        || (j.get_string_length)(env, expected) != 64
        || (j.get_array_length)(env, bytes) != 32
    {
        return 0;
    }
    let mut raw = [0u8; 32];
    (j.get_byte_region)(env, bytes, 0, 32, raw.as_mut_ptr().cast());
    if (j.exception_check)(env) != 0 {
        return 0;
    }
    let mut stored = [0u16; 64];
    (j.get_string_region)(env, expected, 0, 64, stored.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        return 0;
    }
    for (byte, pair) in raw.into_iter().zip(stored.chunks_exact(2)) {
        if pair[0] | pair[1] >= 128 {
            return -1;
        }
        let [hi, lo] = digits(byte);
        if !hi.eq_ignore_ascii_case(&(pair[0] as u8)) || !lo.eq_ignore_ascii_case(&(pair[1] as u8))
        {
            return 0;
        }
    }
    1
}

// Keep SQLite in the Android framework. These are the exact legacy SQL expressions;
// a NUL separator is only an internal JNI framing byte, never passed to SQLite.
macro_rules! catalog_text {
    ($col:literal, $limit:literal) => {
        concat!("CASE WHEN typeof(", $col, ") = 'text' THEN substr(",
            $col, ", 1, ", $limit, ") ELSE NULL END AS ", $col)
    };
}
macro_rules! catalog_integer {
    ($col:literal, $invalid:literal) => {
        concat!("CASE WHEN typeof(", $col, ") = 'integer' THEN ", $col,
            " ELSE ", $invalid, " END AS ", $col)
    };
}
macro_rules! catalog_projection {
    ($wave:expr, $rev:expr) => {
        concat!(
            catalog_text!("id", "32769"), "\0",
            catalog_text!("displayName", "32769"), "\0",
            catalog_text!("mimeType", "32769"), "\0",
            catalog_integer!("startedAtMillis", "-1"), "\0",
            catalog_integer!("durationMillis", "-1"), "\0",
            catalog_integer!("sizeBytes", "-1"), "\0",
            catalog_text!("codecSummary", "32769"), "\0",
            "CASE WHEN typeof(storageType) = 'null' THEN NULL ",
            "WHEN typeof(storageType) = 'text' THEN substr(storageType, 1, 32769) ",
            "ELSE '__invalid_storage_type__' END AS storageType", "\0",
            catalog_integer!("storageTypeCode", "9223372036854775807"), "\0",
            catalog_text!("directoryId", "32769"), "\0",
            catalog_text!("fileIdentity", "32769"), "\0",
            $wave, "\0", $rev, "\0",
            catalog_integer!("createdAtMillis", "-1"), "\0",
            catalog_integer!("lastSeenAtMillis", "-1"), "\0",
            "CASE WHEN typeof(missingSinceMillis) = 'null' THEN NULL ",
            "WHEN typeof(missingSinceMillis) = 'integer' THEN missingSinceMillis ",
            "ELSE -1 END AS missingSinceMillis")
    };
}

macro_rules! catalog_order {
    () => {
        concat!(
            "CASE WHEN typeof(startedAtMillis) = 'integer' THEN startedAtMillis ELSE -1 END DESC, ",
            "CASE WHEN typeof(createdAtMillis) = 'integer' THEN createdAtMillis ELSE -1 END DESC")
    };
}

const CATALOG_SCHEMA: &str = "CREATE TABLE IF NOT EXISTS recordings (
    id TEXT PRIMARY KEY NOT NULL,
    displayName TEXT NOT NULL,
    mimeType TEXT NOT NULL,
    startedAtMillis INTEGER NOT NULL,
    durationMillis INTEGER NOT NULL,
    sizeBytes INTEGER NOT NULL,
    codecSummary TEXT NOT NULL,
    storageType TEXT NOT NULL DEFAULT '',
    storageTypeCode INTEGER NOT NULL,
    directoryId TEXT NOT NULL,
    fileIdentity TEXT NOT NULL,
    waveformData TEXT NOT NULL,
    waveformRevision TEXT NOT NULL,
    createdAtMillis INTEGER NOT NULL,
    lastSeenAtMillis INTEGER NOT NULL,
    missingSinceMillis INTEGER
)";

const CATALOG_SQL: [&str; 11] = [
    CATALOG_SCHEMA,
    // Publish both type-guarded index replacements before retiring raw-order indexes.
    concat!("CREATE INDEX IF NOT EXISTS recordings_catalog_order_idx ON recordings (",
        catalog_order!(), ")\0",
        "CREATE INDEX IF NOT EXISTS recordings_directory_catalog_order_idx ON recordings (directoryId, ",
        catalog_order!(), ")\0",
        "DROP INDEX IF EXISTS recordings_started_created_idx\0",
        "DROP INDEX IF EXISTS recordings_directory_started_created_idx"),
    catalog_projection!(catalog_text!("waveformData", "4097"), catalog_text!("waveformRevision", "32769")),
    catalog_projection!("NULL AS waveformData", "NULL AS waveformRevision"),
    "ALTER TABLE recordings ADD COLUMN lastSeenAtMillis INTEGER NOT NULL DEFAULT 0\0UPDATE recordings SET lastSeenAtMillis = createdAtMillis",
    "ALTER TABLE recordings ADD COLUMN missingSinceMillis INTEGER",
    "ALTER TABLE recordings ADD COLUMN fileIdentity TEXT NOT NULL DEFAULT ''",
    "ALTER TABLE recordings ADD COLUMN waveformData TEXT NOT NULL DEFAULT ''\0ALTER TABLE recordings ADD COLUMN waveformRevision TEXT NOT NULL DEFAULT ''",
    concat!("ALTER TABLE recordings ADD COLUMN storageTypeCode INTEGER NOT NULL DEFAULT 0\0",
        "UPDATE recordings SET storageTypeCode = CASE storageType WHEN 'FILE' THEN 1 ",
        "WHEN 'DOCUMENT' THEN 2 WHEN 'MEDIASTORE' THEN 3 ELSE CAST(storageType AS INTEGER) END"),
    catalog_order!(),
    concat!("id = ? AND storageTypeCode = ? AND fileIdentity = ? AND sizeBytes = ? AND durationMillis = ?",
        " AND missingSinceMillis IS NULL"),
];

const fn longest_catalog_sql() -> usize {
    let mut longest = 0;
    let mut i = 0;
    while i < CATALOG_SQL.len() {
        if CATALOG_SQL[i].len() > longest {
            longest = CATALOG_SQL[i].len();
        }
        i += 1;
    }
    longest
}

#[export_name = "Java_app_smallthingz_reverb_CatalogWire_sql"]
unsafe extern "system" fn sql(env: Env, _: Object, kind: i32) -> Object {
    let Some(text) = CATALOG_SQL.get(kind as usize) else {
        return core::ptr::null_mut();
    };
    let mut units = [0u16; longest_catalog_sql()];
    for (unit, byte) in units.iter_mut().zip(text.bytes()) {
        *unit = u16::from(byte);
    }
    ((**env).new_string)(env, units.as_ptr(), text.len() as i32)
}

// The adapter owns no paths after this synchronous call. Every observation,
// copy, and durability barrier must finish before the next effect can start.
#[repr(i32)]
#[derive(Clone, Copy)]
enum DatabaseEffect {
    PrepareRoot,
    FindDestination,
    OpenStaging,
    VerifyRoot,
    VerifyStaging,
    SyncRoot,
    HashSource,
    Copy,
    VerifyCopy,
    ReopenSourceList,
    RecheckSource,
    SyncStaging,
    Publish,
    VerifyPublished,
    VerifyDurable,
}

fn preserve_database(count: i32, mut apply: impl FnMut(DatabaseEffect, i32) -> bool) -> bool {
    if !(1..=4).contains(&count) {
        return false;
    }
    use DatabaseEffect::*;
    macro_rules! effects {
        ($row:expr; $($op:expr),+) => {
            $(if !apply($op, $row) { return false; })+
        };
    }
    effects!(-1; PrepareRoot, VerifyRoot, FindDestination, VerifyRoot, OpenStaging, SyncRoot, VerifyRoot, VerifyStaging);
    for row in 0..count {
        effects!(row; HashSource);
    }
    for row in 0..count {
        effects!(-1; VerifyRoot, VerifyStaging);
        effects!(row; Copy);
        effects!(-1; VerifyRoot, VerifyStaging);
        effects!(row; VerifyCopy);
    }
    effects!(-1; ReopenSourceList);
    for row in 0..count {
        effects!(row; RecheckSource);
    }
    effects!(-1; VerifyRoot, VerifyStaging, SyncStaging, VerifyRoot, VerifyStaging, Publish,
        VerifyRoot, VerifyPublished, SyncRoot, VerifyRoot, VerifyDurable);
    true
}

#[export_name = "Java_app_smallthingz_reverb_CatalogWire_preserve"]
unsafe extern "system" fn preserve(
    env: Env,
    _: Object,
    count: i32,
    callback: Object,
) -> u8 {
    use crate::jni::Value;
    if callback.is_null() || !(1..=4).contains(&count) {
        return 0;
    }
    let j = &**env;
    let class = (j.get_object_class)(env, callback);
    if class.is_null() {
        return 0;
    }
    let method = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(II)I".as_ptr());
    (j.delete_local_ref)(env, class);
    if method.is_null() {
        return 0;
    }
    preserve_database(count, |op, row| {
        let args = [Value { int: op as i32 }, Value { int: row }];
        let completed = (j.call_int_a)(env, callback, method, args.as_ptr());
        (j.exception_check)(env) == 0 && completed == 1
    }) as u8
}

#[test]
fn shared_action_projection_preserves_all_previous_catalog_bits() {
    for facts in 0..512u32 {
        let bit = |i: u32| ((facts >> i) & 1) as u8;
        let (file, old, new, proof, metadata, missing, same_row, waveform, revision) =
            (bit(0), bit(1), bit(2), bit(3), bit(4), bit(5), bit(6), bit(7), bit(8));
        let mut reference = match (old != 0, new != 0) {
            (true, true) if proof != 0 => SAME_ASSET | SAME_ACTION | KEEP_METADATA,
            (true, true) => 0,
            (false, false) if metadata != 0 => SAME_ASSET | SAME_ACTION | KEEP_METADATA,
            (false, _) => SAME_ASSET | KEEP_METADATA,
            (true, false) if file != 0 => SAME_ASSET | KEEP_METADATA,
            (true, false) => KEEP_METADATA,
        };
        if reference & SAME_ACTION != 0 && waveform != 0 && revision != 0 {
            reference |= CHECK_WAVEFORM;
        }
        if missing == 0 && reference & KEEP_METADATA != 0 {
            reference |= KEEP_SEEN;
            if same_row != 0 && ((waveform == 0 && revision == 0) || reference & CHECK_WAVEFORM != 0) {
                reference |= REUSE_ROW;
            }
        }
        assert_eq!(reference, project(core::ptr::null_mut(), core::ptr::null_mut(),
            file, old, new, proof, metadata, missing, same_row, waveform, revision));
    }
}
