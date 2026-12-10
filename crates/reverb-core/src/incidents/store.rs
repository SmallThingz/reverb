use super::*;
use super::codec::*;
use crate::atomic_file::DurableDirectory;
use std::io::Read;
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard, atomic::{AtomicU64, Ordering}};

#[cfg(test)]
#[path = "publication_tests.rs"]
mod publication_tests;

fn lock<T>(mutex: &Mutex<T>) -> io::Result<MutexGuard<'_, T>> {
    mutex.lock().map_err(|_| io::Error::other("incident owner lock poisoned"))
}
fn read_optional<T>(dir: &DurableDirectory, name: &str, max: usize, decode: impl FnOnce(&[u8]) -> io::Result<T>)
    -> io::Result<Option<T>> {
    dir.read(name, max)?.as_deref().map(decode).transpose()
}
fn history_bytes(reader: &mut impl io::Read, length: u64) -> io::Result<Vec<u8>> {
    let length = usize::try_from(length).map_err(|_| invalid("history size overflow"))?;
    if length > HISTORY_MAX { return Err(invalid("oversized incident history")); }
    let mut bytes = Vec::new();
    bytes.try_reserve_exact(length).map_err(io::Error::other)?;
    reader.take(length as u64).read_to_end(&mut bytes)?;
    decode_history(&bytes)?;
    Ok(bytes)
}

#[derive(Debug)]
pub struct CaptureSessionToken {
    owner: Arc<()>,
    epoch: u64,
    pub marker: SessionMarker,
    resume: Option<ResumeTargets>,
}
#[derive(Debug)]
pub struct KnownCaptureStopToken {
    owner: Arc<()>, epoch: u64, reserved_id: u64, marker: Option<SessionMarker>,
    retirement_attempted: bool,
}
impl KnownCaptureStopToken {
    pub fn armed(&self) -> bool { self.marker.is_some_and(|m| m.armed) }
}
#[derive(Debug)]
pub enum KnownCaptureStopResult {
    Durable,
    Superseded,
    FailedRearmed(io::Error),
    FailedUncertain(io::Error),
}
#[derive(Debug)]
struct ResumeTargets { pending_markers: BTreeSet<SessionMarker>, history: Vec<RecordingIncident> }
#[derive(Clone)]
struct AdmittedResume {
    pending_markers: BTreeSet<SessionMarker>, history: Vec<RecordingIncident>, at: i64,
}
#[derive(Default)]
struct Admission {
    epoch: u64,
    admitted: bool,
    resume: Option<AdmittedResume>,
}
#[derive(Clone)]
struct ProcessRetry {
    epoch: u64, time: Option<IncidentClock>, description: String,
    exact_marker: Option<SessionMarker>, incident: Option<RecordingIncident>,
    retire: bool, retirement_attempted: bool, accept_missing: bool,
}
enum CaptureRecovery { Ready(Vec<PendingCapture>), CapacityBlocked }
impl CaptureRecovery {
    fn pending(&self) -> bool {
        match self { Self::Ready(rows) => !rows.is_empty(), Self::CapacityBlocked => true }
    }
    fn require_capacity(self) -> io::Result<Vec<PendingCapture>> {
        match self { Self::Ready(rows) => Ok(rows), Self::CapacityBlocked =>
            Err(invalid("capture evidence queue is full; original armed marker retained")) }
    }
}
struct Publication {
    old: Option<Vec<u8>>,
    target: Vec<u8>,
}
struct ProcessPublication { old: Option<[u8; 32]>, target: Vec<u8>, digest: [u8; 32] }
#[derive(Default)]
struct Store {
    history_retry: Option<Publication>,
    history_refresh_pending: bool,
    process_retry: Option<ProcessPublication>,
    boundaries: VecDeque<ProcessRetry>,
    last_error: i64,
    app_cursor: usize,
    stop_issued: u64,
    reserved_stop: Option<u64>,
}
#[derive(Debug)]
pub struct IncidentHistorySnapshot {
    pub revision: u64,
    pub incidents: Vec<RecordingIncident>,
    /// A zero end on an observation is meaningful only while this exact handle is live.
    pub ongoing_observations: BTreeMap<i64, i64>,
    pub pending_capture_evidence: bool,
    pub pending_app_evidence: bool,
}
impl IncidentHistorySnapshot {
    pub fn has_alert(&self) -> bool { self.incidents.iter().any(|r| !r.acknowledged()) }
}

#[derive(Debug, Clone)]
pub enum HistoryMutation { Toggle { incident: RecordingIncident, at_ms: i64 }, Delete(Vec<RecordingIncident>) }

pub struct RecordingIncidentStore<P: IncidentPlatform> {
    dir: DurableDirectory,
    platform: P,
    process: ProcessIdentity,
    owner: Arc<()>,
    revision: AtomicU64,
    store: Mutex<Store>,
    admission: Mutex<Admission>,
    observations: Mutex<ObservationState>,
}
impl<P: IncidentPlatform> RecordingIncidentStore<P> {
    /// Use one process-lifetime instance per Android no-backup directory.
    pub fn open(root: &Path, process: ProcessIdentity, platform: P) -> io::Result<Self> {
        if process.pid <= 0 || process.started_elapsed_ms < 0 || process.started_wall_ms <= 0 {
            return Err(invalid("invalid current incident process identity"));
        }
        Ok(Self {
            dir: DurableDirectory::open(root)?, process, platform, owner: Arc::new(()),
            revision: AtomicU64::new(0), store: Mutex::default(), admission: Mutex::default(), observations: Mutex::default(),
        })
    }
    pub fn revision(&self) -> u64 { self.revision.load(Ordering::Acquire) }
    fn signal_history(&self) { self.revision.fetch_add(1, Ordering::AcqRel); }

