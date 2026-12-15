//! The durable receipt grammar. Kotlin supplies only platform codecs and model constructors.
//! No mutation, references or direct buffers outlive a read. In particular, hints never
//! share a return type with a receipt and can neither manufacture nor upgrade authority.
use crate::{
    deletion_wire,
    jni::{Env, Object, Value},
    journal_wire::{cleanup_row, publication, uuid},
    recording_name::accepts,
    utf16::{blank, number, utf16},
};
use core::{ffi::CStr, ptr::null_mut};

const CLEANUP: i32 = 1;
const STAGE: i32 = 2;
const DELETION: i32 = 3;
const COPY: i32 = 4;
const SUPPRESSION: i32 = 5;
const JOB_HINT: i32 = 6;
const DELETION_HINT: i32 = 7;
const TORN_FILE: i32 = 8;

fn mask(fields: &[u8]) -> i32 {
    fields.iter().fold(0, |v, bit| v | (1 << bit))
}

// [version:8, Base64 fields:12, present fields:12]. Field numbers follow the
// stored column order excluding the leading version. Missing optional fields
// may require empty columns (cleanup, copy) or no separator at all (staging).
#[export_name = "Java_app_smallthingz_reverb_StorageReceipts_layout"]
extern "system" fn layout(_: Env, _: Object, kind: i32, source: i32, present: i32, filled: i32) -> i32 {
    let row = |version: i32, count: u8, encoded: &[u8]| version << 24 | mask(encoded) << 12 | ((1 << count) - 1);
    match kind {
        CLEANUP => row(3, 6, &[1, 4, 5]),
        STAGE => {
            let columns = present & mask(&[6, 7]);
            let version = if columns & (1 << 7) != 0 {
                4
            } else if columns != 0 {
                3
            } else {
                2
            };
            row(version, 6, &[1, 4, 5, 6, 7]) | columns
        }
        DELETION => {
            let has = |column: u8| u8::from(filled & (1 << column) != 0);
            let version = deletion_wire::version(
                source,
                u8::from(present & mask(&[5, 6]) != 0),
                has(5),
                has(6),
                u8::from(present & mask(&[7, 8, 9]) != 0),
                has(7) & has(8) & has(9),
            );
            match version {
                1 => row(1, 4, &[0]),
                3 => row(3, 7, &[0, 6]),
                4 => row(4, 10, &[0, 6, 8, 9]),
                _ => 0,
            }
        }
        COPY => row(1, 11, &[2, 3, 4, 5, 9, 10]),
        _ => 0,
    }
}

fn obj(object: Object) -> Value {
    Value { object }
}
fn int(int: i32) -> Value {
    Value { int }
}
fn size(high: i32, low: i32) -> Value {
    Value {
        long: (i64::from(high) << 32) | i64::from(low as u32),
    }
}
fn flag(on: bool) -> Value {
    int(i32::from_ne_bytes([u8::from(on), 0, 0, 0]))
}

#[repr(i32)]
#[derive(Clone, Copy)]
enum Text {
    Raw,
    LowerHash,
    Legacy,
    Strict,
    Uuid,
    JobHint,
    Decimal,
    AbsolutePath,
    Digits,
}

struct Reader {
    env: Env,
    owner: Object,
    class: Object,
    text: Object,
    raw: Object,
}

struct Output {
    storage: i32,
    bytes: i64,
    id: Object,
    hash: Object,
    file: Object,
    provider: Object,
    name: Object,
    job: Object,
}

impl Reader {
    unsafe fn new(env: Env, owner: Object, raw: Object) -> Option<Self> {
        let j = &**env;
        let class = (j.get_object_class)(env, owner);
        if class.is_null() {
            return None;
        }
        let text = (j.get_method_id)(
            env,
            class,
            c"text".as_ptr(),
            c"(Ljava/lang/String;III)Ljava/lang/String;".as_ptr(),
        );
        if text.is_null() {
            return None;
        }
        Some(Self {
            env,
            owner,
            class,
            text,
            raw,
        })
    }

