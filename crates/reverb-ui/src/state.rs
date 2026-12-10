use crate::*;
use crate::draw::Scene;
use crate::range::{self, Editor};
use std::{
    collections::{BTreeMap, BTreeSet, HashMap},
    sync::atomic::{AtomicU64, Ordering},
};

static NEXT: AtomicU64 = AtomicU64::new(1);
fn new_request() -> Request { NEXT.fetch_add(1, Ordering::Relaxed) }
const SLOP: f32 = 8.;
const LONG: u64 = 500;
const MORPH: u64 = 300;
const FINE_COMMIT_MS: u64 = 33;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Transition { Flip, Panel(Screen), Page(i8), About, Range, ChildBack }
#[derive(Clone, Copy)]
pub(crate) struct Motion {
    pub kind: Transition, pub from: f32, pub to: f32, pub started: Millis, pub duration: u64,
    pub commit_back: bool, pub reverse: bool, target: Option<Request>, resume_entry: bool,
}
impl Motion {
    pub fn at(self, now: Millis) -> f32 {
        let p = (now.saturating_sub(self.started) as f32 / self.duration.max(1) as f32).clamp(0., 1.);
        let eased = if self.kind == Transition::Flip {
            let (mut lo, mut hi) = (0_f32, 1_f32);
            for _ in 0..16 {
                let t = (lo + hi) * 0.5;
                let x = 3. * (1. - t).powi(2) * t * 0.4 + 3. * (1. - t) * t * t * 0.2 + t.powi(3);
                if x < p { lo = t; } else { hi = t; }
            }
            let t = (lo + hi) * 0.5; 3. * (1. - t) * t * t + t.powi(3)
        } else { 1. - (1. - p).powi(3) };
        self.from + (self.to - self.from) * eased
    }
    pub fn finished(self, now: Millis) -> bool { now.saturating_sub(self.started) >= self.duration }
}
#[derive(Clone, Copy)]
struct Predictive { kind: Transition, progress: f32, origin: f32, raw: f32, target: Request }
#[derive(Clone)]
struct BackTarget {
    context: SceneContext, epoch: u64, text: Option<Request>,
    selected: BTreeSet<RecordingId>, incidents: BTreeSet<IncidentId>,
    operation: BackOperation, calibration: Option<Request>, preparing: Option<(Request, Buffer, bool)>, edit_revision: u64,
}
#[derive(Clone, PartialEq)]
struct SceneContext {
    startup: Startup, screen: Screen, about: bool, page: u8,
    required: bool, restart: bool, expanded: Option<RecordingId>, editor: Option<Timeline>,
    selecting: bool, incident_selecting: bool, modal: Option<Modal>,
    retention: Option<Retention>, settings_save: Option<Request>, trim_save: Option<Request>, trim_requested: Option<RecordingId>, export: Option<Request>,
}
#[derive(Clone)]
enum BackOperation {
    Blocked, Modal, About, Text(Request), Range, Preparation(Request), Calibration(Request),
    ArmDiscard, Settings, Selection, Trim, Player, IncidentSelection, Panel(Screen), Page(u8),
}
#[derive(Clone, PartialEq, Eq, Hash)]
enum SemanticScope { Screen(Screen), Page(u8), About, Modal(u64), Timeline(Timeline), Player(RecordingId), Transient(u64) }
#[derive(Clone)]
pub(crate) enum NoticeText { Text(String), Resource(&'static str, &'static str) }
struct KeyPress { key: Key, hit: Hit, deadline: Millis, long_done: bool }

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum WheelKind { Duration, Notification }
impl WheelKind {
    fn index(self) -> usize { if self == Self::Duration {0} else {1} }
    fn control(self) -> Control { if self == Self::Duration {Control::Duration} else {Control::NotificationWheel} }
    fn of(control: &Control) -> Option<Self> { match control { Control::Duration => Some(Self::Duration), Control::NotificationWheel => Some(Self::Notification), _ => None } }
}
#[derive(Clone, PartialEq)]
enum WheelOwner {
    Range(Timeline, Selection),
    Settings { revision: u64, input: AudioInput, output: Output },
}
#[derive(Clone, PartialEq)]
struct WheelBinding { owner: WheelOwner, current: f64, maximum: f64, ready: bool }
struct WheelEpisode { token: Request, kind: WheelKind, binding: WheelBinding, valid: bool }

#[derive(Clone)]
pub(crate) struct Hit { pub node: SemanticNode, pub control: Control }
#[derive(Clone, Copy, PartialEq, Eq)]
enum Drag {
    Scroll, Flip, Reveal(Screen), DismissLibrary, Refresh, Page, About,
    Timeline, Puck, Duration, Compression, Notification, Curve(usize), Fit,
}
struct Pointer {
    id: i32, start: Point, press: Point, last: Point, started: Millis, hit: Option<Hit>,
    velocity: crate::velocity::Velocity, tool: PointerTool,
    about_panel: Option<Rect>, about_extent: f32, about_viewport: bool, about_outside: bool, about_offset: f32,
    drag: Option<Drag>, long_done: bool, gesture: Request, timeline: Option<Timeline>, projected_selection: Option<Selection>, ordinary: bool,
    moved: bool, last_jog: Millis, frame_jog: Option<Millis>, last_jog_position: f64,
    sample_time: Millis, layer: u64, boundary_origin: Option<f64>, calibration: Option<Request>,
    last_state_commit: Millis,
    raw_vertical: f64, visual_horizontal: f64, puck_start_vertical: f64, puck_tap: bool,
    puck_rect: Rect,
    wheel_rect: Rect,
    /// Timeline bounds at admission, not the moving marker's local rect.
    timeline_rect: Rect,
}
#[derive(Clone)]
struct Retry { request: Option<Request>, at: Option<Millis>, delay: u64, failure: Option<String> }
impl Default for Retry {
    fn default() -> Self { Self { request: None, at: None, delay: 250, failure: None } }
}
impl Retry {
    fn failed(&mut self, now: Millis, error: String) {
        self.failure = Some(error);
        self.at = Some(now.saturating_add(self.delay));
        self.delay = (self.delay * 2).min(8_000);
    }
}
#[derive(Clone)]
struct PendingSavedOpen { target: RecordingId, refresh: Option<Request> }
struct SettingsSave { request: Request, revision: u64, move_existing: bool }
#[derive(Clone, Copy)]
enum Work { Capture, Export(TimelineOwner), Clear, Rename, Trim, Tile, Delete, Incident }
#[derive(Clone, Copy)]
enum TimelineOwner { Buffer(Buffer) }

#[derive(Clone, Copy)]
pub(crate) struct BlobVisual {
    pub activity: f32, pub bands: [f32; 8], pub life: f32, pub presence: f32, pub silence: f32,
}
impl Default for BlobVisual {
    fn default() -> Self { Self { activity: 0., bands: [0.; 8], life: 0.38, presence: 0., silence: 0. } }
}

/// One UI-thread owner per view. External device/storage state is supplied via Update.
pub struct AppUi {
    pub(crate) saved: Snapshot,
    pub(crate) startup: Startup,
    permission_prompt_ready: bool,
    pub(crate) viewport: Viewport,
    touch_slop: f32,
    pub(crate) home_swipe: Rect,
    pub(crate) about_bounds: Rect,
    pub(crate) about_layout: Rect,
    pub(crate) about_link_failed: bool,
    about_repository: Option<Request>,
    about_drag_offset: f32, about_drag_return: Option<Millis>,
    observed_selection: Buffer,
    logical_selection: Buffer,
    export_admission: Option<Request>,
    pub(crate) appearance: Appearance,
    pub(crate) resumed: bool,
    focused_host: bool,
    host_known: bool,
    detached: bool,
    last_lease: Option<(bool, Option<Buffer>)>,
    pub(crate) capture: Capture,
    pub(crate) blobs: [Option<BlobFrame>; 2],
    capture_baseline: bool,
    pub(crate) blob_visual: [BlobVisual; 2],
    blob_clock: Option<Millis>,
    pub(crate) blob_phase: f32,
    blob_palette: Option<crate::color_motion::PaletteMotion>,
    blob_material_transition: bool,
    wheels: [crate::wheel::DurationWheel; 2],
    wheel_episode: Option<WheelEpisode>,
    wheel_rects: [Rect; 2],
    wheel_palette: Option<crate::color_motion::PaletteMotion<4>>,
    notification_expansion: Option<crate::wheel::Expansion>,
    duration_wheel_target: Option<Timeline>,
    capture_pending: Option<Request>,
    pub(crate) permissions: Permissions,
    pub(crate) settings: Option<SettingsData>,
    pub(crate) settings_base: Option<SettingsDraft>,
    edit_revision: u64,
    settings_load: Retry,
    settings_save: Option<SettingsSave>,
    options_request: Option<(Request, bool)>,
    directory_request: Option<Request>,
    auto_start_waiting: Option<Request>,
    pub(crate) onboarding: Option<OnboardingData>,
    onboarding_load: Retry,
    onboarding_finish: Option<Request>,
    calibration: Option<Request>,
    calibration_input: Option<(AudioInput, AudioEdits)>,
    calibration_owner: Option<(Screen, u8, u64)>,
    pub(crate) calibration_progress: Option<CalibrationProgress>,
    settings_discard_at: Option<(Millis, u64)>,
    pub(crate) pending_retention_focus: Option<Buffer>,
    pub(crate) focus_scroll_redraw: bool,
    pub(crate) library: LibraryData,
    library_request: Option<Request>,
    pub(crate) incidents: IncidentsData,
    pub(crate) selected: BTreeSet<RecordingId>,
    pub(crate) incident_selecting: bool,
    pub(crate) incident_selection: BTreeSet<IncidentId>,
    pub(crate) expanded: Option<RecordingId>,
    library_opened: bool,
    playing_restore_pending: bool,
    playing_restore_reveal: Option<RecordingId>,
    playing_restore_offset: Option<f32>,
    open_saved: Option<PendingSavedOpen>,
    pub(crate) playback: Option<Playback>,
    pub(crate) preview: Option<PreviewState>,
    pub(crate) editor: Option<Editor>,
    preparing_range: Option<(Request, Buffer, bool)>,
    pub(crate) trim_save: Option<Request>,
    trim_requested: Option<RecordingId>,
    pub(crate) rename_save: Option<Request>,
    tile_save: Option<Request>,
    pub(crate) modal: Option<Modal>,
    pub(crate) notice: Option<(NoticeText, Millis)>,
    feedback: Option<Feedback>,
    feedback_start: Option<Millis>,
    delivered_feedback: Option<u64>,
    work: HashMap<Request, Work>,
    pending_incidents: HashMap<IncidentId, Request>,
    text: Option<TextEdit>,
    pub(crate) motion: Option<Motion>,
    flip: Option<Motion>,
    pointer_sample: Option<Millis>, pointer_tool: PointerTool, pointer_wait_all_up: bool,
    predictive: Option<Predictive>,
    back_targets: HashMap<Request, BackTarget>, back_cancelled: bool,
    pointer: Option<Pointer>,
    pub(crate) hover: Option<NodeId>,
    pub(crate) focus: Option<NodeId>,
    pub(crate) pressed: Option<NodeId>,
    pub(crate) hits: Vec<Hit>,
    semantics: Vec<SemanticNode>,
    context: Option<SceneContext>, context_epoch: u64, paint_epoch: Option<u64>,
    ids: HashMap<(SemanticScope, Control), NodeId>, key_presses: BTreeMap<u64, KeyPress>, long_press_timeout: Millis,
    pub(crate) clip: Rect,
    pub(crate) body_clip: Rect,
    pub(crate) timeline_rect: Rect,
    puck_pull: Point,
    pub(crate) puck_rect: Rect,
    pub(crate) puck_hit_rect: Rect,
    puck_release: Option<(Point, Millis)>,
    pub(crate) scroll_max: f32,
    pub(crate) pull: f32,
    pub(crate) modal_scroll: f32,
    pub(crate) version: String,
    pub(crate) blob_geometry: Option<(Point, f32)>,
    pub(crate) now: Millis,
}

impl AppUi {
    pub fn new(mut snapshot: Snapshot) -> Self {
        snapshot.onboarding_page = snapshot.onboarding_page.min(2);
        let modal = if snapshot.screen == Screen::Settings {
            snapshot.tile_editor.clone().map(|(id, draft)| Modal::Tile(id, draft))
        } else { None };
        let observed_selection = snapshot.buffer;
        Self {
            saved: snapshot, startup: Startup::Loading, permission_prompt_ready: false,
            viewport: Viewport::default(), touch_slop: SLOP, home_swipe: Rect::default(),
            about_bounds: Rect::default(), about_layout: Rect::default(), about_link_failed: false, about_repository: None, about_drag_offset: 0., about_drag_return: None,
            observed_selection, logical_selection: observed_selection, export_admission: None, appearance: Appearance::default(), resumed: false, focused_host: false,
            host_known: false, detached: false, last_lease: None, capture: Capture::default(), blobs: [None, None],
            capture_baseline: false, blob_visual: [BlobVisual::default(); 2], blob_clock: None, blob_phase: 0., blob_palette: None, blob_material_transition: false,
            capture_pending: None, permissions: Permissions::default(),
            wheels: std::array::from_fn(|_| crate::wheel::DurationWheel::default()), wheel_episode: None, wheel_rects: [Rect::default(); 2],
            wheel_palette: None, notification_expansion: None, duration_wheel_target: None,
            settings: None, settings_base: None, edit_revision: 0, settings_load: Retry::default(),
            settings_save: None, options_request: None, directory_request: None, auto_start_waiting: None, onboarding: None,
            onboarding_load: Retry::default(), onboarding_finish: None, calibration: None, calibration_input: None, calibration_owner: None, calibration_progress: None,
            settings_discard_at: None, pending_retention_focus: None, focus_scroll_redraw: false, library: LibraryData::default(), library_request: None,
            incidents: IncidentsData::default(), selected: BTreeSet::new(), incident_selecting: false, incident_selection: BTreeSet::new(),
            expanded: None, library_opened: false, playing_restore_pending: false, playing_restore_reveal: None, playing_restore_offset: None,
            open_saved: None, playback: None, preview: None, editor: None,
            preparing_range: None, trim_save: None, trim_requested: None, rename_save: None, tile_save: None, modal,
            notice: None, feedback: None, feedback_start: None, delivered_feedback: None,
            work: HashMap::new(), pending_incidents: HashMap::new(), text: None, motion: None, flip: None, pointer_sample: None, pointer_tool: PointerTool::Touch, pointer_wait_all_up: false,
            predictive: None, back_targets: HashMap::new(), back_cancelled: false, pointer: None, hover: None, focus: None, pressed: None,
            hits: Vec::new(), semantics: Vec::new(), context: None, context_epoch: 0, paint_epoch: None,
            ids: HashMap::new(), key_presses: BTreeMap::new(), long_press_timeout: LONG, clip: Rect::default(), body_clip: Rect::default(),
            timeline_rect: Rect::default(), puck_pull: Point::default(), puck_rect: Rect::default(), puck_hit_rect: Rect::default(), puck_release: None,
            scroll_max: 0., pull: 0., modal_scroll: 0., version: String::new(), blob_geometry: None, now: 0,
        }
    }

