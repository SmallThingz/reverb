//! Version 5 Android SQLite contract. The platform keeps its preserving error handler
//! and supplies one connection to each callback transaction.
use super::{invalid, AssetKey, Recording, StorageType};
use std::{io, path::PathBuf};

pub const CATALOG_DATABASE_NAME: &str = "reverb-recordings.db";
pub const CATALOG_VERSION: u32 = 5;
const MAX_TEXT_CHARS: usize = 32 * 1024;
const MAX_WAVEFORM_CHARS: usize = 4 * 1024;
pub const CATALOG_CREATE: &str = "CREATE TABLE IF NOT EXISTS recordings (
 id TEXT PRIMARY KEY NOT NULL, displayName TEXT NOT NULL, mimeType TEXT NOT NULL,
 startedAtMillis INTEGER NOT NULL, durationMillis INTEGER NOT NULL, sizeBytes INTEGER NOT NULL,
 codecSummary TEXT NOT NULL, storageType TEXT NOT NULL DEFAULT '', storageTypeCode INTEGER NOT NULL,
 directoryId TEXT NOT NULL, fileIdentity TEXT NOT NULL, waveformData TEXT NOT NULL,
 waveformRevision TEXT NOT NULL, createdAtMillis INTEGER NOT NULL, lastSeenAtMillis INTEGER NOT NULL,
 missingSinceMillis INTEGER)";
pub const CATALOG_ORDER: &str = "CASE WHEN typeof(startedAtMillis) = 'integer' THEN startedAtMillis ELSE -1 END DESC, CASE WHEN typeof(createdAtMillis) = 'integer' THEN createdAtMillis ELSE -1 END DESC";

pub fn catalog_indexes() -> [String; 4] {
    [
        format!("CREATE INDEX IF NOT EXISTS recordings_catalog_order_idx ON recordings ({CATALOG_ORDER})"),
        format!("CREATE INDEX IF NOT EXISTS recordings_directory_catalog_order_idx ON recordings (directoryId, {CATALOG_ORDER})"),
        "DROP INDEX IF EXISTS recordings_started_created_idx".into(),
        "DROP INDEX IF EXISTS recordings_directory_started_created_idx".into(),
    ]
}
pub fn catalog_migrations(old: u32, new: u32) -> io::Result<Vec<&'static str>> {
    if old == 0 || old > new || new > CATALOG_VERSION { return Err(invalid("invalid catalog migration")); }
    let mut sql = Vec::new();
    if old < 2 && new >= 2 {
        sql.extend([
            "ALTER TABLE recordings ADD COLUMN lastSeenAtMillis INTEGER NOT NULL DEFAULT 0",
            "UPDATE recordings SET lastSeenAtMillis = createdAtMillis",
            "ALTER TABLE recordings ADD COLUMN missingSinceMillis INTEGER",
        ]);
    }
    if old < 3 && new >= 3 { sql.push("ALTER TABLE recordings ADD COLUMN fileIdentity TEXT NOT NULL DEFAULT ''"); }
    if old < 4 && new >= 4 {
        sql.extend(["ALTER TABLE recordings ADD COLUMN waveformData TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE recordings ADD COLUMN waveformRevision TEXT NOT NULL DEFAULT ''"]);
    }
    if old < 5 && new >= 5 {
        sql.extend(["ALTER TABLE recordings ADD COLUMN storageTypeCode INTEGER NOT NULL DEFAULT 0",
            "UPDATE recordings SET storageTypeCode = CASE storageType WHEN 'FILE' THEN 1 WHEN 'DOCUMENT' THEN 2 WHEN 'MEDIASTORE' THEN 3 ELSE CAST(storageType AS INTEGER) END"]);
    }
    Ok(sql)
}

