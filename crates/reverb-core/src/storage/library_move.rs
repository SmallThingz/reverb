//! Durable exact move retries; recovery never invents a second copied target.
use super::*;
use super::super::filesystem::{unhex, EntryKind, Stamp};
use std::cell::RefCell;

const MOVE_TAG: &str = "move-v1";
const MOVE_MAX: usize = 16 * 1024;
#[derive(Clone, Copy, Eq, PartialEq)]
enum MovePhase { Verified, Publishing, Published }
#[derive(Clone)]
struct MoveLink {
    phase: MovePhase, source: AssetKey, source_proof: Proof, target: Target, proof: Proof,
    stage_id: String, requested: String,
}
fn move_tag(raw: &str) -> bool { raw == MOVE_TAG || raw.starts_with("move-v1|") }
fn move_key(storage: &str, id: &str, directory: &str) -> io::Result<AssetKey> {
    let storage = storage.parse().ok().and_then(StorageType::from_code).ok_or_else(|| invalid("move storage code"))?;
    let key = storage_key(storage, unb64(id)?)?;
    if key.directory_id != unb64(directory)? { return Err(invalid("move key escaped its directory")); }
    Ok(key)
}
impl MoveLink {
    fn stage_key(&self) -> AssetKey { AssetKey { id: self.stage_id.clone(), ..self.target.key.clone() } }
    fn stage_proof(&self) -> Proof { Proof { identity: self.target.staging_identity.clone(), digest: self.proof.digest.clone() } }
    fn encode(&self) -> io::Result<String> {
        if self.source_proof.digest != self.proof.digest { return Err(invalid("move is not a full byte-identical copy")); }
        let e = |s: &str| b64(s.as_bytes());
        let phase = match self.phase { MovePhase::Verified => "verified", MovePhase::Publishing => "publishing", MovePhase::Published => "published" };
        // 0 tag; 1 phase; 2..4 output key; 5..11 output Target/proof metadata;
        // 12..15 source key/identity; 16..17 shared full-copy digest; 18..19 original stage/name.
        let raw = format!("{MOVE_TAG}|{phase}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}",
            self.target.key.storage as u8, e(&self.target.key.id), e(&self.target.key.directory_id),
            e(&self.target.final_name), e(&self.target.mime), self.target.started, e(&self.target.staging_name),
            e(&self.target.staging_identity), e(&self.target.published_identity), e(&self.proof.identity),
            self.source.storage as u8, e(&self.source.id), e(&self.source.directory_id), e(&self.source_proof.identity),
            self.proof.digest.byte_count, hex(&self.proof.digest.sha256), e(&self.stage_id), e(&self.requested));
        if raw.len() > MOVE_MAX { return Err(invalid("move receipt exceeds journal row bound")); }
        Ok(raw)
    }
    fn decode(raw: &str) -> io::Result<Self> {
        if raw.len() > MOVE_MAX { return Err(invalid("move receipt size")); }
        let f: Vec<_> = raw.split('|').collect();
        if f.len() != 20 || f[0] != MOVE_TAG { return Err(invalid("move receipt fields")); }
        let phase = match f[1] { "verified" => MovePhase::Verified, "publishing" => MovePhase::Publishing,
            "published" => MovePhase::Published, _ => return Err(invalid("move receipt phase")) };
        let key = move_key(f[2], f[3], f[4])?;
        let source = move_key(f[12], f[13], f[14])?;
        let started = f[7].parse::<u64>().ok().filter(|n| *n <= MAX_SIGNED).ok_or_else(|| invalid("move timestamp"))?;
        let count = f[16].parse::<u64>().ok().filter(|n| *n > 0 && *n <= MAX_SIGNED).ok_or_else(|| invalid("move byte count"))?;
        let digest = audio::AudioFingerprint { byte_count: count, sha256: unhex(f[17])? };
        let link = Self { phase, source, source_proof: Proof { identity: unb64(f[15])?, digest: digest.clone() },
            target: Target { key, final_name: unb64(f[5])?, mime: unb64(f[6])?, started,
                staging: phase != MovePhase::Published, staging_name: unb64(f[8])?, staging_identity: unb64(f[9])?,
                published_identity: unb64(f[10])? },
            proof: Proof { identity: unb64(f[11])?, digest }, stage_id: unb64(f[18])?, requested: unb64(f[19])? };
        let stage = link.stage_key();
        if storage_key(stage.storage, stage.id.clone())? != stage || link.source.id == stage.id ||
            link.source.id == link.target.key.id ||
            (link.source.storage == stage.storage && link.source.directory_id == stage.directory_id) ||
            !identity_valid_for(&link.source, &link.source_proof.identity) ||
            !identity_valid_for(&link.target.key, &link.proof.identity) ||
            !identity_valid_for(&stage, &link.target.staging_identity) || !basename(&link.target.staging_name) ||
            !hidden(&link.target.staging_name) || !supported(&link.target.final_name) || hidden(&link.target.final_name) ||
            link.target.final_name.len() > MAX_NAME || !matches!(link.target.mime.as_str(), "audio/wav" | "audio/flac") ||
            (stage.storage == StorageType::File && Path::new(&stage.id).file_name().and_then(|n| n.to_str()) != Some(link.target.staging_name.as_str()))
        { return Err(invalid("move receipt authority")); }
        decode_stage_name(&link.target.staging_name, Some(&link.requested))?;
        if phase == MovePhase::Published {
            if link.target.published_identity != link.proof.identity ||
                (link.target.key.storage == StorageType::File && Path::new(&link.target.key.id).file_name().and_then(|n| n.to_str()) != Some(link.target.final_name.as_str()))
            { return Err(invalid("move published identity or filename")); }
        } else if link.target.key != stage || !link.target.published_identity.is_empty() ||
            link.target.staging_identity != link.proof.identity ||
            (phase == MovePhase::Verified && link.target.final_name != link.requested)
        { return Err(invalid("move staging phase authority")); }
        if link.encode()? != raw { return Err(invalid("noncanonical move receipt")); }
        Ok(link)
    }
}
fn move_field(raw: &str, index: usize) -> Option<&str> {
    if !move_tag(raw) { return None; }
    raw.split('|').nth(index).filter(|field| field.len() <= MOVE_MAX)
}
fn move_recover_source_id(raw: &str) -> Option<String> { unb64(move_field(raw, 13)?).ok() }
fn move_recover_output(raw: &str) -> Option<AssetKey> {
    let storage = move_field(raw, 2)?.parse().ok().and_then(StorageType::from_code)?;
    // Directory/phase/tail corruption does not erase this canonical target ID.
    storage_key(storage, unb64(move_field(raw, 3)?).ok()?).ok()
}
fn move_recover_target(raw: &str) -> Option<AssetKey> {
    let key = move_recover_output(raw)?;
    (move_recover_source_id(raw).as_deref() != Some(key.id.as_str())).then_some(key)
}
fn move_recover_stage(raw: &str) -> Option<AssetKey> {
    let storage = move_field(raw, 2)?.parse().ok().and_then(StorageType::from_code)?;
    let key = storage_key(storage, unb64(move_field(raw, 18)?).ok()?).ok()?;
    let directory = move_recover_output(raw).map(|target| target.directory_id)
        .or_else(|| unb64(move_field(raw, 4)?).ok())?;
    (key.directory_id == directory && move_recover_source_id(raw).as_deref() != Some(key.id.as_str())).then_some(key)
}
/// Pure scanner hooks: valid moves leave their source and published target visible.
pub(super) fn move_receipt_source(raw: &str) -> io::Result<Option<AssetKey>> {
    if !move_tag(raw) { return Ok(None); }
    MoveLink::decode(raw).map(|link| Some(link.source))
}
pub(super) fn move_receipt_suppressed_id(raw: &str) -> Option<String> {
    if MoveLink::decode(raw).is_ok() { None } else { move_recover_target(raw).map(|key| key.id) }
}
pub(super) fn move_receipt_owns_staging(raw: &str, key: &AssetKey) -> bool {
    match MoveLink::decode(raw) {
        // Retain the original hidden FILE copy source even after publication until
        // the live owner consumes its exact RegistrationReceipt.
        Ok(link) => link.stage_key() == *key || (link.phase != MovePhase::Published && link.target.key == *key),
        Err(_) => move_recover_target(raw).as_ref() == Some(key) || move_recover_stage(raw).as_ref() == Some(key),
    }
}
#[derive(Clone, Copy, Eq, PartialEq)]
enum MoveSource { Current, Missing, Unavailable }

