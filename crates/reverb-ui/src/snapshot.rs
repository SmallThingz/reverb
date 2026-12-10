//! Bounded Activity state. This is not a preferences file or a work journal.
use crate::*;

// Version 2 carries the configured input and measured rate of calibration data.
// Version 1 was an unreleased rewrite prototype, not Android's legacy Bundle format.
const MAGIC: &[u8; 5] = b"RVUI\x02";
const MAX_BYTES: usize = 96 * 1024;
const MAX_STRING: usize = 16_384;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SnapshotError { TooLarge, Invalid }

/// Android owns Bundle/legacy registry decoding and any still-live ActivityResult registration.
/// This representation accepts only display/edit state, never jobs or permission results.
#[derive(Clone, Debug, Default)]
pub struct LegacyUi {
    pub onboarding: bool, pub show_settings: bool, pub show_library: bool, pub show_incidents: bool,
    pub about: bool, pub buffer_code: Option<i32>, pub settings_buffer_code: i32,
    pub settings: Option<SettingsDraft>, pub settings_auto_start_untouched: bool,
    pub onboarding_page: u8, pub onboarding_draft: Option<OnboardingDraft>,
    pub onboarding_partial: LegacyOnboarding,
    /// Convert legacy physical pixels to dp before passing; list index is not a pixel offset.
    pub settings_scroll: f32, pub library_scroll: f32, pub incidents_scroll: f32,
    pub about_scroll: f32, pub onboarding_scroll: [f32; 3],
    pub tile: Option<TileDraft>,
}
/// The released first-run registry has only the booleans. Missing fields join the durable read.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct LegacyOnboarding {
    pub one_shot: Option<bool>, pub looping: Option<bool>,
    pub compression: Option<bool>, pub skip_silence: Option<bool>,
}