    pub fn snapshot(&self) -> Snapshot {
        let mut s = self.saved.clone();
        if s.buffer_selected { s.buffer = self.logical_selection; }
        // A clean draft is not an authority for a later hydration.
        if s.screen != Screen::Settings || (self.settings_save.is_none() && s.settings.as_ref() == self.settings_base.as_ref()) {
            s.settings = None; s.settings_auto_start_untouched = false;
        }
        if let Some(Modal::Rename(id, name)) = &self.modal { s.rename = Some((id.clone(), name.clone())); }
        s.tile_editor = match &self.modal {
            Some(Modal::Tile(id, draft)) => Some((id.clone(), draft.clone())),
            _ => None,
        };
        s
    }
    pub fn semantics(&self) -> &[SemanticNode] { &self.semantics }
    pub fn screen(&self) -> Screen { self.saved.screen }
    pub fn auto_start_review_current(&self, request: Request) -> bool {
        !self.detached && self.screen() == Screen::Settings && self.settings.is_some() && self.settings_save.is_none() &&
            self.auto_start_waiting == Some(request) && self.saved.settings.as_ref().is_some_and(|d| !d.value.auto_start)
    }
    pub fn settings_save_superseded(&self, request: Request) -> Option<bool> {
        self.settings_save.as_ref().filter(|save| save.request == request)
            .map(|save| save.revision != self.edit_revision)
    }
    pub fn onboarding_permission_prompt_ready(&self) -> bool {
        !self.detached && self.resumed && self.screen() == Screen::Onboarding &&
            self.saved.onboarding_page == 0 && self.onboarding_ready() &&
            self.saved.onboarding.is_some() && self.active_transition().is_none()
    }
    pub fn permission_flow(&self) -> Option<bool> {
        if self.detached || !self.resumed || self.startup == Startup::Loading { return None; }
        if self.screen() != Screen::Onboarding { return (self.startup == Startup::Ready).then_some(false); }
        self.onboarding_permission_prompt_ready().then_some(true)
    }
    /// Main-thread publication guard; a worker's earlier visibility check is not authority.
    pub fn accepts_library_updates(&self) -> bool {
        !self.detached && self.resumed && self.startup == Startup::Ready && self.screen() == Screen::Library
    }
    pub fn library_refreshing(&self) -> bool { self.library.refreshing }
    pub fn pending_saved_open_refresh(&self, request: Request) -> bool {
        self.open_saved.as_ref().is_some_and(|p| p.refresh == Some(request))
    }
    pub fn accepts_library_ticket(&self, request: Option<Request>) -> bool {
        self.accepts_library_updates() && self.library_request == request
    }
    pub fn accepts_library_refresh(&self, request: u64) -> bool {
        self.accepts_library_updates() && self.library_request == Some(request)
    }
    pub fn accepts_playing_restore(&self) -> bool {
        self.playing_restore_pending && self.accepts_library_updates() && self.focused_host &&
            self.open_saved.is_none() && self.saved.rename.is_none() && self.modal.is_none() && !self.saved.about &&
            self.selected.is_empty() && self.expanded.is_none() && self.editor.is_none() && self.trim_requested.is_none() &&
            self.trim_save.is_none() && self.rename_save.is_none() && self.predictive.is_none() &&
            !self.motion.is_some_and(|m| m.commit_back)
    }
    pub fn accepts_recording_detail(&self, id: &RecordingId) -> bool {
        self.accepts_library_updates() && self.expanded.as_ref() == Some(id)
    }
    pub fn capture_host_mounted(&self) -> bool {
        !self.detached && self.startup == Startup::Ready && self.screen() != Screen::Onboarding && self.permissions.required()
    }
    pub fn capture_binding_wanted(&self) -> bool { self.capture_host_mounted() }
    pub fn semantic_text_editor(&self, id: NodeId) -> Option<&TextEdit> {
        let hit = self.live_hit(id)?;
        let edit = self.text.as_ref()?;
        (hit.control == Control::Edit(edit.field)).then_some(edit)
    }
    pub fn semantic_endpoint(&self, id: NodeId) -> bool {
        self.live_hit(id).is_some_and(|h| matches!(h.control, Control::Marker(0 | 1)) && self.editor.is_some())
    }
    pub fn semantic_scroll(&self, id: NodeId) -> Option<(f32, f32)> {
        let hit = self.live_hit(id)?;
        if hit.control != Control::Scroll { return None; }
        let max = self.scroll_max;
        let offset = *self.scroll_offset_ref()?;
        if !max.is_finite() || max <= 0. || !offset.is_finite() { return None; }
        Some((offset.clamp(0., max), max))
    }
    pub fn semantic_range(&self, id: NodeId) -> Option<SemanticRange> {
        let hit = self.live_hit(id)?;
        if !hit.node.actions.contains(&SemanticAction::SetProgress) { return None; }
        self.range_for(&hit.control)
    }
    pub(crate) fn notification_max(&self) -> Option<u32> {
        if !self.settings_ready() || self.options_request.is_some() { return None; }
        let draft = self.saved.settings.as_ref()?; let data = self.settings.as_ref()?;
        if data.value.input != draft.value.input { return None; }
        Some(data.notification_max_seconds[if draft.value.audio.output == Output::Flac { 1 } else { 0 }].clamp(1, 86_400))
    }
    pub(crate) fn wheel_pending(&self) -> bool { self.wheel_episode.is_some() }
    fn wheel_blocks(&self, control: &Control) -> bool {
        self.wheel_pending() && matches!(control, Control::Back | Control::Done | Control::MoveExisting | Control::Confirm |
            Control::Play | Control::Puck | Control::PlayerSeek | Control::RangeSeek | Control::Marker(_) |
            Control::Export | Control::TrimSave | Control::TrimCancel)
    }
    pub(crate) fn wheel(&self, kind: WheelKind) -> &crate::wheel::DurationWheel { &self.wheels[kind.index()] }
    pub(crate) fn wheel_colors(&self) -> [Color; 4] {
        self.wheel_palette.as_ref().map_or_else(|| {let p=self.palette(); [p.ink,p.muted,p.border,p.error]},|p| p.colors)
    }
    pub(crate) fn notification_wheel_fraction(&self) -> f32 { self.notification_expansion.as_ref().map_or(0.,|e| e.value.clamp(0.,1.)) }
    pub(crate) fn notification_wheel_present(&self) -> bool {
        self.notification_expansion.as_ref().is_some_and(|e| e.target>0. || e.running)
    }
    fn wheels_animating(&self) -> bool {
        self.wheels.iter().any(|w| w.animating()) || self.wheel_palette.as_ref().is_some_and(|p| p.running()) ||
            self.notification_expansion.as_ref().is_some_and(|e| e.running)
    }
    pub(crate) fn place_wheel(&mut self, kind: WheelKind, rect: Rect) { self.wheel_rects[kind.index()] = rect; }
    pub(crate) fn wheel_ready(&self, kind: WheelKind) -> bool { self.wheel_binding(kind).is_some_and(|b| b.ready) }
    pub(crate) fn range_wheel_visible(&self) -> bool {
        let home_h = (self.viewport.height-self.viewport.system.top-self.viewport.system.bottom).max(0.);
        let content_h = home_h-home_h.min(crate::screens::BAR);
        let controls = content_h.min(70.);
        content_h-controls-(content_h-controls).min(18.) >= 390.
    }
    fn wheel_binding(&self, kind: WheelKind) -> Option<WheelBinding> {
        let live = self.startup == Startup::Ready && !self.detached && self.resumed && self.focused_host && !self.saved.about && self.modal.is_none() &&
            self.predictive.is_none() && !self.motion.is_some_and(|m| m.commit_back);
        match kind {
            WheelKind::Notification if self.screen() == Screen::Settings => {
                let draft = self.saved.settings.as_ref()?;
                if !draft.value.quick_save && !self.notification_wheel_present() { return None; }
                let maximum = self.notification_max();
                Some(WheelBinding { owner: WheelOwner::Settings { revision: self.edit_revision, input: draft.value.input, output: draft.value.audio.output },
                    current: f64::from(draft.value.quick_save_seconds.clamp(1,86_400)), maximum: f64::from(maximum.unwrap_or(86_400)),
                    ready: live && draft.value.quick_save && maximum.is_some() })
            }
            WheelKind::Duration if self.screen() == Screen::Home && self.range_wheel_visible() => {
                let editor = self.editor.as_ref().filter(|e| !e.full && matches!(&e.target,Timeline::Buffer { .. }))?;
                let ready = self.permissions.required() && self.capture.ready &&
                    (self.appearance.animator_scale == 0. || self.now.saturating_sub(editor.opened_at) >= MORPH);
                Some(WheelBinding { owner: WheelOwner::Range(editor.target.clone(), editor.selection),
                    current: editor.selection.end-editor.selection.start, maximum: editor.duration_limit(),
                    ready: live && ready && self.trim_save.is_none() && self.export_admission.is_none() })
            }
            _ => None,
        }
    }
    fn sync_wheels(&mut self) {
        let notification = (self.screen() == Screen::Settings).then(|| self.saved.settings.as_ref().map(|d| d.value.quick_save)).flatten();
        if let Some(enabled) = notification {
            let target = if enabled {1.} else {0.};
            self.notification_expansion.get_or_insert_with(|| crate::wheel::Expansion::new(target))
                .bind(target,self.appearance.animator_scale,self.resumed);
        } else { self.notification_expansion = None; }
        let bindings = [self.wheel_binding(WheelKind::Duration),self.wheel_binding(WheelKind::Notification)];
        if self.wheel_episode.as_ref().is_some_and(|e| bindings[e.kind.index()].is_none()) { self.retire_wheel(); }
        if let Some(episode) = &mut self.wheel_episode {
            episode.valid &= bindings[episode.kind.index()].as_ref() == Some(&episode.binding);
        }
        let duration_target = bindings[0].as_ref().and_then(|b| match &b.owner {WheelOwner::Range(target,_) => Some(target.clone()),_ => None});
        if duration_target != self.duration_wheel_target {
            if self.wheel_episode.as_ref().is_some_and(|e| e.kind == WheelKind::Duration) { self.retire_wheel(); }
            self.wheels[0] = crate::wheel::DurationWheel::default(); self.duration_wheel_target = duration_target;
        }
        let present = bindings.iter().any(Option::is_some);
        for (wheel,binding) in self.wheels.iter_mut().zip(bindings) {
            if let Some(binding) = binding { wheel.bind(binding.current,binding.maximum); }
            else { *wheel = crate::wheel::DurationWheel::default(); }
        }
        if present {
            let p = self.palette(); let colors = [p.ink,p.muted,p.border,p.error];
            self.wheel_palette.get_or_insert_with(|| crate::color_motion::PaletteMotion::new(colors))
                .bind(colors,self.now,self.appearance.animator_scale,self.resumed);
        } else { self.wheel_palette = None; }
    }
    fn retire_wheel(&mut self) {
        if let Some(episode) = self.wheel_episode.take() { self.wheels[episode.kind.index()].release(); }
    }
    fn begin_wheel(&mut self, kind: WheelKind, token: Request, actions: &mut Vec<Action>) -> bool {
        let Some(binding) = self.wheel_binding(kind).filter(|b| b.ready) else { return false; };
        if kind == WheelKind::Duration { self.stop_editor_preview(actions); }
        // Acquire the replacement before retiring the previous visible episode.
        let old = self.wheel_episode.replace(WheelEpisode { token,kind,valid:true,binding });
        if let Some(old) = old.filter(|e| e.kind != kind) { self.wheels[old.kind.index()].release(); }
        true
    }
    fn settle_wheel(&mut self, token: Request, settled: crate::wheel::Settled) {
        if !self.wheel_episode.as_ref().is_some_and(|e| e.token == token) { return; }
        // Detach this exact terminal before any edit/callback effects; a replacement
        // cannot be released by its predecessor's completion.
        let Some(episode) = self.wheel_episode.take() else { return; };
        let current = self.wheel_binding(episode.kind);
        if episode.valid && current.as_ref() == Some(&episode.binding) && episode.binding.ready {
            if let Some(seconds) = settled.seconds {
                match episode.kind {
                    WheelKind::Duration => if let Some(editor) = &mut self.editor { editor.set_duration(f64::from(seconds)); },
                    WheelKind::Notification => if let Some(draft) = &mut self.saved.settings {
                        let seconds = seconds.clamp(1,episode.binding.maximum as u32);
                        if draft.value.quick_save_seconds != seconds { draft.value.quick_save_seconds = seconds; self.edited(); }
                    },
                }
            }
        }
        self.wheels[episode.kind.index()].release();
        self.sync_wheels();
    }
    fn advance_wheel(&mut self) {
        if let Some(palette) = &mut self.wheel_palette { palette.frame(self.now,self.appearance.animator_scale); }
        if let Some(expansion) = &mut self.notification_expansion { expansion.frame(self.now,self.appearance.animator_scale); }
        let Some((kind,token)) = self.wheel_episode.as_ref().map(|e| (e.kind,e.token)) else { return; };
        if let Some(settled) = self.wheels[kind.index()].frame(self.now,self.appearance.animator_scale) { self.settle_wheel(token,settled); }
    }
    fn finish_wheel_touch(&mut self, token: Request, point: Point, bounds: Rect) {
        let Some(kind) = self.wheel_episode.as_ref().filter(|e| e.token == token).map(|e| e.kind) else { return; };
        if let Some(settled) = self.wheels[kind.index()].up(point.y-bounds.top,bounds.height(),self.now,self.appearance.animator_scale) {
            self.settle_wheel(token,settled);
        }
    }
    pub(crate) fn range_for(&self, control: &Control) -> Option<SemanticRange> {
        let (min, max, current) = match control {
            Control::NotificationWheel if !self.wheel_pending() && self.screen() == Screen::Settings && self.saved.settings.as_ref()?.value.quick_save => (1., self.notification_max()? as f32, self.saved.settings.as_ref()?.value.quick_save_seconds as f32),
            Control::CompressionLevel if !self.calibrating() => (0., 8., self.audio_configuration()?.1.compression as f32),
            Control::Fit if !self.calibrating() => (-6., 18., self.audio_configuration()?.1.clearance_db),
            Control::Curve(i) if !self.calibrating() => (-96., 0., self.audio_configuration()?.1.curve.get(*i)?.dbfs as f32),
            Control::Duration | Control::Marker(_) | Control::RangeSeek if !self.wheel_pending() && self.trim_save.is_none() && self.export_admission.is_none() => {
                let e = self.editor.as_ref()?;
                let gap = e.data.minimum_gap as f32;
                let total = e.data.duration as f32;
                match control {
                    Control::Duration => (gap.min(e.duration_limit() as f32), e.duration_limit() as f32, (e.selection.end - e.selection.start) as f32),
                    Control::Marker(0) => (0., total - gap, e.selection.start as f32),
                    Control::Marker(1) => (gap, total, e.selection.end as f32),
                    Control::RangeSeek => if e.selection.edge == Edge::Start { (0., total - gap, e.at() as f32) } else { (gap, total, e.at() as f32) },
                    _ => return None,
                }
            }
            Control::PlayerSeek => {
                let p = self.playback.as_ref()?;
                if !self.accepts_recording_detail(&p.target) || !p.prepared || !self.recording_actionable(&p.target) || self.editor.is_some() { return None; }
                (0., p.duration as f32, p.position as f32)
            }
            _ => return None,
        };
        if !min.is_finite() || !max.is_finite() || min > max || !current.is_finite() { return None; }
        Some(SemanticRange { min, max, current: current.clamp(min, max) })
    }
    pub fn text_editor(&self) -> Option<&TextEdit> { self.text.as_ref() }
    pub fn pointer_active(&self) -> bool { self.pointer.is_some() || self.pointer_wait_all_up }
    pub fn saved_recording_route_ready(&self) -> bool {
        !self.detached && self.startup == Startup::Ready && self.screen() != Screen::Onboarding
    }
    pub fn text_retirement_due(&self, now: Millis) -> bool {
        self.text.is_some() && (self.key_presses.values().any(|p| self.key_long_due(p, now)) || self.motion.is_some_and(|m| m.finished(now) && m.commit_back) ||
            self.pointer.as_ref().is_some_and(|p| p.layer == self.input_layer() && p.drag.is_none() && !p.long_done && !p.moved &&
                now.saturating_sub(p.started) >= LONG && p.hit.as_ref().is_some_and(|h| h.node.actions.contains(&SemanticAction::LongPress))))
    }
    pub fn text_pointer_retirement_due(&self, packet: &PointerPacket<'_>) -> bool {
        let Some(p) = self.pointer.as_ref().filter(|p| self.text.is_some() && p.layer == self.input_layer() &&
            p.drag.is_none() && !p.moved && !p.long_done && packet.phase == PointerPhase::Move) else { return false; };
        packet.history.iter().flat_map(|s| s.contacts.iter()).chain(packet.contacts.iter())
            .find(|c| c.pressed && c.id == p.id && (c.point.x - p.start.x).abs().max((c.point.y - p.start.y).abs()) > self.touch_slop)
            .is_some_and(|c| self.choose_drag(p, c.point.x - p.start.x, c.point.y - p.start.y).is_some_and(|drag| self.drag_retires_text(drag)))
    }
    pub fn update_replaces_text(&self, update: &Update) -> bool {
        if self.text.is_none() { return false; }
        match update {
            Update::Startup(next) => *next != self.startup,
            Update::OpenSavedRecording(_) => self.saved_recording_route_ready(),
            Update::Settings {request,..} => self.settings_load.request == Some(*request),
            Update::SettingsSaved {request,..} => self.settings_save.as_ref().is_some_and(|s| s.request == *request),
            Update::Library(_) => self.screen() == Screen::Library,
            Update::Finished {request,..} => self.rename_save == Some(*request) || self.tile_save == Some(*request),
            _ => false,
        }
    }
    /// Deliver one Android motion packet, with the post-action contact membership.
    /// Historical samples update direct geometry but never advance the display-frame jog clock.
    pub fn pointer_packet(&mut self, packet: PointerPacket<'_>, now: Millis) -> Dispatch {
        if self.detached || self.startup == Startup::Loading { return Dispatch::default(); }
        self.now = self.now.max(now);
        let mut out = Dispatch { redraw: true, ..Dispatch::default() };
        let owner = self.pointer.as_ref().map(|p| p.id);
        let sample = packet.event_time.min(self.now);
        self.pointer_tool = packet.contacts.iter().find(|c| c.id == packet.changed).map_or(PointerTool::Unknown, |c| c.tool);
        let global_cancel = packet.phase == PointerPhase::Cancel;
        let owner_cancel = packet.cancelled_up && owner == Some(packet.changed);
        if global_cancel || owner_cancel {
            out.consumed = self.pointer.is_some() || self.pointer_wait_all_up;
            self.cancel_pointer(&mut out.actions);
            self.pointer_wait_all_up = !global_cancel && packet.contacts.iter().any(|c| c.pressed);
            self.hover = None;
        } else if self.pointer_wait_all_up {
            self.pointer_wait_all_up = packet.contacts.iter().any(|c| c.pressed);
            out.consumed = true;
        } else if let Some(id) = owner {
            if packet.phase == PointerPhase::Down && self.pointer.as_ref().is_some_and(|p| p.calibration.is_some()) {
                self.cancel_pointer(&mut out.actions);
                self.pointer_wait_all_up = true;
                out.consumed = true;
            } else if packet.phase == PointerPhase::Up && packet.changed == id {
                let next = packet.contacts.iter().filter(|c| c.pressed && c.id != id).find(|c|
                    self.pointer.as_ref().is_some_and(|p| match p.drag {
                        Some(Drag::DismissLibrary | Drag::Refresh | Drag::Scroll) => self.body_clip.contains(c.point),
                        Some(Drag::Reveal(_)) => self.clip.contains(c.point),
                        Some(Drag::About) => p.about_panel.is_some_and(|r| rounded_contains(r, [0., 0., 32., 32.], c.point)),
                        Some(Drag::Flip) => self.home_swipe.contains(c.point),
                        Some(Drag::Page) => self.clip.contains(c.point),
                        None => !p.moved && !p.long_done && p.hit.as_ref().is_some_and(|h|
                            !matches!(h.control, Control::Puck | Control::Marker(_)) && h.node.bounds.contains(c.point)),
                        _ => false,
                    }));
                if let Some(next) = next {
                    if let Some(p) = self.pointer.as_mut() {
                        p.start.x += next.point.x - p.last.x; p.start.y += next.point.y - p.last.y;
                        p.last = next.point; p.id = next.id; p.sample_time = sample;
                        p.velocity = crate::velocity::Velocity::new(sample, next.point);
                    }
                    out.consumed = true;
                } else {
                    self.pointer_sample = Some(sample);
                    if packet.contacts.iter().any(|c| c.pressed) {
                        if let Some(episode) = self.wheel_episode.as_ref().filter(|e| self.pointer.as_ref().is_some_and(|p| p.gesture == e.token)) {
                            self.wheels[episode.kind.index()].suppress_tap();
                        }
                    }
                    if let Some(contact) = packet.contacts.iter().find(|c| c.id == id) {
                        out.consumed = self.pointer(id, PointerPhase::Up, contact.point, &mut out.actions);
                    } else { self.cancel_pointer(&mut out.actions); out.consumed = true; }
                    self.pointer_wait_all_up = packet.contacts.iter().any(|c| c.pressed);
                }
            } else {
                // Action-index changes still contain a real sample for the retained owner.
                for history in packet.history {
                    if let Some(c) = history.contacts.iter().find(|c| c.id == id && c.pressed) {
                        self.pointer_sample = Some(history.event_time.min(self.now));
                        out.consumed |= self.pointer(id, PointerPhase::Move, c.point, &mut out.actions);
                    }
                }
                if let Some(c) = packet.contacts.iter().find(|c| c.id == id && c.pressed) {
                    self.pointer_sample = Some(sample);
                    out.consumed |= self.pointer(id, PointerPhase::Move, c.point, &mut out.actions);
                } else { self.cancel_pointer(&mut out.actions); out.consumed = true; }
            }
        } else if packet.phase == PointerPhase::Down && packet.contacts.iter().filter(|c| c.pressed).count() == 1 {
            if let Some(c) = packet.contacts.iter().find(|c| c.id == packet.changed && c.pressed) {
                self.pointer_sample = Some(sample);
                out.consumed = self.pointer(c.id, PointerPhase::Down, c.point, &mut out.actions);
            }
        } else if matches!(packet.phase, PointerPhase::Hover | PointerPhase::HoverExit) {
            if let Some(c) = packet.contacts.iter().find(|c| c.id == packet.changed) {
                out.consumed = self.pointer(c.id, packet.phase, c.point, &mut out.actions);
            }
        }
        self.pointer_sample = None; self.pointer_tool = PointerTool::Touch;
        self.finish_dispatch(&mut out);
        out
    }

    pub fn input(&mut self, input: Input, now: Millis) -> Dispatch {
        if self.detached { return Dispatch::default(); }
        if self.startup == Startup::Loading && !matches!(&input,
            Input::Detach | Input::Viewport(_) | Input::TouchSlop(_) | Input::LongPressTimeout(_) | Input::Appearance(_) | Input::Host { .. } | Input::Frame) {
            return Dispatch::default();
        }
        let frame = matches!(input, Input::Frame);
        let needs_terminal_frame = self.wheels_animating() || self.blob_palette.as_ref().is_some_and(|p| p.running()) ||
            self.about_drag_return.is_some() || self.flip.is_some() || self.motion.is_some() || self.puck_release.is_some() ||
            self.notice.as_ref().is_some_and(|n| now >= n.1) ||
            self.feedback_start.zip(self.feedback.as_ref()).is_some_and(|(start, f)| now.saturating_sub(start) >= f.duration_ms) ||
            self.key_presses.values().any(|p| self.key_long_due(p, now)) ||
            self.pointer.as_ref().is_some_and(|p| !p.long_done && !p.moved && p.hit.as_ref().is_some_and(|h| h.node.actions.contains(&SemanticAction::LongPress)) && now.saturating_sub(p.started) >= LONG);
        let mut out = Dispatch { consumed: true, redraw: true, ..Dispatch::default() };
        self.now = self.now.max(now);
        if !matches!(input, Input::Host { .. } | Input::Detach | Input::TextEditing { .. } | Input::TextChanged { .. } | Input::KeyEvent { cancelled: true, .. } | Input::Pointer { phase: PointerPhase::Cancel, .. }) { self.advance(&mut out.actions); }
        self.sync_context();
        match input {
            Input::Detach => {
                self.cancel_playing_restore();
                self.retire_wheel();
                self.wheel_palette = None; self.notification_expansion = None;
                self.clear_blobs();
                self.key_presses.clear();
                self.invalidate_library_receipt();
                self.resumed = false;
                self.focused_host = false;
                self.detached = true;
                self.cancel_pointer(&mut out.actions);
                self.stop_editor_preview(&mut out.actions);
                self.retire_buffer_editor(&mut out.actions);
                self.end_text(&mut out.actions);
                self.cancel_calibration(&mut out.actions);
                if let Some(id) = self.settings_load.request.take() { out.actions.push(Action::CancelSettingsHydration(id)); }
                if self.screen() == Screen::Library {
                    self.commit_undo(&mut out.actions); out.actions.push(Action::LibraryVisible(false));
                } else if self.screen() == Screen::Incidents { out.actions.push(Action::IncidentsVisible(false)); }
            }
            Input::Viewport(v) => {
                if self.viewport != v { self.cancel_pointer(&mut out.actions); self.playing_restore_offset = None; }
                self.viewport = v;
            }
            Input::TouchSlop(slop) => if slop.is_finite() && slop > 0. { self.touch_slop = slop; },
            Input::LongPressTimeout(timeout) => self.long_press_timeout = timeout,
            Input::Appearance(appearance) => self.appearance = appearance,
            Input::Host { resumed, focused } => {
                let first = !self.host_known;
                let entered = !self.resumed && resumed;
                let exiting = self.resumed && !resumed;
                let lost_focus = self.focused_host && !focused;
                let gained_focus = !self.focused_host && focused;
                self.host_known = true;
                self.resumed = resumed;
                self.focused_host = focused;
                if exiting || lost_focus {
                    self.cancel_playing_restore();
                    self.invalidate_library_receipt();
                    self.key_presses.clear(); self.pressed = None;
                    self.cancel_pointer(&mut out.actions);
                    self.end_text(&mut out.actions);
                    self.stop_editor_preview(&mut out.actions);
                    self.cancel_calibration(&mut out.actions);
                    self.feedback_start = None;
                    self.cancel_predictive();
                }
                if exiting && self.screen() == Screen::Library {
                    out.actions.push(Action::LibraryVisible(false));
                } else if exiting && self.screen() == Screen::Incidents {
                    out.actions.push(Action::IncidentsVisible(false));
                }
                if resumed && (first || entered) { self.activate_screen(&mut out.actions); }
                else if resumed && gained_focus && self.screen() == Screen::Library { self.refresh(false, &mut out.actions); }
            }
            Input::Pointer { id, phase, point } => out.consumed = self.pointer(id, phase, point, &mut out.actions),
            Input::Scroll { point, delta_y } => { out.consumed = self.scroll_input(Some(point), delta_y, &mut out.actions); }
            Input::RotaryScroll { delta_y } => { out.consumed = self.scroll_input(None, delta_y, &mut out.actions); }
            Input::KeyEvent { physical, key, down, cancelled, repeat } => {
                out.consumed = self.key_event(physical, key, down, cancelled, repeat, &mut out.actions);
            }
            Input::Key { key, shift } => out.consumed = self.key(key, shift, &mut out.actions),
            Input::Semantic { id, action, text } => out.consumed = self.semantic(id, action, text, &mut out.actions),
            Input::TextChanged { id, text } => {
                if let Some(field) = self.text.as_ref().filter(|e| e.id == id).map(|e| e.field) {
                    self.set_text(field, text);
                } else { out.consumed = false; }
            }
            Input::SetProgress { id, value } => {
                out.consumed = self.semantic_range(id).is_some() && self.live_hit(id).cloned()
                    .is_some_and(|h| self.set_control_value(&h.control, f64::from(value), &mut out.actions));
            }
            Input::TextEditing { id, state } => { out.consumed = self.text_editing(id, state); }
            Input::TextDone(id) => {
                if let Some(field) = self.text.as_ref().filter(|e| e.id == id).map(|e| e.field) {
                    self.end_text(&mut out.actions);
                    if field == TextField::Rename { self.confirm(&mut out.actions); }
                } else { out.consumed = false; }
            }
            Input::BackStarted => out.consumed = self.begin_back(&mut out.actions),
            Input::BackProgress(p) => {
                if let Some(back) = self.predictive.as_mut() { back.raw = range::unit(p); back.progress = back.origin + (1. - back.origin) * back.raw; }
                else { out.consumed = false; }
            }
            Input::BackCancelled => {
                out.consumed = self.predictive.is_some() || self.back_cancelled;
                self.cancel_predictive();
                self.back_cancelled = false;
            }
            Input::BackCommitted => {
                if let Some(back) = self.predictive.take() {
                    if self.back_targets.get(&back.target).is_some_and(|t| self.back_target_current(t)) {
                        if self.back_targets.get(&back.target).is_some_and(|t| matches!(t.operation, BackOperation::Preparation(_))) {
                            if let Some(target) = self.back_targets.remove(&back.target) { self.finish_back_target(target, &mut out.actions); }
                        } else { self.animate_back_target(back.kind, back.progress, 1., true, back.target, false); }
                    } else { self.back_targets.remove(&back.target); }
                } else if self.back_cancelled { self.back_cancelled = false; }
                else { out.consumed = self.back(&mut out.actions, false); }
            }
            Input::Frame => {
                if let Some(palette) = &mut self.blob_palette { palette.frame(self.now, self.appearance.animator_scale); }
                self.advance_blobs();
                self.advance_wheel();
                let revealed = self.place_playing_restore();
                out.redraw = !frame || needs_terminal_frame || revealed || self.last_lease.is_some_and(|(_, v)| v.is_some());
                if self.pointer.as_ref().is_some_and(|p| p.drag == Some(Drag::Puck) && p.layer == self.input_layer()) {
                    if let Some(mut pointer) = self.pointer.take() {
                        self.jog(&mut pointer, &mut out.actions);
                        self.pointer = Some(pointer);
                    }
                }
            }
        }
        self.finish_dispatch(&mut out);
        out
    }

    pub fn render(&mut self, canvas: &mut dyn Canvas, now: Millis) {
        // Painting never generates business actions. Timer transitions are owned by input(Frame).
        self.now = self.now.max(now);
        self.sync_context();
        self.paint_epoch = None;
        self.scroll_max = 0.;
        self.hits.clear();
        self.body_clip = Rect::default();
        self.home_swipe = Rect::default();
        self.timeline_rect = Rect::default();
        self.puck_rect = Rect::default();
        self.puck_hit_rect = Rect::default();
        self.wheel_rects = [Rect::default(); 2];
        self.clip = Rect::xywh(0., 0., self.viewport.width, self.viewport.height);
        let mut scene = Scene::new(self, canvas);
        scene.render();
        self.paint_epoch = Some(self.context_epoch);
        self.semantics.clear();
        self.semantics.extend(self.hits.iter().filter(|h| h.control != Control::SheetBody).map(|h| h.node.clone()));
        if self.focus.is_some_and(|id| !self.hits.iter().any(|h| h.node.id == id && h.node.enabled)) {
            self.focus = None;
        }
        self.retire_key_presses();
    }

