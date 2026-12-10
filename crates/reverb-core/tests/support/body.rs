// Shared by external integration tests and crate-local fault-branch tests.
use self::test_core::{incidents::*, ownership::ServiceLease, preferences::*};
use std::{collections::VecDeque, fs, io, path::{Path, PathBuf}, sync::{Arc, Mutex, atomic::{AtomicU64, Ordering}}};

pub struct TestDir(PathBuf);
impl TestDir {
    pub fn new(label: &str) -> Self {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        loop {
            let id = NEXT.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("reverb-{label}-{}-{id}", std::process::id()));
            match fs::create_dir(&path) {
                Ok(()) => return Self(path),
                Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(error) => panic!("create private test directory: {error}"),
            }
        }
    }
    pub fn path(&self) -> &Path { &self.0 }
}
impl Drop for TestDir {
    fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
}

#[derive(Debug, Clone, Copy)]
pub enum WriteResult { Ok, False, Error }
#[derive(Default)]
struct MemoryState {
    raw: PreferenceMap,
    commits: Vec<PreferenceChanges>,
    applies: Vec<PreferenceChanges>,
    commit_plan: VecDeque<WriteResult>,
    apply_plan: VecDeque<WriteResult>,
    snapshot_failures: usize,
    snapshots: usize,
    after_snapshot: Option<Box<dyn FnOnce() + Send>>,
}
#[derive(Clone, Default)]
pub struct MemoryBackend(Arc<Mutex<MemoryState>>);
impl MemoryBackend {
    pub fn new(raw: PreferenceMap) -> Self { Self(Arc::new(Mutex::new(MemoryState { raw, ..MemoryState::default() }))) }
    pub fn raw(&self) -> PreferenceMap { self.0.lock().unwrap().raw.clone() }
    pub fn set_raw(&self, key: PrefKey, value: Option<PrefValue>) {
        let mut state = self.0.lock().unwrap();
        match value { Some(value) => { state.raw.insert(key, value); }, None => { state.raw.remove(&key); } }
    }
    pub fn commit_plan(&self, plan: impl IntoIterator<Item = WriteResult>) {
        self.0.lock().unwrap().commit_plan = plan.into_iter().collect();
    }
    pub fn apply_plan(&self, plan: impl IntoIterator<Item = WriteResult>) {
        self.0.lock().unwrap().apply_plan = plan.into_iter().collect();
    }
    pub fn fail_snapshot_once(&self) { self.0.lock().unwrap().snapshot_failures += 1; }
    pub fn snapshots(&self) -> usize { self.0.lock().unwrap().snapshots }
    pub fn commits(&self) -> Vec<PreferenceChanges> { self.0.lock().unwrap().commits.clone() }
    pub fn applies(&self) -> Vec<PreferenceChanges> { self.0.lock().unwrap().applies.clone() }
    /// Called after a successful detached snapshot, outside the backend mutex.
    pub fn after_snapshot_once(&self, hook: impl FnOnce() + Send + 'static) {
        let mut state = self.0.lock().unwrap();
        assert!(state.after_snapshot.is_none(), "snapshot hook already armed");
        state.after_snapshot = Some(Box::new(hook));
    }
    fn write(&self, changes: &PreferenceChanges, durable: bool) -> io::Result<bool> {
        let mut state = self.0.lock().unwrap();
        // Android's Editor changes process memory even on false/throw. Rollback must
        // therefore be observable as another exact transaction in these doubles.
        for (&key, value) in changes {
            match value { Some(value) => { state.raw.insert(key, value.clone()); }, None => { state.raw.remove(&key); } }
        }
        let outcome = if durable {
            state.commits.push(changes.clone());
            state.commit_plan.pop_front()
        } else {
            state.applies.push(changes.clone());
            state.apply_plan.pop_front()
        }.unwrap_or(WriteResult::Ok);
        match outcome {
            WriteResult::Ok => Ok(true),
            WriteResult::False => Ok(false),
            WriteResult::Error => Err(io::Error::other("injected preference write error")),
        }
    }
}
impl PreferenceBackend for MemoryBackend {
    fn snapshot(&self) -> io::Result<PreferenceMap> {
        let (raw, hook) = {
            let mut state = self.0.lock().unwrap();
            state.snapshots += 1;
            if state.snapshot_failures != 0 {
                state.snapshot_failures -= 1;
                return Err(io::Error::other("injected preference snapshot error"));
            }
            (state.raw.clone(), state.after_snapshot.take())
        };
        if let Some(hook) = hook { hook(); }
        Ok(raw)
    }
    fn commit(&self, changes: &PreferenceChanges) -> io::Result<bool> { self.write(changes, true) }
    fn apply(&self, changes: &PreferenceChanges) -> io::Result<()> {
        if self.write(changes, false)? { Ok(()) } else { Err(io::Error::other("injected preference apply rejection")) }
    }
}
pub fn prefs(raw: PreferenceMap) -> (TestDir, MemoryBackend, RecorderPreferences<MemoryBackend>) {
    let dir = TestDir::new("preferences");
    let backend = MemoryBackend::new(raw);
    let prefs = RecorderPreferences::open(backend.clone(), dir.path()).unwrap();
    (dir, backend, prefs)
}