    fn read_session(&self) -> io::Result<Option<SessionMarker>> {
        read_optional(&self.dir, SESSION, SESSION_MAX, decode_session)
    }
    fn write_session(&self, marker: SessionMarker) -> io::Result<()> {
        self.dir.publish(SESSION, &encode_session(marker)?).map(|_| ()).map_err(io::Error::other)
    }
    fn retire_file(&self, path: &str) -> io::Result<()> {
        // An absent retry must also cross the shared directory barrier; visible absence
        // after a failed unlink barrier is not permission to retire the retry owner.
        self.dir.remove(path).map(|_| ())
    }
    fn reconcile_publication(&self, retry: &mut Option<Publication>, name: &str, observed: &mut Option<Vec<u8>>) -> io::Result<()> {
        let Some(attempt) = retry.as_ref() else { return Ok(()); };
        if *observed != attempt.old && observed.as_deref() != Some(attempt.target.as_slice()) {
            return Err(invalid("incident state changed during publication recovery"));
        }
        self.dir.publish_checked(name, &attempt.target, |current| {
            let proof = current.map(|(reader, length)| history_bytes(reader, length)).transpose()?;
            if proof != attempt.old && proof.as_deref() != Some(attempt.target.as_slice()) {
                return Err(invalid("incident state changed during publication recovery"));
            }
            Ok(())
        }).map_err(io::Error::other)?;
        *observed = retry.take().map(|p| p.target);
        Ok(())
    }
    fn history(&self, state: &mut Store) -> io::Result<Vec<RecordingIncident>> {
        let mut observed = self.dir.read(HISTORY, HISTORY_MAX)?;
        let decoded = observed.as_deref().map(decode_history).transpose()?.unwrap_or_default();
        if state.history_retry.is_none() { return Ok(decoded); }
        self.reconcile_publication(&mut state.history_retry, HISTORY, &mut observed)?;
        decode_history(observed.as_deref().ok_or_else(|| invalid("lost recovered history payload"))?)
    }
    fn write_history(&self, state: &mut Store, rows: &[RecordingIncident]) -> io::Result<()> {
        let target = encode_history(rows)?;
        let old = self.dir.read(HISTORY, HISTORY_MAX)?;
        if let Some(bytes) = old.as_deref() { decode_history(bytes)?; }
        match self.dir.publish_checked(HISTORY, &target, |current| {
            let proof = current.map(|(reader, length)| history_bytes(reader, length)).transpose()?;
            if proof != old { return Err(invalid("incident history changed before publication")); }
            Ok(())
        }) {
            Ok(_) => Ok(()),
            Err(error) => {
                if error.publication_started { state.history_retry = Some(Publication { old, target }); }
                if !state.history_refresh_pending {
                    state.history_refresh_pending = true;
                    self.signal_history();
                }
                Err(io::Error::other(error))
            }
        }
    }
    fn write_pending(&self, pending: &[PendingCapture]) -> io::Result<()> {
        if pending.is_empty() { return self.retire_file(PENDING); }
        self.dir.publish(PENDING, &encode_pending(pending)?).map(|_| ()).map_err(io::Error::other)
    }
    fn read_pending(&self, state: &mut Store) -> io::Result<Vec<PendingCapture>> {
        let Some((version, mut pending)) = read_optional(&self.dir, PENDING, PENDING_MAX, decode_pending)? else {
            return Ok(Vec::new());
        };
        if version != 1 || pending.is_empty() { return Ok(pending); }
        let history = self.history(state)?;
        let mut bounds = Vec::with_capacity(pending.len());
        for owner in &pending {
            let m = owner.marker;
            let mut cards = history.iter().filter(|i| i.kind == IncidentKind::UnexpectedShutdown &&
                i.pid == m.pid && i.capture_armed_at == m.armed_wall);
            let candidate = cards.next().filter(|_| cards.next().is_none());
            let bound = if !m.armed || m.started_wall() <= 0 || pending.iter()
                .filter(|p| p.marker.pid == m.pid && p.marker.armed_wall == m.armed_wall).count() != 1 { None }
                else { candidate.filter(|i| i.process_started_at == m.started_wall() && i.occurred_at > m.armed_wall &&
                    !i.observed_exit() && i.importance == i32::MIN && i.pss_kb == -1 && i.rss_kb == -1 &&
                    i.description.as_ref().is_some_and(|d| d.is(EXIT_EVIDENCE_PENDING))) };
            bounds.push(bound.map_or(0, |i| i.occurred_at));
        }
        if bounds.iter().any(|&bound| bound > 0) {
            for (owner, bound) in pending.iter_mut().zip(bounds) { owner.ended_by = bound; }
            // A legacy bound must be durable before delayed evidence replaces the detector text.
            self.write_pending(&pending)?;
        }
        Ok(pending)
    }
    fn find_exit(&self, pid: i32, start: i64, end: i64) -> Option<ProcessExitEvidence> {
        if !self.process.supports_exit_evidence || pid <= 0 || start <= 0 || end < start { return None; }
        self.platform.exit_evidence(pid, 32).ok()?.into_iter()
            .filter(|exit| exit.pid == pid && (start..=end).contains(&exit.timestamp_ms))
            .min_by_key(|exit| exit.timestamp_ms)
    }
    fn resolve_pending_capture(&self, state: &mut Store) -> io::Result<Vec<PendingCapture>> {
        let pending = self.read_pending(state)?;
        if pending.is_empty() {
            self.retire_file(PENDING)?;
            return Ok(pending);
        }
        // v3 rows with legacy absent boot count may be a recognizable v1 migration. Confirm the
        // exact queue before enrichment can remove the detector evidence used for that migration.
        if pending.iter().any(|p| p.marker.boot_count == -1 && p.ended_by > 0) {
            self.write_pending(&pending)?;
        }
        let mut remaining = Vec::with_capacity(pending.len());
        for p in &pending {
            if let Some(exit) = self.find_exit(p.marker.pid, p.marker.armed_wall, p.ended_by) {
                let incident = p.marker.incident_from_exit(exit, p.resumed);
                self.append(state, incident, true, false)?;
            } else { remaining.push(*p); }
        }
        if remaining.len() < pending.len() { self.write_pending(&remaining)?; }
        Ok(remaining)
    }
    fn recover_capture(&self, state: &mut Store) -> io::Result<CaptureRecovery> {
        let Some(marker) = self.read_session()?.filter(|m| m.armed) else {
            self.retire_file(SESSION)?;
            return self.resolve_pending_capture(state).map(CaptureRecovery::Ready);
        };
        let now = self.platform.clock()?;
        if self.rebooted(marker, now) {
            let boot = now.wall_ms.saturating_sub(now.elapsed_ms);
            self.append(state, marker.provisional(boot, "Device restarted while capture was running"), false, false)?;
            self.retire_file(SESSION)?;
        } else if !marker.same_process(self.process) {
            if !self.process.supports_exit_evidence {
                self.append(state, marker.provisional(now.wall_ms, "Recording process ended while capture was running"), false, false)?;
                self.retire_file(SESSION)?;
                return self.read_pending(state).map(CaptureRecovery::Ready);
            }
            let mut pending = self.read_pending(state)?;
            if !pending.iter().any(|p| p.marker.same_arm(marker)) {
                // A retry with an owner already queued must not resolve that owner before
                // retiring the still-present active marker, or a later retry could widen
                // its original exit deadline and accidentally match another process.
                if pending.len() >= MAX_PENDING_CAPTURE_SESSIONS {
                    pending = self.resolve_pending_capture(state)?;
                }
                if pending.len() >= MAX_PENDING_CAPTURE_SESSIONS {
                    self.append(state, marker.provisional(now.wall_ms,
                        "Recording process ended while capture was running; Android exit details unavailable"), false, false)?;
                    return Ok(CaptureRecovery::CapacityBlocked);
                }
                pending.push(PendingCapture { marker, resumed: 0, ended_by: self.process.started_wall_ms });
            }
            self.write_pending(&pending)?;
            self.append(state, marker.provisional(now.wall_ms, EXIT_EVIDENCE_PENDING), false, false)?;
            self.retire_file(SESSION)?;
        }
        self.resolve_pending_capture(state).map(CaptureRecovery::Ready)
    }
    fn rebooted(&self, marker: SessionMarker, now: IncidentClock) -> bool {
        if marker.boot_count >= 0 && now.boot_count >= 0 { marker.boot_count != now.boot_count }
        else { marker.armed_elapsed > now.elapsed_ms }
    }