    pub fn update(&mut self, update: Update, now: Millis) -> Dispatch {
        if self.detached {
            // A late successful preparation still owes its returned lease a terminal release.
            if let Update::Timeline { request, result: Ok(Some(_)) } = update {
                return Dispatch { actions: vec![Action::ReleaseTimeline(request)], ..Dispatch::default() };
            }
            return Dispatch::default();
        }
        use Update::*;
        let mut out = Dispatch { consumed: true, redraw: true, ..Dispatch::default() };
        self.now = self.now.max(now);
        let actions = &mut out.actions;
        match update {
            Startup(startup) => {
                let changed = self.startup != startup;
                self.startup = startup;
                if changed {
                    self.onboarding_load = Retry::default();
                    self.cancel_pointer(actions);
                    self.end_text(actions);
                    self.cancel_calibration(actions);
                    self.motion = None;
                    self.predictive = None;
                    if let crate::Startup::Onboarding { .. } = startup {
                        if self.screen() != Screen::Onboarding {
                            let pending = self.open_saved.take().map(|mut p| { p.refresh = None; p });
                            self.navigate(Screen::Onboarding, actions, true); self.open_saved = pending;
                        }
                        else if self.resumed { self.activate_screen(actions); }
                    } else if startup == crate::Startup::Ready && self.resumed {
                        if self.screen() == Screen::Onboarding {
                            self.onboarding_finish = None;
                            self.saved.onboarding = None;
                            self.navigate(Screen::Home, actions, true);
                        } else { self.activate_screen(actions); }
                    }
                }
            }
            Permissions(p) => self.permissions = p,
            AutoStartReview { request, allowed } if self.auto_start_waiting == Some(request) => {
                let current = self.auto_start_review_current(request);
                self.auto_start_waiting = None;
                if current && allowed {
                    if let Some(draft) = self.saved.settings.as_mut() { draft.value.auto_start = true; self.edited(); }
                }
            }
            CommittedTheme(t) => self.saved.committed_theme = t,
            Version(v) => self.version = v,
            RepositoryOpened { request, opened } if self.repository_pending(request) => {
                self.about_repository = None;
                self.about_link_failed = !opened;
                if !opened && self.resumed { actions.push(Action::AnnounceResource("no_app_available")); }
            }
            Capture(next) => {
                let old_connection = self.capture.connection;
                let old_generation = self.capture.command_generation;
                let old_recording = self.capture.recording;
                if next.connection < old_connection ||
                    (next.connection == old_connection && next.command_generation < old_generation)
                { out.redraw = false; }
                else {
                    let new_connection = next.connection != old_connection;
                    if new_connection || !next.ready {
                        self.retire_buffer_editor(actions);
                        self.cancel_pointer(actions);
                        self.capture_pending = None;
                        self.clear_blobs();
                        if matches!(self.modal, Some(Modal::Clear(_))) { self.modal = None; }
                    }
                    if next.ready {
                        if !self.capture_baseline && !self.saved.buffer_selected {
                            let [one, looping] = next.buffers;
                            let selected = next.recording.or(next.preferred).unwrap_or(
                                if looping.enabled && (!one.enabled || one.full) { Buffer::Looping } else { Buffer::OneShot });
                            self.saved.buffer_selected = true;
                            self.retarget_flip(selected);
                        } else if self.capture_baseline && old_recording != next.recording {
                            if let Some(slot) = next.recording { self.retarget_flip(slot); }
                        }
                        self.capture_baseline = true;
                    }
                    if let Some(old) = old_recording.filter(|old| next.recording != Some(*old)) {
                        self.clear_blob(old);
                    }
                    self.capture = next;
                }
            }
            Blob(frame) if frame.bands.len() == 8 && self.last_lease.is_some_and(|(_, v)| v.is_some()) && self.capture.ready && self.capture.recording == Some(frame.buffer) => {
                let index = frame.buffer.index();
                self.blobs[index] = Some(frame);
            }
            Settings { request, result } if self.settings_load.request == Some(request) => {
                self.settings_load.request = None;
                match result {
                    Ok(data) => {
                        self.options_request = None;
                        let base = SettingsDraft::from_value(data.value.clone());
                        if self.saved.settings.is_none() || self.saved.settings.as_ref() == self.settings_base.as_ref() {
                            self.saved.settings = Some(base.clone());
                        }
                        if self.saved.settings_auto_start_untouched {
                            if let Some(d) = self.saved.settings.as_mut() { d.value.auto_start = base.value.auto_start; }
                            self.saved.settings_auto_start_untouched = false;
                        }
                        self.settings_base = Some(base);
                        self.settings = Some(data);
                        self.settings_load = Retry::default();
                        if let Some(input) = self.saved.settings.as_ref().map(|d| d.value.input).filter(|input|
                            self.settings.as_ref().is_some_and(|d| d.value.input != *input)) {
                            let request = new_request(); self.options_request = Some((request, true));
                            actions.push(Action::ResolveAudio { request, input, preserve_input: false });
                        }
                        if let Some(slot) = self.saved.settings_target.take() {
                            self.saved.settings_scroll = 0.;
                            // The scene places this requested buffer editor once Settings is measured.
                            self.pending_retention_focus = Some(slot);
                        }
                    }
                    Err(error) => self.settings_load.failed(self.now, error),
                }
            }
            AudioOptions { request, data } if self.options_request.is_some_and(|(id, _)| id == request) => {
                let apply_input = self.options_request.take().is_some_and(|(_, apply)| apply);
                if apply_input { if let Some(d) = self.saved.settings.as_mut() { d.value.input = data.value.input; } }
                if let Some(current) = self.settings.as_mut() {
                    current.value.input = data.value.input; current.can_compress = data.can_compress;
                    current.channels = data.channels; current.formats = data.formats; current.rates = data.rates;
                    current.sources = data.sources; current.routes = data.routes;
                    current.notification_max_seconds = data.notification_max_seconds;
                }
            }
            SettingsSaved { request, result } if self.settings_save.as_ref().is_some_and(|s| s.request == request) => {
                if let Some(accept) = self.settings_save.take() {
                    match result {
                        Ok(data) => {
                            let base = SettingsDraft::from_value(data.value.clone());
                            let unchanged = accept.revision == self.edit_revision;
                            self.settings_base = Some(base.clone());
                            self.settings = Some(data);
                            if unchanged {
                                self.saved.settings = Some(base);
                                if self.screen() == Screen::Settings && !accept.move_existing { self.navigate(Screen::Home, actions, false); }
                            }
                        }
                        Err(error) => self.report(error, actions),
                    }
                }
            }
            Directory { request, result } if self.directory_request == Some(request) => {
                self.directory_request = None;
                match result {
                    Ok(Some((uri, label))) => if let Some(draft) = self.saved.settings.as_mut() {
                        draft.value.directory = Some(uri.clone());
                        actions.push(Action::InspectDirectory(Some(uri)));
                        if let Some(data) = self.settings.as_mut() { data.directory_label = label; data.can_move = false; }
                        self.edited();
                    },
                    Ok(None) => {}
                    Err(error) => self.report(error, actions),
                }
            }
            DirectoryInfo { directory, label, can_move } => {
                if self.screen() == Screen::Settings && self.saved.settings.as_ref().is_some_and(|d| d.value.directory == directory) {
                    if let Some(data) = self.settings.as_mut() { data.directory_label = label; data.can_move = can_move; }
                }
            }
            Onboarding { request, result } if self.onboarding_load.request == Some(request) &&
                matches!(self.startup, crate::Startup::Onboarding { finishing: false }) => {
                self.onboarding_load.request = None;
                match result {
                    Ok(data) => {
                        if let Some(draft) = self.saved.onboarding.as_mut() {
                            let old = &mut draft.original_audio;
                            let current = &mut draft.audio;
                            if current.output == old.output { current.output = data.audio.output; old.output = data.audio.output; }
                            if current.compression == old.compression { current.compression = data.audio.compression; old.compression = data.audio.compression; }
                            if current.skip_silence == old.skip_silence { current.skip_silence = data.audio.skip_silence; old.skip_silence = data.audio.skip_silence; }
                            if current.curve == old.curve {
                                current.curve = data.audio.curve.clone(); old.curve = data.audio.curve.clone();
                                current.clearance_db = data.audio.clearance_db; old.clearance_db = data.audio.clearance_db;
                            }
                            if current.histogram == old.histogram { current.histogram = data.audio.histogram.clone(); old.histogram = data.audio.histogram.clone(); }
                        } else {
                            self.saved.onboarding = Some(OnboardingDraft {
                                enabled: [data.enabled[0] || !data.enabled[1], data.enabled[1]],
                                original_audio: data.audio.clone(), audio: data.audio.clone(),
                            });
                        }
                        let legacy = std::mem::take(&mut self.saved.legacy_onboarding);
                        if let Some(draft) = self.saved.onboarding.as_mut() {
                            if let Some(v) = legacy.one_shot { draft.enabled[0] = v; }
                            if let Some(v) = legacy.looping { draft.enabled[1] = v; }
                            if let Some(v) = legacy.compression { draft.audio.output = if v { Output::Flac } else { Output::Wav }; }
                            if let Some(v) = legacy.skip_silence { draft.audio.skip_silence = v; }
                        }
                        self.onboarding = Some(data);
                        self.onboarding_load = Retry::default();
                    }
                    Err(error) => self.onboarding_load.failed(self.now, error),
                }
            }
            OnboardingFinished { request, result } if self.onboarding_finish == Some(request) => {
                self.onboarding_finish = None;
                // Only the process Startup projection owns first-run completion. This
                // local receipt can arrive after another window has begun a newer finish.
                if let Err(error) = result {
                    self.report(error, actions);
                    if self.resumed && matches!(self.startup, crate::Startup::Onboarding { finishing: false }) {
                        self.activate_screen(actions);
                    }
                }
            }
            CalibrationProgress(progress) if self.calibration == Some(progress.request) => {
                if self.calibration_current(progress.request) {
                    self.calibration_progress = Some(progress);
                } else {
                    self.cancel_calibration(actions);
                }
            }
            Calibration { request, result } if self.calibration == Some(request) => {
                let current = self.calibration_current(request);
                self.calibration = None;
                self.calibration_input = None;
                self.calibration_progress = None;
                if !current { self.calibration_owner = None; self.finish_dispatch(&mut out); return out; }
                self.calibration_owner = None;
                match result {
                    Ok(audio) => if let Some(edit) = self.audio_mut() {
                        edit.curve = audio.curve;
                        edit.histogram = audio.histogram;
                        edit.clearance_db = audio.clearance_db;
                        self.edited();
                    },
                    Err(error) => self.report(error, actions),
                }
            }
            Tiles { tiles, capacity, error } => if let Some(data) = self.settings.as_mut() {
                data.tiles = tiles; data.tile_capacity = capacity; data.tile_error = error;
            },
            Library(next) if self.accepts_library_updates() && next.revision >= self.library.revision => self.apply_library(next, actions),
            Incidents(mut next) if next.revision >= self.incidents.revision => {
                if next.loaded && !next.retrying {
                    self.incident_selection = self.incidents.rows.iter().filter(|old| self.incident_selection.contains(&old.id))
                        .filter_map(|old| {
                            if let Some(row) = next.rows.iter().find(|r| r.id == old.id && r.target.reference_matches(old.target.as_ref())) { return Some(row.id.clone()); }
                            let mut matching = next.rows.iter().filter(|r| r.target.reference_matches(old.target.as_ref()));
                            let first = matching.next()?; matching.next().is_none().then(|| first.id.clone())
                        }).collect();
                    if next.rows.is_empty() { self.incident_selection.clear(); self.incident_selecting = false; self.saved.incidents_scroll = 0.; }
                    if matches!(&self.modal, Some(Modal::IncidentMenu {id,target,..}) if !next.rows.iter().any(|r| &r.id == id && r.target.reference_matches(target.as_ref()))) { self.modal = None; }
                } else if next.rows.is_empty() { next.rows = self.incidents.rows.clone(); }
                self.incidents = next;
            }
            Feedback(next) => {
                if self.feedback.as_ref().map(|f| f.id) != next.as_ref().map(|f| f.id) { self.feedback_start = None; }
                self.feedback = next;
            }
            Timeline { request, result } => self.timeline_result(request, result, actions),
            ExportAdmitted { request, result } if self.export_admission == Some(request) => {
                self.export_admission = None;
                self.editor = None;
                if let Err(error) = result {
                    self.work.remove(&request);
                    self.report(error, actions);
                }
            }
            Waveform { target, waveform } => {
                if let Some(editor) = self.editor.as_mut().filter(|e| e.target == target) {
                    editor.data.waveform = waveform.clone();
                }
                if let (crate::Timeline::Recording(id), Some(play)) = (&target, self.playback.as_mut()) {
                    if &play.target == id { play.waveform = waveform; }
                }
            }
            Playback(play) => {
                if self.playing_restore_reveal.as_ref() == Some(&play.target) &&
                    (play.error.is_some() || play.prepared && !play.playing) { self.cancel_playing_restore(); }
                if self.accepts_recording_detail(&play.target) {
                    if let Some(error) = &play.error { self.playback_failed(&play.target, error, actions); }
                    else { self.reconcile_trim(&play, actions); }
                }
                if self.expanded.as_ref() == Some(&play.target) || self.playback.is_none() {
                    self.playback = Some(play);
                }
            }
            Preview(preview) => if self.editor.as_ref().is_some_and(|e| e.target == preview.target) ||
                self.expanded.as_ref().is_some_and(|id| preview.target == crate::Timeline::Recording(id.clone()))
            {
                if let Some(error) = &preview.error {
                    if let Timeline::Recording(id) = &preview.target { self.playback_failed(id, error, actions); }
                    else { self.report(error.clone(), actions); }
                }
                if self.editor.as_ref().is_some_and(|e| e.target == preview.target) ||
                    self.expanded.as_ref().is_some_and(|id| preview.target == Timeline::Recording(id.clone())) {
                    self.preview = Some(preview);
                }
            },
            Finished { request, result } => self.finished(request, result, actions),
            OpenSavedRecording(id) => {
                self.cancel_playing_restore();
                self.open_saved = Some(PendingSavedOpen { target: id, refresh: None });
                if self.startup == crate::Startup::Ready && self.resumed {
                    if self.screen() != Screen::Library { self.navigate(Screen::Library, actions, false); }
                    else { self.refresh(false, actions); }
                }
            }
            _ => out.redraw = false,
        }
        self.finish_dispatch(&mut out);
        out
    }

    fn finish_dispatch(&mut self, out: &mut Dispatch) {
        if self.detached {
            if self.last_lease != Some((false, None)) {
                self.last_lease = Some((false, None));
                out.actions.push(Action::CaptureUi { foreground: false, visualizer: None });
            }
            out.redraw = false;
            return;
        }
        if self.calibration.is_some_and(|request| !self.calibration_current(request)) {
            self.cancel_calibration(&mut out.actions);
        }
        self.advance(&mut out.actions);
        self.sync_context();
        self.retire_key_presses();
        let motion_target = self.motion.and_then(|m| m.target);
        let predictive_target = self.predictive.map(|p| p.target);
        self.back_targets.retain(|id, _| Some(*id) == motion_target || Some(*id) == predictive_target);
        let prompt_ready = self.onboarding_permission_prompt_ready();
        if prompt_ready && !self.permission_prompt_ready { out.actions.push(Action::RequestPermissions); }
        self.permission_prompt_ready = prompt_ready;
        let visible = self.resumed && self.focused_host;
        let visualizer = (visible && self.capture_host_mounted() && self.screen() == Screen::Home && !self.saved.about &&
            self.permissions.required() && self.editor.is_none() &&
            !self.preparing_range.is_some_and(|(_, _, full)| !full) &&
            !matches!(self.motion.map(|m| m.kind), Some(Transition::Panel(_))))
            .then_some(self.render_buffer().0);
        let lease = (visible && self.capture_host_mounted(), visualizer);
        if self.last_lease.is_some_and(|old| old.1.is_some()) && visualizer.is_none() { self.clear_blobs(); }
        if self.host_known && !self.last_lease.is_some_and(|old| old.0 == lease.0 && old.1.is_some() == lease.1.is_some()) {
            self.last_lease = Some(lease);
            out.actions.push(Action::CaptureUi { foreground: lease.0, visualizer: lease.1 });
        }
        self.bind_blob_palette(visualizer.is_some());
        self.sync_wheels();
        out.animate = self.resumed && (self.about_drag_return.is_some() || self.flip.is_some() || self.motion.is_some() || self.puck_release.is_some() ||
            self.playing_restore_reveal_ready() ||
            self.wheels_animating() ||
            self.blob_palette.as_ref().is_some_and(|p| p.running()) ||
            self.editor.as_ref().is_some_and(|e| !e.waveform_requested || e.data.waveform.visible_fraction < 1.) ||
            visualizer.is_some_and(|slot| self.blob_unsettled(slot) ||
                self.appearance.animator_scale != 0. && self.capture.recording == Some(slot)) ||
            self.pointer.as_ref().is_some_and(|p| matches!(p.drag, Some(Drag::Puck | Drag::About))));
        let mut due = [None; 6];
        due[0] = self.pointer.as_ref().filter(|p| !p.long_done && !p.moved && p.drag.is_none())
            .and_then(|p| p.hit.as_ref().filter(|h| h.node.actions.contains(&SemanticAction::LongPress))
                .map(|_| p.started.saturating_add(LONG)));
        if self.resumed {
            due[1] = self.settings_load.at.filter(|_| self.screen() == Screen::Settings);
            due[2] = self.onboarding_load.at.filter(|_| self.screen() == Screen::Onboarding);
        }
        due[3] = self.notice.as_ref().map(|n| n.1);
        due[4] = self.feedback_start.zip(self.feedback.as_ref()).map(|(start, f)| start.saturating_add(f.duration_ms));
        due[5] = self.editor.as_ref().filter(|e| self.resumed && !e.full && !e.waveform_requested)
            .map(|e| e.opened_at.saturating_add(MORPH));
        out.wake_at = due.into_iter().flatten().chain(self.key_presses.values().filter(|p| !p.long_done &&
            self.key_press_current(p) && p.hit.node.actions.contains(&SemanticAction::LongPress)).map(|p| p.deadline)).min();
        if self.focus_scroll_redraw { self.focus_scroll_redraw = false; out.animate = true; }
    }

    fn advance(&mut self, actions: &mut Vec<Action>) {
        if self.about_drag_return.is_some_and(|start| self.now.saturating_sub(start) >= (180. * self.appearance.animator_scale.clamp(0., 10.)) as u64) {
            self.about_drag_return = None; self.about_drag_offset = 0.;
        }
        if let Some(m) = self.flip.filter(|m| m.finished(self.now)) {
            self.flip = None;
            if m.to == 1. {
                self.saved.buffer = self.saved.buffer.other(); self.saved.buffer_selected = true;
                self.observed_selection = self.saved.buffer; self.logical_selection = self.saved.buffer;
            }
        }
        if let Some(m) = self.motion.filter(|m| m.finished(self.now)) {
            self.motion = None;
            if m.commit_back {
                if let Some(target) = m.target.and_then(|id| self.back_targets.remove(&id)) {
                    if self.back_target_current(&target) {
                        self.finish_back_target(target, actions);
                    }
                }
            } else if m.resume_entry {
                if m.target.and_then(|id| self.back_targets.remove(&id)).is_some_and(|t| self.back_target_current(&t)) {
                    self.animate(m.kind, 1. - m.to, 1., false);
                }
            }
            else if !m.reverse && m.to == 1. {
                match m.kind {
                    Transition::Page(dir) => self.commit_page(dir, actions),
                    _ => {}
                }
            }
        }
        if self.resumed {
            match self.screen() {
                Screen::Settings if self.settings_load.at.is_some_and(|at| self.now >= at) => self.load_settings(actions),
                Screen::Onboarding if !self.finishing_onboarding() && self.onboarding_load.at.is_some_and(|at| self.now >= at) => self.load_onboarding(actions),
                _ => {}
            }
        }
        if let Some(editor) = self.editor.as_mut() {
            if !editor.full && !editor.waveform_requested && self.resumed && self.now.saturating_sub(editor.opened_at) >= MORPH {
                editor.waveform_requested = true;
                actions.push(Action::LoadWaveform(editor.target.clone()));
            }
        }
        if let Some((from, started)) = self.puck_release {
            let duration = 210. * self.appearance.animator_scale;
            let p = if duration > 0. { (self.now.saturating_sub(started) as f32 / duration).min(1.) } else { 1. };
            let q = ((3.4 * (1. - p)).cosh() - 1.) / (3.4_f32.cosh() - 1.);
            self.puck_pull = Point::new(from.x * q, from.y * q);
            if p >= 1. { self.puck_release = None; }
        }
        if self.pointer.as_ref().is_some_and(|p| p.layer == self.input_layer() && p.drag.is_none() && !p.long_done && !p.moved &&
            self.now.saturating_sub(p.started) >= LONG &&
            p.hit.as_ref().is_some_and(|h| h.node.actions.contains(&SemanticAction::LongPress)))
        {
            if let Some(mut p) = self.pointer.take() {
                p.long_done = true;
                if let Some(hit) = p.hit.as_ref() {
                    self.invoke(hit, true, p.press, actions);
                }
                self.pressed = None;
                self.pointer = Some(p);
            }
        }
        self.retire_key_presses();
        while let Some(physical) = self.key_presses.iter().filter(|(_, p)| self.key_long_due(p, self.now))
            .min_by_key(|(physical, p)| (p.deadline, **physical)).map(|(physical, _)| *physical) {
            let hit = {
                let press = self.key_presses.get_mut(&physical).expect("owned key press");
                press.long_done = true;
                press.hit.clone()
            };
            self.invoke(&hit, true, hit.node.bounds.center(), actions);
            self.sync_context();
            self.retire_key_presses();
        }
        if self.notice.as_ref().is_some_and(|n| self.now >= n.1) { self.notice = None; }
        if self.feedback_visible() {
            if let Some(f) = &self.feedback {
                let start = *self.feedback_start.get_or_insert(self.now);
                if self.now.saturating_sub(start) >= f.duration_ms {
                    actions.push(Action::AckFeedback(f.id));
                    self.delivered_feedback = Some(f.id);
                    self.feedback_start = None;
                }
            }
        } else { self.feedback_start = None; }
    }

