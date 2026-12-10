//! New move-v1 retry regressions through the normal Library entrypoints, not a
//! full port of the Kotlin suite. Retained-target/cleanup outcomes correspond to
//! RecordingMoveCommitPolicyTest.moveCommit_distinguishesTargetReplacementFromSourceCleanupFailure
//! (not its target-replacement branch). Ordinary metadata-failure allowance is
//! exercised from FileCopyCatalogCommitTest.cleanupPendingCannotBecomeDurableSaveCompleteThroughMetadataFailureAllowance;
//! FILE-copy fallback/intermediate-cleanup branches are not exercised here.
//! Fences below are the real recompress_reserved_fenced FnMut boundary, not an
//! Android Service CAS model. RecordingMoveFingerprintTest.closeFailureAfterExactReadDoesNotGrantFingerprintOrCacheAuthority
//! and sourceDisappearanceAfterCopyStillPublishesVerifiedBytes are not covered;
//! neither are Android/JNI, optional-native-stat drift, or same-length mutation during copy.
//! Native-target assertions use Document descriptors, not a MediaStore native sampler.
use super::{AssetKey, DeleteOutcome, ExportFormat, JournalKind, Recording};
use super::regression_support::{file_fingerprint, mono_i16, DeleteMode, Harness, ProviderCounts, RenameMode};
use std::{cell::Cell, collections::BTreeSet, fs, io, path::Path, sync::atomic::Ordering};

fn move_links(h: &Harness) -> io::Result<BTreeSet<String>> {
    Ok(h.library.journal().entries(JournalKind::VerifiedStaging)?.into_iter()
        .filter(|raw| raw.starts_with("move-v1|")).collect())
}
fn document_keys(h: &Harness) -> Vec<AssetKey> {
    h.provider.keys().into_iter().filter(|key|
        key.storage == h.document.storage && key.directory_id == h.document.directory_id).collect()
}
fn same_output(first: &Recording, retry: &Recording) {
    assert_eq!(retry.key, first.key);
    assert_eq!(retry.identity, first.identity);
    assert_eq!(retry.display_name, first.display_name);
    assert_eq!(retry.size_bytes, first.size_bytes);
    assert_eq!(retry.duration_ms, first.duration_ms);
    assert_eq!(retry.started_at_ms, first.started_at_ms);
}
fn no_second_copy(before: ProviderCounts, after: ProviderCounts) {
    assert_eq!(after.creates, before.creates);
    assert_eq!(after.open_write, before.open_write);
    // This counter is final length per closed write handle, not syscall bytes.
    assert_eq!(after.written_bytes, before.written_bytes);
    assert_eq!(after.renames, before.renames);
}

#[test]
fn catalog_deferred_move_retry_reuses_exact_output_before_source_cleanup() -> io::Result<()> {
    let h = Harness::new("move-catalog-retry")?;
    let selected = h.add_file("original.wav")?;
    let original = fs::read(&selected.key.id)?;
    let before = h.provider.counts();
    h.catalog.fail_next_applies(1);

    let (first, cleanup) = h.library.move_recording(&selected, &h.document, &mut || Ok(()))?;
    assert_eq!(cleanup, DeleteOutcome::Deferred);
    assert_eq!(h.reports.load(Ordering::SeqCst), 1);
    assert_eq!(fs::read(&selected.key.id)?, original);
    assert_eq!(h.provider.bytes(&first.key)?, original);
    let retained_native = h.provider.native_identity(&first.key)?;
    assert!(!h.catalog.rows().iter().any(|row| row.key == first.key));
    let retained = move_links(&h)?;
    assert_eq!(retained.len(), 1);
    assert!(retained.iter().all(|raw| raw.starts_with("move-v1|published|")));
    let copied = h.provider.counts();
    assert_eq!(copied.creates, before.creates + 1);
    assert_eq!(copied.open_write, before.open_write + 1);
    assert_eq!(copied.written_bytes, before.written_bytes + selected.size_bytes);

    // Same immutable accepted selection and destination; no refreshed/new selector.
    let mut owner = h.library.reserve_mutation(&selected)?;
    let (retry, cleanup) = h.library.move_reserved(&mut owner, &h.document, &mut || Ok(()))?;
    same_output(&first, &retry);
    assert_eq!(cleanup, DeleteOutcome::Deleted);
    no_second_copy(copied, h.provider.counts());
    assert_eq!(h.provider.bytes(&retry.key)?, original);
    assert_eq!(h.provider.native_identity(&retry.key)?, retained_native);
    assert_eq!(document_keys(&h), vec![first.key.clone()]);
    assert_eq!(fs::metadata(&selected.key.id).unwrap_err().kind(), io::ErrorKind::NotFound);
    assert!(h.catalog.rows().iter().any(|row| row.key == retry.key && row.identity == retry.identity));
    assert!(!h.catalog.rows().iter().any(|row| row.key == selected.key));
    assert!(move_links(&h)?.is_empty());
    assert!(h.library.journal().entries(JournalKind::Deletion)?.is_empty());
    Ok(())
}