    /// Startup may call this off the main thread. Capture begin and history read call the same
    /// mandatory synchronized recovery independently of startup success.
    pub fn recover_prior_session(&self) -> io::Result<bool> {
        let mut state = lock(&self.store)?;
        self.retry_resume(&mut state)?;
        self.retry_process_boundaries(&mut state)?;
        Ok(self.recover_capture(&mut state)?.pending())
    }
    pub fn retry_pending_capture_evidence(&self) -> io::Result<bool> {
        self.recover_prior_session()
    }
    /// IO preflight before opening the native microphone. Actual arm publication repeats
    /// this admission after native start succeeds; a pending bool alone is not capacity.
    pub fn preflight_capture_start(&self, continuing: Option<&CaptureSessionToken>) -> io::Result<()> {
        let mut state = lock(&self.store)?;
        self.retry_resume(&mut state)?;
        self.retry_process_boundaries(&mut state)?;
        if state.reserved_stop.is_some() { return Err(invalid("an accepted capture Stop still owns its drain")); }
        let pending = self.recover_capture(&mut state)?.require_capacity()?;
        if let Some(session) = continuing {
            let epoch = lock(&self.admission)?.epoch;
            if !Arc::ptr_eq(&session.owner, &self.owner) || session.epoch != epoch || !session.marker.armed ||
                self.read_session()? != Some(session.marker) {
                return Err(invalid("continuous capture no longer owns the exact armed marker"));
            }
        } else if pending.len() >= MAX_PENDING_CAPTURE_SESSIONS {
            return Err(invalid("no durable capacity for another interrupted capture session"));
        }
        Ok(())
    }

    pub fn record_capture_started(&self, continuous_restart: bool) -> io::Result<CaptureSessionToken> {
        let mut state = lock(&self.store)?;
        self.retry_resume(&mut state)?;
        self.retry_process_boundaries(&mut state)?;
        if state.reserved_stop.is_some() { return Err(invalid("an accepted capture Stop still owns its drain")); }
        let pending = self.recover_capture(&mut state)?.require_capacity()?;
        if let Some(marker) = self.read_session()?.filter(|m| m.armed && m.same_process(self.process)) {
            if continuous_restart {
                let (epoch, admitted) = {
                    let a = lock(&self.admission)?;
                    (a.epoch, a.admitted)
                };
                let resume = if admitted { None } else { Some(self.resume_targets(&mut state, &pending, Some(marker))?) };
                return Ok(CaptureSessionToken { owner: self.owner.clone(), epoch, marker, resume });
            }
            let now = self.platform.clock()?;
            self.append(&mut state, marker.provisional(now.wall_ms, "Capture restarted after an unresolved interruption"), false, false)?;
        }
        if pending.len() >= MAX_PENDING_CAPTURE_SESSIONS {
            return Err(invalid("no durable capacity for another interrupted capture session"));
        }
        let resume = self.resume_targets(&mut state, &pending, None)?;
        let now = self.platform.clock()?;
        let marker = SessionMarker {
            armed: true, pid: self.process.pid, process_started_elapsed: self.process.started_elapsed_ms,
            armed_wall: now.wall_ms.max(1), armed_elapsed: now.elapsed_ms,
            package_last_update: now.package_last_update_ms, boot_count: now.boot_count,
        };
        if marker.armed_elapsed < marker.process_started_elapsed { return Err(invalid("capture arm has contradictory elapsed clock")); }
        let epoch = {
            let mut a = lock(&self.admission)?;
            a.epoch = a.epoch.checked_add(1).ok_or_else(|| invalid("capture publication epoch overflow"))?;
            a.admitted = false;
            a.epoch
        };
        // Admission before the epoch transition still owns its exact timestamp.
        self.retry_resume(&mut state)?;
        if let Err(error) = self.dir.publish(SESSION, &encode_session(marker)?) {
            if error.publication_started {
                Self::queue_boundary(&mut state, ProcessRetry {
                    epoch, time: Some(now), description: "Capture session publication was interrupted".into(),
                    exact_marker: Some(marker), incident: None, retire: true,
                    retirement_attempted: false, accept_missing: false,
                });
                self.signal_history();
            }
            return Err(io::Error::other(error));
        }
        Ok(CaptureSessionToken { owner: self.owner.clone(), epoch, marker, resume: Some(resume) })
    }
    fn resume_targets(&self, state: &mut Store, pending: &[PendingCapture], continuing: Option<SessionMarker>)
        -> io::Result<ResumeTargets> {
        let continuing = continuing.map(|m| m.provisional(m.armed_wall, ""));
        Ok(ResumeTargets {
            pending_markers: pending.iter().filter(|p| p.resumed <= 0).map(|p| p.marker).collect(),
            history: self.history(state)?.into_iter().filter(|i| i.recovery_pending() &&
                !continuing.as_ref().is_some_and(|m| i.shares_capture_session(m))).collect(),
        })
    }
    pub fn discard_unadmitted_capture(&self, token: &mut CaptureSessionToken) { token.resume = None; }
    /// First accepted PCM only; nonblocking with respect to history/disk. A true result
    /// transfers exact resume targets to process lifetime; queue flush_capture_resume on IO.
    pub fn record_capture_admitted(&self, token: &mut CaptureSessionToken, resumed_at_ms: i64) -> io::Result<bool> {
        if !Arc::ptr_eq(&token.owner, &self.owner) { return Ok(false); }
        let mut a = lock(&self.admission)?;
        if token.epoch != a.epoch || a.admitted { return Ok(false); }
        let Some(resume) = token.resume.take() else { return Ok(false); };
        a.admitted = true;
        if resume.pending_markers.is_empty() && resume.history.is_empty() { return Ok(false); }
        a.resume = Some(AdmittedResume { pending_markers: resume.pending_markers, history: resume.history, at: resumed_at_ms });
        drop(a);
        self.signal_history();
        Ok(true)
    }
    pub fn flush_capture_resume(&self) -> io::Result<()> {
        let mut state = lock(&self.store)?;
        self.retry_resume(&mut state)
    }
    fn retry_resume(&self, state: &mut Store) -> io::Result<()> {
        let Some(resume) = lock(&self.admission)?.resume.clone() else { return Ok(()); };
        if !resume.pending_markers.is_empty() {
            let mut pending = self.read_pending(state)?;
            let mut found = false;
            for p in &mut pending {
                if resume.pending_markers.contains(&p.marker) {
                    found = true;
                    if p.resumed <= 0 { p.resumed = resume.at; }
                }
            }
            if found { self.write_pending(&pending)?; }
        }
        let mut rows = self.history(state)?;
        let mut indices: BTreeSet<_> = resume.history.iter().filter_map(|target| mutation_index(&rows, target)).collect();
        for m in resume.pending_markers {
            let target = m.provisional(m.armed_wall, "");
            indices.extend(rows.iter().enumerate().filter_map(|(index, r)| r.shares_capture_session(&target).then_some(index)));
        }
        let mut updated = false;
        for i in indices {
            if rows[i].recovery_pending() && resume.at >= rows[i].occurred_at {
                rows[i].resumed_at = resume.at;
                updated = true;
            }
        }
        if updated { self.write_history(state, &rows)?; self.signal_history(); }
        lock(&self.admission)?.resume = None;
        Ok(())
    }