    pub(crate) fn shown_feedback(&self) -> Option<&Feedback> {
        self.feedback_visible().then_some(self.feedback.as_ref()).flatten()
    }
    fn feedback_visible(&self) -> bool {
        self.resumed && self.focused_host && self.modal.is_none() && self.notice.is_none() &&
            self.motion.is_none() && self.predictive.is_none() && !self.saved.about &&
            !(self.screen() == Screen::Library && self.library.undo.is_some()) &&
            self.feedback.as_ref().is_some_and(|f| Some(f.id) != self.delivered_feedback)
    }
    fn report(&mut self, error: String, actions: &mut Vec<Action>) {
        self.notice = Some((NoticeText::Text(error.clone()), self.now.saturating_add(3_000)));
        if self.resumed { actions.push(Action::Announce(error)); }
    }
    pub(crate) fn settings_failure(&self) -> Option<&str> { self.settings_load.failure.as_deref() }
    pub(crate) fn onboarding_failure(&self) -> Option<&str> { self.onboarding_load.failure.as_deref() }
    pub(crate) fn saving_settings(&self) -> bool { self.settings_save.is_some() }
    pub(crate) fn finishing_onboarding(&self) -> bool { self.onboarding_finish.is_some() || matches!(self.startup, Startup::Onboarding { finishing: true }) }
    pub(crate) fn calibrating(&self) -> bool { self.calibration.is_some() }
    pub(crate) fn holding_calibration(&self) -> bool {
        self.calibration.is_some() && self.pointer.as_ref().is_some_and(|p| p.calibration == self.calibration)
    }
    pub(crate) fn tile_saving(&self) -> bool { self.tile_save.is_some() }
    pub(crate) fn preparing(&self) -> bool { self.preparing_range.is_some() }
    pub(crate) fn preparation_request(&self) -> Option<Request> { self.preparing_range.map(|p| p.0) }
    pub(crate) fn export_starting(&self) -> bool { self.work.values().any(|w| matches!(w, Work::Export(_))) }
    pub(crate) fn blob_life(&self, b: Buffer) -> f32 { self.blob_visual[b.index()].life }
    pub(crate) fn blob_transitioning(&self, b: Buffer) -> bool {
        self.blob_geometry_transitioning(b) || self.blob_material_transition &&
            self.blob_palette.as_ref().is_some_and(|p| p.interpolating())
    }
    fn blob_geometry_transitioning(&self, b: Buffer) -> bool {
        let (life, presence, _) = self.blob_targets(b);
        let current = self.blob_visual[b.index()];
        current.life != life || current.presence != presence
    }
    fn blob_palette_target(&self) -> [Color; 3] {
        let p = self.palette();
        [p.primary, p.tertiary, if self.capture.buffers[self.render_buffer().0.index()].full {p.primary_container} else {p.surface_highest}]
    }
    pub(crate) fn blob_colors(&self) -> [Color; 3] {
        self.blob_palette.as_ref().map_or_else(|| self.blob_palette_target(), |p| p.colors)
    }
    fn bind_blob_palette(&mut self, visible: bool) {
        let colors = self.blob_palette_target();
        let palette = self.blob_palette.get_or_insert_with(|| crate::color_motion::PaletteMotion::new(colors));
        palette.bind(colors, self.now, self.appearance.animator_scale, visible);
        let palette_tail = palette.interpolating();
        let geometry = self.blob_geometry_transitioning(self.render_buffer().0);
        if geometry { self.blob_material_transition = true; }
        if !geometry && !palette_tail { self.blob_material_transition = false; }
    }
    fn blob_targets(&self, b: Buffer) -> (f32, f32, f32) {
        let buffer = self.capture.buffers[b.index()];
        let recording = self.capture.ready && self.capture.recording == Some(b);
        let active = recording && self.capture.save.is_none() && !self.export_starting();
        let life = if !(buffer.enabled || buffer.full) { 0.36 } else if active { 1. } else { 0.38 };
        let silence = if active && self.blobs[b.index()].as_ref().is_some_and(|f| f.silence_suppressed) { 1. } else { 0. };
        (life, if active { 1. } else { 0. }, silence)
    }
    fn blob_unsettled(&self, b: Buffer) -> bool {
        let (life, presence, silence) = self.blob_targets(b);
        let current = self.blob_visual[b.index()];
        current.life != life || current.presence != presence || current.silence != silence ||
            self.appearance.animator_scale == 0. && (current.activity != 0. || current.bands.iter().any(|&v| v != 0.))
    }
    fn clear_blob(&mut self, b: Buffer) {
        self.blobs[b.index()] = None;
        let current = &mut self.blob_visual[b.index()];
        current.activity = 0.; current.bands = [0.; 8]; current.silence = 0.;
    }
    fn clear_blobs(&mut self) {
        for b in Buffer::ALL { self.clear_blob(b); }
        self.blob_clock = None;
        if let Some(palette) = &mut self.blob_palette { palette.snap(); }
        self.blob_material_transition = false;
    }
    fn advance_blobs(&mut self) {
        if !self.last_lease.is_some_and(|(_, v)| v.is_some()) { self.blob_clock = None; return; }
        let wall_dt = self.blob_clock.replace(self.now).map_or(1. / 60., |last| (self.now.saturating_sub(last) as f32 / 1000.).clamp(0.001, 0.1));
        let scale = self.appearance.animator_scale;
        let dt = if scale == 0. { 0. } else { wall_dt / if scale.is_finite() && scale > 0. { scale } else { 1. } };
        let normalized = (dt * 30.).clamp(0., 3.);
        if dt.is_finite() { self.blob_phase += dt; }
        for b in Buffer::ALL {
            let (life, presence, silence) = self.blob_targets(b);
            let frame = self.blobs[b.index()].as_ref().filter(|_| presence > 0.);
            let activity = frame.map_or(0., |f| range::unit(f.activity));
            let current = &mut self.blob_visual[b.index()];
            if self.appearance.animator_scale == 0. {
                current.activity = 0.; current.bands = [0.; 8]; current.life = life; current.presence = presence; current.silence = silence;
                continue;
            }
            let mix = 1. - (1_f32 - if activity > current.activity { 0.72 } else { 0.16 }).powf(normalized);
            current.activity += (activity - current.activity) * mix;
            for (i, value) in current.bands.iter_mut().enumerate() {
                let target = frame.map_or(0., |f| range::unit(f.bands[i]));
                let mix = 1. - (1_f32 - if target > *value { 0.68 } else { 0.13 }).powf(normalized);
                *value += (target - *value) * mix;
            }
            let mix = 1. - (1_f32 - if life > current.life { 0.18 } else { 0.15 }).powf(normalized);
            current.life += (life - current.life) * mix;
            if (current.life - life).abs() <= 0.006 { current.life = life; }
            current.silence = blob_transition(current.silence, silence, dt, 0.32, 0.10);
            current.presence = blob_transition(current.presence, presence, dt, 0.18, 0.12);
        }
    }
    pub(crate) fn capture_busy(&self) -> bool {
        self.capture.save.is_some() || self.capture.clear.is_some() || self.preparing() || self.export_starting() ||
            self.work.values().any(|w| matches!(w, Work::Clear))
    }
    pub(crate) fn capture_ready(&self) -> bool {
        self.permissions.required() && self.capture.ready && self.capture.retention.is_some() && !self.capture_busy()
    }
    pub(crate) fn capture_history_ready(&self, slot: Buffer) -> bool {
        let seconds = self.capture.buffers[slot.index()].seconds;
        self.capture_ready() && seconds.is_finite() && seconds > 0.
    }
    pub(crate) fn can_capture(&self, slot: Buffer) -> bool {
        let b = self.capture.buffers[slot.index()];
        self.capture_ready() && self.capture_pending.is_none() &&
            (self.capture.recording == Some(slot) || b.enabled && !b.full)
    }
    pub(crate) fn settings_ready(&self) -> bool {
        self.settings.is_some() && self.settings_load.request.is_none() && self.settings_load.at.is_none() &&
            self.settings_save.is_none()
    }
    pub(crate) fn onboarding_ready(&self) -> bool { matches!(self.startup, Startup::Onboarding { finishing: false }) && self.onboarding.is_some() && !self.finishing_onboarding() }
    pub(crate) fn settings_commit_ready(&self) -> bool { self.settings_ready() && self.auto_start_waiting.is_none() && !self.wheel_pending() }
    pub(crate) fn dirty(&self) -> bool {
        let Some(d) = self.saved.settings.as_ref() else { return false; };
        let Some(base) = self.settings_base.as_ref() else { return true; };
        d.value != base.value || match d.value.retention {
            Retention::Time => d.time_text.iter().any(|t| parse_time(t).is_none()),
            Retention::Size => d.size_text.iter().any(|t| parse_size(t).is_none()),
        }
    }
    pub(crate) fn row_actionable(&self, row: &Recording) -> bool {
        !row.busy && self.trim_save.is_none() && self.rename_save.is_none() &&
            !self.library.is_hidden(&row.id)
    }
    fn recording_actionable(&self, id: &RecordingId) -> bool {
        self.accepts_library_updates() && self.library.visible_recording(id).is_some_and(|r| self.row_actionable(r))
    }
    pub(crate) fn incidents_ready(&self) -> bool { self.incidents.loaded && !self.incidents.retrying }
    pub fn repository_pending(&self, request: Request) -> bool {
        !self.detached && self.saved.about && self.about_repository == Some(request)
    }
    pub fn theme(&self) -> Theme {
        if self.screen() == Screen::Settings {
            self.saved.settings.as_ref().map_or(self.saved.committed_theme, |d| d.value.theme)
        } else { self.saved.committed_theme }
    }
    pub(crate) fn palette(&self) -> Palette {
        let dark = match self.theme() { Theme::Dark => true, Theme::Light => false, Theme::System => self.appearance.system_dark };
        if dark { self.appearance.dark } else { self.appearance.light }
    }
    fn load_settings(&mut self, actions: &mut Vec<Action>) {
        let id = new_request();
        self.settings_load.request = Some(id);
        self.settings_load.at = None;
        actions.push(Action::HydrateSettings(id));
    }
    fn load_onboarding(&mut self, actions: &mut Vec<Action>) {
        let id = new_request();
        self.onboarding_load.request = Some(id);
        self.onboarding_load.at = None;
        actions.push(Action::HydrateOnboarding(id));
    }
    fn refresh(&mut self, user: bool, actions: &mut Vec<Action>) {
        if self.library.refreshing && user { return; }
        let request = new_request();
        self.library_request = Some(request);
        self.library.refreshed = None;
        if let Some(open) = self.open_saved.as_mut() { open.refresh = Some(request); }
        self.library.refreshing |= user;
        actions.push(Action::RefreshLibrary { request, user });
    }
    fn activate_screen(&mut self, actions: &mut Vec<Action>) {
        if self.startup == Startup::Loading { return; }
        if self.startup == Startup::Ready && self.screen() == Screen::Onboarding {
            self.saved.onboarding = None; self.onboarding_finish = None;
            self.navigate(Screen::Home, actions, true); return;
        }
        if self.open_saved.is_some() && self.startup == Startup::Ready && self.screen() != Screen::Library {
            self.navigate(Screen::Library, actions, true); return;
        }
        match self.screen() {
            Screen::Settings => if self.settings_load.request.is_none() && self.settings_load.at.is_none() &&
                self.settings_save.is_none() && (self.settings.is_none() || self.saved.settings.as_ref() == self.settings_base.as_ref()) { self.load_settings(actions); },
            Screen::Library => {
                if !self.library_opened {
                    self.library_opened = true;
                    self.playing_restore_pending = self.open_saved.is_none() && self.saved.rename.is_none();
                }
                actions.push(Action::LibraryVisible(true)); self.refresh(false, actions);
                if let Some(id) = self.expanded.clone() { self.prepare_recording(id, actions); } }
            Screen::Incidents => { actions.push(Action::IncidentsVisible(true)); }
            Screen::Onboarding => {
                if self.onboarding_load.request.is_none() && self.onboarding_load.at.is_none() && !self.finishing_onboarding()
                    { self.load_onboarding(actions); }
            }
            Screen::Home => {}
        }
    }
    fn navigate(&mut self, next: Screen, actions: &mut Vec<Action>, already_animated: bool) {
        let old = self.screen();
        if old == next { return; }
        self.cancel_playing_restore();
        self.library_opened = false;
        self.cancel_pointer(actions);
        self.end_text(actions);
        self.cancel_calibration(actions);
        self.saved.about = false; self.about_repository = None; self.about_drag_offset = 0.; self.about_drag_return = None;
        self.saved.rename = None;
        self.modal = None;
        self.focus = None;
        self.hover = None;
        self.pressed = None;
        self.pull = 0.;
        self.settings_discard_at = None;
        match old {
            Screen::Home => self.retire_buffer_editor(actions),
            Screen::Settings => {
                if let Some(id) = self.settings_load.request.take() { actions.push(Action::CancelSettingsHydration(id)); }
                self.settings_load.at = None;
                self.options_request = None;
                self.auto_start_waiting = None;
                self.pending_retention_focus = None;
                self.directory_request = None;
                if self.settings_save.is_none() { self.saved.settings = self.settings_base.clone(); self.saved.settings_auto_start_untouched = false; }
            }
            Screen::Library => {
                self.invalidate_library_receipt(); self.open_saved = None;
                self.commit_undo(actions);
                self.collapse(actions);
                self.selected.clear();
                self.library.refreshing = false;
                self.library.authoritative = false;
                actions.push(Action::LibraryVisible(false));
            }
            Screen::Incidents => { self.incident_selecting = false; self.incident_selection.clear(); actions.push(Action::IncidentsVisible(false)); }
            Screen::Onboarding => {}
        }
        self.saved.screen = next;
        if self.resumed { self.activate_screen(actions); }
        if !already_animated {
            if next == Screen::Home && matches!(old, Screen::Settings | Screen::Library | Screen::Incidents) {
                self.animate(Transition::Panel(old), 1., 0., false);
            } else if matches!(next, Screen::Settings | Screen::Library | Screen::Incidents) {
                self.animate(Transition::Panel(next), 0., 1., false);
            }
        }
    }
    fn commit_undo(&mut self, actions: &mut Vec<Action>) {
        if let Some(undo) = self.library.undo.take() {
            let mut hidden = self.library.hidden.to_vec();
            for id in undo.hidden.iter() { if !hidden.contains(id) { hidden.push(id.clone()); } }
            self.library.hidden = hidden.into(); actions.push(Action::CommitDelete(undo.id));
        }
    }
    fn apply_library(&mut self, mut next: LibraryData, actions: &mut Vec<Action>) {
        if !self.focused_host || next.refreshed.as_ref().is_some_and(|r| Some(r.request) != self.library_request) { next.refreshed = None; }
        if !next.authoritative && next.rows.is_empty() && !self.library.rows.is_empty() {
            next.rows = self.library.rows.clone();
        }
        self.library = next;
        let library = &self.library;
        self.selected.retain(|id| library.visible_recording(id).is_some());
        if self.pointer.as_ref().and_then(|p| p.timeline.as_ref()).is_some_and(|target|
            matches!(target, Timeline::Recording(id) if !self.library.visible_recording(id).is_some_and(|row| self.row_actionable(row)))) {
            self.cancel_pointer(actions);
        }
        if self.expanded.as_ref().is_some_and(|id| self.library.visible_recording(id).is_none()) &&
            self.trim_save.is_none() { self.collapse(actions); }
        if matches!(&self.modal, Some(Modal::Rename(id, _) | Modal::Info(id) | Modal::RecordingMenu(id, _)) if self.library.visible_recording(id).is_none()) {
            self.end_text(actions); self.modal = None;
        }
        if self.modal.is_none() && self.screen() == Screen::Library {
            if let Some((id, name)) = self.saved.rename.take() {
                if self.library.visible_recording(&id).is_some() { self.modal = Some(Modal::Rename(id, name)); }
                else if !self.library.authoritative && !self.library.is_hidden(&id) { self.saved.rename = Some((id, name)); }
            }
        }
        self.reconcile_saved_open(actions);
        self.reconcile_playing_restore(actions);
    }
    fn cancel_playing_restore(&mut self) {
        self.playing_restore_pending = false;
        self.playing_restore_reveal = None;
        self.playing_restore_offset = None;
    }
    fn reconcile_playing_restore(&mut self, actions: &mut Vec<Action>) {
        if !self.accepts_playing_restore() || !self.library.authoritative { return; }
        let Some(receipt) = self.library.refreshed.as_ref().filter(|r| Some(r.request) == self.library_request) else { return; };
        self.playing_restore_pending = false;
        let Some(id) = receipt.restore_playing.as_ref().filter(|id| receipt.proven.contains(id) && self.recording_actionable(id)).cloned() else { return; };
        self.expand(id.clone(),false,actions);
        self.playing_restore_reveal = Some(id);
    }
    fn playing_restore_reveal_ready(&self) -> bool {
        self.accepts_library_updates() && self.focused_host && self.modal.is_none() && !self.saved.about && self.motion.is_none() && self.predictive.is_none() &&
            self.playing_restore_reveal.as_ref().is_some_and(|id| self.expanded.as_ref() == Some(id) && self.recording_actionable(id) &&
                self.playback.as_ref().is_some_and(|p| p.target == *id && p.prepared && p.playing && p.error.is_none()))
    }
    pub(crate) fn playing_restore_reveal(&self) -> Option<&RecordingId> {
        self.playing_restore_reveal_ready().then_some(self.playing_restore_reveal.as_ref()).flatten()
    }
    pub(crate) fn measure_playing_restore(&mut self, offset: f32) { self.playing_restore_offset = Some(offset); }
    fn place_playing_restore(&mut self) -> bool {
        let Some(offset) = self.playing_restore_offset.take() else { return false; };
        if !self.playing_restore_reveal_ready() { return false; }
        self.cancel_playing_restore();
        self.saved.library_scroll = offset;
        true
    }
    fn invalidate_library_receipt(&mut self) {
        self.library_request = None;
        self.library.refreshed = None;
        if let Some(open) = self.open_saved.as_mut() { open.refresh = None; }
    }
    fn reconcile_saved_open(&mut self, actions: &mut Vec<Action>) {
        if !self.accepts_library_updates() || !self.focused_host || matches!(self.modal, Some(Modal::Rename(..))) { return; }
        let Some(open) = self.open_saved.as_ref() else { return; };
        let Some(scan) = open.refresh else { return; };
        let Some(receipt) = self.library.refreshed.as_ref().filter(|r| r.request == scan) else { return; };
        if self.trim_save.is_some() || self.rename_save.is_some() || self.library.is_hidden(&open.target) ||
            self.library.visible_recording(&open.target).is_some_and(|r| r.busy) { return; }
        if receipt.unavailable.contains(&open.target) {
            self.open_saved = None;
            self.notice = Some((NoticeText::Resource("recording_unavailable", "Recording changed or is no longer available."), self.now.saturating_add(3_000)));
            actions.push(Action::AnnounceResource("recording_unavailable"));
            return;
        }
        let target = receipt.resolved.iter().find(|(original, _)| original == &open.target)
            .map_or(&open.target, |(_, canonical)| canonical);
        if !receipt.proven.contains(target) ||
            !self.library.visible_recording(target).is_some_and(|r| self.row_actionable(r)) { return; }
        let id = target.clone();
        self.open_saved = None;
        self.selected.clear();
        self.expand(id, true, actions);
    }
    fn timeline_result(&mut self, id: Request, result: Result<Option<TimelineData>, String>, actions: &mut Vec<Action>) {
        let Some((expected, buffer, full)) = self.preparing_range else {
            if matches!(&result, Ok(Some(_))) { actions.push(Action::ReleaseTimeline(id)); }
            return;
        };
        if id != expected {
            if matches!(&result, Ok(Some(_))) { actions.push(Action::ReleaseTimeline(id)); }
            return;
        }
        self.preparing_range = None;
        match result {
            Ok(Some(data)) => {
                let target = Timeline::Buffer { slot: buffer, lease: id };
                if self.screen() == Screen::Home && (full || buffer == self.observed_selection) && self.capture.ready {
                    if let Some(mut editor) = Editor::new(target, data, full, self.now) {
                        editor.frozen_blob = self.blob_geometry;
                        self.editor = Some(editor);
                        if full { self.submit_export(false, actions); }
                        return;
                    }
                }
                actions.push(Action::ReleaseTimeline(id));
            }
            Ok(None) => self.report("Nothing to export.".into(), actions),
            Err(error) => self.report(error, actions),
        }
    }
    fn submit_export(&mut self, clamped: bool, actions: &mut Vec<Action>) {
        if self.wheel_pending() { return; }
        let Some(editor) = self.editor.as_ref() else { return; };
        let Timeline::Buffer { slot, .. } = editor.target else { return; };
        let mut selection = editor.selection;
        if let Some(limit) = editor.data.export_limit.filter(|v| v.is_finite() && *v > 0.) {
            if selection.end - selection.start > limit {
                if !clamped { self.modal = Some(Modal::ExportLimit { selection, limit }); return; }
                selection.start = selection.end - limit;
            }
        }
        let target = editor.target.clone();
        self.cancel_pointer(actions);
        self.stop_editor_preview(actions);
        self.modal = None;
        let request = self.work(Work::Export(TimelineOwner::Buffer(slot)));
        self.export_admission = Some(request);
        actions.push(Action::Export { request, target, selection });
    }
    fn retire_buffer_editor(&mut self, actions: &mut Vec<Action>) {
        self.preparing_range = None;
        if self.export_admission.take().is_some() {
            // The immutable snapshot pin moved to process work in Action::Export.
            self.editor = None;
        }
        if matches!(self.editor.as_ref().map(|e| &e.target), Some(Timeline::Buffer { .. })) {
            self.stop_editor_preview(actions);
            if let Some(Editor { target: Timeline::Buffer { lease, .. }, .. }) = self.editor.take() {
                actions.push(Action::ReleaseTimeline(lease));
            }
        }
        if matches!(self.modal, Some(Modal::ExportLimit { .. })) { self.modal = None; }
    }
    fn expand(&mut self, id: RecordingId, autoplay: bool, actions: &mut Vec<Action>) {
        if self.expanded.as_ref() != Some(&id) {
            self.collapse(actions);
            self.expanded = Some(id.clone());
        } else if !autoplay { return; }
        if autoplay {
            if let Some(play) = self.playback.as_mut().filter(|p| p.target == id) { play.prepared = false; play.trim_duration = None; }
            actions.push(Action::PlayRecording(id));
        } else {
            self.prepare_recording(id, actions);
        }
    }
    fn prepare_recording(&mut self, id: RecordingId, actions: &mut Vec<Action>) {
        if let Some(play) = self.playback.as_mut().filter(|p| p.target == id) { play.prepared = false; play.trim_duration = None; }
        actions.push(Action::PrepareRecording(id));
    }
    fn collapse(&mut self, actions: &mut Vec<Action>) {
        if self.trim_save.is_some() { return; }
        self.cancel_playing_restore();
        self.cancel_pointer(actions);
        self.stop_editor_preview(actions);
        self.editor = None;
        self.expanded = None;
        self.trim_requested = None;
    }
    fn stop_editor_preview(&mut self, actions: &mut Vec<Action>) {
        if let Some(editor) = &self.editor {
            actions.push(Action::Preview { target: editor.target.clone(), selection: editor.selection, phase: PreviewPhase::Stop });
        }
        self.preview = None;
    }
    fn start_trim(&mut self, id: RecordingId, actions: &mut Vec<Action>) {
        if self.trim_save.is_some() || !self.library.rows.iter().any(|r| r.id == id && r.can_trim && self.row_actionable(r)) { return; }
        let already = self.expanded.as_ref() == Some(&id);
        self.expand(id.clone(), false, actions);
        self.trim_requested = Some(id.clone());
        if already { self.prepare_recording(id, actions); }
    }
    fn reconcile_trim(&mut self, p: &Playback, actions: &mut Vec<Action>) {
        if self.screen() != Screen::Library || self.expanded.as_ref() != Some(&p.target) ||
            self.trim_requested.as_ref() != Some(&p.target) { return; }
        if p.prepared && p.trim_duration.is_some_and(|d| d.is_finite() && d > 0.) {
            self.trim_requested = None;
            actions.push(Action::PauseRecording(p.target.clone()));
            self.editor = Editor::new(Timeline::Recording(p.target.clone()), TimelineData {
                duration: p.trim_duration.unwrap_or(0.), waveform: p.waveform.clone(), initial: None,
                minimum_gap: 0.05_f64.min(p.trim_duration.unwrap_or(0.)), export_limit: None,
            }, false, self.now);
        }
    }
    fn playback_failed(&mut self, target: &RecordingId, error: &str, actions: &mut Vec<Action>) {
        if !self.accepts_recording_detail(target) || !self.recording_actionable(target) { return; }
        // Retire the exact failed row before dispatching its existing external-open
        // path. Repeated publications cannot launch again or collapse a successor.
        self.collapse(actions);
        if self.focused_host && self.modal.is_none() && !self.saved.about {
            actions.push(Action::OpenExternal(target.clone()));
        } else {
            self.report(error.into(), actions);
        }
    }

    fn work(&mut self, work: Work) -> Request { let id = new_request(); self.work.insert(id, work); id }
    fn finished(&mut self, id: Request, result: Result<(), String>, actions: &mut Vec<Action>) {
        if self.library_request == Some(id) {
            self.library_request = None;
            self.library.refreshing = false;
            if let Err(error) = &result { self.library.failure = Some(error.clone()); self.invalidate_library_receipt(); }
        }
        let Some(work) = self.work.remove(&id) else { return; };
        match work {
            Work::Capture => if self.capture_pending == Some(id) { self.capture_pending = None; },
            Work::Rename => if self.rename_save == Some(id) {
                self.rename_save = None;
                if result.is_ok() {
                    self.modal = None;
                    if self.screen() == Screen::Library && self.resumed { self.refresh(false, actions); }
                }
            },
            Work::Trim => if self.trim_save == Some(id) {
                self.trim_save = None;
                if result.is_ok() {
                    self.stop_editor_preview(actions);
                    self.editor = None;
                    if self.screen() == Screen::Library && self.resumed { self.refresh(false, actions); }
                }
            },
            Work::Tile => if self.tile_save == Some(id) {
                self.tile_save = None;
                if result.is_ok() { self.modal = None; }
            },
            Work::Incident => self.pending_incidents.retain(|_, r| *r != id),
            Work::Export(TimelineOwner::Buffer(_)) => if self.export_admission == Some(id) {
                self.export_admission = None; self.editor = None;
            },
            Work::Clear | Work::Delete => {}
        }
        if let Err(error) = result { self.report(error, actions); }
    }

