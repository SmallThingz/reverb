use super::*;
use PrefKey::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SilencePoint { pub hz: i32, pub db: i32 }
#[derive(Debug, Clone, PartialEq)]
pub struct SilenceGateConfig { pub enabled: bool, pub points: Vec<SilencePoint>, pub clearance_db: f32 }
impl Default for SilenceGateConfig {
    fn default() -> Self {
        Self {
            enabled: false, clearance_db: 6.0,
            points: [20, 200, 2000, 20000].map(|hz| SilencePoint { hz, db: -50 }).to_vec(),
        }
    }
}
impl SilenceGateConfig {
    pub fn validate(&self) -> io::Result<()> {
        if !(2..=16).contains(&self.points.len()) || !(-6.0..=18.0).contains(&self.clearance_db)
            || self.points.first().map(|p| p.hz) != Some(20) || self.points.last().map(|p| p.hz) != Some(20000)
            || !self.points.windows(2).all(|w| w[0].hz < w[1].hz)
            || !self.points.iter().all(|p| (-96..=0).contains(&p.db))
        { return Err(invalid("invalid silence curve")); }
        Ok(())
    }
    pub fn decode(encoded: Option<&str>) -> io::Result<Self> {
        let Some(encoded) = encoded else { return Ok(Self::default()); };
        let bad = || invalid("invalid silence curve");
        if encoded.encode_utf16().count() > 512 { return Err(bad()); }
        let parts: Vec<_> = encoded.split(';').collect();
        let (enabled, points, clearance) = match parts.as_slice() {
            ["1", enabled, points] => (*enabled, *points, 6.0),
            ["2", enabled, points, clearance] => (*enabled, *points, clearance.trim().parse().map_err(|_| bad())?),
            _ => return Err(bad()),
        };
        let enabled = match enabled { "0" => false, "1" => true, _ => return Err(bad()) };
        let points = points.split(',').map(|p| {
            let (hz, db) = p.split_once(':').ok_or_else(bad)?;
            Ok(SilencePoint { hz: hz.parse().map_err(|_| bad())?, db: db.parse().map_err(|_| bad())? })
        }).collect::<io::Result<Vec<_>>>()?;
        let config = Self { enabled, points, clearance_db: clearance };
        config.validate()?;
        Ok(config)
    }
    pub fn encode(&self) -> io::Result<String> {
        use fmt::Write;
        self.validate()?;
        let mut output = format!("2;{};", u8::from(self.enabled));
        for (i, point) in self.points.iter().enumerate() {
            if i != 0 { output.push(','); }
            let _ = write!(output, "{}:{}", point.hz, point.db);
        }
        let _ = write!(output, ";{:?}", self.clearance_db);
        Ok(output)
    }
    pub fn threshold(&self, hz: f64) -> Option<f64> {
        let first = self.points.first()?;
        if hz <= f64::from(first.hz) { return Some(f64::from(first.db)); }
        for pair in self.points.windows(2) {
            let (a, b) = (pair[0], pair[1]);
            if hz <= f64::from(b.hz) {
                let x = f64::from(a.hz).log10();
                return Some(f64::from(a.db) + (hz.log10() - x) / (f64::from(b.hz).log10() - x) * f64::from(b.db - a.db));
            }
        }
        self.points.last().map(|p| f64::from(p.db))
    }
}

pub const SILENCE_GRAPH_BINS: usize = 96;
#[derive(Debug, Clone, PartialEq)]
pub struct SilenceHistogram {
    pub input: AudioInput, pub measured_rate: i32, pub peaks: [f32; SILENCE_GRAPH_BINS],
}
impl SilenceHistogram {
    fn valid(&self) -> bool {
        (7000..=192000).contains(&self.input.rate) && (7000..=192000).contains(&self.measured_rate)
            && self.peaks.iter().all(|v| (-120.0..=0.0).contains(v))
    }
    pub fn decode(raw: Option<&str>) -> Option<Self> {
        let raw = raw?;
        if raw.encode_utf16().count() > 2048 { return None; }
        let mut fields = raw.split(';');
        if fields.next()? != "1" { return None; }
        let mut code = || fields.next()?.parse::<i32>().ok();
        let input = AudioInput {
            rate: code()?, sample_format: PcmSampleFormat::from_code(code()?)?,
            channel: ChannelMode::from_code(code()?)?, source: AudioSourceMode::from_code(code()?)?,
            route: InputRouteMode::from_code(code()?)?,
        };
        let measured_rate = code()?;
        let mut levels = fields.next()?.split(',');
        let mut peaks = [0.0; SILENCE_GRAPH_BINS];
        for peak in &mut peaks { *peak = levels.next()?.trim().parse().ok()?; }
        if levels.next().is_some() || fields.next().is_some() { return None; }
        let result = Self { input, measured_rate, peaks };
        result.valid().then_some(result)
    }
    pub fn encode(&self) -> io::Result<String> {
        use fmt::Write;
        if !self.valid() { return Err(invalid("invalid calibration histogram")); }
        let input = self.input;
        let mut raw = format!("1;{};{};{};{};{};{};", input.rate, input.sample_format.code(), input.channel.code(),
            input.source.code(), input.route.code(), self.measured_rate);
        for (i, peak) in self.peaks.iter().enumerate() {
            if i != 0 { raw.push(','); }
            let _ = write!(raw, "{peak:?}");
        }
        if raw.len() > 2048 { return Err(invalid("oversized calibration histogram")); }
        Ok(raw)
    }
}
#[derive(Debug, Clone, PartialEq)]
pub struct SilencePreferenceSnapshot {
    /// Raw present value, even when malformed. None means genuinely absent.
    pub raw: Option<PrefValue>,
    pub config: SilenceGateConfig,
    pub valid: bool,
}
impl SilencePreferenceSnapshot {
    pub(super) fn decode(raw: &PreferenceMap) -> Self {
        let config = strict_string(raw, SILENCE_GATE).and_then(SilenceGateConfig::decode);
        let valid = config.is_ok();
        Self { raw: raw.get(&SILENCE_GATE).cloned(), config: config.unwrap_or_default(), valid }
    }
}

impl<B: PreferenceBackend> RecorderPreferences<B> {
    pub fn silence(&self) -> io::Result<(SilencePreferenceSnapshot, u64)> {
        let owner = lock(&self.transaction)?;
        if owner.write_uncertain.contains(&SILENCE_GATE) { return Err(invalid("uncertain silence configuration")); }
        let value = SilencePreferenceSnapshot::decode(&self.backend.snapshot()?);
        if !value.valid { return Err(invalid("unreadable silence configuration")); }
        Ok((value, owner.silence_revision))
    }
    pub fn save_silence(&self, expected: &SilencePreferenceSnapshot, config: SilenceGateConfig)
        -> PreferenceResult<SilencePreferenceSnapshot> {
        let mut owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let current = SilencePreferenceSnapshot::decode(&raw);
        if !current.valid || current.raw != expected.raw || owner.write_uncertain.contains(&SILENCE_GATE) {
            return Err(invalid("silence settings changed").into());
        }
        let encoded = PrefValue::String(config.encode()?);
        let changes = [(SILENCE_GATE, Some(encoded.clone()))].into();
        let result = commit_or_restore(&self.backend, &raw, &changes);
        owner.remember_uncertainty(&changes, &result);
        result?;
        owner.silence_revision = owner.silence_revision.saturating_add(1);
        Ok(SilencePreferenceSnapshot { raw: Some(encoded), config, valid: true })
    }
}
