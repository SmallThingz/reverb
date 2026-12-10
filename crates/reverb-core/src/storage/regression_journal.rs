//! Real journal persistence regressions; callbacks never reenter journal APIs.
//! Maps the durable reservation/commit fence from FileCopyCatalogCommitTest's
//! reservationRevisionChangeRejectsCatalogMutation and the callback-error portion
//! of cancelledSuspendingCommitReleasesMetadataMutexAndProvidersDoNotWaitForIt.
//! These synchronous tests do not claim coroutine/Android scheduling coverage.
//! Exact insert ownership and immutable Verified->Cataloged cases are Rust regressions.
use super::journal::{claim_name, file_key, CopyPhase, CopyPurpose, CopyReceipt, Deletion,
    JournalKind, OutputJournal, Proof};
use super::regression_support::{file_fingerprint, file_identity, mono_i16, pcm, write_wav, TestRoot};
use std::{cell::Cell, collections::BTreeSet, io, path::Path};

const TOKEN_A: &str = "00000000-0000-4000-8000-000000000001";
const TOKEN_B: &str = "00000000-0000-4000-8000-000000000002";

// Only the receipt shape is assembled here. Payloads, identities and digests
// come from shared real-file helpers; no alternate journal policy is modeled.
fn verified_receipt(directory: &Path, stem: &str, token: &str, purpose: CopyPurpose) -> io::Result<CopyReceipt> {
    let source_name = if purpose == CopyPurpose::ClaimRestore { claim_name(token) }
        else { format!("{stem}-source.wav") };
    let target_name = format!("{stem}-output.wav");
    let source_path = directory.join(&source_name);
    let target_path = directory.join(&target_name);
    let bytes = pcm(32);
    write_wav(&source_path, mono_i16(), &bytes)?;
    write_wav(&target_path, mono_i16(), &bytes)?;
    let proof = Proof { identity: file_identity(&source_path)?, digest: file_fingerprint(&source_path)? };
    assert_eq!(file_fingerprint(&target_path)?, proof.digest);
    let target_identity = file_identity(&target_path)?;
    let parent = super::chunks::path_string(directory)?;
    let receipt = CopyReceipt { token: token.into(), purpose,
        source: file_key(&parent, &source_name)?, target: file_key(&parent, &target_name)?,
        requested: target_name, proof, phase: CopyPhase::Verified,
        created_identity: target_identity.clone(), target_identity };
    assert_eq!(CopyReceipt::decode(&receipt.encode())?, receipt);
    Ok(receipt)
}

#[test]
fn insert_new_false_preserves_exact_deletion_and_copy_owners() -> io::Result<()> {
    let root = TestRoot::new("journal-insert-owner")?;
    let directory = root.directory("media")?;
    let copy = verified_receipt(&directory, "first", TOKEN_A, CopyPurpose::Staging)?;
    let deletion = Deletion { id: copy.source.id.clone(), key: Some(copy.source.clone()),
        proof: copy.proof.clone(), token: Some(TOKEN_B.into()), deleted: false, target: None }.encode()?;
    let journal = OutputJournal::open(root.path())?;
    for (kind, raw) in [(JournalKind::Deletion, deletion), (JournalKind::FileCopy, copy.encode())] {
        assert!(journal.insert_new(kind, raw.clone())?);
        let expected = BTreeSet::from([raw.clone()]);
        assert_eq!(journal.entries(kind)?, expected);
        // A second owner, including after reopen, cannot acquire an older exact
        // uncertain intent and therefore has no authority to retire it.
        let reopened = OutputJournal::open(root.path())?;
        assert!(!reopened.insert_new(kind, raw)?);
        assert_eq!(journal.entries(kind)?, expected);
        assert_eq!(OutputJournal::open(root.path())?.entries(kind)?, expected);
    }
    Ok(())
}

#[test]
fn replace_requires_the_exact_current_copy_raw() -> io::Result<()> {
    let root = TestRoot::new("journal-replace-cas")?;
    let directory = root.directory("media")?;
    let mut copy = verified_receipt(&directory, "first", TOKEN_A, CopyPurpose::Staging)?;
    let unrelated = verified_receipt(&directory, "second", TOKEN_B, CopyPurpose::Rename)?;
    let raw = copy.encode();
    let journal = OutputJournal::open(root.path())?;
    assert!(journal.insert_new(JournalKind::FileCopy, raw.clone())?);
    copy.phase = CopyPhase::Cataloged;
    let promoted = copy.encode();
    journal.replace(JournalKind::FileCopy, Some(&raw), Some(promoted.clone()))?;
    let expected = BTreeSet::from([promoted]);
    assert_eq!(OutputJournal::open(root.path())?.entries(JournalKind::FileCopy)?, expected);
    // The alternative has a distinct token, so a missing-prior check cannot be
    // accidentally masked by a later duplicate-token/duplicate-row rejection.
    assert!(journal.replace(JournalKind::FileCopy, Some(&raw), Some(unrelated.encode())).is_err());
    assert!(journal.replace(JournalKind::FileCopy, Some(&raw), None).is_err());
    assert_eq!(journal.entries(JournalKind::FileCopy)?, expected);
    assert_eq!(OutputJournal::open(root.path())?.entries(JournalKind::FileCopy)?, expected);
    Ok(())
}

