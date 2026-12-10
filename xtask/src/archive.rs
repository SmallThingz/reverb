//! APK ZIP inventory, preserved payloads, and ELF page mapping.
use crate::apk::Abi;
use crate::{fail, Result};
use sha2::{Digest, Sha256};
use std::collections::BTreeSet;
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::Path;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

pub(crate) const VCS_ENTRY: &str = "META-INF/version-control-info.textproto";
pub(crate) const LIB: &str = "libreverb.so";
const APK_BLOCK_MAGIC: &[u8] = b"APK Sig Block 42";
const PAGE: u64 = 16 * 1024;
const DESCRIPTOR: u16 = 1 << 3;
const UTF8: u16 = 1 << 11;
const DEFLATE_HINTS: u16 = 0x06;

fn le16(bytes: &[u8], offset: usize) -> u16 {
    u16::from_le_bytes([bytes[offset], bytes[offset + 1]])
}

fn le32(bytes: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes(bytes[offset..offset + 4].try_into().expect("fixed-width header"))
}

fn le64(bytes: &[u8], offset: usize) -> u64 {
    u64::from_le_bytes(bytes[offset..offset + 8].try_into().expect("fixed-width header"))
}

pub(crate) fn revision_metadata(revision: &str) -> String {
    format!("repositories {{\n  system: GIT\n  local_root_path: \"$PROJECT_DIR\"\n  revision: \"{revision}\"\n}}\n")
}

pub(crate) fn append(apk: &Path, dex: &[u8], libs: &[(&Abi, File)], revision: &str) -> Result<()> {
    let input = Layout::read(apk)?;
    input.unsigned()?;
    if input.entries.iter().any(|e| dex_entry(&e.name) || e.name.starts_with("lib/") || e.name == VCS_ENTRY) {
        return Err(fail("aapt resource archive unexpectedly contains native, DEX or VCS payloads"));
    }
    let mut libs: Vec<_> = libs.iter().map(|(abi, file)| (abi.library_entry(), file)).collect();
    libs.sort_unstable_by(|a, b| a.0.cmp(&b.0));
    if libs.windows(2).any(|pair| pair[0].0 == pair[1].0) {
        return Err(fail("duplicate native library in APK assembly"));
    }
    let file = File::options().read(true).write(true).open(apk)?;
    let mut zip = ZipWriter::new_append(file)?;
    let options = SimpleFileOptions::default()
        .last_modified_time(zip::DateTime::default())
        .unix_permissions(0o644);
    let deflated = options.compression_method(CompressionMethod::Deflated).compression_level(Some(6));
    zip.start_file("classes.dex", deflated)?;
    zip.write_all(dex)?;
    for (name, file) in libs {
        zip.start_file(name, options.compression_method(CompressionMethod::Stored))?;
        let mut f = file;
        f.rewind()?;
        io::copy(&mut f, &mut zip)?;
    }
    zip.start_file(VCS_ENTRY, deflated)?;
    zip.write_all(revision_metadata(revision).as_bytes())?;
    let mut file = zip.finish()?;
    // new_append rewrites the central directory in place; truncate any stale
    // bytes even if the rewritten central directory is smaller than before.
    let end = file.stream_position()?;
    file.set_len(end)?;
    Ok(())
}

#[derive(Debug)]
struct Entry {
    name: String,
    header: [u8; 46],
    extra_and_comment: Vec<u8>,
    data_at: u64,
}

impl Entry {
    fn method(&self) -> u16 { le16(&self.header, 10) }
    fn flags(&self) -> u16 { le16(&self.header, 8) }
    fn local_at(&self) -> u64 { u64::from(le32(&self.header, 42)) }

    fn normalized_header(&self) -> [u8; 46] {
        let mut h = self.header;
        if self.method() == 8 {
            h[8] &= !(DEFLATE_HINTS as u8); // allowed differences in DEFLATE hints only
        }
        h[20..24].fill(0); // compressed size
        h[42..46].fill(0); // local file header offset
        h
    }

