//! A closed SQLite catalog may be reset only after a durable, byte-verified snapshot.
//! Keep this owner on errors: retries reuse its original descriptors and membership,
//! never freeze a later database that happens to reuse the active names.
use super::{changed, invalid, CATALOG_DATABASE_NAME};
use super::filesystem::{absolute, close_file, copy_blocked, hash_file, Dir, Stamp};
use std::{fs::File, io::{self, Seek, SeekFrom}, path::Path};

type Digest = (u64, [u8; 32]);
struct Source { file: File, revision: Stamp, digest: Option<Digest>, retired: bool }
struct Member { name: String, source: Option<Source> }
struct Copy { name: String, file: File, revision: Stamp, digest: Digest }
#[derive(Clone, Copy, PartialEq)]
enum Publication { Partial, Moving, Published }
struct Snapshot {
    root: Dir, directory: Dir, partial: String, final_name: String,
    copies: Vec<Copy>, phase: Publication, abandoned: bool,
}

/// Exclusive recovery authority over exactly the closed DB, WAL, SHM and journal.
/// The caller must retain its SQLite singleton on a failed close and must never
/// reopen SQLite while this owner exists. No saved-audio path is involved.
pub struct FrozenCatalog {
    active: Dir,
    _lease: File,
    members: Vec<Member>,
    snapshot: Option<Snapshot>,
    retired: Option<Dir>,
    moving: Option<usize>,
}
impl FrozenCatalog {
    pub fn freeze(database: &Path) -> io::Result<Self> {
        if !absolute(database) || database.file_name().and_then(|n| n.to_str()) != Some(CATALOG_DATABASE_NAME) {
            return Err(invalid("invalid recording catalog path"));
        }
        let active = Dir::open(database.parent().ok_or_else(|| invalid("catalog has no parent"))?)?;
        let lease = active.exclusive_owner(".reverb-catalog-recovery.lock")?;
        let mut members = Vec::with_capacity(4);
        // Retire the main database last. Never use SQLite's broad deleteDatabase,
        // whose wildcard behavior could remove an unfrozen or replacement object.
        for suffix in ["-wal", "-shm", "-journal", ""] {
            let name = format!("{CATALOG_DATABASE_NAME}{suffix}");
            let source = match active.probe(&name)? {
                None => None,
                Some(revision) => {
                    let file = active.open_file(&name, libc::O_RDONLY)?;
                    require_bound(&active, &name, &file, revision)?;
                    Some(Source { file, revision, digest: None, retired: false })
                }
            };
            members.push(Member { name, source });
        }
        if members.iter().all(|member| member.source.is_none()) {
            return Err(changed("corrupt catalog backing set is absent"));
        }
        let frozen = Self { active, _lease: lease, members, snapshot: None, retired: None, moving: None };
        // Complete authority acquisition before doing any payload I/O. A failed
        // digest can then retry these same pins rather than resnapshot a later path.
        frozen.verify_membership()?;
        Ok(frozen)
    }

