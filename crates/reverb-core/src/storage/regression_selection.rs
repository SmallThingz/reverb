//! Selected-read regressions through Library, using the shared regular-file provider.
//! Related Kotlin clauses (not complete test-suite ports):
//! - RecordingReadCleanupTest.completedWaveformReportsTerminalCloseBeforeOptionalCallerDiscardsFailure:
//!   a successful byte consumer cannot hide reliable terminal failure.
//! - RecordingCatalogIdentityPolicyTest.catalogMutation_requiresKnownCurrentPhysicalIdentity /
//!   catalogMutation_requiresCurrentDisplayNameAsWellAsIdentity: selected resolution
//!   requires the original identity and the same-open current catalog name.
//! These cover read/resolution boundaries, not catalog mutation or deletion consent;
//! no pipe, JNI, or global incident-reporting behavior is claimed.

use super::regression_support::Harness;
use super::Recording;
use std::io::{self, Read};

fn read_bytes(mut source: impl Read) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    source.read_to_end(&mut bytes)?;
    Ok(bytes)
}

fn assert_selected_reads_rejected(h: &Harness, selected: &Recording) -> io::Result<()> {
    let before = h.provider.counts();
    for seekable in [false, true] {
        assert!(h.library.with_recording_file(selected, seekable, |_| -> io::Result<()> {
            panic!("rejected selection reached the byte consumer")
        }).is_err());
    }
    assert!(h.library.with_verified_read(&selected.key, &selected.identity, |_| -> io::Result<()> {
        panic!("rejected selection reached the verified consumer")
    }).is_err());
    assert!(h.library.open_verified_read(&selected.key, &selected.identity).is_err());
    assert!(h.library.open_recording_read(selected).is_err());
    assert!(h.library.verify_exported_metadata(&selected.key, &selected.identity).is_err());
    assert!(h.library.resolve_selected(&selected.key, &selected.identity, &mut || Ok(())).is_err());
    let after = h.provider.counts();
    assert_eq!(after.terminals - before.terminals, after.open_read - before.open_read,
        "every admitted provider descriptor must be settled even on rejection");
    assert_eq!(after.open_write, before.open_write);
    Ok(())
}

#[test]
fn native_document_selection_survives_row_metadata_hydration() -> io::Result<()> {
    let h = Harness::new("selection-native-hydration")?;
    let selected = h.add_document("native.wav", true)?;
    let bytes = h.provider.bytes(&selected.key)?;
    assert!(selected.identity.starts_with("documentfd:"));
    assert_eq!(h.provider.native_identity(&selected.key)?, selected.identity);
    let before = h.provider.row(&selected.key)?;
    assert_eq!(before.size, None);
    assert_eq!(before.modified, None);

    // Hydrate metadata only: the original backing descriptor/revision is unchanged.
    h.provider.update_row(&selected.key, |row| {
        row.size = Some(bytes.len() as u64);
        row.modified = Some(1_700_000_000_000);
    })?;
    assert_eq!(h.library.with_recording_file(&selected, true, |file| read_bytes(file))?, bytes);
    let resolved = h.library.resolve_selected(&selected.key, &selected.identity, &mut || Ok(()))?;
    assert_eq!(resolved, selected);
    assert_eq!(h.provider.native_identity(&selected.key)?, selected.identity);
    Ok(())
}

#[test]
fn stale_selector_never_retargets_the_fresh_canonical_recording() -> io::Result<()> {
    let h = Harness::new("selection-stale-revision")?;
    let selected = h.add_media_store("selected.wav")?;
    let bytes = h.provider.bytes(&selected.key)?;
    let generation = h.provider.row(&selected.key)?.generation_modified.unwrap();
    h.provider.update_row(&selected.key, |row| row.generation_modified = Some(generation + 1))?;
    let fresh = h.select_provider(&selected.key)?;
    assert_eq!(fresh.key, selected.key);
    assert_ne!(fresh.identity, selected.identity);

    // The catalog already knows the new revision; resolving the old selector
    // must not substitute that revision at the descriptor-open boundary.
    let before = h.provider.counts();
    assert!(h.library.resolve_selected(&selected.key, &selected.identity, &mut || Ok(())).is_err());
    assert_eq!(h.provider.counts(), before);
    assert_selected_reads_rejected(&h, &selected)?;
    assert_eq!(h.library.resolve_selected(&fresh.key, &fresh.identity, &mut || Ok(()))?, fresh);
    assert_eq!(h.library.with_recording_file(&fresh, true, |file| read_bytes(file))?, bytes);
    Ok(())
}

#[test]
fn blank_provider_identity_rejects_before_any_open() -> io::Result<()> {
    let h = Harness::new("selection-blank-identity")?;
    let document = h.add_document("document.wav", false)?;
    let media = h.add_media_store("media.wav")?;
    for original in [document, media] {
        for identity in ["", " \t "] {
            let mut selected = original.clone();
            selected.identity = identity.into();
            let before = h.provider.counts();
            assert_selected_reads_rejected(&h, &selected)?;
            assert_eq!(h.provider.counts(), before, "blank identity must reject before provider open");
        }
    }
    Ok(())
}

