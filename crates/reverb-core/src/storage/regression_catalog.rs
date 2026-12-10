//! Source-only regressions for the real SqlCatalog entry points. The shared
//! scripted transport observes SQL/transaction behavior; it does not implement
//! a second catalog, execute SQLite, or establish Android durability coverage.
//! Maps the known-current-selection boundary in RecordingCatalogIdentityPolicyTest;
//! raw-identity/geometry cache and terminal-delete CAS are additional Rust regressions.
//! Physical/display-name authority is checked by Library, not this SQL-only suite.
use super::{AssetKey, CatalogBackend, Recording, SqlCatalog, SqlValue, StorageType};
use super::regression_support::{SqlCall, SqlTranscript};
use std::{io, path::PathBuf};

const ROOT: &str = "/recordings";
const CACHE_UPDATE: &str = "UPDATE recordings SET waveformData = ?, waveformRevision = ? WHERE id = ? AND storageTypeCode = ? AND directoryId = ? AND fileIdentity = ? AND sizeBytes = ? AND durationMillis = ? AND missingSinceMillis IS NULL";
const SELECTED_DELETE: &str = "DELETE FROM recordings WHERE id = ? AND directoryId = ? AND fileIdentity = ? AND sizeBytes = ?";

fn recording() -> Recording {
    Recording {
        key: AssetKey { storage: StorageType::File, id: format!("{ROOT}/1000.wav"), directory_id: ROOT.into() },
        display_name: "1000.wav".into(), mime_type: "audio/wav".into(), started_at_ms: 1000,
        duration_ms: 1000, size_bytes: 88_244, codec_summary: "WAV · 44100 Hz · 1 ch · 16 bit".into(),
        identity: "stat:1:2:3:4:0".into(), waveform_data: "old cache".into(), waveform_revision: "old revision".into(),
        created_at_ms: 2000, last_seen_at_ms: 3000, missing_since_ms: None,
    }
}

// Typed results of SqlCatalog's bounded metadata projection, not an SQL engine.
// Cache columns are NULL because both CAS operations select waveforms=false.
fn metadata_row(row: &Recording) -> Vec<SqlValue> {
    let text = |value: &str| SqlValue::Text(value.to_owned());
    let number = |value: u64| SqlValue::Integer(i64::try_from(value).expect("bounded test geometry"));
    vec![text(&row.key.id), text(&row.display_name), text(&row.mime_type), number(row.started_at_ms),
        number(row.duration_ms), number(row.size_bytes), text(&row.codec_summary), text(""),
        SqlValue::Integer(row.key.storage as i64), text(&row.key.directory_id), text(&row.identity),
        SqlValue::Null, SqlValue::Null, number(row.created_at_ms), number(row.last_seen_at_ms),
        row.missing_since_ms.map(number).unwrap_or(SqlValue::Null)]
}

fn cache(row: &Recording) -> (String, String) {
    ("A".repeat(683), format!("2|{}|{}|{}|{}", row.key.storage as u8, row.identity, row.size_bytes, row.duration_ms))
}

fn catalog(queries: Vec<Vec<Vec<SqlValue>>>) -> (SqlCatalog<SqlTranscript>, SqlTranscript) {
    let sql = SqlTranscript::new(queries);
    (SqlCatalog::new(sql.clone(), vec![PathBuf::from(ROOT)]), sql)
}

fn selection(row: Option<&Recording>, changes: Option<i64>) -> (SqlCatalog<SqlTranscript>, SqlTranscript) {
    let mut queries = vec![row.map(metadata_row).into_iter().collect()];
    if let Some(count) = changes { queries.push(vec![vec![SqlValue::Integer(count)]]); }
    catalog(queries)
}

fn cache_write(row: &Recording, data: &str, revision: &str) -> SqlCall {
    SqlCall::Execute { sql: CACHE_UPDATE.into(), args: vec![SqlValue::Text(data.into()), SqlValue::Text(revision.into()),
        SqlValue::Text(row.key.id.clone()), SqlValue::Integer(row.key.storage as i64),
        SqlValue::Text(row.key.directory_id.clone()), SqlValue::Text(row.identity.clone()),
        SqlValue::Integer(row.size_bytes as i64), SqlValue::Integer(row.duration_ms as i64)] }
}