    fn check_local(&mut self, file: &mut File, at: u64, limit: u64) -> Result<()> {
        let invalid = || fail(format!("invalid or overlapping APK local record: {}", self.name));
        if at + 30 > limit { return Err(invalid()) }
        file.seek(SeekFrom::Start(at))?;
        let mut local = [0; 30];
        file.read_exact(&mut local)?;
        let hints = if self.method() == 8 { DEFLATE_HINTS } else { 0 };
        if local[..4] != *b"PK\x03\x04" || le16(&local, 8) != self.method()
            || (le16(&local, 6) ^ self.flags()) & !hints != 0
            || usize::from(le16(&local, 26)) != self.name.len()
        {
            return Err(invalid());
        }
        let descriptor = self.flags() & DESCRIPTOR != 0;
        for (local_at, central_at) in [(14, 16), (18, 20), (22, 24)] {
            let value = le32(&local, local_at);
            if value != le32(&self.header, central_at) && !(descriptor && value == 0) {
                return Err(invalid());
            }
        }
        let data_at = at + 30 + self.name.len() as u64 + u64::from(le16(&local, 28));
        let end = data_at + u64::from(le32(&self.header, 20));
        if end > limit { return Err(invalid()) }
        let mut name = vec![0; self.name.len()];
        file.read_exact(&mut name)?;
        if name.as_slice() != self.name.as_bytes() { return Err(invalid()) }
        if descriptor {
            // Classic descriptors may have no signature; a CRC can itself equal the signature.
            if limit - end < 12 { return Err(invalid()) }
            file.seek(SeekFrom::Start(end))?;
            let mut trailer = [0; 16];
            let len = (limit - end).min(16) as usize;
            file.read_exact(&mut trailer[..len])?;
            let expected = &self.header[16..28];
            if &trailer[..12] != expected
                && !(len == 16 && trailer[..4] == *b"PK\x07\x08" && &trailer[4..] == expected)
            {
                return Err(invalid());
            }
        }
        self.data_at = data_at;
        Ok(())
    }
}

fn dex_entry(name: &str) -> bool { name.starts_with("classes") && name.ends_with(".dex") && !name.contains('/') }

fn native_entry(name: &str) -> bool { name.starts_with("lib/") && name.ends_with(".so") }

fn check_central_extra(mut extra: &[u8]) -> Result<()> {
    while extra.len() >= 4 {
        let id = le16(extra, 0);
        let len = usize::from(le16(extra, 2));
        // Reject ZIP64 and alternate Unicode paths so independent ZIP readers see the same entries.
        if matches!(id, 0x0001 | 0x7075) || 4 + len > extra.len() {
            return Err(fail("unsupported or invalid APK central extra field"));
        }
        extra = &extra[4 + len..];
    }
    if extra.iter().any(|byte| *byte != 0) { return Err(fail("truncated APK central extra field")) }
    Ok(())
}

struct SigningBlock {
    start: u64,
    ids: BTreeSet<u32>,
}

pub(crate) struct Layout {
    entries: Vec<Entry>,
    comment: Vec<u8>,
    central_start: u64,
    eocd_start: u64,
    signing: Option<SigningBlock>,
}

impl Layout {
    pub(crate) fn read(path: &Path) -> Result<Self> {
        Self::read_file(&mut File::open(path)?)
    }

