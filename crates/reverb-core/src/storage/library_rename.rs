//! Accepted rename owns one immutable selection and one frozen destination name.
use super::*;
use super::super::filesystem::{close_file, finish, hash_file, move_applied_but_unverified, Stamp};

#[derive(Clone, Debug)]
pub struct RenameProof {
    selected: Recording,
    bytes: Proof,
    row: Option<ProviderRow>,
    chosen_name: String,
    owner_token: Arc<()>,
}
impl RenameProof {
    pub fn recording(&self) -> &Recording { &self.selected }
    pub fn chosen_name(&self) -> &str { &self.chosen_name }
}
pub enum RenameReceipt {
    Terminal(Recording),
    NeedsConsent { proof: RenameProof, consent: ProviderConsent },
}
/// A mutation may have committed. Callers must reconcile, not silently retry it.
#[derive(Debug)]
pub struct RenameUncertain { primary: io::Error, secondary: Vec<io::Error> }
impl RenameUncertain {
    pub fn primary(&self) -> &io::Error { &self.primary }
    pub fn secondary(&self) -> &[io::Error] { &self.secondary }
}
impl std::fmt::Display for RenameUncertain {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "rename state uncertain: {}", self.primary)?;
        for error in &self.secondary { write!(f, "; recovery: {error}")?; }
        Ok(())
    }
}
impl std::error::Error for RenameUncertain {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
fn uncertain(primary: io::Error, secondary: Vec<io::Error>) -> io::Error {
    io::Error::new(primary.kind(), RenameUncertain { primary, secondary })
}
struct Renamed { key: AssetKey, name: String, proof: Proof, pending: Option<bool> }
enum RenamedOrConsent { Renamed(Renamed), Consent(ProviderConsent) }

impl Library {
    // Name, pending state, identity and the complete digest belong to this one
    // descriptor-bound read, including its final provider error/close channel.
    fn rename_observation(&self, key: &AssetKey, expected: Option<&str>,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Renamed>
    {
        let mut read = self.media.read(key, expected, false)?;
        let row = read.provider_row().cloned();
        let result = (|| {
            let (byte_count, sha256) = if read.file.metadata()?.is_file() { hash_file(&read.file, check)? }
                else { copy_blocked(&mut read.file, None, check)? };
            Ok(Renamed { key: key.clone(), name: read.name().to_owned(), pending: read.pending(),
                proof: Proof { identity: read.identity().to_owned(), digest: audio::AudioFingerprint { byte_count, sha256 } } })
        })();
        let observed = read.finish_result(result)?;
        if let Some(row) = row {
            if self.media.require_row(key)? != row { return Err(changed("rename name or row changed during terminal read")); }
        }
        Ok(observed)
    }
    fn rename_publication_observation(&self, key: &AssetKey, expected: Option<&str>,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Renamed>
    {
        let (identity, digest, name, pending) = self.media.fingerprint_publication_observed(key, expected, check)?;
        Ok(Renamed { key: key.clone(), name, proof: Proof { identity, digest }, pending })
    }
    fn rename_publication_source_current(&self, source: &AssetKey, name: &str, bytes: &Proof,
        prior: &ProviderRow, reuse: bool, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        if self.media.require_row(source)? != *prior || prior.display_name != name {
            return Err(changed("publication source row changed"));
        }
        let current = if reuse {
            let (proof, name, pending) = self.prepublication_observation(source, bytes, check)?;
            Renamed { key: source.clone(), name, proof, pending }
        } else { self.rename_publication_observation(source, Some(&bytes.identity), check)? };
        if current.name != name || !bytes.agrees(source, &current.proof) || self.media.require_row(source)? != *prior {
            return Err(changed("publication source name or bytes changed"));
        }
        Ok(())
    }
    fn rename_source_current(&self, source: &AssetKey, name: &str, bytes: &Proof,
        prior: Option<&ProviderRow>, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        if let Some(prior) = prior {
            if self.media.require_row(source)? != *prior || prior.display_name != name {
                return Err(changed("rename source row or selected name changed"));
            }
        }
        let current = self.rename_observation(source, Some(&bytes.identity), check)?;
        if current.name != name || !bytes.agrees(source, &current.proof) {
            return Err(changed("rename source name or selected bytes changed"));
        }
        if let Some(prior) = prior {
            if self.media.require_row(source)? != *prior { return Err(changed("rename row changed during full verification")); }
        }
        Ok(())
    }
    fn rename_owner(&self, owner: &Mutation, proof: &RenameProof) -> io::Result<()> {
        self.owns(&owner.permit)?;
        if !Arc::ptr_eq(&owner.permit.token, &proof.owner_token) || owner.selected != proof.selected {
            return Err(changed("rename proof belongs to another accepted reservation"));
        }
        Ok(())
    }
    fn rename_selected_current(&self, selected: &Recording) -> io::Result<()> {
        self.require_exported_visibility(&selected.key)?;
        self.selected_catalog_current(selected)?;
        if self.catalog.find(&selected.key.id, false)?.is_none_or(|row| row.display_name != selected.display_name) {
            return Err(changed("selected rename catalog name changed"));
        }
        Ok(())
    }
    fn rename_chosen_free(&self, source: &AssetKey, chosen: &str) -> io::Result<()> {
        if self.candidate_name(source, chosen, Some(&source.id))? != chosen {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, "frozen rename destination is occupied"));
        }
        Ok(())
    }
    fn freeze_rename(&self, owner: &Mutation, requested: &str,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<RenameProof>
    {
        let selected = &owner.selected;
        self.rename_selected_current(selected)?;
        let extension = selected.display_name.rsplit_once('.').map(|(_, ext)| ext).unwrap_or("wav");
        let mut base = sanitize(requested);
        let suffix = format!(".{extension}");
        if base.get(base.len().saturating_sub(suffix.len())..).is_some_and(|end| end.eq_ignore_ascii_case(&suffix)) {
            base.truncate(base.len() - suffix.len());
        }
        let requested = if selected.key.storage == StorageType::File { generated_name(&base, &suffix) }
            else { format!("{base}{suffix}") };
        let row = if selected.key.storage == StorageType::File { None } else { Some(self.media.require_row(&selected.key)?) };
        if row.as_ref().is_some_and(|row| row.display_name != selected.display_name ||
            (selected.key.storage == StorageType::MediaStore && row.pending != Some(false))) {
            return Err(changed("selected provider rename name changed"));
        }
        let observed = self.rename_observation(&selected.key, Some(&selected.identity), check)?;
        if observed.name != selected.display_name || observed.proof.digest.byte_count != selected.size_bytes {
            return Err(changed("selected rename name or geometry changed"));
        }
        let mut chosen = None;
        if selected.key.storage == StorageType::File {
            for raw in self.journal.entries(JournalKind::FileCopy)? {
                let Ok(copy) = CopyReceipt::decode(&raw) else { continue; };
                if copy.source != selected.key { continue; }
                let leaf = Path::new(&copy.target.id).file_name().and_then(|n| n.to_str()).ok_or_else(|| invalid("copy rename target name"))?;
                if chosen.is_some() || copy.purpose != CopyPurpose::Rename || !copy.proof.agrees(&selected.key, &observed.proof) ||
                    (copy.requested != requested && leaf != requested) {
                    return Err(changed("previous FILE rename requires recovery"));
                }
                chosen = Some(leaf.to_owned());
            }
        }
        let chosen_name = match chosen { Some(name) => name,
            None => self.candidate_name(&selected.key, &requested, Some(&selected.key.id))? };
        self.rename_source_current(&selected.key, &selected.display_name, &observed.proof, row.as_ref(), check)?;
        self.rename_selected_current(selected)?;
        Ok(RenameProof { selected: selected.clone(), bytes: observed.proof, row, chosen_name, owner_token: owner.permit.token.clone() })
    }
    pub fn rename(&self, selected: &Recording, requested_name: &str,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        let mut owner = self.reserve_mutation(selected)?;
        self.rename_reserved(&mut owner, requested_name, check)
    }
    /// Non-prompting compatibility entry point; UI uses rename_reserved_receipt.
    pub fn rename_reserved(&self, owner: &mut Mutation, requested_name: &str,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        self.owns(&owner.permit)?;
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        let proof = self.freeze_rename(owner, requested_name, check)?;
        match self.rename_attempt(&proof, false, check)? {
            RenameReceipt::Terminal(row) => Ok(row),
            RenameReceipt::NeedsConsent { .. } => Err(changed("internal rename cannot request consent")),
        }
    }
    pub fn rename_reserved_receipt(&self, owner: &mut Mutation, requested_name: &str,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<RenameReceipt>
    {
        self.owns(&owner.permit)?;
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        let proof = self.freeze_rename(owner, requested_name, check)?;
        self.rename_attempt(&proof, true, check)
    }
    pub fn validate_rename_proof(&self, owner: &mut Mutation, proof: &RenameProof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        self.rename_owner(owner, proof)?;
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        self.rename_chosen_free(&proof.selected.key, &proof.chosen_name)?;
        self.rename_selected_current(&proof.selected)?;
        self.rename_source_current(&proof.selected.key, &proof.selected.display_name, &proof.bytes, proof.row.as_ref(), check)
    }
    /// Active preparation repeats the original guarded operation. On API 29 this
    /// yields a fresh exception sender; a newly granted operation may finish here.
    pub fn prepare_rename_consent(&self, owner: &mut Mutation, proof: &RenameProof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<RenameReceipt>
    {
        self.rename_owner(owner, proof)?;
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        self.rename_attempt(proof, true, check)
    }
    pub fn rename_after_consent(&self, owner: &mut Mutation, proof: &RenameProof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        self.rename_owner(owner, proof)?;
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        match self.rename_attempt(proof, false, check)? {
            RenameReceipt::Terminal(row) => Ok(row),
            RenameReceipt::NeedsConsent { .. } => Err(changed("approved rename cannot request consent again")),
        }
    }
    fn rename_attempt(&self, proof: &RenameProof, allow_consent: bool,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<RenameReceipt>
    {
        let selected = &proof.selected;
        self.rename_selected_current(selected)?;
        self.rename_source_current(&selected.key, &selected.display_name, &proof.bytes, proof.row.as_ref(), check)?;
        if proof.chosen_name == selected.display_name { return Ok(RenameReceipt::Terminal(selected.clone())); }
        let renamed = if selected.key.storage == StorageType::File {
            let mut recovered = None;
            for raw in self.journal.entries(JournalKind::FileCopy)? {
                let Ok(copy) = CopyReceipt::decode(&raw) else { continue; };
                if copy.source != selected.key { continue; }
                if recovered.is_some() || copy.purpose != CopyPurpose::Rename || !copy.proof.agrees(&selected.key, &proof.bytes) ||
                    Path::new(&copy.target.id).file_name().and_then(|n| n.to_str()) != Some(proof.chosen_name.as_str()) {
                    return Err(changed("conflicting frozen FILE rename receipt"));
                }
                if let Some(copy) = recover_copy(&self.media, &self.journal, &raw, copy, check)? {
                    let observed = self.rename_observation(&copy.target, Some(&copy.target_identity), check)?;
                    if observed.name != proof.chosen_name || observed.proof.digest != proof.bytes.digest {
                        return Err(uncertain(changed("recovered rename target changed"), Vec::new()));
                    }
                    recovered = Some(observed);
                }
            }
            match recovered { Some(value) => value, None => {
                self.rename_chosen_free(&selected.key, &proof.chosen_name)?;
                self.rename_file_bytes(&selected.key, &proof.chosen_name, &proof.bytes, false, check)?
            } }
        } else {
            let prior = proof.row.as_ref().ok_or_else(|| invalid("rename provider proof has no row"))?;
            match self.rename_provider_bytes(&selected.key, &selected.display_name, prior, &proof.chosen_name,
                &proof.bytes, false, allow_consent, check)? {
                RenamedOrConsent::Renamed(value) => value,
                RenamedOrConsent::Consent(consent) => return Ok(RenameReceipt::NeedsConsent { proof: proof.clone(), consent }),
            }
        };
        let mut row = selected.clone();
        row.key = renamed.key;
        row.identity = renamed.proof.identity;
        row.display_name = renamed.name;
        row.missing_since_ms = None;
        if renamed.proof.digest == proof.bytes.digest && valid_waveform(&selected.waveform_data) &&
            selected.waveform_revision == waveform_revision(selected) { row.waveform_revision = waveform_revision(&row); }
        else { row.waveform_data.clear(); row.waveform_revision.clear(); }
        let old = if row.key.id != selected.key.id { vec![selected.key.id.clone()] } else { Vec::new() };
        let registration = match self.register_strict(&row, &old) {
            Ok(registration) => registration,
            Err(primary) => {
            let mut secondary = Vec::new();
            let copied = row.key.storage == StorageType::File && !same_object(StorageType::File, &proof.bytes.identity, &row.identity);
            let restored = if copied { true } else {
                match self.rollback_catalog_rename(selected, &row, &proof.bytes) {
                    Ok(restored) => restored,
                    Err(error) => { secondary.push(error); false }
                }
            };
            if !restored {
                let cleanup = self.catalog.retire_selected(&selected.key, &selected.identity, selected.size_bytes);
                if let Err(error) = cleanup { secondary.push(error); }
            }
            return Err(uncertain(primary, secondary));
            }
        };
        self.finish_copies(&row, registration, &mut || Ok(())).map_err(|error| uncertain(error, Vec::new()))?;
        Ok(RenameReceipt::Terminal(row))
    }
    pub(super) fn rename_bytes(&self, source: &AssetKey, chosen: &str, proof: &Proof, publish_output: bool,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(AssetKey, String, Proof)>
    {
        let observed = if source.storage == StorageType::File {
            self.rename_file_bytes(source, chosen, proof, publish_output, check)?
        } else {
            let prior = self.media.require_row(source)?;
            match self.rename_provider_bytes(source, &prior.display_name, &prior, chosen, proof, publish_output, false, check)? {
                RenamedOrConsent::Renamed(observed) => observed,
                RenamedOrConsent::Consent(_) => return Err(uncertain(changed("publication cannot request consent"), Vec::new())),
            }
        };
        Ok((observed.key, observed.name, observed.proof))
    }
    fn rename_provider_bytes(&self, source: &AssetKey, original_name: &str, prior: &ProviderRow, chosen: &str,
        bytes: &Proof, publish: bool, allow_consent: bool, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<RenamedOrConsent>
    {
        self.rename_chosen_free(source, chosen)?;
        if publish { self.rename_publication_source_current(source, original_name, bytes, prior, true, check)?; }
        else { self.rename_source_current(source, original_name, bytes, Some(prior), check)?; }
        check()?;
        let (candidate, mut primary, consent) = match self.media.provider.rename(source, prior, chosen, publish) {
            Ok(ProviderRename::Rejected(error)) => return Err(error),
            Ok(ProviderRename::Submitted(id)) => (Some(AssetKey { id, ..source.clone() }), None, None),
            Ok(ProviderRename::ConsentRequired(consent)) => (None, None, Some(consent)),
            Err(error) => (None, Some(error), None),
        };
        // Mutation has been attempted. User/lifecycle cancellation cannot revoke
        // postcondition proof or the accepted terminal result.
        let mut secondary = Vec::new();
        let scoped = candidate.as_ref().filter(|key| valid_key(key, &self.media.roots) &&
            (source.storage != StorageType::MediaStore || key.id == source.id));
        let mut observed_candidate = None;
        let result = (|| {
            let key = if let Some(key) = scoped { key.clone() }
                else if source.storage == StorageType::MediaStore { source.clone() }
                else {
                    let rows = self.media.provider.list_with_confirmed_root(&source.directory_id)?;
                    let mut matches = rows.iter().filter(|row| row.display_name == chosen && row.mime_type != "vnd.android.document/directory");
                    let found = matches.next().ok_or_else(|| changed("renamed document candidate unavailable"))?;
                    if matches.next().is_some() { return Err(changed("renamed document candidate ambiguous")); }
                    AssetKey { id: found.id.clone(), ..source.clone() }
                };
            if !valid_key(&key, &self.media.roots) { return Err(changed("rename candidate left selected tree")); }
            observed_candidate = Some(key.clone());
            let observed = if publish {
                let (identity, digest, name, pending) = self.media.fingerprint_publication_observed_preferred(
                    &key, None, Some(&bytes.identity), &mut || Ok(()))?;
                Renamed { key: key.clone(), name, proof: Proof { identity, digest }, pending }
            }
                else { self.rename_observation(&key, None, &mut || Ok(()))? };
            let valid_name = observed.name == chosen ||
                (publish && source.storage == StorageType::Document && name_continuity(chosen, &observed.name));
            if observed.proof.digest != bytes.digest || !valid_name || hidden(&observed.name) || !supported(&observed.name) ||
                (key.storage == StorageType::MediaStore && observed.pending != Some(false)) {
                return Err(changed("renamed output did not retain exact name and bytes"));
            }
            if key == *source {
                if !same_object(source.storage, &bytes.identity, &observed.proof.identity) {
                    return Err(changed("rename changed selected provider object"));
                }
            } else {
                match self.media.state(source) {
                    Ok(Observation::Missing) => {},
                    Ok(Observation::Present(())) => return Err(changed("old document still present after rename")),
                    _ => {
                        let rows = self.media.provider.list_with_confirmed_root(&source.directory_id)?;
                        if rows.iter().any(|r| r.id == source.id) ||
                            rows.iter().filter(|r| r.id == key.id && r.display_name == observed.name &&
                                r.mime_type != "vnd.android.document/directory").count() != 1 ||
                            matches!(self.media.state(source), Ok(Observation::Present(()))) {
                            return Err(changed("old document retirement unproven"));
                        }
                    }
                }
            }
            let current = if publish { self.media.read_publication(&key, Some(&observed.proof.identity), false)? }
                else { self.media.read(&key, Some(&observed.proof.identity), false)? };
            let row = current.provider_row().cloned();
            let same_name = if current.name() == observed.name { Ok(()) } else { Err(changed("renamed name changed after verification")) };
            current.finish_result(same_name)?;
            if let Some(row) = row {
                if self.media.require_row(&key)? != row { return Err(changed("renamed row changed at final observation")); }
            }
            Ok(observed)
        })();
        match result {
            Ok(observed) => return Ok(RenamedOrConsent::Renamed(observed)),
            Err(error) => secondary.push(error),
        }
        // A denial is promptable only if the exact original row/name/revision and
        // ALL original bytes remain unchanged. Do not replace the immutable proof.
        let unchanged = if publish { self.rename_publication_source_current(source, original_name, bytes, prior, false, &mut || Ok(())) }
            else { self.rename_source_current(source, original_name, bytes, Some(prior), &mut || Ok(())) };
        if unchanged.is_ok() {
            if let Some(consent) = consent {
                if allow_consent && !publish && source.storage == StorageType::MediaStore {
                    return Ok(RenamedOrConsent::Consent(consent));
                }
                return Err(io::Error::new(io::ErrorKind::PermissionDenied, "rename requires permission but cannot prompt"));
            }
            if candidate.is_none() && source.storage == StorageType::MediaStore {
                return Err(primary.take().unwrap_or_else(|| changed("provider did not rename selected recording")));
            }
        } else if let Err(error) = unchanged { secondary.push(error); }
        // Returned candidates are suppression-only and only while their bytes
        // match the selected payload; never hide the same-URI selected source.
        if let Some(key) = observed_candidate.as_ref().or(scoped).filter(|key| key.id != source.id) {
            if let Err(error) = self.suppress_rename_candidate(key, bytes, publish) { secondary.push(error); }
            if publish {
                if let Err(error) = self.suppress_rename_candidate(source, bytes, true) { secondary.push(error); }
                if let Err(error) = self.revoke_rename_staging(source, bytes) { secondary.push(error); }
            }
        }
        Err(uncertain(primary.unwrap_or_else(|| changed("provider rename postcondition is uncertain")), secondary))
    }
    fn suppress_rename_candidate(&self, key: &AssetKey, selected: &Proof, publish: bool) -> io::Result<()> {
        let candidate = if publish { self.rename_publication_observation(key, None, &mut || Ok(()))? }
            else { self.rename_observation(key, None, &mut || Ok(()))? };
        if candidate.proof.digest == selected.digest { self.suppress_only(key, selected)?; }
        Ok(())
    }
    fn revoke_rename_staging(&self, source: &AssetKey, bytes: &Proof) -> io::Result<()> {
        for raw in self.journal.entries(JournalKind::VerifiedStaging)? {
            if Staging::decode(&raw).is_ok_and(|marker| marker.key == *source && marker.proof.agrees(source, bytes)) {
                self.journal.replace(JournalKind::VerifiedStaging, Some(&raw), None)?;
            }
        }
        Ok(())
    }
    fn rename_file_bytes(&self, source: &AssetKey, chosen: &str, bytes: &Proof, publish: bool,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Renamed>
    {
        check()?;
        let key = file_key(&source.directory_id, chosen)?;
        let (dir, leaf) = self.media.local(source)?;
        let (_, new) = self.media.local(&key)?;
        let held = dir.open_file(leaf, libc::O_RDONLY)?;
        let mut attempted = false;
        let result = (|| {
            let prior = dir.bound(leaf, &held)?;
            if !prior.matches(&bytes.identity) { return Err(changed("FILE rename selected revision changed")); }
            check()?;
            let moved = dir.move_to(leaf, &dir, new, false);
            let applied_unverified = moved.as_ref().err().is_some_and(move_applied_but_unverified);
            match moved {
                Err(error) if !applied_unverified && unsupported_move(&error) => {
                    let purpose = if publish { CopyPurpose::Staging } else { CopyPurpose::Rename };
                    attempted = true;
                    let copy = copy_for_publication(&self.media, &self.journal, source, &key, chosen, bytes, purpose, &mut || Ok(()))?;
                    let observed = self.rename_observation(&key, Some(&copy.target_identity), &mut || Ok(()))?;
                    if observed.name != chosen || observed.proof.digest != bytes.digest {
                        return Err(changed("FILE rename copy changed"));
                    }
                    return Ok(observed);
                }
                Err(error) if !applied_unverified && (error.kind() == io::ErrorKind::AlreadyExists ||
                    error.raw_os_error() == Some(libc::ENAMETOOLONG)) => return Err(error),
                other => {
                    attempted = true;
                    let verified = (|| {
                        let after = dir.bound(new, &held)?;
                        let observed = self.rename_observation(&key, None, &mut || Ok(()))?;
                        if !prior.same_object(after) || !after.matches(&observed.proof.identity) ||
                            observed.proof.digest != bytes.digest || dir.probe(leaf)?.is_some() {
                            return Err(changed("FILE rename did not retain selected object and bytes"));
                        }
                        dir.sync()?;
                        if dir.bound(new, &held)? != after { return Err(changed("FILE rename changed at durability barrier")); }
                        Ok(observed)
                    })();
                    match verified {
                        Ok(observed) => Ok(observed),
                        Err(error) => {
                            let native_succeeded = other.is_ok();
                            let primary = other.err().unwrap_or(error);
                            let recovery = self.restore_failed_file_rename(source, &key, prior, native_succeeded, applied_unverified);
                            Err(uncertain(primary, recovery.err().into_iter().collect()))
                        }
                    }
                }
            }
        })();
        let closed = close_file(held);
        match (result, closed) {
            (Ok(value), Ok(())) => Ok(value),
            (Ok(_), Err(error)) => Err(uncertain(error, Vec::new())),
            (Err(primary), terminal) => {
                if attempted { Err(uncertain(primary, terminal.err().into_iter().collect())) }
                else { finish(Err(primary), terminal) }
            }
        }
    }
    fn restore_failed_file_rename(&self, source: &AssetKey, target: &AssetKey, original: Stamp,
        native_succeeded: bool, applied_unverified: bool) -> io::Result<()>
    {
        let (dir, name) = self.media.local(target)?;
        if dir.probe(name)?.is_none() { return Ok(()); }
        let candidate = self.rename_observation(target, None, &mut || Ok(()))?;
        let held = dir.open_file(name, libc::O_RDONLY)?;
        let result = (|| {
            let stamp = dir.bound(name, &held)?;
            if !stamp.matches(&candidate.proof.identity) { return Err(changed("unexpected rename candidate changed")); }
            let unexpected = !stamp.same_object(original);
            if unexpected {
                if !native_succeeded && !applied_unverified {
                    return Err(changed("unrelated FILE target has no applied rename evidence"));
                }
                let mut proof = candidate.proof.clone(); proof.identity.clear();
                let raw = Cleanup { key: target.clone(), proof, claim_capable: false }.encode();
                self.journal.insert_new(JournalKind::OutputCleanup, raw)?;
                // Even native success cannot distinguish a later target replacement
                // from the accidentally moved object. Content suppression is not
                // authority to relocate either unexpected inode.
                return Err(changed("unexpected FILE candidate suppressed without rollback authority"));
            }
            // Independently prove the original held inode before restoring it;
            // changed user bytes are preserved without suppression.
            let (_, old) = self.media.local(source)?;
            let restored_name = if dir.probe(old)?.is_none() { old.to_owned() }
                else {
                    let extension = old.rsplit_once('.').map(|(_, e)| e).unwrap_or("wav");
                    self.candidate_name(source, &format!("recovered-rename-race-{}.{}", uuid()?, extension), None)?
                };
            if dir.bound(name, &held)? != stamp { return Err(changed("rename rollback candidate changed before move")); }
            dir.move_to(name, &dir, &restored_name, false)?;
            let restored_key = file_key(&source.directory_id, &restored_name)?;
            let restored = self.rename_observation(&restored_key, None, &mut || Ok(()))?;
            if !dir.bound(&restored_name, &held)?.same_object(stamp) || restored.proof.digest != candidate.proof.digest {
                return Err(changed("rename rollback did not retain candidate bytes"));
            }
            dir.sync()?;
            if !dir.bound(&restored_name, &held)?.matches(&restored.proof.identity) || dir.probe(name)?.is_some() {
                return Err(changed("rename rollback is not durably exact"));
            }
            Ok(())
        })();
        match (result, close_file(held)) {
            (Ok(()), Ok(())) => Ok(()), (Err(error), Ok(())) | (Ok(()), Err(error)) => Err(error),
            (Err(primary), Err(secondary)) => Err(uncertain(primary, vec![secondary])),
        }
    }
    fn rollback_catalog_rename(&self, original: &Recording, renamed: &Recording, bytes: &Proof) -> io::Result<bool> {
        let current = self.rename_observation(&renamed.key, Some(&renamed.identity), &mut || Ok(()))?;
        if current.name != renamed.display_name || current.proof.digest != bytes.digest {
            return Err(changed("renamed output changed before catalog rollback"));
        }
        let result = if renamed.key.storage == StorageType::File {
            // Rollback never manufactures a reverse compatibility copy or retires
            // the sole renamed source through a new copy transaction.
            let (dir, name) = self.media.local(&renamed.key)?;
            let (_, old) = self.media.local(&original.key)?;
            let held = dir.open_file(name, libc::O_RDONLY)?;
            let rollback = (|| {
                let stamp = dir.bound(name, &held)?;
                if !stamp.matches(&current.proof.identity) { return Err(changed("catalog rollback descriptor changed")); }
                dir.move_to(name, &dir, old, false)?;
                let restored = self.rename_observation(&original.key, None, &mut || Ok(()))?;
                if !dir.bound(old, &held)?.same_object(stamp) || restored.proof.digest != bytes.digest {
                    return Err(changed("catalog rollback byte identity changed"));
                }
                dir.sync()?;
                if !dir.bound(old, &held)?.matches(&restored.proof.identity) { return Err(changed("catalog rollback durability changed")); }
                Ok(restored)
            })();
            match (rollback, close_file(held)) {
                (Ok(value), Ok(())) => value,
                (Err(error), Ok(())) | (Ok(_), Err(error)) => return Err(error),
                (Err(primary), Err(secondary)) => return Err(uncertain(primary, vec![secondary])),
            }
        } else {
            let row = self.media.require_row(&renamed.key)?;
            match self.rename_provider_bytes(&renamed.key, &renamed.display_name, &row, &original.display_name,
                &current.proof, false, false, &mut || Ok(()))? {
                RenamedOrConsent::Renamed(value) => value,
                RenamedOrConsent::Consent(_) => return Err(changed("rollback cannot request consent")),
            }
        };
        Ok(result.key == original.key && result.name == original.display_name && result.proof.digest == bytes.digest)
    }
}
