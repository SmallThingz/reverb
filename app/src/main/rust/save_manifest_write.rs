//! RVSave v2 serialization. The host only projects frozen facts, performs
//! path/descriptor authority effects, and supplies its accelerated CRC32.
use crate::jni::{Env, Object, Value};
use super::{encode as segment_tail, BYTES, MAX_MANIFEST, MAX_OBJECTS, MAX_UTF_UNITS, SLAB_ROWS, WIDTHS};

const OUTPUT: usize = 2048;
const UTF_TILE: usize = 192;
const SEGMENT_WORDS: usize = 1 + WIDTHS.len();
const PROOF_WORDS: usize = 3;
const PROOF_TEXTS: usize = 5;
const WORDS: usize = SLAB_ROWS * SEGMENT_WORDS;
const TEXTS: usize = SLAB_ROWS * PROOF_TEXTS;

#[repr(i64)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Effect {
    Header, PinCount, BindSources, GroupCount, SegmentRows, DeferredPath,
    ProofRows, Target, Fingerprint, Write, Checksum, Finish, Reraise,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Failure { Full, Oversized, PinCount, SegmentCount, Unowned, Digest, Bridge, Pending }

type Outcome<T> = Result<T, Failure>;

trait Port {
    type Text: Copy;
    fn step(&mut self, effect: Effect, arg: i64) -> Outcome<i64>;
    fn emit(&mut self, bytes: &[u8], finish: bool) -> Outcome<()>;
    fn scalars(&mut self, vals: &mut [i64]) -> Outcome<()>;
    fn string(&mut self, slot: usize) -> Outcome<Option<Self::Text>>;
    fn release(&mut self, text: Self::Text);
    fn len(&mut self, text: Self::Text) -> Outcome<usize>;
    fn units(&mut self, text: Self::Text, from: usize, chars: &mut [u16]) -> Outcome<()>;
    fn digest(&mut self, bytes: &mut [u8; 32]) -> Outcome<()>;
}

struct Writer<P> {
    port: P,
    bytes: [u8; OUTPUT],
    count: usize,
    left: usize,
    limit: usize,
}

fn unit_size(c: u16) -> usize {
    if (1..=0x7f).contains(&c) { 1 } else if c <= 0x7ff { 2 } else { 3 }
}

fn encode_units(chars: &[u16], bytes: &mut [u8; UTF_TILE * 3]) -> usize {
    let mut len = 0;
    for &c in chars {
        match unit_size(c) {
            1 => { bytes[len] = c as u8; len += 1; }
            2 => {
                bytes[len] = (0xc0 | (c >> 6)) as u8;
                bytes[len + 1] = (0x80 | (c & 63)) as u8;
                len += 2;
            }
            _ => {
                bytes[len] = (0xe0 | (c >> 12)) as u8;
                bytes[len + 1] = (0x80 | ((c >> 6) & 63)) as u8;
                bytes[len + 2] = (0x80 | (c & 63)) as u8;
                len += 3;
            }
        }
    }
    len
}

impl<P: Port> Writer<P> {
    fn new(port: P, limit: usize) -> Self { Self { port, bytes: [0; OUTPUT], count: 0, left: limit, limit } }

    fn reserve(&mut self, n: usize) -> Outcome<()> {
        self.left = self.left.checked_sub(n).ok_or(Failure::Full)?;
        Ok(())
    }

    fn flush(&mut self) -> Outcome<()> {
        if self.count != 0 {
            self.port.emit(&self.bytes[..self.count], false)?;
            self.count = 0;
        }
        Ok(())
    }

    fn append(&mut self, mut bytes: &[u8]) -> Outcome<()> {
        while !bytes.is_empty() {
            let n = (OUTPUT - self.count).min(bytes.len());
            self.bytes[self.count..self.count + n].copy_from_slice(&bytes[..n]);
            self.count += n;
            bytes = &bytes[n..];
            if !bytes.is_empty() { self.flush()?; }
        }
        Ok(())
    }

    fn put(&mut self, bytes: &[u8]) -> Outcome<()> {
        self.reserve(bytes.len())?;
        self.append(bytes)
    }