impl Snapshot {
    pub fn from_legacy(old: LegacyUi) -> Self {
        let buffer = |code| match code { 0 => Some(Buffer::OneShot), 1 => Some(Buffer::Looping), _ => None };
        Self {
            screen: if old.onboarding { Screen::Onboarding } else if old.show_incidents { Screen::Incidents }
                else if old.show_settings { Screen::Settings } else if old.show_library { Screen::Library } else { Screen::Home },
            buffer: old.buffer_code.and_then(buffer).unwrap_or_default(),
            buffer_selected: old.buffer_code.and_then(buffer).is_some(),
            settings_target: buffer(old.settings_buffer_code), about: old.about,
            settings: old.settings, settings_auto_start_untouched: old.settings_auto_start_untouched,
            onboarding_page: old.onboarding_page.min(2), onboarding: old.onboarding_draft,
            legacy_onboarding: old.onboarding_partial,
            settings_scroll: offset(old.settings_scroll), library_scroll: offset(old.library_scroll),
            incidents_scroll: offset(old.incidents_scroll), onboarding_scroll: old.onboarding_scroll.map(offset),
            about_scroll: offset(old.about_scroll), tile_editor: old.tile.map(|d| (None, d)),
            ..Self::default()
        }
    }
    /// Versioned little-endian state. Refuses oversized/invalid contents without truncation.
    pub fn encode(&self) -> Result<Vec<u8>, SnapshotError> {
        let mut w = Writer(MAGIC.to_vec());
        w.code(self.screen);
        w.code(self.buffer);
        w.boolean(self.buffer_selected);
        w.code(self.committed_theme);
        w.boolean(self.about);
        w.optional(self.settings_target.as_ref(), |w, b| { w.code(*b); Ok(()) })?;
        w.optional(self.settings.as_ref(), Writer::settings)?;
        w.boolean(self.settings_auto_start_untouched);
        if self.onboarding_page > 2 { return Err(SnapshotError::Invalid); }
        w.byte(self.onboarding_page);
        w.optional(self.onboarding.as_ref(), Writer::onboarding)?;
        for b in [self.legacy_onboarding.one_shot, self.legacy_onboarding.looping, self.legacy_onboarding.compression,
            self.legacy_onboarding.skip_silence] { w.byte(b.map_or(0, |b| if b { 2 } else { 1 })); }
        for f in [self.settings_scroll, self.library_scroll, self.incidents_scroll, self.about_scroll] {
            w.float(offset(f));
        }
        for f in self.onboarding_scroll { w.float(offset(f)); }
        w.optional(self.rename.as_ref(), |w, (id, text)| {
            if id.id.is_empty() || id.revision.is_empty() { return Err(SnapshotError::Invalid); }
            w.string(&id.id)?; w.string(&id.revision)?; w.string(text)
        })?;
        w.optional(self.tile_editor.as_ref(), |w, (target, draft)| {
            w.optional(target.as_ref(), |w, id| {
                if id.slot >= 8 || id.revision.is_empty() { return Err(SnapshotError::Invalid); }
                w.byte(id.slot); w.string(&id.revision)
            })?;
            w.code(draft.buffer); w.string(&draft.amount)?; w.code(draft.unit); Ok(())
        })?;
        if w.0.len() > MAX_BYTES { return Err(SnapshotError::TooLarge); }
        Ok(w.0)
    }
    /// Rejects wrong versions, malformed values, out-of-bounds allocation and trailing bytes.
    pub fn decode(bytes: &[u8]) -> Result<Self, SnapshotError> {
        if bytes.len() > MAX_BYTES { return Err(SnapshotError::TooLarge); }
        let mut r = Reader(bytes.strip_prefix(MAGIC).ok_or(SnapshotError::Invalid)?);
        let screen = r.code()?;
        let buffer = r.code()?;
        let buffer_selected = r.boolean()?;
        let committed_theme = r.code()?;
        let about = r.boolean()?;
        let settings_target = r.optional(Reader::code)?;
        let settings = r.optional(Reader::settings)?;
        let settings_auto_start_untouched = r.boolean()?;
        let onboarding_page = r.byte()?;
        if onboarding_page > 2 { return Err(SnapshotError::Invalid); }
        let onboarding = r.optional(Reader::onboarding)?;
        let legacy_onboarding = LegacyOnboarding {
            one_shot: r.optional_bool()?, looping: r.optional_bool()?,
            compression: r.optional_bool()?, skip_silence: r.optional_bool()?,
        };
        let settings_scroll = r.scroll()?;
        let library_scroll = r.scroll()?;
        let incidents_scroll = r.scroll()?;
        let about_scroll = r.scroll()?;
        let onboarding_scroll = [r.scroll()?, r.scroll()?, r.scroll()?];
        let rename = r.optional(|r| {
            let id = RecordingId { id: r.string()?, revision: r.string()? };
            if id.id.is_empty() || id.revision.is_empty() { return Err(SnapshotError::Invalid); }
            Ok((id, r.string()?))
        })?;
        let tile_editor = r.optional(|r| {
            let target = r.optional(|r| {
                let slot = r.byte()?;
                let revision = r.string()?;
                if slot >= 8 || revision.is_empty() { return Err(SnapshotError::Invalid); }
                Ok(TileIdentity { slot, revision })
            })?;
            Ok((target, TileDraft { buffer: r.code()?, amount: r.string()?, unit: r.code()? }))
        })?;
        if !r.0.is_empty() { return Err(SnapshotError::Invalid); }
        Ok(Self { screen, buffer, buffer_selected, committed_theme, about, settings_target, settings, settings_auto_start_untouched,
            onboarding_page, onboarding, legacy_onboarding, settings_scroll, library_scroll, incidents_scroll,
            about_scroll, onboarding_scroll, rename, tile_editor })
    }
}

fn offset(f: f32) -> f32 { if f.is_finite() { f.max(0.) } else { 0. } }

trait Wire: Sized + Copy {
    fn byte(self) -> u8;
    fn get(b: u8) -> Result<Self, SnapshotError>;
}
macro_rules! wire {
    ($name:ident { $($code:literal => $variant:ident),* $(,)? }) => {
        impl Wire for $name {
            fn byte(self) -> u8 { match self { $(Self::$variant => $code,)* } }
            fn get(b: u8) -> Result<Self, SnapshotError> {
                match b { $($code => Ok(Self::$variant),)* _ => Err(SnapshotError::Invalid) }
            }
        }
    };
}
wire!(Screen { 0 => Home, 1 => Settings, 2 => Library, 3 => Incidents, 4 => Onboarding });
wire!(Buffer { 0 => OneShot, 1 => Looping });
wire!(Theme { 0 => System, 1 => Light, 2 => Dark });
wire!(Retention { 0 => Size, 1 => Time });
wire!(Output { 1 => Wav, 2 => Flac });
wire!(Channels { 1 => Mono, 2 => Stereo });
wire!(SampleFormat { 1 => U8, 2 => I16, 3 => F32 });
wire!(Source { 6 => VoiceRecognition, 7 => VoiceCommunication, 10 => VoicePerformance, 5 => Camcorder,
    0 => Default, 1 => Mic, 9 => Unprocessed, 4 => VoiceCall, 2 => VoiceUplink, 3 => VoiceDownlink, 8 => RemoteSubmix });