    unsafe fn method(&self, name: &CStr, sig: &CStr) -> Option<Object> {
        let method = ((**self.env).get_method_id)(self.env, self.class, name.as_ptr(), sig.as_ptr());
        (!method.is_null()).then_some(method)
    }
    // Some(null) is a platform codec rejection (optional fields only). None
    // propagates any pending exception before *any* subsequent JNI operation.
    #[inline(never)]
    unsafe fn call(&self, method: Object, args: &[Value]) -> Option<Object> {
        let j = &**self.env;
        let value = (j.call_object_method_a)(self.env, self.owner, method, args.as_ptr());
        ((j.exception_check)(self.env) == 0).then_some(value)
    }
    unsafe fn check(&self, name: &CStr, sig: &CStr, args: &[Value]) -> Option<()> {
        let j = &**self.env;
        let result = (j.call_boolean_a)(self.env, self.owner, self.method(name, sig)?, args.as_ptr());
        ((j.exception_check)(self.env) == 0 && result != 0).then_some(())
    }
    unsafe fn valid(&self, code: i32, id: Object) -> Option<()> {
        self.check(c"validId", c"(ILjava/lang/String;)Z", &[int(code), obj(id)])
    }
    #[inline(never)]
    unsafe fn range(&self, start: i32, end: i32, op: Text) -> Option<Object> {
        self.call(self.text, &[obj(self.raw), int(start), int(end), int(op as i32)])
    }
    unsafe fn field(&self, row: &[i32], index: usize, op: Text) -> Option<Object> {
        let value = self.range(row[index - 1] + 1, row[index], op)?;
        (!value.is_null()).then_some(value)
    }

    unsafe fn output(&self, raw: &[u16], kind: i32) -> Option<Object> {
        let staging = matches!(kind, STAGE | JOB_HINT);
        if matches!(kind, SUPPRESSION | JOB_HINT) {
            let row = cleanup_row(raw, staging, true)?;
            return if staging {
                self.field(&row, 8, Text::JobHint)
            } else {
                self.field(&row, 2, Text::Legacy)
            };
        }
        let output = self.decode(raw, staging)?;
        self.construct(&output, staging)
    }

    unsafe fn decode(&self, raw: &[u16], staging: bool) -> Option<Output> {
        let row = cleanup_row(raw, staging, false)?;
        let id = self.field(&row, 2, Text::Legacy)?;
        self.valid(row[9], id)?;
        let name = if row[7] != 0 {
            let name = self.field(&row, 7, Text::Strict)?;
            utf16(self.env, name, |s| accepts(s, 3).then_some(()))??;
            name
        } else {
            null_mut()
        };
        let job = if row[8] != 0 {
            let job = self.field(&row, 8, Text::Legacy)?;
            utf16(self.env, job, |s| uuid(s).then_some(()))??;
            job
        } else {
            null_mut()
        };
        let optional = |n: usize| {
            if row[n] != 0 && row[n] > row[n - 1] + 1 {
                self.range(row[n - 1] + 1, row[n], Text::Legacy)
            } else {
                Some(null_mut())
            }
        };
        let file = optional(5)?;
        let provider = optional(6)?;
        let hash = self.field(&row, 4, Text::LowerHash)?;
        Some(Output {
            storage: row[9],
            bytes: size(row[10], row[11]).long,
            id,
            hash,
            file,
            provider,
            name,
            job,
        })
    }

    unsafe fn construct(&self, o: &Output, staging: bool) -> Option<Object> {
        self.call(self.method(c"output", c"(ZIJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;")?,
            &[flag(staging),int(o.storage),Value{long:o.bytes},obj(o.id),obj(o.hash),obj(o.file),obj(o.provider),obj(o.name),obj(o.job)])
    }

