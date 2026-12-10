use crate::audio::PcmFormat;
use std::{fs::File, io};

pub const MEDIASTORE_DIRECTORY_ID: &str = "mediastore:external:Music/Reverb";
pub const MEDIASTORE_RELATIVE_PATH: &str = "Music/Reverb/";

#[derive(Clone, Copy, Debug, Eq, PartialEq, Hash)]
#[repr(u8)]
pub enum StorageType { File = 1, Document = 2, MediaStore = 3 }
impl StorageType {
    pub fn from_code(code: u32) -> Option<Self> {
        match code { 1 => Some(Self::File), 2 => Some(Self::Document), 3 => Some(Self::MediaStore), _ => None }
    }
}

#[derive(Clone, Debug, Eq, PartialEq, Hash)]
pub struct AssetKey { pub storage: StorageType, pub id: String, pub directory_id: String }
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Recording {
    pub key: AssetKey,
    pub display_name: String,
    pub mime_type: String,
    pub started_at_ms: u64,
    pub duration_ms: u64,
    pub size_bytes: u64,
    pub codec_summary: String,
    pub identity: String,
    pub waveform_data: String,
    pub waveform_revision: String,
    pub created_at_ms: u64,
    pub last_seen_at_ms: u64,
    pub missing_since_ms: Option<u64>,
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub enum Observation<T> { Present(T), Missing, Unavailable }
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct ProviderRow {
    pub id: String,
    pub display_name: String,
    pub mime_type: String,
    /// Raw DocumentsContract COLUMN_DOCUMENT_ID, not the encoded path component.
    pub document_id: Option<String>,
    pub size: Option<u64>,
    /// SAF: LAST_MODIFIED in ms. MediaStore: DATE_MODIFIED in seconds.
    pub modified: Option<u64>,
    pub generation_modified: Option<u64>,
    pub relative_path: Option<String>,
    pub pending: Option<bool>,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ProviderOpen { Read, ReadWrite }

/// A duplicated platform descriptor plus the original PFD's reliable error channel.
/// Call finish after the last read/write and before acting on verified bytes.
pub struct ProviderFile {
    pub file: File,
    terminal: ProviderTerminal,
    checkpoint: Option<Box<dyn Fn() -> io::Result<()> + Send>>,
    transfer: Option<Box<dyn std::any::Any + Send>>,
}
struct ProviderTerminal {
    action: Option<Box<dyn FnOnce() -> io::Result<()> + Send>>,
    drop_reporter: Option<Box<dyn FnOnce(&io::Error) + Send>>,
}
impl ProviderFile {
    pub fn new(file: File, terminal: impl FnOnce() -> io::Result<()> + Send + 'static) -> Self {
        Self { file, terminal: ProviderTerminal { action: Some(Box::new(terminal)), drop_reporter: None },
            checkpoint: None, transfer: None }
    }
    /// Reliable EOF verification without closing the original platform descriptor.
    pub fn with_checkpoint(mut self, checkpoint: impl Fn() -> io::Result<()> + Send + 'static) -> Self {
        self.checkpoint = Some(Box::new(checkpoint));
        self
    }
    pub fn checkpoint(&mut self) -> io::Result<()> {
        if let Some(checkpoint) = &self.checkpoint { return checkpoint(); }
        // Older adapters can still prove EOF by terminating their original PFD.
        // Our duplicate remains alive for descriptor binding, but cannot be delegated.
        self.transfer.take();
        self.terminal.action.take().ok_or_else(|| io::Error::other("provider terminal already consumed"))?()
    }
    /// The token is the platform's original reliable read descriptor, not a
    /// detached duplicate. It may be transferred to a verified URI recipient.
    pub fn with_transfer<T: Send + 'static>(mut self, token: T) -> Self {
        self.transfer = Some(Box::new(token));
        self
    }
    pub fn platform_token<T: Send + 'static>(&self) -> Option<&T> {
        self.transfer.as_ref()?.downcast_ref()
    }
    pub fn with_drop_reporter(mut self, report: impl FnOnce(&io::Error) + Send + 'static) -> Self {
        self.terminal.drop_reporter = Some(Box::new(report));
        self
    }
    pub fn into_platform<T: Send + 'static>(mut self) -> io::Result<T> {
        if self.terminal.action.is_none() {
            return self.finish_result(Err(io::Error::other("provider platform descriptor already closed")));
        }
        let token = match self.transfer.take().and_then(|t| t.downcast::<T>().ok()) {
            Some(token) => token,
            None => return self.finish_result(Err(io::Error::other("provider descriptor has no compatible transfer token"))),
        };
        // Only a successful typed ownership transfer bypasses checkError/close.
        if let Err(error) = close_file(self.file) { return self.terminal.finish_result(Err(error)); }
        self.terminal.action.take();
        Ok(*token)
    }
    pub fn finish(self) -> io::Result<()> { self.finish_result(Ok(())) }
    fn finish_result<T>(self, result: io::Result<T>) -> io::Result<T> {
        self.terminal.finish_result(merge_terminal(result, close_file(self.file)))
    }
}
impl ProviderTerminal {
    fn finish_result<T>(mut self, result: io::Result<T>) -> io::Result<T> {
        let closed = self.action.take().map_or(Ok(()), |terminal| terminal());
        match (result, closed) {
            (Err(primary), Err(cleanup)) => {
                if let Some(report) = self.drop_reporter.take() { report(&cleanup); }
                Err(io::Error::new(primary.kind(), ProviderTerminalFailure { primary, cleanup }))
            }
            (Err(primary), _) => Err(primary),
            (Ok(_), Err(cleanup)) => Err(cleanup),
            (Ok(value), Ok(())) => Ok(value),
        }
    }
}
#[derive(Debug)]
struct ProviderTerminalFailure { primary: io::Error, cleanup: io::Error }
impl std::fmt::Display for ProviderTerminalFailure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}; provider cleanup: {}", self.primary, self.cleanup)
    }
}
impl std::error::Error for ProviderTerminalFailure {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
fn merge_terminal<T>(result: io::Result<T>, closed: io::Result<()>) -> io::Result<T> {
    match (result, closed) {
        (Err(primary), Err(cleanup)) => Err(io::Error::new(primary.kind(), ProviderTerminalFailure { primary, cleanup })),
        (Err(error), _) | (Ok(_), Err(error)) => Err(error),
        (Ok(value), Ok(())) => Ok(value),
    }
}
impl std::ops::Deref for ProviderFile {
    type Target = File;
    fn deref(&self) -> &File { &self.file }
}
impl Drop for ProviderTerminal {
    fn drop(&mut self) {
        // Cleanup on early error only; successful callers must observe finish's result.
        if let Some(terminal) = self.action.take() {
            if let Err(error) = terminal() {
                if let Some(report) = self.drop_reporter.take() { report(&error); }
            }
        }
    }
}
/// An attempt-local challenge, never a URI-indexed store of platform authority.
pub struct ProviderConsent { token: Option<Box<dyn std::any::Any + Send>> }
impl ProviderConsent {
    pub fn marker() -> Self { Self { token: None } }
    pub fn new<T: Send + 'static>(token: T) -> Self { Self { token: Some(Box::new(token)) } }
    pub fn token<T: Send + 'static>(&self) -> Option<&T> { self.token.as_ref()?.downcast_ref() }
    pub fn into_platform<T: Send + 'static>(self) -> io::Result<T> {
        self.token.and_then(|token| token.downcast::<T>().ok()).map(|token| *token)
            .ok_or_else(|| io::Error::other("provider consent has no compatible platform token"))
    }
}
impl std::fmt::Debug for ProviderConsent {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ProviderConsent").field("platform_token", &self.token.is_some()).finish()
    }
}
#[derive(Debug)]
pub enum ProviderDelete { Submitted, ConsentRequired(ProviderConsent), Rejected(io::Error) }
#[derive(Debug)]
pub enum ProviderRename { Submitted(String), ConsentRequired(ProviderConsent), Rejected(io::Error) }