fn selected_delete(row: &Recording) -> SqlCall {
    SqlCall::Execute { sql: SELECTED_DELETE.into(), args: vec![SqlValue::Text(row.key.id.clone()),
        SqlValue::Text(row.key.directory_id.clone()), SqlValue::Text(row.identity.clone()), SqlValue::Integer(row.size_bytes as i64)] }
}

fn assert_selected_query(call: Option<&SqlCall>, id: &str) {
    let Some(SqlCall::Query { sql, args }) = call else { panic!("expected bounded selection query"); };
    assert_eq!(args.as_slice(), &[SqlValue::Text(id.into())]);
    assert!(sql.contains("CASE WHEN typeof(id)='text' AND instr(id,char(0))=0 THEN substr(id, 1, 32769) END AS id"));
    assert!(sql.contains("NULL AS waveformData"));
    assert!(sql.contains("NULL AS waveformRevision"));
    assert!(sql.ends_with(&format!(" FROM recordings WHERE id = ? ORDER BY {}", super::CATALOG_ORDER)));
}

fn assert_no_write(sql: &SqlTranscript, id: &str) {
    let calls = sql.calls();
    assert_eq!(calls.len(), 1);
    assert_eq!(sql.call_scopes(), vec![true]);
    assert_selected_query(calls.first(), id);
    assert!(sql.committed().is_empty());
    assert_eq!(sql.rollbacks(), 0);
    assert_eq!(sql.remaining_queries(), 0);
}

fn assert_write(sql: &SqlTranscript, id: &str, write: SqlCall, committed: bool) {
    let calls = sql.calls();
    assert_eq!(calls.len(), 3);
    assert_eq!(sql.call_scopes(), vec![true, true, true]);
    assert_selected_query(calls.first(), id);
    assert_eq!(calls.get(1), Some(&write));
    assert_eq!(calls.get(2), Some(&SqlCall::Query { sql: "SELECT changes()".into(), args: Vec::new() }));
    assert_eq!(sql.committed(), if committed { vec![write] } else { Vec::new() });
    assert_eq!(sql.rollbacks(), if committed { 0 } else { 1 });
    assert_eq!(sql.remaining_queries(), 0);
}

#[test]
fn waveform_exact_selection_writes_only_cache_after_current_metadata_read() {
    let selected = recording();
    let mut current = selected.clone();
    // These fields must not be overwritten with the caller's stale metadata.
    current.display_name = "current catalog name.wav".into();
    current.mime_type = "audio/x-wav".into();
    current.codec_summary = "current codec metadata".into();
    current.started_at_ms += 10;
    current.created_at_ms += 20;
    current.last_seen_at_ms += 30;
    let (catalog, sql) = selection(Some(&current), Some(1));
    let (data, revision) = cache(&selected);
    let mut guards = 0;
    assert!(catalog.update_waveform(&selected, &data, &revision, &mut || {
        guards += 1;
        assert_eq!(sql.calls().len(), 3); // The guarded write and changes() already happened.
        assert!(sql.committed().is_empty()); // The guard still precedes commit.
        Ok(())
    }).expect("exact cache CAS"));
    assert_eq!(guards, 1);
    assert_write(&sql, &selected.key.id, cache_write(&selected, &data, &revision), true);
}

#[test]
fn waveform_cas_preserves_replacement_geometry_missing_and_absent_rows() {
    let selected = recording();
    let mut replacement = selected.clone(); replacement.identity = "stat:1:99:3:4:0".into();
    let mut resized = selected.clone(); resized.size_bytes += 2;
    let mut retimed = selected.clone(); retimed.duration_ms += 1;
    let mut missing = selected.clone(); missing.missing_since_ms = Some(4000);
    for (label, current) in [("replacement", Some(replacement)), ("size", Some(resized)),
        ("duration", Some(retimed)), ("missing marker", Some(missing)), ("absent row", None)]
    {
        let (catalog, sql) = selection(current.as_ref(), None);
        let (data, revision) = cache(&selected);
        let mut guards = 0;
        assert!(!catalog.update_waveform(&selected, &data, &revision, &mut || { guards += 1; Ok(()) })
            .expect(label), "{label}");
        assert_eq!(guards, 0, "{label}");
        assert_no_write(&sql, &selected.key.id);
    }
}