    fn end_text(&mut self, actions: &mut Vec<Action>) {
        if let Some(edit) = self.text.take() { actions.push(Action::EndTextEdit(edit.id)); }
    }
    fn edited(&mut self) {
        self.edit_revision = self.edit_revision.wrapping_add(1);
        self.settings_discard_at = None;
    }
    fn audio_mut(&mut self) -> Option<&mut AudioEdits> {
        match self.screen() {
            Screen::Settings if self.settings_ready() => self.saved.settings.as_mut().map(|d| &mut d.value.audio),
            Screen::Onboarding if self.onboarding_ready() => self.saved.onboarding.as_mut().map(|d| &mut d.audio),
            _ => None,
        }
    }
    fn audio_configuration(&self) -> Option<(AudioInput, AudioEdits)> {
        match self.screen() {
            Screen::Settings if self.settings_ready() => self.saved.settings.as_ref().map(|d| (d.value.input, d.value.audio.clone())),
            Screen::Onboarding if self.onboarding_ready() => {
                self.onboarding.as_ref().zip(self.saved.onboarding.as_ref()).map(|(c, d)| (c.input, d.audio.clone()))
            }
            _ => None,
        }
    }
    fn set_clearance(&mut self, value: f32, actions: &mut Vec<Action>) {
        if self.calibrating() || !value.is_finite() { return; }
        let Some((input, audio)) = self.audio_configuration() else { return; };
        let value = value.clamp(-6., 18.);
        let fitted = match audio.histogram.as_ref().filter(|h| h.input == input) {
            Some(h) => {
                let rate = if self.screen() == Screen::Onboarding { input.hz } else { h.measured_hz };
                match reverb_core::audio::silence::sampled_silence_curve(&h.peaks, (rate / 2).min(20_000), value) {
                    Ok(points) => Some(points.into_iter().map(|p| CurvePoint { hz: p.hz, dbfs: i32::from(p.db) }).collect()),
                    Err(e) => { self.report(e.to_string(), actions); return; }
                }
            }
            None => None,
        };
        if let Some(edit) = self.audio_mut() {
            edit.clearance_db = value; if let Some(curve) = fitted { edit.curve = curve; } self.edited();
        }
    }
    fn start_calibration(&mut self, phase: CalibrationPhase, actions: &mut Vec<Action>) -> Option<Request> {
        if !self.calibration_ready() || self.calibration.is_some() { return None; }
        let (input, audio) = self.audio_configuration()?;
        let request = new_request();
        self.calibration = Some(request);
        self.calibration_owner = Some((self.screen(), self.saved.onboarding_page, self.edit_revision));
        self.calibration_input = Some((input, audio.clone()));
        self.calibration_progress = None;
        actions.push(Action::Calibration { request, input, audio, phase });
        Some(request)
    }
    fn calibration_current(&self, request: Request) -> bool {
        self.calibration_ready() && self.calibration == Some(request) &&
            self.calibration_owner == Some((self.screen(), self.saved.onboarding_page, self.edit_revision)) &&
            self.calibration_input.as_ref().is_some_and(|(input, audio)| self.audio_configuration().is_some_and(|(now, value)| now == *input && value == *audio))
    }
    pub(crate) fn calibration_ready(&self) -> bool {
        if self.detached || !self.resumed || !self.focused_host || self.saved.about || self.modal.is_some() { return false; }
        match self.screen() {
            Screen::Settings => self.settings_ready() && self.saved.settings.as_ref().zip(self.settings_base.as_ref())
                .is_some_and(|(draft, base)| draft.value.audio.skip_silence && draft.value.input == base.value.input),
            Screen::Onboarding => self.onboarding_ready() && self.saved.onboarding_page == 2 &&
                !matches!(self.active_transition(), Some((Transition::Page(_), _, _))) &&
                self.saved.onboarding.as_ref().is_some_and(|draft| draft.audio.skip_silence),
            _ => false,
        }
    }
    fn calibration_phase(&self, id: Request, phase: CalibrationPhase, actions: &mut Vec<Action>) {
        if self.calibration == Some(id) {
            if let Some((input, audio)) = self.calibration_input.as_ref() {
                actions.push(Action::Calibration { request: id, input: *input, audio: audio.clone(), phase });
            }
        }
    }
    fn cancel_calibration(&mut self, actions: &mut Vec<Action>) {
        if let Some(id) = self.calibration {
            self.calibration_phase(id, CalibrationPhase::Cancel, actions);
            self.calibration = None;
        }
        self.calibration_input = None; self.calibration_owner = None;
        self.calibration_progress = None;
    }

    fn animate_flip(&mut self, from: f32, to: f32) {
        self.flip = Some(Motion { kind: Transition::Flip, from, to, started: self.now,
            duration: if from == to { 0 } else { (260. * self.appearance.animator_scale.clamp(0., 10.)) as u64 },
            commit_back: false, reverse: false, target: None, resume_entry: false });
    }
    fn animate(&mut self, kind: Transition, from: f32, to: f32, commit_back: bool) {
        self.motion = Some(Motion {
            kind, from, to, started: self.now, duration: ((100. + 200. * (to - from).abs()) * self.appearance.animator_scale.clamp(0., 10.)) as u64,
            commit_back, reverse: false, target: None, resume_entry: false,
        });
    }
    fn back_operation(&self) -> BackOperation {
        if self.wheel_pending() { return BackOperation::Blocked; }
        if self.modal.is_some() { return BackOperation::Modal; }
        if self.saved.about { return BackOperation::About; }
        if let Some(text) = &self.text { return BackOperation::Text(text.id); }
        match self.screen() {
            Screen::Home if self.export_admission.is_some() => BackOperation::Blocked,
            Screen::Home if self.editor.is_some() => BackOperation::Range,
            Screen::Home => self.preparing_range.map_or(BackOperation::Blocked, |p| BackOperation::Preparation(p.0)),
            Screen::Settings if self.settings_save.is_some() => BackOperation::Blocked,
            Screen::Settings if self.calibration.is_some() => BackOperation::Calibration(self.calibration.unwrap_or(0)),
            Screen::Settings if self.dirty() && self.settings_base.is_none() => BackOperation::Blocked,
            Screen::Settings if self.dirty() && !self.settings_discard_at.is_some_and(|(t,r)| r == self.edit_revision && self.now.saturating_sub(t) <= 2_000) => BackOperation::ArmDiscard,
            Screen::Settings => BackOperation::Settings,
            Screen::Library if !self.selected.is_empty() => BackOperation::Selection,
            Screen::Library if self.trim_save.is_some() => BackOperation::Blocked,
            Screen::Library if self.editor.is_some() || self.trim_requested.is_some() => BackOperation::Trim,
            Screen::Library if self.expanded.is_some() => BackOperation::Player,
            Screen::Incidents if self.incident_selecting => BackOperation::IncidentSelection,
            Screen::Library | Screen::Incidents => BackOperation::Panel(self.screen()),
            Screen::Onboarding if self.finishing_onboarding() => BackOperation::Blocked,
            Screen::Onboarding => BackOperation::Page(self.saved.onboarding_page),
        }
    }
    fn finish_back_target(&mut self, target: BackTarget, actions: &mut Vec<Action>) {
        match target.operation {
            BackOperation::Blocked => {},
            BackOperation::Modal => self.dismiss(actions),
            BackOperation::About => { self.saved.about = false; self.about_repository = None; self.about_drag_offset = 0.; self.about_drag_return = None; },
            BackOperation::Text(id) => if self.text.as_ref().is_some_and(|e| e.id == id) { self.end_text(actions); },
            BackOperation::Range => self.retire_buffer_editor(actions),
            BackOperation::Preparation(id) => if self.preparing_range.is_some_and(|p| p.0 == id) { self.preparing_range = None; },
            BackOperation::Calibration(id) => if self.calibration == Some(id) { self.cancel_calibration(actions); },
            BackOperation::ArmDiscard => { self.settings_discard_at = Some((self.now, self.edit_revision)); self.report("Press Back again to discard changes.".into(), actions); },
            BackOperation::Settings => self.navigate(Screen::Home, actions, true),
            BackOperation::Selection => self.selected.clear(),
            BackOperation::Trim => { self.stop_editor_preview(actions); self.editor = None; self.trim_requested = None; },
            BackOperation::Player => self.collapse(actions),
            BackOperation::IncidentSelection => { self.incident_selection.clear(); self.incident_selecting = false; },
            BackOperation::Panel(screen) => if self.screen() == screen { self.navigate(Screen::Home, actions, true); },
            BackOperation::Page(page) => if self.saved.onboarding_page == page { self.commit_page(-1, actions); },
        }
    }
    fn capture_back_target(&mut self, close_library: bool) -> Request {
        let id = new_request();
        self.back_targets.insert(id, BackTarget { context: self.scene_context(), epoch: self.context_epoch,
            text: self.text.as_ref().map(|e| e.id), selected: self.selected.clone(), incidents: self.incident_selection.clone(),
            operation: if close_library { BackOperation::Panel(Screen::Library) } else { self.back_operation() },
            calibration: self.calibration, preparing: self.preparing_range, edit_revision: self.edit_revision });
        id
    }
    fn back_target_current(&self, target: &BackTarget) -> bool {
        target.epoch == self.context_epoch && target.context == self.scene_context() &&
            target.text == self.text.as_ref().map(|e| e.id) && target.selected == self.selected && target.incidents == self.incident_selection &&
            target.calibration == self.calibration && target.preparing == self.preparing_range &&
            (!matches!(target.operation, BackOperation::Settings | BackOperation::ArmDiscard) || target.edit_revision == self.edit_revision)
    }
    fn animate_back_target(&mut self, kind: Transition, from: f32, to: f32, commit: bool, target: Request, resume_entry: bool) {
        self.animate(kind, from, to, commit);
        if let Some(m) = self.motion.as_mut() {
            m.reverse = true; m.target = Some(target); m.resume_entry = resume_entry;
            if kind == Transition::Panel(Screen::Incidents) {
                m.duration = ((if commit { 220. * (1. - from) } else { 160. }) * self.appearance.animator_scale.clamp(0., 10.)) as u64;
            }
        }
    }
    fn animate_back(&mut self, kind: Transition, from: f32, to: f32, commit_back: bool) {
        let target = self.capture_back_target(false);
        self.animate_back_target(kind, from, to, commit_back, target, false);
    }
    fn cancel_predictive(&mut self) {
        if let Some(back) = self.predictive.take() {
            self.back_cancelled = true;
            if self.back_targets.get(&back.target).is_some_and(|t| self.back_target_current(t)) {
                self.animate_back_target(back.kind, back.progress, back.origin, false, back.target,
                    back.origin > 0. && matches!(back.kind, Transition::Panel(_)));
            } else { self.back_targets.remove(&back.target); }
        }
    }
    fn handles_back(&self) -> bool {
        if self.startup == Startup::Loading { return false; }
        self.modal.is_some() || self.saved.about || self.editor.is_some() || self.preparing_range.is_some() ||
            matches!(self.screen(), Screen::Settings | Screen::Library | Screen::Incidents) ||
            self.screen() == Screen::Onboarding && self.saved.onboarding_page > 0
    }
    pub fn back_available(&self) -> bool { self.handles_back() }
    fn begin_back(&mut self, actions: &mut Vec<Action>) -> bool {
        if self.wheel_pending() { return false; }
        if !self.handles_back() { return false; }
        if self.predictive.is_some() || self.motion.is_some_and(|m| m.commit_back) { return false; }
        self.cancel_playing_restore();
        self.back_cancelled = false;
        self.cancel_pointer(actions);
        self.stop_editor_preview(actions);
        let kind = if self.modal.is_none() && self.saved.about { Transition::About }
        else if self.modal.is_none() && self.screen() == Screen::Home && self.editor.is_some() { Transition::Range }
        else if self.modal.is_some() || self.editor.is_some() ||
            self.screen() == Screen::Library && (self.expanded.is_some() || !self.selected.is_empty()) ||
            self.screen() == Screen::Incidents && self.incident_selecting ||
            self.screen() == Screen::Settings && (self.dirty() || self.saving_settings() || self.calibrating())
        { Transition::ChildBack } else {
            match self.screen() {
                Screen::Home => Transition::ChildBack,
                Screen::Onboarding => Transition::Page(-1),
                screen => Transition::Panel(screen),
            }
        };
        if matches!(kind, Transition::Page(_)) { self.cancel_calibration(actions); }
        let p = self.motion.take().filter(|m| m.kind == kind).map_or(0., |m| {
            if m.reverse { m.at(self.now) } else if matches!(kind, Transition::Panel(_) | Transition::About) { 1. - m.at(self.now) } else { 0. }
        });
        let target = self.capture_back_target(false);
        self.predictive = Some(Predictive { kind, progress: p, origin: p, raw: 0., target });
        true
    }
    fn back(&mut self, actions: &mut Vec<Action>, animated: bool) -> bool {
        if self.wheel_pending() { return true; }
        if !animated && (self.predictive.is_some() || self.motion.is_some_and(|m| m.commit_back)) { return true; }
        self.cancel_playing_restore();
        if self.modal.is_some() { self.dismiss(actions); return true; }
        if self.saved.about {
            if animated { self.saved.about = false; self.about_repository = None; self.about_drag_offset = 0.; self.about_drag_return = None; }
            else { self.animate_back(Transition::About, self.about_close_progress(), 1., true); }
            return true;
        }
        if self.text.is_some() { self.end_text(actions); return true; }
        match self.screen() {
            Screen::Home => {
                if self.export_admission.is_some() { return true; }
                if self.editor.is_some() || self.preparing_range.is_some() {
                    if self.editor.is_some() && !animated {
                        self.stop_editor_preview(actions);
                        self.animate_back(Transition::Range, 0., 1., true);
                    } else { self.retire_buffer_editor(actions); }
                    true
                } else { false }
            }
            Screen::Settings => {
                if self.saving_settings() { return true; }
                if self.calibrating() { self.cancel_calibration(actions); return true; }
                if self.dirty() && self.settings_base.is_some() {
                    if !self.settings_discard_at.is_some_and(|(t, r)|
                        r == self.edit_revision && self.now.saturating_sub(t) <= 2_000) {
                        self.settings_discard_at = Some((self.now, self.edit_revision));
                        self.report("Press Back again to discard changes.".into(), actions);
                        return true;
                    }
                } else if self.dirty() {
                    // Restored draft is still waiting for the durable baseline; do not discard it.
                    return true;
                }
                self.navigate(Screen::Home, actions, animated); true
            }
            Screen::Library => {
                if !self.selected.is_empty() { self.selected.clear(); }
                else if self.trim_save.is_some() { }
                else if self.editor.is_some() || self.trim_requested.is_some() {
                    self.stop_editor_preview(actions);
                    if animated { self.editor = None; self.trim_requested = None; }
                    else { self.animate_back(Transition::ChildBack, 0., 1., true); }
                } else if self.expanded.is_some() {
                    if animated { self.collapse(actions); }
                    else { self.animate_back(Transition::ChildBack, 0., 1., true); }
                }
                else { self.navigate(Screen::Home, actions, animated); }
                true
            }
            Screen::Incidents => {
                if !self.incident_selecting { self.navigate(Screen::Home, actions, animated); }
                else { self.incident_selection.clear(); self.incident_selecting = false; }
                true
            }
            Screen::Onboarding if self.saved.onboarding_page > 0 => {
                if !self.finishing_onboarding() {
                    if animated { self.commit_page(-1, actions); } else { self.animate(Transition::Page(-1), 0., 1., false); }
                }
                true
            }
            Screen::Onboarding => false,
        }
    }
    fn commit_page(&mut self, dir: i8, actions: &mut Vec<Action>) {
        let page = (self.saved.onboarding_page as i8 + dir).clamp(0, 2) as u8;
        if page != self.saved.onboarding_page {
            self.saved.onboarding_page = page;
            self.focus = None;
            self.cancel_calibration(actions);
        }
    }
    pub(crate) fn about_drag_translation(&self) -> f32 {
        if let Some(p) = self.pointer.as_ref().filter(|p| p.drag == Some(Drag::About)) { return p.about_offset; }
        let Some(start) = self.about_drag_return else { return self.about_drag_offset; };
        let duration = 180. * self.appearance.animator_scale.clamp(0., 10.);
        let progress = if duration == 0. { 1. } else { range::unit(self.now.saturating_sub(start) as f32 / duration) };
        self.about_drag_offset * (1. - progress).powi(3)
    }
    fn about_close_progress(&self) -> f32 {
        match self.active_transition() {
            Some((Transition::About, p, reverse)) => if reverse { p } else { 1. - p },
            _ => 0.,
        }
    }
    fn current_flip(&self) -> f32 {
        if let Some(p) = self.pointer.as_ref().filter(|p| p.drag == Some(Drag::Flip)) {
            self.flip_progress(p.start, p.last)
        } else { self.flip.map_or(0., |m| m.at(self.now)) }
    }
    fn retarget_flip(&mut self, slot: Buffer) {
        if slot == self.observed_selection { return; }
        self.observed_selection = slot; self.logical_selection = slot; self.saved.buffer_selected = true;
        if self.preparing_range.is_some_and(|(_, pending, full)| !full && pending != slot) { self.preparing_range = None; }
        let progress = self.current_flip();
        if self.pointer.as_ref().is_some_and(|p| p.drag == Some(Drag::Flip)) {
            self.pointer = None;
            self.pressed = None;
        }
        self.animate_flip(progress, if slot == self.saved.buffer { 0. } else { 1. });
    }
    pub(crate) fn render_buffer(&self) -> (Buffer, f32, f32) {
        let p = self.current_flip();
        let direction = if self.saved.buffer == Buffer::OneShot { -1. } else { 1. };
        if p >= 0.5 { (self.saved.buffer.other(), direction * (p - 1.) * 180., 0.94 + 0.06 * (2. * p - 1.)) }
        else { (self.saved.buffer, direction * p * 180., 0.94 + 0.06 * (1. - 2. * p)) }
    }
    pub(crate) fn active_transition(&self) -> Option<(Transition, f32, bool)> {
        if let Some(p) = self.predictive {
            return self.back_targets.get(&p.target).filter(|t| self.back_target_current(t)).map(|_| (p.kind, p.progress, true));
        }
        if let Some(p) = &self.pointer {
            let dy = (p.last.y - p.start.y) / self.viewport.height.max(1.);
            match p.drag {
                Some(Drag::Reveal(Screen::Settings)) => return Some((Transition::Panel(Screen::Settings), range::unit(dy), false)),
                Some(Drag::Reveal(Screen::Library)) => return Some((Transition::Panel(Screen::Library), range::unit(-dy), false)),
                Some(Drag::DismissLibrary) => return Some((Transition::Panel(Screen::Library), range::unit(dy), true)),
                Some(Drag::Page) => {
                    let dx = (p.last.x - p.start.x) * self.rtl_sign();
                    let dir = if dx < 0. { 1 } else { -1 };
                    return Some((Transition::Page(dir), range::unit(dx.abs() / self.viewport.width.max(1.)), false));
                }
                _ => {}
            }
        }
        self.motion.filter(|m| m.target.is_none_or(|id| self.back_targets.get(&id).is_some_and(|t| self.back_target_current(t))))
            .map(|m| (m.kind, m.at(self.now), m.reverse))
    }
    pub(crate) fn child_close(&self, kind: Transition) -> f32 {
        match self.active_transition() {
            Some((active, progress, true)) if active == kind => progress,
            _ => 0.,
        }
    }
    pub(crate) fn rtl_sign(&self) -> f32 { if self.viewport.rtl { -1. } else { 1. } }