/// JNI transport only. Null/error/loading/ambiguous cursors never yield Missing or
/// an empty successful listing. Return exactly one coherent row for a direct query.
/// Content mutations accept the last admitted row and must reject if it has changed
/// at the platform call boundary. A returned URI is only a candidate, not proof.
pub trait ProviderBackend: Send + Sync {
    /// Platform capability, independent of an individual row's nullable generation value.
    fn media_store_generation_supported(&self) -> bool { false }
    fn observe(&self, key: &AssetKey) -> io::Result<Observation<ProviderRow>>;
    /// Existence only, never byte-reading or mutation authority. Descriptive metadata
    /// may be unavailable even when the exact queried ID is positively present.
    fn state(&self, key: &AssetKey) -> io::Result<Observation<()>> {
        Ok(match self.observe(key)? {
            Observation::Present(_) => Observation::Present(()),
            Observation::Missing => Observation::Missing,
            Observation::Unavailable => Observation::Unavailable,
        })
    }
    fn list(&self, storage: StorageType, directory_id: &str) -> io::Result<Vec<ProviderRow>>;
    fn open(&self, key: &AssetKey, mode: ProviderOpen) -> io::Result<ProviderFile>;
    fn create(&self, storage: StorageType, directory_id: &str,
        staging_name: &str, mime_type: &str) -> io::Result<String>;
    /// MediaStore clears IS_PENDING in the same update when publish is true.
    /// Submitted carries only a candidate URI. Rejected means no mutation call;
    /// Err means the call may have applied. Publication must never request consent.
    fn rename(&self, key: &AssetKey, expected: &ProviderRow, name: &str, publish: bool) -> io::Result<ProviderRename>;
    /// Rejected means no mutation call occurred; Err means the call may have applied.
    fn delete(&self, key: &AssetKey, expected: &ProviderRow) -> io::Result<ProviderDelete>;
    /// Complete live-attempt membership evidence, bracketed by the same positive root.
    /// Not a substitute for direct presence and never authority for physical replay.
    fn list_with_confirmed_root(&self, _directory_id: &str) -> io::Result<Vec<ProviderRow>> {
        Err(io::Error::other("provider cannot prove live document parent availability"))
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub enum ExportFormat { Wav = 1, Flac = 2 }
impl ExportFormat {
    pub fn extension(self) -> &'static str { match self { Self::Wav => "wav", Self::Flac => "flac" } }
    pub fn mime_type(self) -> &'static str { match self { Self::Wav => "audio/wav", Self::Flac => "audio/flac" } }
    pub(super) fn from_code(code: u8) -> io::Result<Self> {
        match code { 1 => Ok(Self::Wav), 2 => Ok(Self::Flac), _ => Err(super::invalid("unknown recording container")) }
    }
}
#[derive(Clone, Copy, Debug)]
pub struct MediaLayout { pub container: ExportFormat, pub format: PcmFormat, pub frames: u64 }

use super::{changed, invalid};
use super::filesystem::{absolute, basename, close_file, copy_blocked, hash_file, stat_identity, Dir, Stamp};
use super::wire::{b64, unb64, MAX_SIGNED};
use crate::audio::{self, AudioFingerprint, FlacReader};
use std::{io::{Read, Seek, SeekFrom, Write}, os::fd::AsRawFd, path::{Path, PathBuf}, sync::Arc};

pub(super) fn valid_key(key: &AssetKey, roots: &[PathBuf]) -> bool {
    match key.storage {
        StorageType::File => {
            let path = Path::new(&key.id);
            let directory = Path::new(&key.directory_id);
            absolute(path) && absolute(directory) && path.parent() == Some(directory) &&
                roots.iter().any(|root| root.as_path() == directory) &&
                path.file_name().and_then(|n| n.to_str()).is_some_and(basename)
        }
        StorageType::Document => {
            let Some((authority, tree, Some(_))) = document_scope(&key.id) else { return false; };
            document_scope(&key.directory_id) == Some((authority, tree, None))
        }
        StorageType::MediaStore => key.directory_id == MEDIASTORE_DIRECTORY_ID && media_store_id(&key.id),
    }
}
pub fn storage_key(storage: StorageType, id: String) -> io::Result<AssetKey> {
    let directory_id = match storage {
        StorageType::File => Path::new(&id).parent().and_then(Path::to_str).ok_or_else(|| invalid("recording path parent"))?.to_owned(),
        StorageType::Document => {
            let (authority, tree, Some(_)) = document_scope(&id).ok_or_else(|| invalid("document URI scope"))?
                else { return Err(invalid("document URI has no document ID")); };
            format!("content://{authority}/tree/{tree}")
        }
        StorageType::MediaStore => MEDIASTORE_DIRECTORY_ID.into(),
    };
    let key = AssetKey { storage, id, directory_id };
    if !valid_key(&key, &[PathBuf::from(&key.directory_id)]) { return Err(invalid("unsafe recording URI or path")); }
    Ok(key)
}
fn uri_segment(raw: &str) -> io::Result<String> {
    if raw.chars().any(|ch| ch.is_whitespace() || ch.is_control() ||
        (ch.is_ascii() && !ch.is_ascii_alphanumeric() && !"_-!.~'()*;:@&=+$,%".contains(ch)))
    { return Err(invalid("illegal raw document URI segment")); }
    let raw = raw.as_bytes();
    let mut decoded = Vec::with_capacity(raw.len());
    let mut i = 0;
    while i < raw.len() {
        if raw[i] == b'%' {
            let pair = raw.get(i + 1..i + 3).ok_or_else(|| invalid("short URI escape"))?;
            if !pair.iter().all(u8::is_ascii_hexdigit) { return Err(invalid("URI escape")); }
            let value = std::str::from_utf8(pair).ok().and_then(|s| u8::from_str_radix(s, 16).ok()).ok_or_else(|| invalid("URI escape"))?;
            decoded.push(value); i += 3;
        } else { decoded.push(raw[i]); i += 1; }
    }
    let result = String::from_utf8(decoded).map_err(|_| invalid("document URI UTF-8"))?;
    if result.trim().is_empty() || result.contains('\0') { return Err(invalid("empty or malformed URI segment")); }
    Ok(result)
}
fn encode_segment(value: &str) -> String {
    let mut encoded = String::new();
    for b in value.bytes() {
        if b.is_ascii_alphanumeric() || b"_-!.~'()*".contains(&b) { encoded.push(b as char); }
        else {
            const HEX: &[u8] = b"0123456789ABCDEF";
            encoded.push('%'); encoded.push(HEX[(b >> 4) as usize] as char); encoded.push(HEX[(b & 15) as usize] as char);
        }
    }
    encoded
}
fn authority(value: &str) -> bool {
    !value.is_empty() && value.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}
fn document_authority(value: &str) -> bool {
    let registry = |ch: char| !ch.is_whitespace() && !ch.is_control() &&
        (!ch.is_ascii() || ch.is_ascii_alphanumeric() || "_-!.~'()*;:@&=+$,".contains(ch));
    if value.is_empty() { return false; }
    if !value.contains(['[', ']']) { return value.chars().all(registry); }
    // Java URI accepts a bracket only as a server authority's IPv6 host, not
    // arbitrary registry punctuation. Keep the original authority spelling.
    let host = if let Some((user, host)) = value.split_once('@') {
        if !user.chars().all(|ch| ch != '@' && registry(ch)) { return false; }
        host
    } else { value };
    let Some(host) = host.strip_prefix('[') else { return false; };
    let Some((literal, port)) = host.split_once(']') else { return false; };
    if !port.is_empty() && !port.strip_prefix(':').is_some_and(|port|
        port.bytes().all(|byte| byte.is_ascii_digit()) && (port.is_empty() || port.parse::<i32>().is_ok()))
    { return false; }
    let address = if let Some((address, scope)) = literal.split_once('%') {
        if scope.is_empty() || !scope.bytes().all(|byte| byte.is_ascii_alphanumeric()) { return false; }
        address
    } else { literal };
    address.parse::<std::net::Ipv6Addr>().is_ok()
}
fn document_uri_parts(input: &str) -> Option<(&str, &str)> {
    let (authority, path) = input.strip_prefix("content://")?.split_once('/')?;
    if !document_authority(authority) || path.contains(['?', '#']) { return None; }
    Some((authority, path.strip_prefix("tree/")?))
}
pub fn canonical_document_tree_id(input: &str) -> io::Result<String> {
    let (auth, rest) = document_uri_parts(input).ok_or_else(|| invalid("document tree scope"))?;
    if rest.contains('/') { return Err(invalid("document tree scope")); }
    Ok(format!("content://{auth}/tree/{}", encode_segment(&uri_segment(rest)?)))
}
fn document_scope(input: &str) -> Option<(&str, &str, Option<&str>)> {
    let (auth, rest) = document_uri_parts(input)?;
    let (tree, id) = rest.split_once("/document/").map_or((rest, None), |(tree, id)| (tree, Some(id)));
    let valid = |raw: &str| uri_segment(raw).ok().is_some_and(|value| encode_segment(&value) == raw);
    if !valid(tree) || id.is_some_and(|s| !valid(s)) { return None; }
    Some((auth, tree, id))
}
fn media_store_id(id: &str) -> bool {
    let Some(id) = id.strip_prefix("content://media/") else { return false; };
    let Some((volume, row)) = id.split_once("/audio/media/") else { return false; };
    authority(volume) && row.parse::<i64>().is_ok_and(|n| n >= 0 && n.to_string() == row)
}
pub(super) fn supported(name: &str) -> bool {
    basename(name) && name.rsplit_once('.').is_some_and(|(_, ext)| ext.eq_ignore_ascii_case("wav") || ext.eq_ignore_ascii_case("flac"))
}
pub(super) fn hidden(name: &str) -> bool {
    name.get(..15).is_some_and(|s| s.eq_ignore_ascii_case("reverb-partial-")) ||
        name.get(..15).is_some_and(|s| s.eq_ignore_ascii_case(".reverb-delete-"))
}
#[derive(Clone, Debug, Eq, PartialEq)]
enum ProviderIdentity {
    Row { storage: StorageType, id: String, size: u64, revision: u64, tag: Option<String> },
    Native { id: String, stamp: Stamp },
}
fn could_be_legacy_media_store_date(token: u64) -> bool {
    token > 0 && (token % 1000 == 0 || token == MAX_SIGNED)
}
fn provider_identity(text: &str) -> Option<ProviderIdentity> {
    let p = text.split(':').collect::<Vec<_>>();
    if p.first() == Some(&"documentfd") && p.len() == 7 {
        let id = unb64(p[1]).ok()?;
        document_scope(&id)?.2?;
        let stamp = Stamp { len: p[2].parse().ok()?, dev: p[3].parse().ok()?, ino: p[4].parse().ok()?,
            sec: p[5].parse().ok()?, nanos: p[6].parse().ok()? };
        if stamp.ino == 0 || stamp.sec < 0 || !(0..1_000_000_000).contains(&stamp.nanos) || stamp.len > MAX_SIGNED { return None; }
        return Some(ProviderIdentity::Native { id, stamp });
    }
    if p.first() != Some(&"provider") || !(5..=6).contains(&p.len()) { return None; }
    let storage = match p[1] { "DOCUMENT" | "2" => StorageType::Document, "MEDIASTORE" | "3" => StorageType::MediaStore, _ => return None };
    let id = unb64(p[2]).ok()?;
    storage_key(storage, id.clone()).ok()?;
    let size: u64 = p[3].parse().ok()?;
    let revision: u64 = p[4].parse().ok()?;
    let tag = p.get(5).copied();
    if size > MAX_SIGNED || !(1..=MAX_SIGNED).contains(&revision) || tag.is_some_and(|t| {
        storage != StorageType::MediaStore || !matches!(t, "date" | "generation") ||
            (t == "generation" && !could_be_legacy_media_store_date(revision))
    }) { return None; }
    Some(ProviderIdentity::Row { storage, id, size, revision, tag: tag.map(str::to_owned) })
}
/// Validate receipt syntax and typed-key binding, not current object authority.
pub(super) fn identity_valid_for(key: &AssetKey, identity: &str) -> bool {
    if !storage_key(key.storage, key.id.clone()).is_ok_and(|canonical| canonical == *key) { return false; }
    if key.storage == StorageType::File { return stat_identity(identity).is_some(); }
    match provider_identity(identity) {
        Some(ProviderIdentity::Row { storage, id, .. }) => storage == key.storage && id == key.id,
        Some(ProviderIdentity::Native { id, .. }) => key.storage == StorageType::Document && id == key.id,
        None => false,
    }
}
/// Compare provenance only, not identity or deletion authority. None includes
/// malformed/non-MediaStore input and must never prove a replacement.
pub(super) fn media_store_revision_source_changed(old: &str, new: &str) -> Option<bool> {
    let ProviderIdentity::Row { storage: StorageType::MediaStore, revision: before, tag: before_tag, .. } =
        provider_identity(old)? else { return None; };
    let ProviderIdentity::Row { storage: StorageType::MediaStore, revision: after, tag: after_tag, .. } =
        provider_identity(new)? else { return None; };
    let source = |revision, tag: Option<String>| match tag.as_deref() {
        Some("date") => Some("date"), Some("generation") => Some("generation"),
        None if !could_be_legacy_media_store_date(revision) => Some("generation"),
        _ => None,
    };
    Some(source(before, before_tag) != source(after, after_tag))
}
/// Wire-provenance upgrade candidate only. Adoption requires an independent full
/// payload digest comparison; this predicate never authorizes a selected read.
pub(super) fn is_legacy_media_store_revision_upgrade(old: &str, new: &str) -> bool {
    match (provider_identity(old), provider_identity(new)) {
        (Some(ProviderIdentity::Row { storage: StorageType::MediaStore, id: old_id, size: old_size,
            revision: old_revision, tag: None }),
         Some(ProviderIdentity::Row { storage: StorageType::MediaStore, id: new_id, size: new_size,
            revision: new_revision, tag: Some(_) })) =>
            could_be_legacy_media_store_date(old_revision) && old_id == new_id &&
                old_size == new_size && old_revision == new_revision,
        _ => false,
    }
}
pub(super) fn identity_matches(storage: StorageType, old: &str, new: &str) -> bool {
    if old.is_empty() || new.is_empty() { return false; }
    if storage == StorageType::File {
        old == new || stat_identity(old).zip(stat_identity(new)).is_some_and(|(a, b)| a == b &&
            (old.ends_with(":0") || new.ends_with(":0")))
    } else {
        provider_identity(old).zip(provider_identity(new)).is_some_and(|(a, b)| a == b)
    }
}
pub(super) fn same_object(storage: StorageType, old: &str, new: &str) -> bool {
    if storage == StorageType::File {
        stat_identity(old).zip(stat_identity(new)).is_some_and(|(a, b)| (a.0, a.1) == (b.0, b.1) &&
            (old.ends_with(":0") || new.ends_with(":0") || old.rsplit(':').next() == new.rsplit(':').next()))
    } else {
        match (provider_identity(old), provider_identity(new)) {
            (Some(ProviderIdentity::Row { storage: a, id: x, .. }), Some(ProviderIdentity::Row { storage: b, id: y, .. })) => a == b && x == y,
            (Some(ProviderIdentity::Native { id: x, stamp: a }), Some(ProviderIdentity::Native { id: y, stamp: b })) => x == y && a.same_object(b),
            _ => false,
        }
    }
}
pub(super) fn row_valid(key: &AssetKey, row: &ProviderRow) -> bool {
    if key.id != row.id || row.display_name.trim().is_empty() || row.display_name.contains('\0') { return false; }
    match key.storage {
        StorageType::Document => !row.mime_type.trim().is_empty() && !row.mime_type.contains('\0') &&
            row.mime_type != "vnd.android.document/directory" &&
            document_scope(&key.id).and_then(|p| p.2).and_then(|id| uri_segment(id).ok()) == row.document_id && row.document_id.is_some(),
        StorageType::MediaStore => !row.mime_type.trim().is_empty() && !row.mime_type.contains('\0') &&
            row.relative_path.as_deref() == Some(MEDIASTORE_RELATIVE_PATH) && row.pending.is_some(),
        StorageType::File => false,
    }
}
pub(super) fn row_identity(key: &AssetKey, row: &ProviderRow, stamp: Option<Stamp>, preferred: Option<&str>,
    media_store_generation_supported: bool,
) -> io::Result<String> {
    if !row_valid(key, row) { return Err(changed("provider row left its selected scope")); }
    let id = b64(key.id.as_bytes());
    let provider_size = row.size.filter(|s| *s <= MAX_SIGNED);
    let native_preferred = preferred.is_some_and(|s| s.starts_with("documentfd:"));
    let size = provider_size.or_else(|| {
        if key.storage == StorageType::MediaStore && media_store_generation_supported &&
            row.generation_modified.is_some_and(|n| n > 0 && n <= MAX_SIGNED)
        {
            stamp.map(|s| s.len)
        } else { None }
    });
    let (revision, tag) = match key.storage {
        StorageType::Document => (row.modified, ""),
        StorageType::MediaStore => match row.generation_modified.filter(|n| *n > 0) {
            Some(n) => (Some(n), if could_be_legacy_media_store_date(n) { ":generation" } else { "" }),
            None => (
                row.modified.filter(|n| *n > 0).map(|n| n.saturating_mul(1000).min(MAX_SIGNED)),
                if media_store_generation_supported { ":date" } else { "" },
            ),
        },
        StorageType::File => return Err(invalid("expected provider storage")),
    };
    if !native_preferred {
        if let (Some(size), Some(revision)) = (size, revision.filter(|n| (1..=MAX_SIGNED).contains(n))) {
            return Ok(format!("provider:{}:{id}:{size}:{revision}{tag}", key.storage as u8));
        }
    }
    if key.storage == StorageType::Document {
        if let Some(s) = stamp.filter(|s| s.ino > 0 && s.sec >= 0 && provider_size.is_none_or(|n| n == s.len)) {
            return Ok(format!("documentfd:{id}:{}:{}:{}:{}:{}", s.len, s.dev, s.ino, s.sec, s.nanos));
        }
    }
    Err(changed("provider object has no stable identity"))
}

pub(super) struct Media {
    pub roots: Vec<PathBuf>, pub provider: Arc<dyn ProviderBackend>, pub scratch: Dir,
}
pub(super) struct AssetRead {
    media: Arc<Media>, key: AssetKey, name: String, identity: String,
    pub file: File, binding: Binding, spooled: bool, discovery: bool, publication: bool,
}
enum Binding {
    Local { directory: Dir, leaf: String, stamp: Stamp },
    Provider { handle: ProviderFile, before: ProviderRow, stamp: Option<Stamp>, optional_native: bool },
}
impl AssetRead {
    pub(super) fn identity(&self) -> &str { &self.identity }
    pub(super) fn name(&self) -> &str { &self.name }
    pub(super) fn pending(&self) -> Option<bool> {
        match &self.binding { Binding::Provider { before, .. } => before.pending, Binding::Local { .. } => None }
    }
    pub(super) fn provider_row(&self) -> Option<&ProviderRow> {
        match &self.binding { Binding::Provider { before, .. } => Some(before), Binding::Local { .. } => None }
    }
    /// Optional native revision of the original source, never a provider's spool.
    /// This sample alone is neither a payload proof nor reusable digest authority.
    pub(super) fn native_revision(&self) -> Option<Stamp> {
        match &self.binding {
            Binding::Provider { handle, .. } => descriptor_stamp(handle),
            Binding::Local { .. } => descriptor_stamp(&self.file),
        }.ok().flatten()
    }
    /// Fresh full digest only. The owner must still settle binding and terminal
    /// errors with finish_result before using the result; this method never caches.
    pub(super) fn publication_digest(&mut self, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<AudioFingerprint> {
        check()?;
        let row_authoritative = matches!(&self.binding, Binding::Provider { optional_native: true, .. });
        let (byte_count, sha256) = if row_authoritative {
            // Optional native ctime is not an independently sufficient row's authority.
            match self.file.seek(SeekFrom::Start(0)) {
                Ok(_) => (), Err(error) if error.raw_os_error() == Some(libc::ESPIPE) => (),
                Err(error) => return Err(error),
            }
            copy_blocked(&mut self.file, None, check)?
        } else if self.file.metadata()?.is_file() { hash_file(&self.file, check)? }
            else { copy_blocked(&mut self.file, None, check)? };
        if self.provider_row().is_some_and(|row| row.size.is_some_and(|size| size != byte_count)) {
            return Err(changed("published payload length differs from its coherent row"));
        }
        Ok(AudioFingerprint { byte_count, sha256 })
    }
    pub(super) fn modified_ms(&self) -> io::Result<Option<u64>> {
        Ok(match &self.binding {
            Binding::Local { .. } => self.file.metadata()?.modified().ok()
                .and_then(|time| time.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|time| time.as_millis().min(MAX_SIGNED as u128) as u64),
            Binding::Provider { before, .. } => before.modified.map(|value|
                if self.key.storage == StorageType::MediaStore { value.saturating_mul(1000).min(MAX_SIGNED) } else { value }),
        })
    }
    pub(super) fn ensure_seekable_checked(&mut self, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        check()?;
        self.bound()?;
        match self.file.seek(SeekFrom::Start(0)) {
            Ok(_) => Ok(()),
            Err(error) if error.raw_os_error() == Some(libc::ESPIPE) => {
                let temp = format!(".reverb-read-{}.pending", super::wire::uuid()?);
                let mut spool = self.media.scratch.reserve_file(&temp)?;
                let copied = (|| {
                let stamp = self.media.scratch.bound(&temp, &spool)?;
                self.media.scratch.unlink(&temp, stamp)?;
                let mut buffer = [0; 64 * 1024];
                loop {
                    check()?;
                    let mut poll = libc::pollfd { fd: self.file.as_raw_fd(), events: libc::POLLIN, revents: 0 };
                    let ready = unsafe { libc::poll(&mut poll, 1, 50) };
                    if ready < 0 {
                        let error = io::Error::last_os_error();
                        if error.kind() == io::ErrorKind::Interrupted { continue; }
                        return Err(error);
                    }
                    if ready == 0 { continue; }
                    check()?;
                    if poll.revents & libc::POLLNVAL != 0 { return Err(changed("provider pipe descriptor invalidated")); }
                    let count = match self.file.read(&mut buffer) {
                        Err(error) if matches!(error.kind(), io::ErrorKind::Interrupted | io::ErrorKind::WouldBlock) => continue,
                        result => result?,
                    };
                    if count == 0 { break; }
                    spool.write_all(&buffer[..count])?;
                }
                if let Binding::Provider { handle, .. } = &mut self.binding { handle.checkpoint()?; }
                let length = spool.metadata()?.len();
                if self.provider_row().is_some_and(|row| row.size.is_some_and(|size| size != length)) {
                    return Err(changed("provider pipe length differs from its bound row"));
                }
                check()?;
                self.bound()?;
                spool.seek(SeekFrom::Start(0))?;
                Ok(())
                })();
                if let Err(error) = copied { return merge_terminal(Err(error), close_file(spool)); }
                let previous = std::mem::replace(&mut self.file, spool);
                self.spooled = true;
                close_file(previous)?;
                Ok(())
            }
            Err(error) => Err(error),
        }
    }
    pub(super) fn bound(&self) -> io::Result<()> {
        match &self.binding {
            Binding::Local { directory, leaf, stamp } => {
                if directory.bound(leaf, &self.file)? != *stamp { return Err(changed("selected file changed")); }
            }
            Binding::Provider { handle, before, stamp, optional_native } => {
                let current = self.media.require_row(&self.key)?;
                let observed = if *optional_native { descriptor_stamp(handle).ok().flatten() } else { descriptor_stamp(handle)? };
                let identity = row_identity(&self.key, &current, if *optional_native { None } else { observed }, Some(&self.identity),
                    self.media.provider.media_store_generation_supported());
                let same_revision = match identity {
                    Ok(identity) => identity_matches(self.key.storage, &self.identity, &identity),
                    Err(_) if self.discovery && self.identity.is_empty() => before == &current,
                    Err(error) => return Err(error),
                };
                let native_matches = if *optional_native {
                    stamp.zip(observed).is_none_or(|(before, after)| before.same_object(after) && before.len == after.len)
                } else { *stamp == observed };
                if (current.display_name != before.display_name && (self.publication || hidden(&current.display_name))) ||
                    current.pending != before.pending || !native_matches ||
                    observed.is_some_and(|stamp| current.size.is_some_and(|size| size != stamp.len)) || !same_revision
                { return Err(changed("selected provider object changed")); }
            }
        }
        Ok(())
    }
    pub(super) fn into_descriptor(self) -> io::Result<VerifiedDescriptor> {
        let admitted = if self.identity.is_empty() { Err(changed("anonymous discovery cannot delegate bytes")) }
            else if self.spooled { Err(changed("spooled provider source cannot transfer its consumed descriptor")) }
            else { self.bound() };
        if let Err(error) = admitted { return self.finish_result(Err(error)); }
        Ok(match self.binding {
            Binding::Local { .. } => VerifiedDescriptor::Local(self.file),
            Binding::Provider { handle, .. } => {
                if let Err(error) = close_file(self.file) { return handle.finish_result(Err(error)); }
                VerifiedDescriptor::Provider(handle)
            }
        })
    }
    /// Preserve the platform error channel until the entire consumer has finished.
    pub(super) fn finish(self) -> io::Result<()> {
        self.finish_result(Ok(()))
    }
    /// Lifecycle cleanup is independent of whether the selected object still exists.
    pub(super) fn close(self) -> io::Result<()> {
        let closed = close_file(self.file);
        match self.binding { Binding::Provider { handle, .. } => handle.finish_result(closed), Binding::Local { .. } => closed }
    }
    /// Even a failed consumer or final identity check must terminate the reliable channel.
    pub(super) fn finish_result<T>(self, result: io::Result<T>) -> io::Result<T> {
        let result = result.and_then(|value| self.bound().map(|()| value));
        let result = merge_terminal(result, close_file(self.file));
        match self.binding {
            Binding::Provider { handle, .. } => handle.finish_result(result),
            Binding::Local { .. } => result,
        }
    }
}
pub enum VerifiedDescriptor { Local(File), Provider(ProviderFile) }
pub(super) type OutputFile = VerifiedDescriptor;
impl VerifiedDescriptor {
    pub(super) fn file(&self) -> &File {
        match self { Self::Local(file) => file, Self::Provider(handle) => handle }
    }
    pub(super) fn finish(self) -> io::Result<()> {
        match self { Self::Provider(handle) => handle.finish(), Self::Local(file) => close_file(file) }
    }
}
fn descriptor_stamp(file: &File) -> io::Result<Option<Stamp>> {
    if file.metadata()?.is_file() { Stamp::of(file).map(Some) } else { Ok(None) }
}
impl Media {
    pub(super) fn local<'a>(&self, key: &'a AssetKey) -> io::Result<(Dir, &'a str)> {
        if key.storage != StorageType::File || !valid_key(key, &self.roots) { return Err(invalid("unmanaged recording path")); }
        // The target name is checked again by descriptor-relative Dir operations.
        let name = Path::new(&key.id).file_name().and_then(|n| n.to_str()).ok_or_else(|| invalid("recording filename"))?;
        Ok((Dir::open(Path::new(&key.directory_id))?, name))
    }
    pub(super) fn observe(&self, key: &AssetKey) -> io::Result<Observation<ProviderRow>> {
        if !valid_key(key, &self.roots) { return Err(invalid("unmanaged recording location")); }
        if key.storage == StorageType::File { return Err(invalid("expected provider recording")); }
        match self.provider.observe(key)? {
            Observation::Present(row) if !row_valid(key, &row) => Ok(Observation::Unavailable),
            other => Ok(other),
        }
    }
    pub(super) fn require_row(&self, key: &AssetKey) -> io::Result<ProviderRow> {
        match self.observe(key)? {
            Observation::Present(row) => Ok(row),
            Observation::Missing => Err(io::Error::new(io::ErrorKind::NotFound, "recording is missing")),
            Observation::Unavailable => Err(changed("provider recording is unavailable")),
        }
    }
    pub(super) fn state(&self, key: &AssetKey) -> io::Result<Observation<()>> {
        if !valid_key(key, &self.roots) { return Err(invalid("unmanaged recording location")); }
        if key.storage == StorageType::File {
            let (dir, leaf) = self.local(key)?;
            return Ok(if dir.probe(leaf)?.is_some() { Observation::Present(()) } else { Observation::Missing });
        }
        self.provider.state(key)
    }
    pub(super) fn read(self: &Arc<Self>, key: &AssetKey, expected: Option<&str>, seekable: bool) -> io::Result<AssetRead> {
        self.read_preferred(key, expected, expected, seekable)
    }
    pub(super) fn read_preferred(self: &Arc<Self>, key: &AssetKey, expected: Option<&str>,
        preferred: Option<&str>, seekable: bool,
    ) -> io::Result<AssetRead> {
        self.read_mode(key, expected, preferred, seekable, false, false)
    }
    /// Fresh publication proof only. Independently sufficient provider row revisions
    /// do not require an optional native cache stamp; selected/destructive reads do.
    pub(super) fn read_publication(self: &Arc<Self>, key: &AssetKey, expected: Option<&str>, seekable: bool)
        -> io::Result<AssetRead>
    {
        self.read_publication_preferred(key, expected, expected, seekable)
    }
    /// Preferred selects the identity representation, not an expected old revision.
    /// A native preference still requires a strict, newly bound native revision.
    pub(super) fn read_publication_preferred(self: &Arc<Self>, key: &AssetKey, expected: Option<&str>,
        preferred: Option<&str>, seekable: bool,
    ) -> io::Result<AssetRead> {
        self.read_mode(key, expected, preferred, seekable, false, true)
    }
    /// Non-authoritative discovery only; a missing identity must stay missing and
    /// its complete observed row must remain unchanged throughout inspection.
    pub(super) fn read_discovery(self: &Arc<Self>, key: &AssetKey, preferred: Option<&str>, seekable: bool)
        -> io::Result<AssetRead>
    {
        self.read_mode(key, None, preferred, seekable, true, false)
    }
    fn read_mode(self: &Arc<Self>, key: &AssetKey, expected: Option<&str>, preferred: Option<&str>,
        seekable: bool, discovery: bool, publication: bool,
    ) -> io::Result<AssetRead> {
        if key.storage == StorageType::File {
            let (directory, leaf) = self.local(key)?;
            let file = directory.open_file(leaf, libc::O_RDONLY)?;
            let admitted = (|| {
                let stamp = directory.bound(leaf, &file)?;
                let identity = stamp.identity();
                if expected.is_some_and(|e| !identity_matches(key.storage, e, &identity)) {
                    return Err(changed("selected file identity changed"));
                }
                Ok((stamp, identity))
            })();
            let (stamp, identity) = match admitted {
                Ok(value) => value,
                Err(error) => return merge_terminal(Err(error), close_file(file)),
            };
            return Ok(AssetRead { media: self.clone(), key: key.clone(), name: leaf.to_owned(), identity, file,
                binding: Binding::Local { directory, leaf: leaf.to_owned(), stamp }, spooled: false, discovery, publication });
        }
        let before = self.require_row(key)?;
        if discovery && (hidden(&before.display_name) || (key.storage == StorageType::MediaStore && before.pending != Some(false))) {
            return Err(changed("discovery requires a published provider row"));
        }
        let handle = self.provider.open(key, ProviderOpen::Read)?;
        let admitted = (|| {
            let supports_generation = self.provider.media_store_generation_supported();
            let independent_identity = if publication {
                row_identity(key, &before, None, expected.or(preferred), supports_generation).ok()
            } else { None };
            let optional_native = independent_identity.is_some();
            let stamp = if optional_native { descriptor_stamp(&handle).ok().flatten() } else { descriptor_stamp(&handle)? };
            let identity = match independent_identity.map_or_else(
                || row_identity(key, &before, stamp, expected.or(preferred), supports_generation), Ok)
            {
                Ok(identity) => identity,
                Err(_) if discovery => String::new(),
                Err(error) => return Err(error),
            };
            if expected.is_some_and(|e| !identity_matches(key.storage, e, &identity)) {
                return Err(changed("selected provider identity changed"));
            }
            let after = self.require_row(key)?;
            let observed = if optional_native { descriptor_stamp(&handle).ok().flatten() } else { descriptor_stamp(&handle)? };
            let next = row_identity(key, &after, if optional_native { None } else { observed }, Some(&identity), supports_generation);
            let same_revision = match &next {
                Ok(next) => identity_matches(key.storage, &identity, next),
                Err(_) if discovery && identity.is_empty() => before == after,
                Err(_) => false,
            };
            let native_matches = if optional_native {
                stamp.zip(observed).is_none_or(|(before, after)| before.same_object(after) && before.len == after.len)
            } else { stamp == observed };
            if (before.display_name != after.display_name && (publication || hidden(&after.display_name))) || before.pending != after.pending ||
                !native_matches || stamp.is_some_and(|stamp| before.size.is_some_and(|size| size != stamp.len)) ||
                observed.is_some_and(|stamp| after.size.is_some_and(|size| size != stamp.len)) || !same_revision
            {
                return Err(changed("provider changed across descriptor open"));
            }
            Ok((stamp.or(observed), after, identity, optional_native, handle.try_clone()?))
        })();
        let (stamp, after, identity, optional_native, file) = match admitted {
            Ok(value) => value,
            Err(error) => return handle.finish_result(Err(error)),
        };
        let mut read = AssetRead { media: self.clone(), key: key.clone(), name: after.display_name.clone(), identity, file,
            binding: Binding::Provider { handle, before: after, stamp, optional_native }, spooled: false, discovery, publication };
        if seekable {
            if let Err(error) = read.ensure_seekable_checked(&mut || Ok(())) { return read.finish_result(Err(error)); }
        }
        Ok(read)
    }
    pub(super) fn fingerprint(self: &Arc<Self>, key: &AssetKey, expected: Option<&str>, check: &mut dyn FnMut() -> io::Result<()>)
        -> io::Result<(String, AudioFingerprint)>
    {
        let mut read = self.read(key, expected, false)?;
        let result = (|| {
            let (byte_count, sha256) = if read.file.metadata()?.is_file() { hash_file(&read.file, check)? }
                else { copy_blocked(&mut read.file, None, check)? };
            Ok((read.identity.clone(), AudioFingerprint { byte_count, sha256 }))
        })();
        read.finish_result(result)
    }
    pub(super) fn fingerprint_publication(self: &Arc<Self>, key: &AssetKey, expected: Option<&str>,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(String, AudioFingerprint)>
    {
        self.fingerprint_publication_observed(key, expected, check).map(|(identity, digest, _, _)| (identity, digest))
    }
    /// Publication metadata and digest from one read, settled before any result escapes.
    pub(super) fn fingerprint_publication_observed(self: &Arc<Self>, key: &AssetKey, expected: Option<&str>,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(String, AudioFingerprint, String, Option<bool>)>
    {
        self.fingerprint_publication_observed_preferred(key, expected, expected, check)
    }
    /// Preserve the admitted representation across a mutation without accepting
    /// its old revision as current. Callers still prove historical object/byte continuity.
    pub(super) fn fingerprint_publication_observed_preferred(self: &Arc<Self>, key: &AssetKey,
        expected: Option<&str>, preferred: Option<&str>, check: &mut dyn FnMut() -> io::Result<()>,
    ) -> io::Result<(String, AudioFingerprint, String, Option<bool>)>
    {
        check()?;
        let mut read = self.read_publication_preferred(key, expected, preferred, false)?;
        let result = (|| {
            let digest = read.publication_digest(check)?;
            Ok((read.identity.clone(), digest, read.name.clone(), read.pending()))
        })();
        read.finish_result(result)
    }
    pub(super) fn catalog_check(self: &Arc<Self>, row: &Recording) -> io::Result<()> {
        let current = self.read(&row.key, Some(&row.identity), false)?;
        let bound_row = current.provider_row().cloned();
        let result = if current.name() != row.display_name { Err(changed("recording display name changed before catalog commit")) }
            else if row.key.storage == StorageType::MediaStore && current.pending() != Some(false) {
                Err(changed("pending provider output cannot enter the catalog"))
            } else { Ok(()) };
        current.finish_result(result)?;
        if let Some(bound_row) = bound_row {
            if self.require_row(&row.key)? != bound_row { return Err(changed("provider row changed during catalog terminal verification")); }
        }
        Ok(())
    }
    pub(super) fn verify_metadata(self: &Arc<Self>, key: &AssetKey, expected: &str) -> io::Result<()> {
        if expected.trim().is_empty() { return Err(changed("metadata requires selected identity")); }
        if key.storage != StorageType::File {
            let row = self.require_row(key)?;
            if hidden(&row.display_name) || (key.storage == StorageType::MediaStore && row.pending != Some(false)) {
                return Err(changed("staging metadata cannot be delegated"));
            }
            if let Ok(identity) = row_identity(key, &row, None, Some(expected), self.provider.media_store_generation_supported()) {
                return if identity_matches(key.storage, expected, &identity) { Ok(()) }
                    else { Err(changed("selected provider metadata changed")) };
            }
        }
        let read = self.read(key, Some(expected), false)?;
        let result = if hidden(read.name()) || (key.storage == StorageType::MediaStore && read.pending() != Some(false)) {
            Err(changed("staging metadata cannot be delegated"))
        } else { Ok(()) };
        read.finish_result(result)
    }
    fn created_provider_row(&self, key: &AssetKey, name: &str) -> io::Result<(ProviderRow, bool)> {
        let row = self.require_row(key)?;
        if row.display_name != name || row.size.is_some_and(|n| n != 0) ||
            (key.storage == StorageType::MediaStore && row.pending != Some(true))
        { return Err(changed("provider did not return the reserved staging slot")); }
        let mut needs_native = row.size.is_none() || row_identity(key, &row, None, None,
            self.provider.media_store_generation_supported()).is_err();
        if key.storage == StorageType::Document {
            let children = self.provider.list(StorageType::Document, &key.directory_id)?;
            let mut selected = children.iter().filter(|child| child.id == key.id);
            let child = selected.next().ok_or_else(|| changed("created output is not a direct tree child"))?;
            if selected.next().is_some() || !row_valid(key, child) || child.display_name != name ||
                child.mime_type != row.mime_type || child.size.is_some_and(|size| size != 0)
            { return Err(changed("created output tree membership is ambiguous or nonempty")); }
            needs_native |= child.size.is_none();
        }
        Ok((row, needs_native))
    }
    pub(super) fn provider_creation(&self, key: &AssetKey, name: &str) -> io::Result<(OutputFile, String)> {
        let (row, needs_native) = self.created_provider_row(key, name)?;
        // Unknown row size earns an effective zero only from a stable read-only
        // descriptor before asking the provider for writable ownership.
        let creation_stamp = if needs_native {
            let probe = self.provider.open(key, ProviderOpen::Read)?;
            let admitted = (|| {
                let stamp = descriptor_stamp(&probe)?.filter(|stamp| stamp.len == 0)
                    .ok_or_else(|| changed("created output has no native zero proof"))?;
                let (after, _) = self.created_provider_row(key, name)?;
                if after != row || descriptor_stamp(&probe)? != Some(stamp) {
                    return Err(changed("created output changed during native zero probe"));
                }
                Ok(stamp)
            })();
            Some(probe.finish_result(admitted)?)
        } else { None };
        let identity_before = row_identity(key, &row, creation_stamp, None, self.provider.media_store_generation_supported())?;
        let (before_write, _) = self.created_provider_row(key, name)?;
        if before_write != row { return Err(changed("created output changed before writable handoff")); }
        let file = self.provider.open(key, ProviderOpen::ReadWrite)?;
        let admitted = (|| {
            let stamp = descriptor_stamp(&file)?.ok_or_else(|| changed("provider output is not a regular seekable descriptor"))?;
            if stamp.len != 0 || creation_stamp.is_some_and(|before| !before.same_object(stamp)) {
                return Err(changed("provider writable descriptor lost created zero object"));
            }
            let (after, _) = self.created_provider_row(key, name)?;
            let identity = row_identity(key, &after, Some(stamp), Some(&identity_before), self.provider.media_store_generation_supported())?;
            if !same_object(key.storage, &identity_before, &identity) || descriptor_stamp(&file)? != Some(stamp) {
                return Err(changed("provider staging creation changed"));
            }
            Ok(identity)
        })();
        let identity = match admitted { Ok(identity) => identity, Err(error) => return file.finish_result(Err(error)) };
        Ok((OutputFile::Provider(file), identity))
    }
}
pub(super) fn inspect(file: &mut File, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<MediaLayout> {
    check()?;
    let metadata = file.metadata()?;
    if metadata.is_file() && metadata.len() < 4 { return Err(invalid("incomplete recording signature")); }
    file.seek(SeekFrom::Start(0))?;
    let mut magic = [0; 4];
    file.read_exact(&mut magic)?;
    check()?;
    file.seek(SeekFrom::Start(0))?;
    if &magic == b"fLaC" {
        let mut reader = FlacReader::new(file)?;
        let info = reader.info();
        reader.verify_pcm(None, check)?;
        if info.frame_count == 0 { return Err(invalid("empty FLAC recording")); }
        Ok(MediaLayout { container: ExportFormat::Flac, format: info.format, frames: info.frame_count })
    } else {
        let layout = audio::wav::read_layout_checked(file, check)?;
        if layout.frame_count() == 0 { return Err(invalid("empty WAV recording")); }
        Ok(MediaLayout { container: ExportFormat::Wav, format: layout.format, frames: layout.frame_count() })
    }
}

pub(super) fn now_ms() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_millis().min(MAX_SIGNED as u128) as u64
}
pub(super) fn duration_ms(frames: u64, format: PcmFormat) -> u64 {
    ((u128::from(frames) * 1000) / u128::from(format.sample_rate)).min(MAX_SIGNED as u128) as u64
}