#[test]
fn both_cas_operations_require_the_exact_selected_key() {
    let current = recording();
    let mut wrong_directory = current.clone(); wrong_directory.key.directory_id = "/elsewhere".into();
    let mut wrong_storage = current.clone(); wrong_storage.key.storage = StorageType::Document;
    for selected in [wrong_directory, wrong_storage] {
        let (catalog, sql) = selection(Some(&current), None);
        let (data, revision) = cache(&selected);
        let mut guards = 0;
        assert!(!catalog.update_waveform(&selected, &data, &revision, &mut || { guards += 1; Ok(()) }).unwrap());
        assert_eq!(guards, 0);
        assert_no_write(&sql, &selected.key.id);
        let (catalog, sql) = selection(Some(&current), None);
        assert!(!catalog.retire_selected(&selected.key, &selected.identity, selected.size_bytes).unwrap());
        assert_no_write(&sql, &selected.key.id);
    }
}

#[test]
fn missing_or_unidentified_cache_selection_never_starts_sql() {
    let mut missing = recording(); missing.missing_since_ms = Some(4000);
    let mut blank = recording(); blank.identity = " ".into();
    for selected in [missing, blank] {
        let (catalog, sql) = catalog(Vec::new());
        let (data, revision) = cache(&selected);
        let mut guards = 0;
        assert!(!catalog.update_waveform(&selected, &data, &revision, &mut || { guards += 1; Ok(()) }).unwrap());
        assert_eq!(guards, 0);
        assert!(sql.calls().is_empty());
        assert!(sql.committed().is_empty());
        assert_eq!(sql.rollbacks(), 0);
    }
}

#[test]
fn waveform_guard_failure_rolls_back_the_attempted_cache_only_write() {
    let selected = recording();
    let (catalog, sql) = selection(Some(&selected), Some(1));
    let (data, revision) = cache(&selected);
    let mut guards = 0;
    let error = catalog.update_waveform(&selected, &data, &revision, &mut || {
        guards += 1;
        assert!(sql.committed().is_empty());
        Err(io::Error::new(io::ErrorKind::PermissionDenied, "selected media proof failed"))
    }).expect_err("failed media guard must not commit");
    assert_eq!(error.kind(), io::ErrorKind::PermissionDenied);
    assert_eq!(guards, 1);
    assert_write(&sql, &selected.key.id, cache_write(&selected, &data, &revision), false);
}

#[test]
fn retirement_requires_exact_original_identity_and_size_or_reports_absent() {
    let selected = recording();
    let mut replacement = selected.clone(); replacement.identity = "stat:1:99:3:4:0".into();
    let mut resized = selected.clone(); resized.size_bytes += 2;
    for current in [Some(replacement), Some(resized), None] {
        let (catalog, sql) = selection(current.as_ref(), None);
        assert!(!catalog.retire_selected(&selected.key, &selected.identity, selected.size_bytes).unwrap());
        assert_no_write(&sql, &selected.key.id);
    }
    let (catalog, sql) = catalog(Vec::new());
    assert!(!catalog.retire_selected(&selected.key, "", selected.size_bytes).unwrap());
    assert!(sql.calls().is_empty());
    assert!(sql.committed().is_empty());
}

#[test]
fn retirement_can_finish_exact_terminal_metadata_even_if_already_marked_missing() {
    let selected = recording();
    let mut current = selected.clone();
    current.missing_since_ms = Some(4000);
    current.duration_ms += 10; // Duration/cache are not terminal retirement operands.
    let (catalog, sql) = selection(Some(&current), Some(1));
    assert!(catalog.retire_selected(&selected.key, &selected.identity, selected.size_bytes).unwrap());
    assert_write(&sql, &selected.key.id, selected_delete(&selected), true);
}

