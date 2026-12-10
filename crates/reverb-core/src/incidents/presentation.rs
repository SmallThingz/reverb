use super::*;
use std::collections::{BTreeMap, BTreeSet};

pub fn incident_presentation_key(r: &RecordingIncident) -> String {
    let kind = r.kind as u8;
    let started = r.process_started_at.max(0);
    if r.kind == IncidentKind::CaptureInputObservation {
        format!("{kind}:observation:{}:{started}:{}", r.pid, r.observation_id)
    } else if r.has_capture_session() {
        format!("{kind}:session:{}:{}:{started}", r.pid, r.capture_armed_at)
    } else {
        format!("{kind}:occurrence:{}:{}:{started}", r.occurred_at, r.pid.max(0))
    }
}
pub fn exit_reason_label(reason: i32) -> String {
    match reason {
        0 => "Unknown process exit", 1 => "Process exited", 2 => "Signaled", 3 => "Low memory",
        4 => "Crash", 5 => "Native crash", 6 => "ANR", 7 => "Initialization failure",
        8 => "Permission change", 9 => "Resource limit", 10 => "User requested stop", 11 => "User stopped",
        12 => "Dependency died", 13 => "System stop", 14 => "Freezer", 15 => "Package state change",
        16 => "Package updated", 17 => "Memory limiter", 18 => "Anomaly",
        _ => return format!("Process exit {reason}"),
    }.into()
}
fn importance_label(code: i32) -> Option<String> {
    Some(match code {
        100 => "Foreground", 125 => "Foreground service", 200 => "Visible", 230 => "Perceptible",
        300 => "Service", 325 => "Sleeping", 350 => "Unsavable", 400 => "Cached", 500 => "Empty", 1000 => "Gone",
        i32::MIN => return None,
        _ => return Some(format!("Importance {code}")),
    }.into())
}
fn signal_label(status: i32) -> String {
    let name = match status {
        1 => "SIGHUP", 2 => "SIGINT", 3 => "SIGQUIT", 6 => "SIGABRT", 9 => "SIGKILL", 11 => "SIGSEGV", 15 => "SIGTERM",
        _ => return format!("signal {status}"),
    };
    format!("{name} ({status})")
}

