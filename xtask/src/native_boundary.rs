//! Inspect a real APK, not source strings. Historical evidence uses source pins
//! for two wire readers; current APKs must match the release-pinned Rust bridge
//! byte for byte. Standalone DEX 035 generation is not a production APK option.
use crate::{fail, release::RELEASE_DEX_VERSION, Args, Result};
use regex::Regex;
use serde_json::{json, Value};
use sha1::Sha1;
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File};
use std::io::{Read, Seek};
use std::path::Path;
use zip::ZipArchive;

const CONFIGS: [&str; 4] = [
    "debugCompileClasspath", "debugRuntimeClasspath",
    "releaseCompileClasspath", "releaseRuntimeClasspath",
];
const PREFIXES: [&str; 5] = [
    "Landroidx/compose/", "Landroidx/activity/compose/", "Landroidx/lifecycle/compose/",
    "Landroidx/navigation/compose/", "Lcom/google/android/material/",
];
const READERS: [(&str, &str); 2] = [
    ("ParcelableSnapshotMutableState", "2793f692bef86af60dbe6a6b8df1a059ca0f528b0654e11e6cf10753e7501221"),
    ("ParcelableSnapshotMutableIntState", "2b0cfa3b515466c07f76ce9e46cfa22d417c9212e3e921fd4b70c9d18e066785"),
];
const MAX_DEX: u64 = 256 * 1024 * 1024;

pub(crate) fn sha(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}

fn dependencies(path: &Path) -> Result<(Value, bool)> {
    let bytes = fs::read(path)?;
    let report: Value = serde_json::from_slice(&bytes)?;
    let graphs = report["configurations"].as_object()
        .filter(|m| m.len() == 4 && CONFIGS.iter().all(|name| m.contains_key(*name)))
        .ok_or_else(|| fail("dependency report must contain exactly the four production classpaths"))?;
    if report["schema"].as_u64() != Some(1) {
        return Err(fail("unsupported dependency report schema"));
    }
    let mut findings = Vec::new();
    let mut counts = BTreeMap::new();
    for (name, graph) in graphs {
        if !graph["unresolved"].as_array().is_some_and(Vec::is_empty) {
            return Err(fail(format!("{name}: missing or unresolved dependency evidence")));
        }
        let modules = graph["modules"].as_array().filter(|list| !list.is_empty())
            .ok_or_else(|| fail(format!("{name}: missing resolved modules")))?;
        let mut seen = BTreeSet::new();
        for module in modules {
            let field = |key| module[key].as_str().filter(|s| !s.is_empty())
                .ok_or_else(|| fail(format!("{name}: malformed component field {key}")));
            let (group, name_id, version) = (field("group")?, field("name")?, field("version")?);
            if !seen.insert((group, name_id, version)) {
                return Err(fail(format!("{name}: duplicate component")));
            }
            if group == "androidx.compose" || group.starts_with("androidx.compose.")
                || group == "com.google.android.material"
                || (group.starts_with("androidx.") && (name_id.ends_with("-compose") || name_id.contains("-compose-")))
            {
                let mut entry = module.clone();
                entry["configuration"] = json!(name);
                findings.push(entry);
            }
        }
        counts.insert(name, modules.len());
    }
    Ok((json!({"path": path.canonicalize()?, "sha256": sha(&bytes), "module_counts": counts,
              "forbidden_modules": findings}), findings.is_empty()))
}

fn historical_sources(root: &Path, manifest: &Path) -> Result<(Value, BTreeSet<String>, BTreeSet<String>)> {
    let bytes = fs::read(manifest)?;
    let doc: Value = serde_json::from_slice(&bytes)?;
    let sources = doc["sources"].as_object().filter(|m| m.len() == READERS.len())
        .ok_or_else(|| fail("legacy exception must describe exactly the two reviewed readers"))?;
    if doc["schema"].as_u64() != Some(1) { return Err(fail("unsupported legacy manifest")); }
    let (allowed, required) = wire_types();
    let mut actual = BTreeMap::new();
    for (name, digest) in READERS {
        let path = format!("app/src/nativeCompatibility/java/androidx/compose/runtime/{name}.java");
        let text = fs::read(root.join(&path))?;
        if sources.get(&path).and_then(Value::as_str) != Some(digest) || text.len() > 4096 || sha(&text) != digest {
            return Err(fail(format!("legacy reader source changed: {path}")));
        }
        actual.insert(path, json!({"sha256": digest, "bytes": text.len()}));
    }
    let evidence = json!({"path": manifest.canonicalize()?, "sha256": sha(&bytes),
                          "sources": actual, "allowed_types": allowed});
    Ok((evidence, allowed, required))
}