    fn scene_context(&self) -> SceneContext {
        SceneContext { startup: self.startup, screen: self.screen(), about: self.saved.about,
            page: self.saved.onboarding_page,
            required: self.screen() == Screen::Home && !self.saved.about && self.permissions.required(),
            restart: self.screen() == Screen::Home && !self.saved.about && self.modal.is_none() && self.permissions.restart_offer,
            expanded: self.expanded.clone(), editor: self.editor.as_ref().map(|e| e.target.clone()),
            selecting: !self.selected.is_empty(), incident_selecting: self.incident_selecting, modal: self.modal.as_ref().map(|m| match m {
                Modal::Rename(id, _) => Modal::Rename(id.clone(), String::new()),
                Modal::Tile(id, _) => Modal::Tile(id.clone(), TileDraft { buffer: Buffer::OneShot, amount: String::new(), unit: TileUnit::Seconds }),
                _ => m.clone(),
            }),
            retention: (self.screen() == Screen::Settings).then(|| self.saved.settings.as_ref().map(|d| d.value.retention)).flatten(),
            settings_save: self.settings_save.as_ref().map(|s| s.request), trim_save: self.trim_save, trim_requested: self.trim_requested.clone(), export: self.export_admission }
    }
    fn sync_context(&mut self) {
        let current = self.scene_context();
        if self.context.as_ref() != Some(&current) {
            self.context = Some(current);
            self.context_epoch = new_request();
            self.paint_epoch = None;
            self.key_presses.clear();
            self.pressed = None;
        }
    }
    fn input_layer(&self) -> u64 {
        if self.context.as_ref() == Some(&self.scene_context()) { self.context_epoch } else { 0 }
    }
    /// Whether semantic geometry still describes this exact live scene owner.
    pub fn semantics_current(&self) -> bool {
        !self.detached && self.resumed && self.startup != Startup::Loading && self.predictive.is_none() &&
            !self.motion.is_some_and(|m| m.commit_back) && self.paint_epoch == Some(self.context_epoch) &&
            self.context.as_ref() == Some(&self.scene_context())
    }
    fn semantic_scope(&self, control: &Control) -> SemanticScope {
        if self.modal.is_some() { return SemanticScope::Modal(self.context_epoch); }
        if self.saved.about { return SemanticScope::About; }
        if self.screen() == Screen::Onboarding { return SemanticScope::Page(self.saved.onboarding_page); }
        if matches!(control, Control::Play | Control::PlayerSeek | Control::RangeSeek | Control::Marker(_) | Control::Puck | Control::Duration | Control::Export | Control::TrimSave | Control::TrimCancel) {
            if let Some(e) = &self.editor { return SemanticScope::Timeline(e.target.clone()); }
            if let Some(id) = &self.expanded { return SemanticScope::Player(id.clone()); }
        }
        if matches!(control, Control::Back | Control::Confirm | Control::Dismiss | Control::CloseSheet) { return SemanticScope::Transient(self.context_epoch); }
        SemanticScope::Screen(self.screen())
    }
    pub(crate) fn semantic_id(&mut self, control: &Control) -> NodeId {
        let key = (self.semantic_scope(control), control.clone());
        *self.ids.entry(key).or_insert_with(new_request)
    }
    fn live_hit(&self, id: NodeId) -> Option<&Hit> { self.current_hit(id).filter(|h| h.node.enabled) }
    fn current_hit(&self, id: NodeId) -> Option<&Hit> {
        if !self.semantics_current() { return None; }
        self.hits.iter().find(|h| h.node.id == id && self.ids.get(&(self.semantic_scope(&h.control), h.control.clone())) == Some(&id) &&
            match h.control {
                Control::Capture(slot) | Control::Full(slot) | Control::Range(slot) | Control::Clear(slot) => slot == self.render_buffer().0,
                _ => true,
            })
    }
    fn home_hit_radius(&self, h: &Hit) -> Option<f32> {
        if self.screen() != Screen::Home || self.saved.about || self.modal.is_some() { return None; }
        match h.control {
            Control::Buffer(_) => Some(16.),
            Control::Full(_) | Control::Range(_) | Control::Clear(_) | Control::Library => Some(27.),
            _ => None,
        }
    }
    fn hit(&self, point: Point, touch: bool) -> Option<Hit> {
        let eligible = |h: &&Hit| self.current_hit(h.node.id).is_some() && (self.home_hit_radius(h).is_some() ||
            h.node.enabled && (WheelKind::of(&h.control).is_some_and(|kind| crate::wheel::column_at(self.wheel_rects[kind.index()],point.x).is_some()) ||
                h.node.actions.contains(&SemanticAction::Activate) || h.node.actions.contains(&SemanticAction::LongPress)));
        if let Some(hit) = self.hits.iter().rev().filter(eligible).find(|h|
            self.home_hit_radius(h).map_or(h.node.bounds.contains(point), |r| rounded_contains(h.node.bounds, [r; 4], point))) {
            return Some(hit.clone());
        }
        if !touch { return None; }
        self.hits.iter().rev().filter(eligible).filter(|h| self.home_hit_radius(h).is_some() && !h.node.bounds.contains(point) && touch_bounds(h.node.bounds).contains(point))
            .min_by(|a,b| distance_to_rect(a.node.bounds, point).total_cmp(&distance_to_rect(b.node.bounds, point))).cloned()
    }
    pub(crate) fn puck_offset(&self, rect: Rect) -> Point {
        Point::new(self.puck_pull.x * (rect.width() * 0.5 - 34.).max(1.),
            constrained_y(f64::from(self.puck_pull.y), f64::from(self.puck_pull.x)) as f32 * (rect.height() * 0.5 - 34.).max(1.))
    }
    fn puck_tap_contains(&self, point: Point) -> bool {
        let center = self.puck_rect.center();
        let offset = self.puck_offset(self.puck_rect);
        self.puck_hit_rect.contains(point) && (point.x - center.x - offset.x).abs() <= 32. &&
            (point.y - center.y - offset.y).abs() <= 32.
    }
    fn pointer_release_hit(&self, p: &Pointer, point: Point) -> Option<&Hit> {
        let original = p.hit.as_ref()?;
        if !original.node.enabled { return None; }
        if original.control == Control::Puck {
            return (p.puck_tap && self.puck_tap_contains(point)).then(|| self.live_hit(original.node.id)).flatten();
        }
        let bounds = |h: &Hit| if p.tool == PointerTool::Touch && self.home_hit_radius(h).is_some() { touch_bounds(h.node.bounds) } else { h.node.bounds };
        if let Some(hit) = self.live_hit(original.node.id).filter(|h| bounds(h).contains(point)) { return Some(hit); }
        // Retained physical Home endpoint may rebind only after its new face has painted.
        // Semantic and keyboard actions never use this path or normalize buffer identity.
        if matches!(original.control, Control::Capture(_) | Control::Full(_) | Control::Range(_) | Control::Clear(_)) {
            return self.hits.iter().find(|h| std::mem::discriminant(&h.control) == std::mem::discriminant(&original.control) &&
                self.live_hit(h.node.id).is_some() && bounds(h).contains(point));
        }
        None
    }
    fn scroll_offset_ref(&self) -> Option<&f32> {
        if self.modal.is_some() { return Some(&self.modal_scroll); }
        if self.saved.about { return Some(&self.saved.about_scroll); }
        match self.screen() {
            Screen::Settings => Some(&self.saved.settings_scroll), Screen::Library => Some(&self.saved.library_scroll),
            Screen::Incidents => Some(&self.saved.incidents_scroll),
            Screen::Onboarding => self.saved.onboarding_scroll.get(self.saved.onboarding_page as usize), Screen::Home => None,
        }
    }
    fn scroll_offset(&mut self) -> Option<&mut f32> {
        if self.modal.is_some() { return Some(&mut self.modal_scroll); }
        if self.saved.about { return Some(&mut self.saved.about_scroll); }
        match self.screen() {
            Screen::Settings => Some(&mut self.saved.settings_scroll),
            Screen::Incidents => Some(&mut self.saved.incidents_scroll),
            Screen::Library => Some(&mut self.saved.library_scroll),
            Screen::Onboarding => Some(&mut self.saved.onboarding_scroll[self.saved.onboarding_page as usize]),
            Screen::Home => None,
        }
    }
    fn scroll(&mut self, delta: f32) -> bool {
        if self.screen() == Screen::Library && self.modal.is_none() { self.cancel_playing_restore(); }
        let max = self.scroll_max;
        if !delta.is_finite() || !max.is_finite() || max <= 0. { return false; }
        if let Some(offset) = self.scroll_offset() {
            let old = *offset;
            *offset = (*offset + delta).clamp(0., max);
            old != *offset
        } else { false }
    }
    fn flip_progress(&self, start: Point, last: Point) -> f32 {
        let direction = if self.saved.buffer == Buffer::OneShot { -1. } else { 1. };
        range::unit(((last.x - start.x) * direction - self.touch_slop).max(0.) / self.home_swipe.width().max(1.))
    }
    fn pointer(&mut self, id: i32, phase: PointerPhase, point: Point, actions: &mut Vec<Action>) -> bool {
        if !(point.x.is_finite() && point.y.is_finite()) && !matches!(phase, PointerPhase::Cancel | PointerPhase::HoverExit) {
            return false;
        }
        match phase {
            PointerPhase::Hover => { self.hover = self.hit(point, false).filter(|h| h.node.enabled).map(|hit| hit.node.id); return self.hover.is_some(); }
            PointerPhase::HoverExit => { self.hover = None; return true; }
            PointerPhase::Down => {
                if self.pointer.is_some() || self.predictive.is_some() ||
                    self.motion.is_some_and(|m| m.commit_back || matches!(m.kind, Transition::Page(_)))
                { return false; }
                let mut hit = self.hit(point, self.pointer_tool == PointerTool::Touch).or_else(|| {
                    if !self.puck_hit_rect.contains(point) { return None; }
                    self.hits.iter().rev().find(|h| h.control == Control::Puck)
                        .and_then(|h| self.live_hit(h.node.id)).cloned()
                });
                if hit.as_ref().is_some_and(|h| self.wheel_blocks(&h.control)) { return false; }
                if hit.as_ref().is_some_and(|h| WheelKind::of(&h.control).is_some_and(|kind| !self.wheel_ready(kind))) { hit = None; }
                if hit.is_none() && !self.clip.contains(point) { return false; }
                if self.screen() == Screen::Library && self.body_clip.contains(point) { self.cancel_playing_restore(); }
                self.pressed = hit.as_ref().filter(|h| h.node.enabled).map(|h| h.node.id);
                let started = if hit.as_ref().is_some_and(|h| h.control == Control::Calibrate) { self.pointer_sample.unwrap_or(self.now) } else { self.now };
                let wheel_rect = hit.as_ref().and_then(|h| WheelKind::of(&h.control)).map_or(Rect::default(),|kind| self.wheel_rects[kind.index()]);
                let mut p = Pointer { id, start: point, press: point, last: point, started, hit,
                    velocity: crate::velocity::Velocity::new(self.pointer_sample.unwrap_or(self.now), point), tool: self.pointer_tool,
                    about_panel: (self.saved.about && self.modal.is_none() && rounded_contains(self.about_bounds, [0., 0., 32., 32.], point)).then_some(self.about_bounds),
                    about_extent: self.about_bounds.height().max(1.), about_viewport: self.saved.about && self.body_clip.contains(point),
                    about_outside: self.saved.about && self.modal.is_none() && !self.about_layout.contains(point), about_offset: 0.,
                    drag: None, long_done: false, gesture: new_request(), timeline: None, projected_selection: None, ordinary: false, moved: false,
                    sample_time: self.pointer_sample.unwrap_or(self.now), layer: self.input_layer(), boundary_origin: None, calibration: None,
                    last_jog: self.now, frame_jog: None, last_jog_position: 0., last_state_commit: self.now, raw_vertical: 0., visual_horizontal: 0.,
                    puck_start_vertical: 0., puck_tap: false, puck_rect: self.puck_rect, wheel_rect, timeline_rect: self.timeline_rect,
                };
                match p.hit.as_ref().map(|h| &h.control) {
                    Some(Control::Duration | Control::NotificationWheel) => {
                        if let Some((kind,column,id)) = p.hit.as_ref()
                            .and_then(|h| Some((WheelKind::of(&h.control)?,crate::wheel::column_at(p.wheel_rect,point.x)?,h.node.id))) {
                            if self.begin_wheel(kind,p.gesture,actions) {
                                self.wheels[kind.index()].begin(column,point.y);
                                p.drag = Some(if kind == WheelKind::Duration {Drag::Duration} else {Drag::Notification});
                                p.moved = true; self.pressed = None; self.focus = Some(id);
                            }
                        }
                    }
                    Some(Control::Puck) => {
                        let center = p.puck_rect.center();
                        let offset = self.puck_offset(p.puck_rect);
                        let dx = point.x - center.x - offset.x;
                        let dy = point.y - center.y - offset.y;
                        p.puck_tap = dx * dx + dy * dy <= 32. * 32.;
                        if !p.puck_tap {
                            p.drag = Some(Drag::Puck); p.moved = true;
                            p.puck_start_vertical = f64::from(self.puck_pull.y);
                            self.puck_release = None; self.pressed = None;
                            self.drag(&mut p, point, actions);
                        }
                    }
                    Some(Control::Calibrate) if !self.calibrating() => {
                        p.calibration = self.start_calibration(CalibrationPhase::Hold { pressed_at: p.started }, actions);
                        p.long_done = p.calibration.is_some();
                    }
                    Some(Control::RangeSeek | Control::PlayerSeek) => {
                        p.drag = Some(Drag::Timeline);
                        self.begin_jog(&mut p, actions);
                        let r = p.timeline_rect;
                        self.set_timeline_position(&mut p, range::unit((point.x - r.left) / r.width().max(1.)), actions);
                    }
                    Some(Control::Marker(edge)) => if let Some(editor) = self.editor.as_mut() {
                        editor.selection.edge = if *edge == 0 { Edge::Start } else { Edge::End };
                        p.boundary_origin = Some(editor.at());
                    },
                    _ => {}
                }
                self.pointer = Some(p);
                return true;
            }
            _ => {}
        }
        if self.pointer.as_ref().is_none_or(|p| p.id != id) { return false; }
        let Some(mut p) = self.pointer.take() else { return false; };
        p.sample_time = self.pointer_sample.unwrap_or(self.now).max(p.sample_time);
        if p.layer != self.input_layer() { self.finish_pointer(p, true, actions); return false; }
        match phase {
            PointerPhase::Move => {
                p.velocity.add(p.sample_time, point);
                let dx = point.x - p.start.x;
                let dy = point.y - p.start.y;
                if p.calibration.is_some() && (dx.abs().max(dy.abs()) > self.touch_slop ||
                    !p.hit.as_ref().is_some_and(|h| h.node.bounds.contains(point))) {
                    self.cancel_calibration(actions);
                    p.calibration = None;
                }
                let about_slop = self.saved.about && p.about_panel.is_some();
                let puck = p.hit.as_ref().is_some_and(|h| h.control == Control::Puck);
                if puck && !self.puck_tap_contains(point) { p.puck_tap = false; }
                let crossed = if about_slop { dy.abs() > self.touch_slop }
                    else if puck { dx * dx + dy * dy > self.touch_slop * self.touch_slop }
                    else { dx.abs().max(dy.abs()) > self.touch_slop };
                if p.drag.is_none() && !p.long_done && (!p.moved || about_slop) && crossed {
                    p.moved = true;
                    p.drag = self.admit_drag(&p, dx, dy, actions);
                    if p.drag == Some(Drag::Puck) { p.puck_start_vertical = f64::from(self.puck_pull.y); }
                    if p.drag == Some(Drag::About) {
                        p.about_offset = self.about_drag_translation();
                        self.about_drag_return = None;
                        let over = dy - self.touch_slop.copysign(dy);
                        p.last.y = point.y - over;
                    }
                    if p.drag.is_some() { self.pressed = None; }
                }
                if about_slop && dx.abs().max(dy.abs()) > self.touch_slop { p.moved = true; self.pressed = None; }
                if !p.long_done { self.drag(&mut p, point, actions); }
                p.last = point;
                self.pointer = Some(p);
            }
            PointerPhase::Cancel => self.finish_pointer(p, true, actions),
            PointerPhase::Up => {
                p.velocity.release(p.sample_time);
                if matches!(p.drag,Some(Drag::Duration | Drag::Notification)) {
                    self.finish_wheel_touch(p.gesture,point,p.wheel_rect);
                }
                if p.about_outside && self.saved.about && self.modal.is_none() && !self.about_layout.contains(point) {
                    self.back(actions, false);
                } else if let Some(d) = p.drag {
                    let _ = d; // Last MOVE owns geometry; UP only retires the admitted owner.
                } else if !p.moved && !p.long_done {
                    if let Some(hit) = self.pointer_release_hit(&p, point).cloned() { self.invoke(&hit, false, point, actions); }
                } else if let Some(request) = p.calibration {
                    if p.hit.as_ref().is_some_and(|h| h.node.bounds.contains(point)) {
                        let released_at = p.sample_time.max(p.started);
                        let phase = if released_at.saturating_sub(p.started) >= LONG {
                            CalibrationPhase::Finish { released_at }
                        } else { CalibrationPhase::UseTimed { released_at } };
                        self.calibration_phase(request, phase, actions);
                    } else { self.cancel_calibration(actions); }
                }
                self.finish_pointer(p, false, actions);
            }
            _ => {}
        }
        true
    }

    fn drag_retires_text(&self, drag: Drag) -> bool {
        drag == Drag::Scroll && self.modal.is_none() && !self.saved.about && self.screen() != Screen::Home
    }
    fn admit_drag(&mut self, p: &Pointer, dx: f32, dy: f32, actions: &mut Vec<Action>) -> Option<Drag> {
        let drag = self.choose_drag(p, dx, dy)?;
        if drag == Drag::Puck { self.puck_release = None; }
        if self.drag_retires_text(drag) { self.end_text(actions); }
        Some(drag)
    }
    fn choose_drag(&self, p: &Pointer, dx: f32, dy: f32) -> Option<Drag> {
        match p.hit.as_ref().map(|h| &h.control) {
            Some(Control::PlayerSeek | Control::RangeSeek | Control::Marker(_)) => return Some(Drag::Timeline),
            Some(Control::Puck) => return Some(Drag::Puck),
            Some(Control::Duration | Control::NotificationWheel) => return None, // column owns DOWN, not slop
            Some(Control::CompressionLevel) => return Some(Drag::Compression),
            Some(Control::Curve(i)) => return Some(Drag::Curve(*i)),
            Some(Control::Fit) => return Some(Drag::Fit),
            _ => {}
        }
        if self.modal.is_some() {
            return (dy.abs() > dx.abs() && self.body_clip.contains(p.start) && self.scroll_max > 0.).then_some(Drag::Scroll);
        }
        if self.saved.about {
            if p.about_panel.is_none() { return None; }
            let scrollable = if dy < 0. { self.saved.about_scroll < self.scroll_max } else { self.saved.about_scroll > 0. };
            if p.about_viewport && scrollable { return Some(Drag::Scroll); }
            return (dy < 0.).then_some(Drag::About);
        }
        if self.screen() == Screen::Home && self.editor.is_none() {
            if dx.abs() > dy.abs() {
                if self.capture_busy() || !self.home_swipe.contains(p.start) ||
                    self.flip.is_some() { return None; }
                return Some(Drag::Flip);
            }
            if self.motion.is_none() && !self.preparing() {
                let ratio = p.start.y / self.viewport.height.max(1.);
                if ratio <= 0.48 && dy > 0. { return Some(Drag::Reveal(Screen::Settings)); }
                if ratio >= 0.52 && dy < 0. { return Some(Drag::Reveal(Screen::Library)); }
            }
            return None;
        }
        if self.screen() == Screen::Onboarding && dx.abs() > dy.abs() && !self.finishing_onboarding() {
            let x = dx * self.rtl_sign();
            if (x < 0. && self.saved.onboarding_page < 2 && self.onboarding_ready()) ||
                (x > 0. && self.saved.onboarding_page > 0) {
                return Some(Drag::Page);
            }
            return None;
        }
        if dx.abs() > dy.abs() { return None; }
        if self.screen() == Screen::Library && self.body_clip.contains(p.start) {
            let edge = (p.start.x - self.body_clip.left) / self.body_clip.width().max(1.);
            if edge <= 0.13 || edge >= 0.87 {
                return (dy > 0.).then_some(Drag::DismissLibrary);
            }
            if self.saved.library_scroll <= 0. && dy > 0. { return Some(Drag::Refresh); }
        }
        if self.body_clip.contains(p.start) && self.screen() != Screen::Home {
            Some(Drag::Scroll)
        } else { None }
    }
    fn drag(&mut self, p: &mut Pointer, point: Point, actions: &mut Vec<Action>) {
        let delta_y = point.y - p.last.y;
        let hit_rect = p.hit.as_ref().map_or(Rect::default(), |h| h.node.bounds);
        match p.drag {
            Some(Drag::About) => {
                p.about_offset = (p.about_offset + delta_y).clamp(-p.about_extent, 0.);
            }
            Some(Drag::Scroll) => { self.scroll(-delta_y); }
            Some(Drag::Refresh) => { self.pull = (point.y - p.start.y).max(0.) * 0.5; }
            Some(Drag::Timeline) => {
                if p.timeline.is_none() {
                    if let Some(Control::Marker(edge)) = p.hit.as_ref().map(|h| &h.control) {
                        if let Some(e) = self.editor.as_mut() { e.selection.edge = if *edge == 0 { Edge::Start } else { Edge::End }; }
                    }
                    self.begin_jog(p, actions);
                }
                let r = p.timeline_rect;
                let t = if let Some((start, e)) = p.boundary_origin.zip(self.editor.as_ref()) {
                    range::unit((start / e.data.duration) as f32 + (point.x - p.start.x) / r.width().max(1.))
                } else { range::unit((point.x - r.left) / r.width().max(1.)) };
                if (point.x - p.last.x).abs() > 0. {
                    self.set_timeline_position(p, t, actions);
                }
            }
            Some(Drag::Puck) => {
                if p.timeline.is_none() { self.begin_jog(p, actions); }
                let r = p.puck_rect;
                let horizontal_travel = (r.width() as f64 * 0.5 - 34.).max(1.);
                let gesture_height = match self.editor.as_ref().map(|e| &e.target) {
                    Some(Timeline::Recording(_)) => 104.,
                    Some(Timeline::Buffer { .. }) => r.height() as f64,
                    None => 120.,
                };
                p.raw_vertical = p.puck_start_vertical + (point.y - p.start.y) as f64 / ((gesture_height * 0.5 - 34.).max(1.) * 2.35);
                p.visual_horizontal = ((point.x - r.center().x) as f64 / horizontal_travel).clamp(-1., 1.);
                self.puck_pull = Point::new(p.visual_horizontal as f32, p.raw_vertical as f32);
            }
            Some(Drag::Duration | Drag::Notification) => {
                if let Some(episode) = self.wheel_episode.as_ref().filter(|e| e.token == p.gesture) {
                    self.wheels[episode.kind.index()].move_to(point.y,self.touch_slop);
                }
            }
            Some(Drag::Compression) => {
                let n = (range::unit((point.x - hit_rect.left) / hit_rect.width().max(1.)) * 8.).round() as u8;
                if let Some(audio) = self.audio_mut() { audio.compression = n; self.edited(); }
            }
            Some(Drag::Curve(i)) => {
                let rect = p.timeline_rect;
                if let Some(audio) = self.audio_mut() {
                    let len = audio.curve.len();
                    if i < len {
                        let min = if i == 0 { 20 } else { audio.curve[i - 1].hz + 1 };
                        let max = audio.curve.get(i + 1).map_or(20_000, |pt| pt.hz.saturating_sub(1));
                        let pt = &mut audio.curve[i];
                        if i > 0 && i + 1 < len && min <= max {
                            pt.hz = (20. * 1000_f32.powf(range::unit((point.x - rect.left) / rect.width().max(1.)))).round() as u32;
                            pt.hz = pt.hz.clamp(min, max);
                        }
                        pt.dbfs = (-96. * range::unit((point.y - rect.top) / rect.height().max(1.))).round() as i32;
                        self.edited();
                    }
                }
            }
            Some(Drag::Fit) => if let Some((_, audio)) = self.audio_configuration() { self.set_clearance(audio.clearance_db + (point.x - p.last.x) * 0.15, actions); },
            _ => {}
        }
    }
    fn begin_jog(&mut self, p: &mut Pointer, actions: &mut Vec<Action>) {
        let data = if let Some(e) = self.editor.as_ref() {
            Some((e.target.clone(), e.selection, e.at(), false))
        } else {
            self.expanded.as_ref().zip(self.playback.as_ref())
                .filter(|(id, play)| **id == play.target && play.prepared)
                .map(|(id, play)| (Timeline::Recording(id.clone()), Selection { start: 0., end: play.duration, edge: Edge::Start }, play.position, true))
        };
        if let Some((target, selection, at, ordinary)) = data.filter(|(target,_,_,_)| self.resumed && self.focused_host &&
            match target { Timeline::Recording(id) => self.recording_actionable(id), Timeline::Buffer { .. } => self.export_admission.is_none() }) {
            p.ordinary = ordinary;
            p.timeline = Some(target.clone());
            p.projected_selection = Some(selection);
            p.last_state_commit = self.now;
            p.last_jog = if p.drag == Some(Drag::Puck) { self.now } else { p.sample_time };
            p.last_jog_position = at;
            actions.push(Action::Preview { target, selection, phase: PreviewPhase::Begin { gesture: p.gesture, ordinary, shuttle: p.drag == Some(Drag::Puck) } });
        }
    }
    fn set_timeline_position(&mut self, p: &mut Pointer, t: f32, actions: &mut Vec<Action>) {
        let Some(target) = p.timeline.clone() else { return; };
        let data = if let Some(e) = self.editor.as_mut().filter(|e| e.target == target) {
            let at = e.at_fraction(t);
            Some((e.selection, at))
        } else {
            self.playback.as_ref().filter(|play| target == Timeline::Recording(play.target.clone()))
                .map(|play| (Selection { start: 0., end: play.duration, edge: Edge::Start }, t as f64 * play.duration))
        };
        if let Some((selection, at)) = data {
            let elapsed = p.sample_time.saturating_sub(p.last_jog).max(1) as f64 / 1000.;
            let rate = (at - p.last_jog_position) / elapsed;
            p.last_jog = if p.drag == Some(Drag::Puck) { self.now } else { p.sample_time };
            p.last_jog_position = at;
            p.projected_selection = Some(selection);
            actions.push(Action::Preview { target, selection, phase: PreviewPhase::Jog {
                gesture: p.gesture, position: at, source_seconds_per_second: rate,
            } });
        }
    }
    fn jog(&mut self, p: &mut Pointer, actions: &mut Vec<Action>) {
        let Some(target) = p.timeline.clone() else { return; };
        if !self.resumed || !self.focused_host { return; }
        let Some(last) = p.frame_jog.replace(self.now) else { p.last_state_commit = self.now; return; };
        let elapsed = self.now.saturating_sub(last);
        if elapsed == 0 { return; }
        let dt = elapsed.min(50);
        let total = if p.ordinary {
            if self.editor.is_some() || !matches!(&target, Timeline::Recording(id) if self.expanded.as_ref() == Some(id)) { return; }
            let Some(selection) = p.projected_selection else { return; };
            selection.end
        } else {
            let Some(editor) = self.editor.as_ref().filter(|e| e.target == target) else { return; };
            editor.data.duration
        };
        if !total.is_finite() || total <= 0. { return; }
        let y = constrained_y(p.raw_vertical, p.visual_horizontal);
        let rate = timeline_rate((p.visual_horizontal / 0.62).clamp(-1., 1.), y) * total;
        let desired = (p.last_jog_position + rate * (dt as f64 / 1000.)).clamp(0., total);
        let (selection, position) = if let Some(editor) = self.editor.as_mut().filter(|e| e.target == target) {
            let moved = range::move_selection(p.projected_selection.unwrap_or(editor.selection), editor.data.minimum_gap, total, desired);
            let at = match moved.edge { Edge::Start => moved.start, Edge::End => moved.end };
            if self.now.saturating_sub(p.last_state_commit) >= FINE_COMMIT_MS {
                editor.selection = moved;
                p.last_state_commit = self.now;
            }
            (moved, at)
        } else { (Selection { start: 0., end: total, edge: Edge::Start }, desired) };
        p.last_jog_position = position;
        p.projected_selection = Some(selection);
        actions.push(Action::Preview { target, selection, phase: PreviewPhase::Jog {
            gesture: p.gesture, position, source_seconds_per_second: rate * dt as f64 / elapsed as f64,
        } });
    }

