//! Process-owned incident history and capture evidence, compatible with deployed Android files.
mod codec;
mod presentation;
mod store;
pub use presentation::*;
pub use store::*;

use std::io;

pub const MAX_PENDING_CAPTURE_SESSIONS: usize = 128;
pub const MAX_VISIBLE_INCIDENTS: usize = 128;
pub const MAX_HISTORY_RECORDS: usize = MAX_VISIBLE_INCIDENTS * 2 + MAX_PENDING_CAPTURE_SESSIONS + 4;
const MAX_PENDING_APP_PROCESSES: usize = 32;
const MAX_DESCRIPTION_UNITS: usize = 384;
const EXIT_EVIDENCE_PENDING: &str = "Recording process ended while capture was running; exit evidence pending";

fn invalid(message: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, message) }
// Kotlin Char.isWhitespace is Java isWhitespace OR isSpaceChar (not Unicode NEL).
fn kotlin_whitespace(unit: u16) -> bool {
    matches!(unit, 0x0009..=0x000d | 0x001c..=0x0020 | 0x00a0 | 0x1680 |
        0x2000..=0x200a | 0x2028..=0x2029 | 0x202f | 0x205f | 0x3000)
}
fn kotlin_trim(value: &str) -> &str {
    value.trim_matches(|c: char| u16::try_from(u32::from(c)).is_ok_and(kotlin_whitespace))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum IncidentKind { UnexpectedShutdown = 1, UnexpectedError = 2, CaptureInputObservation = 3 }

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct IncidentDescription(Vec<u16>);
impl IncidentDescription {
    pub fn from_text(value: &str) -> Option<Self> {
        if value.encode_utf16().all(kotlin_whitespace) { return None; }
        Some(Self(value.encode_utf16().take(MAX_DESCRIPTION_UNITS).collect()))
    }
    pub fn utf16(&self) -> &[u16] { &self.0 }
    pub fn display(&self) -> String { String::from_utf16_lossy(&self.0) }
    fn is(&self, value: &str) -> bool { self.0.iter().copied().eq(value.encode_utf16()) }
    fn starts_with(&self, value: &str) -> bool {
        let mut units = self.0.iter().copied();
        value.encode_utf16().all(|unit| units.next() == Some(unit))
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RecordingIncident {
    pub occurred_at: i64,
    pub resumed_at: i64,
    pub acknowledged_at: i64,
    pub kind: IncidentKind,
    pub exit_reason: i32,
    pub exit_status: i32,
    pub pid: i32,
    pub importance: i32,
    pub pss_kb: i64,
    pub rss_kb: i64,
    pub process_started_at: i64,
    pub capture_armed_at: i64,
    pub description: Option<IncidentDescription>,
    pub observation_id: i64,
}
impl RecordingIncident {
    pub fn new(kind: IncidentKind, occurred_at: i64) -> Self {
        Self {
            kind, occurred_at, resumed_at: -1, acknowledged_at: 0, exit_reason: 0,
            exit_status: i32::MIN, pid: 0, importance: i32::MIN, pss_kb: -1, rss_kb: -1,
            process_started_at: -1, capture_armed_at: -1, description: None, observation_id: 0,
        }
    }
    pub fn deleted(&self) -> bool { self.acknowledged_at == i64::MIN }
    pub fn acknowledged(&self) -> bool { self.acknowledged_at > 0 }
    pub fn recovery_pending(&self) -> bool { self.kind == IncidentKind::UnexpectedShutdown && self.resumed_at == 0 }
    pub fn observed_exit(&self) -> bool { self.exit_reason != 0 || self.exit_status != i32::MIN }
    fn has_capture_session(&self) -> bool { self.pid > 0 && self.capture_armed_at > 0 }
    pub fn shares_capture_session(&self, other: &Self) -> bool {
        self.kind != IncidentKind::CaptureInputObservation && other.kind != IncidentKind::CaptureInputObservation &&
            self.has_capture_session() && self.pid == other.pid && self.capture_armed_at == other.capture_armed_at &&
            (self.process_started_at <= 0 || other.process_started_at <= 0 || self.process_started_at == other.process_started_at)
    }
    pub fn reference_matches(&self, target: &Self) -> bool {
        if self.kind != target.kind { return false; }
        if self.kind == IncidentKind::CaptureInputObservation {
            return self.pid == target.pid && self.process_started_at == target.process_started_at &&
                self.observation_id > 0 && self.observation_id == target.observation_id;
        }
        if self.shares_capture_session(target) { return true; }
        if self.kind == IncidentKind::UnexpectedError &&
            ((self.pid > 0 && target.pid > 0 && self.pid != target.pid) ||
                (self.process_started_at > 0 && target.process_started_at > 0 && self.process_started_at != target.process_started_at)) {
            return false;
        }
        !(self.has_capture_session() && target.has_capture_session()) && self.occurred_at == target.occurred_at
    }
    fn merge(&self, incoming: &Self, observed: bool) -> Self {
        let incoming_evidence = observed || incoming.observed_exit();
        let use_incoming = (incoming.exit_reason != 0 && self.exit_reason == 0) ||
            (incoming_evidence && !self.observed_exit());
        let mut base = if use_incoming { incoming.clone() } else { self.clone() };
        if !(if use_incoming { incoming_evidence } else { self.observed_exit() }) && base.description.is_none() {
            base.description = self.description.clone().or_else(|| incoming.description.clone());
        }
        base.occurred_at = self.occurred_at.min(incoming.occurred_at);
        base.resumed_at = if self.resumed_at > 0 { self.resumed_at } else { incoming.resumed_at };
        if self.acknowledged() || self.deleted() { base.acknowledged_at = self.acknowledged_at; }
        // Enrichment must not drop an identity that was absent from the legacy side.
        if base.process_started_at <= 0 { base.process_started_at = self.process_started_at.max(incoming.process_started_at); }
        if base.capture_armed_at <= 0 { base.capture_armed_at = self.capture_armed_at.max(incoming.capture_armed_at); }
        if base.pid <= 0 { base.pid = self.pid.max(incoming.pid); }
        base
    }
}
fn mutation_index(rows: &[RecordingIncident], target: &RecordingIncident) -> Option<usize> {
    let mut matches = rows.iter().enumerate().filter(|(_, r)| r.reference_matches(target));
    let first = matches.next()?;
    if matches.clone().next().is_none() { return Some(first.0); }
    let exact = |r: &RecordingIncident| r.pid == target.pid && r.process_started_at == target.process_started_at &&
        r.capture_armed_at == target.capture_armed_at && r.occurred_at == target.occurred_at;
    let mut matches = std::iter::once(first).chain(matches).filter(|(_, r)| exact(r));
    let found = matches.next()?.0;
    matches.next().is_none().then_some(found)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ProcessIdentity {
    pub pid: i32,
    pub started_elapsed_ms: i64,
    /// Sample once per process, not at each Activity recreation or wall-clock change.
    pub started_wall_ms: i64,
    pub supports_exit_evidence: bool,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct IncidentClock {
    pub wall_ms: i64,
    pub elapsed_ms: i64,
    /// Optional Android BOOT_COUNT uses -1 if absent.
    pub boot_count: i32,
    pub package_last_update_ms: i64,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProcessExitEvidence {
    pub pid: i32, pub timestamp_ms: i64, pub reason: i32, pub status: i32,
    pub importance: i32, pub pss_kb: i64, pub rss_kb: i64, pub description: Option<String>,
}
pub trait IncidentPlatform: Send + Sync {
    fn clock(&self) -> io::Result<IncidentClock>;
    /// Read up to limit package-scoped Android ApplicationExitInfo rows for pid.
    /// An error or empty list is delayed/unavailable evidence, not a clean exit.
    fn exit_evidence(&self, pid: i32, limit: usize) -> io::Result<Vec<ProcessExitEvidence>>;
}
impl<T: IncidentPlatform + ?Sized> IncidentPlatform for std::sync::Arc<T> {
    fn clock(&self) -> io::Result<IncidentClock> { (**self).clock() }
    fn exit_evidence(&self, pid: i32, limit: usize) -> io::Result<Vec<ProcessExitEvidence>> {
        (**self).exit_evidence(pid, limit)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub struct SessionMarker {
    pub armed: bool, pub pid: i32,
    pub process_started_elapsed: i64, pub armed_wall: i64, pub armed_elapsed: i64,
    pub package_last_update: i64, pub boot_count: i32,
}
impl SessionMarker {
    fn started_wall(self) -> i64 {
        self.armed_elapsed.checked_sub(self.process_started_elapsed)
            .filter(|&elapsed| (0..=self.armed_wall).contains(&elapsed))
            .map_or(-1, |elapsed| self.armed_wall - elapsed)
    }
    fn same_arm(self, other: Self) -> bool {
        self.pid == other.pid && self.process_started_elapsed == other.process_started_elapsed && self.armed_wall == other.armed_wall
    }
    fn same_process(self, process: ProcessIdentity) -> bool {
        self.pid == process.pid && self.process_started_elapsed == process.started_elapsed_ms
    }
    fn provisional(self, now: i64, description: &str) -> RecordingIncident {
        RecordingIncident {
            resumed_at: 0, pid: self.pid, process_started_at: self.started_wall(), capture_armed_at: self.armed_wall,
            description: IncidentDescription::from_text(description),
            ..RecordingIncident::new(IncidentKind::UnexpectedShutdown, now.max(self.armed_wall))
        }
    }
    fn incident_from_exit(self, exit: ProcessExitEvidence, resumed_at: i64) -> RecordingIncident {
        RecordingIncident {
            resumed_at, pid: exit.pid, process_started_at: self.started_wall(), capture_armed_at: self.armed_wall,
            description: exit.description.as_deref().and_then(|s| IncidentDescription::from_text(kotlin_trim(s))),
            exit_reason: exit.reason, exit_status: exit.status, importance: exit.importance, pss_kb: exit.pss_kb,
            rss_kb: exit.rss_kb, ..RecordingIncident::new(IncidentKind::UnexpectedShutdown, exit.timestamp_ms)
        }
    }
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct PendingCapture { marker: SessionMarker, resumed: i64, ended_by: i64 }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct AppMarker { pid: i32, started_wall: i64 }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct PendingAppExit { marker: AppMarker, ended_by: i64 }
impl PendingAppExit {
    fn age(self) -> (i64, i64, i32) { (self.ended_by, self.marker.started_wall, self.marker.pid) }
}
#[derive(Debug, Clone, PartialEq, Eq)]
struct ProcessState { current: AppMarker, pending: Vec<PendingAppExit>, oversized: bool }
