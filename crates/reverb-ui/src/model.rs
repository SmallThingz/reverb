//! Values transferred between the scene and its host. None confer filesystem/provider authority.
use crate::{Point, Rect, Viewport};
use std::sync::Arc;

pub type Request = u64;
pub type NodeId = u64;
pub type Millis = u64;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Screen { #[default] Home, Settings, Library, Incidents, Onboarding }
/// Process/durable startup authority, never persisted in an Activity snapshot.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Startup { #[default] Loading, Onboarding { finishing: bool }, Ready }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Buffer { #[default] OneShot, Looping }
impl Buffer {
    pub const ALL: [Self; 2] = [Self::OneShot, Self::Looping];
    pub const fn index(self) -> usize { match self { Self::OneShot => 0, Self::Looping => 1 } }
    pub const fn other(self) -> Self { match self { Self::OneShot => Self::Looping, Self::Looping => Self::OneShot } }
}
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Theme { #[default] System, Light, Dark }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Retention { #[default] Time, Size }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum SampleFormat { U8, #[default] I16, F32 }
impl SampleFormat { pub const fn bytes(self) -> u64 { match self { Self::U8 => 1, Self::I16 => 2, Self::F32 => 4 } } }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Channels { #[default] Mono, Stereo }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Source { #[default] VoiceRecognition, VoiceCommunication, VoicePerformance, Camcorder, Default, Mic, Unprocessed, VoiceCall, VoiceUplink, VoiceDownlink, RemoteSubmix }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum Route { #[default] System, BuiltinMic }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Output { #[default] Wav, Flac }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct AudioInput { pub channels: Channels, pub sample_format: SampleFormat, pub hz: u32, pub source: Source, pub route: Route }
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct CurvePoint { pub hz: u32, pub dbfs: i32 }
#[derive(Clone, Debug, PartialEq)]
pub struct CalibrationHistogram {
    pub input: AudioInput, pub measured_hz: u32, pub peaks: [f32; 96],
}
#[derive(Clone, Debug, Default, PartialEq)]
pub struct AudioEdits {
    pub output: Output, pub compression: u8, pub skip_silence: bool,
    pub curve: Vec<CurvePoint>, pub histogram: Option<CalibrationHistogram>, pub clearance_db: f32,
}
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Settings {
    pub theme: Theme, pub retention: Retention,
    pub seconds: [u32; 2], pub bytes: [u64; 2],
    pub input: AudioInput, pub audio: AudioEdits,
    /// Canonical SAF tree, never a child URI. None denotes the default destination.
    pub directory: Option<String>,
    pub quick_save: bool, pub quick_save_seconds: u32, pub auto_start: bool,
}
#[derive(Clone, Debug, Default, PartialEq)]
pub struct SettingsData {
    pub value: Settings, pub directory_label: String, pub can_move: bool, pub can_compress: bool,
    /// Current, supported typed choices for the selected tuple. Host resolves dependent choices.
    pub channels: Vec<Channels>, pub formats: Vec<SampleFormat>, pub rates: Vec<u32>,
    pub sources: Vec<Source>, pub routes: Vec<Route>, pub tiles: Vec<Tile>,
    pub tile_capacity: bool, pub tile_error: Option<String>,
    /// Maximum notification save duration for current input: WAV, then FLAC.
    pub notification_max_seconds: [u32; 2],
}
#[derive(Clone, Debug, PartialEq)]
pub struct SettingsDraft {
    pub value: Settings, pub time_text: [String; 2], pub size_text: [String; 2],
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TileUnit { Seconds, Minutes, Hours }
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TileDraft { pub buffer: Buffer, pub amount: String, pub unit: TileUnit }
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct TileIdentity { pub slot: u8, pub revision: String }
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Tile { pub id: TileIdentity, pub draft: TileDraft, pub label: String, pub added: Option<bool> }
#[derive(Clone, Debug, Default, PartialEq)]
pub struct OnboardingData {
    pub enabled: [bool; 2], pub audio: AudioEdits, pub input: AudioInput, pub can_compress: bool,
}
#[derive(Clone, Debug, PartialEq)]
pub struct OnboardingDraft { pub enabled: [bool; 2], pub original_audio: AudioEdits, pub audio: AudioEdits }
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum Permission { Microphone, LegacyStorage, Recovery, Notifications, Battery, AllFiles, Overlay }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Access { #[default] NotApplicable, Needed, Allowed }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Permissions {
    pub microphone: Access, pub legacy_storage: Access, pub recovery: Access,
    pub notifications: Access, pub battery: Access, pub all_files: Access, pub overlay: Access,
    pub denied: bool, pub restart_offer: bool,
}
impl Permissions {
    pub fn access(self, p: Permission) -> Access {
        match p { Permission::Microphone => self.microphone, Permission::LegacyStorage => self.legacy_storage,
            Permission::Recovery => self.recovery, Permission::Notifications => self.notifications,
            Permission::Battery => self.battery, Permission::AllFiles => self.all_files, Permission::Overlay => self.overlay }
    }
    pub fn required(self) -> bool { self.microphone == Access::Allowed && self.legacy_storage != Access::Needed }
}

#[derive(Clone, Debug, Default)]
pub struct Capture {
    /// Connection epoch and command generation advance independently of presentation ticks.
    pub connection: u64, pub command_generation: u64, pub ready: bool,
    /// This identifies the actual *running* buffer, not merely the preferred destination.
    pub recording: Option<Buffer>, pub preferred: Option<Buffer>, pub retention: Option<Retention>, pub buffers: [BufferData; 2],
    pub save: Option<Progress>, pub clear: Option<Progress>,
}
#[derive(Clone, Copy, Debug, Default)]
pub struct BufferData { pub enabled: bool, pub full: bool, pub seconds: f64, pub bytes: u64 }
#[derive(Clone, Debug)]
pub struct BlobFrame {
    pub buffer: Buffer, pub activity: f32, pub silence_suppressed: bool,
    /// Latest normalized spectral bands; owner validates PCM and cadence outside UI.
    pub bands: Arc<[f32]>,
}
#[derive(Clone, Debug)]
pub struct Progress {
    pub owner: Request, pub message: String, pub fraction: Option<f32>, pub cancellable: bool,
}
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct RecordingId { pub id: String, pub revision: String }
#[derive(Clone, Debug)]
pub struct Recording {
    pub id: RecordingId, pub name: String, pub extension: String,
    pub day: String, pub time: String, pub duration: f64, pub metadata: String,
    pub details: Vec<(String, String)>, pub busy: bool, pub can_trim: bool,
}
#[derive(Clone, Debug)]
pub struct PendingSave { pub id: String, pub name: String, pub status: String, pub fraction: Option<f32> }
#[derive(Clone, Debug, Default)]
pub struct LibraryData {
    pub revision: u64, pub rows: Arc<[Recording]>, pub pending: Arc<[PendingSave]>,
    pub authoritative: bool, pub refreshing: bool, pub failure: Option<String>,
    pub retry_saves: bool, pub undo: Option<Undo>,
    /// Exact targets still hidden through consent/committing; independent of the Undo card.
    pub hidden: Arc<[RecordingId]>,
    /// Exact scan receipt, transient and never copied into generic status publications.
    pub refreshed: Option<LibraryRefreshReceipt>,
}
#[derive(Clone, Debug)]
pub struct LibraryRefreshReceipt {
    pub request: Request,
    pub proven: Arc<[RecordingId]>,
    /// Fresh definitive missing/replaced witnesses, never inferred from a filtered list.
    pub unavailable: Arc<[RecordingId]>,
    /// Original selector to canonical row, only after core same-open identity equivalence proof.
    pub resolved: Arc<[(RecordingId, RecordingId)]>,
    /// One opening's actual-playing row, admitted by the final main-thread producer.
    pub restore_playing: Option<RecordingId>,
}
impl LibraryData {
    pub(crate) fn is_hidden(&self, id: &RecordingId) -> bool {
        self.hidden.contains(id) || self.undo.as_ref().is_some_and(|u| u.hidden.contains(id))
    }
    pub(crate) fn visible_rows(&self) -> impl Iterator<Item = &Recording> + '_ {
        self.rows.iter().filter(|r| !self.is_hidden(&r.id))
    }
    pub(crate) fn visible_recording(&self, id: &RecordingId) -> Option<&Recording> {
        self.visible_rows().find(|r| &r.id == id)
    }
}
#[derive(Clone, Debug)]
pub struct Undo {
    /// Process-owned undo window. Do not reuse IDs or restart its deadline on recreation.
    pub id: u64, pub message: String, pub hidden: Arc<[RecordingId]>,
}
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct IncidentId(pub String);
pub type IncidentTarget = Arc<reverb_core::incidents::RecordingIncident>;
#[derive(Clone, Debug)]
pub struct Incident {
    pub id: IncidentId, pub day: String, pub topic: String, pub message: String,
    pub day_epoch: i64, pub topic_key: String, pub target: IncidentTarget,
    /// Localized prepared Start/End or Ongoing, PID and evidence lines.
    pub detail: Vec<String>, pub copy_text: String, pub checked: bool,
}
#[derive(Clone, Debug, Default)]
pub struct IncidentsData {
    pub revision: u64, pub rows: Arc<[Incident]>, pub loaded: bool, pub retrying: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub enum Timeline { Buffer { slot: Buffer, lease: Request }, Recording(RecordingId) }
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Edge { #[default] Start, End }
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Selection { pub start: f64, pub end: f64, pub edge: Edge }
#[derive(Clone, Debug, Default)]
pub struct Waveform {
    /// Coarse/refined, evenly-spaced normalized envelope; published left-to-right.
    pub samples: Arc<[f32]>, pub visible_fraction: f32,
}
#[derive(Clone, Debug)]
pub struct TimelineData {
    pub duration: f64, pub waveform: Waveform, pub initial: Option<Selection>,
    /// Minimum selectable interval and current format/codec limit (seconds).
    pub minimum_gap: f64, pub export_limit: Option<f64>,
}
#[derive(Clone, Debug)]
pub struct Playback {
    pub target: RecordingId, pub duration: f64, pub position: f64, pub playing: bool,
    pub prepared: bool, pub waveform: Waveform, pub error: Option<String>,
    /// Verified opened PCM bound, floor milliseconds; distinct from transport duration.
    pub trim_duration: Option<f64>,
}
#[derive(Clone, Debug)]
pub struct PreviewState {
    pub target: Timeline, pub position: f64, pub playing: bool, pub error: Option<String>,
}
#[derive(Clone, Debug)]
pub struct Feedback { pub id: u64, pub text: String, pub error: bool, pub duration_ms: u64 }
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum TextField { RetentionTime(Buffer), RetentionSize(Buffer), Rename, TileAmount }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TextKind { Text, Time, Decimal, Integer }
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TextEdit {
    pub id: Request, pub field: TextField, pub kind: TextKind, pub text: String, pub bounds: RectKey,
    pub selection: TextRange, pub composing: Option<TextRange>,
}
/// UTF-16 offsets as used by Android InputConnection. Selection may be backward.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct TextRange { pub start: u32, pub end: u32 }
/// One coherent editor state after an IME batch; selection/composition-only edits are allowed.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TextEditing { pub text: String, pub selection: TextRange, pub composing: Option<TextRange> }
/// Android input rectangles are integral dp, rounded out.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RectKey(pub i32, pub i32, pub i32, pub i32);
impl From<Rect> for RectKey {
    fn from(r: Rect) -> Self { Self(r.left.floor() as i32, r.top.floor() as i32, r.right.ceil() as i32, r.bottom.ceil() as i32) }
}

#[derive(Clone, Debug)]
pub enum Action {
    CaptureUi { foreground: bool, visualizer: Option<Buffer> },
    RequestPermissions, RequestPermission(Permission), ReviewAutoStart(Request), RestartOffer { review: bool },
    /// Host re-evaluates Start/Stop/Switch atomically using this buffer and generation.
    ToggleCapture { request: Request, buffer: Buffer, connection: u64, command_generation: u64 },
    HydrateSettings(Request), CancelSettingsHydration(Request),
    ResolveAudio { request: Request, input: AudioInput, preserve_input: bool },
    SaveSettings { request: Request, value: Settings, move_existing: bool },
    ChooseDirectory(Request), InspectDirectory(Option<String>),
    HydrateOnboarding(Request), FinishOnboarding { request: Request, draft: OnboardingDraft },
    Calibration { request: Request, input: AudioInput, audio: AudioEdits, phase: CalibrationPhase },
    PutTile { request: Request, target: Option<TileIdentity>, draft: TileDraft },
    AddTile(TileIdentity), RetryTiles, DeleteTile { request: Request, target: TileIdentity },
    RefreshLibrary { request: Request, user: bool }, LibraryVisible(bool), RetrySaves,
    PrepareTimeline { request: Request, buffer: Buffer },
    ReleaseTimeline(Request),
    /// Takes over a pinned snapshot synchronously on admission; caller will not release it afterward.
    Export { request: Request, target: Timeline, selection: Selection },
    LoadWaveform(Timeline),
    CancelExport(Request), Clear { request: Request, buffer: Buffer }, CancelClear(Request),
    PrepareRecording(RecordingId), PlayRecording(RecordingId), PauseRecording(RecordingId), TogglePlayback(RecordingId), Seek { target: RecordingId, seconds: f64 },
    Preview { target: Timeline, selection: Selection, phase: PreviewPhase },
    Trim { request: Request, target: RecordingId, selection: Selection },
    Rename { request: Request, target: RecordingId, name: String },
    Share(Vec<RecordingId>), OpenExternal(RecordingId),
    /// This hands off delete planning, Android consent and the process-owned Undo window.
    DeleteRecordings { request: Request, targets: Vec<RecordingId> }, UndoDelete(u64), CommitDelete(u64),
    IncidentsVisible(bool), RefreshIncidents,
    MarkIncident { request: Request, target: IncidentTarget },
    DeleteIncidents { request: Request, targets: Vec<IncidentTarget> },
    Copy { label: String, text: String }, OpenRepository(Request),
    EditText(TextEdit), EndTextEdit(Request), Announce(String), AnnounceResource(&'static str), AckFeedback(u64),
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CalibrationPhase {
    Timed, Hold { pressed_at: Millis }, UseTimed { released_at: Millis },
    Finish { released_at: Millis }, Cancel,
}
#[derive(Clone, Debug)]
pub struct CalibrationProgress {
    pub request: Request, pub fraction: f32, pub sample_rate: u32,
    pub elapsed_millis: Millis, pub held: bool, pub peaks: [f32; 96],
}
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum PreviewPhase {
    Toggle, Stop, Audition,
    /// Gesture session identity is retained through audible handoff; cancellation must not resume.
    Begin { gesture: Request, ordinary: bool, shuttle: bool },
    Jog { gesture: Request, position: f64, source_seconds_per_second: f64 },
    End { gesture: Request, position: f64, cancelled: bool },
}

#[derive(Clone, Debug)]
pub enum Update {
    Startup(Startup),
    RepositoryOpened { request: Request, opened: bool },
    AutoStartReview { request: Request, allowed: bool },
    Permissions(Permissions), CommittedTheme(Theme), Version(String),
    Capture(Capture), Blob(BlobFrame),
    Settings { request: Request, result: Result<SettingsData, String> },
    AudioOptions { request: Request, data: SettingsData },
    SettingsSaved { request: Request, result: Result<SettingsData, String> },
    Directory { request: Request, result: Result<Option<(String, String)>, String> },
    DirectoryInfo { directory: Option<String>, label: String, can_move: bool },
    Onboarding { request: Request, result: Result<OnboardingData, String> },
    OnboardingFinished { request: Request, result: Result<(), String> },
    Calibration { request: Request, result: Result<AudioEdits, String> },
    CalibrationProgress(CalibrationProgress),
    Tiles { tiles: Vec<Tile>, capacity: bool, error: Option<String> },
    Library(LibraryData), Incidents(IncidentsData), Feedback(Option<Feedback>),
    Timeline { request: Request, result: Result<Option<TimelineData>, String> },
    /// Durable submission, separate from physical terminal.
    ExportAdmitted { request: Request, result: Result<(), String> },
    Waveform { target: Timeline, waveform: Waveform },
    Playback(Playback), Preview(PreviewState),
    /// Terminal for clear/export/trim/rename/tile/delete/toggle/share etc. Detached host owns fallback.
    Finished { request: Request, result: Result<(), String> },
    /// Navigation from an identity-bound saved-recording notification. No pathname lookup in UI.
    OpenSavedRecording(RecordingId),
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PointerPhase { Down, Move, Up, Cancel, Hover, HoverExit }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PointerTool { Touch, Mouse, Stylus, Unknown }
#[derive(Clone, Copy, Debug)]
pub struct PointerContact { pub id: i32, pub point: Point, pub pressed: bool, pub tool: PointerTool }
#[derive(Clone, Copy, Debug)]
pub struct PointerSample<'a> { pub event_time: Millis, pub contacts: &'a [PointerContact] }
#[derive(Clone, Copy, Debug)]
pub struct PointerPacket<'a> {
    pub phase: PointerPhase, pub changed: i32, pub contacts: &'a [PointerContact],
    pub history: &'a [PointerSample<'a>], pub event_time: Millis, pub buttons: u32,
    pub cancelled_up: bool,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Key { Back, Escape, Enter, Space, Tab, Left, Right, Up, Down, PageUp, PageDown, Home, End }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SemanticAction { Activate, LongPress, Focus, ClearFocus, ScrollForward, ScrollBackward, Increment, Decrement, SetText, SetProgress }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Role { Button, Toggle, Tab, Text, Heading, TextField, Slider, Row, List, Progress }
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct SemanticRange { pub min: f32, pub max: f32, pub current: f32 }
#[derive(Clone, Debug, PartialEq)]
pub struct SemanticNode {
    pub id: NodeId, pub bounds: Rect, pub role: Role, pub label: String, pub value: Option<String>,
    pub enabled: bool, pub selected: bool, pub checked: Option<bool>, pub focused: bool,
    pub actions: Vec<SemanticAction>,
}
#[derive(Clone, Debug)]
pub enum Input {
    /// Terminal disposal of this view owner (not ordinary pause or focus loss).
    Detach,
    Viewport(Viewport),
    TouchSlop(f32),
    /// Default for future key presses; each initial DOWN snapshots its own deadline.
    LongPressTimeout(Millis),
    Appearance(crate::Appearance),
    /// This owner is attached and resumed; focus additionally gates previews/visualizer.
    Host { resumed: bool, focused: bool },
    Pointer { id: i32, phase: PointerPhase, point: Point },
    Scroll { point: Point, delta_y: f32 },
    RotaryScroll { delta_y: f32 },
    /// Activation keys retain independent physical tokens through matching up or cancellation.
    /// The host never reuses a token or creates one for an unowned repeat.
    KeyEvent { physical: u64, key: Key, down: bool, cancelled: bool, repeat: bool },
    Key { key: Key, shift: bool },
    Semantic { id: NodeId, action: SemanticAction, text: Option<String> },
    TextChanged { id: Request, text: String }, TextDone(Request),
    SetProgress { id: NodeId, value: f32 },
    TextEditing { id: Request, state: TextEditing },
    BackStarted, BackProgress(f32), BackCancelled, BackCommitted,
    Frame,
}
#[derive(Clone, Debug, Default)]
pub struct Dispatch {
    pub consumed: bool, pub redraw: bool,
    /// Schedule the next vsync with this owner's resume/focus checks. Mutations never depend on it.
    pub animate: bool,
    /// Earlier deadline for a long press, retry or feedback timer; advance via Input::Frame.
    pub wake_at: Option<Millis>, pub actions: Vec<Action>,
}
#[derive(Clone, Debug, Default)]
pub struct Snapshot {
    pub screen: Screen, pub buffer: Buffer, pub buffer_selected: bool, pub committed_theme: Theme, pub about: bool,
    pub settings_target: Option<Buffer>, pub settings: Option<SettingsDraft>,
    pub settings_auto_start_untouched: bool, pub legacy_onboarding: crate::LegacyOnboarding,
    pub about_scroll: f32,
    pub onboarding_page: u8, pub onboarding: Option<OnboardingDraft>,
    pub settings_scroll: f32, pub library_scroll: f32, pub incidents_scroll: f32,
    pub onboarding_scroll: [f32; 3], pub rename: Option<(RecordingId, String)>,
    pub tile_editor: Option<(Option<TileIdentity>, TileDraft)>,
}