    /// Publication is .partial -> atomic no-replace rename -> recovery-parent fsync.
    /// Reset then relocates exact pinned originals into a private same-filesystem
    /// quarantine. It never unlinks by pathname, including on a rename race.
    pub fn preserve_and_reset(&mut self, no_backup: &Path) -> io::Result<()> {
        self.resolve_move()?;
        self.verify_membership()?;
        for member in &mut self.members {
            if let Some(source) = &mut member.source {
                if source.digest.is_none() {
                    source.digest = Some(verified_hash(&self.active, &member.name, &source.file, source.revision)?);
                }
            }
        }
        self.verify_sources()?;
        if self.snapshot.as_ref().is_some_and(|snapshot| snapshot.abandoned) {
            // Failed copies are evidence, not disposable files. Start a new exclusive
            // snapshot rather than overwrite an uncertain incomplete destination.
            self.snapshot = None;
        }
        if self.snapshot.is_none() {
            let root = Dir::open(no_backup)?.sub("recording-database-recovery", true)?;
            let final_name = super::wire::uuid()?;
            let partial = format!("{final_name}.partial");
            require_absent(&root, &final_name)?;
            let directory = root.reserve(&partial)?;
            self.snapshot = Some(Snapshot { root, directory, partial, final_name,
                copies: Vec::with_capacity(4), phase: Publication::Partial, abandoned: false });
        }
        let snapshot = self.snapshot.as_mut().expect("snapshot reserved");
        if snapshot.root.path.parent() != Some(no_backup) { return Err(changed("catalog recovery root changed")); }
        snapshot.resolve_publication()?;
        if snapshot.phase == Publication::Partial {
            for member in &self.members {
                let Some(source) = &member.source else { continue; };
                if snapshot.copies.iter().any(|copy| copy.name == member.name) { continue; }
                let copied = (|| {
                    require_bound(&self.active, &member.name, &source.file, source.revision)?;
                    let mut output = snapshot.directory.reserve_file(&member.name)?;
                    // Always consume the writable descriptor exactly once, including
                    // copy/readback failure. A close failure cannot authorize reset.
                    let copied = (|| {
                        let created = snapshot.directory.bound(&member.name, &output)?;
                        let mut input = &source.file;
                        input.seek(SeekFrom::Start(0))?;
                        let digest = copy_blocked(&mut input, Some(&mut output), &mut || {
                            require_bound(&self.active, &member.name, &source.file, source.revision)?;
                            if !snapshot.directory.probe(&member.name)?.is_some_and(|current| current.same_object(created)) {
                                return Err(changed("catalog copy identity changed"));
                            }
                            Ok(())
                        })?;
                        output.sync_all()?;
                        let revision = snapshot.directory.bound(&member.name, &output)?;
                        if !revision.same_object(created) || Some(digest) != source.digest {
                            return Err(changed("catalog preservation copy mismatch"));
                        }
                        let read = snapshot.directory.open_file(&member.name, libc::O_RDONLY)?;
                        if verified_hash(&snapshot.directory, &member.name, &read, revision)? != digest {
                            return Err(changed("catalog preservation readback mismatch"));
                        }
                        require_bound(&self.active, &member.name, &source.file, source.revision)?;
                        Ok(Copy { name: member.name.clone(), file: read, revision, digest })
                    })();
                    match (copied, close_file(output)) {
                        (Err(primary), Err(secondary)) => Err(combine(primary, secondary)),
                        (Err(error), _) | (_, Err(error)) => Err(error),
                        (Ok(copy), Ok(())) => {
                            require_bound(&snapshot.directory, &copy.name, &copy.file, copy.revision)?;
                            Ok(copy)
                        }
                    }
                })();
                match copied {
                    Ok(copy) => snapshot.copies.push(copy),
                    Err(error) => { snapshot.abandoned = true; return Err(error); }
                }
            }
        }
        self.verify_sources()?;
        self.verify_snapshot()?;
        self.snapshot.as_mut().expect("snapshot reserved").publish()?;
        self.verify_snapshot()?;
        self.verify_sources()?;
        if self.retired.is_none() {
            self.retired = Some(self.active.reserve(&format!(".reverb-catalog-retired-{}", super::wire::uuid()?))?);
        }
        for index in 0..self.members.len() {
            if self.members[index].source.as_ref().is_none_or(|source| source.retired) { continue; }
            self.verify_sources()?;
            self.verify_snapshot()?;
            self.verify_membership()?;
            self.snapshot.as_ref().expect("snapshot reserved").verify_membership()?;
            self.moving = Some(index);
            let name = &self.members[index].name;
            let result = self.active.move_to(name, self.retired.as_ref().expect("retirement reserved"), name, false);
            // Keep the attempted index even on failure. A retry must establish which
            // name holds the original descriptor before performing another rename.
            let observed = self.resolve_move();
            match (result, observed) {
                (Err(primary), Err(secondary)) => return Err(combine(primary, secondary)),
                (Err(error), _) | (_, Err(error)) => return Err(error),
                _ => (),
            }
            if !self.members[index].source.as_ref().expect("present member").retired {
                return Err(changed("catalog retirement did not move its original object"));
            }
            self.retired.as_ref().expect("retirement reserved").sync()?;
            self.active.sync()?;
        }
        self.verify_sources()?;
        self.verify_snapshot()?;
        self.retired.as_ref().expect("retirement reserved").sync()?;
        self.active.sync()?;
        self.verify_sources()?;
        self.snapshot.as_ref().expect("snapshot reserved").verify_membership()?;
        self.verify_membership()?;
        Ok(())
    }