fn wire_types() -> (BTreeSet<String>, BTreeSet<String>) {
    let required: BTreeSet<_> = READERS.iter()
        .map(|(name, _)| format!("Landroidx/compose/runtime/{name};")).collect();
    let mut allowed = required.clone();
    allowed.extend(READERS.iter().map(|(name, _)| format!("Landroidx/compose/runtime/{name}$LegacyCreator;")));
    (allowed, required)
}

fn word(bytes: &[u8], at: usize) -> usize {
    u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap()) as usize
}

fn adler(data: &[u8]) -> usize {
    let (mut a, mut b) = (1u32, 0u32);
    for chunk in data.chunks(5552) {
        for &byte in chunk {
            a += u32::from(byte);
            b += a;
        }
        a %= 65521;
        b %= 65521;
    }
    ((b << 16) | a) as usize
}

struct Dex<'a> {
    definitions: BTreeSet<&'a [u8]>,
    forbidden: Vec<Value>,
    legacy: Vec<Value>,
    types: usize,
}

fn inspect_dex<'a>(data: &'a [u8], allowed: &BTreeSet<String>) -> Result<Dex<'a>> {
    if data.len() < 112 || ![b"dex\n035\0", b"dex\n037\0", b"dex\n038\0", b"dex\n039\0", b"dex\n040\0"]
        .iter().any(|magic| data.starts_with(*magic))
    {
        return Err(fail("unsupported or truncated standard DEX header"));
    }
    if word(data, 32) != data.len() || word(data, 36) != 112 || word(data, 40) != 0x12345678 {
        return Err(fail("invalid DEX file size, header size or endian tag"));
    }
    if &Sha1::digest(&data[32..])[..] != &data[12..32] || adler(&data[12..]) != word(data, 8) {
        return Err(fail("DEX signature or checksum mismatch"));
    }
    let data_at = word(data, 108);
    if !(112..=data.len()).contains(&data_at) || word(data, 104) != data.len() - data_at {
        return Err(fail("invalid DEX data section"));
    }
    let mut ranges = Vec::new();
    let mut table = |at, stride| -> Result<_> {
        let (count, offset) = (word(data, at), word(data, at + 4));
        if count == 0 && offset == 0 { return Ok((count, offset)); }
        if count == 0 || !(112..=data_at).contains(&offset) || offset % 4 != 0
            || count > (data_at - offset) / stride
        {
            return Err(fail("DEX table outside file or overlapping data"));
        }
        ranges.push(offset..offset + count * stride);
        Ok((count, offset))
    };
    let (strings, string_ids) = table(56, 4)?;
    let (types, type_ids) = table(64, 4)?;
    let (classes, class_defs) = table(96, 32)?;
    ranges.sort_by_key(|r| r.start);
    if ranges.windows(2).any(|pair| pair[0].end > pair[1].start) || types > 65_535 || classes > types {
        return Err(fail("overlapping DEX tables or invalid type/class count"));
    }
    let mut defined_indices = BTreeSet::new();
    for index in 0..classes {
        let ty = word(data, class_defs + 32 * index);
        if ty >= types || !defined_indices.insert(ty) {
            return Err(fail("invalid or duplicate DEX class definition"));
        }
    }
    let mut result = Dex { definitions: BTreeSet::new(), forbidden: Vec::new(), legacy: Vec::new(), types };
    let mut string_spans = BTreeMap::new();
    let mut previous_string = None;
    for index in 0..types {
        let s = word(data, type_ids + 4 * index);
        if s >= strings || previous_string.is_some_and(|previous| previous >= s) {
            return Err(fail("invalid or unsorted DEX type string index"));
        }
        previous_string = Some(s);
        let offset = word(data, string_ids + 4 * s);
        if !(data_at..data.len()).contains(&offset) { return Err(fail("DEX string outside data section")); }
        if string_spans.range(..=offset).next_back().is_some_and(|(_, end)| *end > offset) {
            return Err(fail("overlapping DEX type strings"));
        }
        let limit = string_spans.range(offset..).next().map_or(data.len(), |(start, _)| *start);
        let encoded = &data[offset..limit];
        let mut len = None;
        for (i, &byte) in encoded.iter().take(5).enumerate() {
            if i == 4 && byte > 15 { break; }
            if byte < 128 { len = Some(i + 1); break; }
        }
        let Some(n) = len else { return Err(fail("invalid DEX string ULEB128 length")); };
        let string = &encoded[n..];
        let end = string.iter().position(|&byte| byte == 0).ok_or_else(|| fail("unterminated DEX string"))?;
        string_spans.insert(offset, offset + n + end + 1);
        // Android DEX strings are modified UTF-8: forbidden descriptor prefixes
        // are ASCII, even when the trailing class identifier is not regular UTF-8.
        let raw = &string[..end];
        let descriptor = String::from_utf8_lossy(raw);
        let defined = defined_indices.contains(&index);
        if defined && (!raw.starts_with(b"L") || !raw.ends_with(b";") || !result.definitions.insert(raw)) {
            return Err(fail("invalid or duplicate DEX class descriptor"));
        }
        let bare = descriptor.trim_start_matches('[');
        if PREFIXES.iter().any(|prefix| bare.starts_with(*prefix)) {
            let entry = json!({"descriptor": descriptor, "defined": defined});
            if allowed.contains(bare) { result.legacy.push(entry); } else { result.forbidden.push(entry); }
        }
    }
    Ok(result)
}