    /// Validate the ZIP on an already-open file. The cursor position is unspecified on return.
    pub(crate) fn read_file(file: &mut File) -> Result<Self> {
        let len = file.metadata()?.len();
        let tail_at = len.saturating_sub(65_557);
        file.seek(SeekFrom::Start(tail_at))?;
        let mut tail = vec![0; (len - tail_at) as usize];
        file.read_exact(&mut tail)?;
        // A comment can contain an EOCD magic; require complete directory/EOF geometry.
        let mut records = tail.windows(22).enumerate().filter(|(i, r)| {
            r[..4] == *b"PK\x05\x06"
                && *i + 22 + usize::from(le16(r, 20)) == tail.len()
                && u64::from(le32(r, 12)) + u64::from(le32(r, 16)) == tail_at + *i as u64
        });
        let (eocd_at, record) = records.next().ok_or_else(|| fail("missing classic APK ZIP end record"))?;
        if records.next().is_some() { return Err(fail("ambiguous APK ZIP end record")) }
        let eocd_start = tail_at + eocd_at as u64;
        let central_start = u64::from(le32(record, 16));
        let central_size = u64::from(le32(record, 12));
        let count = le16(record, 10);
        if le32(record, 4) != 0 || le16(record, 8) != count || count == u16::MAX
            || central_start == u64::from(u32::MAX) || central_size == u64::from(u32::MAX)
        {
            return Err(fail("multi-disk and ZIP64 are not supported by this APK pipeline"));
        }
        if count == 0 || u64::from(count) * 46 > central_size {
            return Err(fail("invalid APK ZIP central directory entry count"));
        }
        let signing = signing_blocks(file, central_start)?;
        let local_limit = signing.as_ref().map_or(central_start, |block| block.start);
        file.seek(SeekFrom::Start(central_start))?;
        let mut central = (&mut *file).take(central_size);
        let mut entries = Vec::with_capacity(usize::from(count));
        for _ in 0..count {
            let mut header = [0; 46];
            central.read_exact(&mut header)?;
            if header[..4] != *b"PK\x01\x02" || le16(&header, 34) != 0 {
                return Err(fail("invalid APK ZIP central record"));
            }
            let flags = le16(&header, 8);
            let method = le16(&header, 10);
            let allowed = UTF8 | DESCRIPTOR | if method == 8 { DEFLATE_HINTS } else { 0 };
            let packed = le32(&header, 20);
            let unpacked = le32(&header, 24);
            if !matches!(method, 0 | 8) || flags & !allowed != 0
                || packed == u32::MAX || unpacked == u32::MAX || le32(&header, 42) == u32::MAX
                || method == 0 && packed != unpacked
            {
                return Err(fail("unsupported APK ZIP entry sizes, compression or flags"));
            }
            let mut name = vec![0; usize::from(le16(&header, 28))];
            central.read_exact(&mut name)?;
            let name = String::from_utf8(name)?;
            let path = name.strip_suffix('/').unwrap_or(&name);
            if path.split('/').any(|part| matches!(part, "" | "." | ".."))
                || name.bytes().any(|b| b == b'\\' || b.is_ascii_control())
                || flags & UTF8 == 0 && !name.is_ascii()
                || name.ends_with('/') && unpacked != 0
            {
                return Err(fail(format!("invalid APK ZIP entry name: {name:?}")));
            }
            let extra = usize::from(le16(&header, 30));
            let mut extra_and_comment = vec![0; extra + usize::from(le16(&header, 32))];
            central.read_exact(&mut extra_and_comment)?;
            check_central_extra(&extra_and_comment[..extra])?;
            entries.push(Entry { name, header, extra_and_comment, data_at: 0 });
        }
        if central.limit() != 0 {
            return Err(fail("APK central directory entry count or size disagrees with its ZIP end"));
        }
        let mut names = BTreeSet::new();
        for entry in &entries {
            if !names.insert(entry.name.as_str()) {
                return Err(fail(format!("duplicate APK ZIP entry: {}", entry.name)));
            }
        }
        drop(names);
        let mut locals: Vec<_> = entries.iter().enumerate().map(|(i, e)| (e.local_at(), i)).collect();
        locals.sort_unstable();
        for (i, &(at, entry)) in locals.iter().enumerate() {
            let limit = locals.get(i + 1).map_or(local_limit, |&(next, _)| next.min(local_limit));
            entries[entry].check_local(file, at, limit)?;
        }
        Ok(Self { entries, comment: tail[eocd_at + 22..].to_vec(), central_start, eocd_start, signing })
    }

