//! Directory-local reconciliation; a failed scope never publishes partial discovery.
use super::*;
use super::super::filesystem::EntryKind;

pub struct RefreshSnapshot {
    pub recordings: Vec<Recording>,
    pub proven: HashSet<AssetKey>,
    /// Fresh, commit-revalidated absence/replacement of the original selection.
    /// Neither an unproven row nor a persisted missing marker supplies this proof.
    pub unavailable: Vec<(AssetKey, String)>,
    pub issues: Vec<(String, io::Error)>,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum SelectionObservation { Current, Unavailable }

#[derive(Clone, Debug, Eq, PartialEq)]
enum Seen {
    Missing,
    NonRegular,
    Present { identity: String, name: String, size: Option<u64>, provider: Option<ProviderRow> },
    Unavailable,
}
struct Witness { selected: Recording, seen: Seen }
struct ScopePlan {
    updates: Vec<Recording>,
    witnesses: Vec<Witness>,
    proven: Vec<Recording>,
    unavailable: Vec<(AssetKey, String)>,
    suppressed: HashSet<String>,
    directory: Option<Dir>,
    absent_directory: Option<PathBuf>,
}

impl Library {
    /// Resolve an original selector to an exact current catalog row, not a loose
    /// UI alias. Later byte consumers must still open their own verified read.
    pub fn resolve_selected(&self, key: &AssetKey, expected: &str,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        check()?;
        if expected.trim().is_empty() || !valid_key(key, &self.media.roots) {
            return Err(changed("selected recording identity or location unavailable"));
        }
        let suppressed = self.suppressed()?;
        if suppressed.contains(&key.id) { return Err(changed("selected recording is suppressed")); }
        let row = self.catalog.find(&key.id, true)?.ok_or_else(|| changed("selected catalog row unavailable"))?;
        if row.key != *key || row.missing_since_ms.is_some() || row.identity.trim().is_empty() ||
            hidden(&row.display_name) || row.size_bytes == 0 ||
            !identity_matches(key.storage, expected, &row.identity)
        { return Err(changed("selected catalog row does not match the original selector")); }
        // Never replace expected with row.identity at the descriptor-open boundary.
        let mut source = self.selected_read(key, expected)?;
        let provider_row = source.provider_row().cloned();
        let verified = (|| {
            check()?;
            source.ensure_seekable_checked(check)?;
            if source.name() != row.display_name || !identity_matches(key.storage, &row.identity, source.identity()) ||
                source.file.metadata()?.len() != row.size_bytes
            { return Err(changed("selected opening does not match current catalog metadata")); }
            let layout = inspect(&mut source.file, check)?;
            if layout.frames == 0 || duration_ms(layout.frames, layout.format) != row.duration_ms {
                return Err(changed("selected layout does not match current catalog geometry"));
            }
            check()
        })();
        settle(verified, source.finish())?;
        check()?;
        // Ordinary selected reads allow a visible rename. Resolution also owns
        // the catalog name, so retain and recheck this exact opening's full row.
        if let Some(bound) = provider_row {
            if self.media.require_row(key)? != bound {
                return Err(changed("selected provider metadata changed during resolution"));
            }
        }
        let current = self.catalog.find(&key.id, true)?.ok_or_else(|| changed("selected catalog row disappeared"))?;
        if current != row { return Err(changed("selected catalog row changed during resolution")); }
        if self.suppressed()? != suppressed { return Err(changed("recording visibility changed during resolution")); }
        check()?;
        Ok(current)
    }

