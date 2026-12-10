//! One decoder-independent shuttle cursor. The caller owns queue admission: discard
//! stale reads and reset only after a contracted/reversed native queue is quiet.
//! Feed each returned Job to Asset::render, submit once, and enqueue Packet.job as
//! its consumed-position clock. If next returns None, settle may owe a faded tail.
use super::source::{Bounds, Job};
use std::time::{Duration, Instant};

const GRAIN: f64 = 0.024;
const HOP: f64 = 0.016;
const OVERLAP: f64 = 0.008;
const EDGE: f64 = 0.002;
const REANCHOR: f64 = HOP * 4.;
const FRESH: Duration = Duration::from_millis(24);

#[derive(Clone, Copy)]
pub(super) struct Command {
    pub position: f64,
    /// Signed source seconds per wall second, not the puck's percentage.
    pub rate: f64,
    pub sampled_at: Instant,
    pub bounds: Bounds,
}
pub(super) struct Packet { pub job: Job, pub pcm: Vec<[f32; 2]> }
#[derive(Clone, Copy, PartialEq)]
enum Mode { Unity, Grain }
struct Plan {
    job: Job, anchor: f64, mode: Mode, isolated: bool, boundary: bool,
    fade: bool,
}
struct Tail { packet: Packet, mode: Mode }

pub(super) struct Scheduler {
    hz: u32,
    bounds: Option<Bounds>,
    direction: f64,
    anchor: Option<f64>,
    /// End of submitted material, never an instruction to display queued progress.
    settled: Option<f64>,
    unity_edge: Option<i64>,
    mode: Option<Mode>,
    unity_since: Option<Instant>,
    continuous: bool,
    primed: bool,
    fade: bool,
    blocked: bool,
    tail: Option<Tail>,
    in_flight: Option<Plan>,
    last_write: Option<Instant>,
}
impl Scheduler {
    pub fn new(output_hz: u32) -> Self {
        Self { hz: output_hz, bounds: None, direction: 0., anchor: None,
            settled: None, unity_edge: None, mode: None, unity_since: None,
            continuous: false, primed: false, fade: true, blocked: false,
            tail: None, in_flight: None, last_write: None }
    }
    /// Cancellation discards retained PCM; it must never audition a release tail.
    pub fn reset(&mut self) { *self = Self::new(self.hz); }

    fn command(&mut self, mut c: Command) -> Option<Command> {
        if !(1..=768_000).contains(&self.hz) || self.blocked || !c.bounds.lo.is_finite()
            || !c.bounds.hi.is_finite() || c.bounds.lo < 0. || c.bounds.hi < c.bounds.lo
            // Unity uses exact integer frame boundaries, including at long durations.
            || c.bounds.hi * f64::from(self.hz) >= (1u64 << 53) as f64 { return None; }
        c.position = c.bounds.clamp(c.position);
        c.rate = if c.rate.is_finite() { c.rate.clamp(-4096., 4096.) } else { 0. };
        let sign = if c.rate == 0. { self.direction } else { c.rate.signum() };
        if self.bounds.is_some_and(|old| !c.bounds.contains(old)) ||
            (self.direction != 0. && sign != 0. && self.direction != sign) {
            // A software tail cannot silence already queued audio. Require the
            // actor's physical epoch reset instead of silently mixing directions.
            self.blocked = true;
            return None;
        }
        self.bounds = Some(c.bounds);
        self.direction = sign;
        Some(c)
    }
    fn frames(&self, seconds: f64) -> usize { (seconds * f64::from(self.hz)).round().max(1.) as usize }
    fn restart_cursor(&mut self) {
        self.anchor = None;
        self.settled = None;
        self.unity_edge = None;
        self.mode = None;
        self.unity_since = None;
        self.fade = true;
    }
    fn far(&self, target: f64, sign: f64) -> bool {
        let from = if self.mode == Some(Mode::Unity) {
            self.unity_edge.map(|frame| frame as f64 / f64::from(self.hz))
        } else { self.anchor };
        from.is_some_and(|old| (target - old) * sign > REANCHOR)
    }
    fn mode(&mut self, c: Command) -> Mode {
        let continuous = continuous(c.rate);
        if (c.rate.abs() - 1.).abs() > 0.0001 {
            self.unity_since = None;
            self.continuous = continuous;
            return Mode::Grain;
        }
        // Do not toggle stream/grain mode on one isolated unity command.
        if self.mode == Some(Mode::Grain) && self.continuous {
            let since = *self.unity_since.get_or_insert(c.sampled_at);
            if c.sampled_at.saturating_duration_since(since) < Duration::from_millis(16) {
                return Mode::Grain;
            }
        }
        self.continuous = false;
        Mode::Unity
    }