impl Library {
    pub fn move_recording(&self, selected: &Recording, destination: &Destination,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(Recording, DeleteOutcome)>
    {
        let mut owner = self.reserve_mutation(selected)?;
        self.move_reserved(&mut owner, destination, check)
    }
    pub fn move_reserved(&self, owner: &mut Mutation, destination: &Destination,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(Recording, DeleteOutcome)>
    {
        self.owns(&owner.permit)?;
        let selected = &owner.selected;
        if selected.key.storage == destination.storage && selected.key.directory_id == destination.directory_id {
            return Err(invalid("move destination is the existing recording directory"));
        }
        if selected.identity.trim().is_empty() || (selected.key.storage == StorageType::File && stat_identity(&selected.identity).is_none()) {
            return Err(changed("move source has no destructive identity"));
        }
        check()?;
        // This lookup precedes source acquisition and, critically, every create.
        if let Some((raw, link)) = self.find_move(selected, destination)? {
            let stage = link.stage_key();
            let _stage_owner = self.reserve_output(&stage)?;
            let _target_owner = if stage.id != link.target.key.id { Some(self.reserve_output(&link.target.key)?) } else { None };
            let protected = link.target.key.id.clone();
            return self.continue_move(raw, link, &mut None, &protected, check);
        }
        if selected.missing_since_ms.is_some() { return Err(changed("selected recording is missing")); }
        if selected.key.storage == StorageType::MediaStore && self.media.require_row(&selected.key)?.size.is_none() {
            return Err(changed("MediaStore move source lacks strict row-bound size"));
        }
        let mut original = Some(self.selected_read(&selected.key, &selected.identity)?);
        let result = (|| {
            let source = original.as_mut().ok_or_else(|| changed("move source already released"))?;
            source.ensure_seekable_checked(check)?;
            source.bound()?;
            if source.file.metadata()?.len() != selected.size_bytes { return Err(changed("selected recording size changed")); }
            self.require_exported_visibility(&selected.key)?;
            let layout = inspect(&mut source.file, check)?;
            let source_proof = observe_proof(&self.media, &selected.key, Some(&selected.identity), check)?;
            let staging_name = self.stage_name(&selected.display_name, &uuid()?)?;
            let (mut target, output) = self.create_stage(destination, &staging_name, &selected.display_name, selected.started_at_ms,
                layout.container.mime_type(), &mut |_| Ok(()))?;
            let _stage_owner = match self.reserve_output(&target.key) {
                Ok(owner) => owner, Err(error) => return settle(Err(error), output.finish()),
            };
            let copied = (|| {
                source.file.seek(SeekFrom::Start(0))?;
                let mut writer = output.file();
                let copied = copy_blocked(&mut source.file, Some(&mut writer), check)?;
                output.file().sync_all()?;
                let native = if target.key.storage == StorageType::File {
                    if !output.file().metadata()?.is_file() { return Err(changed("move writer is not a regular file")); }
                    Some(Stamp::of(output.file())?)
                } else { output.file().metadata().ok().filter(|metadata| metadata.is_file())
                    .and_then(|_| Stamp::of(output.file()).ok()) };
                Ok((copied, native))
            })();
            let ((byte_count, sha256), expected_native) = settle(copied, output.finish())?;
            let written = audio::AudioFingerprint { byte_count, sha256 };
            let mut read = self.media.read_publication_preferred(&target.key, None, Some(&target.staging_identity), false)?;
            let verified = (|| {
                let native = read.native_revision();
                if (target.key.storage == StorageType::File && (expected_native.is_none() || native != expected_native)) ||
                    (target.key.storage != StorageType::File && expected_native.zip(native)
                        .is_some_and(|(before, after)| !before.same_object(after) || before.len != after.len)) ||
                    read.name() != target.staging_name ||
                    (target.key.storage == StorageType::MediaStore && read.pending() != Some(true)) ||
                    !same_object(target.key.storage, &target.staging_identity, read.identity()) {
                    return Err(changed("move staging writer handoff changed"));
                }
                let digest = read.publication_digest(check)?;
                if digest != written || source_proof.digest != written { return Err(changed("move staging copy failed byte continuity")); }
                Ok(Proof { identity: read.identity().to_owned(), digest })
            })();
            let verified = read.finish_result(verified)?;
            // The retained stage identity is now the exact finalized revision, not
            // the empty creation revision; all later phase changes preserve it.
            target.staging_identity = verified.identity.clone();
            let protected = target.key.id.clone();
            let link = MoveLink { phase: MovePhase::Verified, source: selected.key.clone(), source_proof,
                stage_id: target.key.id.clone(), requested: target.final_name.clone(), target, proof: verified };
            let raw = link.encode()?;
            MoveLink::decode(&raw)?;
            if !self.journal.insert_new(JournalKind::VerifiedStaging, raw.clone())? { return Err(changed("move receipt already exists")); }
            self.continue_move(raw, link, &mut original, &protected, check)
        })();
        match original.take() { Some(source) => settle(result, source.finish()), None => result }
    }
    fn find_move(&self, selected: &Recording, destination: &Destination) -> io::Result<Option<(String, MoveLink)>> {
        let mut found = None;
        for raw in self.journal.entries(JournalKind::VerifiedStaging)? {
            if !move_tag(&raw) { continue; }
            let link = match MoveLink::decode(&raw) {
                Ok(link) => link,
                Err(error) => {
                    let f: Vec<_> = raw.split('|').collect();
                    if f.get(13).and_then(|id| unb64(id).ok()).is_some_and(|id| id != selected.key.id) { continue; }
                    if move_recover_target(&raw).is_some_and(|key| key.storage != destination.storage || key.directory_id != destination.directory_id) { continue; }
                    return Err(error); // Ambiguous ownership cannot authorize another create.
                }
            };
            if link.source != selected.key || !identity_matches(selected.key.storage, &link.source_proof.identity, &selected.identity) ||
                link.target.key.storage != destination.storage || link.target.key.directory_id != destination.directory_id { continue; }
            if link.source_proof.digest.byte_count != selected.size_bytes { return Err(changed("selected move geometry changed")); }
            self.validate_move(&link)?;
            if found.is_some() { return Err(changed("multiple exact move receipts")); }
            found = Some((raw, link));
        }
        Ok(found)
    }
    fn validate_move(&self, link: &MoveLink) -> io::Result<()> {
        if !valid_key(&link.source, &self.media.roots) || !valid_key(&link.target.key, &self.media.roots) ||
            !valid_key(&link.stage_key(), &self.media.roots) { return Err(invalid("move receipt left managed scope")); }
        Ok(())
    }
    fn move_source(&self, link: &MoveLink, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<MoveSource> {
        let mut rejected = false;
        let observed = (|| {
            // Observe a possibly changed revision, but retain the admitted native
            // representation when optional provider metadata later hydrates.
            let mut source = self.media.read_preferred(&link.source, None, Some(&link.source_proof.identity), false)?;
            let result = source.publication_digest(&mut || {
                let result = check(); if result.is_err() { rejected = true; } result
            }).map(|digest| Proof { identity: source.identity().to_owned(), digest });
            // This is a strict read (not publication mode): native revision and
            // whole bytes remain bound through the original terminal channel.
            source.finish_result(result)
        })();
        match observed {
            Ok(proof) => {
                if proof.digest != link.source_proof.digest { return Err(changed("move source bytes changed; retained target is not a new selection")); }
                Ok(if link.source_proof.agrees(&link.source, &proof) { MoveSource::Current } else { MoveSource::Unavailable })
            }
            Err(error) if rejected => Err(error),
            Err(_) => Ok(if matches!(self.media.state(&link.source), Ok(Observation::Missing)) { MoveSource::Missing } else { MoveSource::Unavailable }),
        }
    }
    fn continue_move(&self, mut raw: String, mut link: MoveLink, original: &mut Option<AssetRead>,
        protected: &str, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(Recording, DeleteOutcome)>
    {
        let mut source_current = true;
        if link.phase != MovePhase::Published {
            let resume = link.phase == MovePhase::Publishing;
            let (target, proof) = (link.target.clone(), link.proof.clone());
            let mut irrevocable = || Ok(());
            let check = if resume { &mut irrevocable as &mut dyn FnMut() -> io::Result<()> } else { check };
            let gate = RefCell::new(check);
            let (published, proof) = self.publish_stage(&target, &proof, resume, &mut |chosen| {
                if self.move_source(&link, &mut **gate.borrow_mut())? != MoveSource::Current { source_current = false; }
                (*gate.borrow_mut())()?;
                if let Some(source) = original.take() {
                    if source.bound().is_err() { source_current = false; }
                    source.close()?;
                }
                if link.phase == MovePhase::Verified {
                    let mut next = link.clone(); next.phase = MovePhase::Publishing; next.target = chosen.clone();
                    let encoded = next.encode()?;
                    MoveLink::decode(&encoded)?;
                    self.journal.replace(JournalKind::VerifiedStaging, Some(&raw), Some(encoded.clone()))?;
                    raw = encoded; link = next;
                }
                Ok(())
            }, &mut || (*gate.borrow_mut())())?;
            let mut next = link.clone(); next.phase = MovePhase::Published; next.target = published; next.proof = proof;
            if next.proof.digest != next.source_proof.digest { return Err(changed("published move digest changed")); }
            let encoded = next.encode()?;
            MoveLink::decode(&encoded)?;
            self.journal.replace(JournalKind::VerifiedStaging, Some(&raw), Some(encoded.clone()))?;
            raw = encoded; link = next;
        }
        // After the durable publishing claim no cancellation may revoke proof or cleanup.
        let check = &mut || Ok(());
        let _published_owner = if link.target.key.id != protected && link.target.key.id != link.stage_id {
            Some(self.reserve_output(&link.target.key)?)
        } else { None };
        let row = self.move_target_row(&link, check)?;
        self.retire_move_staging(&link)?;
        let registration = self.register(&row, &[])?;
        let cataloged = registration.cataloged();
        self.finish_copies(&row, registration, check)?;
        if !cataloged || !source_current { return Ok((row, DeleteOutcome::Deferred)); }
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        let source = self.move_source(&link, check)?;
        self.move_target_current(&link, check)?;
        if source == MoveSource::Unavailable { return Ok((row, DeleteOutcome::Deferred)); }
        if self.move_has_delete(&link.source)? { return Ok((row, DeleteOutcome::Deferred)); }
        if source == MoveSource::Missing {
            self.retire_absent_move(&raw, &link, check)?;
            return Ok((row, DeleteOutcome::Deleted));
        }
        let deletion = Deletion { id: link.source.id.clone(), key: Some(link.source.clone()), proof: link.source_proof.clone(),
            token: if link.source.storage == StorageType::File { Some(uuid()?) } else { None }, deleted: false,
            target: Some((link.target.key.clone(), link.proof.identity.clone())) };
        let outcome = self.delete_intent(deletion, check)?;
        if outcome == DeleteOutcome::Deleted { self.journal.replace(JournalKind::VerifiedStaging, Some(&raw), None)?; }
        Ok((row, outcome))
    }
    fn move_target_current(&self, link: &MoveLink, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        let current = self.publication_proof(&link.target.key, Some(&link.proof.identity), check)?;
        if !link.proof.agrees(&link.target.key, &current) { return Err(changed("exact move destination changed")); }
        Ok(())
    }
    fn move_target_row(&self, link: &MoveLink, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording> {
        self.validate_move(link)?;
        self.move_target_current(link, check)?;
        let mut read = self.media.read_publication(&link.target.key, Some(&link.proof.identity), false)?;
        let layout = (|| {
            if read.name() != link.target.final_name || hidden(read.name()) ||
                (link.target.key.storage == StorageType::MediaStore && read.pending() != Some(false)) {
                return Err(changed("move output is not the exact published target"));
            }
            read.ensure_seekable_checked(check)?;
            if read.file.metadata()?.len() != link.proof.digest.byte_count { return Err(changed("move output length changed")); }
            let layout = inspect(&mut read.file, check)?;
            if layout.container.mime_type() != link.target.mime { return Err(changed("move output container changed")); }
            Ok(layout)
        })();
        let layout = read.finish_result(layout)?;
        Ok(self.recording_for(&link.target, &link.proof, layout))
    }
    fn retire_move_staging(&self, link: &MoveLink) -> io::Result<()> {
        for raw in self.journal.entries(JournalKind::VerifiedStaging)? {
            let Ok(marker) = Staging::decode(&raw) else { continue; };
            if marker.job.is_none() && marker.key == link.stage_key() && link.stage_proof().agrees(&marker.key, &marker.proof) {
                self.journal.replace(JournalKind::VerifiedStaging, Some(&raw), None)?;
            }
        }
        Ok(())
    }
    fn move_has_delete(&self, source: &AssetKey) -> io::Result<bool> {
        Ok(self.journal.entries(JournalKind::Deletion)?.iter().any(|raw|
            suppressed_id(JournalKind::Deletion, raw).as_deref() == Some(source.id.as_str())))
    }
    fn move_absent(&self, source: &AssetKey) -> io::Result<bool> {
        if source.storage == StorageType::File {
            let (dir, name) = self.media.local(source)?;
            if dir.probe_kind(name)? != EntryKind::Missing { return Ok(false); }
            dir.sync()?;
            return Ok(dir.probe_kind(name)? == EntryKind::Missing);
        }
        Ok(matches!(self.media.state(source)?, Observation::Missing))
    }
    // Namespace and a cataloged exact output receipt are owned by the caller.
    fn retire_absent_move(&self, raw: &str, link: &MoveLink, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        if self.move_has_delete(&link.source)? || !self.move_absent(&link.source)? { return Err(changed("move source absence is not terminal")); }
        self.move_target_current(link, check)?;
        if let Some(current) = self.catalog.find(&link.source.id, false)? {
            if current.key == link.source && current.size_bytes == link.source_proof.digest.byte_count &&
                identity_matches(current.key.storage, &current.identity, &link.source_proof.identity) &&
                !self.catalog.retire_selected(&current.key, &current.identity, current.size_bytes)? {
                return Err(changed("move source metadata changed during retirement"));
            }
        }
        if !self.move_absent(&link.source)? { return Err(changed("move source path reused during metadata retirement")); }
        self.move_target_current(link, check)?;
        self.journal.replace(JournalKind::VerifiedStaging, Some(raw), None)
    }
    /// Metadata only. Parent holds namespace and source recovery_owner; never publish,
    /// create a claim, replay a provider delete, or finish a physical FILE copy here.
    pub(super) fn recover_move_receipt(&self, raw: &str, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        let link = MoveLink::decode(raw)?;
        self.validate_move(&link)?;
        if link.phase != MovePhase::Published || self.move_has_delete(&link.source)? || !self.move_absent(&link.source)? { return Ok(()); }
        let _target_owner = self.reserve_output(&link.target.key)?;
        let row = self.move_target_row(&link, check)?;
        let registration = self.register(&row, &[])?;
        if !registration.cataloged() { return Ok(()); }
        self.acknowledge_copies(&row, registration)?;
        self.retire_absent_move(raw, &link, check)
    }
}