    /// Probe an original selector afresh, independently of the current catalog row.
    /// Errors are uncertainty, never evidence that the selected asset disappeared.
    pub fn classify_selection(&self, key: &AssetKey, expected: &str,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<SelectionObservation>
    {
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        check()?;
        if expected.trim().is_empty() { return Err(changed("selected recording identity unavailable")); }
        let suppressed = self.suppressed()?;
        if suppressed.contains(&key.id) { return Err(changed("selected recording is suppressed")); }
        let seen = self.refresh_observe(key, Some(expected))?;
        check()?;
        let observation = match &seen {
            Seen::Missing | Seen::NonRegular => SelectionObservation::Unavailable,
            Seen::Present { identity, .. } if !identity.trim().is_empty() => {
                if identity_matches(key.storage, expected, identity) { SelectionObservation::Current }
                else { SelectionObservation::Unavailable }
            }
            _ => return Err(changed("selected recording observation unavailable")),
        };
        if self.refresh_observe(key, Some(expected))? != seen {
            return Err(changed("selected recording changed during classification"));
        }
        if self.suppressed()? != suppressed { return Err(changed("recording visibility changed during classification")); }
        check()?;
        Ok(observation)
    }

    pub fn refresh_configured(&self, configured: &Destination, directories: &[Destination],
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<RefreshSnapshot>
    {
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        check()?;
        let mut issues = match self.recover_journals_locked(check) {
            Ok(issues) => issues,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => return Err(error),
            Err(error) => vec![("recording cleanup".into(), error)],
        };
        check()?;
        let known = self.catalog.list(true)?;
        let mut successful = HashSet::new();
        let mut attempted = HashSet::new();
        let mut proof = HashMap::<AssetKey, Recording>::new();
        let mut unavailable = Vec::new();
        let mut configured_failure = None;
        for scope in std::iter::once(configured).chain(directories.iter()) {
            check()?;
            let scope_key = (scope.storage, scope.directory_id.clone());
            if !attempted.insert(scope_key.clone()) { continue; }
            let result = self.scan_scope(scope, &known, check);
            match result {
                Ok(plan) => {
                    // Catalog failures are global authority failures, not a successful
                    // empty scope. In particular preserve the Android rebuild error type.
                    let mut guard_failed = false;
                    let committed = self.catalog.apply(&plan.updates, &[], &mut || {
                        let result = self.guard_scope(&plan, check);
                        guard_failed = result.is_err();
                        result
                    });
                    match committed {
                        Ok(()) => {
                            successful.insert(scope_key);
                            for row in plan.proven { proof.insert(row.key.clone(), row); }
                            unavailable.extend(plan.unavailable);
                        }
                        Err(error) if !guard_failed || error.kind() == io::ErrorKind::Interrupted => return Err(error),
                        Err(error) if scope == configured => configured_failure = Some(error),
                        Err(error) => issues.push((scope.directory_id.clone(), error)),
                    }
                }
                Err(error) if error.kind() == io::ErrorKind::Interrupted => return Err(error),
                Err(error) if scope == configured => configured_failure = Some(error),
                Err(error) => issues.push((scope.directory_id.clone(), error)),
            }
        }
        // Successful scopes already reconciled their omitted rows. Failed secondary
        // scopes and old unenumerated locations still get independent fail-closed probes.
        let suppressed = self.suppressed()?;
        for row in &known {
            check()?;
            if successful.contains(&(row.key.storage, row.key.directory_id.clone())) ||
                (configured_failure.is_some() && in_scope(row, configured)) || suppressed.contains(&row.key.id)
            { continue; }
            let mut plan = ScopePlan { updates: Vec::new(), witnesses: Vec::new(), proven: Vec::new(),
                unavailable: Vec::new(), suppressed: suppressed.clone(), directory: None, absent_directory: None };
            if let Err(error) = self.reconcile_known(row, false, &mut plan, check) {
                if error.kind() == io::ErrorKind::Interrupted { return Err(error); }
                issues.push((row.key.id.clone(), error));
                continue;
            }
            let mut guard_failed = false;
            let committed = self.catalog.apply(&plan.updates, &[], &mut || {
                let result = self.guard_scope(&plan, check);
                guard_failed = result.is_err();
                result
            });
            match committed {
                Ok(()) => {
                    for row in plan.proven { proof.insert(row.key.clone(), row); }
                    unavailable.extend(plan.unavailable);
                }
                Err(error) if !guard_failed || error.kind() == io::ErrorKind::Interrupted => return Err(error),
                Err(error) => issues.push((row.key.id.clone(), error)),
            }
        }
        if let Some(error) = configured_failure { return Err(error); }
        check()?;
        let suppressed = self.suppressed()?;
        let mut recordings = self.catalog.list(true)?;
        let mut proven = HashSet::new();
        recordings.retain(|row| row.missing_since_ms.is_none() && !suppressed.contains(&row.key.id) && !hidden(&row.display_name));
        for row in &mut recordings {
            let trusted = proof.get(&row.key).is_some_and(|seen| same_revision(seen, row));
            if trusted { proven.insert(row.key.clone()); }
            if !trusted || row.waveform_revision != waveform_revision(row) || !valid_waveform(&row.waveform_data) {
                row.waveform_data.clear();
                row.waveform_revision.clear();
            }
        }
        check()?;
        Ok(RefreshSnapshot { recordings, proven, unavailable, issues })
    }

    fn scan_scope(&self, scope: &Destination, known: &[Recording],
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<ScopePlan>
    {
        if scope.storage == StorageType::File {
            let path = Path::new(&scope.directory_id);
            if !absolute(path) || !self.media.roots.iter().any(|root| root == path) {
                return Err(invalid("unmanaged FILE reconciliation scope"));
            }
        } else { self.validate_destination(scope)?; }
        let mut plan = ScopePlan { updates: Vec::new(), witnesses: Vec::new(), proven: Vec::new(),
            unavailable: Vec::new(), suppressed: self.suppressed()?, directory: None, absent_directory: None };
        let existing = known.iter().filter(|row| in_scope(row, scope))
            .map(|row| (row.key.id.as_str(), row)).collect::<HashMap<_, _>>();
        let mut candidates = Vec::new();
        let mut protected = HashSet::new();
        let mut unknown_pending = false;
        if scope.storage == StorageType::File {
            match Dir::open(Path::new(&scope.directory_id)) {
                Ok(directory) => {
                    for item in directory.entries()? {
                        check()?;
                        let name = item?.file_name();
                        let Some(name) = name.to_str().filter(|name| !hidden(name) && supported(name)) else { continue; };
                        match directory.probe_kind(name)? {
                            EntryKind::Regular(stamp) => candidates.push((file_key(&scope.directory_id, name)?,
                                Seen::Present { identity: stamp.identity(), name: name.into(), size: Some(stamp.len), provider: None })),
                            EntryKind::Missing | EntryKind::Other => (),
                        }
                    }
                    directory.current()?;
                    plan.directory = Some(directory);
                }
                Err(error) if error.kind() == io::ErrorKind::NotFound => {
                    plan.absent_directory = Some(PathBuf::from(&scope.directory_id));
                }
                Err(error) => return Err(error),
            }
        } else {
            let mut ids = HashSet::new();
            for row in self.media.provider.list(scope.storage, &scope.directory_id)? {
                check()?;
                let key = AssetKey { storage: scope.storage, directory_id: scope.directory_id.clone(), id: row.id.clone() };
                if !valid_key(&key, &self.media.roots) || !ids.insert(key.id.clone()) {
                    return Err(changed("invalid or duplicate provider discovery identity"));
                }
                if hidden(&row.display_name) || !supported(&row.display_name) || row.display_name.contains('\0') ||
                    row.mime_type.trim().is_empty() || row.mime_type.contains('\0') || row.mime_type == "vnd.android.document/directory"
                { protected.insert(key.id); continue; }
                if scope.storage == StorageType::MediaStore && row.pending != Some(false) {
                    unknown_pending |= row.pending.is_none() && row.relative_path.as_deref() == Some(MEDIASTORE_RELATIVE_PATH) &&
                        !plan.suppressed.contains(&key.id);
                    protected.insert(key.id); continue;
                }
                if !row_valid(&key, &row) { return Err(changed("provider discovery row left its scope")); }
                let preferred = existing.get(key.id.as_str()).map(|old| old.identity.as_str());
                let identity = row_identity(&key, &row, None, preferred,
                    self.media.provider.media_store_generation_supported()).unwrap_or_default();
                let seen = Seen::Present { identity, name: row.display_name.clone(), size: row.size, provider: Some(row) };
                candidates.push((key, seen));
            }
        }
        let mut admitted = HashSet::new();
        let mut invalid_audio = HashSet::new();
        for (key, before) in candidates {
            check()?;
            if plan.suppressed.contains(&key.id) { continue; }
            let old = existing.get(key.id.as_str()).copied();
            match self.discover(&key, &before, old, check)? {
                Some((observed, seen)) => {
                    let trusted = !observed.identity.trim().is_empty();
                    if let Some(old) = old.filter(|old| old.key == observed.key && !old.identity.trim().is_empty() &&
                        trusted && !identity_matches(old.key.storage, &old.identity, &observed.identity))
                    { plan.unavailable.push((old.key.clone(), old.identity.clone())); }
                    let row = merge_recording(old, observed);
                    admitted.insert(key.id.clone());
                    if old != Some(&row) { plan.updates.push(row.clone()); }
                    plan.witnesses.push(Witness { selected: row.clone(), seen });
                    if trusted { plan.proven.push(row); }
                }
                None => { invalid_audio.insert(key.id); }
            }
        }
        for row in existing.values().copied() {
            check()?;
            if admitted.contains(&row.key.id) || protected.contains(&row.key.id) || plan.suppressed.contains(&row.key.id) { continue; }
            self.reconcile_known(row, invalid_audio.contains(&row.key.id), &mut plan, check)?;
        }
        if let Some(directory) = &plan.directory { directory.current()?; }
        if unknown_pending && admitted.is_empty() && !existing.values().copied().any(|row| {
            let current = plan.updates.iter().find(|update| update.key == row.key).unwrap_or(row);
            current.missing_since_ms.is_none() && !plan.suppressed.contains(&current.key.id)
        }) { return Err(changed("provider pending state prevents an authoritative empty scope")); }
        Ok(plan)
    }

    fn discover(&self, key: &AssetKey, before: &Seen, old: Option<&Recording>, check: &mut dyn FnMut() -> io::Result<()>)
        -> io::Result<Option<(Recording, Seen)>>
    {
        if let Some(row) = reusable(key, before, old) { return Ok(Some((row, before.clone()))); }
        let preferred = old.map(|row| row.identity.as_str()).filter(|identity| !identity.trim().is_empty());
        // An open failure may carry a terminal-close error; a later missing probe
        // must not discard it. Positive absence is handled by reconciliation.
        let mut read = self.media.read_discovery(key, preferred, false)?;
        let sampled = (|| {
            check()?;
            if hidden(read.name()) || !supported(read.name()) ||
                (key.storage == StorageType::MediaStore && read.pending() != Some(false))
            { return Err(changed("discovered recording visibility changed")); }
            let seen = read_seen(&read)?;
            if !same_discovery(key.storage, before, &seen) { return Err(changed("discovered recording changed before open")); }
            if let Some(row) = reusable(key, &seen, old) { return Ok(Some((row, seen))); }
            // Use the caller's cancellation fence even for provider pipe spooling.
            read.ensure_seekable_checked(check)?;
            let size = read.file.metadata()?.len();
            if size > MAX_SIGNED || matches!(&seen, Seen::Present { size: Some(expected), .. } if *expected != size) {
                return Err(changed("discovered payload size disagrees with its opening"));
            }
            let identity = read.identity().to_owned();
            let name = read.name().to_owned();
            let info = match inspect(&mut read.file, check) {
                Err(error) if error.kind() == io::ErrorKind::InvalidData => return Ok(None),
                result => result?,
            };
            let timestamp = read.modified_ms()?.filter(|time| (1..=MAX_SIGNED).contains(time));
            let target = Target { key: key.clone(), final_name: name.clone(), mime: info.container.mime_type().into(),
                started: parse_recording_time(&name).or(timestamp).unwrap_or_else(now_ms), staging: false,
                staging_name: String::new(), staging_identity: String::new(), published_identity: identity.clone() };
            let row = self.recording_for(&target, &Proof { identity,
                digest: audio::AudioFingerprint { byte_count: size, sha256: [0; 32] } }, info);
            Ok(Some((row, seen)))
        })();
        // A structural skip is still conditional on this exact opening's finish.
        settle(sampled, read.finish())
    }

    fn refresh_observe(&self, key: &AssetKey, preferred: Option<&str>) -> io::Result<Seen> {
        if !valid_key(key, &self.media.roots) { return Err(invalid("invalid reconciliation location")); }
        if key.storage == StorageType::File {
            let directory = match Dir::open(Path::new(&key.directory_id)) {
                Ok(directory) => directory,
                Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Seen::Missing),
                Err(error) => return Err(error),
            };
            let name = Path::new(&key.id).file_name().and_then(|name| name.to_str()).ok_or_else(|| invalid("invalid FILE catalog leaf"))?;
            return Ok(match directory.probe_kind(name)? {
                EntryKind::Missing => Seen::Missing,
                EntryKind::Other => Seen::NonRegular,
                EntryKind::Regular(stamp) => Seen::Present { identity: stamp.identity(), name: name.into(), size: Some(stamp.len), provider: None },
            });
        }
        match self.media.observe(key)? {
            Observation::Missing => return Ok(Seen::Missing),
            Observation::Unavailable => return Ok(Seen::Unavailable),
            Observation::Present(row) if hidden(&row.display_name) ||
                row.mime_type.trim().is_empty() || row.mime_type.contains('\0') ||
                (key.storage == StorageType::MediaStore && row.pending != Some(false)) => return Ok(Seen::Unavailable),
            Observation::Present(row) => {
                if let Ok(identity) = row_identity(key, &row, None, preferred,
                    self.media.provider.media_store_generation_supported())
                {
                    return Ok(Seen::Present { identity, name: row.display_name.clone(), size: row.size, provider: Some(row) });
                }
            }
        }
        let read = self.media.read_discovery(key, preferred, false)?;
        let sampled = read_seen(&read);
        settle(sampled, read.finish())
    }

    fn reconcile_known(&self, old: &Recording, invalid_audio: bool, plan: &mut ScopePlan,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        check()?;
        let preferred = (!old.identity.trim().is_empty()).then_some(old.identity.as_str());
        let seen = self.refresh_observe(&old.key, preferred)?;
        let absent = matches!(seen, Seen::Missing | Seen::NonRegular) ||
            matches!(&seen, Seen::Present { identity, .. } if preferred.is_some() && !identity.trim().is_empty() &&
                !identity_matches(old.key.storage, &old.identity, identity));
        let present = matches!(&seen, Seen::Present { identity, .. } if preferred.is_none() ||
            identity_matches(old.key.storage, &old.identity, identity));
        let mut row = old.clone();
        if absent {
            // This branch is reached only by the fresh observation above, even
            // when a previous refresh had already persisted a missing marker.
            plan.unavailable.push((old.key.clone(), old.identity.clone()));
            if row.missing_since_ms.is_none() { row.missing_since_ms = Some(now_ms()); }
        } else if present && !invalid_audio {
            if row.missing_since_ms.take().is_some() { row.last_seen_at_ms = now_ms(); }
            if matches!(&seen, Seen::Present { identity, size: Some(size), .. } if !identity.trim().is_empty() &&
                identity == &row.identity && *size == row.size_bytes && row.duration_ms > 0)
            { plan.proven.push(row.clone()); }
        }
        if row != *old { plan.updates.push(row.clone()); }
        if absent || (present && !invalid_audio) { plan.witnesses.push(Witness { selected: row, seen }); }
        Ok(())
    }

    fn guard_scope(&self, plan: &ScopePlan, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        check()?;
        if let Some(directory) = &plan.directory { directory.current()?; }
        if self.suppressed()? != plan.suppressed { return Err(changed("recording visibility changed during reconciliation")); }
        for witness in &plan.witnesses {
            check()?;
            let row = &witness.selected;
            let preferred = (!row.identity.trim().is_empty()).then_some(row.identity.as_str());
            let actual = self.refresh_observe(&row.key, preferred)?;
            if actual != witness.seen { return Err(changed("recording changed before reconciliation commit")); }
        }
        if let Some(directory) = &plan.directory { directory.current()?; }
        if let Some(path) = &plan.absent_directory {
            match Dir::open(path) {
                Err(error) if error.kind() == io::ErrorKind::NotFound => (),
                Err(error) => return Err(error),
                Ok(_) => return Err(changed("missing reconciliation directory reappeared")),
            }
        }
        if self.suppressed()? != plan.suppressed { return Err(changed("recording visibility changed before commit")); }
        check()
    }
}

// Capture before spooling: a scratch inode is never provider revision evidence.
fn read_seen(read: &AssetRead) -> io::Result<Seen> {
    let metadata = read.file.metadata()?;
    let provider = read.provider_row().cloned();
    let size = metadata.is_file().then_some(metadata.len()).or_else(|| provider.as_ref().and_then(|row| row.size));
    if size.is_some_and(|size| size > MAX_SIGNED) { return Err(invalid("recording size exceeds catalog range")); }
    Ok(Seen::Present { identity: read.identity().into(), name: read.name().into(), size, provider })
}
fn same_discovery(storage: StorageType, before: &Seen, opened: &Seen) -> bool {
    match (before, opened) {
        (Seen::Present { identity: a, name: an, size: az, provider: ap },
         Seen::Present { identity: b, name: bn, size: bz, provider: bp }) =>
            (a.is_empty() || identity_matches(storage, a, b)) && an == bn &&
            (az.is_none() || az == bz) && ap == bp,
        _ => false,
    }
}
fn reusable(key: &AssetKey, seen: &Seen, old: Option<&Recording>) -> Option<Recording> {
    let Seen::Present { identity, name, size: Some(size), .. } = seen else { return None; };
    let old = old.filter(|old| old.key == *key && old.duration_ms > 0 && old.size_bytes == *size &&
        old.display_name == *name && identity_matches(key.storage, &old.identity, identity))?;
    let mut row = old.clone();
    if row.missing_since_ms.take().is_some() { row.last_seen_at_ms = now_ms(); }
    Some(row)
}
fn in_scope(row: &Recording, scope: &Destination) -> bool {
    row.key.storage == scope.storage && row.key.directory_id == scope.directory_id
}
fn same_revision(a: &Recording, b: &Recording) -> bool {
    a.key == b.key && !a.identity.trim().is_empty() && a.identity == b.identity &&
        a.size_bytes == b.size_bytes && a.duration_ms == b.duration_ms
}
fn merge_recording(old: Option<&Recording>, mut row: Recording) -> Recording {
    if let Some(old) = old.filter(|old| old.key == row.key) {
        let same = old.identity.trim().is_empty() || identity_matches(row.key.storage, &old.identity, &row.identity);
        let uncertain = !old.identity.trim().is_empty() && row.identity.trim().is_empty();
        if same || uncertain {
            row.created_at_ms = old.created_at_ms;
            if old.missing_since_ms.is_none() { row.last_seen_at_ms = old.last_seen_at_ms; }
            if uncertain { row.identity = old.identity.clone(); }
        }
        if same_revision(old, &row) && old.waveform_revision == waveform_revision(&row) && valid_waveform(&old.waveform_data) {
            row.waveform_data = old.waveform_data.clone();
            row.waveform_revision = old.waveform_revision.clone();
        }
    }
    row
}