    fn finish_pointer(&mut self, p: Pointer, cancelled: bool, actions: &mut Vec<Action>) {
        self.pressed = None;
        if cancelled && self.wheel_episode.as_ref().is_some_and(|e| e.token == p.gesture) {
            let kind = self.wheel_episode.as_ref().map(|e| e.kind);
            if let Some(kind) = kind {
                if self.wheels[kind.index()].cancel_touch() { self.wheel_episode = None; self.sync_wheels(); }
            }
        }
        if cancelled && p.calibration.is_some() && p.calibration == self.calibration { self.cancel_calibration(actions); }
        if let (Some(target), Some(projected)) = (p.timeline.as_ref(), p.projected_selection) {
            let ordinary = p.ordinary && matches!(target, Timeline::Recording(id) if self.editor.is_none() && self.expanded.as_ref() == Some(id));
            let editor = self.editor.as_mut().filter(|e| &e.target == target);
            let cancelled = cancelled || !(ordinary || editor.is_some()) || !self.resumed || !self.focused_host;
            let selection = match editor {
                Some(e) => { if !cancelled && p.drag == Some(Drag::Puck) { e.selection = projected; } e.selection },
                None => projected,
            };
            actions.push(Action::Preview { target: target.clone(), selection, phase: PreviewPhase::End {
                gesture: p.gesture, position: p.last_jog_position, cancelled,
            } });
        }
        match p.drag {
            Some(Drag::About) => {
                let delta = -p.about_offset;
                let height = p.about_extent;
                let commit = !cancelled && (delta >= (height * 0.20).min(56.) || (delta > 0. && p.velocity.get().y <= -720.));
                self.about_drag_offset = p.about_offset;
                self.about_drag_return = (!commit).then_some(self.now);
                if commit { self.animate_back(Transition::About, self.about_close_progress(), 1., true); }
            }
            Some(Drag::Flip) => {
                let p = self.flip_progress(p.start, p.last);
                let commit = !cancelled && p >= 0.16;
                if commit { self.logical_selection = self.saved.buffer.other(); self.saved.buffer_selected = true; }
                self.animate_flip(p, if commit { 1. } else { 0. });
            }
            Some(Drag::Reveal(panel)) => {
                let sign = if panel == Screen::Settings { 1. } else { -1. };
                let p = range::unit((p.last.y - p.start.y) * sign / self.viewport.height.max(1.));
                if !cancelled && p >= 0.12 { self.navigate(panel, actions, true); self.animate(Transition::Panel(panel), p, 1., false); }
                else { self.animate(Transition::Panel(panel), p, 0., false); }
            }
            Some(Drag::DismissLibrary) => {
                let commit = !cancelled && p.last.y - p.start.y >= 64.;
                let p = range::unit((p.last.y - p.start.y) / self.viewport.height.max(1.));
                let target = self.capture_back_target(true);
                self.animate_back_target(Transition::Panel(Screen::Library), p, if commit { 1. } else { 0. }, commit, target, false);
            }
            Some(Drag::Refresh) => {
                if !cancelled && self.pull >= 52. { self.refresh(true, actions); }
                self.pull = 0.;
            }
            Some(Drag::Page) => {
                let dx = (p.last.x - p.start.x) * self.rtl_sign();
                let dir = if dx < 0. { 1 } else { -1 };
                let progress = range::unit(dx.abs() / self.viewport.width.max(1.));
                let target = self.saved.onboarding_page as i8 + dir;
                let commit = !cancelled && progress >= 0.16 && (0..=2).contains(&target);
                self.animate(Transition::Page(dir), progress, if commit { 1. } else { 0. }, false);
            }
            Some(Drag::Puck) => { self.puck_release = Some((self.puck_pull, self.now)); }
            _ => {}
        }
    }
    fn cancel_pointer(&mut self, actions: &mut Vec<Action>) {
        self.pointer_wait_all_up = false;
        if let Some(p) = self.pointer.take() { self.finish_pointer(p, true, actions); }
        self.pressed = None;
    }

    fn scroll_input(&mut self, point: Option<Point>, delta: f32, actions: &mut Vec<Action>) -> bool {
        if !delta.is_finite() || delta == 0. { return false; }
        // Competing pointer scroll must not scroll the Settings parent under a
        // retained wheel touch, even if a newly disabled binding has repainted.
        if point.is_some() && self.pointer.as_ref().is_some_and(|p| matches!(p.drag,Some(Drag::Duration | Drag::Notification))) { return true; }
        if !self.semantics_current() { return false; }
        let wheel = if let Some(point) = point {
            self.hits.iter().rev().find(|h| h.node.bounds.contains(point) && matches!(h.control, Control::Duration | Control::NotificationWheel) && self.live_hit(h.node.id).is_some())
        } else { self.focus.and_then(|id| self.live_hit(id)).filter(|h| matches!(h.control, Control::Duration | Control::NotificationWheel)) }.cloned();
        if let Some(h) = wheel {
            if let Some(point) = point {
                let Some(kind) = WheelKind::of(&h.control) else { return false; };
                let Some(column) = crate::wheel::column_at(self.wheel_rects[kind.index()],point.x) else {
                    return self.body_clip.contains(point) && self.scroll(delta);
                };
                if self.pointer.is_some() { return true; }
                if !self.wheel_ready(kind) { return false; }
                let token = new_request();
                if !self.begin_wheel(kind,token,actions) { return false; }
                if let Some(settled) = self.wheels[kind.index()].step(column,delta,self.now,self.appearance.animator_scale) {
                    self.settle_wheel(token,settled);
                }
                return true;
            }
            return self.step_wheel(&h.control,f64::from(delta.signum()),actions);
        }
        if point.is_some_and(|p| !self.body_clip.contains(p)) { return false; }
        self.scroll(delta)
    }
    fn key_press_current(&self, press: &KeyPress) -> bool {
        self.focused_host && self.focus == Some(press.hit.node.id) && match &press.hit.control {
            Control::Recording(id) | Control::Leading(id) => self.recording_actionable(id),
            _ => true,
        } && self.live_hit(press.hit.node.id).is_some_and(|hit|
            hit.control == press.hit.control && hit.node.actions.contains(&SemanticAction::Activate) &&
            hit.node.actions.contains(&SemanticAction::LongPress) == press.hit.node.actions.contains(&SemanticAction::LongPress))
    }
    fn key_long_due(&self, press: &KeyPress, now: Millis) -> bool {
        !press.long_done && now >= press.deadline && press.hit.node.actions.contains(&SemanticAction::LongPress) &&
            self.key_press_current(press)
    }
    fn retire_key_presses(&mut self) {
        if self.key_presses.is_empty() { return; }
        let mut presses = std::mem::take(&mut self.key_presses);
        presses.retain(|_, press| self.key_press_current(press));
        self.key_presses = presses;
    }
    pub(crate) fn is_pressed(&self, id: NodeId) -> bool {
        self.pressed == Some(id) || self.focus == Some(id) && self.key_presses.values().any(|p| p.hit.node.id == id)
    }
    fn key_event(&mut self, physical: u64, key: Key, down: bool, cancelled: bool, repeat: bool, actions: &mut Vec<Action>) -> bool {
        if !matches!(key, Key::Enter | Key::Space) { return down && !cancelled && self.key(key, false, actions); }
        if cancelled {
            let owned = self.key_presses.get(&physical).is_some_and(|p| p.key == key);
            if owned { self.key_presses.remove(&physical); }
            return owned;
        }
        if down {
            if let Some(press) = self.key_presses.get(&physical) { return press.key == key; }
            if repeat || !self.focused_host { return false; }
            let Some(hit) = self.focus.and_then(|id| self.live_hit(id)).cloned().filter(|h| h.node.actions.contains(&SemanticAction::Activate)) else { return false; };
            self.key_presses.insert(physical, KeyPress { key, hit, deadline: self.now.saturating_add(self.long_press_timeout), long_done: false });
            return true;
        }
        if !self.key_presses.get(&physical).is_some_and(|p| p.key == key) { return false; }
        let Some(press) = self.key_presses.remove(&physical) else { return false; };
        if !press.long_done && self.key_press_current(&press) { self.invoke(&press.hit, false, press.hit.node.bounds.center(), actions); }
        true
    }
    fn key(&mut self, key: Key, shift: bool, actions: &mut Vec<Action>) -> bool {
        if !self.semantics_current() { return false; }
        if matches!(key,Key::Up | Key::Down | Key::Left | Key::Right) {
            if let Some(control) = self.focus.and_then(|id| self.live_hit(id)).map(|h| h.control.clone()).filter(|c| WheelKind::of(c).is_some()) {
                return self.step_wheel(&control,if matches!(key,Key::Up | Key::Right) {1.} else {-1.},actions);
            }
        }
        match key {
            Key::Back | Key::Escape => return self.back(actions, false),
            Key::Enter | Key::Space => {
                if let Some(hit) = self.focus.and_then(|id| self.live_hit(id)).cloned() {
                    self.invoke(&hit, false, hit.node.bounds.center(), actions); return true;
                }
            }
            Key::PageUp | Key::PageDown | Key::Home | Key::End => {
                let page = self.body_clip.height().max(48.) * 0.9;
                let delta = match key { Key::PageUp => -page, Key::PageDown => page, Key::Home => -f32::MAX, _ => f32::MAX };
                return self.scroll(delta);
            }
            Key::Tab | Key::Left | Key::Right | Key::Up | Key::Down => {
                let focusable = |h: &&Hit| h.node.enabled && (h.node.actions.contains(&SemanticAction::Activate) ||
                    WheelKind::of(&h.control).is_some() && h.node.actions.contains(&SemanticAction::Focus));
                let current = self.focus.and_then(|id| self.hits.iter().find(|h| h.node.id == id));
                let next = if key == Key::Tab {
                    let candidates: Vec<_> = self.hits.iter().filter(focusable).collect();
                    let index = candidates.iter().position(|h| Some(h.node.id) == self.focus);
                    let n = candidates.len();
                    if n == 0 { None } else { Some(candidates[index.map_or(if shift { n-1 } else { 0 },
                        |i| if shift { (i + n - 1) % n } else { (i + 1) % n })]) }
                } else if let Some(current) = current {
                    let a = current.node.bounds.center();
                    self.hits.iter().filter(focusable).filter(|h| h.node.id != current.node.id).filter_map(|h| {
                        let b = h.node.bounds.center();
                        let (along, across) = match key {
                            Key::Left => (a.x - b.x, a.y - b.y), Key::Right => (b.x - a.x, a.y - b.y),
                            Key::Up => (a.y - b.y, a.x - b.x), _ => (b.y - a.y, a.x - b.x),
                        };
                        (along > 0.).then_some((along + across.abs() * 2., h))
                    }).min_by(|a, b| a.0.total_cmp(&b.0)).map(|(_, h)| h)
                } else { self.hits.iter().find(focusable) };
                if let Some(next) = next.cloned() {
                    self.focus = Some(next.node.id);
                    if let Control::Edit(field) = next.control { self.begin_text(field, next.node.bounds, actions); }
                    else if key == Key::Tab { self.end_text(actions); }
                    return true;
                }
                if matches!(key, Key::Up | Key::Down) { return self.scroll(if key == Key::Up { -48. } else { 48. }); }
            }
        }
        false
    }
    fn semantic(&mut self, id: NodeId, action: SemanticAction, text: Option<String>, actions: &mut Vec<Action>) -> bool {
        let Some(hit) = self.live_hit(id).cloned() else { return false; };
        if !hit.node.actions.contains(&action) { return false; }
        match action {
            SemanticAction::Focus => self.focus = Some(id),
            SemanticAction::ClearFocus => if self.focus == Some(id) { self.focus = None; },
            SemanticAction::Activate | SemanticAction::LongPress => self.invoke(&hit, action == SemanticAction::LongPress, hit.node.bounds.center(), actions),
            SemanticAction::ScrollForward | SemanticAction::ScrollBackward => {
                if hit.control != Control::Scroll || self.semantic_scroll(id).is_none() { return false; }
                let step = self.body_clip.height().max(48.) * 0.85;
                return self.scroll(if action == SemanticAction::ScrollForward { step } else { -step });
            }
            SemanticAction::Increment | SemanticAction::Decrement => {
                if WheelKind::of(&hit.control).is_some() {
                    return self.step_wheel(&hit.control,if action == SemanticAction::Increment {1.} else {-1.},actions);
                }
                let Some(range) = self.range_for(&hit.control) else { return false; };
                let value = f64::from(range.current) + if action == SemanticAction::Increment { 1. } else { -1. };
                return self.set_control_value(&hit.control, value, actions);
            }
            SemanticAction::SetProgress => return false,
            SemanticAction::SetText => {
                if let (Control::Edit(field), Some(text)) = (hit.control, text) {
                    if self.text_value(field).is_none() { return false; }
                    if self.text.as_ref().is_some_and(|e| e.field != field) { self.end_text(actions); }
                    self.set_text(field, text);
                }
                else { return false; }
            }
        }
        true
    }
    fn set_control_value(&mut self, control: &Control, value: f64, actions: &mut Vec<Action>) -> bool {
        if !value.is_finite() { return false; }
        if let Some(kind) = WheelKind::of(control) {
            if self.wheel_pending() || self.pointer.as_ref().is_some_and(|p| p.timeline.is_some() || p.boundary_origin.is_some()) { return false; }
            let Some(binding) = self.wheel_binding(kind).filter(|b| b.ready) else { return false; };
            match kind {
                WheelKind::Duration => {
                    self.stop_editor_preview(actions);
                    if let Some(editor) = &mut self.editor { editor.set_duration(value); }
                }
                WheelKind::Notification => if let Some(draft) = &mut self.saved.settings {
                    let seconds = value.round().clamp(1.,binding.maximum) as u32;
                    if draft.value.quick_save_seconds != seconds { draft.value.quick_save_seconds = seconds; self.edited(); }
                },
            }
            return true;
        }
        let Some(bounds) = self.range_for(control) else { return false; };
        let value = value.clamp(f64::from(bounds.min), f64::from(bounds.max));
        match control {
            Control::Marker(edge) => if let Some(e) = self.editor.as_mut() {
                e.selection.edge = if *edge == 0 { Edge::Start } else { Edge::End }; e.move_to(value);
            },
            Control::RangeSeek => if let Some(e) = self.editor.as_mut() { e.move_to(value); },
            Control::PlayerSeek => if let Some(p) = &self.playback { actions.push(Action::Seek { target: p.target.clone(), seconds: value }); },
            Control::CompressionLevel => if let Some(a) = self.audio_mut() { a.compression = value.round() as u8; self.edited(); },
            Control::Curve(i) => if let Some(a) = self.audio_mut() { if let Some(p) = a.curve.get_mut(*i) { p.dbfs = value.round() as i32; self.edited(); } },
            Control::Fit => self.set_clearance(value as f32, actions),
            _ => return false,
        }
        true
    }
    fn step_wheel(&mut self, control: &Control, change: f64, actions: &mut Vec<Action>) -> bool {
        let Some(binding) = WheelKind::of(control).and_then(|kind| self.wheel_binding(kind)) else { return false; };
        self.set_control_value(control,binding.current+change,actions)
    }
    fn adjust(&mut self, control: &Control, change: f64, actions: &mut Vec<Action>) {
        if let Some(range) = self.range_for(control) {
            self.set_control_value(control, f64::from(range.current) + change, actions);
        }
    }

