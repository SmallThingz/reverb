//! Exact cleanup/recovery authority; explicit provider deletes never physically replay.
use super::*;
use super::super::filesystem::{close_file, finish, hash_file, EntryKind};
use super::super::wire::uuid_valid;

#[derive(Clone, Copy, Eq, PartialEq)]
enum CleanupMatch { Exact, Replaced, Unproven }

// Native name selection truncates the basename to keep a suffixed candidate
// within MAX_NAME. Only that exact existing writer spelling is admitted here.
fn native_recovery_name(original: &str, observed: &str) -> bool {
    if original == observed { return true; }
    let Some((base, ext)) = original.rsplit_once('.') else { return false; };
    let Some((stem, observed_ext)) = observed.rsplit_once('.') else { return false; };
    if observed_ext != ext { return false; }
    let Some((_, number)) = stem.rsplit_once(" (") else { return false; };
    let Some(number) = number.strip_suffix(')') else { return false; };
    let Ok(index) = number.parse::<i32>() else { return false; };
    index >= 2 && index.to_string() == number && generated_name(if base.is_empty() { "Recording" } else { base },
        &format!(" ({index}).{ext}")) == observed
}

fn cleanup_match(record: &Cleanup, current: &Proof) -> CleanupMatch {
    if record.proof.digest != current.digest { return CleanupMatch::Replaced; }
    if record.proof.identity.trim().is_empty() || current.identity.trim().is_empty() {
        return CleanupMatch::Unproven;
    }
    // A native observation cannot upgrade a legacy path-scoped NIO identity.
    if record.key.storage == StorageType::File && !record.claim_capable { return CleanupMatch::Unproven; }
    if record.key.storage == StorageType::MediaStore &&
        media_store_revision_source_changed(&record.proof.identity, &current.identity) != Some(false)
    { return CleanupMatch::Unproven; }
    if record.proof.agrees(&record.key, current) { CleanupMatch::Exact } else { CleanupMatch::Replaced }
}

impl Library {
    fn recovery_owner(&self, id: &str) -> io::Result<Option<MutationPermit>> {
        match self.begin(id) {
            Ok(owner) => Ok(Some(owner)),
            Err(error) if error.kind() == io::ErrorKind::WouldBlock => Ok(None),
            Err(error) => Err(error),
        }
    }

    /// Only an independently confirmed absence can retire durable authority.
    fn recovery_absent(&self, key: &AssetKey) -> io::Result<bool> {
        if key.storage == StorageType::File {
            let (dir, name) = self.media.local(key)?;
            if dir.probe_kind(name)? != EntryKind::Missing { return Ok(false); }
            dir.sync()?;
            return Ok(dir.probe_kind(name)? == EntryKind::Missing);
        }
        Ok(matches!(self.media.state(key)?, Observation::Missing))
    }

    fn claim_copy(&self, claim: &AssetKey) -> io::Result<Option<(String, CopyReceipt)>> {
        let mut found = None;
        for raw in self.journal.entries(JournalKind::FileCopy)? {
            let copy = CopyReceipt::decode(&raw)?;
            if copy.source != *claim { continue; }
            if copy.purpose != CopyPurpose::ClaimRestore || found.is_some() {
                return Err(changed("conflicting deletion-claim restoration ownership"));
            }
            found = Some((raw, copy));
        }
        Ok(found)
    }

    /// This receipt owns an already-held claim, including zero/non-audio bytes.
    /// Never acquire another claim or recursively restore on an authority failure.
    fn finish_claim_copy(&self, copy: &CopyReceipt, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        if copy.purpose != CopyPurpose::ClaimRestore || copy.phase < CopyPhase::Verified ||
            self.claim_copy(&copy.source)?.as_ref().map(|(_, r)| r) != Some(copy)
        { return Err(changed("claim restoration receipt changed")); }
        if hidden(self.media.local(&copy.target)?.1) { return Err(changed("claim restoration target is not public")); }
        let verify_target = |check: &mut dyn FnMut() -> io::Result<()>| -> io::Result<()> {
            let current = observe_proof(&self.media, &copy.target, Some(&copy.target_identity), check)?;
            if !copy.target_proof().agrees(&copy.target, &current) {
                return Err(changed("restored target changed; hidden claim remains preserved"));
            }
            Ok(())
        };
        verify_target(check)?;
        let (dir, name) = self.media.local(&copy.source)?;
        match dir.probe_kind(name)? {
            EntryKind::Missing => (),
            EntryKind::Other => return Err(changed("restored claim is no longer regular")),
            EntryKind::Regular(_) => {
                let file = dir.open_file(name, libc::O_RDONLY)?;
                let retired = (|| {
                    let stamp = dir.bound(name, &file)?;
                    let (byte_count, sha256) = hash_file(&file, check)?;
                    let current = Proof { identity: stamp.identity(), digest: audio::AudioFingerprint { byte_count, sha256 } };
                    if !copy.proof.agrees(&copy.source, &current) || dir.bound(name, &file)? != stamp {
                        return Err(changed("existing restoration claim changed; no recursive restore"));
                    }
                    dir.sync()?;
                    verify_target(check)?;
                    check()?;
                    if dir.bound(name, &file)? != stamp { return Err(changed("claim changed before retirement")); }
                    dir.unlink(name, stamp)
                })();
                finish(retired, close_file(file))?;
            }
        }
        if !self.recovery_absent(&copy.source)? { return Err(changed("restored claim absence is not durable")); }
        verify_target(check)?;
        self.journal.replace(JournalKind::FileCopy, Some(&copy.encode()), None)
    }

