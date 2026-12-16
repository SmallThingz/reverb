//! Lexical admission only. Nothing here grants filesystem or pin authority.
use crate::jni::{Env, Object};
use crate::utf16::{equal_ascii, utf16_bounded};

fn owner(chars: &[u16]) -> bool {
    chars.len() == 36
        && chars.iter().enumerate().all(|(i, &c)| match i {
            8 | 13 | 18 | 23 => c == 45,
            _ => matches!(c, 48..=57 | 97..=102),
        })
}

pub(crate) fn pin(chars: &[u16]) -> bool {
    (5..=9).contains(&chars.len())
        && equal_ascii(&chars[..4], b"pcm-")
        && chars[4..].iter().all(|c| (48..=57).contains(c))
}

fn chunk_id(id: &[u16]) -> bool {
    (1..=10).contains(&id.len())
        && (id.len() == 1 || id[0] != 48)
        && id.iter().all(|c| (48..=57).contains(c))
        && (id.len() < 10
            || id
                .iter()
                .copied()
                .le(b"4294967295".iter().copied().map(u16::from)))
}

// Same absolute, already-normalized Unix paths as File.normalize(). Leading
// ".." survives Kotlin normalization, but ".." after any real component doesn't.
// A first segment ending in ':' would turn the tail into a rooted drive path.
fn source(path: &[u16]) -> bool {
    let Some((&47, tail)) = path.split_first() else {
        return false;
    };
    let mut parts = tail.split(|&c| c == 47);
    if !chunk_id(parts.next_back().unwrap_or_default())
        || !equal_ascii(parts.next_back().unwrap_or_default(), b"chunks")
    {
        return false;
    }
    let mut leading = true;
    for (i, part) in parts.enumerate() {
        if part.is_empty()
            || part == [46]
            || (i == 0 && part.last() == Some(&58))
            || part.iter().any(|c| matches!(c, 10 | 13))
        {
            return false;
        }
        if part == [46, 46] {
            if !leading {
                return false;
            }
        } else {
            leading = false;
        }
    }
    true
}

#[export_name = "Java_app_smallthingz_reverb_SaveSegmentWire_validName"]
unsafe extern "system" fn valid_name(env: Env, _: Object, name: Object, kind: i32) -> u8 {
    let (max, valid): (usize, fn(&[u16]) -> bool) = match kind {
        0 => (36, owner),
        1 => (42, |text| {
            text.len() == 42 && equal_ascii(&text[..6], b"batch-") && owner(&text[6..])
        }),
        2 => (9, pin),
        3 => (10, chunk_id),
        4 => (8192, source),
        _ => return 0,
    };
    utf16_bounded(env, name, max, valid).unwrap_or(false) as u8
}

#[export_name = "Java_app_smallthingz_reverb_SaveSegmentWire_validProof"]
unsafe extern "system" fn valid_proof(
    env: Env,
    _: Object,
    name: Object,
    identity: Object,
    offset: i64,
    bytes: i64,
    directory_len: i32,
    store_len: i32,
) -> u8 {
    (offset >= 0
        && bytes > 0
        && offset.checked_add(bytes).is_some()
        && (1..=512).contains(&directory_len)
        && (1..=512).contains(&store_len)
        && utf16_bounded(env, name, 9, pin) == Some(true)
        && utf16_bounded(env, identity, 512, |id| {
            id.len() >= 5 && equal_ascii(&id[..5], b"stat:")
        }) == Some(true)) as u8
}