#[test]
fn catalog_cas_does_not_substitute_a_physically_equivalent_raw_identity_alias() {
    let canonical = recording();
    let mut legacy = canonical.clone(); legacy.identity = "stat:1:2:3:4:99".into();
    assert_ne!(canonical.identity, legacy.identity);
    assert!(super::media::identity_matches(StorageType::File, &legacy.identity, &canonical.identity));
    for (selected, current) in [(&legacy, &canonical), (&canonical, &legacy)] {
        let (catalog, sql) = selection(Some(current), None);
        let (data, revision) = cache(selected);
        let mut guards = 0;
        assert!(!catalog.update_waveform(selected, &data, &revision, &mut || { guards += 1; Ok(()) }).unwrap());
        assert_eq!(guards, 0);
        assert_no_write(&sql, &selected.key.id);
        let (catalog, sql) = selection(Some(current), None);
        assert!(!catalog.retire_selected(&selected.key, &selected.identity, selected.size_bytes).unwrap());
        assert_no_write(&sql, &selected.key.id);
    }
}

#[test]
fn matching_raw_alias_is_bound_unchanged_in_both_sql_operands() {
    let mut selected = recording(); selected.identity = "stat:1:2:3:4:99".into();
    let (catalog, sql) = selection(Some(&selected), Some(1));
    let (data, revision) = cache(&selected);
    let mut guards = 0;
    assert!(catalog.update_waveform(&selected, &data, &revision, &mut || { guards += 1; Ok(()) }).unwrap());
    assert_eq!(guards, 1);
    assert_write(&sql, &selected.key.id, cache_write(&selected, &data, &revision), true);
    let (catalog, sql) = selection(Some(&selected), Some(1));
    assert!(catalog.retire_selected(&selected.key, &selected.identity, selected.size_bytes).unwrap());
    assert_write(&sql, &selected.key.id, selected_delete(&selected), true);
}

#[test]
fn zero_sql_changes_is_not_reported_as_success_and_does_not_run_cache_guard() {
    let selected = recording();
    let (data, revision) = cache(&selected);
    for retire in [false, true] {
        let (catalog, sql) = selection(Some(&selected), Some(0));
        let mut guards = 0;
        let changed = if retire {
            catalog.retire_selected(&selected.key, &selected.identity, selected.size_bytes)
        } else {
            catalog.update_waveform(&selected, &data, &revision, &mut || { guards += 1; Ok(()) })
        }.unwrap();
        assert!(!changed);
        assert_eq!(guards, 0);
        assert_write(&sql, &selected.key.id,
            if retire { selected_delete(&selected) } else { cache_write(&selected, &data, &revision) }, true);
    }
}

#[test]
fn missing_malformed_or_multiple_changes_rows_fail_closed_and_roll_back() {
    let selected = recording();
    let (data, revision) = cache(&selected);
    let invalid_counts = [Vec::new(), vec![vec![SqlValue::Null]], vec![vec![SqlValue::Integer(-1)]],
        vec![vec![SqlValue::Integer(2)]], vec![vec![SqlValue::Integer(1)], vec![SqlValue::Integer(1)]]];
    for changes in invalid_counts {
        for retire in [false, true] {
            let (catalog, sql) = catalog(vec![vec![metadata_row(&selected)], changes.clone()]);
            let mut guards = 0;
            let result = if retire {
                catalog.retire_selected(&selected.key, &selected.identity, selected.size_bytes)
            } else {
                catalog.update_waveform(&selected, &data, &revision, &mut || { guards += 1; Ok(()) })
            };
            assert_eq!(result.expect_err("unproven row count must not commit").kind(), io::ErrorKind::InvalidData);
            assert_eq!(guards, 0);
            assert_write(&sql, &selected.key.id,
                if retire { selected_delete(&selected) } else { cache_write(&selected, &data, &revision) }, false);
        }
    }
}
