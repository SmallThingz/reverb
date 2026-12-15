//! Recording admission over raw paths from the platform's URI parser.
//! All authority and provider operations remain with the Android owner.
use crate::{
    jni::{Env, Object},
    utf16::{blank, equal_ascii, number, utf16},
};
use core::ptr::null_mut;

fn unreserved(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b"_-!.~'()*".contains(&b)
}

fn hex(c: u16, canonical: bool) -> Option<u8> {
    Some(match c {
        48..=57 => c - 48,
        65..=70 => c - 55,
        97..=102 if !canonical => c - 87,
        _ => return None,
    } as u8)
}

// Caller has already used java.net.URI for the envelope and its escape grammar.
fn escaped(input: &mut &[u16], canonical: bool) -> Option<u8> {
    let [37, hi, lo, rest @ ..] = *input else { return None };
    let byte = hex(*hi, canonical)? << 4 | hex(*lo, canonical)?;
    *input = rest;
    Some(byte)
}

#[derive(Default)]
struct Canonical {
    nonblank: bool,
    nul: bool,
}

fn canonical(mut input: &[u16]) -> Option<Canonical> {
    if input.is_empty() { return None; }
    let mut state = Canonical::default();
    while let Some((&first, rest)) = input.split_first() {
        if first != 37 {
            if first > 127 || !unreserved(first as u8) { return None; }
            state.nonblank = true;
            input = rest;
            continue;
        }
        let lead = escaped(&mut input, true)?;
        if unreserved(lead) { return None; } // A byte Android would have left unescaped.
        let width = match lead {
            0..=127 => {
                state.nul |= lead == 0;
                state.nonblank |= !blank(u16::from(lead));
                continue;
            }
            0xc2..=0xdf => 2,
            0xe0..=0xef => 3,
            0xf0..=0xf4 => 4,
            _ => return None,
        };
        let mut bytes = [lead, 0, 0, 0];
        for b in &mut bytes[1..width] {
            *b = escaped(&mut input, true)?;
        }
        let cp = core::str::from_utf8(&bytes[..width]).ok()?.chars().next()? as u32;
        state.nonblank |= cp > u16::MAX.into() || !blank(cp as u16);
    }
    Some(state)
}

fn document_path(path: &[u16]) -> Option<(&[u16], Option<&[u16]>)> {
    let mut parts = path.split(|&c| c == 47);
    if !parts.next()?.is_empty() || !equal_ascii(parts.next()?, b"tree") { return None; }
    let tree = parts.next()?;
    match parts.next() {
        None => Some((tree, None)),
        Some(kind) if equal_ascii(kind, b"document") => {
            let document = parts.next()?;
            parts.next().is_none().then_some((tree, Some(document)))
        }
        _ => None,
    }
}

fn document_scope(path: &[u16]) -> Option<(&[u16], bool)> {
    let (tree, document) = document_path(path)?;
    canonical(tree)?;
    if let Some(id) = document { canonical(id)?; }
    Some((tree, document.is_some()))
}

fn media_path(path: &[u16]) -> bool {
    let mut parts = path.split(|&c| c == 47);
    let [Some(root), Some(volume), Some(audio), Some(media), Some(id), None] =
        core::array::from_fn(|_| parts.next()) else { return false };
    let negative = id.first() == Some(&45);
    let digits = if negative { &id[1..] } else { id };
    // The released check compared Kotlin's parsed signed Long back to its ASCII spelling.
    root.is_empty() && volume.iter().any(|&c| !blank(c)) && equal_ascii(audio, b"audio")
        && equal_ascii(media, b"media") && !digits.is_empty()
        && (digits[0] != 48 || digits.len() == 1 && !negative)
        && digits.iter().all(|&c| (48..=57).contains(&c)) && number(id).is_some()
}

