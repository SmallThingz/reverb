//! Bounded, section-header-independent checks of the ELF Android actually loads.
//! Symbol presence/kind/lookup are checked, not machine signatures or behavior.
use crate::apk::Abi;
use crate::archive::LIB;
use crate::components::{CLASSES, PACKAGE};
use crate::{fail, Result};
use std::collections::{BTreeMap, BTreeSet};
use std::io::{Read, Seek, SeekFrom};

const MAX_SYMBOLS: u32 = 1 << 20;
const MAX_STRING: usize = 16 * 1024;
const MAX_STRTAB: u64 = 64 * 1024 * 1024;
const PAGE: u64 = 16 * 1024;
const DT_GNU_HASH: u64 = 0x6fff_fef5;
const DT_VERSYM: u64 = 0x6fff_fff0;
const DT_VERDEF: u64 = 0x6fff_fffc;
const DT_VERDEFNUM: u64 = 0x6fff_fffd;

fn require(ok: bool, why: &str) -> Result<()> {
    if ok { Ok(()) } else { Err(fail(format!("ELF contract: {why}"))) }
}
fn add(a: u64, b: u64) -> Result<u64> { a.checked_add(b).ok_or_else(|| fail("ELF offset overflow")) }
fn mul(a: u64, b: u64) -> Result<u64> { a.checked_mul(b).ok_or_else(|| fail("ELF table size overflow")) }
fn u16le(b: &[u8], at: usize) -> u16 { u16::from_le_bytes([b[at], b[at + 1]]) }
fn u32le(b: &[u8], at: usize) -> u32 { u32::from_le_bytes(b[at..at + 4].try_into().expect("header width")) }
fn u64le(b: &[u8], at: usize) -> u64 { u64::from_le_bytes(b[at..at + 8].try_into().expect("header width")) }

struct Reader<'a, R> {
    file: &'a mut R, base: u64, len: u64,
    cache: [u8; 4096], cache_at: u64, cached: usize,
}
impl<R: Read + Seek> Reader<'_, R> {
    fn bytes(&mut self, mut at: u64, mut out: &mut [u8]) -> Result<()> {
        require(add(at, out.len() as u64)? <= self.len, "read outside library")?;
        while !out.is_empty() {
            if at < self.cache_at || at - self.cache_at >= self.cached as u64 {
                self.cache_at = at / 4096 * 4096;
                self.cached = (self.len - self.cache_at).min(4096) as usize;
                self.file.seek(SeekFrom::Start(add(self.base, self.cache_at)?))?;
                self.file.read_exact(&mut self.cache[..self.cached])?;
            }
            let start = (at - self.cache_at) as usize;
            let n = out.len().min(self.cached - start);
            out[..n].copy_from_slice(&self.cache[start..start + n]);
            at += n as u64;
            out = &mut out[n..];
        }
        Ok(())
    }
    fn word(&mut self, at: u64, width: u64) -> Result<u64> {
        let mut b = [0; 8];
        self.bytes(at, &mut b[..width as usize])?;
        Ok(u64le(&b, 0))
    }
    fn string(&mut self, table: u64, size: u64, index: u64) -> Result<Vec<u8>> {
        require(index < size, "dynamic string index outside DT_STRSZ")?;
        let mut value = Vec::new();
        let mut chunk = [0; 256];
        let available = (size - index).min(MAX_STRING as u64);
        while (value.len() as u64) < available {
            let n = (available - value.len() as u64).min(chunk.len() as u64) as usize;
            self.bytes(add(table, add(index, value.len() as u64)?)?, &mut chunk[..n])?;
            if let Some(end) = chunk[..n].iter().position(|b| *b == 0) {
                value.extend_from_slice(&chunk[..end]);
                return Ok(value);
            }
            value.extend_from_slice(&chunk[..n]);
        }
        Err(fail("ELF unterminated or oversized dynamic string"))
    }
}

#[derive(Clone, Copy)]
struct Load { at: u64, va: u64, size: u64, memory: u64, flags: u32 }
fn page_end(at: u64, page: u64) -> Result<u64> { Ok(add(at, page - 1)? & !(page - 1)) }

fn compatible_pages(a: Load, b: Load, page: u64) -> Result<()> {
    let a_start = a.va & !(page - 1);
    let b_start = b.va & !(page - 1);
    let start = a_start.max(b_start);
    let end = page_end(add(a.va, a.memory)?, page)?.min(page_end(add(b.va, b.memory)?, page)?);
    if start >= end { return Ok(()) }
    require(a.flags & 7 == b.flags & 7, "shared PT_LOAD pages change access protections")?;
    // Bionic zeros the partial last file page for writable segments and maps
    // anonymous pages after the rounded file end. Compatible sharing remains
    // allowed, but file-vs-zero-fill or file-translation differences do not.
    let cutoff = |load: Load| -> Result<u64> {
        let file_end = add(load.va, load.size)?;
        Ok((if load.flags & 2 != 0 { file_end } else { page_end(file_end, page)? }).clamp(start, end))
    };
    let file_end = cutoff(a)?;
    require(file_end == cutoff(b)?, "shared PT_LOAD pages mix file bytes and zero fill")?;
    if file_end > start {
        require(add(a.at & !(page - 1), start - a_start)? == add(b.at & !(page - 1), start - b_start)?,
            "shared PT_LOAD pages map different file bytes")?;
    }
    Ok(())
}

fn mapped(loads: &[Load], va: u64, size: u64) -> Result<u64> {
    let end = add(va, size)?;
    let mut result = None;
    for segment in loads {
        if va >= segment.va && end <= add(segment.va, segment.size)? {
            require(result.is_none(), "ambiguous virtual address mapping")?;
            require(segment.flags & 4 != 0, "dynamic table is not in a readable PT_LOAD")?;
            result = Some(add(segment.at, va - segment.va)?);
        }
    }
    result.ok_or_else(|| fail("ELF table is not wholly file-backed by PT_LOAD"))
}

struct Sysv { buckets: Vec<u32>, chains: Vec<u32> }
struct Gnu { buckets: Vec<u32>, bloom: Vec<u64>, shift: u32, first: u32, count: u32, chains: u64, bits: u32 }

fn words<R: Read + Seek>(r: &mut Reader<R>, at: u64, count: u32) -> Result<Vec<u32>> {
    require(count <= MAX_SYMBOLS, "oversized hash table")?;
    let mut values = Vec::with_capacity(count as usize);
    for i in 0..count { values.push(r.word(add(at, u64::from(i) * 4)?, 4)? as u32); }
    Ok(values)
}