    fn invoke(&mut self, hit: &Hit, long: bool, at: Point, actions: &mut Vec<Action>) {
        let Some(hit) = self.live_hit(hit.node.id).cloned() else { return; };
        if self.wheel_blocks(&hit.control) { return; }
        if !hit.node.actions.contains(&if long { SemanticAction::LongPress } else { SemanticAction::Activate }) { return; }
        if self.screen() == Screen::Library { self.cancel_playing_restore(); }
        use Control::*;
        match &hit.control {
            Back => if self.screen() == Screen::Settings && self.modal.is_none() && !self.saved.about &&
                self.dirty() && self.settings_ready() && !self.calibrating() {
                self.undo_settings(actions);
            } else { self.back(actions, false); },
            Done => self.submit_settings(false, actions),
            About => {
                if !self.saved.about { self.saved.about_scroll = 0.; }
                self.saved.about = true;
                self.about_link_failed = false; self.about_repository = None; self.about_drag_offset = 0.; self.about_drag_return = None;
                self.focus = None;
                self.animate(Transition::About, 0., 1., false);
            }
            Repository if self.saved.about && self.about_repository.is_none() => {
                let request = new_request(); self.about_repository = Some(request);
                actions.push(Action::OpenRepository(request));
            }
            Settings => self.navigate(Screen::Settings, actions, false),
            Incidents => self.navigate(Screen::Incidents, actions, false),
            Library if self.capture.save.is_none() && !self.export_starting() => self.navigate(Screen::Library, actions, false),
            Permission(p) => {
                if *p == crate::Permission::Overlay && self.screen() == Screen::Settings && self.auto_start_waiting.is_some() {
                    self.auto_start_waiting = None;
                }
                actions.push(Action::RequestPermission(*p))
            }
            Permissions => actions.push(Action::RequestPermissions),
            Restart(review) => { self.permissions.restart_offer = false; actions.push(Action::RestartOffer { review: *review }); }
            Buffer(slot) if *slot != self.saved.buffer && !self.capture_busy() &&
                self.flip.is_none() && !self.pointer.as_ref().is_some_and(|p| p.drag == Some(Drag::Flip)) => {
                self.logical_selection = *slot;
                self.saved.buffer_selected = true;
                self.animate_flip(0., 1.);
            }
            Capture(slot) if self.capture_ready() && !self.capture.buffers[slot.index()].enabled => {
                self.saved.settings_target = Some(*slot);
                self.navigate(Screen::Settings, actions, false);
            }
            Capture(slot) if self.can_capture(*slot) => {
                let request = self.work(Work::Capture);
                self.capture_pending = Some(request);
                actions.push(Action::ToggleCapture { request, buffer: *slot, connection: self.capture.connection,
                    command_generation: self.capture.command_generation });
            }
            Clear(slot) if self.capture_history_ready(*slot) && self.capture.recording != Some(*slot) => { self.modal = Some(Modal::Clear(*slot)); self.focus = None; }
            Full(slot) | Range(slot) if self.capture_history_ready(*slot) => {
                let id = new_request();
                self.preparing_range = Some((id, *slot, matches!(&hit.control, Full(_))));
                actions.push(Action::PrepareTimeline { request: id, buffer: *slot });
            }
            CancelExport(request) => actions.push(Action::CancelExport(*request)),
            CancelClear(request) => actions.push(Action::CancelClear(*request)),
            CancelPreparation(request) if self.preparation_request() == Some(*request) => { self.preparing_range = None; }
            Confirm => self.confirm(actions),
            Dismiss | CloseSheet => self.dismiss(actions),
            Popup(action) => self.popup(*action, actions),
            Choice(choice) if self.settings_ready() => { self.end_text(actions); self.modal_scroll = 0.; self.modal = Some(Modal::Choices(*choice, hit.node.bounds)); }
            Pick(value) if self.settings_ready() => { if self.pick(*value, actions) { self.modal = None; } }
            Edit(field) => self.begin_text(*field, hit.node.bounds, actions),
            ChooseDirectory if self.settings_ready() && self.directory_request.is_none() => {
                self.end_text(actions);
                let id = new_request();
                self.directory_request = Some(id);
                actions.push(Action::ChooseDirectory(id));
            }
            DefaultDirectory if self.settings_ready() => { self.directory_request = None; if let Some(d) = self.saved.settings.as_mut() {
                d.value.directory = None;
                if let Some(data) = self.settings.as_mut() { data.directory_label.clear(); data.can_move = false; }
                self.edited();
                actions.push(Action::InspectDirectory(None));
            } },
            MoveExisting => self.submit_settings(true, actions),
            Notification if self.settings_ready() => if let Some(d) = self.saved.settings.as_mut() {
                d.value.quick_save = !d.value.quick_save; self.edited();
            },
            NotificationWheel => {}, // physical columns own DOWN; keyboard/AX changes are discrete range actions
            AutoStart if self.settings_ready() => {
                if let Some(d) = self.saved.settings.as_mut() {
                    if !d.value.auto_start && self.permissions.overlay == Access::Needed {
                        let request = new_request();
                        self.auto_start_waiting = Some(request);
                        actions.push(Action::ReviewAutoStart(request));
                    } else { d.value.auto_start = !d.value.auto_start; self.edited(); }
                }
            }
            Compression => {
                let allowed = self.settings.as_ref().is_some_and(|d| d.can_compress) && self.screen() == Screen::Settings ||
                    self.onboarding.as_ref().is_some_and(|d| d.can_compress) && self.screen() == Screen::Onboarding;
                if let Some(a) = self.audio_mut() {
                    if a.output == Output::Flac { a.output = Output::Wav; self.edited(); }
                    else if allowed { a.output = Output::Flac; self.edited(); }
                }
            }
            CompressionLevel => {
                let fraction = range::unit((at.x - hit.node.bounds.left) / hit.node.bounds.width().max(1.));
                if let Some(a) = self.audio_mut() {
                    a.compression = (fraction * 8.).round() as u8;
                    self.edited();
                }
            }
            Silence => if let Some(a) = self.audio_mut() { a.skip_silence = !a.skip_silence; self.edited(); },
            Fit => self.set_clearance(6., actions),
            Calibrate => {
                if self.calibrating() { self.cancel_calibration(actions); }
                else { self.start_calibration(CalibrationPhase::Timed, actions); }
            }
            RetryTiles if self.settings_ready() => actions.push(Action::RetryTiles),
            TileNew if self.settings_ready() && self.settings.as_ref().is_some_and(|s| s.tile_capacity) => {
                self.modal = Some(Modal::Tile(None, TileDraft { buffer: crate::Buffer::Looping, amount: "2".into(), unit: crate::TileUnit::Minutes }));
            }
            TileAdd(id) if self.settings_ready() && self.tile(id.slot).is_some_and(|t| &t.id == id) => actions.push(Action::AddTile(id.clone())),
            TileDelete(id) if self.settings_ready() && self.tile(id.slot).is_some_and(|t| &t.id == id) => { self.modal = Some(Modal::TileDelete(id.clone())); },
            TileBuffer(slot) if !self.tile_saving() => if let Some(Modal::Tile(_, draft)) = &mut self.modal { draft.buffer = *slot; },
            TileUnit(index) if !self.tile_saving() => if let Some(Modal::Tile(_, draft)) = &mut self.modal {
                draft.unit = match index { 0 => crate::TileUnit::Seconds, 1 => crate::TileUnit::Minutes, _ => crate::TileUnit::Hours };
            },
            Refresh => self.refresh(true, actions),
            RetrySaves => actions.push(Action::RetrySaves),
            SelectAll if self.screen() == Screen::Incidents => {
                if !self.incidents_ready() || self.modal.is_some() || self.incidents.rows.is_empty() { return; }
                if !self.incident_selecting { self.incident_selecting = true; }
                else if self.incident_selection.len() == self.incidents.rows.len() { self.incident_selection.clear(); }
                else { self.incident_selection.extend(self.incidents.rows.iter().map(|r| r.id.clone())); }
            }
            SelectAll => {
                let all: BTreeSet<_> = self.library.rows.iter().filter(|r| self.row_actionable(r)).map(|r| r.id.clone()).collect();
                if self.selected == all { self.selected.clear(); } else { self.selected = all; }
            }
            ShareSelected => {
                if let Some(rows) = self.selected_rows() { actions.push(Action::Share(rows)); }
            }
            DeleteSelected if self.screen() == Screen::Incidents => {
                if self.incidents_ready() && self.incident_selecting && self.modal.is_none() {
                    let targets: Vec<_> = self.incidents.rows.iter().filter(|r| self.incident_selection.contains(&r.id)).map(|r| r.target.clone()).collect();
                    if targets.is_empty() { return; }
                    self.delete_incidents(targets, actions); self.incident_selection.clear(); self.incident_selecting = false;
                }
            }
            DeleteSelected => if let Some(rows) = self.selected_rows() { self.delete_recordings(rows, actions); },
            UndoDelete(id) if self.library.undo.as_ref().is_some_and(|u| u.id == *id) => actions.push(Action::UndoDelete(*id)),
            Recording(id) | Leading(id) => {
                if !self.library.rows.iter().any(|r| r.id == *id && self.row_actionable(r)) { return; }
                if !self.selected.is_empty() || (long && matches!(&hit.control, Leading(_))) {
                    self.collapse(actions);
                    if !self.selected.remove(id) { self.selected.insert(id.clone()); }
                } else if long {
                    self.modal = Some(Modal::RecordingMenu(id.clone(), at));
                } else if self.expanded.as_ref() == Some(id) { self.collapse(actions); }
                else { self.expand(id.clone(), true, actions); }
            }
            External(id) if self.recording_actionable(id) => actions.push(Action::OpenExternal(id.clone())),
            Play | Puck => {
                if !(self.resumed && self.focused_host) || self.trim_save.is_some() { return; }
                if let Some(e) = &self.editor {
                    actions.push(Action::Preview { target: e.target.clone(), selection: e.selection, phase: PreviewPhase::Toggle });
                } else if let Some(id) = self.expanded.clone() { actions.push(Action::TogglePlayback(id)); }
            }
            PlayerSeek => {
                let f = range::unit((at.x - self.timeline_rect.left) / self.timeline_rect.width().max(1.));
                if let Some(p) = self.playback.as_ref().filter(|p| p.prepared && self.expanded.as_ref() == Some(&p.target)) {
                    actions.push(Action::Seek { target: p.target.clone(), seconds: f as f64 * p.duration });
                }
            }
            RangeSeek => if let Some(e) = self.editor.as_mut() {
                let f = range::unit((at.x - self.timeline_rect.left) / self.timeline_rect.width().max(1.));
                e.at_fraction(f);
            },
            Marker(edge) => if let Some(e) = self.editor.as_mut() {
                e.selection.edge = if *edge == 0 { Edge::Start } else { Edge::End };
                if self.resumed && self.focused_host {
                    actions.push(Action::Preview { target: e.target.clone(), selection: e.selection, phase: PreviewPhase::Audition });
                }
            },
            Duration => {},
            Export if self.capture.ready && self.editor.is_some() => self.submit_export(false, actions),
            TrimSave if self.trim_save.is_none() => {
                if let Some(e) = self.editor.as_ref() {
                    if let Timeline::Recording(target) = &e.target {
                        let (target, selection) = (target.clone(), e.selection);
                        if selection.end > selection.start && self.library.rows.iter().any(|r| r.id == target && self.row_actionable(r)) {
                            self.stop_editor_preview(actions);
                            let request = self.work(Work::Trim);
                            self.trim_save = Some(request);
                            actions.push(Action::Trim { request, target, selection });
                        }
                    }
                }
            }
            TrimCancel if self.trim_save.is_none() => {
                self.stop_editor_preview(actions);
                self.animate_back(Transition::ChildBack, 0., 1., true);
            }
            Incident(id) if self.screen() == Screen::Incidents && self.modal.is_none() => {
                let Some(row) = self.incidents.rows.iter().find(|r| r.id == *id).cloned() else { return; };
                if self.incident_selecting {
                    if !self.incidents_ready() || long { return; }
                    if !self.incident_selection.remove(id) { self.incident_selection.insert(id.clone()); }
                } else if long || !self.incidents_ready() {
                    self.modal = Some(Modal::IncidentMenu { id: id.clone(), target: row.target, copy_text: row.copy_text, anchor: at, ticket: new_request() });
                } else {
                    let request = self.work(Work::Incident);
                    actions.push(Action::MarkIncident { request, target: row.target });
                }
            }
            Topic(day, topic) if long && self.screen() == Screen::Incidents && self.modal.is_none() && self.incidents_ready() => {
                let ids: Vec<_> = self.incidents.rows.iter().filter(|r| r.day_epoch == *day && r.topic_key == *topic).map(|r| r.id.clone()).collect();
                if !ids.is_empty() { self.incident_selecting = true; self.incident_selection.extend(ids); }
            }
            ClearIncidents if self.screen() == Screen::Incidents && self.modal.is_none() && self.incidents_ready() => {
                let targets: Vec<_> = self.incidents.rows.iter().map(|r| r.target.clone()).collect();
                if !targets.is_empty() { self.modal = Some(Modal::DeleteIncidents { targets, ticket: new_request() }); }
            }
            Next => self.next_page(actions),
            Prev if self.saved.onboarding_page > 0 && !self.finishing_onboarding() => self.animate(Transition::Page(-1), 0., 1., false),
            Page(n) if *n == self.saved.onboarding_page + 1 => self.next_page(actions),
            Page(n) if *n + 1 == self.saved.onboarding_page && !self.finishing_onboarding() => self.animate(Transition::Page(-1), 0., 1., false),
            OnboardBuffer(slot) if self.onboarding_ready() => if let Some(d) = self.saved.onboarding.as_mut() {
                d.enabled[slot.index()] = !d.enabled[slot.index()];
            },
            _ => {}
        }
    }
    fn next_page(&mut self, actions: &mut Vec<Action>) {
        if !self.onboarding_ready() { return; }
        if self.saved.onboarding_page < 2 {
            self.animate(Transition::Page(1), 0., 1., false);
        } else if let Some(draft) = self.saved.onboarding.clone() {
            if !draft.enabled.iter().any(|e| *e) {
                self.report("Keep at least one buffer on.".into(), actions);
                return;
            }
            self.cancel_calibration(actions);
            let request = new_request();
            self.onboarding_finish = Some(request);
            actions.push(Action::FinishOnboarding { request, draft });
        }
    }
    pub(crate) fn selected_batch_ready(&self) -> bool {
        !self.selected.is_empty() && self.selected.iter().all(|id| self.recording_actionable(id))
    }
    pub(crate) fn recording_delete_ready(&self) -> bool {
        self.accepts_library_updates() && !self.work.values().any(|w| matches!(w, Work::Delete))
    }
    fn selected_rows(&self) -> Option<Vec<RecordingId>> {
        self.selected_batch_ready().then(|| self.library.visible_rows().filter(|r| self.selected.contains(&r.id)).map(|r| r.id.clone()).collect())
    }
    fn delete_recordings(&mut self, targets: Vec<RecordingId>, actions: &mut Vec<Action>) {
        if targets.is_empty() || !self.recording_delete_ready() || !targets.iter().all(|id| self.recording_actionable(id)) { return; }
        if self.expanded.as_ref().is_some_and(|id| targets.contains(id)) { self.collapse(actions); }
        self.selected.clear();
        self.modal = None;
        let request = self.work(Work::Delete);
        actions.push(Action::DeleteRecordings { request, targets });
    }
    fn delete_incidents(&mut self, targets: Vec<IncidentTarget>, actions: &mut Vec<Action>) {
        if !self.incidents_ready() || targets.is_empty() { return; }
        self.modal = None;
        let request = self.work(Work::Incident);
        actions.push(Action::DeleteIncidents { request, targets });
    }
    fn popup(&mut self, action: PopupAction, actions: &mut Vec<Action>) {
        match self.modal.take() {
            Some(Modal::RecordingMenu(id, _)) => {
                if let Some(row) = self.library.rows.iter().find(|r| r.id == id && self.row_actionable(r)) {
                    match action {
                        PopupAction::Rename => {
                            let name = row.name.clone();
                            self.collapse(actions);
                            self.modal = Some(Modal::Rename(id, name));
                        }
                        PopupAction::Info => { self.collapse(actions); self.modal = Some(Modal::Info(id)); }
                        PopupAction::Trim => self.start_trim(id, actions),
                        PopupAction::Share => actions.push(Action::Share(vec![id])),
                        PopupAction::Select => { self.collapse(actions); self.selected.insert(id); }
                        PopupAction::Delete => self.delete_recordings(vec![id], actions),
                        PopupAction::Copy => {}
                    }
                }
            }
            Some(modal @ Modal::IncidentMenu { .. }) => {
                if let Modal::IncidentMenu { id, target, copy_text, .. } = &modal {
                    match action {
                        PopupAction::Copy => actions.push(Action::Copy { label: "Reverb incident".into(), text: copy_text.clone() }),
                        PopupAction::Delete if self.incidents_ready() && self.incidents.rows.iter().any(|r| &r.id == id && r.target.reference_matches(target.as_ref())) => self.delete_incidents(vec![target.clone()], actions),
                        _ => self.modal = Some(modal),
                    }
                }
            }
            other => self.modal = other,
        }
    }
    fn dismiss(&mut self, actions: &mut Vec<Action>) {
        if self.rename_save.is_some() || self.tile_save.is_some() { return; }
        self.end_text(actions);
        if matches!(self.modal, Some(Modal::ExportLimit { .. })) && self.editor.as_ref().is_some_and(|e| e.full) {
            self.retire_buffer_editor(actions);
        }
        self.modal = None;
    }
    fn confirm(&mut self, actions: &mut Vec<Action>) {
        if self.wheel_pending() { return; }
        use Modal::*;
        match self.modal.clone() {
            Some(Clear(buffer)) if self.capture_ready() && self.capture.recording != Some(buffer) => {
                self.modal = None;
                let request = self.work(Work::Clear);
                actions.push(Action::Clear { request, buffer });
            }
            Some(ExportLimit { .. }) if self.capture.ready => self.submit_export(true, actions),
            Some(Rename(target, name)) if self.rename_save.is_none() => {
                let name = name.trim();
                if name.is_empty() || matches!(name, "." | "..") || name.chars().any(|c| c.is_control() || "/\\:*?\"<>|".contains(c)) {
                    self.report("Name contains invalid characters.".into(), actions);
                } else if self.library.rows.iter().any(|r| r.id == target && self.row_actionable(r)) {
                    self.end_text(actions);
                    let request = self.work(Work::Rename);
                    self.rename_save = Some(request);
                    actions.push(Action::Rename { request, target, name: name.to_owned() });
                }
            }
            Some(DeleteIncidents { targets, .. }) if self.incidents_ready() => self.delete_incidents(targets, actions),
            Some(Tile(target, draft)) if self.tile_save.is_none() && self.settings_ready() => {
                let weight = match draft.unit { crate::TileUnit::Seconds => 1, crate::TileUnit::Minutes => 60, crate::TileUnit::Hours => 3600 };
                if draft.amount.trim().parse::<u32>().ok().is_some_and(|n| (1..=999).contains(&n) && n * weight <= 86_400) &&
                    target.as_ref().map_or_else(|| self.settings.as_ref().is_some_and(|s| s.tile_capacity),
                        |id| self.tile(id.slot).is_some_and(|t| &t.id == id))
                {
                    self.end_text(actions);
                    let request = self.work(Work::Tile);
                    self.tile_save = Some(request);
                    actions.push(Action::PutTile { request, target, draft });
                } else { self.report("Enter a duration between 1 second and 24 hours.".into(), actions); }
            }
            Some(TileDelete(target)) if self.tile_save.is_none() && self.settings_ready() => {
                if self.tile(target.slot).is_some_and(|t| t.id == target) {
                    let request = self.work(Work::Tile);
                    self.tile_save = Some(request);
                    actions.push(Action::DeleteTile { request, target });
                } else { self.modal = None; }
            }
            _ => {}
        }
    }
    fn tile(&self, slot: u8) -> Option<&crate::Tile> { self.settings.as_ref()?.tiles.iter().find(|t| t.id.slot == slot) }

    fn text_value(&self, field: TextField) -> Option<(String, TextKind)> {
        match field {
            TextField::RetentionTime(b) if self.settings_ready() => Some((self.saved.settings.as_ref()?.time_text[b.index()].clone(), TextKind::Time)),
            TextField::RetentionSize(b) if self.settings_ready() => Some((self.saved.settings.as_ref()?.size_text[b.index()].clone(), TextKind::Decimal)),
            TextField::Rename if self.rename_save.is_none() => match &self.modal { Some(Modal::Rename(_, s)) => Some((s.clone(), TextKind::Text)), _ => None },
            TextField::TileAmount if self.tile_save.is_none() => match &self.modal { Some(Modal::Tile(_, d)) => Some((d.amount.clone(), TextKind::Integer)), _ => None },
            _ => None,
        }
    }
    fn begin_text(&mut self, field: TextField, bounds: Rect, actions: &mut Vec<Action>) {
        if !(self.resumed && self.focused_host) { return; }
        let Some((text, kind)) = self.text_value(field) else { return; };
        if self.text.as_ref().is_some_and(|e| e.field == field) { return; }
        self.end_text(actions);
        let end = utf16_len(&text);
        let node = TextEdit { id: new_request(), field, kind, text, bounds: bounds.into(),
            selection: TextRange { start: if field == TextField::Rename { end } else { 0 }, end }, composing: None };
        self.text = Some(node.clone());
        actions.push(Action::EditText(node));
    }
    fn text_editing(&mut self, id: Request, state: TextEditing) -> bool {
        let Some(field) = self.text.as_ref().filter(|e| e.id == id).map(|e| e.field) else { return false; };
        if self.text_value(field).is_none() { return false; }
        self.set_text(field, state.text);
        if let Some(e) = self.text.as_mut().filter(|e| e.id == id) {
            let l = utf16_len(&e.text);
            let clamp = |r: TextRange| TextRange { start: r.start.min(l), end: r.end.min(l) };
            e.selection = clamp(state.selection);
            e.composing = state.composing.map(clamp).filter(|r| r.start < r.end);
        }
        true
    }
    fn set_text(&mut self, field: TextField, mut text: String) {
        let Some((previous, _)) = self.text_value(field) else { return; };
        if text == previous { return; }
        match field {
            TextField::RetentionTime(b) => if let Some(d) = self.saved.settings.as_mut() {
                d.time_text[b.index()] = text.clone();
                if let Some(n) = parse_time(&text) { d.value.seconds[b.index()] = n; }
                self.edited();
            },
            TextField::RetentionSize(b) => if let Some(d) = self.saved.settings.as_mut() {
                d.size_text[b.index()] = text.clone();
                if let Some(n) = parse_size(&text) { d.value.bytes[b.index()] = n; }
                self.edited();
            },
            TextField::Rename => if let Some(Modal::Rename(_, s)) = &mut self.modal { *s = text.clone(); },
            TextField::TileAmount => if let Some(Modal::Tile(_, d)) = &mut self.modal { d.amount = text.clone(); },
        }
        if let Some(editor) = self.text.as_mut().filter(|e| e.field == field) {
            let end = utf16_len(&text);
            editor.text = text;
            editor.selection = TextRange { start: end, end };
            editor.composing = None;
        }
    }

    pub(crate) fn pick_value(&self, choice: Choice, index: usize) -> Option<ChoiceValue> {
        Some(match choice {
            Choice::Theme => ChoiceValue::Theme(*[Theme::System, Theme::Light, Theme::Dark].get(index)?),
            Choice::Retention => ChoiceValue::Retention(*[Retention::Time, Retention::Size].get(index)?),
            Choice::Channels => ChoiceValue::Channels(*self.settings.as_ref()?.channels.get(index)?),
            Choice::Format => ChoiceValue::Format(*self.settings.as_ref()?.formats.get(index)?),
            Choice::Rate => ChoiceValue::Rate(*self.settings.as_ref()?.rates.get(index)?),
            Choice::Source => ChoiceValue::Source(*self.settings.as_ref()?.sources.get(index)?),
            Choice::Route => ChoiceValue::Route(*self.settings.as_ref()?.routes.get(index)?),
        })
    }
    fn pick(&mut self, value: ChoiceValue, actions: &mut Vec<Action>) -> bool {
        let Some(data) = self.settings.as_ref() else { return false; };
        let valid = match value {
            ChoiceValue::Theme(_) | ChoiceValue::Retention(_) => true,
            ChoiceValue::Channels(v) => data.channels.contains(&v), ChoiceValue::Format(v) => data.formats.contains(&v),
            ChoiceValue::Rate(v) => data.rates.contains(&v), ChoiceValue::Source(v) => data.sources.contains(&v),
            ChoiceValue::Route(v) => data.routes.contains(&v),
        };
        if !valid { return false; }
        if matches!(value, ChoiceValue::Retention(_)) { self.end_text(actions); }
        let Some(draft) = self.saved.settings.as_mut() else { return false; };
        match value {
            ChoiceValue::Theme(v) => draft.value.theme = v, ChoiceValue::Retention(v) => draft.value.retention = v,
            ChoiceValue::Channels(v) => draft.value.input.channels = v, ChoiceValue::Format(v) => draft.value.input.sample_format = v,
            ChoiceValue::Rate(v) => draft.value.input.hz = v, ChoiceValue::Source(v) => draft.value.input.source = v,
            ChoiceValue::Route(v) => draft.value.input.route = v,
        }
        let input = draft.value.input; self.edited();
        if !matches!(value, ChoiceValue::Theme(_) | ChoiceValue::Retention(_)) {
            self.cancel_calibration(actions); let request = new_request(); self.options_request = Some((request, true));
            actions.push(Action::ResolveAudio { request, input, preserve_input: false });
        }
        true
    }
    fn undo_settings(&mut self, actions: &mut Vec<Action>) {
        if self.wheel_pending() { return; }
        self.auto_start_waiting = None;
        let Some(base) = self.settings_base.clone() else { return; };
        self.end_text(actions); self.directory_request = None;
        let input = base.value.input;
        let tree = base.value.directory.clone();
        let refresh_audio = self.options_request.take().is_some() || self.settings.as_ref().is_some_and(|cfg| cfg.value.input != input);
        self.saved.settings = Some(base); self.edited();
        if let Some(cfg) = self.settings.as_mut() { cfg.directory_label.clear(); cfg.can_move = false; }
        actions.push(Action::InspectDirectory(tree));
        if refresh_audio {
            let request = new_request(); self.options_request = Some((request, false));
            actions.push(Action::ResolveAudio { request, input, preserve_input: true });
        }
    }
    fn submit_settings(&mut self, move_existing: bool, actions: &mut Vec<Action>) {
        if !self.settings_commit_ready() || self.options_request.is_some() || self.calibrating() ||
            self.directory_request.is_some() || (!move_existing && !self.dirty()) ||
            (move_existing && !self.settings.as_ref().is_some_and(|s| s.can_move))
        { return; }
        let Some(draft) = self.saved.settings.as_ref() else { return; };
        let mut value = draft.value.clone();
        for slot in crate::Buffer::ALL {
            let i = slot.index();
            match value.retention {
                Retention::Time => match parse_time(&draft.time_text[i]) {
                    Some(seconds) => value.seconds[i] = seconds,
                    None => { self.report("Use H:MM:SS.".into(), actions); return; }
                },
                Retention::Size => {
                    let min = value.input.sample_format.bytes() * if value.input.channels == crate::Channels::Stereo { 2 } else { 1 };
                    if parse_size(&draft.size_text[i]).is_none() || value.bytes[i] != 0 && value.bytes[i] < min {
                        self.report("Enter a valid number.".into(), actions); return;
                    }
                }
            }
        }
        if match value.retention { Retention::Time => value.seconds == [0; 2], Retention::Size => value.bytes == [0; 2] } {
            self.report("Keep at least one buffer on.".into(), actions);
            return;
        }
        if value.input.hz == 0 || value.audio.output == Output::Flac && !self.settings.as_ref().is_some_and(|s| s.can_compress) {
            self.report("The selected audio configuration is unavailable.".into(), actions);
            return;
        }
        self.end_text(actions);
        let request = new_request();
        self.settings_save = Some(SettingsSave { request, revision: self.edit_revision, move_existing });
        actions.push(Action::SaveSettings { request, value, move_existing });
    }
}

impl SettingsDraft {
    pub fn from_value(value: Settings) -> Self {
        let time_text = value.seconds.map(|t| range::duration(t as f64));
        let size_text = value.bytes.map(|b| format!("{:.3}", b as f64 / 1_048_576.).trim_end_matches('0').trim_end_matches('.').to_owned());
        Self { value, time_text, size_text }
    }
}
fn utf16_len(value: &str) -> u32 { value.encode_utf16().count().min(u32::MAX as usize) as u32 }
fn parse_time(value: &str) -> Option<u32> {
    let s = value.trim();
    let seconds = if s.contains(':') {
        let mut parts = s.split(':');
        let first = parts.next()?.parse::<u64>().ok()?;
        let second = parts.next()?.parse::<u64>().ok()?;
        if second >= 60 { return None; }
        if let Some(third) = parts.next() {
            let third: u64 = third.parse().ok()?;
            if third >= 60 || parts.next().is_some() { return None; }
            first.checked_mul(3600)?.checked_add(second * 60)?.checked_add(third)?
        } else { first.checked_mul(60)?.checked_add(second)? }
    } else {
        let n = s.replace(',', ".").parse::<f64>().ok()? * 60.;
        if !n.is_finite() || n < 0. || n > i32::MAX as f64 { return None; }
        n.round() as u64
    };
    (seconds <= i32::MAX as u64).then_some(seconds as u32)
}
fn parse_size(value: &str) -> Option<u64> {
    let n = value.trim().replace(',', ".").parse::<f64>().ok()?;
    (n.is_finite() && n >= 0.).then(|| (n * 1_048_576.).round() as i64 as u64)
}

fn constrained_y(raw: f64, x: f64) -> f64 {
    let stiffness = (1.65 * x.abs()).cosh();
    let radius = 0.72 / stiffness.powf(0.28);
    radius * (raw / (radius * 1.18 * stiffness.powf(0.72))).tanh()
}
fn timeline_rate(x: f64, y: f64) -> f64 {
    if x.abs() <= 0.002 { return 0.; }
    let n = ((x.abs() - 0.002) / 0.998).clamp(0., 1.);
    let horizontal = 0.00002 + 0.00040 * n + 0.0040 * n.powi(3) + 0.055 * n.powi(7);
    let vertical = if y <= 0. { 1. + 5. * (-y).powf(1.45) } else { 0.018 + 0.982 * (1. - y).powf(3.1) };
    x.signum() * horizontal * vertical
}

fn rounded_contains(r: Rect, radii: [f32; 4], p: Point) -> bool {
    if !r.contains(p) { return false; }
    for (radius, x, y) in [
        (radii[0], r.left, r.top), (radii[1], r.right, r.top),
        (radii[2], r.right, r.bottom), (radii[3], r.left, r.bottom),
    ] {
        let radius = radius.min(r.width() / 2.).min(r.height() / 2.).max(0.);
        let dx = (p.x - x).abs(); let dy = (p.y - y).abs();
        if dx < radius && dy < radius && (dx - radius).powi(2) + (dy - radius).powi(2) > radius * radius { return false; }
    }
    true
}

fn touch_bounds(r: Rect) -> Rect { r.inset(-((48. - r.width()).max(0.) / 2.), -((48. - r.height()).max(0.) / 2.)) }
fn distance_to_rect(r: Rect, p: Point) -> f32 {
    let dx = (r.left - p.x).max(0.).max(p.x - r.right);
    let dy = (r.top - p.y).max(0.).max(p.y - r.bottom);
    dx * dx + dy * dy
}

fn blob_transition(current: f32, target: f32, dt: f32, rise: f32, fall: f32) -> f32 {
    let dt = dt.clamp(0., 0.1);
    if current == target { return target; }
    let next = current + (target - current) * (1. - (-dt / if target > current { rise } else { fall }).exp());
    if (next - target).abs() <= 0.002 { target } else { next }
}