wire!(Route { 0 => System, 1 => BuiltinMic });
wire!(TileUnit { 1 => Seconds, 2 => Minutes, 3 => Hours });

type ResultValue<T> = Result<T, SnapshotError>;

struct Writer(Vec<u8>);
impl Writer {
    fn byte(&mut self, b: u8) { self.0.push(b); }
    fn code(&mut self, value: impl Wire) { self.byte(value.byte()); }
    fn boolean(&mut self, b: bool) { self.byte(u8::from(b)); }
    fn int(&mut self, n: u32) { self.0.extend(n.to_le_bytes()); }
    fn long(&mut self, n: u64) { self.0.extend(n.to_le_bytes()); }
    fn float(&mut self, f: f32) { self.int(f.to_bits()); }
    fn string(&mut self, s: &str) -> ResultValue<()> {
        if s.len() > MAX_STRING { return Err(SnapshotError::TooLarge); }
        self.int(s.len() as u32);
        self.0.extend(s.as_bytes());
        Ok(())
    }
    fn optional<T>(&mut self, value: Option<&T>, write: impl FnOnce(&mut Self, &T) -> ResultValue<()>) -> ResultValue<()> {
        self.boolean(value.is_some());
        if let Some(v) = value { write(self, v)?; }
        Ok(())
    }
    fn audio(&mut self, a: &AudioEdits) -> ResultValue<()> {
        if !valid_audio(a) { return Err(SnapshotError::Invalid); }
        self.code(a.output); self.byte(a.compression); self.boolean(a.skip_silence);
        self.float(a.clearance_db);
        self.byte(a.curve.len() as u8);
        for p in &a.curve { self.int(p.hz); self.int(p.dbfs as u32); }
        self.optional(a.histogram.as_ref(), |w, h| {
            w.code(h.input.channels); w.code(h.input.sample_format); w.int(h.input.hz);
            w.code(h.input.source); w.code(h.input.route); w.int(h.measured_hz);
            for peak in h.peaks { w.float(peak); }
            Ok(())
        })?;
        Ok(())
    }
    fn settings(&mut self, draft: &SettingsDraft) -> ResultValue<()> {
        let v = &draft.value;
        self.code(v.theme); self.code(v.retention);
        for n in v.seconds { self.int(n); }
        for n in v.bytes { self.long(n); }
        self.code(v.input.channels); self.code(v.input.sample_format); self.int(v.input.hz);
        self.code(v.input.source); self.code(v.input.route);
        self.audio(&v.audio)?;
        self.optional(v.directory.as_ref(), |w, s| w.string(s))?;
        self.boolean(v.quick_save); self.int(v.quick_save_seconds); self.boolean(v.auto_start);
        for s in draft.time_text.iter().chain(draft.size_text.iter()) { self.string(s)?; }
        Ok(())
    }
    fn onboarding(&mut self, draft: &OnboardingDraft) -> ResultValue<()> {
        self.boolean(draft.enabled[0]); self.boolean(draft.enabled[1]);
        self.audio(&draft.original_audio)?;
        self.audio(&draft.audio)
    }
}
struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn take(&mut self, count: usize) -> ResultValue<&'a [u8]> {
        let (v, rest) = self.0.split_at_checked(count).ok_or(SnapshotError::Invalid)?;
        self.0 = rest;
        Ok(v)
    }
    fn byte(&mut self) -> ResultValue<u8> { Ok(self.take(1)?[0]) }
    fn code<T: Wire>(&mut self) -> ResultValue<T> { T::get(self.byte()?) }
    fn boolean(&mut self) -> ResultValue<bool> { match self.byte()? { 0 => Ok(false), 1 => Ok(true), _ => Err(SnapshotError::Invalid) } }
    fn optional_bool(&mut self) -> ResultValue<Option<bool>> {
        match self.byte()? { 0 => Ok(None), 1 => Ok(Some(false)), 2 => Ok(Some(true)), _ => Err(SnapshotError::Invalid) }
    }
    fn optional<T>(&mut self, read: impl FnOnce(&mut Self) -> ResultValue<T>) -> ResultValue<Option<T>> {
        if self.boolean()? { read(self).map(Some) } else { Ok(None) }
    }
    fn int(&mut self) -> ResultValue<u32> { let mut a = [0; 4]; a.copy_from_slice(self.take(4)?); Ok(u32::from_le_bytes(a)) }
    fn long(&mut self) -> ResultValue<u64> { let mut a = [0; 8]; a.copy_from_slice(self.take(8)?); Ok(u64::from_le_bytes(a)) }
    fn float(&mut self) -> ResultValue<f32> {
        let v = f32::from_bits(self.int()?);
        v.is_finite().then_some(v).ok_or(SnapshotError::Invalid)
    }
    fn scroll(&mut self) -> ResultValue<f32> {
        let f = self.float()?;
        (f >= 0.).then_some(f).ok_or(SnapshotError::Invalid)
    }
    fn string(&mut self) -> ResultValue<String> {
        let len = self.int()? as usize;
        if len > MAX_STRING { return Err(SnapshotError::TooLarge); }
        Ok(std::str::from_utf8(self.take(len)?).map_err(|_| SnapshotError::Invalid)?.to_owned())
    }
    fn audio(&mut self) -> ResultValue<AudioEdits> {
        let output = self.code()?;
        let compression = self.byte()?;
        let skip_silence = self.boolean()?;
        let clearance_db = self.float()?;
        let n = self.byte()? as usize;
        if n > 16 { return Err(SnapshotError::Invalid); }
        let mut curve = Vec::with_capacity(n);
        for _ in 0..n { curve.push(CurvePoint { hz: self.int()?, dbfs: self.int()? as i32 }); }
        let histogram = self.optional(|r| {
            let input = AudioInput { channels: r.code()?, sample_format: r.code()?, hz: r.int()?,
                source: r.code()?, route: r.code()? };
            let measured_hz = r.int()?;
            let mut peaks = [0.; 96];
            for peak in &mut peaks { *peak = r.float()?; }
            Ok(CalibrationHistogram { input, measured_hz, peaks })
        })?;
        let value = AudioEdits { output, compression, skip_silence, clearance_db, curve, histogram };
        valid_audio(&value).then_some(value).ok_or(SnapshotError::Invalid)
    }
    fn settings(&mut self) -> ResultValue<SettingsDraft> {
        let value = Settings {
            theme: self.code()?, retention: self.code()?, seconds: [self.int()?, self.int()?],
            bytes: [self.long()?, self.long()?],
            input: AudioInput { channels: self.code()?, sample_format: self.code()?, hz: self.int()?,
                source: self.code()?, route: self.code()? },
            audio: self.audio()?, directory: self.optional(Self::string)?,
            quick_save: self.boolean()?, quick_save_seconds: self.int()?, auto_start: self.boolean()?,
        };
        Ok(SettingsDraft { value, time_text: [self.string()?, self.string()?], size_text: [self.string()?, self.string()?] })
    }
    fn onboarding(&mut self) -> ResultValue<OnboardingDraft> {
        Ok(OnboardingDraft { enabled: [self.boolean()?, self.boolean()?], original_audio: self.audio()?, audio: self.audio()? })
    }
}

fn valid_audio(a: &AudioEdits) -> bool {
    a.compression <= 8 && (-6. ..=18.).contains(&a.clearance_db) &&
        (a.curve.is_empty() || a.curve.len() <= 16 && a.curve.first().is_some_and(|p| p.hz == 20) &&
            a.curve.last().is_some_and(|p| p.hz == 20_000) && a.curve.windows(2).all(|p| p[0].hz < p[1].hz) &&
            a.curve.iter().all(|p| (-96..=0).contains(&p.dbfs))) &&
        a.histogram.as_ref().is_none_or(|h| (7_000..=192_000).contains(&h.input.hz) &&
            (7_000..=192_000).contains(&h.measured_hz) && h.peaks.iter().all(|x| (-120. ..=0.).contains(x)))
}