    pub(super) fn finish_file_claim(&self, deletion: &Deletion, live: bool, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteOutcome> {
        let key = deletion.key.as_ref().filter(|key| key.storage == StorageType::File).ok_or_else(|| invalid("no FILE claim authority"))?;
        let (dir, leaf) = self.media.local(key)?;
        let token = deletion.token.as_deref().ok_or_else(|| invalid("missing FILE claim token"))?;
        let name = claim_name(token);
        let claim = file_key(&key.directory_id, &name)?;
        if let Some((target, _)) = &deletion.target {
            if !valid_key(target, &self.media.roots) { return Err(invalid("unmanaged move target")); }
        }
        // Restoration already started wins even if native no-replace now works,
        // or its claim was retired just before process loss.
        if let Some((raw, copy)) = self.claim_copy(&claim)? {
            if let Some(copy) = recover_copy(&self.media, &self.journal, &raw, copy, check)? {
                self.finish_claim_copy(&copy, check)?;
            } else {
                let proof = observe_proof(&self.media, &claim, None, check)?;
                self.restore_claim(&claim, key, &proof, check)?;
            }
            self.check_move_target(deletion, check)?;
            return Ok(DeleteOutcome::Preserved);
        }
        if dir.probe(&name)?.is_none() {
            if self.recovery_absent(key)? && self.recovery_absent(&claim)? {
                self.check_move_target(deletion, check)?;
                return Ok(DeleteOutcome::Deleted);
            }
            if !live { return Ok(DeleteOutcome::Preserved); }
            if stat_identity(&deletion.proof.identity).is_none() { return Ok(DeleteOutcome::Preserved); }
            let file = dir.open_file(leaf, libc::O_RDONLY)?;
            let acquired = (|| {
                let stamp = dir.bound(leaf, &file)?;
                let (byte_count, sha256) = hash_file(&file, check)?;
                let proof = Proof { identity: stamp.identity(), digest: audio::AudioFingerprint { byte_count, sha256 } };
                if !deletion.proof.agrees(key, &proof) { return Err(changed("source changed before claim acquisition")); }
                self.check_move_target(deletion, check)?;
                check()?;
                if dir.bound(leaf, &file)? != stamp { return Err(changed("source changed at claim boundary")); }
                // Deterministic cleanup tokens are not an exclusive random namespace.
                // An unsupported primitive must not overwrite an older held claim.
                dir.move_to(leaf, &dir, &name, false)?;
                dir.sync()?;
                if !dir.bound(&name, &file)?.same_object(stamp) { return Err(changed("claimed source changed")); }
                Ok(())
            })();
            finish(acquired, close_file(file))?;
        }
        let file = dir.open_file(&name, libc::O_RDONLY)?;
        let result = (|| {
            let stamp = dir.bound(&name, &file)?;
            let (byte_count, sha256) = hash_file(&file, check)?;
            let observed = Proof { identity: stamp.identity(), digest: audio::AudioFingerprint { byte_count, sha256 } };
            if dir.bound(&name, &file)? != stamp { return Err(changed("held claim changed during fingerprint")); }
            if !same_object(StorageType::File, &observed.identity, &deletion.proof.identity) || observed.digest != deletion.proof.digest {
                let target = self.check_move_target(deletion, check).map(|()| DeleteOutcome::Preserved);
                return finish(target, self.restore_claim(&claim, key, &observed, check));
            }
            if let Err(primary) = self.check_move_target(deletion, check) {
                return finish(Err(primary), self.restore_claim(&claim, key, &observed, check));
            }
            dir.sync()?;
            if let Err(primary) = self.check_move_target(deletion, check) {
                return finish(Err(primary), self.restore_claim(&claim, key, &observed, check));
            }
            check()?;
            if dir.bound(&name, &file)? != stamp { return Err(changed("held claim changed before unlink")); }
            dir.unlink(&name, stamp)?;
            if !self.recovery_absent(&claim)? { return Err(changed("claim absence is not durable")); }
            self.check_move_target(deletion, check)?;
            Ok(DeleteOutcome::Deleted)
        })();
        finish(result, close_file(file))
    }
    pub(super) fn restore_claim(&self, claim: &AssetKey, original: &AssetKey, proof: &Proof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        let (dir, leaf) = self.media.local(claim)?;
        let (_, old) = self.media.local(original)?;
        if claim.directory_id != original.directory_id || !is_deletion_claim(leaf) || claim == original {
            return Err(invalid("invalid deletion-claim restoration scope"));
        }
        if let Some((raw, copy)) = self.claim_copy(claim)? {
            if !copy.proof.agrees(claim, proof) { return Err(changed("held claim differs from its restoration receipt")); }
            if let Some(copy) = recover_copy(&self.media, &self.journal, &raw, copy, check)? {
                return self.finish_claim_copy(&copy, check);
            }
        }
        let requested = if supported(old) && !hidden(old) { old.to_owned() } else { "Recovered recording.wav".to_owned() };
        let chosen = self.candidate_name(original, &requested, None)?;
        let key = file_key(&original.directory_id, &chosen)?;
        let held = dir.open_file(leaf, libc::O_RDONLY)?;
        let restored = (|| {
            let prior = dir.bound(leaf, &held)?;
            let (byte_count, sha256) = hash_file(&held, check)?;
            if !prior.matches(&proof.identity) || proof.digest != (audio::AudioFingerprint { byte_count, sha256 }) ||
                dir.bound(leaf, &held)? != prior
            { return Err(changed("claim changed before restoration")); }
            check()?;
            match dir.move_to(leaf, &dir, &chosen, false) {
            Err(e) if unsupported_move(&e) => {
                let copy = copy_for_publication(&self.media, &self.journal, claim, &key, &requested, proof,
                    CopyPurpose::ClaimRestore, check)?;
                self.finish_claim_copy(&copy, check)
            }
            Err(e) => Err(e),
            Ok(()) => {
                dir.sync()?;
                let after = dir.bound(&chosen, &held)?;
                let (byte_count, sha256) = hash_file(&held, check)?;
                if !after.same_object(prior) || proof.digest != (audio::AudioFingerprint { byte_count, sha256 }) ||
                    dir.bound(&chosen, &held)? != after || !self.recovery_absent(claim)?
                {
                    return Err(changed("claim restoration changed"));
                }
                Ok(())
            }
            }
        })();
        finish(restored, close_file(held))
    }
    fn revoke_staging_proof(&self, key: &AssetKey, proof: &Proof) -> io::Result<()> {
        for raw in self.journal.entries(JournalKind::VerifiedStaging)? {
            let Ok(marker) = Staging::decode(&raw) else { continue; };
            if marker.key == *key && marker.proof.agrees(key, proof) {
                self.journal.replace(JournalKind::VerifiedStaging, Some(&raw), None)?;
            }
        }
        Ok(())
    }

    fn recovery_suppressed(&self, key: &AssetKey) -> io::Result<bool> {
        for kind in [JournalKind::Deletion, JournalKind::OutputCleanup] {
            if self.journal.entries(kind)?.iter().any(|raw| suppressed_id(kind, raw).as_deref() == Some(key.id.as_str())) {
                return Ok(true);
            }
        }
        Ok(false)
    }

    fn retire_replaced_cleanup(&self, record: &Cleanup, raw: &str, current: &Proof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        if record.key.storage == StorageType::File { self.media.local(&record.key)?.0.sync()?; }
        let final_proof = observe_proof(&self.media, &record.key, Some(&current.identity), check)?;
        if !current.agrees(&record.key, &final_proof) || cleanup_match(record, &final_proof) != CleanupMatch::Replaced {
            return Err(changed("cleanup replacement changed at retirement barrier"));
        }
        self.journal.replace(JournalKind::OutputCleanup, Some(raw), None)
    }

    /// Cleanup journals, unlike explicit user deletion replay, already own failed
    /// output retirement. Legacy/NIO records may find claims but never acquire one.
    fn replay_cleanup(&self, record: &Cleanup, raw: &str, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        if !valid_key(&record.key, &self.media.roots) { return Err(invalid("cleanup outside managed storage")); }
        let mut replayed_claim = false;
        if record.key.storage == StorageType::File && !record.proof.identity.trim().is_empty() {
            let (dir, _) = self.media.local(&record.key)?;
            let mut claimed = None;
            for token in record.claim_tokens() {
                match dir.probe_kind(&claim_name(&token))? {
                    EntryKind::Missing => (),
                    EntryKind::Other => return Err(changed("cleanup claim is not safely observable")),
                    EntryKind::Regular(_) => {
                        if claimed.is_some() { return Err(changed("conflicting code/name cleanup claims")); }
                        claimed = Some(token);
                    }
                }
            }
            if let Some(token) = claimed {
                let intent = Deletion { id: record.key.id.clone(), key: Some(record.key.clone()), proof: record.proof.clone(),
                    token: Some(token), deleted: false, target: None };
                self.revoke_staging_proof(&record.key, &record.proof)?;
                self.finish_file_claim(&intent, false, check)?;
                replayed_claim = true;
            }
        }
        if self.recovery_absent(&record.key)? {
            self.revoke_staging_proof(&record.key, &record.proof)?;
            return self.journal.replace(JournalKind::OutputCleanup, Some(raw), None);
        }
        if !matches!(self.media.state(&record.key)?, Observation::Present(())) { return Ok(()); }
        let current = observe_proof(&self.media, &record.key, None, check)?;
        match cleanup_match(record, &current) {
            CleanupMatch::Unproven => return Ok(()),
            CleanupMatch::Replaced => return self.retire_replaced_cleanup(record, raw, &current, check),
            CleanupMatch::Exact => (),
        }
        if replayed_claim { return Ok(()); }
        self.revoke_staging_proof(&record.key, &record.proof)?;
        if record.key.storage == StorageType::File {
            if !record.claim_capable { return Ok(()); }
            let intent = Deletion { id: record.key.id.clone(), key: Some(record.key.clone()), proof: record.proof.clone(),
                token: record.claim_tokens().into_iter().next(), deleted: false, target: None };
            self.finish_file_claim(&intent, true, check)?;
        } else {
            let row = self.media.require_row(&record.key)?;
            if record.key.storage == StorageType::MediaStore && row.size.is_none() { return Ok(()); }
            let current = observe_proof(&self.media, &record.key, Some(&record.proof.identity), check)?;
            if !record.proof.agrees(&record.key, &current) || self.media.require_row(&record.key)? != row {
                return Err(changed("cleanup provider changed before delete"));
            }
            check()?;
            // No consent/UI flow is started by cleanup. A submitted/uncertain call
            // still requires positive absence; rejection keeps the exact receipt.
            let called = self.media.provider.delete(&record.key, &row);
            if matches!(&called, Ok(ProviderDelete::ConsentRequired(_)) | Ok(ProviderDelete::Rejected(_))) { return Ok(()); }
            if let Err(primary) = called {
                match self.recovery_absent(&record.key) {
                    Ok(true) => (),
                    Ok(false) => return Err(primary),
                    Err(observation) => return finish(Err(primary), Err(observation)),
                }
            }
        }
        if self.recovery_absent(&record.key)? {
            return self.journal.replace(JournalKind::OutputCleanup, Some(raw), None);
        }
        let current = observe_proof(&self.media, &record.key, None, check)?;
        if cleanup_match(record, &current) == CleanupMatch::Replaced {
            self.retire_replaced_cleanup(record, raw, &current, check)?;
        }
        Ok(())
    }

    /// Exact pre-publication rejection cleanup. No source mutation or UI; the
    /// caller retains its stage permit and must not already hold namespace.
    pub(in crate::storage) fn discard_verified_staging(&self, target: &Target, proof: &Proof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        if !target.staging || !hidden(&target.staging_name) || proof.identity.trim().is_empty() ||
            !valid_key(&target.key, &self.media.roots)
        { return Err(invalid("discard requires exact verified staging ownership")); }
        decode_stage_name(&target.staging_name, Some(&target.final_name))?;
        let observed: Vec<_> = self.journal.entries(JournalKind::OutputCleanup)?.into_iter()
            .filter(|raw| suppressed_id(JournalKind::OutputCleanup, raw).as_deref() == Some(target.key.id.as_str())).collect();
        if self.recovery_absent(&target.key)? {
            self.revoke_staging_proof(&target.key, proof)?;
            for raw in observed { self.journal.replace(JournalKind::OutputCleanup, Some(&raw), None)?; }
            if !self.recovery_absent(&target.key)? { return Err(changed("staging path reused during cleanup retirement")); }
            return Ok(());
        }
        let read = self.media.read(&target.key, Some(&proof.identity), false)?;
        let admitted = if read.name() != target.staging_name { Err(changed("discard target left its staging slot")) } else { Ok(()) };
        read.finish_result(admitted)?;
        let current = observe_proof(&self.media, &target.key, Some(&proof.identity), check)?;
        if !proof.agrees(&target.key, &current) { return Err(changed("discard staging bytes changed")); }
        let record = Cleanup { key: target.key.clone(), proof: proof.clone(),
            claim_capable: target.key.storage == StorageType::File && stat_identity(&proof.identity).is_some() };
        let raw = record.encode();
        self.journal.replace(JournalKind::OutputCleanup, None, Some(raw.clone()))?;
        self.revoke_staging_proof(&target.key, proof)?;
        self.replay_cleanup(&record, &raw, check)?;
        if !self.recovery_absent(&target.key)? { return Err(changed("verified staging cleanup remains pending")); }
        self.revoke_staging_proof(&target.key, proof)?;
        // Other same-ID records can still own different hidden claims. A present
        // object's cleanup retires only its exact entry, never that snapshot.
        if !self.recovery_absent(&target.key)? { return Err(changed("staging path reused during cleanup retirement")); }
        Ok(())
    }

    /// No payload proof means preservation, never deletion. The caller archives
    /// this manifest before requeueing a different exclusively created slot.
    pub(in crate::storage) fn preserve_interrupted_staging(&self, target: &Target, destination: &Destination) -> io::Result<()> {
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        self.validate_destination(destination)?;
        let kind = target.staging_name.strip_prefix(STAGING_PREFIX).and_then(|s| s.split_once("__")).map(|p| p.0);
        if !target.staging || !matches!(kind, Some("3" | "copy")) || !basename(&target.staging_name) ||
            target.key.storage != destination.storage || target.key.directory_id != destination.directory_id ||
            !valid_key(&target.key, &self.media.roots)
        { return Err(invalid("interrupted write has no admitted copy-staging slot")); }
        decode_stage_name(&target.staging_name, Some(&target.final_name))?;
        if target.key.storage == StorageType::File && self.media.local(&target.key)?.1 != target.staging_name {
            return Err(changed("interrupted FILE no longer names its staging slot"));
        }
        if self.recovery_absent(&target.key)? { return Ok(()); }
        let creation = (!target.staging_identity.trim().is_empty()).then_some(target.staging_identity.as_str());
        if creation.is_none() && target.key.storage != StorageType::MediaStore {
            return Err(changed("interrupted staging has no creation identity"));
        }
        // Preserve native document identity across later metadata hydration.
        // A blank MediaStore creation receipt can only preserve/archive a stable
        // pending slot whose current identity is available; no proof is returned
        // and no cleanup/publication authority is installed or upgraded.
        let read = self.media.read_preferred(&target.key, None, creation, false)?;
        let provider_row = read.provider_row().cloned();
        let preserved = (|| {
            if read.name() != target.staging_name || read.identity().trim().is_empty() ||
                creation.is_some_and(|identity| !same_object(target.key.storage, identity, read.identity())) ||
                (target.key.storage == StorageType::MediaStore && read.pending() != Some(true))
            { return Err(changed("interrupted staging creation identity or slot changed")); }
            if target.key.storage == StorageType::Document {
                let children = self.media.provider.list(StorageType::Document, &target.key.directory_id)?;
                let mut matching = children.iter().filter(|row| row.id == target.key.id);
                let row = matching.next().ok_or_else(|| changed("interrupted staging is not a direct tree child"))?;
                if matching.next().is_some() || !row_valid(&target.key, row) || row.display_name != target.staging_name ||
                    read.provider_row() != Some(row)
                { return Err(changed("interrupted staging tree membership changed")); }
            }
            Ok(())
        })();
        read.finish_result(preserved)?;
        if let Some(row) = provider_row {
            if self.media.require_row(&target.key)? != row {
                return Err(changed("interrupted staging row changed at preservation boundary"));
            }
        }
        Ok(())
    }

    fn completed_save_current(&self, row: &Recording, proof: &Proof, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        if self.suppressed()?.contains(&row.key.id) { return Err(changed("published save remains suppressed")); }
        let (identity, digest, name, pending) = self.media.fingerprint_publication_observed(&row.key, Some(&proof.identity), check)?;
        if !proof.agrees(&row.key, &Proof { identity, digest }) || !identity_matches(row.key.storage, &row.identity, &proof.identity) ||
            row.size_bytes != proof.digest.byte_count || row.display_name != name || hidden(&name) || !supported(&name) ||
            (row.key.storage == StorageType::MediaStore && pending != Some(false))
        { return Err(changed("published save completion receipt changed")); }
        if self.suppressed()?.contains(&row.key.id) { return Err(changed("published save suppression changed")); }
        Ok(())
    }

    pub(in crate::storage) fn finish_save_markers(&self, job: &str, row: &Recording, proof: &Proof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        if !uuid_valid(job) || proof.digest.byte_count == 0 { return Err(invalid("invalid completed save owner")); }
        self.completed_save_current(row, proof, check)?;
        let mut owned = Vec::new();
        for raw in self.journal.entries(JournalKind::VerifiedStaging)? {
            match Staging::decode(&raw) {
                Ok(marker) if marker.job.as_deref() == Some(job) => {
                    if marker.key.storage != row.key.storage || marker.proof.digest != proof.digest {
                        return Err(changed("save job has conflicting staging receipts"));
                    }
                    owned.push(raw);
                }
                Err(_) => {
                    let fields: Vec<_> = raw.split('|').collect();
                    if fields.first() == Some(&"v4") && fields.get(8).and_then(|s| unb64(s).ok()).as_deref() == Some(job) {
                        return Err(changed("save job has a torn staging receipt"));
                    }
                }
                _ => (),
            }
        }
        for raw in owned {
            self.completed_save_current(row, proof, check)?;
            self.journal.replace(JournalKind::VerifiedStaging, Some(&raw), None)?;
        }
        self.completed_save_current(row, proof, check)
    }

    fn owned_claim_paths(&self) -> io::Result<HashSet<String>> {
        let mut owned = HashSet::new();
        for raw in self.journal.entries(JournalKind::Deletion)? {
            let Ok(intent) = Deletion::decode(&raw) else { continue; };
            if let (Some(key), Some(token)) = (intent.key, intent.token) {
                if key.storage == StorageType::File && valid_key(&key, &self.media.roots) {
                    owned.insert(file_key(&key.directory_id, &claim_name(&token))?.id);
                }
            }
        }
        for raw in self.journal.entries(JournalKind::OutputCleanup)? {
            let Ok(record) = Cleanup::decode(&raw) else { continue; };
            if record.key.storage == StorageType::File && !record.proof.identity.trim().is_empty() && valid_key(&record.key, &self.media.roots) {
                for token in record.claim_tokens() { owned.insert(file_key(&record.key.directory_id, &claim_name(&token))?.id); }
            }
        }
        for raw in self.journal.entries(JournalKind::FileCopy)? {
            let copy = CopyReceipt::decode(&raw)?;
            if copy.purpose == CopyPurpose::ClaimRestore { owned.insert(copy.source.id); }
        }
        Ok(owned)
    }

    fn preserve_torn_claims(&self, raw: &str, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        let fields: Vec<_> = raw.split('|').collect();
        // Recovering an ID is suppression, not authority to scan arbitrary roots.
        if fields.len() < 6 || !matches!((fields[0], fields[5]), ("v2", "FILE") | ("v3" | "v4" | "v6", "1")) {
            return Ok(());
        }
        let id = unb64(fields[1])?;
        let key = storage_key(StorageType::File, id)?;
        let Some(_owner) = self.recovery_owner(&key.id)? else { return Ok(()); };
        let (dir, _) = self.media.local(&key)?;
        let recovery = file_key(&key.directory_id, "Recovered recording.wav")?;
        for name in dir.names()? {
            let Some(name) = name.to_str().filter(|name| is_deletion_claim(name)) else { continue; };
            let claim = file_key(&key.directory_id, name)?;
            if self.owned_claim_paths()?.contains(&claim.id) { continue; }
            let _claim_owner = self.begin(&claim.id)?;
            match dir.probe_kind(name)? {
                EntryKind::Missing => continue,
                EntryKind::Other => return Err(changed("orphan claim is not a regular file")),
                EntryKind::Regular(_) => (),
            }
            let proof = observe_proof(&self.media, &claim, None, check)?;
            self.restore_claim(&claim, &recovery, &proof, check)?;
        }
        dir.sync()?;
        // An incomplete scan/restore never drops the torn suppression record.
        for name in dir.names()? {
            let Some(name) = name.to_str().filter(|name| is_deletion_claim(name)) else { continue; };
            let claim = file_key(&key.directory_id, name)?;
            if !self.owned_claim_paths()?.contains(&claim.id) { return Err(changed("unowned hidden claim remains")); }
        }
        self.journal.replace(JournalKind::Deletion, Some(raw), None)
    }

    fn recovery_observation(&self, key: &AssetKey, expected: Option<&str>, check: &mut dyn FnMut() -> io::Result<()>)
        -> io::Result<(String, Option<bool>, Proof, MediaLayout)>
    {
        let mut read = self.media.read_publication(key, expected, false)?;
        let observed = (|| {
            read.ensure_seekable_checked(check)?;
            let layout = inspect(&mut read.file, check)?;
            read.file.seek(SeekFrom::Start(0))?;
            let (byte_count, sha256) = if key.storage == StorageType::File { hash_file(&read.file, check)? }
                else { copy_blocked(&mut read.file, None, check)? };
            if read.provider_row().is_some_and(|row| row.size.is_some_and(|size| size != byte_count)) {
                return Err(changed("recovered payload differs from its bound provider row"));
            }
            Ok((read.name().to_owned(), read.pending(), Proof { identity: read.identity().to_owned(),
                digest: audio::AudioFingerprint { byte_count, sha256 } }, layout))
        })();
        read.finish_result(observed)
    }

    fn job_owns_staging(&self, key: &AssetKey) -> io::Result<bool> {
        for raw in self.journal.entries(JournalKind::VerifiedStaging)? {
            if moving::move_receipt_owns_staging(&raw, key) { return Ok(true); }
            if let Ok(marker) = Staging::decode(&raw) {
                if marker.key == *key && marker.job.is_some() { return Ok(true); }
            } else {
                let fields: Vec<_> = raw.split('|').collect();
                if fields.first() == Some(&"v4") && fields.get(2).and_then(|s| unb64(s).ok()).as_deref() == Some(key.id.as_str()) {
                    return Ok(true); // A torn job marker cannot become scanner authority.
                }
            }
        }
        Ok(false)
    }

    fn staging_copy(&self, marker: &Staging) -> io::Result<Option<(String, CopyReceipt)>> {
        let mut found = None;
        for raw in self.journal.entries(JournalKind::FileCopy)? {
            let copy = CopyReceipt::decode(&raw)?;
            if copy.source != marker.key { continue; }
            if found.is_some() || copy.purpose != CopyPurpose::Staging || !copy.proof.agrees(&marker.key, &marker.proof)
            { return Err(changed("staging has conflicting FILE publication ownership")); }
            found = Some((raw, copy));
        }
        Ok(found)
    }

    fn catalog_recovered(&self, key: &AssetKey, proof: &Proof, requested: &str, source_owner: &AssetKey,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        let _target_owner = if key == source_owner { None } else { Some(self.begin(&key.id)?) };
        if self.recovery_suppressed(key)? { return Err(changed("recovered output remains suppressed")); }
        let (name, pending, current, layout) = self.recovery_observation(key, Some(&proof.identity), check)?;
        let name_matches = if key.storage == StorageType::File { native_recovery_name(requested, &name) }
            else { name_continuity(requested, &name) };
        if !proof.agrees(key, &current) || hidden(&name) || !supported(&name) || !name_matches ||
            (key.storage == StorageType::MediaStore && pending != Some(false))
        { return Err(changed("recovered publication name, bytes or pending state changed")); }
        let target = Target { key: key.clone(), final_name: name.clone(), mime: layout.container.mime_type().into(),
            started: parse_recording_time(&name).unwrap_or_else(now_ms), staging: false, staging_name: String::new(),
            staging_identity: String::new(), published_identity: current.identity.clone() };
        let row = self.recording_for(&target, &current, layout);
        if self.recovery_suppressed(key)? { return Err(changed("recovered output acquired suppression")); }
        let registered = self.register_strict(&row, &[])?;
        // Recovery acknowledges durability only. It never calls finish_copies,
        // which may initiate an ordinary source deletion in a live operation.
        self.acknowledge_copies(&row, registered)
    }

    fn recover_staging(&self, marker: &Staging, raw: &str, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        if !valid_key(&marker.key, &self.media.roots) { return Err(invalid("unmanaged staging recovery")); }
        if self.job_owns_staging(&marker.key)? { return Ok(()); }
        if self.recovery_suppressed(&marker.key)? {
            // Unsafe provider renames revoke only the matching verified bytes.
            // Every other same-ID marker remains append-only; all stay blocked
            // while any deletion/cleanup suppression is still present.
            for cleanup in self.journal.entries(JournalKind::OutputCleanup)? {
                let Ok(cleanup) = Cleanup::decode(&cleanup) else { continue; };
                if cleanup.key == marker.key && cleanup.proof.digest == marker.proof.digest &&
                    (cleanup.proof.identity.is_empty() || cleanup.proof.agrees(&marker.key, &marker.proof))
                { self.journal.replace(JournalKind::VerifiedStaging, Some(raw), None)?; break; }
            }
            return Ok(());
        }
        if marker.key.storage == StorageType::File {
            if let Some((copy_raw, copy)) = self.staging_copy(marker)? {
                // Resolve the existing exact target/requested BEFORE name choice
                // or a native move, including after the mount gains rename support.
                if let Some(copy) = recover_copy(&self.media, &self.journal, &copy_raw, copy, check)? {
                    self.catalog_recovered(&copy.target, &copy.target_proof(), &copy.requested, &marker.key, check)?;
                    return self.journal.replace(JournalKind::VerifiedStaging, Some(raw), None);
                }
            }
        }
        match self.media.state(&marker.key)? {
            Observation::Unavailable => return Err(changed("verified staging unavailable")),
            Observation::Missing if marker.key.storage == StorageType::File => {
                let (dir, leaf) = self.media.local(&marker.key)?;
                let original = decode_stage_name(leaf, marker.final_name.as_deref())?;
                if !self.recovery_absent(&marker.key)? { return Err(changed("native staging disappearance is not durable")); }
                let mut found = None;
                for name in dir.names()? {
                    let Some(name) = name.to_str().filter(|name| native_recovery_name(&original, name) && !hidden(name)) else { continue; };
                    let EntryKind::Regular(stamp) = dir.probe_kind(name)? else { continue; };
                    if !same_object(StorageType::File, &marker.proof.identity, &stamp.identity()) { continue; }
                    let key = file_key(&marker.key.directory_id, name)?;
                    let proof = observe_proof(&self.media, &key, Some(&stamp.identity()), check)?;
                    if proof.digest != marker.proof.digest { return Err(changed("native publication object changed bytes")); }
                    if found.is_some() { return Err(changed("native publication has ambiguous hard-link candidates")); }
                    found = Some((key, proof));
                }
                let (key, proof) = found.ok_or_else(|| changed("missing staging has no same-object published result"))?;
                dir.sync()?;
                if !self.recovery_absent(&marker.key)? { return Err(changed("staging source reappeared during recovery")); }
                self.catalog_recovered(&key, &proof, &original, &marker.key, check)?;
            }
            Observation::Missing => return Err(changed("provider staging URI is missing without publication ownership")),
            Observation::Present(()) => {
                // A completed same-URI publication changes name and revision.
                // Inspect fresh, then bind full bytes + same object + ORIGINAL
                // requested-name continuity, all from this one nonpending read.
                let (name, pending, current, _) = self.recovery_observation(&marker.key, None, check)?;
                if hidden(&name) {
                    let original = decode_stage_name(&name, marker.final_name.as_deref())?;
                    if !marker.proof.agrees(&marker.key, &current) { return Err(changed("verified hidden staging changed")); }
                    let candidate = self.candidate_name(&marker.key, &original, None)?;
                    let (key, name, proof) = self.rename_bytes(&marker.key, &candidate, &current, true, check)?;
                    self.catalog_recovered(&key, &proof, &name, &marker.key, check)?;
                } else {
                    let original = marker.final_name.as_deref().ok_or_else(|| changed("public staging result lacks original name proof"))?;
                    if current.digest != marker.proof.digest || !same_object(marker.key.storage, &marker.proof.identity, &current.identity) ||
                        !name_continuity(original, &name) || (marker.key.storage == StorageType::MediaStore && pending != Some(false))
                    { return Err(changed("same-URI publication postcondition is unproven")); }
                    self.catalog_recovered(&marker.key, &current, original, &marker.key, check)?;
                }
            }
        }
        self.journal.replace(JournalKind::VerifiedStaging, Some(raw), None)
    }

    /// Replays only durable cleanup authority. Provider user-deletes never replay
    /// their physical call; a durable FILE claim may finish, or be restored.
    pub fn recover_journals(&self, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Vec<(String, io::Error)>> {
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        self.recover_journals_locked(check)
    }
    pub(super) fn recover_journals_locked(&self, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Vec<(String, io::Error)>> {
        let mut failures = Vec::new();
        for raw in self.journal.entries(JournalKind::Deletion)? {
            check()?;
            let intent = match Deletion::decode(&raw) {
                Ok(intent) => intent,
                Err(_) => {
                    if let Err(error) = self.preserve_torn_claims(&raw, check) {
                        failures.push((suppressed_id(JournalKind::Deletion, &raw).unwrap_or_default(), error));
                    }
                    continue;
                }
            };
            let result = (|| -> io::Result<()> {
                let Some(_owner) = self.recovery_owner(&intent.id)? else { return Ok(()); };
                if intent.deleted { return self.retire_deleted_metadata(&intent, &raw); }
                let derived = intent.key.clone().or_else(|| self.catalog.find(&intent.id, false).ok().flatten().map(|r| r.key));
                let Some(key) = derived else { return Ok(()); };
                let outcome = if key.storage == StorageType::File && intent.token.is_some() {
                    self.finish_file_claim(&intent, false, check)?
                } else {
                    match self.media.state(&key)? {
                        Observation::Present(()) => DeleteOutcome::Preserved,
                        Observation::Missing => DeleteOutcome::Deleted,
                        Observation::Unavailable => DeleteOutcome::Deferred,
                    }
                };
                self.complete_deletion(&intent, &raw, outcome)
            })();
            if let Err(e) = result { failures.push((intent.id, e)); }
        }
        for raw in self.journal.entries(JournalKind::OutputCleanup)? {
            check()?;
            let Ok(record) = Cleanup::decode(&raw) else { continue; };
            let result = (|| -> io::Result<()> {
                let Some(_owner) = self.recovery_owner(&record.key.id)? else { return Ok(()); };
                self.replay_cleanup(&record, &raw, check)
            })();
            if let Err(e) = result { failures.push((record.key.id, e)); }
        }
        for raw in self.journal.entries(JournalKind::VerifiedStaging)? {
            check()?;
            match moving::move_receipt_source(&raw) {
                Ok(Some(source)) => {
                    let result = (|| {
                        let Some(_owner) = self.recovery_owner(&source.id)? else { return Ok(()); };
                        self.recover_move_receipt(&raw, check)
                    })();
                    if let Err(error) = result { failures.push((source.id, error)); }
                    continue;
                }
                Err(error) => {
                    failures.push((moving::move_receipt_suppressed_id(&raw).unwrap_or_default(), error));
                    continue;
                }
                Ok(None) => (),
            }
            let Ok(marker) = Staging::decode(&raw) else { continue; };
            if marker.job.is_some() { continue; } // Job owns completion, never the scanner.
            let result = (|| -> io::Result<()> {
                let Some(_owner) = self.recovery_owner(&marker.key.id)? else { return Ok(()); };
                self.recover_staging(&marker, &raw, check)
            })();
            if let Err(e) = result { failures.push((marker.key.id, e)); }
        }
        for raw in self.journal.entries(JournalKind::FileCopy)? {
            check()?;
            let Ok(copy) = CopyReceipt::decode(&raw) else { continue; };
            let result = (|| -> io::Result<()> {
                let Some(_owner) = self.recovery_owner(&copy.source.id)? else { return Ok(()); };
                if copy.purpose != CopyPurpose::ClaimRestore &&
                    (self.job_owns_staging(&copy.source)? || self.recovery_suppressed(&copy.source)?) { return Ok(()); }
                let Some(copy) = recover_copy(&self.media, &self.journal, &raw, copy.clone(), check)? else { return Ok(()); };
                if copy.purpose == CopyPurpose::ClaimRestore { return self.finish_claim_copy(&copy, check); }
                self.catalog_recovered(&copy.target, &copy.target_proof(), &copy.requested, &copy.source, check)
            })();
            if let Err(e) = result { failures.push((copy.target.id, e)); }
        }
        Ok(failures)
    }
    pub(super) fn acknowledge_copies(&self, row: &Recording, registration: RegistrationReceipt) -> io::Result<()> {
        if !registration.cataloged() { return Err(changed("recovered copy lacks a catalog commitment")); }
        if self.recovery_suppressed(&row.key)? { return Err(changed("copy target is suppressed after catalog acknowledgement")); }
        // register_strict already acknowledged this exact snapshot under the same
        // lock as its SQLite commit. Recovery never chooses a new cleanup owner.
        self.check_registration_copy(row, &registration, &mut || Ok(()))
    }
}