    pub fn next(&mut self, command: Command, now: Instant) -> Option<Job> {
        if self.in_flight.is_some() { return None; }
        let c = self.command(command)?;
        if c.rate == 0. || c.bounds.hi <= c.bounds.lo { return None; }
        let fresh = now.saturating_duration_since(c.sampled_at) <= FRESH;
        // Opening a source may outlast freshness; prime once, never free-run on a
        // stalled gesture. Projection is bounded independently of animation speed.
        if self.primed && !fresh { return None; }
        let target = target(c, now);
        if self.far(target, self.direction) {
            if self.tail.is_some() { return None; }
            self.restart_cursor();
        }
        let mode = self.mode(c);
        let plan = if mode == Mode::Unity { self.unity(c, target)? }
            else { self.grain(c, target, fresh)? };
        let job = plan.job;
        self.in_flight = Some(plan);
        Some(job)
    }

    fn unity(&self, c: Command, target: f64) -> Option<Plan> {
        let hz = f64::from(self.hz);
        let lower = ceil_frame(c.bounds.lo * hz);
        let upper = floor_frame(c.bounds.hi * hz);
        if upper <= lower { return None; }
        let sign = self.direction as i64;
        let hop = self.frames(HOP) as i64;
        let prime = self.frames(GRAIN) as i64;
        let target = (target * hz).round().clamp(lower as f64, upper as f64) as i64;
        // An unsubmitted overlap is the source edge of a mode transition. Never
        // resume at the grain's rendered end and skip that still-inaudible region.
        let transition = if self.mode != Some(Mode::Unity) {
            self.tail.as_ref().map(|t| t.packet.job.at).or(self.settled)
                .map(|at| (at * hz).round() as i64)
        } else { None };
        let previous = transition.or(self.unity_edge)
            .or_else(|| self.settled.map(|at| (at * hz).round() as i64));
        let at = match previous {
            Some(at) => at.clamp(lower, upper),
            None if sign > 0 && target == upper => (upper - prime).max(lower),
            None if sign < 0 && target == lower => (lower + prime).min(upper),
            None => target,
        };
        let remaining = if sign > 0 { upper - at } else { at - lower };
        if remaining <= 0 { return None; }
        let count = if previous.is_none() { prime } else { hop };
        let count = if remaining <= count + self.frames(EDGE) as i64 { remaining } else { count };
        if previous.is_some() && ((at - target) * sign > hop || (at - target) * sign + count > 2 * hop) {
            return None;
        }
        let bounds = Bounds { lo: lower as f64 / hz, hi: upper as f64 / hz };
        let job = Job { at: at as f64 / hz, step: sign as f64 / hz, frames: count as usize, bounds };
        Some(Plan { job, anchor: job.at, mode: Mode::Unity, isolated: false,
            boundary: count == remaining, fade: self.fade })
    }