fn inspect_apk(path: &Path, allowed: &BTreeSet<String>, required: &BTreeSet<String>, rust: bool) -> Result<(Value, bool)> {
    // ZIP library name indexes can collapse duplicates; validate central records first.
    let mut input = File::open(path)?;
    crate::archive::Layout::read_file(&mut input)?;
    input.rewind()?;
    let mut zip = ZipArchive::new(input)?;
    let named = Regex::new(r"^classes(?:[2-9]|[1-9][0-9]+)?\.dex$")?;
    let entries: Vec<_> = zip.file_names().filter(|name| named.is_match(name)).map(str::to_owned).collect();
    if !entries.iter().any(|name| name == "classes.dex") {
        return Err(fail("APK has no primary DEX"));
    }
    if rust && zip.file_names().any(|name| {
        name != "classes.dex" && !name.contains('/') && name.starts_with("classes") && name.ends_with(".dex")
    }) {
        return Err(fail("Rust APK must contain exactly one DEX bridge"));
    }
    let (mut all_defined, mut report, mut passed) = (BTreeSet::new(), BTreeMap::new(), true);
    for name in entries {
        let mut entry = zip.by_name(&name)?;
        let size = entry.size();
        if size > MAX_DEX { return Err(fail("DEX exceeds this bounded gate's supported size")); }
        let mut data = Vec::with_capacity(size as usize);
        entry.by_ref().take(size + 1).read_to_end(&mut data)?;
        if data.len() as u64 != size { return Err(fail("DEX ZIP size disagrees with decoded data")); }
        let dex = inspect_dex(&data, allowed)?;
        for &ty in &dex.definitions {
            if !all_defined.insert(ty.to_owned()) {
                return Err(fail(format!("duplicate class definition across DEX files: {}", String::from_utf8_lossy(ty))));
            }
        }
        passed &= dex.forbidden.is_empty();
        if rust {
            let version = std::str::from_utf8(&data[4..7])?;
            if version != RELEASE_DEX_VERSION {
                return Err(fail(format!("production Rust APKs require DEX {RELEASE_DEX_VERSION}; found {version}")));
            }
            if data != crate::dex::generate(RELEASE_DEX_VERSION)? {
                return Err(fail("Rust APK DEX does not match the complete generated JNI bridge"));
            }
        }
        report.insert(name, json!({"sha256": sha(&data), "bytes": size, "types": dex.types,
                                  "definitions": word(&data, 96), "forbidden_types": dex.forbidden,
                                  "legacy_reader_types": dex.legacy}));
    }
    let missing: Vec<_> = required.iter().filter(|ty| !all_defined.contains(ty.as_bytes())).collect();
    if !missing.is_empty() { return Err(fail(format!("missing released saved-state type definitions: {missing:?}"))); }
    let mut file = zip.into_inner();
    file.rewind()?;
    let mut digest = Sha256::new();
    let mut block = [0; 64 * 1024];
    loop {
        let n = file.read(&mut block)?;
        if n == 0 { break; }
        digest.update(&block[..n]);
    }
    Ok((json!({"path": path.canonicalize()?, "sha256": format!("{:x}", digest.finalize()), "dex": report}), passed))
}

