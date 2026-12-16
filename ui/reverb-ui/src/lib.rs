//! Library interaction policy. No platform handles, capture, audio or persistence.
#![no_std]
#![forbid(unsafe_code)]

pub mod calibration;
pub mod curve;
pub mod focus;
pub mod gesture;
pub mod home;
pub mod incidents;
pub mod layers;
pub mod library_catalog;
pub mod library_controller;
pub mod library_info;
pub mod library_rows;
pub mod layout;
pub mod onboarding;
pub mod quick_tiles;
pub mod recording_rename;
mod range;
pub mod retention;
pub mod seek;

#[derive(Clone, Copy, Debug)]
pub enum Gesture {
    Tap,
    LeadingHold,
    Hold,
    SelectFromMenu,
}

/// Live controller facts for the target, after adapter-level admission checks.
#[derive(Default, Clone, Copy)]
pub struct Row {
    pub saving_trim: bool,
    pub renaming: bool,
    pub info_open: bool,
    pub pending_save: bool,
    pub locally_busy: bool,
    pub selecting: bool,
    pub expanded: bool,
}

/// Commands apply to the same recording that supplied the facts. Toggle is
/// distinct from Select: selecting from the menu must never deselect the row.
#[derive(Debug, PartialEq, Eq)]
pub enum Action {
    Ignore,
    DismissInfo,
    OpenMenu,
    CloseMenuExpand,
    CloseMenuCollapse,
    CloseMenuToggle,
    Toggle,
    CloseMenuCollapseToggle,
    CloseMenuCollapseSelect,
}