    fn grain(&self, c: Command, target: f64, fresh: bool) -> Option<Plan> {
        let sign = self.direction;
        let mag = c.rate.abs();
        let pitch = pitch(c.rate);
        let cadenced = continuous(c.rate) || mag < 1.;
        let transition = (self.mode == Some(Mode::Unity)).then(||
            self.tail.as_ref().map(|t| t.packet.job.at)).flatten();
        // Once the unity tail has already been submitted, changing rate is not
        // permission to run ahead of the gesture again. Wait at that exact edge.
        let edge = self.settled.or_else(|| (self.mode == Some(Mode::Unity)).then(||
            self.unity_edge.map(|n| n as f64 / f64::from(self.hz))).flatten());
        let anchor = if let Some(at) = transition { at }
        else if let Some(at) = edge {
            let lead = if cadenced { OVERLAP * mag } else { 0. };
            if (at - target) * sign > lead { return None; }
            at
        } else if let Some(previous) = self.anchor {
            let advance = (target - previous) * sign;
            if cadenced {
                let hop = (HOP * mag).max(OVERLAP * pitch);
                if advance + 1e-9 < hop - OVERLAP * mag { return None; }
                previous + sign * hop
            } else {
                if advance + 1e-9 < HOP { return None; }
                previous + sign * advance.min(HOP * mag.max(1.))
            }
        } else { target };
        let anchor = c.bounds.clamp(anchor);
        let preserve = transition.is_some() || edge.is_some() || cadenced && self.anchor.is_some();
        let span = GRAIN * pitch;
        let at = if preserve { anchor } else if sign > 0. {
            anchor.min(c.bounds.hi - span).max(c.bounds.lo)
        } else { anchor.max(c.bounds.lo + span).min(c.bounds.hi) };
        let step = sign * pitch / f64::from(self.hz);
        let remaining = if sign > 0. { c.bounds.hi - at } else { at - c.bounds.lo };
        let available = floor_frame(remaining / step.abs()).max(0) as usize;
        let count = self.frames(GRAIN).min(available);
        if count == 0 { return None; }
        let boundary = available <= count;
        let sparse = mag < 1. && !continuous(c.rate);
        let isolated = self.tail.is_none() && (!fresh || boundary || sparse &&
            sparse_wait(anchor, target + c.rate * OVERLAP, c.rate));
        Some(Plan { job: Job { at, step, frames: count, bounds: c.bounds }, anchor,
            mode: Mode::Grain, isolated, boundary, fade: self.fade })
    }

    /// Only the matching admitted decode may advance the cursor. The caller must
    /// additionally reject the old queue epoch, even if its Job happens to match.
    pub fn submit(&mut self, job: Job, mut pcm: Vec<[f32; 2]>) -> Option<Packet> {
        let plan = self.in_flight.as_ref()?;
        if !same_job(plan.job, job) || self.blocked { return None; }
        let plan = self.in_flight.take()?;
        pcm.truncate(job.frames);
        if pcm.is_empty() { return None; }
        let frames = pcm.len();
        let boundary = plan.boundary || frames < job.frames;
        let end = job.edge(frames);
        let previous = self.tail.take();
        let prepend = plan.mode == Mode::Unity && previous.as_ref().is_some_and(|t|
            t.mode == Mode::Unity && t.packet.job.step == job.step &&
            (t.packet.job.edge(t.packet.pcm.len()) - job.at).abs() <= job.step.abs() * 1e-6);
        let clock;
        if prepend {
            let mut previous = previous.unwrap().packet;
            // Expansion admits the new suffix without clamping its clock to the
            // previous tail's narrower upper edge.
            clock = Job { bounds: job.bounds, ..previous.job };
            previous.pcm.append(&mut pcm);
            pcm = previous.pcm;
        } else {
            clock = job;
            if let Some(previous) = previous {
                let mixed = previous.packet.pcm.len().min(pcm.len());
                for (i, sample) in pcm[..mixed].iter_mut().enumerate() {
                    let blend = smooth((i + 1) as f32 / (mixed + 1) as f32);
                    for (channel, value) in sample.iter_mut().enumerate() {
                        *value = previous.packet.pcm[i][channel] * (1. - blend) + *value * blend;
                    }
                }
            } else if plan.fade {
                fade(&mut pcm, self.frames(EDGE), false);
            }
        }
        self.last_write = Some(Instant::now());
        self.primed = true;
        self.fade = false;
        self.mode = Some(plan.mode);
        self.anchor = Some(if boundary { end } else { plan.anchor });
        self.unity_edge = (plan.mode == Mode::Unity).then(|| (end * f64::from(self.hz)).round() as i64);
        self.settled = None;
        let keep = if boundary || plan.isolated { 0 }
            else if plan.mode == Mode::Unity { self.frames(EDGE).min(pcm.len()) }
            else { self.frames(OVERLAP).min(pcm.len() / 3) };
        if keep == 0 {
            fade(&mut pcm, self.frames(EDGE), true);
            self.settled = Some(end);
            self.fade = true;
        } else {
            let body = pcm.len() - keep;
            let tail = pcm.split_off(body);
            self.tail = Some(Tail { packet: Packet {
                job: Job { at: clock.edge(body), frames: keep, ..clock }, pcm: tail,
            }, mode: plan.mode });
        }
        (!pcm.is_empty()).then(|| Packet { job: Job { frames: pcm.len(), ..clock }, pcm })
    }

