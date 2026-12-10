//! Native duration dial math and visual episode. Draft authority stays in AppUi.
use crate::{Millis, Rect};

#[derive(Clone, Copy)]
pub(crate) struct Values { step: u32, regular: u32, extra: [u32; 2], extras: usize }
impl Values {
    fn new(step: u32, max: u32, current: u32, boundary: bool) -> Self {
        let mut result = Self { step, regular: max / step + 1, extra: [0; 2], extras: 0 };
        if boundary && max % step != 0 { result.extra[0] = max; result.extras = 1; }
        if (current > max || current % step != 0) && !result.extra[..result.extras].contains(&current) {
            result.extra[result.extras] = current; result.extras += 1;
            result.extra[..result.extras].sort_unstable();
        }
        result
    }
    pub fn count(self) -> u32 { self.regular + self.extras as u32 }
    fn extra_index(self, at: usize) -> u32 { (self.extra[at] / self.step + 1).min(self.regular) + at as u32 }
    pub fn at(self, mut index: u32) -> u32 {
        for i in (0..self.extras).rev() {
            let at = self.extra_index(i);
            if index == at { return self.extra[i]; }
            if index > at { index -= 1; }
        }
        index * self.step
    }
    fn index(self, value: u32) -> u32 {
        if let Some(i) = self.extra[..self.extras].iter().position(|&v| v == value) { return self.extra_index(i); }
        value / self.step + self.extra[..self.extras].iter().filter(|&&v| v < value).count() as u32
    }
}
#[derive(Clone, Copy)]
pub(crate) struct Column { pub position: f64, pub values: Values }
impl Column {
    pub fn value(self, logical: i64) -> u32 { self.values.at(logical.rem_euclid(i64::from(self.values.count())) as u32) }
    pub fn selected(self) -> u32 { self.value(self.position.round_ties_even() as i64) }
}
#[derive(Clone, Copy)]
struct Touch { column: usize, down: f32, position: f64, dragged: bool }
#[derive(Clone, Copy)]
struct Snap { column: usize, from: f64, to: f64, elapsed: f64, last: Millis }
pub(crate) struct Settled { pub seconds: Option<u32> }
pub(crate) struct DurationWheel {
    pub columns: [Column; 4], pub maximum: f64,
    canonical: f64, published: u32, profile: u8, touch: Option<Touch>, snap: Option<Snap>,
}
impl Default for DurationWheel {
    fn default() -> Self {
        let column = Column { position: 0., values: Values::new(1, 0, 0, true) };
        let mut result = Self { columns: [column; 4], maximum: 0., canonical: 0., published: 0, profile: 0, touch: None, snap: None };
        result.columns[3].values = Values::new(1, 2, 0, true);
        result.rebuild([0; 3]); result
    }
}
impl DurationWheel {
    pub fn active(&self) -> bool { self.touch.is_some() || self.snap.is_some() }
    pub fn animating(&self) -> bool { self.snap.is_some() }
    pub fn parts(&self) -> [u32; 3] { std::array::from_fn(|i| self.columns[i].selected()) }
    pub fn total(&self) -> u32 {
        let [h, m, s] = self.parts(); (u64::from(h) * 3_600 + u64::from(m.min(59)) * 60 + u64::from(s.min(59))).min(i32::MAX as u64) as u32
    }
    pub fn description(&self) -> String {
        let [h,m,s] = parts(self.published); format!("{h}:{m:02}:{s:02} {}x", [1,5,15][usize::from(self.profile)])
    }
    pub fn bind(&mut self, current: f64, maximum: f64) {
        let maximum = safe(maximum);
        if self.maximum != maximum {
            let previous_whole = whole(self.maximum);
            self.maximum = maximum;
            let selected = self.total();
            let shown = if self.active() { selected } else { display(self.canonical, maximum) };
            if previous_whole != whole(maximum) || shown != selected {
                if !self.active() { self.published = shown; }
                self.rebuild(parts(shown));
            }
        }
        if self.active() { return; }
        let current = safe(current);
        if self.canonical != current {
            self.canonical = current;
            let shown = display(current, maximum);
            if shown != self.published { self.published = shown; self.rebuild(parts(shown)); }
        }
    }
    fn rebuild(&mut self, [h,m,s]: [u32; 3]) {
        let [mh,mm,ms] = parts(whole(self.maximum));
        let step = [1,5,15][usize::from(self.profile)];
        let constrained_m = h == mh;
        let constrained_s = constrained_m && m == mm;
        let specs = [(1,mh,h,true), (step,if constrained_m {mm} else {59},m.min(59),constrained_m),
            (step,if constrained_s {ms} else {59},s.min(59),constrained_s)];
        for (column, (step,max,value,boundary)) in self.columns[..3].iter_mut().zip(specs) {
            column.values = Values::new(step,max,value,boundary);
            column.position = f64::from(column.values.index(value));
        }
    }
    pub fn begin(&mut self, column: usize, y: f32) {
        self.snap = None;
        self.touch = Some(Touch { column, down: y, position: self.columns[column].position, dragged: false });
    }
    pub fn move_to(&mut self, y: f32, slop: f32) {
        if let Some(touch) = self.touch.as_mut() {
            let delta = y - touch.down;
            touch.dragged |= delta.abs() > slop;
            self.columns[touch.column].position = touch.position - f64::from(delta / 56.);
        }
    }
    pub fn suppress_tap(&mut self) { if let Some(touch) = self.touch.as_mut() { touch.dragged = true; } }
    pub fn up(&mut self, y: f32, height: f32, now: Millis, scale: f32) -> Option<Settled> {
        let touch = self.touch.take()?;
        if !touch.dragged {
            if y < height / 3. { self.columns[touch.column].position -= 1.; }
            else if y > height * 2. / 3. { self.columns[touch.column].position += 1.; }
        }
        self.snap(touch.column, now, scale)
    }
    pub fn step(&mut self, column: usize, direction: f32, now: Millis, scale: f32) -> Option<Settled> {
        self.snap = None;
        self.columns[column].position += f64::from(direction.signum());
        self.snap(column, now, scale)
    }
    fn snap(&mut self, column: usize, now: Millis, scale: f32) -> Option<Settled> {
        let from = self.columns[column].position; let to = from.round_ties_even();
        if (to-from).abs() < 0.0001 || scale == 0. {
            self.columns[column].position = to; return Some(self.settle(column));
        }
        self.snap = Some(Snap { column, from, to, elapsed: 0., last: now }); None
    }
    pub fn frame(&mut self, now: Millis, scale: f32) -> Option<Settled> {
        let snap = self.snap.as_mut()?;
        if scale == 0. { snap.elapsed = 150.; }
        else { snap.elapsed += now.saturating_sub(snap.last) as f64 / f64::from(if scale.is_finite() && scale > 0. {scale} else {1.}); }
        snap.last = now;
        let p = (snap.elapsed / 150.).clamp(0.,1.) as f32;
        let remaining = 1.-p;
        self.columns[snap.column].position = snap.from + (snap.to-snap.from) * f64::from(1.-remaining*remaining*remaining);
        if p < 1. { return None; }
        let column = snap.column; self.snap = None; Some(self.settle(column))
    }
    fn settle(&mut self, column: usize) -> Settled {
        let selected = self.parts();
        if column == 3 {
            self.profile = self.columns[3].selected() as u8;
            self.columns[3].position = f64::from(self.profile);
        }
        self.rebuild(selected);
        let seconds = self.total(); self.canonical = f64::from(seconds);
        let changed = seconds != self.published; self.published = seconds;
        Settled { seconds: changed.then_some(seconds) }
    }
    pub fn cancel_touch(&mut self) -> bool {
        if self.touch.is_none() { return false; }
        self.release(); true
    }
    pub fn release(&mut self) {
        self.touch = None; self.snap = None;
        self.columns[3].position = f64::from(self.profile);
        self.published = display(self.canonical,self.maximum); self.rebuild(parts(self.published));
    }
    pub fn error_mask(&self) -> u8 {
        let [h,m,s] = self.parts(); let [mh,mm,ms] = parts(whole(self.maximum));
        if h > mh {7} else if h < mh {0} else if m > mm {6} else if m < mm {0} else if s > ms {4} else {0}
    }
}
pub(crate) fn column_at(rect: Rect, x: f32) -> Option<usize> {
    let x = x-rect.left; let profile = rect.width() * 0.81;
    if x >= profile && x <= rect.width() { return Some(3); }
    let right = (profile-14.).max(1.); let width = right/3.;
    if x < 0. || x > right { return None; }
    (0..3).find(|&i| (x-width*(i as f32+0.5)).abs() <= width*0.40)
}
fn safe(value: f64) -> f64 { if value.is_finite() {value.max(0.)} else {0.} }
fn whole(value: f64) -> u32 { safe(value).floor().min(i32::MAX as f64) as u32 }
fn display(value: f64, max: f64) -> u32 { (if value > max {value.ceil()} else {value.floor()}).clamp(0.,i32::MAX as f64) as u32 }
fn parts(value: u32) -> [u32; 3] { [value/3_600,value%3_600/60,value%60] }