    fn retry_process_boundaries(&self, state: &mut Store) -> io::Result<()> {
        while let Some(mut p) = state.boundaries.pop_front() {
            if let Err(error) = self.persist_boundary(state, &mut p) {
                state.boundaries.push_front(p);
                return Err(error);
            }
        }
        Ok(())
    }
    fn queue_boundary(state: &mut Store, incoming: ProcessRetry) -> bool {
        if let Some(earlier) = state.boundaries.iter_mut().find(|p|
            p.epoch == incoming.epoch && p.exact_marker == incoming.exact_marker) {
            let changed = incoming.retire && !earlier.retire || incoming.accept_missing && !earlier.accept_missing ||
                incoming.retirement_attempted && !earlier.retirement_attempted || earlier.time.is_none() && incoming.time.is_some();
            earlier.retire |= incoming.retire;
            earlier.accept_missing |= incoming.accept_missing;
            earlier.retirement_attempted |= incoming.retirement_attempted;
            if earlier.time.is_none() { earlier.time = incoming.time; }
            if earlier.incident.is_none() && incoming.incident.is_some() {
                earlier.incident = earlier.exact_marker.zip(earlier.time).map(|(marker, time)|
                    marker.provisional(time.wall_ms, &earlier.description));
            }
            changed
        } else { state.boundaries.push_back(incoming); true }
    }
    fn persist_boundary(&self, state: &mut Store, retry: &mut ProcessRetry) -> io::Result<()> {
        if lock(&self.admission)?.epoch != retry.epoch { return Ok(()); }
        let time = match retry.time {
            Some(time) => time,
            None => { let time = self.platform.clock()?; retry.time = Some(time); time }
        };
        // A known failed Stop owns history even if its uncertain disarm cannot be read.
        let current = match self.read_session() {
            Err(error) if retry.incident.is_none() && !retry.accept_missing => return Err(error),
            result => result,
        };
        let observed = current.as_ref().ok().copied().flatten();
        let eligible = |m: SessionMarker| m.armed && m.same_process(self.process) &&
            m.armed_elapsed >= self.process.started_elapsed_ms && m.armed_elapsed <= time.elapsed_ms &&
            (m.boot_count < 0 || time.boot_count < 0 || m.boot_count == time.boot_count);
        if retry.incident.is_none() {
            let candidate = if retry.accept_missing { retry.exact_marker } else { observed };
            let Some(marker) = candidate.filter(|&m| eligible(m) && retry.exact_marker.is_none_or(|p| p == m)) else {
                if observed.is_none() && retry.retire { current?; self.retire_file(SESSION)?; }
                return Ok(());
            };
            retry.exact_marker = Some(marker);
            retry.incident = Some(marker.provisional(time.wall_ms, &retry.description));
        }
        // Resolve an unowned queued boundary against the observed current arm before
        // coalescing. Never wildcard-merge an unresolved boundary with an arbitrary token.
        if let Some(marker) = retry.exact_marker {
            let mut index = 0;
            while index < state.boundaries.len() {
                let other = &state.boundaries[index];
                let other_time = other.time.unwrap_or(time);
                let proved = other.exact_marker == Some(marker) || other.exact_marker.is_none() &&
                    observed == Some(marker) && marker.armed && marker.same_process(self.process) &&
                    marker.armed_elapsed >= self.process.started_elapsed_ms && marker.armed_elapsed <= other_time.elapsed_ms &&
                    (marker.boot_count < 0 || other_time.boot_count < 0 || marker.boot_count == other_time.boot_count);
                if other.epoch == retry.epoch && proved {
                    let other = state.boundaries.remove(index).expect("queued boundary index");
                    retry.retire |= other.retire;
                    retry.accept_missing |= other.accept_missing;
                    retry.retirement_attempted |= other.retirement_attempted;
                } else { index += 1; }
            }
        }
        self.append(state, retry.incident.as_ref().expect("resolved exact interruption").clone(), false, false)?;
        if !retry.retire { return current.map(|_| ()); }
        let Some(marker) = retry.exact_marker else { return Ok(()); };
        match current? {
            Some(m) if m == marker => {
                retry.retirement_attempted = true;
                self.retire_file(SESSION)
            }
            Some(m) if (retry.retirement_attempted || retry.accept_missing) && m == (SessionMarker { armed: false, ..marker }) =>
                self.retire_file(SESSION),
            None if retry.retirement_attempted || retry.accept_missing => self.retire_file(SESSION),
            _ => Ok(()),
        }
    }
    fn boundary(&self, state: &mut Store, description: &str, retire: bool,
        marker: Option<SessionMarker>, accept_missing: bool) -> io::Result<()> {
        let retry = ProcessRetry {
            epoch: lock(&self.admission)?.epoch, time: None, description: description.to_owned(), exact_marker: marker,
            incident: None,
            retire, retirement_attempted: false, accept_missing,
        };
        if Self::queue_boundary(state, retry) { self.signal_history(); }
        self.retry_process_boundaries(state)
    }
    /// Generic Service teardown never disarms an actual capture. Pending explicit Stop owns
    /// its own seal and failure reporting instead.
    pub fn record_capture_service_stopped(&self, description: &str) -> io::Result<()> {
        let mut state = lock(&self.store)?;
        if state.reserved_stop.is_some() { return Ok(()); }
        self.boundary(&mut state, description, false, None, false)
    }
    pub fn record_owned_service_stop(&self, token: &CaptureSessionToken, description: &str) -> io::Result<()> {
        let mut state = lock(&self.store)?;
        let current_epoch = lock(&self.admission)?.epoch;
        if state.reserved_stop.is_none() && Arc::ptr_eq(&token.owner, &self.owner) && current_epoch == token.epoch {
            self.boundary(&mut state, description, false, Some(token.marker), false)?;
        }
        Ok(())
    }
    pub fn record_capture_interrupted(&self, description: &str) -> io::Result<()> {
        let mut state = lock(&self.store)?;
        if state.reserved_stop.is_some() { return Err(invalid("accepted Stop drain owns interruption reporting")); }
        self.boundary(&mut state, description, true, None, false)
    }