#[test]
fn pending_provider_delete_keeps_move_link_and_retry_does_not_recopy_or_resubmit() -> io::Result<()> {
    let h = Harness::new("move-pending-delete")?;
    // A Document destination lets native_identity additionally bind the actual
    // retained backing descriptor, independently of the returned catalog identity.
    let selected = h.add_media_store("original.wav")?;
    let original = h.provider.bytes(&selected.key)?;
    let before = h.provider.counts();
    h.provider.set_delete_mode(&selected.key, DeleteMode::Keep);

    let (first, cleanup) = h.library.move_recording(&selected, &h.document, &mut || Ok(()))?;
    assert_eq!(cleanup, DeleteOutcome::Deferred);
    assert_eq!(h.provider.bytes(&selected.key)?, original);
    assert_eq!(h.provider.bytes(&first.key)?, original);
    let retained_native = h.provider.native_identity(&first.key)?;
    let pending = h.library.journal().entries(JournalKind::Deletion)?;
    let retained = move_links(&h)?;
    assert_eq!(pending.len(), 1);
    assert_eq!(retained.len(), 1);
    let copied = h.provider.counts();
    assert_eq!(copied.creates, before.creates + 1);
    assert_eq!(copied.open_write, before.open_write + 1);
    assert_eq!(copied.deletes, before.deletes + 1);

    // Even when a new delete could now succeed, an existing uncertain intent is
    // not permission to replay it or manufacture another destination copy.
    h.provider.set_delete_mode(&selected.key, DeleteMode::Remove);
    let (retry, cleanup) = h.library.move_recording(&selected, &h.document, &mut || Ok(()))?;
    same_output(&first, &retry);
    assert_eq!(cleanup, DeleteOutcome::Deferred);
    no_second_copy(copied, h.provider.counts());
    assert_eq!(h.provider.counts().deletes, copied.deletes);
    assert_eq!(h.provider.bytes(&selected.key)?, original);
    assert_eq!(h.provider.bytes(&retry.key)?, original);
    assert_eq!(h.provider.native_identity(&retry.key)?, retained_native);
    assert_eq!(h.library.journal().entries(JournalKind::Deletion)?, pending);
    assert_eq!(move_links(&h)?, retained);
    Ok(())
}

#[test]
fn uncertain_document_publication_retry_preserves_stage_without_another_rename() -> io::Result<()> {
    let h = Harness::new("move-uncertain-publication")?;
    let selected = h.add_file("original.wav")?;
    let source = file_fingerprint(Path::new(&selected.key.id))?;
    let before = h.provider.counts();
    h.provider.set_rename_mode(RenameMode::SubmittedUnchanged);

    assert!(h.library.move_recording(&selected, &h.document, &mut || Ok(())).is_err());
    let retained = move_links(&h)?;
    assert_eq!(retained.len(), 1);
    assert!(retained.iter().all(|raw| raw.starts_with("move-v1|publishing|")));
    let stages = document_keys(&h);
    assert_eq!(stages.len(), 1);
    let stage = &stages[0];
    assert!(h.provider.row(stage)?.display_name.starts_with("reverb-partial-"));
    let bytes = h.provider.bytes(stage)?;
    let retained_native = h.provider.native_identity(stage)?;
    let copied = h.provider.counts();
    assert_eq!(copied.creates, before.creates + 1);
    assert_eq!(copied.open_write, before.open_write + 1);
    assert_eq!(copied.renames, before.renames + 1);

    h.provider.set_rename_mode(RenameMode::Apply);
    let mut owner = h.library.reserve_mutation(&selected)?;
    assert!(h.library.move_reserved(&mut owner, &h.document, &mut || Ok(())).is_err());
    no_second_copy(copied, h.provider.counts());
    assert_eq!(h.provider.counts().deletes, copied.deletes);
    assert_eq!(document_keys(&h), stages);
    assert_eq!(h.provider.bytes(stage)?, bytes);
    assert_eq!(h.provider.native_identity(stage)?, retained_native);
    assert!(h.provider.row(stage)?.display_name.starts_with("reverb-partial-"));
    assert_eq!(move_links(&h)?, retained);
    assert_eq!(file_fingerprint(Path::new(&selected.key.id))?, source);
    assert!(!h.catalog.rows().iter().any(|row| row.key == *stage));
    Ok(())
}