    /// Absolute central directory, EOCD, and signing block (opening size field) offsets.
    pub(crate) fn replay_offsets(&self) -> (u64, u64, Option<u64>) {
        (self.central_start, self.eocd_start, self.signing.as_ref().map(|block| block.start))
    }

    pub(crate) fn unsigned(&self) -> Result<()> {
        let jar_signature = self.entries.iter().any(|e| {
            let upper = e.name.to_ascii_uppercase();
            upper.strip_prefix("META-INF/").is_some_and(|s| !s.contains('/') && (
                s == "MANIFEST.MF" || s.starts_with("SIG-")
                    || [".SF", ".RSA", ".DSA", ".EC"].iter().any(|&ext| s.ends_with(ext))
            ))
        });
        if self.signing.is_some() || jar_signature {
            return Err(fail("expected an unsigned APK"));
        }
        Ok(())
    }

    pub(crate) fn signing_policy(&self) -> Result<&BTreeSet<u32>> {
        let blocks = &self.signing.as_ref().ok_or_else(|| fail("missing APK Signing Block"))?.ids;
        if blocks.contains(&0x504b4453) {
            return Err(fail("F-Droid-rejected APK dependency metadata is present"));
        }
        if !blocks.contains(&0x7109871a)
            || blocks.iter().any(|id| !matches!(*id, 0x7109871a | 0xf05368c0 | 0x1b93ad61 | 0x42726577))
        {
            return Err(fail(format!("APK v2 signature missing or unknown/disallowed signing blocks: {blocks:x?}")));
        }
        Ok(blocks)
    }

    pub(crate) fn check_inventory(&self, abis: &[&Abi]) -> Result<()> {
        for (name, method) in [("AndroidManifest.xml", None), ("resources.arsc", Some(0)), ("classes.dex", Some(8)), (VCS_ENTRY, None)] {
            if !self.entries.iter().any(|e| e.name == name && method.is_none_or(|m| m == e.method())) {
                return Err(fail(format!("missing APK entry or unexpected compression: {name}")));
            }
        }
        let expected: BTreeSet<_> = abis.iter().map(|abi| abi.library_entry()).collect();
        let actual: BTreeSet<_> = self.entries.iter().filter_map(|e| {
            (e.name.starts_with("lib/") && !e.name.ends_with('/')).then_some(e.name.clone())
        }).collect();
        if actual != expected || self.entries.iter().any(|e| actual.contains(&e.name) && e.method() != 0) {
            return Err(fail(format!("APK needs exactly the requested uncompressed native libraries: {expected:?}; found {actual:?}")));
        }
        if self.entries.iter().any(|e| e.name != "classes.dex" && dex_entry(&e.name)) {
            return Err(fail("unexpected secondary DEX file"));
        }
        Ok(())
    }

    pub(crate) fn check_alignment(&self) -> Result<()> {
        for entry in &self.entries {
            let native = native_entry(&entry.name);
            if entry.name.ends_with('/') || !native && entry.method() != 0 { continue }
            let alignment = if native { PAGE } else { 4 };
            if entry.method() != 0 || entry.data_at % alignment != 0 {
                return Err(fail(format!("APK entry must be stored at a {alignment}-byte boundary: {}", entry.name)));
            }
        }
        Ok(())
    }

    pub(crate) fn compare_repacked(&self, other: &Self, original: &Path, candidate: &Path) -> Result<usize> {
        self.compare_repacked_files(other, &mut File::open(original)?, &mut File::open(candidate)?)
    }