    unsafe fn hint(&self, raw: &[u16]) -> Option<Object> {
        if let [118, 49..=52, 124, tail @ ..] = raw {
            let end = tail.iter().position(|&c| c == 124).unwrap_or(tail.len()) + 3;
            return self.range(3, end as i32, Text::Legacy);
        }
        if raw.iter().copied().all(blank) {
            return None;
        }
        // Unversioned legacy entries are literal IDs, but opaque future
        // versions never become an ID. Use the runtime's Character.isDigit.
        if raw.first() == Some(&118) {
            if let Some(end) = raw.iter().position(|&c| c == 124).filter(|&n| n > 1) {
                if !self.range(1, end as i32, Text::Digits)?.is_null() {
                    return None;
                }
            }
        }
        Some(self.raw)
    }

    unsafe fn deletion(&self, raw: &[u16], torn: bool) -> Option<Object> {
        let row = deletion_wire::scan(raw, torn)?;
        let id = self.field(&row, 1, Text::Legacy)?;
        let decimal = |i| utf16(self.env, self.field(&row, i, Text::Decimal)?, number).flatten();
        let storage = |code, i| {
            if code == -1 {
                decimal(i).filter(|n| (1..=3).contains(n)).map(|n| n as i32)
            } else {
                Some(code)
            }
        };
        let source = storage(row[11], 5)?;
        if source != 0 {
            self.valid(source, id)?;
        }
        if torn {
            return (source == 1).then_some(id);
        }
        let bytes = if row[13] == 0 && row[14] == 0 {
            Value {
                long: decimal(2).filter(|&n| n > 0)?,
            }
        } else {
            size(row[13], row[14])
        };
        let hash = self.field(&row, 3, Text::LowerHash)?;
        let deleted = raw[row[3] as usize + 1] == 49;
        let target = storage(row[12], 8)?;
        let (token, key) = match source {
            0 => (null_mut(), null_mut()),
            1 => (self.field(&row, 6, Text::Uuid)?, self.field(&row, 7, Text::Legacy)?),
            _ if target != 0
                && (6..=7).all(|i| raw[row[i - 1] as usize + 1..row[i] as usize].iter().copied().all(blank)) =>
            {
                (null_mut(), null_mut())
            }
            _ => return None,
        };
        let (target_id, proof) = if target != 0 {
            let target_id = self.field(&row, 9, Text::Legacy)?;
            self.valid(target, target_id)?;
            (target_id, self.field(&row, 10, Text::Legacy)?)
        } else {
            (null_mut(), null_mut())
        };
        self.call(self.method(c"deletion", c"(IIZJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Lapp/smallthingz/reverb/PendingDeletionIntent;")?,
            &[int(source),int(target),flag(deleted),bytes,obj(id),obj(hash),obj(token),obj(key),obj(target_id),obj(proof)])
    }

    unsafe fn copy(&self, raw: &[u16]) -> Option<Object> {
        let row = publication(raw)?;
        let token = self.field(&row, 1, Text::Raw)?;
        let purpose = i32::from(raw[row[1] as usize + 1] - 48);
        let source = self.field(&row, 3, Text::AbsolutePath)?;
        let name = self.field(&row, 4, Text::Strict)?;
        let target = self.field(&row, 5, Text::AbsolutePath)?;
        let restore = purpose == 3;
        utf16(self.env, name, |s| {
            accepts(s, if restore { 1 } else { 4 }).then_some(())
        })??;
        utf16(self.env, source, |a| {
            utf16(self.env, target, |b| copy_paths(a, b, restore))
        })???;
        let field = |i| self.field(&row, i, Text::Strict);
        let key = field(6)?;
        let hash = self.field(&row, 8, Text::Raw)?;
        let phase = i32::from(raw[row[8] as usize + 1] - 48);
        let created = field(10)?;
        let verified = field(11)?;
        for (value, required) in [(key, 1), (created, 2), (verified, 3)] {
            if phase >= required && utf16(self.env, value, |s| s.iter().copied().all(blank))? {
                return None;
            }
        }
        if phase >= 3 {
            self.check(
                c"sameFile",
                c"(Ljava/lang/String;Ljava/lang/String;)Z",
                &[obj(created), obj(verified)],
            )?;
        }
        self.call(self.method(c"copy",c"(IIJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Lapp/smallthingz/reverb/FileCopyPublication;")?,
            &[int(purpose),int(phase),size(row[12],row[13]),obj(token),obj(source),obj(name),obj(target),obj(key),obj(hash),obj(created),obj(verified)])
    }
}