#[test]
fn pending_or_unknown_media_store_visibility_cannot_delegate_bytes() -> io::Result<()> {
    for pending in [Some(true), None] {
        let h = Harness::new("selection-pending")?;
        let selected = h.add_media_store("published.wav")?;
        assert_eq!(h.provider.row(&selected.key)?.pending, Some(false));
        h.provider.update_row(&selected.key, |row| row.pending = pending)?;
        assert_selected_reads_rejected(&h, &selected)?;
    }
    Ok(())
}

#[test]
fn hidden_provider_name_cannot_delegate_selected_bytes() -> io::Result<()> {
    let h = Harness::new("selection-hidden")?;
    for selected in [h.add_document("document.wav", false)?, h.add_media_store("media.wav")?] {
        h.provider.update_row(&selected.key, |row| row.display_name = "reverb-partial-hidden.wav".into())?;
        assert_selected_reads_rejected(&h, &selected)?;
    }
    Ok(())
}

#[test]
fn hidden_name_drift_during_same_open_read_discards_success() -> io::Result<()> {
    let h = Harness::new("selection-hidden-drift")?;
    let selected = h.add_document("visible.wav", false)?;
    let expected = h.provider.bytes(&selected.key)?;
    let before = h.provider.counts();
    let mut completed = false;
    let result = h.library.with_recording_file(&selected, true, |file| {
        let bytes = read_bytes(file)?;
        assert_eq!(bytes, expected);
        h.provider.update_row(&selected.key, |row| row.display_name = "reverb-partial-drift.wav".into())?;
        completed = true;
        Ok(bytes)
    });
    assert!(completed, "exercise final binding rejection after a successful consumer");
    assert!(result.is_err());
    let after = h.provider.counts();
    assert_eq!(after.open_read - before.open_read, 1);
    assert_eq!(after.terminals - before.terminals, 1);
    Ok(())
}

#[test]
fn successful_byte_consumers_still_return_reliable_terminal_failure() -> io::Result<()> {
    let h = Harness::new("selection-terminal-failure")?;
    let selected = h.add_document("terminal.wav", false)?;
    let expected = h.provider.bytes(&selected.key)?;
    for seekable in [false, true] {
        h.provider.fail_next_terminal(&selected.key, io::ErrorKind::BrokenPipe);
        let before = h.provider.counts();
        let mut completed = false;
        let result = h.library.with_recording_file(&selected, seekable, |file| {
            let bytes = read_bytes(file)?;
            assert_eq!(bytes, expected);
            completed = true;
            Ok(bytes)
        });
        assert!(completed);
        assert_eq!(result.unwrap_err().kind(), io::ErrorKind::BrokenPipe);
        let after = h.provider.counts();
        assert_eq!(after.open_read - before.open_read, 1);
        assert_eq!(after.terminals - before.terminals, 1);
    }
    h.provider.fail_next_terminal(&selected.key, io::ErrorKind::BrokenPipe);
    let before = h.provider.counts();
    let mut completed = false;
    let result = h.library.with_verified_read(&selected.key, &selected.identity, |file| {
        let bytes = read_bytes(file)?;
        assert_eq!(bytes, expected);
        completed = true;
        Ok(bytes)
    });
    assert!(completed);
    assert_eq!(result.unwrap_err().kind(), io::ErrorKind::BrokenPipe);
    let after = h.provider.counts();
    assert_eq!(after.open_read - before.open_read, 1);
    assert_eq!(after.terminals - before.terminals, 1);
    Ok(())
}

#[test]
fn resolver_rejects_terminal_name_drift_until_canonical_refresh() -> io::Result<()> {
    let h = Harness::new("selection-terminal-name")?;
    let selected = h.add_document("original.wav", false)?;
    let expected = h.provider.bytes(&selected.key)?;
    h.provider.rename_on_next_terminal(&selected.key, "renamed.wav");
    let before = h.provider.counts();
    assert!(h.library.resolve_selected(&selected.key, &selected.identity, &mut || Ok(())).is_err());
    let after = h.provider.counts();
    assert_eq!(after.open_read - before.open_read, 1);
    assert_eq!(after.terminals - before.terminals, 1);
    assert_eq!(h.provider.row(&selected.key)?.display_name, "renamed.wav");
    assert_eq!(h.catalog.rows(), vec![selected.clone()]);

    // A visible metadata-only rename is legal for ordinary data reads. Only
    // canonical resolution additionally promises the current catalog name.
    assert_eq!(h.library.with_recording_file(&selected, true, |file| read_bytes(file))?, expected);
    let fresh = h.select_provider(&selected.key)?;
    assert_eq!(fresh.display_name, "renamed.wav");
    assert_eq!(fresh.identity, selected.identity);
    assert_eq!(h.library.resolve_selected(&selected.key, &selected.identity, &mut || Ok(()))?, fresh);
    Ok(())
}