    // The v2 scalar fields share the same limit check and append path.
    // Keep their many cold-save call sites from cloning it under LTO.
    #[inline(never)]
    fn number(&mut self, value: i64, width: usize) -> Outcome<()> {
        self.put(&value.to_be_bytes()[8 - width..])
    }

    fn text(&mut self, slot: usize, missing: Failure) -> Outcome<()> {
        let value = self.port.string(slot)?.ok_or(missing)?;
        let outcome = self.modified_utf(value);
        self.port.release(value);
        outcome
    }

    fn modified_utf(&mut self, value: P::Text) -> Outcome<()> {
        let count = self.port.len(value)?;
        if count > MAX_UTF_UNITS { return Err(Failure::Oversized); }
        // DataOutputStream checks the entire UTF field (length + all bytes)
        // as one write. Observe the length before reporting a full body.
        let mut units = [0; UTF_TILE];
        let mut bytes = [0; UTF_TILE * 3];
        if count <= UTF_TILE {
            self.port.units(value, 0, &mut units[..count])?;
            let len = encode_units(&units[..count], &mut bytes);
            self.reserve(2 + len)?;
            self.append(&(len as u16).to_be_bytes())?;
            return self.append(&bytes[..len]);
        }
        let mut len = 0;
        for first in (0..count).step_by(UTF_TILE) {
            let n = UTF_TILE.min(count - first);
            self.port.units(value, first, &mut units[..n])?;
            len += units[..n].iter().copied().map(unit_size).sum::<usize>();
        }
        self.reserve(2 + len)?;
        self.append(&(len as u16).to_be_bytes())?;
        for first in (0..count).step_by(UTF_TILE) {
            let n = UTF_TILE.min(count - first);
            self.port.units(value, first, &mut units[..n])?;
            let written = encode_units(&units[..n], &mut bytes);
            self.append(&bytes[..written])?;
        }
        Ok(())
    }

    // The adapter returns only observations admitted in its current slab.
    // The low bits identify a deferred pathname, original iterator/member
    // exception, or end. The higher bits are the completed frozen rows.
    fn rows(&mut self, kind: Effect) -> Outcome<(usize, i64)> {
        let result = self.port.step(kind, SLAB_ROWS as i64)?;
        let rows = usize::try_from(result >> 2).map_err(|_| Failure::Bridge)?;
        let issue = result & 3;
        if rows > SLAB_ROWS || (issue == 0 && rows == 0) || (issue == 1 && rows == SLAB_ROWS) {
            return Err(Failure::Bridge);
        }
        Ok((rows, issue))
    }

    fn pending(&mut self) -> Outcome<()> {
        self.port.step(Effect::Reraise, 0)?;
        Err(Failure::Bridge)
    }

    fn segments(&mut self, group: i64, vals: &mut [i64; WORDS]) -> Outcome<()> {
        let count = self.port.step(Effect::GroupCount, group)?;
        // The only fast-empty report is the adapter's canonical immutable
        // empty list, never a user-supplied collection with observable traversal.
        if count == -1 { return self.number(0, 4); }
        if !(0..=MAX_OBJECTS as i64).contains(&count) { return Err(Failure::SegmentCount); }
        self.number(count, 4)?;
        loop {
            let (rows, issue) = self.rows(Effect::SegmentRows)?;
            let width = (rows + usize::from(issue == 1)) * SEGMENT_WORDS;
            if width != 0 { self.port.scalars(&mut vals[..width])?; }
            for i in 0..rows + usize::from(issue == 1) {
                let from = i * SEGMENT_WORDS;
                self.number(vals[from], 8)?;
                if i == rows {
                    self.port.step(Effect::DeferredPath, i as i64)?;
                    // Deferred platform observation occurs before loading
                    // the same row's numeric fields, as in the old writer.
                    self.port.scalars(&mut vals[..width])?;
                }
                self.text(i, Failure::Unowned)?;
                let tail = segment_tail(vals[from + 1..from + SEGMENT_WORDS].try_into().map_err(|_| Failure::Bridge)?);
                debug_assert_eq!(tail.len(), BYTES);
                self.put(&tail)?;
            }
            match issue {
                2 => return self.pending(),
                3 => return Ok(()),
                0 | 1 => (),
                _ => return Err(Failure::Bridge),
            }
        }
    }