pub struct TestRuntime {
    pub bound: bool,
    pub start: bool,
    pub bound_calls: usize,
    pub start_calls: usize,
    pub refreshes: usize,
    pub leases: Vec<ServiceLease>,
    pub on_start: Option<Box<dyn FnMut()>>,
}
impl Default for TestRuntime {
    fn default() -> Self {
        Self { bound: false, start: true, bound_calls: 0, start_calls: 0, refreshes: 0, leases: Vec::new(), on_start: None }
    }
}
impl SettingsRuntimeApply for TestRuntime {
    fn accept_bound_reload(&mut self, lease: ServiceLease) -> io::Result<bool> {
        self.bound_calls += 1;
        if self.bound { self.leases.push(lease); }
        Ok(self.bound)
    }
    fn start_reload(&mut self, lease: ServiceLease) -> io::Result<bool> {
        self.start_calls += 1;
        if let Some(hook) = &mut self.on_start { hook(); }
        if self.start { self.leases.push(lease); }
        Ok(self.start)
    }
    fn refresh_stopped_tiles(&mut self) { self.refreshes += 1; }
}

struct PlatformState {
    clock: IncidentClock,
    evidence: Vec<ProcessExitEvidence>,
    fail_clock: bool,
    fail_exits: bool,
    fail_evidence_once: bool,
    on_clock: Option<Box<dyn FnOnce() + Send>>,
    on_exit: Option<Box<dyn FnOnce(i32) + Send>>,
}
#[derive(Clone)]
pub struct TestPlatform(Arc<Mutex<PlatformState>>);
impl TestPlatform {
    pub fn new(clock: IncidentClock) -> Self {
        Self(Arc::new(Mutex::new(PlatformState { clock, evidence: Vec::new(), fail_clock: false,
            fail_exits: false, fail_evidence_once: false, on_clock: None, on_exit: None })))
    }
    pub fn set_clock(&self, clock: IncidentClock) { self.0.lock().unwrap().clock = clock; }
    pub fn fail_clock(&self, fail: bool) { self.0.lock().unwrap().fail_clock = fail; }
    pub fn fail_exits(&self, fail: bool) { self.0.lock().unwrap().fail_exits = fail; }
    pub fn set_evidence(&self, evidence: Vec<ProcessExitEvidence>) { self.0.lock().unwrap().evidence = evidence; }
    pub fn set_exits(&self, evidence: Vec<ProcessExitEvidence>) { self.set_evidence(evidence); }
    pub fn fail_evidence_once(&self) { self.0.lock().unwrap().fail_evidence_once = true; }
    pub fn on_clock_once(&self, hook: impl FnOnce() + Send + 'static) {
        let mut state = self.0.lock().unwrap();
        assert!(state.on_clock.is_none(), "clock hook already armed");
        state.on_clock = Some(Box::new(hook));
    }
    pub fn on_exit_query_once(&self, hook: impl FnOnce(i32) + Send + 'static) {
        let mut state = self.0.lock().unwrap();
        assert!(state.on_exit.is_none(), "exit hook already armed");
        state.on_exit = Some(Box::new(hook));
    }
}
impl Default for TestPlatform {
    fn default() -> Self {
        Self::new(IncidentClock { wall_ms: 1_000_000, elapsed_ms: 10_000, boot_count: 7, package_last_update_ms: 100 })
    }
}
impl IncidentPlatform for TestPlatform {
    fn clock(&self) -> io::Result<IncidentClock> {
        let (clock, fail, hook) = {
            let mut state = self.0.lock().unwrap();
            (state.clock, state.fail_clock, state.on_clock.take())
        };
        if let Some(hook) = hook { hook(); }
        if fail { Err(io::Error::other("injected incident clock error")) } else { Ok(clock) }
    }
    fn exit_evidence(&self, pid: i32, limit: usize) -> io::Result<Vec<ProcessExitEvidence>> {
        let (evidence, fail, hook) = {
            let mut state = self.0.lock().unwrap();
            let fail = state.fail_exits || state.fail_evidence_once;
            state.fail_evidence_once = false;
            (state.evidence.iter().filter(|e| e.pid == pid).take(limit).cloned().collect(), fail, state.on_exit.take())
        };
        if let Some(hook) = hook { hook(pid); }
        if fail { Err(io::Error::other("injected exit evidence error")) } else { Ok(evidence) }
    }
}
