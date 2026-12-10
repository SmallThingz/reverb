use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, MutexGuard};

fn lock<T>(value: &Mutex<T>) -> MutexGuard<'_, T> {
    value.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// A capability for one accepted mutation, not merely a recording path or an active flag.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OperationToken {
    pub recording_id: String,
    generation: u64,
}

#[derive(Default)]
struct Operations {
    next: u64,
    revision: u64,
    active: BTreeMap<String, u64>,
}

#[derive(Default, Clone)]
pub struct RecordingOperations(Arc<Mutex<Operations>>);

impl RecordingOperations {
    pub fn begin(&self, recording_id: &str) -> Option<OperationToken> {
        if recording_id.trim().is_empty() { return None; }
        let mut state = lock(&self.0);
        if state.active.contains_key(recording_id) { return None; }
        let generation = state.next.checked_add(1)?;
        let revision = state.revision.checked_add(1)?;
        state.next = generation;
        state.revision = revision;
        state.active.insert(recording_id.to_owned(), generation);
        Some(OperationToken { recording_id: recording_id.to_owned(), generation })
    }

    /// Stale callbacks cannot release a newer mutation of the same recording.
    pub fn finish(&self, token: &OperationToken) -> bool {
        let mut state = lock(&self.0);
        if state.active.get(&token.recording_id) != Some(&token.generation) { return false; }
        state.active.remove(&token.recording_id);
        state.revision = state.revision.saturating_add(1);
        true
    }

    pub fn is_active(&self, recording_id: &str) -> bool {
        lock(&self.0).active.contains_key(recording_id)
    }

    pub fn snapshot(&self) -> (u64, Vec<String>) {
        let state = lock(&self.0);
        (state.revision, state.active.keys().cloned().collect())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum ServiceOwner { Capture, Playback, SettingsApply, QuickTile, Export, Recovery }

#[derive(Default)]
struct Lifetimes {
    next: u64,
    leases: BTreeMap<u64, ServiceOwner>,
}

#[derive(Default, Clone)]
pub struct ServiceLifetimes(Arc<Mutex<Lifetimes>>);

/// Retained by the accepted operation. Closing a window must not drop its worker's lease.
pub struct ServiceLease {
    state: Arc<Mutex<Lifetimes>>,
    id: u64,
}

impl ServiceLifetimes {
    pub fn acquire(&self, owner: ServiceOwner) -> Option<ServiceLease> {
        let mut state = lock(&self.0);
        let id = state.next.checked_add(1)?;
        state.next = id;
        state.leases.insert(id, owner);
        Some(ServiceLease { state: self.0.clone(), id })
    }

    pub fn has_owner(&self, owner: ServiceOwner) -> bool {
        lock(&self.0).leases.values().any(|value| *value == owner)
    }

    pub fn can_stop(&self) -> bool { lock(&self.0).leases.is_empty() }
}

impl Drop for ServiceLease {
    fn drop(&mut self) { lock(&self.state).leases.remove(&self.id); }
}

#[derive(Debug, Default)]
pub struct WindowGeneration {
    generation: u64,
    attached: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WindowTicket(u64);

impl WindowGeneration {
    pub fn attach(&mut self) -> Option<WindowTicket> {
        self.attached = false;
        self.generation = self.generation.checked_add(1)?;
        self.attached = true;
        Some(WindowTicket(self.generation))
    }

    pub fn detach(&mut self) { self.attached = false; }
    pub fn accepts(&self, ticket: WindowTicket) -> bool {
        self.attached && self.generation == ticket.0
    }
}