#[derive(Debug)]
pub struct IncidentLocalTime { pub epoch_day: i64, pub date: String, pub time: String }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IncidentText {
    AwaitingCaptureResume, UnknownDuration, PidUnknown, UnexpectedShutdown, UnexpectedError, MicrophoneInput,
}
/// Construct one formatter per background snapshot with the active locale/zone. Android may
/// supply its existing system calendar and translated resource strings; no row does locale IO.
pub trait IncidentFormatter {
    fn local_time(&mut self, wall_ms: i64) -> io::Result<IncidentLocalTime>;
    fn day_title(&mut self, epoch_day: i64) -> io::Result<String>;
    fn text(&self, label: IncidentText) -> String {
        match label {
            IncidentText::AwaitingCaptureResume => "Awaiting capture resume",
            IncidentText::UnknownDuration => "Unknown", IncidentText::PidUnknown => "PID unknown",
            IncidentText::UnexpectedShutdown => "Unexpected shutdown", IncidentText::UnexpectedError => "Unexpected error",
            IncidentText::MicrophoneInput => "Microphone input issue",
        }.into()
    }
    fn duration(&self, seconds: i64) -> String {
        let seconds = seconds.max(0);
        if seconds >= 3600 {
            format!("{}:{:02}:{:02}", seconds / 3600, seconds / 60 % 60, seconds % 60)
        } else { format!("{}:{:02}", seconds / 60, seconds % 60) }
    }
    fn time_label(&self, start: &str, duration: &str) -> String { format!("{start} · {duration}") }
    fn process_age(&self, age: &str) -> String { format!("Process {age}") }
    fn memory(&self, kb: i64) -> String {
        if kb < 1024 { return format!("{kb} KiB"); }
        let mib = kb as f64 / 1024.0;
        if mib >= 100.0 { format!("{} MiB", mib.round() as i64) } else { format!("{mib:.1} MiB") }
    }
    fn ongoing(&self, duration: &str) -> String { format!("Ongoing · {duration}") }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IncidentOccurrence {
    pub key: String, pub incident: RecordingIncident, pub started: String, pub ended: Option<String>,
    pub summary: String, pub cause: String, pub runtime: String, pub age: String, pub description: Option<String>,
    pub time_label: String, pub start_label: String, pub duration_label: String, pub process_label: String,
    pub ongoing_elapsed_start: Option<i64>,
}
impl IncidentOccurrence {
    pub fn ongoing_label_at(&self, elapsed_ms: i64, format: &impl IncidentFormatter) -> Option<String> {
        let seconds = elapsed_ms.saturating_sub(self.ongoing_elapsed_start?).max(0) / 1000;
        Some(format.time_label(&self.start_label, &format.ongoing(&format.duration(seconds))))
    }
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IncidentGroup {
    pub key: String, pub title: String, pub occurrences: Vec<IncidentOccurrence>,
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IncidentDay { pub epoch_day: i64, pub label: String, pub groups: Vec<IncidentGroup> }
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct IncidentHistoryPresentation { pub days: Vec<IncidentDay>, pub has_alert: bool }
impl IncidentHistoryPresentation {
    pub fn rows(&self) -> impl Iterator<Item = &IncidentOccurrence> {
        self.days.iter().flat_map(|day| day.groups.iter()).flat_map(|group| group.occurrences.iter())
    }
}
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
enum Topic { Message(IncidentDescription), Fallback(u8, i32) }

pub fn prepare_incident_history(snapshot: &IncidentHistorySnapshot, format: &mut impl IncidentFormatter)
    -> io::Result<IncidentHistoryPresentation> {
    let mut rows = Vec::with_capacity(snapshot.incidents.len().min(MAX_VISIBLE_INCIDENTS));
    let mut keys = BTreeSet::new();
    for row in &snapshot.incidents {
        if row.deleted() { continue; }
        let key = incident_presentation_key(row);
        if rows.len() >= MAX_VISIBLE_INCIDENTS || !keys.insert(key.clone()) {
            return Err(invalid("ambiguous or oversized incident presentation identity"));
        }
        rows.push((key, row));
    }
    rows.sort_by(|(akey, a), (bkey, b)| b.occurred_at.cmp(&a.occurred_at).then_with(|| akey.cmp(bkey)));
    let mut days: Vec<IncidentDay> = Vec::new();
    let mut day_indices = BTreeMap::new();
    let mut topic_indices = Vec::<BTreeMap<Topic, usize>>::new();
    let mut has_alert = false;
    for (key, r) in rows {
        has_alert |= !r.acknowledged();
        let local = format.local_time(r.occurred_at)?;
        let day_index = if let Some(&index) = day_indices.get(&local.epoch_day) { index } else {
            let index = days.len();
            days.push(IncidentDay { epoch_day: local.epoch_day, label: format.day_title(local.epoch_day)?, groups: Vec::new() });
            day_indices.insert(local.epoch_day, index);
            topic_indices.push(BTreeMap::new());
            index
        };
        let description = r.description.as_ref().map(IncidentDescription::display);
        let topic = r.description.clone().map_or(Topic::Fallback(r.kind as u8, r.exit_reason), Topic::Message);
        let group_indices = &mut topic_indices[day_index];
        let groups = &mut days[day_index].groups;
        let group_index = if let Some(&index) = group_indices.get(&topic) { index } else {
            let (group_key, title) = match &topic {
                Topic::Message(message) => {
                    let text = message.display();
                    // Preserve UTF-16 distinctions even if a legacy malformed surrogate becomes a replacement glyph.
                    let key = if String::from_utf16(message.utf16()).is_ok() { format!("message:{text}") }
                        else { format!("message-utf16:{:04x?}", message.utf16()) };
                    (key, text)
                }
                Topic::Fallback(kind, reason) => {
                    let title = if *reason != 0 { exit_reason_label(*reason) }
                    else { format.text(match r.kind {
                        IncidentKind::UnexpectedShutdown => IncidentText::UnexpectedShutdown,
                        IncidentKind::UnexpectedError => IncidentText::UnexpectedError,
                        IncidentKind::CaptureInputObservation => IncidentText::MicrophoneInput,
                    }) };
                    (format!("kind:{kind}:{reason}"), title)
                }
            };
            let index = groups.len();
            groups.push(IncidentGroup { key: group_key, title, occurrences: Vec::new() });
            group_indices.insert(topic, index);
            index
        };
        let ended = if r.resumed_at > 0 {
            let end = format.local_time(r.resumed_at)?;
            Some(format!("{} · {}", end.date, end.time))
        } else { None };
        let elapsed = (r.resumed_at > 0).then(|| r.resumed_at.saturating_sub(r.occurred_at).max(0));
        let seconds = elapsed.map(|n| n / 1000 + i64::from(n % 1000 != 0));
        let process_age = (r.process_started_at > 0 && r.process_started_at <= r.occurred_at)
            .then(|| format.duration((r.occurred_at - r.process_started_at) / 1000));
        let duration = if r.kind == IncidentKind::UnexpectedError { format.duration(0) }
            else if r.recovery_pending() { format.text(IncidentText::AwaitingCaptureResume) }
            else { seconds.map_or_else(|| format.text(IncidentText::UnknownDuration), |s| format.duration(s)) };
        let ongoing = (r.kind == IncidentKind::CaptureInputObservation && r.resumed_at == 0)
            .then(|| snapshot.ongoing_observations.get(&r.observation_id).copied()).flatten();
        let summary = match r.kind {
            IncidentKind::UnexpectedShutdown => {
                let span = seconds.map(|s| format.duration(s.max(1)))
                    .unwrap_or_else(|| if r.recovery_pending() { "…".into() } else { "?".into() });
                format!("Stopped at {} for {span}", local.time)
            }
            IncidentKind::UnexpectedError => format!("Unexpected error at {}", local.time),
            IncidentKind::CaptureInputObservation => {
                let summary = format!("Microphone input issue at {}", local.time);
                if ongoing.is_some() || !r.description.as_ref().is_some_and(|d| d.is(CaptureInputObservationReason::PolicySilenced.description())) {
                    summary
                } else if let Some(seconds) = seconds { format!("{summary} for {}", format.duration(seconds)) }
                else { format!("{summary} · duration unknown") }
            }
        };
        let mut cause = Vec::new();
        if r.kind == IncidentKind::UnexpectedError { cause.push("App error".into()); }
        if r.exit_reason != 0 { cause.push(exit_reason_label(r.exit_reason)); }
        if r.exit_status != i32::MIN {
            cause.push(if r.exit_reason == 2 { signal_label(r.exit_status) } else { format!("status {}", r.exit_status) });
        }
        let pid = (r.pid > 0).then(|| format!("PID {}", r.pid));
        cause.extend(pid.clone());
        let mut runtime = Vec::new();
        runtime.extend(importance_label(r.importance));
        if r.rss_kb >= 0 { runtime.push(format!("RSS {}", format.memory(r.rss_kb))); }
        if r.pss_kb > 0 { runtime.push(format!("PSS {}", format.memory(r.pss_kb))); }
        let mut age = Vec::new();
        if let Some(ref n) = process_age { age.push(format!("process {n}")); }
        if r.capture_armed_at > 0 && r.occurred_at >= r.capture_armed_at {
            age.push(format!("capture {}", format.duration((r.occurred_at - r.capture_armed_at) / 1000)));
        }
        let mut process = vec![pid.unwrap_or_else(|| format.text(IncidentText::PidUnknown))];
        process.extend(process_age.as_deref().map(|n| format.process_age(n)));
        groups[group_index].occurrences.push(IncidentOccurrence {
            key, incident: r.clone(), started: format!("{} · {}", local.date, local.time), ended,
            summary, cause: cause.join(" · "), runtime: runtime.join(" · "), age: age.join(" · "), description,
            time_label: format.time_label(&local.time, &duration), start_label: local.time, duration_label: duration,
            process_label: process.join(" · "), ongoing_elapsed_start: ongoing,
        });
    }
    Ok(IncidentHistoryPresentation { days, has_alert })
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum HistoryLoadStatus { #[default] Loading, Ready, Unavailable }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct HistoryLoadTicket { generation: u64 }
#[derive(Debug)]
pub enum HistoryLoadOutcome { Applied, Retired, RefreshRequired, RetryAfter { ticket: HistoryLoadTicket, delay_ms: u64 } }
/// UI owner: load on the combined revision/timezone input, including while the panel is hidden.
/// One request token survives bounded retries; older or detached requests cannot publish.
#[derive(Default)]
pub struct IncidentHistoryController {
    generation: u64,
    input: Option<(u64, String)>,
    active: bool,
    retry_ms: u64,
    pub status: HistoryLoadStatus,
    pub history: IncidentHistoryPresentation,
}
impl IncidentHistoryController {
    pub fn begin_observing(&mut self) -> bool {
        if self.active { return false; }
        self.active = true;
        self.input = None;
        true
    }
    pub fn stop_observing(&mut self) {
        self.active = false;
        self.generation = self.generation.wrapping_add(1);
    }
    pub fn begin_load(&mut self, revision: u64, locale_and_zone: String) -> Option<HistoryLoadTicket> {
        if !self.active || self.input.as_ref().is_some_and(|(r, locale)| *r == revision && *locale == locale_and_zone) {
            return None;
        }
        self.input = Some((revision, locale_and_zone));
        self.generation = self.generation.wrapping_add(1);
        self.status = HistoryLoadStatus::Loading;
        self.retry_ms = 500;
        Some(HistoryLoadTicket { generation: self.generation })
    }
    pub fn is_current(&self, ticket: HistoryLoadTicket) -> bool {
        self.active && ticket.generation == self.generation
    }
    pub fn complete_load(&mut self, ticket: HistoryLoadTicket, current_store_revision: u64,
        result: io::Result<(u64, IncidentHistoryPresentation)>) -> HistoryLoadOutcome {
        if !self.is_current(ticket) { return HistoryLoadOutcome::Retired; }
        if let Ok((revision, history)) = result {
            if revision != current_store_revision {
                self.input = None;
                return HistoryLoadOutcome::RefreshRequired;
            }
            if let Some((r, _)) = &mut self.input { *r = revision; }
            self.history = history;
            self.status = HistoryLoadStatus::Ready;
            return HistoryLoadOutcome::Applied;
        }
        self.status = HistoryLoadStatus::Unavailable;
        let delay_ms = self.retry_ms;
        self.retry_ms = delay_ms.saturating_mul(2).min(30_000);
        HistoryLoadOutcome::RetryAfter { ticket, delay_ms }
    }
    pub fn can_mutate(&self) -> bool { self.active && self.status == HistoryLoadStatus::Ready }
    pub fn show_empty_history(&self) -> bool { self.can_mutate() && self.history.days.is_empty() }
    /// submit must synchronously transfer this immutable target to process-owned IO.
    pub fn toggle(&self, target: &RecordingIncident, at_ms: i64,
        submit: impl FnOnce(HistoryMutation) -> io::Result<()>) -> io::Result<bool> {
        if !self.can_mutate() { return Ok(false); }
        submit(HistoryMutation::Toggle { incident: target.clone(), at_ms })?;
        Ok(true)
    }
    pub fn delete(&self, targets: &[RecordingIncident], submit: impl FnOnce(HistoryMutation) -> io::Result<()>)
        -> io::Result<bool> {
        if !self.can_mutate() || targets.is_empty() { return Ok(false); }
        submit(HistoryMutation::Delete(targets.to_vec()))?;
        Ok(true)
    }
}