fn sysv_table<R: Read + Seek>(r: &mut Reader<R>, loads: &[Load], va: u64) -> Result<Sysv> {
    require(va % 4 == 0, "unaligned SysV hash table")?;
    let at = mapped(loads, va, 8)?;
    let buckets = r.word(at, 4)? as u32;
    let count = r.word(add(at, 4)?, 4)? as u32;
    require(buckets > 0 && buckets <= MAX_SYMBOLS && count > 0 && count <= MAX_SYMBOLS, "invalid SysV hash dimensions")?;
    mapped(loads, va, add(8, mul(u64::from(buckets) + u64::from(count), 4)?)?)?;
    let buckets = words(r, add(at, 8)?, buckets)?;
    let chains = words(r, add(add(at, 8)?, buckets.len() as u64 * 4)?, count)?;
    require(buckets.iter().chain(&chains).all(|i| *i < count) && chains[0] == 0, "invalid SysV hash index")?;
    // Reject cyclic/shared bucket walks once; bounded O(nchain + nbucket).
    let mut visited = vec![false; count as usize];
    for &start in &buckets {
        let mut index = start;
        while index != 0 {
            require(!visited[index as usize], "cyclic or shared SysV hash chain")?;
            visited[index as usize] = true;
            index = chains[index as usize];
        }
    }
    Ok(Sysv { buckets, chains })
}

fn gnu_table<R: Read + Seek>(r: &mut Reader<R>, loads: &[Load], va: u64, width: u64) -> Result<Gnu> {
    require(va % width == 0, "unaligned GNU hash table")?;
    let at = mapped(loads, va, 16)?;
    let buckets = r.word(at, 4)? as u32;
    let first = r.word(add(at, 4)?, 4)? as u32;
    let bloom_count = r.word(add(at, 8)?, 4)? as u32;
    let shift = r.word(add(at, 12)?, 4)? as u32;
    require(buckets > 0 && buckets <= MAX_SYMBOLS && first > 0 && first <= MAX_SYMBOLS
        && bloom_count.is_power_of_two() && bloom_count <= MAX_SYMBOLS && shift < 32, "invalid GNU hash dimensions")?;
    let bucket_offset = add(16, mul(u64::from(bloom_count), width)?)?;
    let prefix = add(bucket_offset, u64::from(buckets) * 4)?;
    mapped(loads, va, prefix)?;
    let available = loads.iter().find(|load| va >= load.va && va - load.va < load.size)
        .map(|load| load.size - (va - load.va)).ok_or_else(|| fail("GNU hash outside file-backed load"))?;
    let mut bloom = Vec::with_capacity(bloom_count as usize);
    for i in 0..bloom_count { bloom.push(r.word(add(at, add(16, u64::from(i) * width)?)?, width)?); }
    let buckets = words(r, add(at, bucket_offset)?, buckets)?;
    let chains = add(at, prefix)?;
    let mut starts: Vec<_> = buckets.iter().copied().filter(|i| *i != 0).collect();
    starts.sort_unstable();
    let mut count = first;
    for start in starts {
        require(start == count, "GNU buckets must describe disjoint contiguous symbol chains")?;
        loop {
            require(count < MAX_SYMBOLS, "unterminated or oversized GNU hash chain")?;
            let offset = u64::from(count - first) * 4;
            require(add(prefix, add(offset, 4)?)? <= available, "GNU chain exceeds file-backed hash extent")?;
            let hash = r.word(add(chains, offset)?, 4)?;
            count += 1;
            if hash & 1 != 0 { break }
        }
    }
    Ok(Gnu { buckets, bloom, shift, first, count, chains, bits: (width * 8) as u32 })
}

fn gnu_hash(name: &[u8]) -> u32 { name.iter().fold(5381u32, |hash, byte| hash.wrapping_mul(33).wrapping_add(u32::from(*byte))) }
fn sysv_hash(name: &[u8]) -> u32 {
    let mut hash = 0u32;
    for byte in name {
        hash = hash.wrapping_shl(4).wrapping_add(u32::from(*byte));
        let high = hash & 0xf000_0000;
        hash ^= high >> 24;
        hash &= !high;
    }
    hash
}

#[derive(Clone, Copy)]
struct Symbol { name: u32, info: u8, other: u8, section: u16, value: u64, size: u64 }
struct Symbols {
    at: u64, count: u32, width: u64, strings: u64, strsz: u64, versions: Option<u64>,
    definitions: BTreeSet<u16>,
    sysv: Option<Sysv>, gnu: Option<Gnu>,
}
impl Symbols {
    fn symbol<R: Read + Seek>(&self, r: &mut Reader<R>, index: u32) -> Result<Symbol> {
        require(index < self.count, "dynamic symbol index outside hash-derived count")?;
        let mut bytes = [0; 24];
        r.bytes(add(self.at, u64::from(index) * self.width)?, &mut bytes[..self.width as usize])?;
        let (info, other, section, value, size) = if self.width == 16 {
            (bytes[12], bytes[13], u16le(&bytes, 14), u64::from(u32le(&bytes, 4)), u64::from(u32le(&bytes, 8)))
        } else {
            (bytes[4], bytes[5], u16le(&bytes, 6), u64le(&bytes, 8), u64le(&bytes, 16))
        };
        Ok(Symbol { name: u32le(&bytes, 0), info, other, section, value, size })
    }
    fn name<R: Read + Seek>(&self, r: &mut Reader<R>, symbol: Symbol) -> Result<Vec<u8>> {
        r.string(self.strings, self.strsz, u64::from(symbol.name))
    }
    fn candidate<R: Read + Seek>(&self, r: &mut Reader<R>, index: u32, name: &[u8]) -> Result<Option<Symbol>> {
        let symbol = self.symbol(r, index)?;
        if symbol.section == 0 || !matches!(symbol.info >> 4, 1 | 2) { return Ok(None) }
        if let Some(at) = self.versions {
            let version = r.word(add(at, u64::from(index) * 2)?, 2)? as u16;
            if version == 0 || version & 0x8000 != 0 { return Ok(None) }
            require(version == 1 || self.definitions.contains(&version), "export references missing version definition")?;
        }
        Ok((self.name(r, symbol)? == name).then_some(symbol))
    }
    fn lookup<R: Read + Seek>(&self, r: &mut Reader<R>, name: &str) -> Result<Option<Symbol>> {
        let mut result = None;
        if let Some(table) = &self.gnu {
            // Android prefers DT_GNU_HASH when both hash formats exist.
            let hash = gnu_hash(name.as_bytes());
            let word = table.bloom[((hash / table.bits) as usize) & (table.bloom.len() - 1)];
            let mask = (1u64 << (hash % table.bits)) | (1u64 << ((hash >> table.shift) % table.bits));
            if word & mask != mask { return Ok(None) }
            let mut index = table.buckets[hash as usize % table.buckets.len()];
            if index == 0 { return Ok(None) }
            loop {
                require(index >= table.first && index < self.count, "GNU lookup index outside symbol table")?;
                let chain = r.word(add(table.chains, u64::from(index - table.first) * 4)?, 4)? as u32;
                if (chain ^ hash) >> 1 == 0 {
                    if let Some(symbol) = self.candidate(r, index, name.as_bytes())? {
                        require(result.is_none(), "ambiguous exported dynamic symbol")?;
                        result = Some(symbol);
                    }
                }
                if chain & 1 != 0 { break }
                index += 1;
            }
        } else if let Some(table) = &self.sysv {
            let hash = sysv_hash(name.as_bytes());
            let mut index = table.buckets[hash as usize % table.buckets.len()];
            let mut steps = 0;
            while index != 0 {
                require(steps < self.count, "cyclic SysV lookup")?;
                if let Some(symbol) = self.candidate(r, index, name.as_bytes())? {
                    require(result.is_none(), "ambiguous exported dynamic symbol")?;
                    result = Some(symbol);
                }
                index = table.chains[index as usize];
                steps += 1;
            }
        }
        Ok(result)
    }
    fn callable(symbol: Option<Symbol>, name: &str, loads: &[Load], machine: u16) -> Result<()> {
        let symbol = symbol.ok_or_else(|| fail(format!("ELF missing dynamically reachable JNI export: {name}")))?;
        let thumb = machine == 40 && symbol.value & 1 != 0;
        let start = if thumb { symbol.value & !1 } else { symbol.value };
        let instruction = match machine { 183 => 4, 40 if !thumb => 4, 40 | 243 => 2, _ => 1 };
        let end = add(start, symbol.size.max(instruction))?;
        require(symbol.info & 15 == 2 && matches!(symbol.other & 3, 0 | 3)
            && symbol.section < 0xff00 && start != 0 && start % instruction == 0
            && loads.iter().any(|load| load.flags & 1 != 0 && start >= load.va
                && end <= load.va + load.size), &format!("JNI export is not a defined executable STT_FUNC: {name}"))
    }
}