    /// Reserve before sealing; the exact marker remains armed until complete_known_capture_stop.
    pub fn begin_known_capture_stop(&self) -> io::Result<KnownCaptureStopToken> {
        self.begin_capture_stop(None)
    }
    /// The active capture must hand its exact marker/epoch into Stop admission. An
    /// actor without this token may repair intent but cannot disarm a previous arm.
    pub fn begin_owned_capture_stop(&self, session: &CaptureSessionToken) -> io::Result<KnownCaptureStopToken> {
        self.begin_capture_stop(Some(session))
    }
    fn begin_capture_stop(&self, session: Option<&CaptureSessionToken>) -> io::Result<KnownCaptureStopToken> {
        let mut state = lock(&self.store)?;
        let epoch = lock(&self.admission)?.epoch;
        if session.is_some_and(|s| !Arc::ptr_eq(&s.owner, &self.owner) || s.epoch != epoch) {
            return Err(invalid("capture Stop session was superseded"));
        }
        self.retry_process_boundaries(&mut state)?;
        if state.reserved_stop.is_some() { return Err(invalid("capture Stop already reserved")); }
        let mut marker = self.read_session()?;
        let now = self.platform.clock()?;
        if marker.is_some_and(|m| m.armed && (!m.same_process(self.process) || self.rebooted(m, now))) {
            self.recover_capture(&mut state)?.require_capacity()?;
            marker = self.read_session()?;
        }
        if marker.is_some_and(|m| m.armed && (!m.same_process(self.process) || self.rebooted(m, now))) {
            return Err(invalid("capture Stop cannot own a prior process marker"));
        }
        match session {
            Some(session) if marker != Some(session.marker) || !session.marker.armed =>
                return Err(invalid("capture Stop no longer owns the exact armed marker")),
            None if marker.is_some_and(|m| m.armed) =>
                return Err(invalid("capture Stop requires the live armed-session owner")),
            _ => (),
        }
        state.stop_issued = state.stop_issued.checked_add(1).ok_or_else(|| invalid("capture Stop identity overflow"))?;
        state.reserved_stop = Some(state.stop_issued);
        Ok(KnownCaptureStopToken { owner: self.owner.clone(), epoch,
            reserved_id: state.stop_issued, marker, retirement_attempted: false })
    }
    fn owns_stop(&self, state: &Store, token: &KnownCaptureStopToken) -> io::Result<bool> {
        Ok(Arc::ptr_eq(&self.owner, &token.owner) && state.reserved_stop == Some(token.reserved_id) &&
            lock(&self.admission)?.epoch == token.epoch)
    }
    /// Use only when command admission is rolled back and this drain was never accepted.
    pub fn abandon_unaccepted_stop(&self, token: KnownCaptureStopToken) -> io::Result<bool> {
        let mut state = lock(&self.store)?;
        if token.retirement_attempted || !self.owns_stop(&state, &token)? { return Ok(false); }
        state.reserved_stop = None;
        Ok(true)
    }
    fn stop_marker_matches(token: &KnownCaptureStopToken, marker: Option<SessionMarker>) -> bool {
        marker == token.marker || token.retirement_attempted && token.marker.is_some_and(|old|
            marker.is_none() || marker == Some(SessionMarker { armed: false, ..old }))
    }
    pub fn complete_known_capture_stop(&self, token: &mut KnownCaptureStopToken) -> KnownCaptureStopResult {
        let mut complete = || -> io::Result<KnownCaptureStopResult> {
            let mut state = lock(&self.store)?;
            if !self.owns_stop(&state, token)? { return Ok(KnownCaptureStopResult::Superseded); }
            self.retry_process_boundaries(&mut state)?;
            let marker = self.read_session()?;
            if !Self::stop_marker_matches(token, marker) {
                state.reserved_stop = None;
                return Ok(KnownCaptureStopResult::Superseded);
            }
            token.retirement_attempted = true;
            let retired = match marker {
                Some(m) => self.write_session(SessionMarker { armed: false, ..m }),
                None => self.retire_file(SESSION),
            };
            match retired {
                Ok(()) => { state.reserved_stop = None; Ok(KnownCaptureStopResult::Durable) }
                Err(first) if marker.is_some_and(|m| m.armed) => {
                    if self.retire_file(SESSION).is_ok() {
                        state.reserved_stop = None;
                        return Ok(KnownCaptureStopResult::Durable);
                    }
                    if let Some(marker) = marker {
                        if self.write_session(marker).is_ok() { return Ok(KnownCaptureStopResult::FailedRearmed(first)); }
                    }
                    Ok(KnownCaptureStopResult::FailedUncertain(first))
                }
                Err(error) => Ok(KnownCaptureStopResult::FailedUncertain(error)),
            }
        };
        complete().unwrap_or_else(KnownCaptureStopResult::FailedUncertain)
    }
    /// A failed seal or disarm may not become a clean Stop. This terminal transfers its exact
    /// original evidence to the retry owner before freeing the pending Stop reservation.
    pub fn record_known_stop_failure(&self, token: &KnownCaptureStopToken, description: &str) -> io::Result<bool> {
        let mut state = lock(&self.store)?;
        if !self.owns_stop(&state, token)? { return Ok(false); }
        if let Some(marker) = token.marker.filter(|m| m.armed && m.same_process(self.process)) {
            let queued = Self::queue_boundary(&mut state, ProcessRetry {
                epoch: token.epoch, time: None, description: description.to_owned(), exact_marker: Some(marker),
                incident: None, retire: true,
                retirement_attempted: token.retirement_attempted, accept_missing: true,
            });
            if queued { self.signal_history(); }
        }
        // No fallible operation precedes transfer of this exact failed Stop.
        state.reserved_stop = None;
        self.retry_process_boundaries(&mut state)?;
        Ok(true)
    }
    pub fn record_automatic_stop_failure(&self, token: &CaptureSessionToken, description: &str) -> io::Result<()> {
        let mut state = lock(&self.store)?;
        if state.reserved_stop.is_some() { return Err(invalid("accepted Stop drain owns interruption reporting")); }
        let current_epoch = lock(&self.admission)?.epoch;
        if Arc::ptr_eq(&token.owner, &self.owner) && current_epoch == token.epoch {
            self.boundary(&mut state, description, true, Some(token.marker), false)?;
        }
        Ok(())
    }