    fn pins(&mut self, count: i64, vals: &mut [i64; WORDS]) -> Outcome<()> {
        self.number(count, 4)?;
        loop {
            let (rows, issue) = self.rows(Effect::ProofRows)?;
            if issue == 1 { return Err(Failure::Bridge); }
            if rows != 0 { self.port.scalars(&mut vals[..rows * PROOF_WORDS])?; }
            for i in 0..rows {
                let field = i * PROOF_WORDS;
                let text = i * PROOF_TEXTS;
                self.text(text, Failure::Bridge)?;
                self.text(text + 1, Failure::Bridge)?;
                self.number(vals[field], 8)?;
                self.number(vals[field + 1], 8)?;
                self.number(vals[field + 2], 4)?;
                for slot in text + 2..text + 5 { self.text(slot, Failure::Bridge)?; }
            }
            match issue {
                2 => return self.pending(),
                3 => return Ok(()),
                0 => (),
                _ => return Err(Failure::Bridge),
            }
        }
    }

    fn manifest(&mut self, presence: i32) -> Outcome<()> {
        let mut vals = [0; WORDS];
        self.port.step(Effect::Header, 0)?;
        self.port.scalars(&mut vals[..11])?;
        self.put(&0x5256534au32.to_be_bytes())?;
        self.number(2, 4)?;
        self.text(0, Failure::Bridge)?;
        self.number(vals[0], 1)?;
        self.text(1, Failure::Bridge)?;
        self.text(2, Failure::Bridge)?;
        for (i, n) in [1, 1, 4, 4, 1, 4].into_iter().enumerate() { self.number(vals[i + 1], n)?; }
        self.text(3, Failure::Bridge)?;
        self.text(4, Failure::Bridge)?;
        self.number(vals[7], 8)?;
        let count = self.port.step(Effect::PinCount, 0)?;
        if !(1..=MAX_OBJECTS as i64).contains(&count) { return Err(Failure::PinCount); }
        // Never touch mutable path/descriptor authority ahead of the v2
        // header and pin-count gates. The host observes every original FD.
        self.flush()?;
        self.port.step(Effect::BindSources, 0)?;
        for &value in &vals[8..11] { self.number(value, 8)?; }
        for group in 0..3 { self.segments(group, &mut vals)?; }
        self.pins(count, &mut vals)?;

        let has_target = presence & 1 != 0;
        self.number(i64::from(has_target), 1)?;
        if has_target {
            self.port.step(Effect::Target, 0)?;
            self.port.scalars(&mut vals[..3])?;
            for slot in 0..3 { self.text(slot, Failure::Bridge)?; }
            self.number(vals[0], 4)?;
            self.text(3, Failure::Bridge)?;
            self.number(vals[1], 8)?;
            self.number(vals[2], 1)?;
            for slot in 4..7 { self.text(slot, Failure::Bridge)?; }
        }

        let has_fingerprint = presence & 2 != 0;
        self.number(i64::from(has_fingerprint), 1)?;
        if has_fingerprint {
            self.port.step(Effect::Fingerprint, 0)?;
            let mut digest = [0; 32];
            self.port.digest(&mut digest)?;
            self.port.scalars(&mut vals[..1])?;
            self.number(vals[0], 8)?;
            self.put(&digest)?;
            self.text(0, Failure::Bridge)?;
            self.text(1, Failure::Bridge)?;
        }
        self.flush()?;
        let crc = u32::try_from(self.port.step(Effect::Checksum, (self.limit - self.left) as i64)?).map_err(|_| Failure::Bridge)?;
        self.port.emit(&u64::from(crc).to_be_bytes(), true)
    }
}

struct Jni {
    env: Env,
    owner: Object,
    method: Object,
    word: Object,
    texts: Object,
    out: Object,
    digest: Object,
}

impl Jni {
    fn check(&self) -> Outcome<()> {
        unsafe {
            if ((**self.env).exception_check)(self.env) == 0 { Ok(()) } else { Err(Failure::Pending) }
        }
    }
}

impl Port for Jni {
    type Text = Object;