pub(crate) fn cli(root: &Path, mut args: Args) -> Result<()> {
    let (mut apk, mut output, mut deps, mut legacy, mut frozen) = (None, None, None, None, None);
    while let Some(flag) = args.next()? {
        let slot = match flag.as_str() {
            "--apk" => &mut apk, "--output" => &mut output, "--dependencies" => &mut deps,
            "--legacy-compatibility-manifest" => &mut legacy, "--root" => &mut frozen,
            _ => return Err(fail(format!("unknown verify-native-boundary option: {flag}"))),
        };
        if slot.replace(args.path(&flag)?).is_some() { return Err(fail(format!("duplicate option: {flag}"))); }
    }
    let apk = apk.ok_or_else(|| fail("verify-native-boundary requires --apk APK"))?;
    let output = output.ok_or_else(|| fail("verify-native-boundary requires --output REPORT"))?;
    // Evidence output may not overwrite the input artifact, including aliases.
    let mut options = fs::OpenOptions::new();
    options.write(true).create_new(true);
    if legacy.is_some() && deps.is_none() { return Err(fail("legacy reader exception requires historical --dependencies")); }
    let mut report = json!({"schema": 1, "passed": false});
    let verification: Result<bool> = (|| {
        let mut ok = true;
        if let Some(path) = &deps {
            let (value, clean) = dependencies(path)?;
            report["dependencies"] = value;
            ok &= clean;
        }
        let (allowed, required) = if let Some(path) = &legacy {
            let (value, allowed, required) = historical_sources(frozen.as_deref().unwrap_or(root), path)?;
            report["legacy_exception"] = value;
            (allowed, required)
        } else if deps.is_none() {
            // Exact generator comparison is the authority in this mode. It
            // never relies on the removed Java sources or allows a prefix.
            // A reference to any reader is insufficient: both wrappers and
            // both Creator implementations must be class definitions.
            let (allowed, _) = wire_types();
            let mut required = allowed.clone();
            report["legacy_wire_types"] = json!(allowed);
            required.insert("Lapp/smallthingz/reverb/ReverbService$BufferSlot;".into());
            (allowed, required)
        } else {
            (BTreeSet::new(), BTreeSet::new())
        };
        let (value, clean) = inspect_apk(&apk, &allowed, &required, deps.is_none())?;
        report["apk"] = value;
        Ok(ok && clean)
    })();
    let passed = matches!(&verification, Ok(true));
    report["passed"] = json!(passed);
    if let Err(err) = &verification { report["error"] = json!(err.to_string()); }
    let mut bytes = serde_json::to_vec_pretty(&report)?;
    bytes.push(b'\n');
    if let Some(parent) = output.parent() { fs::create_dir_all(parent)?; }
    std::io::Write::write_all(&mut options.open(&output)?, &bytes)?;
    println!("Production native boundary: {}", if passed { "PASS" } else { "FAIL" });
    if verification? { Ok(()) } else { Err(fail("forbidden production dependency or DEX type")) }
}