impl Row {
    pub fn route(self, gesture: Gesture) -> Action {
        use Action::*;
        use Gesture::*;
        match gesture {
            Tap if !self.saving_trim && !self.renaming && self.info_open => DismissInfo,
            _ if self.pending_save => Ignore,
            SelectFromMenu if !self.saving_trim => CloseMenuCollapseSelect,
            _ if self.renaming || self.info_open => Ignore,
            Hold if !self.locally_busy && !self.selecting => OpenMenu,
            _ if self.saving_trim => Ignore,
            Tap if self.selecting => CloseMenuToggle,
            Tap if self.expanded => CloseMenuCollapse,
            Tap => CloseMenuExpand,
            LeadingHold => CloseMenuCollapseToggle,
            Hold if !self.locally_busy => Toggle,
            _ => Ignore,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct Position {
    pub index: usize,
    pub offset: i32,
}

/// A keyed reveal is transient. Only an ordinary position can enter saved state.
#[derive(Debug, Default)]
pub enum Request<K> {
    #[default]
    Idle,
    Restore(Position),
    Reveal(K),
}

impl<K> Request<K> {
    /// Resolve against this layout's catalog, including pending rows and headers.
    /// No resolver means "not ready"; a resolver returning None means "removed".
    pub fn placement(
        &mut self,
        count: usize,
        lookup: Option<impl FnOnce(&K) -> Option<usize>>,
    ) -> Option<Position> {
        match self {
            Self::Idle => None,
            Self::Restore(p) if p.index < count => Some(*p),
            Self::Restore(_) => Some(Position { index: count.checked_sub(1)?, offset: 0 }),
            Self::Reveal(key) => match lookup?(key).filter(|&i| i < count) {
                Some(index) => Some(Position { index, offset: 0 }),
                None => {
                    *self = Self::Idle;
                    None
                }
            },
        }
    }

    pub fn placed(&mut self, actual: Option<Position>) {
        if actual.is_some() {
            *self = Self::Idle;
        }
    }

    pub fn cancel_reveal(&mut self) {
        if matches!(self, Self::Reveal(_)) {
            *self = Self::Idle;
        }
    }

    pub fn save(&self, actual: Option<Position>) -> Position {
        match self {
            Self::Restore(p) => *p,
            _ => actual.unwrap_or_default(),
        }
    }
}

/// Visual jump only. Suppression survives recreation, while generations are
/// local to the active owner. A stale completion must not retire its successor.
#[derive(Debug, PartialEq, Eq)]
pub enum RevealAction {
    Reuse,
    Start,
    StartSuppressed,
    Stale,
    Retire,
    Accept,
}

impl RevealAction {
    pub fn begin(same_token: bool, suppressed: bool) -> Self {
        match (same_token, suppressed) {
            (true, _) => Self::Reuse,
            (false, true) => Self::StartSuppressed,
            (false, false) => Self::Start,
        }
    }

    pub fn complete(owns_request: bool, still_current: bool, suppressed: bool) -> Self {
        match (owns_request, still_current, suppressed) {
            (false, _, _) => Self::Stale,
            (true, true, false) => Self::Accept,
            _ => Self::Retire,
        }
    }
}

/// Main screen state and derived visibility. The low word is the view snapshot;
/// the high word preserves every bit of the signed Settings buffer target.
/// Only the four panel flags and target come from saved state. Motion progress
/// stays on the host: the reducer sees gesture boundaries, never frame ticks.
pub mod main_screen {
    const SETTINGS: i32 = 1;
    const LIBRARY: i32 = 2;
    const INCIDENTS: i32 = 4;
    const ABOUT: i32 = 8;
    const INCIDENT_MOTION: i32 = 16;
    const SELECTING: i32 = 32;
    const EXPANDED: i32 = 64;
    const UNDO: i32 = 128;
    const DRAG_SETTINGS: i32 = 256;
    const DRAG_LIBRARY: i32 = 512;
    const DRAG: i32 = DRAG_SETTINGS | DRAG_LIBRARY;
    const SAVED: i32 = SETTINGS | LIBRARY | INCIDENTS | ABOUT;
    const INPUT: i32 = SAVED | INCIDENT_MOTION | SELECTING | EXPANDED | UNDO | DRAG;

    const OVERLAY: i32 = 1024;
    const SETTINGS_ACTIVE: i32 = 2048;
    const INCIDENTS_BACK: i32 = 4096;
    const LIBRARY_ACTIVE: i32 = 8192;
    const LIBRARY_BACK: i32 = 16384;
    const HOME: i32 = 32768;
    const DELIVERY: i32 = 65536;

    const RESTORE: i32 = 0;
    const SAVED_RECORDING: i32 = 1001;
    const LIBRARY_SETTINGS: i32 = 1002;
    const LIBRARY_INCIDENTS: i32 = 1003;
    const START: i32 = 1004;
    const END: i32 = 1005;
    const CANCEL: i32 = 1006;

    // A positive flag opens/enables, its negative closes/disables. Composite
    // actions are atomic, including the saved-recording notification route.
    pub fn navigate(state: i64, event: i32, target: i32, a: f32, b: f32) -> i64 {
        let mut bits = state as i32 & INPUT;
        let mut code = (state >> 32) as i32;
        match event {
            RESTORE => {
                bits &= SAVED;
                code = target;
                if bits & INCIDENTS != 0 { bits |= INCIDENT_MOTION; }
            }
            SAVED_RECORDING => {
                bits = (bits & !(SETTINGS | ABOUT | INCIDENTS | DRAG)) | LIBRARY;
                code = -1;
            }
            LIBRARY_SETTINGS => {
                bits = (bits & !LIBRARY) | SETTINGS;
                code = -1;
            }
            LIBRARY_INCIDENTS => bits = (bits & !LIBRARY) | INCIDENTS,
            START => {
                bits &= !DRAG;
                if a <= b * 0.48 {
                    bits |= DRAG_SETTINGS;
                    code = -1;
                } else if a >= b * 0.52 {
                    bits |= DRAG_LIBRARY;
                }
            }
            END => {
                if bits & DRAG_SETTINGS != 0 {
                    if a >= 0.12 { bits |= SETTINGS; } else { bits &= !SETTINGS; code = -1; }
                } else if bits & DRAG_LIBRARY != 0 {
                    if b >= 0.12 { bits |= LIBRARY; } else { bits &= !LIBRARY; }
                }
                bits &= !DRAG;
            }
            CANCEL => bits &= !DRAG,
            _ => {
                let flag = event.wrapping_abs();
                if !matches!(flag, SETTINGS | LIBRARY | INCIDENTS | ABOUT | INCIDENT_MOTION | SELECTING | EXPANDED | UNDO) {
                    return state;
                }
                if event > 0 { bits |= flag; } else { bits &= !flag; }
                if flag == SETTINGS { code = if event > 0 { target } else { -1 }; }
            }
        }

        if bits & (INCIDENTS | INCIDENT_MOTION) != 0 { bits |= OVERLAY; }
        if bits & ABOUT == 0 {
            if bits & SETTINGS != 0 { bits |= SETTINGS_ACTIVE; }
            if bits & INCIDENTS != 0 { bits |= INCIDENTS_BACK; }
            if bits & (LIBRARY | OVERLAY) == LIBRARY {
                bits |= LIBRARY_ACTIVE;
                if bits & (SETTINGS | SELECTING | EXPANDED) == 0 { bits |= LIBRARY_BACK; }
            }
            if bits & (SETTINGS | LIBRARY | OVERLAY) == 0 { bits |= HOME; }
            if bits & (LIBRARY_ACTIVE | UNDO) != (LIBRARY_ACTIVE | UNDO) { bits |= DELIVERY; }
        }
        (i64::from(code) << 32) | i64::from(bits)
    }

    /// Surface eligibility is independent of paint opacity. A reveal retains
    /// the destination, but only a navigation commit can transfer input.
    pub fn surfaces(state: i64, facts: i32) -> i32 {
        let bits = state as i32;
        let home = bits & HOME != 0;
        let settings = bits & SETTINGS_ACTIVE != 0;
        let library = bits & (LIBRARY_ACTIVE | SETTINGS) == LIBRARY_ACTIVE;
        let toolbar = library && facts & 1 == 0;
        let mount_settings = bits & (SETTINGS | DRAG_SETTINGS) != 0 || facts & (2 | 256) != 0;
        let mount_library = bits & (LIBRARY | DRAG_LIBRARY) != 0 || facts & (4 | 512) != 0;
        let feedback = home && bits & DRAG == 0 && facts & 8 != 0;
        i32::from(home)
            | (i32::from(settings) << 1)
            | (i32::from(library) << 2)
            | (i32::from(toolbar) << 3)
            | (i32::from(bits & SETTINGS != 0) << 4)
            | (i32::from(bits & LIBRARY != 0) << 5)
            | (i32::from(bits & ABOUT != 0) << 6)
            | (i32::from(bits & OVERLAY != 0) << 7)
            | (i32::from(mount_settings) << 8)
            | (i32::from(mount_library) << 9)
            | (i32::from(feedback) << 10)
    }

    /// One discrete projection for the Android frame owner. Keep the lower
    /// 54-bit layer layout, but use its delivery slot for save visibility:
    /// delivery already lives on the navigation word. The ten upper bits
    /// hold admission + mount leases, never included in either token row.
    pub fn shell(state: i64, facts: i32) -> i64 {
        let bits = state as i32;
        let surfaces = surfaces(state, facts);
        let layers = crate::layers::project(
            (bits & (SETTINGS | LIBRARY))
                | (i32::from(bits & OVERLAY != 0) << 2)
                | (i32::from(bits & SELECTING != 0) << 4)
                | ((facts & 4) << 3) // Library revealed
                | ((facts & 0x70) << 2) // preview, retained Settings and Library
                | ((facts & 1) << 9) // modal
                | ((facts & 128) << 3), // backdrop
        );
        layers | (i64::from(surfaces & 1024) >> 6) | (i64::from(surfaces & 1023) << 54)
    }

    #[test]
    fn shell_matches_separate_mount_input_and_paint_for_all_panel_facts() {
        // Generate navigation words through the same reducer; keep the old
        // adapter's layer packing as an independent compatibility oracle.
        for route in 0..=255 {
            for drag in [0, DRAG_SETTINGS, DRAG_LIBRARY] {
                let state = navigate(i64::from(route | drag), if route & UNDO != 0 { UNDO } else { -UNDO }, -1, 0., 0.);
                let state = state | (i64::from(i32::MIN) << 32);
                for f in 0..1024 {
                    let plan = shell(state, f);
                    let legacy = (route & 3)
                        | if route & (INCIDENTS | INCIDENT_MOTION) != 0 { 4 } else { 0 }
                        | if state as i32 & DELIVERY != 0 { 8 } else { 0 }
                        | if route & SELECTING != 0 { 16 } else { 0 }
                        | if f & 4 != 0 { 32 } else { 0 }
                        | if f & 16 != 0 { 64 } else { 0 }
                        | if f & 32 != 0 { 128 } else { 0 }
                        | if f & 64 != 0 { 256 } else { 0 }
                        | if f & 1 != 0 { 512 } else { 0 }
                        | if f & 128 != 0 { 1024 } else { 0 };
                    let admission = surfaces(state, f & 0x30f);
                    assert_eq!((plan as u64 >> 54) as i32, admission & 1023);
                    assert_eq!(plan & 16 != 0, admission & 1024 != 0);
                    assert_eq!(plan & ((1i64 << 54) - 1) & !16, crate::layers::project(legacy) & !16);
                }
            }
        }
    }

    #[test]
    fn only_a_committed_surface_or_modal_can_take_input() {
        for restored in 0..16 {
            let state = navigate(restored, RESTORE, -1, 0., 0.);
            let ready = surfaces(state, 8);
            assert!((ready & 7).count_ones() <= 1);
            assert_eq!(ready & 8 != 0, ready & 4 != 0);
            assert_eq!(surfaces(state, 9) & 8, 0);
            assert_eq!(ready & 1024 != 0, ready & 1 != 0);
            assert_eq!(surfaces(state, 0) & 1024, 0);
            for (y, mask) in [(0., 256), (100., 512)] {
                let preview = navigate(state, START, -1, y, 100.);
                let first = surfaces(preview, 8);
                assert_eq!(first & 255, ready & 255);
                assert_eq!(first & 1024, 0);
                assert_ne!(first & mask, 0);
                let cancelled = navigate(preview, CANCEL, -1, 0., 0.);
                assert_ne!(surfaces(cancelled, first & 768) & mask, 0);
            }
        }
    }

    #[test]
    fn restored_incidents_hold_back_until_motion_exits() {
        let restored = navigate(i64::from(SAVED | UNDO), RESTORE, i32::MIN, 0., 0.);
        assert_eq!((restored >> 32) as i32, i32::MIN);
        assert_eq!(restored as i32 & INPUT, SAVED | INCIDENT_MOTION);
        let opened = navigate(restored, SAVED_RECORDING, 0, 0., 0.);
        assert_eq!(opened >> 32, -1);
        assert_eq!(opened as i32, LIBRARY | INCIDENT_MOTION | OVERLAY | DELIVERY);
        let settled = navigate(opened, -INCIDENT_MOTION, 0, 0., 0.);
        assert_eq!(settled as i32, LIBRARY | LIBRARY_ACTIVE | LIBRARY_BACK | DELIVERY);
    }

    #[test]
    fn panel_boundaries_include_exact_edges_and_preserve_dead_zone() {
        for (y, panel) in [(48., SETTINGS), (50., 0), (52., LIBRARY)] {
            let drag = navigate(0, START, 0, y, 100.);
            for (progress, expected) in [(0.119, 0), (0.12, panel), (f32::NAN, 0)] {
                let end = navigate(drag, END, 0, progress, progress);
                assert_eq!(end as i32 & INPUT, expected);
            }
            assert_eq!(navigate(drag, CANCEL, 0, 0., 0.) as i32 & INPUT, 0);
        }
    }
}

/// Shared Settings and Quick Settings wheel policy. Drag samples stay local;
/// only an attempted edit, a published capacity, or a wire conversion enters.
pub mod duration {
    const DAY: i32 = 86_400;
    const LAST_MINUTE: i32 = 999 * 60;

    pub(crate) fn tile_floor(seconds: i32) -> i32 {
        match seconds.clamp(1, DAY) {
            n @ 1..=999 => n,
            n @ 1000..=LAST_MINUTE => (n / 60 * 60).max(999),
            n => (n / 3600 * 3600).max(LAST_MINUTE),
        }
    }

    pub fn unit(seconds: i32) -> Option<i32> {
        if tile_floor(seconds) != seconds {
            return None;
        }
        Some(if seconds % 3600 == 0 { 3600 } else if seconds % 60 == 0 { 60 } else { 1 })
    }

    pub enum Edit { Set, Forward, Backward, Settle }

    pub struct Wheel {
        pub tile: bool,
        pub enabled: bool,
        pub live_owner: bool,
        pub interacting: bool,
        pub same_gesture: bool,
    }

    impl Wheel {
        pub fn edit(self, event: Edit, value: i32, maximum: i32) -> Option<i32> {
            if !self.enabled || !self.live_owner { return None; }
            let current = value.clamp(1, DAY);
            let next = match event {
                Edit::Settle if !self.interacting || !self.same_gesture => return None,
                Edit::Settle => current,
                _ if self.interacting => return None,
                Edit::Set => current,
                Edit::Backward => current - 1,
                Edit::Forward if !self.tile || current < 999 => current + 1,
                Edit::Forward if current < LAST_MINUTE => (current / 60 + 1) * 60,
                Edit::Forward => (current / 3600 + 1) * 3600,
            };
            let bounded = next.clamp(1, maximum.clamp(1, DAY));
            Some(if self.tile { tile_floor(bounded) } else { bounded })
        }
    }

    #[test]
    fn gesture_ownership_and_step_boundaries() {
        let wheel = |tile, interacting, same_gesture| Wheel {
            tile, enabled: true, live_owner: true, interacting, same_gesture,
        };
        assert_eq!(wheel(true, false, false).edit(Edit::Forward, 999, DAY), Some(1020));
        assert_eq!(wheel(false, false, false).edit(Edit::Forward, 999, DAY), Some(1000));
        assert_eq!(wheel(true, false, false).edit(Edit::Backward, 61200, DAY), Some(59940));
        assert_eq!(wheel(true, true, true).edit(Edit::Settle, 61200, 61199), Some(59940));
        assert_eq!(wheel(true, true, false).edit(Edit::Settle, 20, DAY), None);
        assert_eq!(wheel(true, true, true).edit(Edit::Set, 20, DAY), None);
        assert_eq!(wheel(true, false, true).edit(Edit::Settle, 20, DAY), None);
        assert_eq!(unit(1000), None);
        assert_eq!(unit(3600), Some(3600));
    }
}

/// Retained Settings screen. Android keeps immutable payloads, platform identities
/// and durable transaction. Actions project gates once, never on frame reads.
pub mod settings {
    pub mod draft;
    pub mod audio;
    /// Android keeps Activity/launcher identity and supplies facts at each
    /// real boundary. No read before leaving a panel authorizes a later grant.
    pub fn preferences(op: i32, facts: i32) -> i32 {
        let has = |bit| facts & bit != 0;
        match op {
            // Shared hydration: stop, immediate replacement, warn and wait, wait.
            6 if has(1) => 0,
            6 if has(2) => 1,
            6 if has(4) => 3,
            6 => 2,
            // Only increases in the active unit or geometry changes invalidate full.
            7 => i32::from(has(15) || if has(16) { has(32) } else { has(64) }),
            // Silence fallback is display-only. Bind explicit restart writes,
            // overlay recheck, dismissal and tile invalidation before any IO.
            8 => i32::from(!has(1) || has(2))
                | (i32::from(has(4)) << 1)
                | (i32::from(has(4) && has(8)) << 2)
                | (i32::from(has(4) && !has(8)) << 3)
                | (i32::from(has(16)) << 4),
            // Decide after retiring a previous request (notification may reenter).
            9 => if has(1) && !has(2) { 2 } else { 1 },
            10 => i32::from(has(1) && !has(2)), // current return + available
            11 if !has(1) || (has(2) && has(4)) => 0,
            11 if has(2) => 2, // observe overlay
            11 => 1, // disable
            // Storage rows require a focused feature window. Background
            // toolbar actions need the original activation but not focus.
            12 => match facts & 7 {
                0 if has(8) => 1,
                1 if has(8) && has(16) => 2,
                2..=4 => (facts & 7) + 1,
                _ => 0,
            },
            13 => (facts & 7) | (i32::from(has(2 | 4)) << 3),
            // Channel, format, rate, source, route, compression, level and
            // notification. Only explicit output defeats commit convergence.
            14 => {
                let commands = [2, 3, 1, 3, 3, 5, 4, 4];
                commands.iter().enumerate().fold(0, |word, (i, c)| word | (*c << (i * 3)))
            }
            15 => audio::sources(facts),
            16 => audio::routes(facts != 0),
            17 => audio::resolve(facts),
            _ => 0,
        }
    }

    /// Boot admission requires a known, enabled, durably published choice.
    /// bit 5 requests a revision change; bit 6 issues a write receipt.
    pub fn restart(event: i32, facts: i32) -> i32 {
        const LOADED: i32 = 1;
        const ENABLED: i32 = 2;
        const SAVING: i32 = 4;
        const PENDING: i32 = 8;
        const UNKNOWN: i32 = 16;
        const REVISE: i32 = 32;
        const WRITE: i32 = 64;
        let old = facts & 31;
        let current = facts & 32 != 0;
        let resolved = LOADED | ((facts >> 5) & ENABLED);
        match event {
            0 if current && old & (SAVING | PENDING | UNKNOWN) == 0 => resolved,
            1 => resolved | (old & UNKNOWN) | SAVING | REVISE | WRITE,
            2 => old | PENDING | REVISE,
            3 | 4 if current && old & PENDING != 0 => {
                if event == 4 {
                    LOADED | ENABLED | (old & UNKNOWN) | SAVING | REVISE | WRITE
                } else {
                    (old & !PENDING) | REVISE
                }
            }
            5 if current && facts & 128 != 0 => LOADED | UNKNOWN,
            5 if current => resolved,
            6 if old != resolved => resolved | REVISE,
            7 => LOADED | UNKNOWN | REVISE,
            8 => i32::from(old == (LOADED | ENABLED)),
            _ => old,
        }
    }

    #[test]
    fn restart_uncertainty_outlives_refresh_and_stale_results() {
        for old in 0..32 {
            assert_eq!(restart(8, old), i32::from(old == 3));
            assert_eq!(restart(0, old | 64), old);
            assert_eq!(restart(4, old), old);
            assert_eq!(restart(5, old | 64), old);
            let pending = restart(2, old) & 31;
            let writing = restart(4, pending | 32);
            assert_eq!(writing & 127, 103 | (old & 16));
            let unknown = restart(5, (writing & 31) | 32 | 128);
            assert_eq!(restart(0, unknown | 32 | 64), 17);
            assert_eq!(restart(6, unknown | 64), 35);
            assert_eq!(restart(6, 3 | 64), 3);
        }
    }

    #[test]
    fn retry_and_permission_and_storage_decisions() {
        assert_eq!((0..8).map(|f| preferences(6, f)).sum::<i32>(), 7);
        for facts in 0..128 {
            let changed = facts & 15 != 0;
            let larger = if facts & 16 != 0 { facts & 32 != 0 } else { facts & 64 != 0 };
            assert_eq!(preferences(7, facts) != 0, changed || larger);
            let fields = preferences(8, facts);
            assert_eq!(fields & 1 != 0, facts & 3 != 1);
            assert_eq!(fields & 4 != 0, facts & 12 == 12);
            assert_eq!(fields & 8 != 0, facts & 12 == 4);
        }
        assert_eq!(preferences(12, 1 | 8), 0);
        assert_eq!(preferences(12, 1 | 8 | 16), 2);
        assert_eq!(preferences(12, 4), 5);
        assert_eq!(preferences(11, 7), 0);
        assert_eq!(preferences(10, 3), 0);
    }


    /// Low six input bits match settings_chrome, plus directory selection.
    /// Lower three output bits resolve system Back; only Confirm changes to
    /// immediate Undo for the toolbar. A permission review blocks commits,
    /// never Back. The current save must still pass its own preflight.
    pub fn actions(facts: i32) -> i32 {
        let dirty = facts & 1 != 0;
        let blocked = facts & 62 != 0;
        let back = if facts & (2 | 16) != 0 { 1 } // writing or wheel in flight
            else if facts & 8 != 0 { 2 } // close tile editor
            else if facts & 4 != 0 { 3 } // cancel calibration
            else if dirty { 4 } // confirm or undo
            else { 0 };
        back | (i32::from(blocked) << 3)
            | (i32::from(dirty && !blocked) << 4)
            | (i32::from(facts & (8 | 16) == 0) << 5)
            | (i32::from(facts & (31 | 64) == 0) << 6)
    }

    /// The launcher stays occupied across retirement until the old callback.
    /// A single host-owned String slot carries the already validated result.
    pub fn picker(word: i32) -> i32 {
        const PANEL: i32 = 1;
        const WAITING: i32 = 2;
        const RETIRED: i32 = 4;
        const VALUE: i32 = 8;
        let mut state = word & 15;
        let accepts = |s: i32| s & 7 == PANEL | WAITING;
        match word >> 4 {
            1 => state |= PANEL,
            2 | 4 => {
                state &= PANEL | WAITING;
                if word >> 4 == 2 { state &= !PANEL; }
                if state & WAITING != 0 { state |= RETIRED; }
            }
            3 if state & (PANEL | WAITING | VALUE) == PANEL => state = PANEL | WAITING | 64,
            5 | 6 if state & WAITING != 0 => {
                let store = accepts(state) && word >> 4 == 6;
                state &= PANEL;
                if store { state |= VALUE | 128; }
            }
            8 if state & (PANEL | VALUE) == PANEL | VALUE => state = (state & !VALUE) | 256,
            _ => {}
        }
        state | (i32::from(accepts(state)) << 4)
            | (i32::from(accepts(state) || state & VALUE != 0) << 5)
    }

    /// Map changes of the live presentation to ordered native effects.
    /// Previous identities are compared at their source, never sent across JNI.
    pub fn reconcile(facts: i32) -> i32 {
        let has = |mask| facts & mask != 0;
        let lifetime = has(1 | 4 | 8);
        let reset = has(64);
        let dirty = has(8192);
        i32::from(has(1 | 2 | 16 | 32) || !dirty || !has(1024))
            | (i32::from(lifetime || has(16 | 32) || reset) << 1)
            | (i32::from(has(1 | 128) || reset) << 2)
            | (i32::from(lifetime && (!has(1024) || !has(2048))) << 3)
            | (i32::from(has(16384) && has(1 | 256 | 512)) << 4)
            | (i32::from(has(4096) && !dirty && reset) << 5)
            | (i32::from(lifetime || has(256)) << 6)
    }

    #[test]
    fn pending_edits_back_and_admission_have_different_owners() {
        for facts in 0..128 {
            let policy = actions(facts);
            let dirty = facts & 1 != 0;
            let saving = facts & 2 != 0;
            let measuring = facts & 4 != 0;
            let tile = facts & 8 != 0;
            let wheel = facts & 16 != 0;
            let permission = facts & 32 != 0;
            let blocked = saving || measuring || tile || wheel || permission;
            assert_eq!(policy & 8 != 0, blocked);
            assert_eq!(policy & 16 != 0, dirty && !blocked);
            assert_eq!(policy & 32 != 0, !tile && !wheel);
            assert_eq!(policy & 64 != 0, !(saving || wheel || tile || measuring || dirty || facts & 64 != 0));
            assert_eq!(policy & 7, if saving || wheel { 1 } else if tile { 2 }
                else if measuring { 3 } else if dirty { 4 } else { 0 });
        }
    }

    #[test]
    fn retired_picker_drains_old_callback_before_accepting_another_request() {
        let step = |state, event| picker((state & 15) | (event << 4));
        let waiting = step(1, 3);
        assert_eq!(waiting, 3 | 16 | 32 | 64);
        let reopened = step(step(waiting, 2), 1);
        assert_eq!(step(reopened, 3), 7);
        assert_eq!(step(reopened, 6), 1);
        let pending = step(waiting, 6);
        assert_eq!(pending, 9 | 32 | 128);
        assert_eq!(step(pending, 7), 9 | 32);
        assert_eq!(step(step(pending, 5), 8), 1 | 256);
        assert_eq!(step(step(pending, 8), 8), 1);
    }

    #[test]
    fn reconciliation_leaves_stable_edits_and_unchanged_directory_alone() {
        let steady = 1024 | 2048 | 4096 | 8192 | 16384;
        assert_eq!(reconcile(steady), 0);
        assert_eq!(reconcile(steady | 32), 3);
        assert_eq!(reconcile(steady | 256), 16 | 64);
        assert_eq!(reconcile(steady & !8192 | 64), 1 | 2 | 4 | 32);
        assert_eq!(reconcile(1), 1 | 2 | 4 | 8 | 64);
    }

    /// Recording, storage and warning rows share a discrete projection.
    /// The owner still checks all real input and permission requests.
    pub fn sections(facts: i32) -> i32 {
        let has = |flag| facts & flag != 0;
        let editable = has(1) && !has(2);
        let enabled = has(8);
        let pending = has(16);
        let missing = has(64);
        let description = if has(32) { 1 } else if pending { 2 }
            else if enabled && missing { 3 } else { 0 };
        i32::from(editable)
            | (i32::from(has(128) && !has(256)) << 1)
            | (i32::from(has(4) && !has(2)) << 2)
            | (i32::from(pending || enabled) << 3)
            | (description << 4)
            | (i32::from(missing || has(512 | 1024)) << 6)
            | (i32::from(has(2048) && !has(4096)) << 7)
    }

    #[test]
    fn restart_explanation_priority_and_saving_do_not_hide_background_warning() {
        let warning = 1 | 4 | 8 | 64;
        assert_eq!(sections(warning), 1 | 4 | 8 | 48 | 64);
        assert_eq!(sections(warning | 16 | 2), 8 | 32 | 64);
        assert_eq!(sections(warning | 16 | 32 | 2), 8 | 16 | 64);
        assert_eq!(sections(128 | 512 | 2048), 2 | 64 | 128);
        assert_eq!(sections(128 | 256 | 2048 | 4096), 0);
    }

    const ACTIVE: i32 = 1;
    const HYDRATED: i32 = 2;
    const READY: i32 = 4;
    const SAVING: i32 = 8;
    const DISPOSED: i32 = 16;
    const READ: i32 = 32;
    const INPUT: i32 = 64;
    const RESET: i32 = 128;
    const REPUBLISH: i32 = 256;
    const KEEP_EDITS: i32 = 512;
    const KEEP_OUTPUT: i32 = 1024;

    const OPEN: i32 = 1;
    const CLOSE: i32 = 2;
    const READING: i32 = 3;
    const LOADED: i32 = 4;
    const SUPERSEDED: i32 = 5;
    const BEGIN_SAVE: i32 = 6;
    const COMMITTED: i32 = 7;
    const FINISHED: i32 = 8;
    const DISPOSE: i32 = 9;
    const EDIT: i32 = 10;

    pub fn transition(state: i32, event: i32, dirty: bool, edited: bool, output_changed: bool) -> i32 {
        let mut next = state & (ACTIVE | HYDRATED | READY | SAVING | DISPOSED);
        match event {
            OPEN => next |= ACTIVE,
            CLOSE => next &= !ACTIVE,
            READING => next &= !READY,
            LOADED => next |= HYDRATED | READY,
            SUPERSEDED => {
                if next & (ACTIVE | SAVING) == ACTIVE && dirty {
                    next |= READY | REPUBLISH;
                }
            }
            BEGIN_SAVE => next |= SAVING, // ordinary edits remain legal during Save
            COMMITTED => {
                if edited {
                    next |= KEEP_EDITS;
                    if output_changed { next |= KEEP_OUTPUT; }
                }
            }
            FINISHED => next &= !SAVING,
            DISPOSE => next = (next | DISPOSED) & !READY,
            EDIT => {}
            _ => return state,
        }
        if matches!(event, OPEN | CLOSE | FINISHED) && next & DISPOSED == 0 {
            next &= !READY;
            if next & SAVING == 0 {
                if next & ACTIVE == 0 {
                    next |= RESET;
                } else if next & HYDRATED != 0 && dirty {
                    next |= READY;
                }
            }
        }
        if next & (ACTIVE | DISPOSED) == ACTIVE {
            if next & SAVING == 0 && !dirty { next |= READ; }
            if next & (HYDRATED | READY) == (HYDRATED | READY) { next |= INPUT; }
        }
        next
    }

    #[test]
    fn old_save_cannot_enable_reopened_clean_or_unhydrated_controls() {
        for hydrated in [false, true] {
            for dirty in [false, true] {
                let step = |state, event| transition(state, event, dirty, false, false);
                let panel = if hydrated { ACTIVE | HYDRATED | READY } else { ACTIVE };
                let saving = step(panel, BEGIN_SAVE);
                assert_eq!(saving & INPUT != 0, hydrated);
                let closed = step(saving, CLOSE);
                assert_eq!(closed & (RESET | INPUT | READ), 0);
                assert_ne!(step(closed, FINISHED) & RESET, 0);
                let reopened = step(closed, OPEN);
                assert_eq!(reopened & (READY | INPUT | READ), 0);
                let settled = step(reopened, FINISHED);
                assert_eq!(settled & INPUT != 0, hydrated && dirty);
                assert_eq!(settled & READ != 0, !dirty);
                let retired = step(step(reopened, DISPOSE), FINISHED);
                assert_eq!(retired & (INPUT | RESET | READ), 0);
            }
        }
    }
}

/// Renderer-independent Library chrome. The host retains the actual count
/// for locale-sensitive plurals; no strings, recording ids or handles cross.
pub mod library_chrome {
    /// Pending section, before date headers. One Retry for all visible
    /// failures. A lone catalog error uses the full body action instead.
    pub fn pending(facts: i32) -> i32 {
        let rows = facts & 3 != 0; // pending or finished
        let recovering = facts & 4 == 0;
        let recovery_error = facts & 8 != 0;
        let catalog_error = facts & 16 != 0;
        let failed_job = facts & 32 != 0;
        let interactive = facts & 64 != 0;
        let inline = catalog_error && (rows || recovering || recovery_error);
        let retry = failed_job || recovery_error || inline;
        // Retry events use live failures, not a row retained during refresh.
        let accept = interactive && (catalog_error || failed_job || recovery_error);
        let banner = if recovery_error { 8 } else if recovering { 4 } else { 0 };
        banner | (inline as i32) << 1 | retry as i32 | (accept as i32) << 4
    }

    #[test]
    fn pending_failure_uses_one_retry_and_the_current_owner() {
        for facts in 0..128 {
            let plan = pending(facts);
            let failed = facts & (8 | 16 | 32) != 0;
            let empty_error = facts & 63 == (4 | 16);
            assert_eq!(plan & 1 != 0, failed && !empty_error);
            assert_eq!(plan & 16 != 0, failed && facts & 64 != 0);
            assert_ne!(plan & 12, 12);
        }
    }

    /// A pending row is never terminal. Predict the visible fill and exactly
    /// which work to perform at bind, never on the animation clock.
    pub fn progress(previous: f32, sample: f32, facts: i32) -> i64 {
        let failed = facts & 1 != 0;
        let reset = facts & 2 != 0;
        // Stable data, formatting revision and group boundaries are all
        // required to leave the existing native text and spinner untouched.
        let rebind = reset || facts & 28 != 28;
        let held = if reset { 0.0 } else { previous };
        let target = if failed { 0.0 }
            else if sample.is_finite() { held.max(sample.clamp(0.0, 0.99)) }
            else { held };
        let retarget = rebind || target != previous;
        (i64::from(target.to_bits()) << 32) | i64::from(rebind) |
            (i64::from(reset) << 1) | (i64::from(retarget) << 2) | (i64::from(!failed) << 3)
    }

    #[cfg(test)]
    mod progress_tests {
        use super::progress;
        fn fill(previous: f32, sample: f32, failed: bool) -> f32 {
            f32::from_bits((progress(previous, sample, 28 | i32::from(failed)) >> 32) as u32)
        }

        #[test]
        fn stale_unknown_and_invalid_samples_do_not_regress_progress() {
            for sample in [0.0, f32::NAN, f32::INFINITY, f32::NEG_INFINITY, -0.2, 0.1] {
                assert_eq!(fill(0.7, sample, false), 0.7);
            }
        }

        #[test]
        fn pending_work_cannot_claim_completion() {
            for sample in [0.99, 1.0, 3.0] {
                assert_eq!(fill(0.7, sample, false), 0.99);
            }
        }

        #[test]
        fn failure_clears_fill_and_retry_can_begin_again() {
            let failed = fill(0.9, 0.95, true);
            assert_eq!(failed, 0.0);
            assert_eq!(fill(failed, 0.05, false), 0.05);
        }

        #[test]
        fn only_continuous_progress_can_reuse_a_native_row() {
            for facts in 0..32 {
                let frame = progress(0.75, 0.25, facts);
                assert_eq!(frame & 1 == 0, matches!(facts, 28 | 29));
                assert_eq!(frame & 8 == 0, facts & 1 != 0);
                assert_eq!(frame & 4 == 0, facts == 28);
                if facts & 3 == 2 {
                    assert_eq!(f32::from_bits((frame >> 32) as u32), 0.25);
                }
            }
            assert_eq!(progress(0.1, 0.2, 28) & 15, 12);
        }
    }

    pub const EMPTY_LIST: i32 = 1;
    pub const FAILED: i32 = 2;
    pub const LOADED: i32 = 4;
    pub const REFRESHING: i32 = 8;
    pub const ACTIVE: i32 = 16;
    pub const INLINE: i32 = 32;
    pub const BUSY: i32 = 64;
    pub const CAN_DELETE: i32 = 128;
    pub const INCIDENTS: i32 = 256;
    pub const NORMAL_BAR: i32 = 512;
    pub const UNDO: i32 = 1024;

    // Body token: 0 list, 1 loading, 2 refresh failed + Retry, 3 empty.
    const NORMAL: i32 = 4;
    const PREVIEW_NORMAL: i32 = 8;
    const SELECTED: i32 = 16;
    const ALERT: i32 = 32;
    const INLINE_BACK: i32 = 64;
    const SELECTION_BACK: i32 = 128;
    const SHOW_UNDO: i32 = 256;

    // Selection slots, in order: token (glyph, localized label and callback),
    // enabled, destructive, grouped. Identities never vary during selection.
    const CLEAR: i32 = 1;
    const SHARE: i32 = 2;
    const DELETE: i32 = 3;
    const ENABLED: i32 = 4;
    const DESTRUCTIVE: i32 = 8;
    const GROUPED: i32 = 16;

    pub fn project(count: i32, facts: i32) -> i32 {
        let has = |flag| facts & flag != 0;
        let mut model = if !has(EMPTY_LIST) { 0 }
            else if has(FAILED) { 2 }
            else if !has(LOADED) { 1 }
            else if has(REFRESHING) { 0 }
            else { 3 };
        if has(INCIDENTS) { model |= ALERT; }
        if has(UNDO) { model |= SHOW_UNDO; }
        if count > 0 {
            // Normal appears only during positive predictive progress. Project
            // both poses now so the animator never calls native code per frame.
            model |= SELECTED | PREVIEW_NORMAL;
            if has(ACTIVE) { model |= SELECTION_BACK; }
            let share = if has(BUSY) { 0 } else { ENABLED };
            let delete = if has(CAN_DELETE) { share } else { 0 };
            model |= (CLEAR | ENABLED) << 10;
            model |= (SHARE | GROUPED | share) << 15;
            model |= (DELETE | GROUPED | DESTRUCTIVE | delete) << 20;
        } else {
            if has(NORMAL_BAR) { model |= NORMAL | PREVIEW_NORMAL; }
            if count == 0 && has(ACTIVE) && has(INLINE) { model |= INLINE_BACK; }
        }
        model
    }
}

/// Recording popup presentation. A missing layout is not a dismissal:
/// the current popup must stay alive until the replacement has an anchor.
pub mod recording_menu {
    pub const REQUESTED: i32 = 1;
    pub const LAID_OUT: i32 = 2;
    pub const HAS_ACTIVE: i32 = 4;
    pub const SAME_LIFETIME: i32 = 8;
    pub const BUSY: i32 = 16;
    pub const CAN_DELETE: i32 = 32;

    // Low two bits: hide, await layout, show/rebind, or replace.
    const HIDE: i32 = 0;
    const WAIT: i32 = 1;
    const SHOW: i32 = 2;
    const REPLACE: i32 = 3;
    const RENAME: u32 = 1;
    const INFO: u32 = 2;
    const SHARE: u32 = 3;
    const TRIM: u32 = 4;
    const DELETE: u32 = 5;
    const MULTI_SELECT: u32 = 6;
    const ENABLED: u32 = 8;
    const DESTRUCTIVE: u32 = 16;

    pub fn project(facts: i32) -> i32 {
        if facts & REQUESTED == 0 { return HIDE; }
        if facts & LAID_OUT == 0 { return WAIT; }
        let mut word = if facts & (HAS_ACTIVE | SAME_LIFETIME) == HAS_ACTIVE {
            REPLACE
        } else {
            SHOW
        } as u32;
        let enabled = if facts & BUSY == 0 { ENABLED } else { 0 };
        let delete = if facts & CAN_DELETE != 0 { enabled } else { 0 };
        word |= (RENAME | enabled) << 2;
        word |= (INFO | enabled) << 7;
        word |= (SHARE | enabled) << 12;
        word |= (TRIM | enabled) << 17;
        word |= (DELETE | DESTRUCTIVE | delete) << 22;
        word |= (MULTI_SELECT | enabled) << 27;
        word as i32
    }
}

/// Settings toolbar and system Back. The owner supplies live hydration admission;
/// this cannot authorize a save, discard a draft or navigate.
pub fn settings_chrome(facts: i32) -> i32 {
    // Low five: dirty, persisting, calibrating, tile open, pending duration.
    let undo = facts & 1;
    let done = facts & 64 != 0 && settings::actions(facts) & 16 != 0;
    let navigation = facts & (64 | 128) != 0; // editors or loading toolbar Back
    let intercept = facts & 512 != 0 || (facts & 256 != 0 && facts & 31 != 0);
    undo | (done as i32) << 1 | (navigation as i32) << 2 | (intercept as i32) << 3
}