#[derive(Clone, Debug, PartialEq)]
pub enum SqlValue { Null, Integer(i64), Text(String), Other }
pub type SqlRowVisitor<'a> = dyn FnMut(&[SqlValue]) -> io::Result<()> + 'a;
pub type SqlTransaction<'a> = dyn FnMut(&dyn CatalogSql) -> io::Result<()> + 'a;
pub trait CatalogSql: Send + Sync {
    fn query(&self, sql: &str, arguments: &[SqlValue], row: &mut SqlRowVisitor<'_>) -> io::Result<()>;
    fn execute(&self, sql: &str, arguments: &[SqlValue]) -> io::Result<()>;
    /// Callback must run synchronously once; callback failure rolls back. A failed
    /// commit returns an error. The transaction handle must share the same SQLite connection.
    fn transaction(&self, body: &mut SqlTransaction<'_>) -> io::Result<()>;
}

pub trait CatalogBackend: Send + Sync {
    fn list(&self, include_waveforms: bool) -> io::Result<Vec<Recording>>;
    fn find(&self, id: &str, include_waveform: bool) -> io::Result<Option<Recording>>;
    /// Retire only this exact catalog selection after durable physical cleanup.
    fn retire_selected(&self, _key: &AssetKey, _identity: &str, _size_bytes: u64) -> io::Result<bool> {
        Err(io::Error::new(io::ErrorKind::Unsupported, "catalog does not support selected retirement"))
    }
    /// Guard is called inside the transaction immediately before commit; false or
    /// an error must roll back. Upserts take precedence over deletes of the same id.
    fn apply(&self, upserts: &[Recording], delete_ids: &[String],
        commit_guard: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>;
    /// Update only the cache of the exact present identity/size/duration selection.
    /// False means no matching row. A successful write runs the guard immediately
    /// before commit; guard failure rolls back and commit failure returns an error.
    /// The caller owns canonical cache validation and current storage proof.
    fn update_waveform(&self, _selected: &Recording, _data: &str, _revision: &str,
        _commit_guard: &mut dyn FnMut() -> io::Result<()>) -> io::Result<bool>
    {
        Err(io::Error::new(io::ErrorKind::Unsupported, "catalog does not support coherent cache updates"))
    }
}

pub struct SqlCatalog<S> { sql: S, managed_files: Vec<PathBuf> }
impl<S: CatalogSql> SqlCatalog<S> {
    pub fn new(sql: S, managed_files: Vec<PathBuf>) -> Self { Self { sql, managed_files } }

    fn rows(&self, sql: &dyn CatalogSql, id: Option<&str>, waveforms: bool) -> io::Result<Vec<Recording>> {
        let types = [
            ("id", MAX_TEXT_CHARS), ("displayName", MAX_TEXT_CHARS), ("mimeType", MAX_TEXT_CHARS), ("startedAtMillis", 0),
            ("durationMillis", 0), ("sizeBytes", 0), ("codecSummary", MAX_TEXT_CHARS), ("storageType", MAX_TEXT_CHARS),
            ("storageTypeCode", 0), ("directoryId", MAX_TEXT_CHARS), ("fileIdentity", MAX_TEXT_CHARS),
            ("waveformData", MAX_WAVEFORM_CHARS), ("waveformRevision", MAX_TEXT_CHARS), ("createdAtMillis", 0),
            ("lastSeenAtMillis", 0), ("missingSinceMillis", 0),
        ];
        // Bound the raw SQLite value before Android materializes it. Reject NUL before
        // substr, which could otherwise turn a corrupt location into a valid prefix.
        let projection = types.iter().enumerate().map(|(i, &(c, n))| match i {
            11 | 12 if !waveforms => format!("NULL AS {c}"),
            7 => format!("CASE WHEN typeof({c})='null' THEN NULL WHEN typeof({c})='text' AND instr({c},char(0))=0 THEN substr({c}, 1, {}) ELSE '__invalid_storage_type__' END AS {c}", n + 1),
            8 => format!("CASE WHEN typeof({c})='integer' THEN {c} ELSE {} END AS {c}", i64::MAX),
            _ if n == 0 => format!("CASE WHEN typeof({c})='integer' THEN {c} WHEN {c} IS NULL THEN NULL ELSE -1 END AS {c}"),
            _ => format!("CASE WHEN typeof({c})='text' AND instr({c},char(0))=0 THEN substr({c}, 1, {}) END AS {c}", n + 1),
        }).collect::<Vec<_>>().join(", ");
        let (suffix, args) = if let Some(id) = id {
            (" WHERE id = ?", vec![SqlValue::Text(id.to_owned())])
        } else { ("", Vec::new()) };
        let mut rows = Vec::new();
        sql.query(&format!("SELECT {projection} FROM recordings{suffix} ORDER BY {CATALOG_ORDER}"), &args, &mut |row| {
            if let Some(record) = decode_row(row, &self.managed_files) { rows.push(record); }
            Ok(())
        })?;
        Ok(rows)
    }
}
impl<S: CatalogSql> CatalogBackend for SqlCatalog<S> {
    fn list(&self, include_waveforms: bool) -> io::Result<Vec<Recording>> { self.rows(&self.sql, None, include_waveforms) }
    fn find(&self, id: &str, include_waveform: bool) -> io::Result<Option<Recording>> {
        Ok(self.rows(&self.sql, Some(id), include_waveform)?.into_iter().next())
    }
    fn retire_selected(&self, key: &AssetKey, identity: &str, size_bytes: u64) -> io::Result<bool> {
        if identity.trim().is_empty() { return Ok(false); }
        let mut retired = false;
        self.sql.transaction(&mut |tx| {
            let current = self.rows(tx, Some(&key.id), false)?.into_iter().next();
            let Some(current) = current else { return Ok(()); };
            if current.key != *key || current.identity != identity || current.size_bytes != size_bytes {
                return Ok(());
            }
            tx.execute("DELETE FROM recordings WHERE id = ? AND directoryId = ? AND fileIdentity = ? AND sizeBytes = ?", &[
                SqlValue::Text(current.key.id), SqlValue::Text(current.key.directory_id),
                SqlValue::Text(current.identity), SqlValue::Integer(current.size_bytes as i64),
            ])?;
            let mut count = None;
            tx.query("SELECT changes()", &[], &mut |row| match row {
                [SqlValue::Integer(n)] if count.is_none() && (0..=1).contains(n) => { count = Some(*n); Ok(()) },
                _ => Err(invalid("invalid selected retirement count")),
            })?;
            retired = count.ok_or_else(|| invalid("selected retirement count unavailable"))? == 1;
            Ok(())
        })?;
        Ok(retired)
    }
    fn apply(&self, upserts: &[Recording], delete_ids: &[String],
        commit_guard: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        self.sql.transaction(&mut |tx| {
            for id in delete_ids { tx.execute("DELETE FROM recordings WHERE id = ?", &[SqlValue::Text(id.clone())])?; }
            for row in upserts {
                if !super::media::valid_key(&row.key, &self.managed_files) { return Err(invalid("unsafe catalog location")); }
                tx.execute("INSERT OR REPLACE INTO recordings (id,displayName,mimeType,startedAtMillis,durationMillis,sizeBytes,codecSummary,storageType,storageTypeCode,directoryId,fileIdentity,waveformData,waveformRevision,createdAtMillis,lastSeenAtMillis,missingSinceMillis) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", &encode_row(row)?)?;
            }
            commit_guard()
        })
    }
    fn update_waveform(&self, selected: &Recording, data: &str, revision: &str,
        commit_guard: &mut dyn FnMut() -> io::Result<()>) -> io::Result<bool>
    {
        if data.contains('\0') || data.encode_utf16().take(MAX_WAVEFORM_CHARS + 1).count() > MAX_WAVEFORM_CHARS ||
            revision.trim().is_empty() || revision.contains('\0') ||
            revision.encode_utf16().take(MAX_TEXT_CHARS + 1).count() > MAX_TEXT_CHARS
        { return Err(invalid("invalid waveform cache record")); }
        if selected.missing_since_ms.is_some() || selected.identity.trim().is_empty() { return Ok(false); }
        let mut updated = false;
        self.sql.transaction(&mut |tx| {
            // Use the same transaction connection for validation, CAS and changes().
            // A full-row upsert could resurrect a missing row or overwrite fresh metadata.
            let current = self.rows(tx, Some(&selected.key.id), false)?.into_iter().next();
            let Some(current) = current else { return Ok(()); };
            if current.key != selected.key || current.identity != selected.identity ||
                current.size_bytes != selected.size_bytes || current.duration_ms != selected.duration_ms ||
                current.missing_since_ms.is_some()
            { return Ok(()); }
            // Decode bounded both geometry values to nonnegative i64. As in the
            // baseline, legacy-code fallback awaits reconciliation before caching.
            tx.execute("UPDATE recordings SET waveformData = ?, waveformRevision = ? WHERE id = ? AND storageTypeCode = ? AND directoryId = ? AND fileIdentity = ? AND sizeBytes = ? AND durationMillis = ? AND missingSinceMillis IS NULL", &[
                SqlValue::Text(data.to_owned()), SqlValue::Text(revision.to_owned()), SqlValue::Text(current.key.id),
                SqlValue::Integer(current.key.storage as i64), SqlValue::Text(current.key.directory_id),
                SqlValue::Text(current.identity), SqlValue::Integer(current.size_bytes as i64), SqlValue::Integer(current.duration_ms as i64),
            ])?;
            let mut count = None;
            tx.query("SELECT changes()", &[], &mut |row| {
                match row {
                    [SqlValue::Integer(n)] if count.is_none() && (0..=1).contains(n) => { count = Some(*n); Ok(()) },
                    _ => Err(invalid("invalid waveform cache update count")),
                }
            })?;
            updated = count.ok_or_else(|| invalid("waveform cache update count unavailable"))? == 1;
            if updated { commit_guard()?; }
            Ok(())
        })?;
        Ok(updated)
    }
}
fn decode_row(row: &[SqlValue], files: &[PathBuf]) -> Option<Recording> {
    let text = |i| {
        let max = if i == 11 { MAX_WAVEFORM_CHARS } else { MAX_TEXT_CHARS };
        match row.get(i) {
            Some(SqlValue::Text(s)) if !s.contains('\0') && s.encode_utf16().take(max + 1).count() <= max => Some(s.as_str()),
            _ => None,
        }
    };
    let num = |i| match row.get(i) { Some(SqlValue::Integer(n)) => u64::try_from(*n).ok(), _ => None };
    let legacy = match row.get(7)? {
        SqlValue::Null => None,
        SqlValue::Text(_) => Some(text(7)?),
        _ => return None };
    let old = match legacy.filter(|s| !s.trim().is_empty()) {
        None => None,
        Some(s) => Some(match s {
            "FILE" => StorageType::File,
            "DOCUMENT" => StorageType::Document,
            "MEDIASTORE" => StorageType::MediaStore,
            _ => StorageType::from_code(u32::try_from(s.parse::<i32>().ok()?).ok()?)?,
        }),
    };
    let SqlValue::Integer(code) = row.get(8)? else { return None; };
    let encoded = u32::try_from(i32::try_from(*code).ok()?).ok().and_then(StorageType::from_code);
    if encoded.zip(old).is_some_and(|(a, b)| a != b) { return None; }
    let storage = encoded.or(old)?;
    let key = AssetKey { storage, id: text(0)?.to_owned(), directory_id: text(9)?.to_owned() };
    let display_name = text(1)?;
    if display_name.trim().is_empty() || !super::media::valid_key(&key, files) { return None; }
    Some(Recording { key, display_name: display_name.to_owned(),
        mime_type: text(2).filter(|s| !s.trim().is_empty()).unwrap_or("audio/*").to_owned(), started_at_ms: num(3)?,
        duration_ms: num(4)?, size_bytes: num(5)?, codec_summary: text(6).unwrap_or_default().to_owned(),
        identity: text(10).unwrap_or_default().to_owned(), waveform_data: text(11).unwrap_or_default().to_owned(),
        waveform_revision: text(12).unwrap_or_default().to_owned(), created_at_ms: num(13)?, last_seen_at_ms: num(14)?,
        missing_since_ms: if matches!(row.get(15), Some(SqlValue::Null)) { None } else { Some(num(15)?) },
    })
}
fn encode_row(r: &Recording) -> io::Result<[SqlValue; 16]> {
    let s = |value: &str| SqlValue::Text(value.to_owned());
    let n = |value| i64::try_from(value).map(SqlValue::Integer).map_err(|_| invalid("catalog integer overflow"));
    Ok([s(&r.key.id), s(&r.display_name), s(&r.mime_type), n(r.started_at_ms)?, n(r.duration_ms)?, n(r.size_bytes)?,
        s(&r.codec_summary), s(""), n(r.key.storage as u64)?, s(&r.key.directory_id), s(&r.identity),
        s(&r.waveform_data), s(&r.waveform_revision), n(r.created_at_ms)?, n(r.last_seen_at_ms)?,
        r.missing_since_ms.map(n).transpose()?.unwrap_or(SqlValue::Null)])
}