/// Native notification wheel's retained default critically-damped Float spring.
pub(crate) struct Expansion {
    pub value: f32, pub target: f32,
    velocity: f32, from: f32, initial_velocity: f32,
    elapsed: f64, last: Option<Millis>, duration: u64, pub running: bool,
}
impl Expansion {
    pub fn new(value: f32) -> Self { Self { value,target:value,velocity:0.,from:value,initial_velocity:0.,elapsed:0.,last:None,duration:0,running:false } }
    pub fn bind(&mut self, target: f32, scale: f32, shown: bool) {
        if self.target != target {
            self.from = self.value; self.initial_velocity = self.velocity; self.target = target;
            self.elapsed = 0.; self.running = true;
            self.duration = spring_duration((self.from-target)/0.01,self.initial_velocity/0.01);
        }
        if !shown || scale == 0. { self.snap(); }
    }
    pub fn snap(&mut self) { self.value = self.target; self.velocity = 0.; self.running = false; self.last = None; self.elapsed = 0.; }
    pub fn frame(&mut self, now: Millis, scale: f32) {
        if !self.running { return; }
        if scale == 0. { self.snap(); return; }
        if let Some(last) = self.last { self.elapsed += now.saturating_sub(last) as f64/f64::from(if scale.is_finite() && scale>0. {scale} else {1.}); }
        self.last = Some(now);
        let millis = ((self.elapsed*1_000_000.) as f32 as u64)/1_000_000;
        if millis >= self.duration { self.snap(); return; }
        let t = millis as f64/1000.; let frequency = 1500_f64.sqrt();
        let a = f64::from(self.from-self.target);
        let b = f64::from(self.initial_velocity)+frequency*a;
        let decay = (-frequency*t).exp();
        self.value = ((a+b*t)*decay+f64::from(self.target)) as f32;
        self.velocity = (((a+b*t)*decay*(-frequency))+b*decay) as f32;
    }
}
// Pinned SpringEstimation's critical branch (normalized visibility threshold=1).
fn spring_duration(position: f32, velocity: f32) -> u64 {
    if position == 0. && velocity == 0. { return 0; }
    let damping = 2.*1500_f64.sqrt();
    let r = (-damping+(damping*damping-4.*1500.).max(0.).sqrt())*0.5;
    let c1 = f64::from(position.abs());
    let c2 = f64::from(if position<0. {-velocity} else {velocity})-r*c1;
    let t1 = (1./c1).abs().ln()/r;
    let guess = (1./c2).abs().ln(); let mut t2 = guess;
    for _ in 0..6 { t2 = guess-(t2/r).abs().ln(); }
    t2 /= r;
    let mut t = if !t1.is_finite() {t2} else if !t2.is_finite() {t1} else {t1.max(t2)};
    let inflection = -(r*c1+c2)/(r*c2);
    let x = c1*(r*inflection).exp()+c2*inflection*(r*inflection).exp();
    let delta = if inflection.is_nan() || inflection<=0. {-1.}
        else if -x<1. {if c2<0. && c1>0. {t=0.;} -1.}
        else {t=-(2./r)-(c1/c2); 1.};
    for _ in 0..100 {
        let previous = t; let decay = (r*t).exp();
        t -= ((c1+c2*t)*decay+delta)/((c2*(r*t+1.)+c1*r)*decay);
        if !((previous-t).abs()>0.001) { break; }
    }
    (t*1000.) as u64
}