fn claim_name(name: &[u16]) -> bool {
    const START: &[u8] = b".reverb-delete-";
    const END: &[u8] = b".pending";
    if name.len() != START.len() + 36 + END.len()
        || !crate::utf16::equal_ascii(&name[..START.len()], START)
        || !crate::utf16::equal_ascii(&name[START.len() + 36..], END)
    {
        return false;
    }
    let mut token = [0u16; 36];
    for (dest, &c) in token.iter_mut().zip(&name[START.len()..]) {
        *dest = if (65..=70).contains(&c) { c + 32 } else { c };
    }
    uuid(&token)
}

// Both values are absolute java.io.File.path spellings supplied by Android
// (no canonicalization, link following, Unicode normalization, or path I/O).
fn copy_paths(a: &[u16], b: &[u16], restore: bool) -> Option<()> {
    let split = |p: &[u16]| p.iter().rposition(|&c| c == 47);
    let left = split(a)?;
    let right = split(b)?;
    if a == b || a[..left] != b[..right] {
        return None;
    }
    let (source, target) = (&a[left + 1..], &b[right + 1..]);
    (accepts(source, 1)
        && if restore {
            accepts(target, 1) && claim_name(source) && !claim_name(target)
        } else {
            accepts(target, 4)
        })
    .then_some(())
}

#[export_name = "Java_app_smallthingz_reverb_StorageReceipts_read"]
unsafe extern "system" fn read(
    env: Env,
    owner: Object,
    kind: i32,
    raw: Object,
    supplied: Object,
    callback: Object,
) -> Object {
    if owner.is_null() || raw.is_null() {
        return null_mut();
    }
    let Some(reader) = Reader::new(env, owner, raw) else {
        return null_mut();
    };
    utf16(env, raw, |s| match kind {
        CLEANUP | STAGE | SUPPRESSION | JOB_HINT => reader.output(s, kind),
        DELETION | TORN_FILE => reader.deletion(s, kind == TORN_FILE),
        COPY => reader.copy(s),
        DELETION_HINT => reader.hint(s),
        9 => reader.stage(s, supplied, callback),
        10 if claim_name(s) => reader.range(15, 51, Text::Raw),
        _ => None,
    })
    .flatten()
    .unwrap_or(null_mut())
}

mod selection;
mod settlement;

// Shared authority for cleanup, preferred readback and publication. A source
// mismatch on matching MediaStore bytes is inconclusive, *not* a replacement.
// Version rebinding always requires an independently confirmed full digest.
const EXACT: i32 = 0;
const REPLACED: i32 = 1;
const UNPROVEN: i32 = 2;