// Ordinary validation and canonical normalization allocate nothing natively.
// Preserve the legacy unbounded spelling path with checked temporary storage,
// not a new length limit. Java results are copied before these buffers are freed.
fn scratch<T>(length: usize, run: impl FnOnce(&mut [u16]) -> Option<T>) -> Option<T> {
    if length <= 384 {
        let mut local = [0u16; 384];
        return run(&mut local[..length]);
    }
    extern "C" { fn calloc(count: usize, size: usize) -> Object; fn free(ptr: Object); }
    struct Temporary(*mut u16);
    impl Drop for Temporary {
        fn drop(&mut self) { unsafe { free(self.0.cast()) } }
    }
    if length > isize::MAX as usize / 2 { return None; }
    let storage = Temporary(unsafe { calloc(length, 2).cast() });
    if storage.0.is_null() { return None; }
    run(unsafe { core::slice::from_raw_parts_mut(storage.0, length) })
}

fn decoded_bytes(mut id: &[u16], bytes: &mut [u8]) -> Option<usize> {
    let mut length = 0;
    while let Some((&c, rest)) = id.split_first() {
        if c == 37 {
            *bytes.get_mut(length)? = escaped(&mut id, false)?;
            length += 1;
        } else {
            let scalar = if (0xd800..=0xdbff).contains(&c) {
                if let Some((&lo @ 0xdc00..=0xdfff, tail)) = rest.split_first() {
                    id = tail;
                    char::from_u32(0x1_0000 + ((u32::from(c) - 0xd800) << 10) + (u32::from(lo) - 0xdc00))?
                } else {
                    id = rest;
                    '?' // Legacy StandardCharsets.UTF_8 encoder replacement, not U+FFFD.
                }
            } else {
                id = rest;
                char::from_u32(c.into()).unwrap_or('?')
            };
            let mut buf = [0; 4];
            let chunk = scalar.encode_utf8(&mut buf).as_bytes();
            let end = length + chunk.len();
            bytes.get_mut(length..end)?.copy_from_slice(chunk);
            length = end;
        }
    }
    Some(length)
}

fn canonicalize<T>(
    path: &[u16],
    original: T,
    publish: impl FnOnce(&[u16]) -> T,
) -> Option<T> {
    let (id, None) = document_path(path)? else { return None };
    if let Some(state) = canonical(id) {
        return (state.nonblank && !state.nul).then_some(original);
    }
    scratch(id.len().checked_mul(3)?.div_ceil(2), |storage| {
        let (_, bytes, _) = unsafe { storage.align_to_mut::<u8>() };
        let length = decoded_bytes(id, bytes)?;
        let bytes = &bytes[..length];
        let decoded = core::str::from_utf8(bytes).ok()?;
        if bytes.contains(&0) || decoded.encode_utf16().all(blank) { return None; }
        let escaped_count = bytes.iter().filter(|&&b| !unreserved(b)).count();
        let length = bytes.len().checked_add(escaped_count.checked_mul(2)?)?.checked_add(6)?;
        i32::try_from(length).ok()?;
        scratch(length, |out| {
            out[..6].copy_from_slice(&[47, 116, 114, 101, 101, 47]);
            let mut pos = 6;
            for &b in bytes {
                if unreserved(b) {
                    out[pos] = u16::from(b);
                    pos += 1;
                } else {
                    let digits = b"0123456789ABCDEF";
                    out[pos..pos + 3].copy_from_slice(&[37, u16::from(digits[(b >> 4) as usize]),
                        u16::from(digits[(b & 15) as usize])]);
                    pos += 3;
                }
            }
            Some(publish(out))
        })
    })
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_recordingStoragePath"]
pub unsafe extern "system" fn path(env: Env, _: Object, raw: Object, tree: Object, mode: i32) -> i32 {
    utf16(env, raw, |path| {
        if mode == 2 && tree.is_null() { return i32::from(media_path(path)); }
        if mode != 1 { return 0; }
        let Some((id, document)) = document_scope(path) else { return 0 };
        if tree.is_null() { return if document { 2 } else { 1 }; }
        if !document { return 0; }
        if utf16(env, tree, |tree| document_scope(tree) == Some((id, false))).unwrap_or(false) {
            2
        } else {
            0
        }
    }).unwrap_or(0)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_canonicalStorageTreePath"]
pub unsafe extern "system" fn canonical_tree_path(env: Env, _: Object, raw: Object) -> Object {
    utf16(env, raw, |path| canonicalize(path, raw, |out| {
        ((**env).new_string)(env, out.as_ptr(), out.len() as i32)
    })).flatten().unwrap_or(null_mut())
}