fn version_definitions<R: Read + Seek>(
    r: &mut Reader<R>, loads: &[Load], tags: &BTreeMap<u64, u64>, strings: u64, strsz: u64,
) -> Result<BTreeSet<u16>> {
    let mut definitions = BTreeSet::new();
    let (mut va, count) = match (tags.get(&DT_VERDEF), tags.get(&DT_VERDEFNUM)) {
        (None, None) => return Ok(definitions),
        (Some(&va), Some(&count)) => (va, count),
        _ => return Err(fail("ELF incomplete DT_VERDEF/DT_VERDEFNUM pair")),
    };
    require(count > 0 && count <= 32767, "invalid version definition count")?;
    let mut auxiliaries = 0u64;
    let mut seen = BTreeSet::new();
    for i in 0..count {
        let mut bytes = [0; 20];
        require(va % 4 == 0, "unaligned version definition")?;
        r.bytes(mapped(loads, va, 20)?, &mut bytes)?;
        let index = u16le(&bytes, 4);
        let entries = u64::from(u16le(&bytes, 6));
        let next = u64::from(u32le(&bytes, 16));
        let aux = u64::from(u32le(&bytes, 12));
        require(u16le(&bytes, 0) == 1 && index > 0 && index < 0x8000 && entries > 0
            && seen.insert(index) && aux >= 20 && aux % 4 == 0
            && (if i + 1 == count { next == 0 } else { next >= 20 && next % 4 == 0 }), "invalid version definition")?;
        // Bionic skips VER_FLG_BASE when constructing usable version definitions.
        // This validates referenced definitions; plain dlsym itself does not require one.
        if u16le(&bytes, 2) & 1 == 0 { definitions.insert(index); }
        auxiliaries = add(auxiliaries, entries)?;
        require(auxiliaries <= 65536, "oversized version auxiliary lists")?;
        let mut entry = add(va, aux)?;
        for j in 0..entries {
            require(next == 0 || add(entry, 8)? <= add(va, next)?, "overlapping version definitions")?;
            let at = mapped(loads, entry, 8)?;
            let name_index = r.word(at, 4)?;
            let name = r.string(strings, strsz, name_index)?;
            require(!name.is_empty(), "empty version definition name")?;
            if j == 0 { require(sysv_hash(&name) == u32le(&bytes, 8), "version definition hash mismatch")?; }
            let step = r.word(add(at, 4)?, 4)?;
            require(if j + 1 == entries { step == 0 } else { step >= 8 && step % 4 == 0 }, "invalid version auxiliary chain")?;
            entry = add(entry, step)?;
        }
        va = add(va, next)?;
    }
    Ok(definitions)
}

fn mangle(text: &str) -> String {
    use std::fmt::Write;
    let mut name = String::new();
    for unit in text.encode_utf16() {
        match unit {
            0x2f => name.push('_'),
            0x5f => name.push_str("_1"),
            0x3b => name.push_str("_2"),
            0x5b => name.push_str("_3"),
            0x30..=0x39 | 0x41..=0x5a | 0x61..=0x7a => name.push(char::from_u32(u32::from(unit)).expect("ASCII")),
            _ => { write!(name, "_0{unit:04x}").expect("String write"); }
        }
    }
    name
}

fn exports<R: Read + Seek>(symbols: &Symbols, r: &mut Reader<R>, loads: &[Load], machine: u16) -> Result<()> {
    Symbols::callable(symbols.lookup(r, "JNI_OnLoad")?, "JNI_OnLoad", loads, machine)?;
    let mut signatures = BTreeSet::new();
    for class in CLASSES {
        // Includes abstract native bases and callback-only classes, not just manifest components.
        let owner = format!("{PACKAGE}/{}", class.name);
        for native in class.methods {
            let parameters = native.signature.strip_prefix('(').and_then(|s| s.split_once(')'))
                .filter(|(_, result)| !result.is_empty()).map(|(args, _)| args)
                .ok_or_else(|| fail("invalid generated native method descriptor"))?;
            let short = format!("Java_{}_{}", mangle(&owner), mangle(native.name));
            let long = format!("{short}__{}", mangle(parameters));
            require(signatures.insert(long.clone()), "duplicate JNI parameter signature in generated methods")?;
            let overloaded = class.methods.iter().filter(|method| method.name == native.name).count() > 1;
            let short_symbol = symbols.lookup(r, &short)?;
            if overloaded {
                require(short_symbol.is_none(), &format!("overloaded JNI method exports ambiguous short name: {short}"))?;
                Symbols::callable(symbols.lookup(r, &long)?, &long, loads, machine)?;
            } else if short_symbol.is_some() {
                Symbols::callable(short_symbol, &short, loads, machine)?;
            } else {
                Symbols::callable(symbols.lookup(r, &long)?, &long, loads, machine)?;
            }
        }
    }
    Ok(())
}