    fn read_process(&self, state: &mut Store) -> io::Result<Option<ProcessWire>> {
        let observed = self.dir.read_with(PROCESS, |reader, length| decode_process_stream(reader, length))?;
        let Some(retry) = state.process_retry.as_ref() else { return Ok(observed); };
        let proof = observed.as_ref().map(|wire| wire.digest);
        if proof != retry.old && proof != Some(retry.digest) {
            return Err(invalid("app process ownership changed during publication recovery"));
        }
        self.dir.publish_checked(PROCESS, &retry.target, |current| {
            let proof = current.map(|(reader, length)| decode_process_stream(reader, length).map(|wire| wire.digest)).transpose()?;
            if proof != retry.old && proof != Some(retry.digest) {
                return Err(invalid("app process ownership changed during publication recovery"));
            }
            Ok(())
        }).map_err(io::Error::other)?;
        let wire = decode_process_stream(&mut retry.target.as_slice(), retry.target.len() as u64)?;
        state.process_retry = None;
        Ok(Some(wire))
    }
    fn write_process(&self, state: &mut Store, process: &ProcessState, expected: Option<[u8; 32]>) -> io::Result<[u8; 32]> {
        let target = encode_process(process)?;
        let mut hash = crate::audio::Sha256::new();
        hash.update(&target);
        let digest = hash.finish();
        match self.dir.publish_checked(PROCESS, &target, |current| {
            let proof = current.map(|(reader, length)| decode_process_stream(reader, length).map(|wire| wire.digest)).transpose()?;
            if proof != expected { return Err(invalid("app process changed since the decoded ownership snapshot")); }
            Ok(())
        }) {
            Ok(_) => Ok(digest),
            Err(error) => {
                if error.publication_started { state.process_retry = Some(ProcessPublication { old: expected, target, digest }); }
                Err(io::Error::other(error))
            }
        }
    }
    /// The bounded stopped-app diagnostics lane does not own or evict armed-capture evidence.
    pub fn recover_unexpected_process_exit(&self) -> io::Result<bool> {
        self.recover_process(&mut *lock(&self.store)?)
    }
    fn recover_process(&self, state: &mut Store) -> io::Result<bool> {
        if !self.process.supports_exit_evidence { return Ok(false); }
        let current = AppMarker { pid: self.process.pid, started_wall: self.process.started_wall_ms };
        let previous = self.read_process(state)?;
        let mut proof = previous.as_ref().map(|wire| wire.digest);
        let mut process = previous.as_ref().map(|wire| wire.process.clone())
            .unwrap_or(ProcessState { current, pending: Vec::new(), oversized: false });
        if process.current != current {
            let old = PendingAppExit { marker: process.current, ended_by: current.started_wall };
            if !process.pending.contains(&old) {
                if process.pending.len() < MAX_PENDING_APP_PROCESSES {
                    process.pending.push(old);
                } else if let Some((index, oldest)) = process.pending.iter().enumerate().min_by_key(|(_, p)| p.age()) {
                    if old.age() > oldest.age() { process.pending.remove(index); process.pending.push(old); }
                }
            }
            process.current = current;
        }
        if previous.as_ref().map(|wire| &wire.process) != Some(&process) || process.oversized {
            process.oversized = false;
            proof = Some(self.write_process(state, &process, proof)?);
        }
        if process.pending.is_empty() {
            state.app_cursor = 0;
            return Ok(false);
        }
        let mut next = state.app_cursor % process.pending.len();
        let mut retired = BTreeSet::new();
        for _ in 0..process.pending.len().min(8) {
            let index = next;
            next = (next + 1) % process.pending.len();
            let owner = process.pending[index];
            if let Some(e) = self.find_exit(owner.marker.pid, owner.marker.started_wall, owner.ended_by) {
                if unexpected_app_exit(e.reason, e.status) {
                    let existing = self.history(state)?;
                    let duplicate = existing.iter().any(|i| i.kind == IncidentKind::UnexpectedError && i.pid == e.pid &&
                        (i.process_started_at <= 0 || i.process_started_at == owner.marker.started_wall) &&
                        i.description.as_ref().is_some_and(|d| d.starts_with("Uncaught exception on ")) &&
                        i.occurred_at.abs_diff(e.timestamp_ms) <= 10_000);
                    if duplicate {
                        // An observed row whose directory sync failed is not sufficient authority.
                        self.write_history(state, &existing)?;
                    } else {
                        let description = e.description.as_deref().and_then(|s| IncidentDescription::from_text(kotlin_trim(s)))
                            .or_else(|| IncidentDescription::from_text("Previous app process ended unexpectedly"));
                        self.append(state, RecordingIncident {
                            pid: e.pid, process_started_at: owner.marker.started_wall, description,
                            exit_reason: e.reason, exit_status: e.status, importance: e.importance,
                            pss_kb: e.pss_kb, rss_kb: e.rss_kb,
                            ..RecordingIncident::new(IncidentKind::UnexpectedError, e.timestamp_ms)
                        }, true, false)?;
                    }
                }
                retired.insert(index);
            }
        }
        if !retired.is_empty() {
            process.pending = process.pending.into_iter().enumerate()
                .filter_map(|(index, p)| (!retired.contains(&index)).then_some(p)).collect();
            self.write_process(state, &process, proof)?;
        }
        state.app_cursor = next - retired.range(..next).count();
        Ok(!process.pending.is_empty())
    }