#[test]
fn recompression_rejected_publication_fence_preserves_primary_and_cleans_only_stage() -> io::Result<()> {
    let h = Harness::new("move-fence-rejected")?;
    let selected = h.add_file("original.wav")?;
    let original = file_fingerprint(Path::new(&selected.key.id))?;
    let rows = h.catalog.rows();
    let commits = h.catalog.committed_applies();
    let before = h.provider.counts();
    let mut fence_calls = 0;
    let mut owner = h.library.reserve_mutation(&selected)?;

    let error = h.library.recompress_reserved_fenced(&mut owner, &h.document, ExportFormat::Wav, 0,
        &mut || Ok(()), &mut || {
            fence_calls += 1;
            Err(io::Error::new(io::ErrorKind::PermissionDenied, "publication token rejected"))
        }).unwrap_err();
    assert_eq!(error.kind(), io::ErrorKind::PermissionDenied);
    assert_eq!(error.to_string(), "publication token rejected");
    assert_eq!(fence_calls, 1);
    assert_eq!(file_fingerprint(Path::new(&selected.key.id))?, original);
    assert_eq!(h.catalog.rows(), rows);
    assert_eq!(h.catalog.committed_applies(), commits);
    let after = h.provider.counts();
    assert_eq!(after.creates, before.creates + 1);
    assert_eq!(after.open_write, before.open_write + 1);
    assert_eq!(after.renames, before.renames);
    assert_eq!(after.deletes, before.deletes + 1);
    assert!(document_keys(&h).is_empty());
    assert!(h.library.journal().entries(JournalKind::VerifiedStaging)?.is_empty());
    assert!(h.library.journal().entries(JournalKind::OutputCleanup)?.is_empty());
    Ok(())
}

#[test]
fn accepted_recompression_fence_never_invokes_revocable_checker_after_claim() -> io::Result<()> {
    let h = Harness::new("move-fence-accepted")?;
    let selected = h.add_file("original.wav")?;
    let original = file_fingerprint(Path::new(&selected.key.id))?;
    let claimed = Cell::new(false);
    let fence_calls = Cell::new(0usize);
    let checks_after_claim = Cell::new(0usize);
    let before = h.provider.counts();
    let mut owner = h.library.reserve_mutation(&selected)?;

    let output = h.library.recompress_reserved_fenced(&mut owner, &h.document, ExportFormat::Wav, 0,
        &mut || {
            if claimed.get() {
                checks_after_claim.set(checks_after_claim.get() + 1);
                return Err(io::Error::new(io::ErrorKind::Interrupted, "revoked after claim"));
            }
            Ok(())
        }, &mut || {
            fence_calls.set(fence_calls.get() + 1);
            claimed.set(true);
            Ok(())
        })?;
    assert!(claimed.get());
    assert_eq!(fence_calls.get(), 1);
    assert_eq!(checks_after_claim.get(), 0);
    assert_eq!(h.provider.counts().renames, before.renames + 1);
    assert_eq!(h.provider.counts().deletes, before.deletes);
    assert_eq!(document_keys(&h), vec![output.key.clone()]);
    assert_eq!(h.provider.bytes(&output.key)?, fs::read(&selected.key.id)?);
    assert_eq!(file_fingerprint(Path::new(&selected.key.id))?, original);
    let layout = h.library.inspect_recording(&output)?;
    assert_eq!(layout.container, ExportFormat::Wav);
    assert_eq!(layout.format, mono_i16());
    assert_eq!(layout.frames, 64);
    assert!(h.catalog.rows().iter().any(|row| row.key == output.key && row.identity == output.identity));
    assert!(h.library.journal().entries(JournalKind::VerifiedStaging)?.is_empty());
    assert!(h.library.journal().entries(JournalKind::OutputCleanup)?.is_empty());
    Ok(())
}