#[test]
fn stale_full_snapshot_blocks_work_even_when_selected_raw_is_unchanged() -> io::Result<()> {
    let root = TestRoot::new("journal-stale-snapshot")?;
    let directory = root.directory("media")?;
    let mut copy = verified_receipt(&directory, "first", TOKEN_A, CopyPurpose::Staging)?;
    let unrelated = verified_receipt(&directory, "second", TOKEN_B, CopyPurpose::Rename)?;
    let raw = copy.encode();
    let other_raw = unrelated.encode();
    let journal = OutputJournal::open(root.path())?;
    assert!(journal.insert_new(JournalKind::FileCopy, raw.clone())?);
    let stale = journal.entries(JournalKind::FileCopy)?;
    assert!(journal.insert_new(JournalKind::FileCopy, other_raw.clone())?);
    let expected = BTreeSet::from([raw.clone(), other_raw]);
    copy.phase = CopyPhase::Cataloged;
    for transition in [None, Some((raw.as_str(), copy.encode()))] {
        let calls = Cell::new(0);
        let error = journal.commit_copy_snapshot(&stale, transition, || {
            calls.set(calls.get() + 1);
            Ok(())
        }).expect_err("a changed full snapshot must not admit work");
        assert_eq!(error.kind(), io::ErrorKind::Other);
        assert_eq!(calls.get(), 0);
        assert_eq!(journal.entries(JournalKind::FileCopy)?, expected);
    }
    assert_eq!(OutputJournal::open(root.path())?.entries(JournalKind::FileCopy)?, expected);
    Ok(())
}

#[test]
fn successful_commit_acknowledges_only_the_exact_verified_receipt() -> io::Result<()> {
    let root = TestRoot::new("journal-commit-ack")?;
    let directory = root.directory("media")?;
    let mut copy = verified_receipt(&directory, "first", TOKEN_A, CopyPurpose::Staging)?;
    let unrelated = verified_receipt(&directory, "second", TOKEN_B, CopyPurpose::Rename)?;
    let raw = copy.encode();
    let other_raw = unrelated.encode();
    let journal = OutputJournal::open(root.path())?;
    assert!(journal.insert_new(JournalKind::FileCopy, raw.clone())?);
    assert!(journal.insert_new(JournalKind::FileCopy, other_raw.clone())?);
    let snapshot = journal.entries(JournalKind::FileCopy)?;
    copy.phase = CopyPhase::Cataloged;
    let promoted = copy.encode();
    let calls = Cell::new(0);
    let value = journal.commit_copy_snapshot(&snapshot, Some((&raw, promoted.clone())), || {
        calls.set(calls.get() + 1);
        Ok(37u32)
    })?;
    assert_eq!(value, 37);
    assert_eq!(calls.get(), 1);
    let expected = BTreeSet::from([promoted, other_raw]);
    assert_eq!(journal.entries(JournalKind::FileCopy)?, expected);
    assert_eq!(OutputJournal::open(root.path())?.entries(JournalKind::FileCopy)?, expected);
    Ok(())
}

#[test]
fn fence_without_transition_runs_work_without_acknowledging() -> io::Result<()> {
    let root = TestRoot::new("journal-fence-only")?;
    let directory = root.directory("media")?;
    let copy = verified_receipt(&directory, "first", TOKEN_A, CopyPurpose::Staging)?;
    let journal = OutputJournal::open(root.path())?;
    assert!(journal.insert_new(JournalKind::FileCopy, copy.encode())?);
    let snapshot = journal.entries(JournalKind::FileCopy)?;
    let calls = Cell::new(0);
    let value = journal.with_copy_snapshot(&snapshot, || {
        calls.set(calls.get() + 1);
        Ok(19u32)
    })?;
    assert_eq!(value, 19);
    assert_eq!(calls.get(), 1);
    assert_eq!(OutputJournal::open(root.path())?.entries(JournalKind::FileCopy)?, snapshot);
    Ok(())
}

