// LSQ2 positional tracker, matching native-ui input/pointer/util/VelocityTracker.kt.
use crate::{Millis, Point};

pub(crate) struct Velocity {
    samples: [(Millis, Point); 20],
    count: usize,
    next: usize,
}
impl Velocity {
    pub fn new(time: Millis, point: Point) -> Self {
        let mut value = Self { samples: [(0, Point::default()); 20], count: 0, next: 0 };
        value.add(time, point); value
    }
    pub fn add(&mut self, time: Millis, point: Point) {
        self.samples[self.next] = (time, point);
        self.next = (self.next + 1) % 20;
        self.count = (self.count + 1).min(20);
    }
    pub fn release(&mut self, time: Millis) {
        if self.count != 0 && time.saturating_sub(self.samples[(self.next + 19) % 20].0) > 40 {
            self.count = 0; self.next = 0;
        }
    }
    pub fn get(&self) -> Point {
        if self.count == 0 { return Point::default(); }
        let newest = self.samples[(self.next + 19) % 20].0;
        let mut previous = newest;
        let mut a = [[0_f32; 20]; 3];
        let mut positions = [Point::default(); 20];
        let mut n = 0;
        for i in 0..self.count {
            let (time, point) = self.samples[(self.next + 19 - i) % 20];
            let age = newest.saturating_sub(time);
            if age > 100 || previous.abs_diff(time) > 40 { break; }
            previous = time;
            positions[n] = point;
            a[0][n] = 1.; a[1][n] = -(age as f32); a[2][n] = a[1][n] * a[1][n];
            n += 1;
        }
        if n < 3 { return Point::default(); }
        let mut q = [[0_f32; 20]; 3];
        let mut r = [[0_f32; 3]; 3];
        for j in 0..3 {
            q[j] = a[j];
            for i in 0..j {
                let dot: f32 = (0..n).map(|h| q[j][h] * q[i][h]).sum();
                for h in 0..n { q[j][h] -= dot * q[i][h]; }
            }
            let norm = (0..n).map(|h| q[j][h] * q[j][h]).sum::<f32>().sqrt().max(1e-6);
            for h in 0..n { q[j][h] /= norm; }
            for i in j..3 { r[j][i] = (0..n).map(|h| q[j][h] * a[i][h]).sum(); }
        }
        let axis = |horizontal| {
            let mut coefficients = [0_f32; 3];
            for i in (0..3).rev() {
                let mut c: f32 = (0..n).map(|h| q[i][h] * if horizontal { positions[h].x } else { positions[h].y }).sum();
                for j in ((i + 1)..3).rev() { c -= r[i][j] * coefficients[j]; }
                coefficients[i] = c / r[i][i];
            }
            let value = coefficients[1] * 1000.;
            if value.is_nan() { 0. } else { value.clamp(-f32::MAX, f32::MAX) }
        };
        Point::new(axis(true), axis(false))
    }
}