    /// Compare payloads on the same open descriptors used to read the two layouts.
    pub(crate) fn compare_repacked_files(
        &self, other: &Self, original: &mut File, candidate: &mut File,
    ) -> Result<usize> {
        self.unsigned()?;
        other.unsigned()?;
        if self.entries.len() != other.entries.len() || self.comment != other.comment {
            return Err(fail("APK ZIP inventory or archive comment changed"));
        }
        if !self.entries.iter().any(|entry| entry.name == "classes.dex") {
            return Err(fail("missing classes.dex in unsigned APK"));
        }
        original.rewind()?;
        candidate.rewind()?;
        let mut before = ZipArchive::new(original)?;
        let mut after = ZipArchive::new(candidate)?;
        if before.len() != self.entries.len() || after.len() != other.entries.len() {
            return Err(fail("ZIP reader inventory disagrees with validated APK layout"));
        }
        let mut changed_hints = 0;
        let mut a_buf = [0; 32768];
        let mut b_buf = [0; 32768];
        for (old, new) in self.entries.iter().zip(&other.entries) {
            if old.name != new.name || old.normalized_header() != new.normalized_header()
                || old.extra_and_comment != new.extra_and_comment
            {
                return Err(fail(format!("ZIP metadata changed for {}", old.name)));
            }
            if (old.name == "resources.arsc" || native_entry(&old.name)) && old.method() != 0 {
                return Err(fail(format!("expected stored entry: {}", old.name)));
            }
            changed_hints += (old.flags() != new.flags()) as usize;
            let mut a = before.by_name(&old.name)?;
            let mut b = after.by_name(&new.name)?;
            let mut remaining = u64::from(le32(&old.header, 24));
            if a.size() != remaining || b.size() != remaining {
                return Err(fail(format!("ZIP reader size disagrees with validated entry: {}", old.name)));
            }
            while remaining > 0 {
                let step = remaining.min(a_buf.len() as u64) as usize;
                a.read_exact(&mut a_buf[..step])?;
                b.read_exact(&mut b_buf[..step])?;
                if a_buf[..step] != b_buf[..step] {
                    return Err(fail(format!("decoded ZIP payload changed: {}", old.name)));
                }
                remaining -= step as u64;
            }
            if a.read(&mut a_buf[..1])? != 0 || b.read(&mut b_buf[..1])? != 0 {
                return Err(fail(format!("ZIP payload exceeds declared size: {}", old.name)));
            }
        }
        Ok(changed_hints)
    }
}

fn signing_blocks(file: &mut File, cd_start: u64) -> Result<Option<SigningBlock>> {
    if cd_start < 24 {
        return Ok(None);
    }
    file.seek(SeekFrom::Start(cd_start - 24))?;
    let mut footer = [0; 24];
    file.read_exact(&mut footer)?;
    if &footer[8..] != APK_BLOCK_MAGIC {
        return Ok(None);
    }
    let size = le64(&footer, 0);
    if size < 24 || size > cd_start - 8 {
        return Err(fail("invalid APK Signing Block bounds"));
    }
    let start = cd_start - size - 8;
    file.seek(SeekFrom::Start(start))?;
    let mut length = [0; 8];
    file.read_exact(&mut length)?;
    if u64::from_le_bytes(length) != size {
        return Err(fail("APK Signing Block header/footer size mismatch"));
    }
    let mut remaining = size - 24;
    let mut ids = BTreeSet::new();
    while remaining > 0 {
        if remaining < 12 { return Err(fail("truncated APK Signing Block entry")) }
        file.read_exact(&mut length)?;
        let size = u64::from_le_bytes(length);
        if !(4..=remaining - 8).contains(&size) {
            return Err(fail("invalid APK Signing Block entry size"));
        }
        let mut id = [0; 4];
        file.read_exact(&mut id)?;
        if !ids.insert(u32::from_le_bytes(id)) {
            return Err(fail("duplicate APK Signing Block ID"));
        }
        let skip = i64::try_from(size - 4)?;
        file.seek(SeekFrom::Current(skip))?;
        remaining -= size + 8;
    }
    Ok(Some(SigningBlock { start, ids }))
}

