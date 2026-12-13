//! A scan may repair display metadata without proving that an old selection,
//! cached waveform or destructive action still refers to the same bytes.
use crate::jni::{Env, Object};
use crate::utf16::{equal_ascii, number, utf16};

const SAME_ASSET: i32 = 1;
const SAME_ACTION: i32 = 2;
const KEEP_METADATA: i32 = 4;
const KEEP_SEEN: i32 = 8;

// Rows already share id and storage. A provider's identity comparison includes
// native document proofs, so the platform supplies that result exactly once.
#[export_name = "Java_app_smallthingz_reverb_CatalogWire_reconcile"]
extern "system" fn reconcile(
    _: Env,
    _: Object,
    file: u8,
    old: u8,
    new: u8,
    proof: u8,
    metadata: u8,
    missing: u8,
) -> i32 {
    let mut policy = match (old != 0, new != 0) {
        (true, true) if proof != 0 => SAME_ASSET | SAME_ACTION | KEEP_METADATA,
        (true, true) => 0,
        (false, false) if metadata != 0 => SAME_ASSET | SAME_ACTION | KEEP_METADATA,
        (false, _) => SAME_ASSET | KEEP_METADATA, // bootstrap
        (true, false) if file != 0 => SAME_ASSET | KEEP_METADATA, // transient stat failure
        (true, false) => KEEP_METADATA,           // provider cannot prove the previous revision
    };
    if missing == 0 && policy & KEEP_METADATA != 0 {
        policy |= KEEP_SEEN;
    }
    policy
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

fn compare(mode: i32, before: &[u16], after: &[u16]) -> i32 {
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