    fn compact(&self, state: &mut Store, rows: &mut Vec<RecordingIncident>, incoming: &RecordingIncident) -> io::Result<()> {
        if !rows.iter().any(RecordingIncident::deleted) { return Ok(()); }
        let session = self.read_session()?.filter(|m| m.armed);
        let pending = self.read_pending(state)?;
        let process = self.read_process(state)?;
        if process.as_ref().is_some_and(|p| p.process.oversized) {
            // Eviction of legacy app owners must be durably committed before this owner
            // snapshot can authorize pruning any tombstone.
            let Some(mut process) = process else { return Ok(()); };
            process.process.oversized = false;
            self.write_process(state, &process.process, Some(process.digest))?;
            return self.compact(state, rows, incoming);
        }
        let observations = lock(&self.observations)?;
        rows.retain(|i| {
            if !i.deleted() || i.reference_matches(incoming) { return true; }
            let retry_matches = state.boundaries.iter()
                .any(|p| p.incident.as_ref().is_some_and(|p| i.reference_matches(p)));
            if retry_matches { return true; }
            match i.kind {
                IncidentKind::CaptureInputObservation =>
                    observations.pending.values().any(|p| i.reference_matches(&p.incident)),
                IncidentKind::UnexpectedShutdown => session.into_iter().chain(pending.iter().map(|p| p.marker)).any(|m| {
                    if i.has_capture_session() { i.shares_capture_session(&m.provisional(m.armed_wall, "")) }
                    else { i.occurred_at >= m.armed_wall }
                }),
                IncidentKind::UnexpectedError => {
                    let Some(wire) = process.as_ref() else { return false; };
                    let p = &wire.process;
                    p.pending.iter().any(|o| (i.pid <= 0 || i.pid == o.marker.pid) &&
                        (i.process_started_at <= 0 || i.process_started_at == o.marker.started_wall)) ||
                        ((i.pid <= 0 || i.pid == p.current.pid) && if i.pid <= 0 {
                            i.occurred_at >= p.current.started_wall
                        } else if i.exit_reason != 0 {
                            i.process_started_at <= 0 || i.process_started_at == p.current.started_wall
                        } else {
                            i.description.as_ref().is_some_and(|d| d.starts_with("Uncaught exception on ")) &&
                                i.occurred_at >= p.current.started_wall.saturating_sub(10_000).max(0)
                        })
                }
            }
        });
        Ok(())
    }
    /// One history transaction owns the exact incoming record and its preserved raw identity.
    fn append(&self, state: &mut Store, incident: RecordingIncident, observed: bool, existing_only: bool) -> io::Result<()> {
        let previous = self.history(state)?;
        let mut rows = previous.clone();
        // Failure to obtain a complete replay-owner snapshot cannot authorize compaction.
        let _ = self.compact(state, &mut rows, &incident);
        let index = rows.iter().position(|r| r.kind == incident.kind && r.shares_capture_session(&incident))
            .or_else(|| mutation_index(&rows, &incident));
        if let Some(index) = index {
            rows[index] = rows[index].merge(&incident, observed);
        } else {
            if existing_only { return Ok(()); }
            rows.push(incident);
        }
        rows.sort_by_key(|r| r.occurred_at);
        let mut visible = rows.iter().filter(|r| !r.deleted()).count();
        if visible > MAX_VISIBLE_INCIDENTS {
            rows.retain(|r| {
                if r.deleted() || visible <= MAX_VISIBLE_INCIDENTS { return true; }
                visible -= 1;
                false
            });
        }
        // Re-prove an identical append as well: another process may have died after rename.
        self.write_history(state, &rows)?;
        if rows != previous { self.signal_history(); }
        Ok(())
    }

    /// Call only for unexpected faults, not modeled failures (permission/lifecycle/cancel).
    /// The caller supplies its bounded source/cause/frame diagnostic, including any uncaught prefix.
    pub fn record_unexpected_error(&self, description: &str) -> io::Result<()> {
        let mut state = lock(&self.store)?;
        let now = self.platform.clock()?.wall_ms.max(1);
        let at = if state.last_error >= now { state.last_error.checked_add(1).unwrap_or(now) } else { now };
        state.last_error = at;
        self.append(&mut state, RecordingIncident {
            pid: self.process.pid, process_started_at: self.process.started_wall_ms,
            description: IncidentDescription::from_text(description),
            ..RecordingIncident::new(IncidentKind::UnexpectedError, at)
        }, false, false)
    }
    /// All read retries use this barrier; the platform performs one serial process-owned IO
    /// call, formats it off main, and rejects out-of-date results before presentation.
    pub fn read_history(&self) -> io::Result<IncidentHistorySnapshot> {
        let mut state = lock(&self.store)?;
        // A memory-only admission can race disk recovery; never bless old rows with its revision.
        let revision = self.revision();
        self.retry_resume(&mut state)?;
        self.retry_process_boundaries(&mut state)?;
        let capture = self.recover_capture(&mut state)?.pending();
        let app = self.recover_process(&mut state)?;
        let mut incidents = self.history(&mut state)?;
        incidents.retain(|row| !row.deleted());
        incidents.sort_by_key(|row| std::cmp::Reverse(row.occurred_at));
        let mut ongoing = BTreeMap::new();
        let observations = lock(&self.observations)?;
        for row in &mut incidents {
            if row.kind == IncidentKind::CaptureInputObservation && row.resumed_at == 0 {
                let live = observations.pending.get(&row.observation_id)
                    .filter(|p| row.reference_matches(&p.incident) && p.ended_at.is_none())
                    .and_then(|p| p.started_elapsed);
                if let Some(elapsed) = live { ongoing.insert(row.observation_id, elapsed); }
                else { row.resumed_at = -1; }
            }
        }
        if state.history_refresh_pending {
            state.history_refresh_pending = false;
            self.signal_history();
        }
        Ok(IncidentHistorySnapshot { revision, incidents,
            ongoing_observations: ongoing, pending_capture_evidence: capture, pending_app_evidence: app })
    }
    /// Passed as owned work to the process queue at acceptance; never capture an Activity.
    pub fn apply_history_mutation(&self, mutation: HistoryMutation) -> io::Result<bool> {
        let mut state = lock(&self.store)?;
        let mut rows = self.history(&mut state)?;
        match mutation {
            HistoryMutation::Toggle { incident, at_ms } => {
                let Some(index) = mutation_index(&rows, &incident) else { return Ok(false); };
                let row = &mut rows[index];
                if row.deleted() { return Ok(false); }
                row.acknowledged_at = if row.acknowledged() { 0 } else { at_ms.max(1) };
            }
            HistoryMutation::Delete(targets) => {
                let indices: BTreeSet<_> = targets.iter().filter_map(|target| mutation_index(&rows, target)).collect();
                if indices.is_empty() { return Ok(false); }
                for index in indices { rows[index].acknowledged_at = i64::MIN; }
            }
        }
        self.write_history(&mut state, &rows)?;
        self.signal_history();
        Ok(true)
    }
}