#[test]
fn failed_callback_preserves_primary_errno_and_verified_raw() -> io::Result<()> {
    let root = TestRoot::new("journal-callback-failure")?;
    let directory = root.directory("media")?;
    let mut copy = verified_receipt(&directory, "first", TOKEN_A, CopyPurpose::Staging)?;
    let raw = copy.encode();
    let journal = OutputJournal::open(root.path())?;
    assert!(journal.insert_new(JournalKind::FileCopy, raw.clone())?);
    let snapshot = journal.entries(JournalKind::FileCopy)?;
    copy.phase = CopyPhase::Cataloged;
    let calls = Cell::new(0);
    let error = journal.commit_copy_snapshot(&snapshot, Some((&raw, copy.encode())), || -> io::Result<()> {
        calls.set(calls.get() + 1);
        Err(io::Error::from_raw_os_error(libc::EACCES))
    }).expect_err("callback failure must not acknowledge the copy");
    assert_eq!(calls.get(), 1);
    assert_eq!(error.kind(), io::ErrorKind::PermissionDenied);
    assert_eq!(error.raw_os_error(), Some(libc::EACCES));
    assert_eq!(journal.entries(JournalKind::FileCopy)?, snapshot);
    assert_eq!(OutputJournal::open(root.path())?.entries(JournalKind::FileCopy)?, snapshot);
    Ok(())
}

#[test]
fn claim_restore_cannot_acquire_catalog_acknowledgment() -> io::Result<()> {
    let root = TestRoot::new("journal-claim-restore")?;
    let directory = root.directory("media")?;
    let mut copy = verified_receipt(&directory, "restored", TOKEN_A, CopyPurpose::ClaimRestore)?;
    let raw = copy.encode();
    let journal = OutputJournal::open(root.path())?;
    assert!(journal.insert_new(JournalKind::FileCopy, raw.clone())?);
    let snapshot = journal.entries(JournalKind::FileCopy)?;
    copy.phase = CopyPhase::Cataloged;
    let next = copy.encode();
    assert_eq!(CopyReceipt::decode(&next)?, copy);
    let calls = Cell::new(0);
    let error = journal.commit_copy_snapshot(&snapshot, Some((&raw, next)), || {
        calls.set(calls.get() + 1);
        Ok(())
    }).expect_err("ClaimRestore has no catalog-ack authority");
    assert_eq!(error.kind(), io::ErrorKind::InvalidData);
    assert_eq!(calls.get(), 0);
    assert_eq!(OutputJournal::open(root.path())?.entries(JournalKind::FileCopy)?, snapshot);
    Ok(())
}

#[test]
fn acknowledgment_rejects_otherwise_valid_changed_authority() -> io::Result<()> {
    let root = TestRoot::new("journal-authority-transition")?;
    let directory = root.directory("media")?;
    let copy = verified_receipt(&directory, "first", TOKEN_A, CopyPurpose::Staging)?;
    let other = verified_receipt(&directory, "second", TOKEN_B, CopyPurpose::Rename)?;
    let raw = copy.encode();
    let journal = OutputJournal::open(root.path())?;
    assert!(journal.insert_new(JournalKind::FileCopy, raw.clone())?);
    let snapshot = journal.entries(JournalKind::FileCopy)?;
    let mut promoted = copy;
    promoted.phase = CopyPhase::Cataloged;
    let mut candidates = Vec::new();
    let mut next = promoted.clone(); next.token = other.token.clone(); candidates.push(("token", next));
    let mut next = promoted.clone(); next.purpose = CopyPurpose::Rename; candidates.push(("purpose", next));
    let mut next = promoted.clone(); next.source = other.source.clone(); candidates.push(("source", next));
    let mut next = promoted.clone(); next.target = other.target.clone(); candidates.push(("target", next));
    let mut next = promoted.clone(); next.requested = "different.wav".into(); candidates.push(("requested", next));
    let mut next = promoted.clone(); next.proof.identity = other.proof.identity.clone(); candidates.push(("source identity", next));
    let mut next = promoted.clone(); next.proof.digest.byte_count += 1; candidates.push(("byte count", next));
    let mut next = promoted.clone(); next.proof.digest.sha256[0] ^= 1; candidates.push(("digest", next));
    let mut next = promoted;
    next.created_identity = other.created_identity;
    next.target_identity = other.target_identity;
    candidates.push(("created/target identities", next));
    for (label, next) in candidates {
        let encoded = next.encode();
        // Prove this exercises transition authority, not just malformed-wire rejection.
        assert_eq!(CopyReceipt::decode(&encoded)?, next, "{label}");
        let calls = Cell::new(0);
        let error = journal.commit_copy_snapshot(&snapshot, Some((&raw, encoded)), || {
            calls.set(calls.get() + 1);
            Ok(())
        }).expect_err(label);
        assert_eq!(error.kind(), io::ErrorKind::InvalidData, "{label}");
        assert_eq!(calls.get(), 0, "{label}");
        assert_eq!(journal.entries(JournalKind::FileCopy)?, snapshot, "{label}");
    }
    assert_eq!(OutputJournal::open(root.path())?.entries(JournalKind::FileCopy)?, snapshot);
    Ok(())
}