#[export_name = "Java_app_smallthingz_reverb_StorageReceipts_matchProof"]
unsafe extern "system" fn match_proof(
    env: Env,
    owner: Object,
    storage: i32,
    digest: u8,
    publication: u8,
    first_file: Object,
    first_provider: Object,
    next_file: Object,
    next_provider: Object,
) -> i32 {
    use crate::{catalog, provider_identity};
    if digest == 0 {
        return REPLACED;
    }
    let (before, after) = match storage {
        1 => (first_file, next_file),
        2 | 3 => (first_provider, next_provider),
        _ => return UNPROVEN,
    };
    if before.is_null() || after.is_null() {
        return UNPROVEN;
    }
    let compare = |a: &[u16], b: &[u16]| {
        let decision = |same| if same { EXACT } else { REPLACED };
        if storage == 1 {
            if a == b {
                return decision(!a.iter().copied().all(blank));
            }
            return match catalog::compare(1, a, b) {
                1 => EXACT,
                -1 => -1, // running Android's Character.digit, only for unusual stat timestamps
                _ => REPLACED,
            };
        }
        let native = |s: &[u16]| {
            s.get(..11)
                .is_some_and(|p| crate::utf16::equal_ascii(p, b"documentfd:"))
        };
        if native(a) || native(b) {
            return -1;
        }
        if provider_identity::compare(0, a, b) {
            return EXACT;
        }
        if storage == 3 {
            if publication != 0 && provider_identity::compare(3, a, b) {
                return EXACT;
            }
            if provider_identity::compare(2, a, b) {
                return UNPROVEN;
            }
        }
        REPLACED
    };
    let result = utf16(env, before, |a| utf16(env, after, |b| compare(a, b)))
        .flatten()
        .unwrap_or(UNPROVEN);
    if result != -1 {
        return result;
    }
    let j = &**env;
    let class = (j.get_object_class)(env, owner);
    if class.is_null() {
        return UNPROVEN;
    }
    let method = (j.get_method_id)(
        env,
        class,
        c"platformProof".as_ptr(),
        c"(IZLjava/lang/String;Ljava/lang/String;)Z".as_ptr(),
    );
    if method.is_null() {
        return UNPROVEN;
    }
    let args = [int(storage), flag(publication != 0), obj(before), obj(after)];
    let matched = (j.call_boolean_a)(env, owner, method, args.as_ptr());
    if (j.exception_check)(env) != 0 {
        UNPROVEN
    } else if matched == 1 {
        EXACT
    } else {
        REPLACED
    }
}

// Never mint suppression-only records that carry an identity. An empty FILE may
// be preserved; a zero byte provider result cannot be proved.
#[export_name = "Java_app_smallthingz_reverb_StorageReceipts_admit"]
extern "system" fn admit(
    _: Env,
    _: Object,
    op: i32,
    storage: i32,
    bytes: i64,
    id_ok: u8,
    file: u8,
    provider: u8,
) -> u8 {
    let permitted = match op {
        1 => storage == 1 && bytes >= 0,
        2 => matches!(storage, 2 | 3) && bytes > 0,
        3 => {
            bytes > 0
                && match storage {
                    1 => file != 0,
                    2 | 3 => provider != 0,
                    _ => false,
                }
        }
        _ => false,
    };
    u8::from(id_ok != 0 && permitted)
}

// Component budget is the released URL-base64 spelling, not UTF-16 length.
// The platform computes the SHA-256 only if the inline field would overflow.
fn bytes(s: &[u16]) -> usize {
    let mut i = 0;
    let mut count = 0usize;
    while i < s.len() && count <= 255 {
        let (units, width) = crate::recording_name::width(s, i, 1);
        count += width;
        i += units;
    }
    count
}

#[export_name = "Java_app_smallthingz_reverb_StorageReceipts_component"]
unsafe extern "system" fn component(env: Env, _: Object, name: Object, session: Object, token: Object) -> i32 {
    let Some((n, extension)) = utf16(env, name, |s| {
        if !accepts(s, 3) {
            return None;
        }
        let ext = s.len() - s.iter().rposition(|&c| c == 46)?;
        Some(((bytes(s) * 4).div_ceil(3) + ext, ext))
    })
    .flatten() else {
        return 0;
    };
    let Some(a) = utf16(env, session, bytes) else {
        return 0;
    };
    let Some(b) = utf16(env, token, bytes) else {
        return 0;
    };
    let prefix = a + b + b"reverb-partial-".len() + 1 + 6;
    if prefix + n <= 255 {
        return 1;
    }
    if prefix + 65 + extension <= 255 {
        2
    } else {
        -1
    }
}

