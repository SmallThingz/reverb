//! Reverb's retained native scene. The host renders on its UI thread and executes
//! returned actions outside the renderer. See the integration notes in this crate.
mod canvas;
mod blob;
mod color_motion;
mod model;
mod draw;
mod glyph;
mod screens;
mod range;
mod state;
mod snapshot;
mod velocity;
mod wheel;
pub use canvas::*;
pub use blob::{AudioBlobUniforms, AUDIO_BLOB_SHADER};
pub use draw::{Appearance, Palette};
pub use model::*;
pub use state::AppUi;
pub use snapshot::{LegacyOnboarding, LegacyUi, SnapshotError};

use std::hash::Hash;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum Choice { Theme, Retention, Channels, Format, Rate, Source, Route }
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum ChoiceValue { Theme(Theme), Retention(Retention), Channels(Channels), Format(SampleFormat), Rate(u32), Source(Source), Route(Route) }
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
enum PopupAction { Rename, Info, Trim, Share, Select, Delete, Copy }
#[derive(Clone, Debug, PartialEq, Eq, Hash)]
enum Control {
    Back, Done, About, Repository, Settings, Incidents, Library,
    Permission(Permission), Permissions, Restart(bool),
    Buffer(Buffer), Capture(Buffer), Clear(Buffer), Full(Buffer), Range(Buffer),
    CancelExport(u64), CancelClear(u64), CancelPreparation(Request),
    Confirm, Dismiss, CloseSheet, SheetBody, Popup(PopupAction),
    Choice(Choice), Pick(ChoiceValue), Edit(TextField),
    ChooseDirectory, DefaultDirectory, MoveExisting, Notification, NotificationWheel,
    AutoStart, Compression, CompressionLevel, Silence, Curve(usize), Fit, Calibrate,
    TileNew, RetryTiles, TileAdd(TileIdentity), TileDelete(TileIdentity), TileBuffer(Buffer), TileUnit(u8),
    Refresh, RetrySaves, SelectAll, ShareSelected, DeleteSelected, UndoDelete(u64),
    Recording(RecordingId), Leading(RecordingId), External(RecordingId), Play, PlayerSeek, RangeSeek,
    Marker(u8), Puck, Duration, Export, TrimSave, TrimCancel,
    Incident(IncidentId), Topic(i64, String), ClearIncidents,
    Next, Prev, Page(u8), OnboardBuffer(Buffer),
    Scroll, Static(u64), Pending(String), RecordingDay(String), IncidentDay(i64),
}

#[derive(Clone, Debug, PartialEq)]
enum Modal {
    Clear(Buffer), ExportLimit { selection: Selection, limit: f64 },
    RecordingMenu(RecordingId, Point),
    IncidentMenu { id: IncidentId, target: IncidentTarget, copy_text: String, anchor: Point, ticket: Request },
    Rename(RecordingId, String), Info(RecordingId), DeleteIncidents { targets: Vec<IncidentTarget>, ticket: Request },
    Choices(Choice, Rect), Tile(Option<TileIdentity>, TileDraft), TileDelete(TileIdentity),
}