/// Inspect a library directly in an existing file/ZIP extent. Does not own or reopen it.
pub(crate) fn check<R: Read + Seek>(file: &mut R, base: u64, len: u64, abi: &Abi) -> Result<()> {
    require(add(base, len)? <= file.seek(SeekFrom::End(0))?, "library extent exceeds file")?;
    let mut r = Reader { file, base, len, cache: [0; 4096], cache_at: 0, cached: 0 };
    require(matches!(abi.elf_class, 1 | 2), "unsupported ELF class")?;
    let (ehsize, phsize, width, meta) = if abi.elf_class == 1 { (52, 32, 4, 40) } else { (64, 56, 8, 52) };
    let mut header = [0; 64];
    r.bytes(0, &mut header[..ehsize])?;
    require(&header[..4] == b"\x7fELF" && header[4..7] == [abi.elf_class, 1, 1]
        && u16le(&header, 16) == 3 && u16le(&header, 18) == abi.elf_machine
        && u32le(&header, 20) == 1 && usize::from(u16le(&header, meta)) == ehsize
        && usize::from(u16le(&header, meta + 2)) == phsize, "wrong ELF type, architecture or header")?;
    let phoff = if width == 4 { u64::from(u32le(&header, 28)) } else { u64le(&header, 32) };
    let phnum = u64::from(u16le(&header, meta + 4));
    let phbytes = mul(phnum, phsize as u64)?;
    require(phnum > 0 && phbytes <= 65536 && phoff >= ehsize as u64 && phoff % width == 0
        && add(phoff, phbytes)? <= len, "invalid program header table")?;
    let mut loads: Vec<Load> = Vec::new();
    let mut dynamic = None;
    let mut phdr = None;
    for i in 0..phnum {
        let mut bytes = [0; 56];
        r.bytes(add(phoff, i * phsize as u64)?, &mut bytes[..phsize])?;
        let kind = u32le(&bytes, 0);
        if !matches!(kind, 1 | 2 | 6) { continue }
        let (at, va, size, memory, flags, align) = if width == 4 {
            (u64::from(u32le(&bytes, 4)), u64::from(u32le(&bytes, 8)), u64::from(u32le(&bytes, 16)),
                u64::from(u32le(&bytes, 20)), u32le(&bytes, 24), u64::from(u32le(&bytes, 28)))
        } else {
            (u64le(&bytes, 8), u64le(&bytes, 16), u64le(&bytes, 32), u64le(&bytes, 40), u32le(&bytes, 4), u64le(&bytes, 48))
        };
        let end = add(va, memory)?;
        require(size <= memory && add(at, size)? <= len && (width != 4 || end <= 1 << 32), "invalid segment extent")?;
        let load = Load { at, va, size, memory, flags };
        if kind == 1 {
            require(align >= PAGE && align.is_power_of_two() && at % align == va % align, "PT_LOAD not 16-KiB aligned")?;
            let rounded_end = page_end(end, PAGE)?;
            require(width != 4 || rounded_end <= 1 << 32, "rounded PT_LOAD exceeds ELF32 address space")?;
            require(flags & 3 != 3, "Android rejects writable executable PT_LOAD segments")?;
            require(loads.last().is_none_or(|old| old.va <= va), "PT_LOAD segments are not in ascending virtual address order")?;
            require(loads.iter().all(|old| memory == 0 || old.memory == 0
                || end <= old.va || old.va + old.memory <= va), "ambiguous overlapping PT_LOAD mappings")?;
            for &old in &loads {
                // The APK supports both 4-KiB and 16-KiB page-size devices.
                compatible_pages(old, load, 4096)?;
                compatible_pages(old, load, PAGE)?;
            }
            loads.push(load);
        } else if kind == 2 {
            require(dynamic.replace(load).is_none(), "multiple PT_DYNAMIC segments")?;
        } else {
            require(phdr.replace(load).is_none(), "multiple PT_PHDR segments")?;
        }
    }
    require(!loads.is_empty(), "missing PT_LOAD")?;
    let phdr_va = if let Some(phdr) = phdr {
        require(phdr.at == phoff && phdr.size >= phbytes && mapped(&loads, phdr.va, phdr.size)? == phoff,
            "PT_PHDR does not describe the file-backed program header table")?;
        phdr.va
    } else {
        // Bionic's fallback examines the FIRST PT_LOAD, not any later offset-zero load.
        let first = loads[0];
        require(first.at == 0 && add(phoff, phbytes)? <= first.size,
            "first PT_LOAD does not contain the runtime program header table")?;
        add(first.va, phoff)?
    };
    require(phdr_va % width == 0 && mapped(&loads, phdr_va, phbytes)? == phoff,
        "runtime program headers differ from the inspected on-disk table")?;
    let dynamic = dynamic.ok_or_else(|| fail("ELF missing PT_DYNAMIC"))?;
    let entsize = width * 2;
    require(dynamic.va % width == 0 && dynamic.size >= entsize && dynamic.size % entsize == 0 && dynamic.size / entsize <= 65536
        && mapped(&loads, dynamic.va, dynamic.size)? == dynamic.at, "invalid PT_DYNAMIC mapping")?;
    let mut tags = BTreeMap::new();
    let mut needed = Vec::new();
    let mut terminated = false;
    for i in 0..dynamic.size / entsize {
        let at = add(dynamic.at, i * entsize)?;
        let tag = r.word(at, width)?;
        let value = r.word(add(at, width)?, width)?;
        if tag == 0 { terminated = true; break }
        if tag == 1 {
            require(needed.len() < 64, "too many DT_NEEDED entries")?;
            needed.push(value);
        } else if matches!(tag, 4 | 5 | 6 | 10 | 11 | 14 | DT_GNU_HASH | DT_VERSYM | DT_VERDEF | DT_VERDEFNUM) {
            require(tags.insert(tag, value).is_none(), "duplicate dynamic singleton tag")?;
        }
    }
    require(terminated, "unterminated PT_DYNAMIC")?;
    let tag = |key| tags.get(&key).copied().ok_or_else(|| fail(format!("ELF missing dynamic tag {key:#x}")));
    let strsz = tag(10)?;
    require(strsz > 0 && strsz <= MAX_STRTAB, "invalid DT_STRSZ")?;
    let strings = mapped(&loads, tag(5)?, strsz)?;
    require(r.word(strings, 1)? == 0 && r.word(add(strings, strsz - 1)?, 1)? == 0, "invalid dynamic string table boundaries")?;
    require(r.string(strings, strsz, tag(14)?)? == LIB.as_bytes(), "SONAME must be libreverb.so")?;
    let mut dependencies = BTreeSet::new();
    for index in needed {
        let name = r.string(strings, strsz, index)?;
        // Exact source links: libc + Rust std/unwind (c/m/dl/log), process_errors (log).
        // All other dependencies, including shared Rust/unwind/C++, are unshipped.
        require(matches!(name.as_slice(), b"libc.so" | b"libdl.so" | b"libm.so" | b"liblog.so"),
            &format!("unshipped/nonapproved DT_NEEDED: {}", String::from_utf8_lossy(&name)))?;
        require(dependencies.insert(name), "duplicate DT_NEEDED")?;
    }
    let sysv = tags.get(&4).map(|va| sysv_table(&mut r, &loads, *va)).transpose()?;
    let gnu = tags.get(&DT_GNU_HASH).map(|va| gnu_table(&mut r, &loads, *va, width)).transpose()?;
    let count = match (&sysv, &gnu) {
        (Some(a), Some(b)) => { require(a.chains.len() == b.count as usize, "GNU/SysV symbol counts disagree")?; b.count }
        (Some(a), None) => a.chains.len() as u32,
        (None, Some(b)) => b.count,
        _ => return Err(fail("ELF has no dynamic symbol lookup hash table")),
    };
    let syment = if width == 4 { 16 } else { 24 };
    require(tag(11)? == syment, "invalid DT_SYMENT")?;
    require(tag(6)? % width == 0 && tags.get(&DT_VERSYM).is_none_or(|va| va % 2 == 0), "unaligned dynamic symbol/version table")?;
    let at = mapped(&loads, tag(6)?, mul(u64::from(count), syment)?)?;
    let versions = tags.get(&DT_VERSYM).map(|va| mapped(&loads, *va, u64::from(count) * 2)).transpose()?;
    let definitions = version_definitions(&mut r, &loads, &tags, strings, strsz)?;
    let symbols = Symbols { at, count, width: syment, strings, strsz, versions, definitions, sysv, gnu };
    let null = symbols.symbol(&mut r, 0)?;
    require(null.name == 0 && null.info == 0 && null.other == 0 && null.section == 0 && null.value == 0 && null.size == 0,
        "nonzero null dynamic symbol")?;
    exports(&symbols, &mut r, &loads, abi.elf_machine)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::apk::ABIS;
    use std::io::Cursor;

    const CODE: usize = 0x10000;
    const ON_LOAD: &str = "JNI_OnLoad";
    const TOUCH: &str = "Java_app_smallthingz_reverb_NativeView_onTouchEvent";
    const TOUCH_LONG: &str = "Java_app_smallthingz_reverb_NativeView_onTouchEvent__Landroid_view_MotionEvent_2";

    fn put(bytes: &mut [u8], at: usize, width: usize, value: u64) {
        bytes[at..at + width].copy_from_slice(&value.to_le_bytes()[..width]);
    }
    fn rejected<T>(result: Result<T>, message: &str) {
        match result {
            Ok(_) => panic!("accepted input that should reject: {message}"),
            Err(error) => assert!(error.to_string().contains(message), "wanted {message:?}, got {error}"),
        }
    }
    fn abi64() -> &'static Abi { ABIS.iter().find(|abi| abi.name == "arm64-v8a").unwrap() }
    fn names() -> Vec<String> {
        std::iter::once(ON_LOAD.to_owned()).chain(CLASSES.iter().flat_map(|class| {
            class.methods.iter().map(move |method| format!("Java_{}_{}",
                mangle(&format!("{PACKAGE}/{}", class.name)), mangle(method.name)))
        })).collect()
    }
    fn string(bytes: &mut Vec<u8>, value: &str) -> u64 {
        let index = bytes.len() as u64;
        bytes.extend_from_slice(value.as_bytes());
        bytes.push(0);
        index
    }
    fn align(at: usize, alignment: usize) -> usize { (at + alignment - 1) & !(alignment - 1) }

    // Pure in-memory input construction. No files, SDK, subprocesses or ELF tools.
    // A readable table segment and a separate RX segment leave room for isolated mutations.
    #[derive(Clone)]
    struct Elf {
        bytes: Vec<u8>, width: usize, phoff: usize, phsize: usize, meta: usize,
        tags: BTreeMap<u64, usize>, sysv: usize, gnu: usize, chain: usize,
        symbols: usize, syment: usize, strings: usize, versions: usize, definition: usize,
        version_name: u64, names: Vec<String>,
    }
    impl Elf {
        fn new(abi: &Abi, names: Vec<String>) -> Self {
            let (width, phoff, phsize, meta, syment) = if abi.elf_class == 1 {
                (4, 52, 32, 40, 16)
            } else { (8, 64, 56, 52, 24) };
            let count = names.len() + 1;
            let mut strings = vec![0];
            let soname = string(&mut strings, "libreverb.so");
            let needed = string(&mut strings, "libc.so");
            let version_name = string(&mut strings, "VERB_1");
            let offsets: Vec<_> = names.iter().map(|name| string(&mut strings, name)).collect();
            let sysv = 0x600;
            // Extra zero chain slot permits a structurally valid mismatched nchain test.
            let gnu = align(sysv + 12 + count * 4 + 8, width);
            let chain = gnu + 16 + width + 4;
            let symbols = align(chain + names.len() * 4, width);
            let str_at = symbols + count * syment;
            let versions = align(str_at + strings.len(), 2);
            let definition = align(versions + count * 2, 4);
            assert!(definition + 64 < CODE, "bounded regression model outgrew its table segment");
            let mut elf = Self { bytes: vec![0; CODE + 64], width, phoff, phsize, meta,
                tags: BTreeMap::new(), sysv, gnu, chain, symbols, syment, strings: str_at,
                versions, definition, version_name, names };
            elf.bytes[..7].copy_from_slice(&[0x7f, b'E', b'L', b'F', abi.elf_class, 1, 1]);
            put(&mut elf.bytes, 16, 2, 3);
            put(&mut elf.bytes, 18, 2, u64::from(abi.elf_machine));
            put(&mut elf.bytes, 20, 4, 1);
            put(&mut elf.bytes, if width == 4 { 28 } else { 32 }, width, phoff as u64);
            put(&mut elf.bytes, meta, 2, phoff as u64);
            put(&mut elf.bytes, meta + 2, 2, phsize as u64);
            put(&mut elf.bytes, meta + 4, 2, 4);
            elf.ph(0, 1, 0, 0, CODE as u64, CODE as u64, 4);
            elf.ph(1, 1, CODE as u64, CODE as u64, 64, 64, 5);
            elf.ph(2, 2, 0x400, 0x400, (12 * width * 2) as u64, (12 * width * 2) as u64, 4);
            elf.ph(3, 6, phoff as u64, phoff as u64, (4 * phsize) as u64, (4 * phsize) as u64, 4);
            for (i, (tag, value)) in [
                (4, sysv as u64), (DT_GNU_HASH, gnu as u64), (5, str_at as u64),
                (10, strings.len() as u64), (6, symbols as u64), (11, syment as u64),
                (14, soname), (1, needed), (DT_VERSYM, versions as u64),
                (DT_VERDEF, definition as u64), (DT_VERDEFNUM, 1),
            ].into_iter().enumerate() {
                let slot = 0x400 + i * width * 2;
                elf.tags.insert(tag, slot);
                put(&mut elf.bytes, slot, width, if i >= 9 { 0x7000_0000 + i as u64 } else { tag });
                put(&mut elf.bytes, slot + width, width, value);
            }
            put(&mut elf.bytes, sysv, 4, 1);
            put(&mut elf.bytes, sysv + 4, 4, count as u64);
            put(&mut elf.bytes, sysv + 8, 4, 1);
            for i in 1..count - 1 { put(&mut elf.bytes, sysv + 12 + i * 4, 4, (i + 1) as u64); }
            for (offset, value) in [(0, 1), (4, 1), (8, 1), (12, 5)] { put(&mut elf.bytes, gnu + offset, 4, value); }
            put(&mut elf.bytes, gnu + 16 + width, 4, 1);
            let mut bloom = 0u64;
            for (i, name) in elf.names.iter().enumerate() {
                let hash = gnu_hash(name.as_bytes());
                let bits = (width * 8) as u32;
                bloom |= (1u64 << (hash % bits)) | (1u64 << ((hash >> 5) % bits));
                put(&mut elf.bytes, chain + i * 4, 4, u64::from((hash & !1) | ((i + 1 == elf.names.len()) as u32)));
                let at = symbols + (i + 1) * syment;
                put(&mut elf.bytes, at, 4, offsets[i]);
                if width == 4 {
                    put(&mut elf.bytes, at + 4, 4, CODE as u64);
                    put(&mut elf.bytes, at + 8, 4, 4);
                    elf.bytes[at + 12] = 0x12;
                    put(&mut elf.bytes, at + 14, 2, 1);
                } else {
                    elf.bytes[at + 4] = 0x12;
                    put(&mut elf.bytes, at + 6, 2, 1);
                    put(&mut elf.bytes, at + 8, 8, CODE as u64);
                    put(&mut elf.bytes, at + 16, 8, 4);
                }
                put(&mut elf.bytes, versions + (i + 1) * 2, 2, 1);
            }
            put(&mut elf.bytes, gnu + 16, width, bloom);
            elf.bytes[str_at..str_at + strings.len()].copy_from_slice(&strings);
            elf
        }
        fn valid(abi: &Abi) -> Self { Self::new(abi, names()) }
        fn ph(&mut self, index: usize, kind: u32, at: u64, va: u64, size: u64, memory: u64, flags: u32) {
            let p = self.phoff + index * self.phsize;
            self.bytes[p..p + self.phsize].fill(0);
            put(&mut self.bytes, p, 4, u64::from(kind));
            let fields = if self.width == 4 {
                [(4, at), (8, va), (16, size), (20, memory), (28, PAGE)]
            } else { [(8, at), (16, va), (32, size), (40, memory), (48, PAGE)] };
            for (offset, value) in fields { put(&mut self.bytes, p + offset, self.width, value); }
            put(&mut self.bytes, p + if self.width == 4 { 24 } else { 4 }, 4, u64::from(flags));
        }
        fn index(&self, name: &str) -> usize { self.names.iter().position(|n| n == name).unwrap() + 1 }
        fn info(&mut self, name: &str, info: u8) {
            let at = self.symbols + self.index(name) * self.syment + if self.width == 4 { 12 } else { 4 };
            self.bytes[at] = info;
        }
        fn tag(&mut self, tag: u64, value: u64) {
            put(&mut self.bytes, self.tags[&tag] + self.width, self.width, value);
        }
        fn enable(&mut self, tag: u64, enabled: bool) {
            put(&mut self.bytes, self.tags[&tag], self.width, if enabled { tag } else { 0x7000_0000 });
        }
        fn version(&mut self, value: u64) {
            let at = self.versions + self.index(ON_LOAD) * 2;
            put(&mut self.bytes, at, 2, value);
        }
        fn define(&mut self) {
            self.enable(DT_VERDEF, true);
            self.enable(DT_VERDEFNUM, true);
            let at = self.definition;
            for (offset, width, value) in [(0, 2, 1), (4, 2, 2), (6, 2, 1),
                (8, 4, u64::from(sysv_hash(b"VERB_1"))), (12, 4, 20), (20, 4, self.version_name)] {
                put(&mut self.bytes, at + offset, width, value);
            }
            self.version(2);
        }
        fn check(&self, abi: &Abi) -> Result<()> { check(&mut Cursor::new(self.bytes.as_slice()), 0, self.bytes.len() as u64, abi) }
    }

    #[test]
    fn literal_jni_and_hash_oracles() {
        for (input, expected) in [
            ("app/smallthingz/reverb/MainActivity", "app_smallthingz_reverb_MainActivity"),
            ("run_1", "run_11"), ("Outer$Inner", "Outer_00024Inner"),
            ("[[ILjava/lang/String;[Ljava/lang/Object;", "_3_3ILjava_lang_String_2_3Ljava_lang_Object_2"),
            ("éλ😀", "_000e9_003bb_0d83d_0de00"), ("", ""),
        ] { assert_eq!(mangle(input), expected); }
        assert_ne!(mangle("😀"), "_01f600");
        assert_eq!(gnu_hash(b""), 5381);
        assert_eq!(gnu_hash(b"a"), 177670);
        assert_eq!(gnu_hash(b"abc"), 193485963);
        assert_eq!(sysv_hash(b""), 0);
        assert_eq!(sysv_hash(b"abc"), 26499);
    }

    #[test]
    fn complete_generated_inventory_all_abis_and_nonzero_base() {
        for abi in ABIS {
            let elf = Elf::valid(abi);
            elf.check(abi).unwrap();
            let mut fallback = elf.clone();
            put(&mut fallback.bytes, elf.phoff + 3 * elf.phsize, 4, 0);
            fallback.check(abi).unwrap();
            let mut enclosing = vec![0xa5; 37];
            enclosing.extend_from_slice(&elf.bytes);
            enclosing.extend_from_slice(&[0x5a; 16]);
            check(&mut Cursor::new(&enclosing), 37, elf.bytes.len() as u64, abi).unwrap();
            rejected(check(&mut Cursor::new(&enclosing), 37, elf.bytes.len() as u64 - 1, abi), "invalid segment extent");
            rejected(check(&mut Cursor::new(&enclosing), u64::MAX, 1, abi), "offset overflow");
        }
    }

    #[test]
    fn actual_jni_short_long_and_precedence() {
        let abi = abi64();
        Elf::valid(abi).check(abi).unwrap();
        for (short, long) in [
            ("Java_app_smallthingz_reverb_MainActivity_onRequestPermissionsResult",
                "Java_app_smallthingz_reverb_MainActivity_onRequestPermissionsResult__I_3Ljava_lang_String_2_3I"),
            (TOUCH, TOUCH_LONG),
            ("Java_app_smallthingz_reverb_ReverbApplication_onLowMemory", "Java_app_smallthingz_reverb_ReverbApplication_onLowMemory__"),
        ] {
            let mut inventory = names();
            *inventory.iter_mut().find(|name| name.as_str() == short).unwrap() = long.into();
            Elf::new(abi, inventory).check(abi).unwrap();
        }
        for missing in [ON_LOAD, "Java_app_smallthingz_reverb_NativeUncaughtExceptionHandler_uncaughtException",
            "Java_app_smallthingz_reverb_RecordingTileService_onStartListening"] {
            let inventory = names().into_iter().filter(|name| name.as_str() != missing).collect();
            rejected(Elf::new(abi, inventory).check(abi), &format!("missing dynamically reachable JNI export: {missing}"));
        }
        for wrong in [
            "Java_app_smallthingz_reverb_NativeView_onTouchEvent__Landroid/view/MotionEvent;",
            "Java_app_smallthingz_reverb_NativeView_onTouchEvent__Landroid_view_MotionEvent_2Z",
        ] {
            let mut inventory = names();
            *inventory.iter_mut().find(|name| name.as_str() == TOUCH).unwrap() = wrong.into();
            rejected(Elf::new(abi, inventory).check(abi), TOUCH_LONG);
        }
        let mut inventory = names();
        inventory.push(TOUCH_LONG.into());
        let mut elf = Elf::new(abi, inventory);
        elf.info(TOUCH_LONG, 0x11); // reachable GLOBAL OBJECT, ignored while short FUNC exists
        elf.check(abi).unwrap();
        elf.info(TOUCH_LONG, 0x12);
        elf.info(TOUCH, 0x11); // reachable wrong short must not fall through to valid long
        rejected(elf.check(abi), &format!("not a defined executable STT_FUNC: {TOUCH}"));
        // Current CLASSES has no same-class native overloads. Its overload and
        // return-only duplicate branches remain unexercised, not copied into tests.
    }

    #[test]
    fn mapping_conflicts_at_both_page_sizes() {
        let a = Load { at: 0, va: 0, size: 0x1000, memory: 0x1800, flags: 4 };
        let b = Load { at: 0x1800, va: 0x1800, size: 0x800, memory: 0x800, flags: 4 };
        for (a, b) in [(a, b), (b, a)] {
            compatible_pages(a, b, PAGE).unwrap();
            rejected(compatible_pages(a, b, 4096), "mix file bytes and zero fill");
        }
        let a = Load { size: 0x1800, ..a };
        for page in [4096, PAGE] {
            compatible_pages(a, b, page).unwrap();
            rejected(compatible_pages(a, Load { flags: 5, ..b }, page), "access protections");
            rejected(compatible_pages(a, Load { at: b.at + PAGE, ..b }, page), "different file bytes");
            rejected(page_end(u64::MAX, page), "offset overflow");
        }
        assert_eq!(mapped(&[a], 0x100, 4).unwrap(), 0x100);
        rejected(mapped(&[a, a], 0x100, 4), "ambiguous virtual address");
        rejected(mapped(&[Load { size: 0x100, ..a }], 0x100, 1), "not wholly file-backed");
        rejected(mapped(&[Load { flags: 1, ..a }], 0x100, 4), "not in a readable PT_LOAD");
    }

    #[test]
    fn full_check_load_order_and_four_kib_conflict() {
        let abi = abi64();
        let mut elf = Elf::valid(abi);
        elf.check(abi).unwrap();
        let mut swapped = elf.clone();
        let a = elf.bytes[elf.phoff..elf.phoff + elf.phsize].to_vec();
        let b = elf.bytes[elf.phoff + elf.phsize..elf.phoff + 2 * elf.phsize].to_vec();
        swapped.bytes[elf.phoff..elf.phoff + elf.phsize].copy_from_slice(&b);
        swapped.bytes[elf.phoff + elf.phsize..elf.phoff + 2 * elf.phsize].copy_from_slice(&a);
        rejected(swapped.check(abi), "ascending virtual address order");
        elf.bytes.resize(0x16000, 0);
        put(&mut elf.bytes, elf.meta + 4, 2, 6);
        elf.ph(3, 6, elf.phoff as u64, elf.phoff as u64, (6 * elf.phsize) as u64, (6 * elf.phsize) as u64, 4);
        elf.ph(4, 1, 0x14000, 0x14000, 0x1800, 0x1800, 4);
        elf.ph(5, 1, 0x15800, 0x15800, 0x800, 0x800, 4);
        elf.check(abi).unwrap();
        elf.ph(4, 1, 0x14000, 0x14000, 0x1000, 0x1800, 4);
        rejected(elf.check(abi), "mix file bytes and zero fill");
    }

    #[test]
    fn phdr_header_and_pointer_rejections() {
        let abi = abi64();
        let baseline = Elf::valid(abi);
        baseline.check(abi).unwrap();
        for (at, width, value, message) in [
            (4, 1, 1, "wrong ELF type"), (32, 8, 65, "invalid program header table"),
            (baseline.phoff + baseline.phsize + 48, 8, 4096, "PT_LOAD not 16-KiB aligned"),
            (baseline.phoff + baseline.phsize + 48, 8, PAGE + PAGE / 2, "PT_LOAD not 16-KiB aligned"),
            (baseline.phoff + baseline.phsize + 16, 8, CODE as u64 + 4, "PT_LOAD not 16-KiB aligned"),
            (baseline.phoff + 3 * baseline.phsize + 16, 8, baseline.phoff as u64 + 8, "PT_PHDR does not describe"),
            (baseline.phoff + 2 * baseline.phsize + 16, 8, 0x401, "invalid PT_DYNAMIC mapping"),
            (baseline.phoff + 4, 4, 0, "not in a readable PT_LOAD"),
            (baseline.phoff + baseline.phsize + 4, 4, 7, "writable executable PT_LOAD"),
        ] {
            let mut elf = baseline.clone();
            put(&mut elf.bytes, at, width, value);
            rejected(elf.check(abi), message);
        }
        for (tag, value, message) in [
            (4, baseline.sysv as u64 + 1, "unaligned SysV"),
            (DT_GNU_HASH, baseline.gnu as u64 + 4, "unaligned GNU"),
            (6, baseline.symbols as u64 + 1, "unaligned dynamic symbol"),
            (DT_VERSYM, baseline.versions as u64 + 1, "unaligned dynamic symbol"),
            (5, (CODE + 64) as u64, "not wholly file-backed"),
            (6, u64::MAX - 7, "offset overflow"),
        ] {
            let mut elf = baseline.clone();
            elf.tag(tag, value);
            rejected(elf.check(abi), message);
        }
        let mut elf = baseline.clone();
        let short = (elf.phoff + 4 * elf.phsize - 1) as u64;
        elf.ph(0, 1, 0, 0, short, CODE as u64, 4);
        rejected(elf.check(abi), "not wholly file-backed");
        put(&mut elf.bytes, elf.phoff + 3 * elf.phsize, 4, 0);
        rejected(elf.check(abi), "first PT_LOAD does not contain the runtime program header");
    }

    #[test]
    fn callable_alignment_minimum_extent_and_metadata() {
        let code = Load { at: 0, va: 0x4000, size: 4, memory: 16, flags: 5 };
        let symbol = Symbol { name: 0, info: 0x12, other: 0, section: 1, value: 0x4000, size: 0 };
        for machine in [183, 40, 243, 3, 62] { Symbols::callable(Some(symbol), "f", &[code], machine).unwrap(); }
        for machine in [183, 40] {
            rejected(Symbols::callable(Some(Symbol { value: 0x4002, ..symbol }), "f", &[Load { size: 8, ..code }], machine), "not a defined executable");
            rejected(Symbols::callable(Some(symbol), "f", &[Load { size: 3, ..code }], machine), "not a defined executable");
        }
        let tail = Load { size: 2, ..code };
        Symbols::callable(Some(Symbol { value: 0x4001, ..symbol }), "f", &[tail], 40).unwrap();
        Symbols::callable(Some(symbol), "f", &[tail], 243).unwrap();
        rejected(Symbols::callable(Some(Symbol { value: 0x4001, ..symbol }), "f", &[code], 243), "not a defined executable");
        Symbols::callable(Some(Symbol { value: 0x4001, ..symbol }), "f", &[code], 62).unwrap();
        for bad in [Symbol { info: 0x11, ..symbol }, Symbol { other: 2, ..symbol },
            Symbol { section: 0xfff1, ..symbol }, Symbol { size: 5, ..symbol }] {
            rejected(Symbols::callable(Some(bad), "f", &[code], 183), "not a defined executable");
        }
        Symbols::callable(Some(Symbol { info: 0x22, other: 3, ..symbol }), "f", &[code], 183).unwrap();
        rejected(Symbols::callable(Some(symbol), "f", &[Load { flags: 4, ..code }], 183), "not a defined executable");
        rejected(Symbols::callable(None, "f", &[code], 183), "missing dynamically reachable");
    }

    fn parse_gnu(bytes: &[u8]) -> Result<Gnu> {
        let mut file = Cursor::new(bytes);
        let mut reader = Reader { file: &mut file, base: 0, len: bytes.len() as u64, cache: [0; 4096], cache_at: 0, cached: 0 };
        gnu_table(&mut reader, &[Load { at: 0, va: 0, size: bytes.len() as u64, memory: bytes.len() as u64, flags: 4 }], 8, 8)
    }
    fn parse_sysv(bytes: &[u8]) -> Result<Sysv> {
        let mut file = Cursor::new(bytes);
        let mut reader = Reader { file: &mut file, base: 0, len: bytes.len() as u64, cache: [0; 4096], cache_at: 0, cached: 0 };
        sysv_table(&mut reader, &[Load { at: 0, va: 0, size: bytes.len() as u64, memory: bytes.len() as u64, flags: 4 }], 8)
    }

    #[test]
    fn bounded_hash_chain_structure() {
        let mut gnu = vec![0; 52];
        for (at, value) in [(8, 2), (12, 3), (16, 1), (20, 5), (32, 3), (36, 5), (40, 2), (44, 3), (48, 5)] {
            put(&mut gnu, at, 4, value);
        }
        put(&mut gnu, 24, 8, u64::MAX);
        assert_eq!(parse_gnu(&gnu).unwrap().count, 6);
        for second in [3, 6] {
            let mut bad = gnu.clone();
            put(&mut bad, 36, 4, second);
            rejected(parse_gnu(&bad), "disjoint contiguous symbol chains");
        }
        for (at, value, message) in [(16, 0, "invalid GNU hash dimensions"), (20, 32, "invalid GNU hash dimensions"),
            (48, 4, "GNU chain exceeds file-backed")] {
            let mut bad = gnu.clone();
            put(&mut bad, at, 4, value);
            rejected(parse_gnu(&bad), message);
        }
        put(&mut gnu, 32, 4, 0);
        put(&mut gnu, 36, 4, 0);
        assert_eq!(parse_gnu(&gnu).unwrap().count, 3);
        let mut sysv = vec![0; 40];
        for (at, value) in [(8, 2), (12, 4), (16, 1), (20, 3), (28, 2)] { put(&mut sysv, at, 4, value); }
        assert_eq!(parse_sysv(&sysv).unwrap().chains, [0, 2, 0, 0]);
        for (at, value, message) in [(32, 1, "cyclic or shared"), (20, 2, "cyclic or shared"), (28, 4, "invalid SysV hash index")] {
            let mut bad = sysv.clone();
            put(&mut bad, at, 4, value);
            rejected(parse_sysv(&bad), message);
        }
    }

    #[test]
    fn active_hash_lookup_and_count_agreement() {
        let abi = abi64();
        let baseline = Elf::valid(abi);
        baseline.check(abi).unwrap();
        for tag in [4, DT_GNU_HASH] {
            let mut elf = baseline.clone();
            elf.enable(tag, false);
            elf.check(abi).unwrap();
        }
        let mut elf = baseline.clone();
        put(&mut elf.bytes, elf.gnu + 16, elf.width, 0);
        rejected(elf.check(abi), "missing dynamically reachable JNI export: JNI_OnLoad");
        let mut elf = baseline.clone();
        elf.bytes[elf.chain] ^= 2; // preserve low terminal bit and count, break requested hash
        rejected(elf.check(abi), "missing dynamically reachable JNI export: JNI_OnLoad");
        let mut elf = baseline.clone();
        put(&mut elf.bytes, elf.sysv + 4, 4, (elf.names.len() + 2) as u64);
        rejected(elf.check(abi), "GNU/SysV symbol counts disagree");
        let mut elf = baseline.clone();
        elf.enable(DT_GNU_HASH, false);
        put(&mut elf.bytes, elf.sysv + 8, 4, 0);
        rejected(elf.check(abi), "missing dynamically reachable JNI export: JNI_OnLoad");
        let mut elf = baseline.clone();
        elf.enable(4, false);
        put(&mut elf.bytes, elf.gnu + 4, 4, (elf.names.len() + 1) as u64);
        put(&mut elf.bytes, elf.gnu + 16 + elf.width, 4, 0);
        rejected(elf.check(abi), "missing dynamically reachable JNI export: JNI_OnLoad");
    }

    #[test]
    fn versions_hidden_local_base_and_malformed_definitions() {
        let abi = abi64();
        let mut baseline = Elf::valid(abi);
        baseline.check(abi).unwrap(); // VERSYM1, no VERDEF
        baseline.define();
        baseline.check(abi).unwrap(); // VERSYM2 with a usable definition
        for version in [0, 0x8002] {
            let mut elf = baseline.clone();
            elf.version(version);
            rejected(elf.check(abi), "missing dynamically reachable JNI export: JNI_OnLoad");
        }
        let mut elf = baseline.clone();
        put(&mut elf.bytes, elf.definition + 2, 2, 1);
        rejected(elf.check(abi), "export references missing version definition");
        let mut elf = baseline.clone();
        elf.enable(DT_VERDEFNUM, false);
        rejected(elf.check(abi), "incomplete DT_VERDEF/DT_VERDEFNUM pair");
        let mut elf = baseline.clone();
        elf.bytes[elf.definition + 8] ^= 1;
        rejected(elf.check(abi), "version definition hash mismatch");
        let mut elf = baseline.clone();
        let second = elf.bytes[elf.definition..elf.definition + 28].to_vec();
        elf.bytes[elf.definition + 28..elf.definition + 56].copy_from_slice(&second);
        put(&mut elf.bytes, elf.definition + 16, 4, 28);
        put(&mut elf.bytes, elf.definition + 28 + 2, 2, 1);
        elf.tag(DT_VERDEFNUM, 2);
        rejected(elf.check(abi), "invalid version definition");
        let mut elf = baseline.clone();
        elf.info(ON_LOAD, 0x02); // local binding is not a callable exported symbol
        rejected(elf.check(abi), "missing dynamically reachable JNI export: JNI_OnLoad");
        let mut elf = baseline.clone();
        let at = elf.symbols + elf.index(ON_LOAD) * elf.syment;
        put(&mut elf.bytes, at + 6, 2, 0); // ELF64 SHN_UNDEF is not an export
        rejected(elf.check(abi), "missing dynamically reachable JNI export: JNI_OnLoad");
        let mut elf = baseline.clone();
        elf.info(ON_LOAD, 0x22);
        elf.bytes[at + 5] = 3; // WEAK + PROTECTED remains a valid public lookup
        elf.check(abi).unwrap();
    }

    #[test]
    fn soname_and_unshipped_dependency_reject() {
        let abi = abi64();
        let baseline = Elf::valid(abi);
        baseline.check(abi).unwrap();
        let mut elf = baseline.clone();
        elf.bytes[elf.strings + 1] = b'x';
        rejected(elf.check(abi), "SONAME must be libreverb.so");
        let mut elf = baseline.clone();
        elf.tag(1, 1); // self SONAME is not an approved public system dependency
        rejected(elf.check(abi), "unshipped/nonapproved DT_NEEDED");
        let mut elf = baseline.clone();
        elf.enable(1, false); // as-needed: no dependency is mandatory
        elf.check(abi).unwrap();
    }
}