    // Outline the callback and scalar bridge instead of duplicating their
    // VM dispatch and pending-exception handling at each format field.
    #[inline(never)]
    fn step(&mut self, effect: Effect, arg: i64) -> Outcome<i64> {
        unsafe {
            let j = &**self.env;
            let args = [Value { long: effect as i64 }, Value { long: arg }];
            let out = (j.call_long_a)(self.env, self.owner, self.method, args.as_ptr());
            self.check()?;
            Ok(out)
        }
    }

    fn emit(&mut self, bytes: &[u8], finish: bool) -> Outcome<()> {
        unsafe {
            let j = &**self.env;
            (j.set_byte_region)(self.env, self.out, 0, bytes.len() as i32, bytes.as_ptr().cast());
        }
        self.check()?;
        self.step(if finish { Effect::Finish } else { Effect::Write }, bytes.len() as i64)?;
        Ok(())
    }

    #[inline(never)]
    fn scalars(&mut self, vals: &mut [i64]) -> Outcome<()> {
        unsafe { ((**self.env).get_long_region)(self.env, self.word, 0, vals.len() as i32, vals.as_mut_ptr()); }
        self.check()
    }

    fn string(&mut self, slot: usize) -> Outcome<Option<Self::Text>> {
        let value = unsafe { ((**self.env).get_object_array_element)(self.env, self.texts, slot as i32) };
        self.check()?;
        Ok((!value.is_null()).then_some(value))
    }

    fn release(&mut self, text: Self::Text) {
        // This is legal even when a VM region/materialization exception is pending.
        unsafe { ((**self.env).delete_local_ref)(self.env, text); }
    }

    fn len(&mut self, text: Self::Text) -> Outcome<usize> {
        let len = unsafe { ((**self.env).get_string_length)(self.env, text) };
        self.check()?;
        usize::try_from(len).map_err(|_| Failure::Bridge)
    }

    fn units(&mut self, text: Self::Text, from: usize, chars: &mut [u16]) -> Outcome<()> {
        if !chars.is_empty() {
            unsafe { ((**self.env).get_string_region)(self.env, text, from as i32, chars.len() as i32, chars.as_mut_ptr()); }
        }
        self.check()
    }

    fn digest(&mut self, bytes: &mut [u8; 32]) -> Outcome<()> {
        unsafe {
            let j = &**self.env;
            if self.digest.is_null() || (j.get_array_length)(self.env, self.digest) != 32 { return Err(Failure::Digest); }
            (j.get_byte_region)(self.env, self.digest, 0, 32, bytes.as_mut_ptr().cast());
        }
        self.check()
    }
}

#[cold]
#[inline(never)]
unsafe fn report(env: Env, error: Failure) {
    use Failure::*;
    let j = &**env;
    if error == Pending || (j.exception_check)(env) != 0 { return; }
    let message = match error {
        Full => c"Save manifest too large",
        Oversized => c"Oversized save field",
        PinCount => c"Invalid save pin count",
        SegmentCount => c"Too many save segments",
        Unowned => c"Unowned source path",
        Digest => c"Invalid output digest",
        _ => c"Unable to encode durable save manifest",
    };
    let class = (j.find_class)(env, c"java/io/IOException".as_ptr());
    if !class.is_null() { (j.throw_new)(env, class, message.as_ptr()); }
}