    /// Call only when output can accept a packet and no decode is in flight.
    /// Fresh continuous waits keep their overlap; stale/slow waits settle once.
    pub fn settle(&mut self, command: Command, now: Instant) -> Option<Packet> {
        if self.in_flight.is_some() { return None; }
        let c = self.command(command)?;
        let age = now.saturating_duration_since(c.sampled_at);
        let target = target(c, now);
        let distant = c.rate != 0. && self.far(target, self.direction);
        let sparse = c.rate.abs() < 1. && !continuous(c.rate) && self.anchor.is_some_and(|at|
            sparse_wait(at, target, c.rate)) && self.last_write.is_some_and(|last|
                now.saturating_duration_since(last) >= Duration::from_millis(8));
        let unity_idle = self.mode == Some(Mode::Unity) && self.last_write.is_some_and(|last|
            now.saturating_duration_since(last) >= Duration::from_millis(20));
        if c.rate != 0. && age <= FRESH && !distant && !sparse && !unity_idle { return None; }
        let tail = self.tail.take();
        if c.rate == 0. || distant { self.restart_cursor(); }
        else if let Some(tail) = &tail {
            self.settled = Some(tail.packet.job.edge(tail.packet.pcm.len()));
            self.fade = true;
        }
        let mut packet = tail?.packet;
        fade(&mut packet.pcm, self.frames(EDGE), true);
        Some(packet)
    }
}

fn pitch(rate: f64) -> f64 {
    let mag = rate.abs();
    if mag <= 1. { 1. } else { (1. + 0.06 * mag.log2()).min(3.) }
}
fn continuous(rate: f64) -> bool { (rate.abs() - pitch(rate)).abs() * HOP <= pitch(rate) * OVERLAP }
fn target(c: Command, now: Instant) -> f64 {
    let elapsed = now.saturating_duration_since(c.sampled_at);
    let projection = if elapsed <= FRESH && (continuous(c.rate) || c.rate.abs() < 1.) {
        c.rate * elapsed.as_secs_f64()
    } else { 0. };
    c.bounds.clamp(c.position + projection)
}
fn sparse_wait(previous: f64, target: f64, rate: f64) -> bool {
    let progress = ((target - previous) * rate.signum()).max(0.);
    OVERLAP * pitch(rate) - progress > 2. * OVERLAP * rate.abs()
}
fn smooth(t: f32) -> f32 { t * t * (3. - 2. * t) }
fn fade(pcm: &mut [[f32; 2]], edge: usize, out: bool) {
    let n = edge.min(pcm.len());
    for i in 0..n {
        let index = if out { pcm.len() - 1 - i } else { i };
        // Terminal silence is exact, including a one-frame truncated grain.
        let gain = if out { smooth(i as f32 / n.saturating_sub(1).max(1) as f32) }
            else { smooth((i + 1) as f32 / (n + 1) as f32) };
        pcm[index][0] *= gain;
        pcm[index][1] *= gain;
    }
}
fn same_job(a: Job, b: Job) -> bool {
    a.at == b.at && a.step == b.step && a.frames == b.frames && a.bounds == b.bounds
}
fn integral(value: f64) -> f64 {
    let nearest = value.round();
    if (value - nearest).abs() <= 8. * f64::EPSILON * value.abs().max(1.) { nearest } else { value }
}
fn ceil_frame(value: f64) -> i64 { integral(value).ceil() as i64 }
fn floor_frame(value: f64) -> i64 { integral(value).floor() as i64 }
