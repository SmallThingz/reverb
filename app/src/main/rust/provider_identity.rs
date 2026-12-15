use crate::utf16::{equal_ascii, number, utf16};
use crate::jni::{Env, Object};
use core::ops::Range;

const DOCUMENT: u8 = 2;
const MEDIASTORE: u8 = 3;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Revision {
    Unknown,
    Date,
    Generation,
}

#[derive(Debug, PartialEq, Eq)]
struct Identity<'a> {
    storage: u8,
    id: &'a [u16],
    size: i64,
    revision: i64,
    tag: Revision,
}

fn blank(chars: &[u16]) -> bool {
    chars.iter().all(|&c| {
        matches!(c, 9..=13 | 28..=32 | 0xa0 | 0x1680 |
        0x2000..=0x200a | 0x2028..=0x2029 | 0x202f | 0x205f | 0x3000)
    })
}

fn legacy_date(token: i64) -> bool {
    token > 0 && (token % 1000 == 0 || token == i64::MAX)
}

fn parse(chars: &[u16]) -> Option<Identity<'_>> {
    let mut fields = chars.split(|&c| c == 58);
    if !equal_ascii(fields.next()?, b"provider") {
        return None;
    }
    let kind = fields.next()?;
    let storage = if equal_ascii(kind, b"DOCUMENT") || number(kind) == Some(2) {
        DOCUMENT
    } else if equal_ascii(kind, b"MEDIASTORE") || number(kind) == Some(3) {
        MEDIASTORE
    } else {
        return None;
    };
    let id = fields.next()?;
    if blank(id) {
        return None;
    }
    let size = number(fields.next()?)?;
    let revision = number(fields.next()?)?;
    if size < 0 || revision <= 0 {
        return None;
    }
    let tag = match fields.next() {
        None => Revision::Unknown,
        Some(v) if storage == MEDIASTORE && equal_ascii(v, b"date") => Revision::Date,
        Some(v)
            if storage == MEDIASTORE && legacy_date(revision) && equal_ascii(v, b"generation") =>
        {
            Revision::Generation
        }
        _ => return None,
    };
    if fields.next().is_some() {
        return None;
    }
    Some(Identity {
        storage,
        id,
        size,
        revision,
        tag,
    })
}

fn active_revision(i: &Identity<'_>) -> Revision {
    if i.tag == Revision::Unknown && !legacy_date(i.revision) {
        Revision::Generation
    } else {
        i.tag
    }
}

fn canonical_id(id: &[u16]) -> bool {
    fn alphabet(c: u16) -> Option<u16> {
        match c {
            65..=90 => Some(c - 65),
            97..=122 => Some(c - 97 + 26),
            48..=57 => Some(c - 48 + 52),
            45 => Some(62),
            95 => Some(63),
            _ => None,
        }
    }
    let Some((&last, head)) = id.split_last() else {
        return false;
    };
    let Some(last) = alphabet(last) else {
        return false;
    };
    let good_tail = match id.len() % 4 {
        0 => true,
        2 => last & 15 == 0,
        3 => last & 3 == 0,
        _ => false,
    };
    good_tail && head.iter().all(|&c| alphabet(c).is_some())
}

pub(crate) fn compare(op: i32, before: &[u16], after: &[u16]) -> bool {
    let (Some(a), Some(mut b)) = (parse(before), parse(after)) else {
        return false;
    };
    match op {
        0 => a == b,
        1 => a.storage == b.storage && a.id == b.id,
        2 => {
            a.storage == MEDIASTORE
                && b.storage == MEDIASTORE
                && active_revision(&a) != active_revision(&b)
        }
        3 => {
            if a.storage != MEDIASTORE
                || a.tag != Revision::Unknown
                || b.tag == Revision::Unknown
                || !legacy_date(a.revision)
            {
                return false;
            }
            b.tag = Revision::Unknown;
            a == b
        }
        4 => a != b && canonical_id(a.id) && canonical_id(b.id),
        _ => false,
    }
}

fn document_id(chars: &[u16]) -> Option<Range<usize>> {
    let i = parse(chars)?;
    if i.storage != DOCUMENT {
        return None;
    }
    let start = chars
        .splitn(3, |&c| c == 58)
        .take(2)
        .map(|part| part.len() + 1)
        .sum::<usize>();
    Some(start..start + i.id.len())
}

#[no_mangle]
pub unsafe extern "system" fn Java_app_smallthingz_reverb_ProviderIdentityPolicy_compare(
    env: Env,
    _: Object,
    op: i32,
    before: Object,
    after: Object,
) -> u8 {
    utf16(env, before, |a| utf16(env, after, |b| compare(op, a, b)))
        .flatten()
        .unwrap_or(false) as u8
}

#[no_mangle]
pub unsafe extern "system" fn Java_app_smallthingz_reverb_ProviderIdentityPolicy_valid(
    env: Env,
    _: Object,
    raw: Object,
) -> u8 {
    utf16(env, raw, |chars| {
        parse(chars).is_some_and(|i| canonical_id(i.id))
    })
    .unwrap_or(false) as u8
}

#[no_mangle]
pub unsafe extern "system" fn Java_app_smallthingz_reverb_ProviderIdentityPolicy_documentId(
    env: Env,
    _: Object,
    raw: Object,
) -> i64 {
    utf16(env, raw, |chars| {
        document_id(chars).map(|r| ((r.start as i64) << 32) | r.end as i64)
    })
    .flatten()
    .unwrap_or(-1)
}
