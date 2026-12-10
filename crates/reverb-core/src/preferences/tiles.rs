use super::*;
use PrefKey::*;
use std::sync::atomic::{AtomicU64, Ordering};

pub const QUICK_SAVE_TILE_COUNT: usize = 8;
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct QuickTileCapacities {
    pub maximum_seconds: i32,
    /// One-shot, then Looping. These are configured capacities, not live counters.
    pub retained_seconds: [Option<f64>; 2],
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QuickSaveUnit { Seconds, Minutes, Hours }
impl QuickSaveUnit {
    pub fn seconds(self, amount: i32) -> Option<i32> {
        let unit = match self { Self::Seconds => 1, Self::Minutes => 60, Self::Hours => 3600 };
        if !(1..=999).contains(&amount) { return None; }
        let seconds = amount * unit;
        (seconds <= 86_400).then_some(seconds)
    }
    fn wire(self) -> &'static str { match self { Self::Seconds => "SECONDS", Self::Minutes => "MINUTES", Self::Hours => "HOURS" } }
    fn decode(raw: &str) -> Option<Self> {
        match raw { "SECONDS" => Some(Self::Seconds), "MINUTES" => Some(Self::Minutes), "HOURS" => Some(Self::Hours), _ => None }
    }
}

fn valid_id(s: &str) -> bool { s.len() == 32 && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) }
fn tile_raw(raw: &str) -> io::Result<impl Iterator<Item = &str>> {
    let mut lines = raw.split('\n');
    if raw.encode_utf16().count() > 1024 || lines.next() != Some("1") || lines.clone().count() > QUICK_SAVE_TILE_COUNT {
        return Err(invalid("invalid quick-save tile preference"));
    }
    Ok(lines)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QuickSaveTileOption {
    pub slot: usize, pub revision: String, pub buffer: BufferSlot, pub amount: i32, pub unit: QuickSaveUnit,
}
impl QuickSaveTileOption {
    pub fn seconds(&self) -> Option<i32> { self.unit.seconds(self.amount) }
}
pub fn decode_quick_save_options(raw: Option<&str>) -> io::Result<Vec<QuickSaveTileOption>> {
    let Some(raw) = raw else { return Ok(Vec::new()); };
    let bad = || invalid("invalid quick-save tile option");
    let mut slots = BTreeSet::new();
    let mut revisions = BTreeSet::new();
    let mut options = Vec::new();
    for line in tile_raw(raw)? {
        let fields: Vec<_> = line.split('|').collect();
        let [slot, revision, buffer, amount, unit] = fields.as_slice() else { return Err(bad()); };
        let slot = slot.parse::<i32>().ok().and_then(|n| usize::try_from(n).ok()).ok_or_else(bad)?;
        if slot >= QUICK_SAVE_TILE_COUNT || !valid_id(revision) || !slots.insert(slot) || !revisions.insert(*revision) {
            return Err(bad());
        }
        let option = QuickSaveTileOption {
            slot, revision: (*revision).into(), buffer: buffer.parse().ok().and_then(BufferSlot::from_code).ok_or_else(bad)?,
            amount: amount.parse().map_err(|_| bad())?, unit: QuickSaveUnit::decode(unit).ok_or_else(bad)?,
        };
        if option.seconds().is_none() { return Err(bad()); }
        options.push(option);
    }
    options.sort_by_key(|option| option.slot);
    Ok(options)
}
pub fn encode_quick_save_options(options: &[QuickSaveTileOption]) -> io::Result<String> {
    use fmt::Write;
    if options.len() > QUICK_SAVE_TILE_COUNT { return Err(invalid("quick-save tile limit")); }
    let mut sorted: Vec<_> = options.iter().collect();
    sorted.sort_by_key(|o| o.slot);
    let mut raw = String::from("1");
    for o in sorted {
        if !valid_id(&o.revision) { return Err(invalid("invalid quick-save tile revision")); }
        let _ = write!(raw, "\n{}|{}|{}|{}|{}", o.slot, o.revision, o.buffer.code(), o.amount, o.unit.wire());
    }
    decode_quick_save_options(Some(&raw))?;
    Ok(raw)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum QuickSaveAdded { Added, NotAdded, Unknown }
impl QuickSaveAdded {
    fn wire(self) -> &'static str { match self { Self::Added => "ADDED", Self::NotAdded => "NOT_ADDED", Self::Unknown => "UNKNOWN" } }
    fn decode(s: &str) -> Option<Self> {
        match s { "ADDED" => Some(Self::Added), "NOT_ADDED" => Some(Self::NotAdded), "UNKNOWN" => Some(Self::Unknown), _ => None }
    }
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QuickSaveObservation { pub revision: String, pub lifetime_id: String, pub state: QuickSaveAdded }
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct QuickSaveAddedHistory {
    pub observations: BTreeMap<usize, QuickSaveObservation>,
    pub used_slots: BTreeSet<usize>,
}
impl QuickSaveAddedHistory {
    pub fn decode(raw: &str) -> io::Result<Self> {
        let mut result = Self::default();
        let mut ids = BTreeSet::new();
        let mut revisions = BTreeSet::new();
        let bad = || invalid("invalid quick-save observation history");
        for line in tile_raw(raw)? {
            let (slot, rest) = line.split_once('|').ok_or_else(bad)?;
            let slot = slot.parse::<i32>().ok().and_then(|n| usize::try_from(n).ok()).ok_or_else(bad)?;
            if slot >= QUICK_SAVE_TILE_COUNT || !result.used_slots.insert(slot) { return Err(bad()); }
            if rest == "USED" { continue; }
            let (revision, rest) = rest.split_once('|').ok_or_else(bad)?;
            let (id, state) = rest.split_once('|').ok_or_else(bad)?;
            if !valid_id(revision) || !valid_id(id) || !ids.insert(id) || !revisions.insert(revision) { return Err(bad()); }
            result.observations.insert(slot, QuickSaveObservation {
                revision: revision.into(), lifetime_id: id.into(), state: QuickSaveAdded::decode(state).ok_or_else(bad)?,
            });
        }
        Ok(result)
    }
    pub fn encode(&self) -> io::Result<String> {
        use fmt::Write;
        if self.used_slots.len() > QUICK_SAVE_TILE_COUNT || !self.observations.keys().all(|k| self.used_slots.contains(k)) {
            return Err(invalid("invalid quick-save observation owners"));
        }
        let mut raw = String::from("1");
        for slot in &self.used_slots {
            if let Some(o) = self.observations.get(slot) {
                if !valid_id(&o.revision) || !valid_id(&o.lifetime_id) { return Err(invalid("invalid quick-save observation identity")); }
                let _ = write!(raw, "\n{slot}|{}|{}|{}", o.revision, o.lifetime_id, o.state.wire());
            } else {
                let _ = write!(raw, "\n{slot}|USED");
            }
        }
        Self::decode(&raw)?;
        Ok(raw)
    }
}

#[derive(Default)]
pub(super) struct TileStore {
    unreliable: bool,
    continuity: BTreeMap<usize, QuickSaveObservation>,
}
#[derive(Debug)]
pub struct QuickSaveTileConfiguration {
    pub options: Vec<QuickSaveTileOption>,
    pub history: QuickSaveAddedHistory,
    pub observation_error: Option<io::Error>,
}
fn match_observation<'a>(options: &'a [QuickSaveTileOption], slot: usize) -> Option<&'a QuickSaveTileOption> {
    options.iter().find(|o| o.slot == slot)
}
fn new_observation(option: &QuickSaveTileOption, state: QuickSaveAdded) -> QuickSaveObservation {
    QuickSaveObservation { revision: option.revision.clone(), lifetime_id: option.revision.clone(), state }
}
impl TileStore {
    fn read(&mut self, raw: &PreferenceMap) -> io::Result<QuickSaveTileConfiguration> {
        let options = decode_quick_save_options(strict_string(raw, QUICK_SAVE_TILE_OPTIONS)?)?;
        let missing = |used| QuickSaveAddedHistory {
            observations: BTreeMap::new(), used_slots: if used { (0..QUICK_SAVE_TILE_COUNT).collect() } else { BTreeSet::new() },
        };
        let disk = strict_string(raw, QUICK_SAVE_TILE_ADDED_STATES).and_then(|history| {
            history.map(QuickSaveAddedHistory::decode).transpose().map(|hist| hist.unwrap_or_else(|| missing(raw.contains_key(&QUICK_SAVE_TILE_OPTIONS))))
        });
        let (mut history, mut observation_error) = match disk {
            Ok(h) => (h, None),
            Err(error) => { self.unreliable = true; (missing(true), Some(error)) }
        };
        history.observations = options.iter().map(|option| {
            let mut value = history.observations.get(&option.slot).filter(|o| o.revision == option.revision).cloned()
                .unwrap_or_else(|| {
                    let mut value = new_observation(option, QuickSaveAdded::Unknown);
                    if let Some(old) = self.continuity.get(&option.slot).filter(|o| o.revision == option.revision) {
                        value.lifetime_id.clone_from(&old.lifetime_id);
                    }
                    value
                });
            if self.unreliable { value.state = QuickSaveAdded::Unknown; }
            (option.slot, value)
        }).collect();
        self.continuity.clone_from(&history.observations);
        history.used_slots.extend(options.iter().map(|o| o.slot));
        if self.unreliable && observation_error.is_none() {
            observation_error = Some(invalid("quick-save observation durability is unavailable"));
        }
        Ok(QuickSaveTileConfiguration { options, history, observation_error })
    }
}

#[derive(Default)]
pub struct QuickSaveTileLifetimes {
    gate: Mutex<()>,
    definitions: [AtomicU64; QUICK_SAVE_TILE_COUNT],
    observations: [AtomicU64; QUICK_SAVE_TILE_COUNT],
}
#[derive(Debug, Clone)]
pub struct QuickSaveObservationSession {
    slot: usize, generation: u64, bound: bool, lifetime_id: Option<String>,
}
#[derive(Debug)]
pub struct QuickSaveAddRequest { option: QuickSaveTileOption, observation_generation: u64, definition_generation: u64 }
impl QuickSaveTileLifetimes {
    pub fn definition_epoch(&self, slot: usize) -> Option<u64> {
        let _guard = self.gate.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        self.definitions.get(slot).map(|value| value.load(Ordering::Acquire))
    }
    /// Memory-only; bind and persist accepted callbacks in order on a process-owned worker.
    pub fn begin_observation(&self, slot: usize) -> Option<QuickSaveObservationSession> {
        let _guard = self.gate.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        Some(QuickSaveObservationSession {
            slot, generation: self.definitions.get(slot)?.load(Ordering::Acquire),
            bound: false, lifetime_id: None,
        })
    }
    /// Call before enqueueing, so an earlier add-request result cannot overwrite this fact.
    pub fn observation_queued(&self, session: &QuickSaveObservationSession) {
        let _guard = self.gate.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if self.current(session) { self.observations[session.slot].fetch_add(1, Ordering::AcqRel); }
    }
    pub fn begin_add_request(&self, option: QuickSaveTileOption) -> Option<QuickSaveAddRequest> {
        let _guard = self.gate.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let observation_generation = self.observations.get(option.slot)?.load(Ordering::Acquire);
        let definition_generation = self.definitions.get(option.slot)?.load(Ordering::Acquire);
        Some(QuickSaveAddRequest { option, observation_generation, definition_generation })
    }
    fn current(&self, s: &QuickSaveObservationSession) -> bool {
        self.definitions[s.slot].load(Ordering::Acquire) == s.generation
    }
    fn definitions_committed(&self, previous: &[QuickSaveTileOption], current: &[QuickSaveTileOption]) {
        let _guard = self.gate.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        for slot in 0..QUICK_SAVE_TILE_COUNT {
            if match_observation(previous, slot).is_some() != match_observation(current, slot).is_some() {
                self.definitions[slot].fetch_add(1, Ordering::AcqRel);
                self.observations[slot].fetch_add(1, Ordering::AcqRel);
            }
        }
    }
}
impl<B: PreferenceBackend> RecorderPreferences<B> {
    pub fn read_quick_tile_capacities(&self) -> io::Result<QuickTileCapacities> {
        let _owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let config = RecorderConfiguration::decode(&raw);
        let retention = self.retention_read(&raw).settings_baseline(|| self.history_may_exist());
        let maximum_seconds = (export_frame_limit(config.output_format, config.input) as f64 /
            f64::from(config.input.rate)).clamp(0.0, 86_400.0).floor() as i32;
        let retained = |slot| {
            let value = match (retention.mode, slot) {
                (RetentionMode::Time, BufferSlot::OneShot) => retention.one_shot_seconds,
                (RetentionMode::Time, BufferSlot::Looping) => retention.looping_seconds,
                (RetentionMode::Size, BufferSlot::OneShot) => retention.one_shot_bytes,
                (RetentionMode::Size, BufferSlot::Looping) => retention.looping_bytes,
            };
            (value > 0).then(|| match retention.mode {
                RetentionMode::Time => value as f64,
                RetentionMode::Size => value as f64 / config.input.bytes_per_second() as f64,
            })
        };
        Ok(QuickTileCapacities { maximum_seconds,
            retained_seconds: [retained(BufferSlot::OneShot), retained(BufferSlot::Looping)] })
    }
    fn tile_read(&self, owner: &mut DurableState, raw: &PreferenceMap) -> io::Result<QuickSaveTileConfiguration> {
        if owner.write_uncertain.contains(&QUICK_SAVE_TILE_OPTIONS) {
            return Err(invalid("quick-save definition durability is uncertain"));
        }
        if owner.write_uncertain.contains(&QUICK_SAVE_TILE_ADDED_STATES) { owner.tiles.unreliable = true; }
        owner.tiles.read(raw)
    }
    fn persist_tiles(&self, owner: &mut DurableState, raw: &PreferenceMap,
        history: &QuickSaveAddedHistory, options: Option<&[QuickSaveTileOption]>) -> PreferenceResult<()> {
        let encoded = history.encode().map_err(|error| {
            if options.is_none() { owner.tiles.unreliable = true; }
            error
        })?;
        let mut changes = PreferenceChanges::from([
            (QUICK_SAVE_TILE_ADDED_STATES, Some(PrefValue::String(encoded))),
        ]);
        if let Some(options) = options {
            changes.insert(QUICK_SAVE_TILE_OPTIONS, Some(PrefValue::String(encode_quick_save_options(options)?)));
        }
        let result = commit_or_restore(&self.backend, raw, &changes);
        owner.remember_uncertainty(&changes, &result);
        match &result {
            Ok(()) => {
                owner.tiles.unreliable = false;
                owner.tiles.continuity.clone_from(&history.observations);
            }
            Err(error) if options.is_none() || !error.rollback_errors.is_empty() => owner.tiles.unreliable = true,
            Err(_) => (), // Exact definition rollback preserves earlier observation proof.
        }
        result
    }
    pub fn read_quick_save_tiles(&self) -> io::Result<QuickSaveTileConfiguration> {
        let mut owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        self.tile_read(&mut owner, &raw)
    }
    /// After load/definition commit, reconcile Android component enablement against these
    /// definitions. A failed PM update must not repeat the durable create/remove.
    pub fn load_quick_save_tiles(&self) -> PreferenceResult<QuickSaveTileConfiguration> {
        let mut owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let mut config = self.tile_read(&mut owner, &raw)?;
        if owner.tiles.unreliable {
            config.observation_error = self.persist_tiles(&mut owner, &raw, &config.history, None).err().map(io::Error::other);
        }
        Ok(config)
    }
    pub fn create_quick_save_tile(&self, revision: String, buffer: BufferSlot, amount: i32, unit: QuickSaveUnit)
        -> PreferenceResult<QuickSaveTileOption> {
        let mut owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let mut cfg = self.tile_read(&mut owner, &raw)?;
        let slot = (0..QUICK_SAVE_TILE_COUNT).find(|&slot| match_observation(&cfg.options, slot).is_none())
            .ok_or_else(|| invalid("quick-save tile limit"))?;
        let new_tile = QuickSaveTileOption { slot, revision, buffer, amount, unit };
        let previous = cfg.options.clone();
        cfg.options.push(new_tile.clone());
        let state = if cfg.history.used_slots.insert(slot) { QuickSaveAdded::NotAdded } else { QuickSaveAdded::Unknown };
        cfg.history.observations.insert(slot, new_observation(&new_tile, state));
        self.persist_tiles(&mut owner, &raw, &cfg.history, Some(&cfg.options))?;
        self.tile_lifetimes.definitions_committed(&previous, &cfg.options);
        Ok(new_tile)
    }
    pub fn remove_quick_save_tile(&self, expected: &QuickSaveTileOption) -> PreferenceResult<()> {
        let mut owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let mut cfg = self.tile_read(&mut owner, &raw)?;
        if match_observation(&cfg.options, expected.slot) != Some(expected) { return Err(invalid("quick-save tile changed").into()); }
        let previous = cfg.options.clone();
        cfg.options.retain(|o| o.slot != expected.slot);
        cfg.history.observations.remove(&expected.slot);
        self.persist_tiles(&mut owner, &raw, &cfg.history, Some(&cfg.options))?;
        self.tile_lifetimes.definitions_committed(&previous, &cfg.options);
        Ok(())
    }
    pub fn bind_quick_save_observation(&self, session: &mut QuickSaveObservationSession) -> io::Result<()> {
        let mut owner = lock(&self.transaction)?;
        if session.bound { return Err(invalid("quick-save observation already bound")); }
        if !self.tile_lifetimes.current(session) { session.bound = true; return Ok(()); }
        let (_, cfg) = self.observed_tiles(&mut owner)?;
        session.bound = true;
        if self.tile_lifetimes.current(session) {
            session.lifetime_id = cfg.history.observations.get(&session.slot).map(|o| o.lifetime_id.clone());
        }
        Ok(())
    }
    pub fn record_quick_save_observation(&self, session: &QuickSaveObservationSession, state: QuickSaveAdded)
        -> PreferenceResult<bool> {
        let mut owner = lock(&self.transaction)?;
        if !session.bound || !self.tile_lifetimes.current(session) { return Ok(false); }
        if state == QuickSaveAdded::Unknown { return Err(invalid("not a SystemUI observation").into()); }
        let (raw, mut cfg) = self.observed_tiles(&mut owner)?;
        let Some(value) = cfg.history.observations.get_mut(&session.slot) else { return Ok(false); };
        if session.lifetime_id.as_ref() != Some(&value.lifetime_id) { return Ok(false); }
        if !owner.tiles.unreliable && value.state == state { return Ok(true); }
        value.state = state;
        self.persist_tiles(&mut owner, &raw, &cfg.history, None)?;
        Ok(true)
    }
    pub fn record_quick_save_add_result(&self, req: &QuickSaveAddRequest, added: bool) -> PreferenceResult<bool> {
        if !added { return Ok(false); }
        let mut owner = lock(&self.transaction)?;
        if self.tile_lifetimes.definitions[req.option.slot].load(Ordering::Acquire) != req.definition_generation ||
            self.tile_lifetimes.observations[req.option.slot].load(Ordering::Acquire) != req.observation_generation {
            return Ok(false);
        }
        let (raw, mut cfg) = self.observed_tiles(&mut owner)?;
        if match_observation(&cfg.options, req.option.slot) != Some(&req.option) ||
            self.tile_lifetimes.observations[req.option.slot].load(Ordering::Acquire) != req.observation_generation {
            return Ok(false);
        }
        let Some(value) = cfg.history.observations.get_mut(&req.option.slot) else { return Ok(false); };
        if !owner.tiles.unreliable && value.state == QuickSaveAdded::Added { return Ok(true); }
        value.state = QuickSaveAdded::Added;
        self.persist_tiles(&mut owner, &raw, &cfg.history, None)?;
        Ok(true)
    }
    fn observed_tiles(&self, owner: &mut DurableState) -> io::Result<(PreferenceMap, QuickSaveTileConfiguration)> {
        let result = self.backend.snapshot().and_then(|raw| self.tile_read(owner, &raw).map(|cfg| (raw, cfg)));
        if result.is_err() { owner.tiles.unreliable = true; }
        result
    }
}

pub fn quick_tile_representable_seconds(seconds: i32) -> i32 {
    if seconds <= 999 { seconds.max(1) }
    else if seconds <= 999 * 60 { (seconds / 60 * 60).max(999) }
    else { (seconds.min(86_400) / 3600 * 3600).max(999 * 60) }
}
pub fn quick_tile_step_seconds(seconds: i32, maximum: i32, forward: bool) -> i32 {
    let current = seconds.clamp(1, 86_400);
    let limit = quick_tile_representable_seconds(maximum.clamp(1, 86_400));
    let stepped = if !forward { quick_tile_representable_seconds(current - 1) }
        else if current < 999 { current + 1 }
        else if current < 999 * 60 { (current / 60 + 1) * 60 }
        else { (current / 3600 + 1) * 3600 };
    stepped.clamp(1, limit)
}
pub fn quick_tile_amount_and_unit(seconds: i32) -> Option<(i32, QuickSaveUnit)> {
    if !(1..=86_400).contains(&seconds) { return None; }
    if seconds % 3600 == 0 { Some((seconds / 3600, QuickSaveUnit::Hours)) }
    else if seconds % 60 == 0 && seconds / 60 <= 999 { Some((seconds / 60, QuickSaveUnit::Minutes)) }
    else if seconds <= 999 { Some((seconds, QuickSaveUnit::Seconds)) }
    else { None }
}

pub fn tile_duration_millis(seconds: f32) -> i64 {
    if seconds.is_finite() && seconds > 0.0 { (f64::from(seconds) * 1000.0) as i64 } else { 0 }
}
pub fn tile_duration_seconds(millis: i64) -> f32 { (millis.max(0) as f64 / 1000.0) as f32 }

#[derive(Debug, Default, Clone, Copy, PartialEq)]
pub struct RecordingTileSnapshot {
    pub listening: bool, pub active: Option<BufferSlot>, pub one_shot_enabled: bool, pub one_shot_full: bool,
    pub looping_enabled: bool, pub one_shot_seconds: f32, pub looping_seconds: f32,
    pub duration_counters_known: bool, pub command_generation: Option<u64>, pub capture_pending: bool,
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RecordingTileState { Disabled, Full, Recording, Active, Available }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RecordingTileClick { None, Start, Switch, Stop }
impl RecordingTileSnapshot {
    pub fn state(self, slot: BufferSlot) -> RecordingTileState {
        use RecordingTileState::*;
        let enabled = if slot == BufferSlot::OneShot { self.one_shot_enabled } else { self.looping_enabled };
        if !enabled { Disabled }
        else if slot == BufferSlot::OneShot && self.one_shot_full { Full }
        else if self.active != Some(slot) { Available }
        else if self.listening { Recording }
        else { Active }
    }
    pub fn shows_duration(self, slot: BufferSlot) -> bool { !(self.listening && self.active == Some(slot)) }
    pub fn click(self, slot: BufferSlot, queued_capture: Option<BufferSlot>) -> RecordingTileClick {
        use RecordingTileClick::*;
        let state = queued_capture.map_or(self, |active| Self { active: Some(active), listening: true, ..self });
        match state.state(slot) {
            RecordingTileState::Disabled | RecordingTileState::Full => None,
            RecordingTileState::Recording => Stop,
            _ if state.listening => Switch,
            _ => Start,
        }
    }
    pub fn fail_closed(self) -> Self {
        Self { one_shot_seconds: self.one_shot_seconds, looping_seconds: self.looping_seconds,
            duration_counters_known: self.duration_counters_known, ..Self::default() }
    }
    pub fn stopped(mut self, last_live: Option<Self>) -> Self {
        self.listening = false;
        self.capture_pending = false;
        if let Some(live) = last_live.filter(|s| s.duration_counters_known) {
            self.one_shot_seconds = live.one_shot_seconds;
            self.looping_seconds = live.looping_seconds;
            self.duration_counters_known = true;
        }
        self
    }
    pub fn after_clear(mut self, slot: BufferSlot) -> Self {
        match slot {
            BufferSlot::OneShot => { self.one_shot_full = false; self.one_shot_seconds = 0.0; }
            BufferSlot::Looping => self.looping_seconds = 0.0,
        }
        self
    }
}

/// Small process-local generation cell; never hold it while calling Android or touching disk.
#[derive(Default)]
struct FullObservation { epoch: u64, generation: u64, full: bool }
#[derive(Default)]
pub struct QuickTileFullCache(Mutex<FullObservation>);
impl QuickTileFullCache {
    /// Memory only. Use the configuration epoch returned by capture preparation, never
    /// resample a new epoch on behalf of a store that has not adopted that configuration.
    pub fn observe(&self, configuration_epoch: u64, full: bool) -> Option<u64> {
        let mut value = self.0.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        if value.epoch != configuration_epoch { return None; }
        value.generation = value.generation.checked_add(1)?;
        value.full = full;
        Some(value.generation)
    }
    pub fn configuration_epoch(&self) -> u64 {
        self.0.lock().unwrap_or_else(std::sync::PoisonError::into_inner).epoch
    }
    /// Called under the preference transaction after successful size/input invalidation.
    pub(super) fn invalidate(&self, reset_full: bool) -> u64 {
        let mut value = self.0.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        value.epoch = value.epoch.saturating_add(1);
        if reset_full { value.full = false; }
        value.generation
    }
    pub fn latest(&self) -> (u64, bool) {
        let value = self.0.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        (value.generation, value.full)
    }
}
impl<B: PreferenceBackend> RecorderPreferences<B> {
    /// Worker only. Call with an observation produced by the still-current live store.
    pub fn persist_tile_full_observation(&self, expected: u64) -> io::Result<bool> {
        let mut owner = lock(&self.transaction)?;
        let (generation, full) = self.tile_full.latest();
        if generation == 0 || generation != expected || generation <= owner.tile_full_invalid_through { return Ok(false); }
        let result = self.backend.snapshot().and_then(|raw| {
            if raw.get(&QUICK_TILE_ONE_SHOT_FULL) != Some(&PrefValue::Boolean(full)) ||
                owner.write_uncertain.contains(&QUICK_TILE_ONE_SHOT_FULL) {
                self.backend.apply(&[(QUICK_TILE_ONE_SHOT_FULL, Some(PrefValue::Boolean(full)))].into())?;
            }
            Ok(())
        });
        if let Err(error) = result {
            owner.write_uncertain.insert(QUICK_TILE_ONE_SHOT_FULL);
            return Err(error);
        }
        owner.write_uncertain.remove(&QUICK_TILE_ONE_SHOT_FULL);
        Ok(true)
    }
    pub fn cache_tile_durations(&self, snapshot: RecordingTileSnapshot) -> io::Result<()> {
        if !snapshot.duration_counters_known { return Ok(()); }
        self.backend.apply(&[
            (QUICK_TILE_ONE_SHOT_DURATION_MILLIS, Some(PrefValue::Long(tile_duration_millis(snapshot.one_shot_seconds)))),
            (QUICK_TILE_LOOPING_DURATION_MILLIS, Some(PrefValue::Long(tile_duration_millis(snapshot.looping_seconds)))),
        ].into())
    }
    /// IO worker only. The caller discards hydration when a newer live generation won.
    pub fn read_stopped_tile_snapshot(&self) -> io::Result<RecordingTileSnapshot> {
        let state = lock(&self.transaction)?;
        let capture = lock(&self.capture)?;
        let raw = self.backend.snapshot()?;
        let preferred = (!capture.invalidated).then(|| BufferSlot::read_preferred(&raw)).flatten();
        drop(capture);
        let retention = (!state.retention_unproven).then(|| self.retention_read(&raw).resolve(|| self.history_may_exist())).flatten();
        let input = RecorderConfiguration::decode(&raw).input;
        let one_shot_enabled = retention.is_some_and(|r| r.configuration.normalized(BufferSlot::OneShot, input) > 0);
        let looping_enabled = retention.is_some_and(|r| r.configuration.normalized(BufferSlot::Looping, input) > 0);
        let one_shot_full = if state.write_uncertain.contains(&QUICK_TILE_ONE_SHOT_FULL) { true }
            else { boolean(&raw, QUICK_TILE_ONE_SHOT_FULL, false) };
        let active = preferred;
        Ok(RecordingTileSnapshot {
            active, one_shot_enabled, one_shot_full, looping_enabled,
            one_shot_seconds: tile_duration_seconds(long(&raw, QUICK_TILE_ONE_SHOT_DURATION_MILLIS).unwrap_or(0)),
            looping_seconds: tile_duration_seconds(long(&raw, QUICK_TILE_LOOPING_DURATION_MILLIS).unwrap_or(0)),
            duration_counters_known: true, ..RecordingTileSnapshot::default()
        })
    }
}