pub fn unexpected_app_exit(reason: i32, status: i32) -> bool {
    matches!(reason, 4 | 5 | 6 | 7 | 18) || (reason == 2 && matches!(status, 4 | 6 | 7 | 8 | 11))
}

#[derive(Debug, Clone, Copy)]
pub enum CaptureInputObservationReason { PolicySilenced, InputRestarted }
impl CaptureInputObservationReason {
    pub const fn description(self) -> &'static str {
        match self {
            Self::PolicySilenced => "Microphone input silenced by Android",
            Self::InputRestarted => "Audio input disconnected and was restarted",
        }
    }
}
#[derive(Debug, Clone)]
pub struct CaptureObservationToken { owner: Arc<()>, id: i64 }
#[derive(Default)]
struct ObservationState { next: i64, pending: BTreeMap<i64, Observation> }
#[derive(Clone)]
struct Observation {
    incident: RecordingIncident,
    started_elapsed: Option<i64>,
    ended_at: Option<i64>,
    wrote_open: bool,
    publication_started: bool,
    failures: u8,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CaptureObservationProgress { Finished, AwaitingEnd }
#[derive(Debug)]
pub struct CaptureObservationError { pub error: io::Error, pub retry_after_ms: Option<u64> }
impl<P: IncidentPlatform> RecordingIncidentStore<P> {
    /// Memory-only, bounded admission from the audio or native input-owner callback.
    /// The caller dispatches accepted persistence to its serial observation worker.
    pub fn admit_capture_observation(&self, wall_ms: i64, reason: CaptureInputObservationReason,
        duration_start_elapsed: Option<i64>) -> io::Result<CaptureObservationToken> {
        if duration_start_elapsed.is_some_and(|n| n < 0) { return Err(invalid("invalid observation start clock")); }
        let mut owner = lock(&self.observations)?;
        if owner.pending.len() >= 64 { return Err(invalid("pending microphone observation capacity exhausted")); }
        let id = owner.next.checked_add(1).ok_or_else(|| invalid("incident observation identity overflow"))?;
        owner.next = id;
        owner.pending.insert(id, Observation {
            incident: RecordingIncident {
                pid: self.process.pid, process_started_at: self.process.started_wall_ms, observation_id: id,
                resumed_at: if duration_start_elapsed.is_some() { 0 } else { -1 },
                description: IncidentDescription::from_text(reason.description()),
                ..RecordingIncident::new(IncidentKind::CaptureInputObservation, wall_ms.max(1))
            },
            started_elapsed: duration_start_elapsed, ended_at: None, wrote_open: false, publication_started: false, failures: 0,
        });
        Ok(CaptureObservationToken { owner: self.owner.clone(), id })
    }
    /// end_elapsed == -1 settles a missing restoration boundary without inventing a duration.
    pub fn end_capture_observation(&self, token: &CaptureObservationToken, end_elapsed: i64) -> io::Result<bool> {
        if !Arc::ptr_eq(&token.owner, &self.owner) { return Ok(false); }
        let mut owner = lock(&self.observations)?;
        let Some(p) = owner.pending.get_mut(&token.id) else { return Ok(false); };
        let Some(start) = p.started_elapsed else { return Ok(false); };
        if p.ended_at.is_some() { return Ok(false); }
        p.ended_at = Some(if end_elapsed < start { -1 } else { p.incident.occurred_at.saturating_add(end_elapsed - start) });
        self.signal_history();
        Ok(true)
    }
    pub fn persist_capture_observation(&self, token: &CaptureObservationToken)
        -> Result<CaptureObservationProgress, CaptureObservationError> {
        let fatal = |error| CaptureObservationError { error, retry_after_ms: None };
        if !Arc::ptr_eq(&token.owner, &self.owner) { return Ok(CaptureObservationProgress::Finished); }
        let mut state = lock(&self.store).map_err(fatal)?;
        let Some(pending) = lock(&self.observations).map_err(fatal)?.pending.get(&token.id).cloned()
            else { return Ok(CaptureObservationProgress::Finished); };
        if pending.wrote_open && pending.ended_at.is_none() { return Ok(CaptureObservationProgress::AwaitingEnd); }
        let mut row = pending.incident.clone();
        if let Some(end) = pending.ended_at { row.resumed_at = end; }
        // Settle an unrelated publication first so its retry flag never hides whether this
        // observation's own exact payload reached rename.
        let settled = if state.history_retry.is_some() { self.history(&mut state).map(|_| ()) } else { Ok(()) };
        let write_was_eligible = settled.is_ok();
        let result = settled.and_then(|()| if pending.wrote_open {
            (|| {
                let mut rows = self.history(&mut state)?;
                if let Some(index) = mutation_index(&rows, &row) {
                    if !rows[index].deleted() && (rows[index].resumed_at == 0 || rows[index].resumed_at == row.resumed_at) {
                        rows[index].resumed_at = row.resumed_at;
                        self.write_history(&mut state, &rows)?;
                        self.signal_history();
                    }
                }
                Ok(())
            })()
        } else { self.append(&mut state, row, false, pending.publication_started) });
        let mut owner = lock(&self.observations).map_err(fatal)?;
        let Some(live) = owner.pending.get_mut(&token.id) else { return Ok(CaptureObservationProgress::Finished); };
        match result {
            Err(error) => {
                if write_was_eligible && state.history_retry.is_some() { live.publication_started = true; }
                live.failures += 1;
                let retry_after_ms = match live.failures { 1 => Some(100), 2 => Some(500), _ => None };
                if retry_after_ms.is_none() { owner.pending.remove(&token.id); }
                Err(CaptureObservationError { error, retry_after_ms })
            }
            Ok(()) if pending.started_elapsed.is_some() && pending.ended_at.is_none() => {
                live.wrote_open = true;
                live.failures = 0;
                Ok(CaptureObservationProgress::AwaitingEnd)
            }
            Ok(()) => {
                owner.pending.remove(&token.id);
                Ok(CaptureObservationProgress::Finished)
            }
        }
    }
}