#[export_name = "Java_app_smallthingz_reverb_SaveSegmentWire_writeManifest"]
unsafe extern "system" fn write_manifest(
    env: Env, _: Object, word: Object, texts: Object, out: Object, digest: Object, limit: i32, presence: i32, owner: Object,
) -> u8 {
    let j = &**env;
    if owner.is_null() || word.is_null() || texts.is_null() || out.is_null() ||
        (j.get_array_length)(env, word) != WORDS as i32 ||
        (j.get_array_length)(env, texts) != TEXTS as i32 ||
        (j.get_array_length)(env, out) != OUTPUT as i32 || !(0..=MAX_MANIFEST as i32 - 8).contains(&limit)
        || !(0..=3).contains(&presence)
    {
        report(env, Failure::Bridge);
        return 0;
    }
    let class = (j.get_object_class)(env, owner);
    if class.is_null() { return 0; }
    let method = (j.get_method_id)(env, class, c"applyAsLong".as_ptr(), c"(JJ)J".as_ptr());
    (j.delete_local_ref)(env, class);
    if method.is_null() { return 0; }
    let mut writer = Writer::new(Jni { env, owner, method, word, texts, out, digest }, limit as usize);
    match writer.manifest(presence) {
        Ok(()) => 1,
        Err(error) => { report(env, error); 0 }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::vec::Vec;

    struct Fixture {
        text: Vec<u16>,
        emitted: Vec<u8>,
        trace: Vec<Effect>,
    }

    impl Fixture {
        fn new(text: Vec<u16>) -> Self { Self { text, emitted: Vec::new(), trace: Vec::new() } }
    }

    impl Port for Fixture {
        type Text = ();
        fn step(&mut self, op: Effect, _: i64) -> Outcome<i64> {
            self.trace.push(op);
            match op {
                Effect::GroupCount => Ok(2),
                Effect::SegmentRows => Ok(5), // First row complete; second has an opaque File.
                Effect::DeferredPath => Err(Failure::Pending),
                _ => Err(Failure::Bridge),
            }
        }
        fn emit(&mut self, bytes: &[u8], finish: bool) -> Outcome<()> {
            assert!(!finish);
            self.emitted.extend_from_slice(bytes);
            Ok(())
        }
        fn scalars(&mut self, vals: &mut [i64]) -> Outcome<()> { vals.fill(0); Ok(()) }
        fn string(&mut self, _: usize) -> Outcome<Option<()>> { Ok(Some(())) }
        fn release(&mut self, _: ()) {}
        fn len(&mut self, _: ()) -> Outcome<usize> { Ok(self.text.len()) }
        fn units(&mut self, _: (), from: usize, chars: &mut [u16]) -> Outcome<()> {
            chars.copy_from_slice(&self.text[from..from + chars.len()]);
            Ok(())
        }
        fn digest(&mut self, _: &mut [u8; 32]) -> Outcome<()> { Err(Failure::Bridge) }
    }

    #[test]
    fn utf_lengths_and_contents_preserve_nul_and_each_surrogate() {
        let cases = [
            (0x0000, &[0xc0, 0x80][..]), (0x0001, &[0x01]), (0x007f, &[0x7f]),
            (0x0080, &[0xc2, 0x80]), (0x07ff, &[0xdf, 0xbf]), (0x0800, &[0xe0, 0xa0, 0x80]),
            (0xd800, &[0xed, 0xa0, 0x80]), (0xdfff, &[0xed, 0xbf, 0xbf]), (0xffff, &[0xef, 0xbf, 0xbf]),
        ];
        let small: Vec<u16> = cases.iter().map(|&(unit, _)| unit).collect();
        let encoded: Vec<u8> = cases.iter().flat_map(|&(_, bytes)| bytes.iter().copied()).collect();
        for repeats in [1, 21, 22, 150, 900] {
            let expected = encoded.repeat(repeats);
            let n = expected.len() + 2;
            let mut writer = Writer::new(Fixture::new(small.repeat(repeats)), n);
            assert_eq!(writer.modified_utf(()), Ok(()));
            assert_eq!(writer.flush(), Ok(()));
            assert_eq!(writer.left, 0);
            assert_eq!(&writer.port.emitted[..2], &(expected.len() as u16).to_be_bytes());
            assert_eq!(&writer.port.emitted[2..], expected.as_slice());
            let mut one_short = Writer::new(Fixture::new(small.repeat(repeats)), n - 1);
            assert_eq!(one_short.modified_utf(()), Err(Failure::Full));
            assert_eq!(one_short.count, 0);
            assert!(one_short.port.emitted.is_empty());
        }
        let mut oversized = Writer::new(Fixture::new(vec![0; MAX_UTF_UNITS + 1]), 0);
        assert_eq!(oversized.modified_utf(()), Err(Failure::Oversized));
    }

    #[test]
    fn cannot_call_a_deferred_path_until_its_exact_old_eight_byte_id_fits() {
        let prefix = 4 + 8 + 2 + 5 + BYTES;
        for (tail, expected) in [(7, Failure::Full), (8, Failure::Pending)] {
            let mut writer = Writer::new(Fixture::new("pcm-0".encode_utf16().collect()), prefix + tail);
            assert_eq!(writer.segments(0, &mut [0; WORDS]), Err(expected));
            assert_eq!(writer.port.trace.contains(&Effect::DeferredPath), tail == 8);
        }
    }
}