pub(crate) fn check_elf(source: &mut impl Read, len: u64, abi: &Abi) -> Result<()> {
    let invalid = || fail(format!("invalid or non-16-KiB ELF library for {}", abi.name));
    let (header_size, ph_size, word) = if abi.elf_class == 1 { (52, 32, 4) } else { (64, 56, 8) };
    let mut header = [0; 64];
    source.read_exact(&mut header[..header_size])?;
    if &header[..4] != b"\x7fELF" || header[4..7] != [abi.elf_class, 1, 1]
        || le16(&header, 16) != 3 || le16(&header, 18) != abi.elf_machine || le32(&header, 20) != 1
    {
        return Err(invalid());
    }
    let (ph_off, meta_at) = if abi.elf_class == 1 {
        (u64::from(le32(&header, 28)), 40)
    } else {
        (le64(&header, 32), 52)
    };
    let count = usize::from(le16(&header, meta_at + 4));
    let bytes = (count * ph_size) as u64;
    if usize::from(le16(&header, meta_at)) != header_size || usize::from(le16(&header, meta_at + 2)) != ph_size
        || bytes == 0 || bytes > 65_536 || ph_off < header_size as u64 || ph_off % word != 0
        || ph_off.checked_add(bytes).is_none_or(|end| end > len)
    {
        return Err(invalid());
    }
    let padding = ph_off - header_size as u64;
    if io::copy(&mut (&mut *source).take(padding), &mut io::sink())? != padding {
        return Err(invalid());
    }
    let mut found = false;
    let mut ph = [0; 56];
    for _ in 0..count {
        source.read_exact(&mut ph[..ph_size])?;
        if le32(&ph, 0) != 1 { continue }
        found = true;
        let (offset, address, filesz, memsz, align) = if abi.elf_class == 1 {
            let v = |at| u64::from(le32(&ph, at));
            (v(4), v(8), v(16), v(20), v(28))
        } else {
            let v = |at| le64(&ph, at);
            (v(8), v(16), v(32), v(40), v(48))
        };
        if align < PAGE || !align.is_power_of_two() || address % align != offset % align
            || filesz > memsz || offset.checked_add(filesz).is_none_or(|end| end > len)
        {
            return Err(invalid());
        }
    }
    if !found { return Err(invalid()) }
    Ok(())
}

pub(crate) fn check_files(apk: &Path, revision: &str, abis: &[&Abi], dex: Option<&[u8]>) -> Result<()> {
    check_files_file(&mut File::open(apk)?, revision, abis, dex)
}

/// Every structural, payload and dynamic ELF check uses this same already-open APK.
pub(crate) fn check_files_file(apk: &mut File, revision: &str, abis: &[&Abi], dex: Option<&[u8]>) -> Result<()> {
    let layout = Layout::read_file(apk)?;
    layout.check_inventory(abis)?;
    layout.check_alignment()?;
    apk.rewind()?;
    let mut zip = ZipArchive::new(&mut *apk)?;
    if zip.len() != layout.entries.len() {
        return Err(fail("ZIP reader inventory disagrees with validated APK layout"));
    }
    check_revision(&mut zip, revision)?;
    let mut native = Vec::with_capacity(abis.len());
    for abi in abis {
        let name = abi.library_entry();
        let mut entry = zip.by_name(&name)?;
        let size = entry.size();
        let at = entry.data_start();
        let record = layout.entries.iter().find(|entry| entry.name == name)
            .ok_or_else(|| fail("native entry missing from validated APK layout"))?;
        if entry.compression() != CompressionMethod::Stored || entry.compressed_size() != size
            || at != record.data_at || size != u64::from(le32(&record.header, 24)) || at % PAGE != 0
        {
            return Err(fail(format!("native ZIP entry disagrees with validated stored/aligned extent: {name}")));
        }
        check_elf(&mut entry, size, abi)?;
        native.push((*abi, at, size));
    }
    let mut dex = dex;
    let mut actual = [0; 32768];
    for index in 0..zip.len() {
        let mut entry = zip.by_index(index)?;
        let size = entry.size();
        if let Some(expected) = dex.filter(|_| entry.name() == "classes.dex") {
            let mismatch = || fail("APK DEX does not match the generated native bridge");
            if size != expected.len() as u64 { return Err(mismatch()) }
            for chunk in expected.chunks(actual.len()) {
                entry.read_exact(&mut actual[..chunk.len()])?;
                if &actual[..chunk.len()] != chunk { return Err(mismatch()) }
            }
            if entry.read(&mut actual[..1])? != 0 { return Err(mismatch()) }
            dex = None;
        } else if io::copy(&mut entry.by_ref().take(size.saturating_add(1)), &mut io::sink())? != size {
            // Read a byte beyond the declared size to reach the CRC check at EOF.
            return Err(fail(format!("APK ZIP payload does not match declared size: {}", entry.name())));
        }
    }
    if dex.is_some() { return Err(fail("missing generated classes.dex in APK")) }
    drop(zip);
    for (abi, at, size) in native {
        crate::elf_contract::check(apk, at, size, abi)
            .map_err(|err| fail(format!("{}: {err}", abi.library_entry())))?;
    }
    Ok(())
}

