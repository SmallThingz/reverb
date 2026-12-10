use crate::*;

pub(crate) struct Editor {
    pub target: Timeline, pub data: TimelineData, pub selection: Selection,
    pub full: bool, pub frozen_blob: Option<(Point, f32)>,
    pub opened_at: Millis, pub waveform_requested: bool,
}
impl Editor {
    pub fn new(target: Timeline, mut data: TimelineData, full: bool, opened_at: Millis) -> Option<Self> {
        if !data.duration.is_finite() || data.duration <= 0. { return None; }
        let end = data.duration;
        let mut selection = if full { Selection { start: 0., end, edge: Edge::Start } }
            else { data.initial.unwrap_or(Selection { start: 0., end, edge: Edge::Start }) };
        let gap = if data.minimum_gap.is_finite() { data.minimum_gap.clamp(0., end) } else { 0. };
        data.minimum_gap = gap;
        selection.start = safe(selection.start).clamp(0., end - gap);
        selection.end = safe(selection.end).clamp(selection.start + gap, end);
        Some(Self { target, data, selection, full, opened_at, frozen_blob: None, waveform_requested: false })
    }
    pub fn at(&self) -> f64 { match self.selection.edge { Edge::Start => self.selection.start, Edge::End => self.selection.end } }
    pub fn at_fraction(&mut self, f: f32) -> f64 { self.move_to(f as f64 * self.data.duration) }
    pub fn move_to(&mut self, t: f64) -> f64 {
        self.selection = move_selection(self.selection, self.data.minimum_gap, self.data.duration, t);
        self.at()
    }
    pub fn duration_limit(&self) -> f64 {
        let reachable = match self.selection.edge { Edge::Start => self.selection.end, Edge::End => self.data.duration - self.selection.start };
        self.data.export_limit.filter(|limit| limit.is_finite() && *limit > 0.).map_or(reachable, |limit| reachable.min(limit)).max(0.)
    }
    pub fn set_duration(&mut self, duration: f64) {
        let max = self.duration_limit();
        let gap = self.data.minimum_gap.min(max);
        let duration = safe(duration).clamp(gap, max);
        // Resize only the chosen endpoint; the opposite edge is the wheel's anchor.
        match self.selection.edge {
            Edge::Start => self.selection.start = (self.selection.end - duration).max(0.),
            Edge::End => self.selection.end = (self.selection.start + duration).min(self.data.duration),
        }
        if self.selection.end - self.selection.start > max {
            match self.selection.edge {
                Edge::Start => self.selection.start = f64::from_bits(self.selection.start.to_bits() + 1).min(self.selection.end),
                Edge::End => self.selection.end = f64::from_bits(self.selection.end.to_bits() - 1).max(self.selection.start),
            }
        }
    }
}

pub(crate) fn safe(v: f64) -> f64 { if v.is_finite() { v } else { 0. } }
pub(crate) fn unit(v: f32) -> f32 { if v.is_finite() { v.clamp(0., 1.) } else { 0. } }

pub(crate) fn duration(seconds: f64) -> String {
    let n = safe(seconds).max(0.).floor() as u64;
    if n < 3600 { format!("{}:{:02}", n / 60, n % 60) } else { format!("{}:{:02}:{:02}", n / 3600, n / 60 % 60, n % 60) }
}
pub(crate) fn range_time(seconds: f64) -> String {
    let n = (safe(seconds).max(0.) * 10.).floor() as u64;
    format!("{}.{:01}", duration((n / 10) as f64), n % 10)
}

pub(crate) fn size(bytes: u64) -> String { format!("{:.1} MiB", bytes as f64 / 1_048_576.) }

pub(crate) fn move_selection(mut s: Selection, minimum_gap: f64, max: f64, t: f64) -> Selection {
    let gap = safe(minimum_gap).clamp(0., max);
    match s.edge {
        Edge::Start => {
            s.start = safe(t).clamp(0., max - gap);
            s.end = s.end.max(s.start + gap);
        }
        Edge::End => {
            s.end = safe(t).clamp(gap, max);
            s.start = s.start.min(s.end - gap);
        }
    }
    s
}