    fn verify_membership(&self) -> io::Result<()> {
        self.active.current()?;
        for member in &self.members {
            let expected = member.source.as_ref().filter(|source| !source.retired).map(|source| source.revision);
            if self.active.probe(&member.name)? != expected {
                return Err(changed("frozen catalog backing set changed"));
            }
            if let Some(source) = &member.source {
                let directory = if source.retired {
                    self.retired.as_ref().ok_or_else(|| changed("catalog retirement owner missing"))?
                } else { &self.active };
                require_bound(directory, &member.name, &source.file, source.revision)?;
            }
        }
        Ok(())
    }
    fn verify_sources(&self) -> io::Result<()> {
        self.verify_membership()?;
        for member in &self.members {
            if let Some(source) = &member.source {
                let directory = if source.retired {
                    self.retired.as_ref().ok_or_else(|| changed("catalog retirement owner missing"))?
                } else { &self.active };
                if Some(verified_hash(directory, &member.name, &source.file, source.revision)?) != source.digest {
                    return Err(changed("frozen catalog payload changed"));
                }
            }
        }
        // Reobserve every active/retired pin after the entire sequential hash pass.
        self.verify_membership()
    }
    fn verify_snapshot(&self) -> io::Result<()> {
        let snapshot = self.snapshot.as_ref().ok_or_else(|| changed("catalog snapshot owner missing"))?;
        if snapshot.copies.len() != self.members.iter().filter(|member| member.source.is_some()).count() {
            return Err(changed("catalog snapshot membership incomplete"));
        }
        snapshot.verify_membership()?;
        for copy in &snapshot.copies {
            if verified_hash(&snapshot.directory, &copy.name, &copy.file, copy.revision)? != copy.digest {
                return Err(changed("catalog snapshot payload changed"));
            }
        }
        snapshot.verify_membership()
    }
    fn resolve_move(&mut self) -> io::Result<()> {
        let Some(index) = self.moving else { return Ok(()); };
        let retired = self.retired.as_ref().ok_or_else(|| changed("catalog retirement owner missing"))?;
        let member = &mut self.members[index];
        let source = member.source.as_mut().ok_or_else(|| changed("catalog retirement source missing"))?;
        let active = self.active.probe(&member.name)?;
        let target = retired.probe(&member.name)?;
        if active == Some(source.revision) && target.is_none() {
            require_bound(&self.active, &member.name, &source.file, source.revision)?;
            self.moving = None;
            return Ok(());
        }
        let moved = target.ok_or_else(|| changed("catalog retirement location unavailable"))?;
        if active.is_some() || !source.revision.same_object(moved) || moved.len != source.revision.len {
            return Err(changed("catalog replaced during retirement; all objects preserved"));
        }
        // Our rename may change ctime. Only this attempted exact inode handoff may
        // refresh that revision, after verifying the original frozen bytes again.
        if Some(verified_hash(retired, &member.name, &source.file, moved)?) != source.digest {
            return Err(changed("catalog changed during retirement"));
        }
        source.revision = moved;
        source.retired = true;
        self.moving = None;
        Ok(())
    }
}
impl Snapshot {
    fn verify_membership(&self) -> io::Result<()> {
        self.root.current()?;
        self.directory.current()?;
        let mut entries = 0;
        for entry in self.directory.entries()? {
            let name = entry?.file_name();
            if !self.copies.iter().any(|copy| name.to_str() == Some(copy.name.as_str())) {
                return Err(changed("unexpected catalog snapshot member"));
            }
            entries += 1;
        }
        if entries != self.copies.len() { return Err(changed("catalog snapshot member disappeared")); }
        for copy in &self.copies {
            require_bound(&self.directory, &copy.name, &copy.file, copy.revision)?;
        }
        self.root.current()?;
        self.directory.current()
    }
    fn resolve_publication(&mut self) -> io::Result<()> {
        if self.phase != Publication::Moving { return self.directory.current(); }
        let mut candidate = self.directory.clone();
        candidate.path = self.root.path.join(&self.final_name);
        if candidate.current().is_ok() {
            require_absent(&self.root, &self.partial)?;
            self.directory = candidate;
            self.phase = Publication::Published;
        } else {
            self.directory.current()?;
            require_absent(&self.root, &self.final_name)?;
            self.phase = Publication::Partial;
        }
        self.root.current()
    }
    fn publish(&mut self) -> io::Result<()> {
        self.resolve_publication()?;
        self.directory.sync()?;
        self.root.current()?;
        if self.phase == Publication::Partial {
            self.phase = Publication::Moving;
            let result = self.root.move_to(&self.partial, &self.root, &self.final_name, false);
            let observed = self.resolve_publication();
            match (result, observed) {
                (Err(primary), Err(secondary)) => return Err(combine(primary, secondary)),
                (Err(error), _) | (_, Err(error)) => return Err(error),
                _ => (),
            }
            if self.phase != Publication::Published { return Err(changed("catalog snapshot was not published")); }
        }
        self.root.sync()?;
        self.directory.current()
    }
}
fn require_bound(directory: &Dir, name: &str, file: &File, revision: Stamp) -> io::Result<()> {
    if directory.bound(name, file)? != revision { return Err(changed("catalog file revision changed")); }
    Ok(())
}
fn verified_hash(directory: &Dir, name: &str, file: &File, revision: Stamp) -> io::Result<Digest> {
    require_bound(directory, name, file, revision)?;
    let digest = hash_file(file, &mut || require_bound(directory, name, file, revision))?;
    require_bound(directory, name, file, revision)?;
    if digest.0 != revision.len { return Err(changed("catalog payload length changed")); }
    Ok(digest)
}
fn require_absent(directory: &Dir, name: &str) -> io::Result<()> {
    match directory.probe(name)? {
        None => Ok(()),
        Some(_) => Err(changed("catalog recovery destination already exists")),
    }
}
#[derive(Debug)]
struct RecoveryFailure { primary: io::Error, secondary: io::Error }
impl std::fmt::Display for RecoveryFailure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}; recovery observation: {}", self.primary, self.secondary)
    }
}
impl std::error::Error for RecoveryFailure {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
fn combine(primary: io::Error, secondary: io::Error) -> io::Error {
    io::Error::new(primary.kind(), RecoveryFailure { primary, secondary })
}