// The final name field can itself contain "__". Preserve everything after
// the third separator. Never consult recovery for invalid inline names, legacy
// exports or COPY; compact names require the independent verified marker.
fn staging_parts(raw: &[u16]) -> Option<(i32, usize, usize, usize, usize)> {
    use crate::utf16::equal_ascii;
    let prefix = b"reverb-partial-";
    if !equal_ascii(raw.get(..prefix.len())?, prefix) {
        return None;
    }
    let end = raw.iter().rposition(|&c| c == 46).unwrap_or(raw.len());
    let stem = raw.get(..end)?;
    let split = |i: usize| {
        stem.get(i..)?
            .windows(2)
            .position(|pair| pair == [95, 95])
            .map(|n| i + n)
    };
    let first = split(prefix.len())?;
    let second = split(first + 2)?;
    let third = split(second + 2)?;
    if stem[first + 2..second].iter().copied().all(blank) || stem[second + 2..third].iter().copied().all(blank) {
        return None;
    }
    let code = &stem[prefix.len()..first];
    let kind = if equal_ascii(code, b"export") {
        1
    } else if equal_ascii(code, b"export-v2") {
        2
    } else if equal_ascii(code, b"copy") {
        3
    } else if code.iter().any(|&c| c >= 128) {
        0
    } else {
        number(code).filter(|n| (1..=3).contains(n))? as i32
    };
    Some((kind, first + 2, second, third + 2, end))
}

impl Reader {
    unsafe fn stage(&self, raw: &[u16], supplied: Object, callback: Object) -> Option<Object> {
        let (mut kind, start, end, from, to) = staging_parts(raw)?;
        if kind == 0 {
            let digits = self.range(15, (start - 2) as i32, Text::Decimal)?;
            kind = utf16(self.env, digits, number)??.try_into().ok()?;
            if !(1..=3).contains(&kind) {
                return None;
            }
        }
        let compact = raw[from..to].first() == Some(&126);
        let mut name = if compact {
            supplied
        } else {
            let n = self.range(from as i32, to as i32, Text::Strict)?;
            utf16(self.env, n, |s| accepts(s, 3).then_some(()))??;
            n
        };
        let session = self.range(start as i32, end as i32, Text::Raw)?;
        let recovered = if kind == 2 && !callback.is_null() {
            self.call(
                self.method(
                    c"recover",
                    c"(Lkotlin/jvm/functions/Function0;)Lapp/smallthingz/reverb/VerifiedExportStagingRecovery;",
                )?,
                &[obj(callback)],
            )?
        } else {
            null_mut()
        };
        if compact {
            if name.is_null() && !recovered.is_null() {
                name = self.call(
                    self.method(
                        c"fullName",
                        c"(Lapp/smallthingz/reverb/VerifiedExportStagingRecovery;)Ljava/lang/String;",
                    )?,
                    &[obj(recovered)],
                )?;
            }
            utf16(self.env, name, |s| accepts(s, 3).then_some(()))??;
            let hash = self.call(
                self.method(c"digest", c"(Ljava/lang/String;)Ljava/lang/String;")?,
                &[obj(name)],
            )?;
            utf16(self.env, hash, |s| (s == &raw[from + 1..to]).then_some(()))??;
        }
        if !recovered.is_null() {
            self.check(
                c"consistent",
                c"(Lapp/smallthingz/reverb/VerifiedExportStagingRecovery;Ljava/lang/String;)Z",
                &[obj(recovered), obj(name)],
            )?;
        }
        self.call(self.method(c"stageResult", c"(ILjava/lang/String;Ljava/lang/String;Lapp/smallthingz/reverb/VerifiedExportStagingRecovery;)Lapp/smallthingz/reverb/StagingOutputRecovery;")?,
            &[int(kind),obj(session),obj(name),obj(recovered)])
    }
}