pub(crate) fn check_revision(zip: &mut ZipArchive<impl Read + Seek>, revision: &str) -> Result<()> {
    let mut metadata = zip.by_name(VCS_ENTRY)?;
    let size = metadata.size();
    let mut contents = String::new();
    metadata.by_ref().take(4097).read_to_string(&mut contents)?;
    if contents.len() > 4096 || contents.len() as u64 != size || !revision_matches(&contents, revision) {
        return Err(fail("embedded APK VCS metadata does not match the exact source revision"));
    }
    Ok(())
}

fn revision_matches(mut text: &str, revision: &str) -> bool {
    fn token<'a>(text: &mut &'a str) -> Option<&'a str> {
        let mut rest = text.trim_start();
        while let Some(comment) = rest.strip_prefix('#') {
            rest = comment.split_once('\n').map_or("", |(_, tail)| tail.trim_start());
        }
        let len = match *rest.as_bytes().first()? {
            b'{' | b'}' | b'<' | b'>' | b':' | b';' | b',' => 1,
            b'"' => rest[1..].find('"').map_or(rest.len(), |i| i + 2),
            _ => rest.find(|c: char| c.is_ascii_whitespace() || "{}<>:;,\"#".contains(c)).unwrap_or(rest.len()),
        };
        let (value, tail) = rest.split_at(len);
        *text = tail;
        Some(value)
    }

    if token(&mut text) != Some("repositories") { return false }
    let mut open = token(&mut text);
    if open == Some(":") { open = token(&mut text) }
    let close = match open { Some("{") => "}", Some("<") => ">", _ => return false };
    let mut seen = 0;
    while let Some(key) = token(&mut text) {
        if key == close { return seen == 7 && token(&mut text).is_none() }
        if matches!(key, ";" | ",") { continue }
        if token(&mut text) != Some(":") { return false }
        let field = match (key, token(&mut text)) {
            ("system", Some("GIT")) => 1,
            ("local_root_path", Some("\"$PROJECT_DIR\"")) => 2,
            ("revision", Some(value)) if value.strip_prefix('"').and_then(|v| v.strip_suffix('"')) == Some(revision) => 4,
            _ => return false,
        };
        if seen & field != 0 { return false }
        seen |= field;
    }
    false
}

pub(crate) fn sha256(path: &Path) -> Result<String> {
    sha256_file(&mut File::open(path)?)
}

/// Hash the whole open file, regardless of the initial cursor; leave it at EOF.
pub(crate) fn sha256_file(input: &mut File) -> Result<String> {
    input.rewind()?;
    let mut digest = Sha256::new();
    let mut chunk = [0; 64 * 1024];
    loop {
        let n = input.read(&mut chunk)?;
        if n == 0 { break }
        digest.update(&chunk[..n]);
    }
    Ok(format!("{:x}", digest.finalize()))
}
