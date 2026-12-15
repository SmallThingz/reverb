//! Spatial keyboard selection over Android's measured Rects. No View identity
//! or accessibility/platform dispatch crosses JNI.
//! Algorithm adapted from AndroidX ui 1.11.2 TwoDimensionalFocusSearch.
//! Copyright 2021 The Android Open Source Project. Apache License 2.0.
//! License text: app/src/main/java/app/smallthingz/reverb/nativeui/interaction/LICENSE-2.0.txt.

pub type Rect = [f32; 4]; // left, top, right, bottom
pub const HEAD: usize = 8;
pub const STRIDE: usize = 5; // placed + Rect

#[derive(Clone, Copy)]
enum Direction {
    Left,
    Right,
    Up,
    Down,
}
use Direction::*;

impl Direction {
    fn new(value: i32) -> Self {
        match value & 3 {
            0 => Left,
            1 => Right,
            2 => Up,
            _ => Down,
        }
    }

    fn seed(self, source: Rect) -> Rect {
        let [l, t, r, b] = source;
        let (x, y) = match self {
            Left => (r - l + 1., 0.),
            Right => (-(r - l + 1.), 0.),
            Up => (0., b - t + 1.),
            Down => (0., -(b - t + 1.)),
        };
        [l + x, t + y, r + x, b + y]
    }

    fn admitted(self, [l, t, r, b]: Rect, [a, u, c, d]: Rect) -> bool {
        match self {
            Left => (r > c || l >= c) && l > a,
            Right => (l < a || r <= a) && r < c,
            Up => (b > d || t >= d) && t > u,
            Down => (t < u || b <= u) && b < d,
        }
    }

    fn beam(self, [l, t, r, b]: Rect, [a, u, c, d]: Rect) -> bool {
        match self {
            Left | Right => d > t && u < b,
            Up | Down => c > l && a < r,
        }
    }

    fn in_direction(self, [l, t, r, b]: Rect, [a, u, c, d]: Rect) -> bool {
        match self {
            Left => l >= c,
            Right => r <= a,
            Up => t >= d,
            Down => b <= u,
        }
    }

    fn near(self, [l, t, r, b]: Rect, [a, u, c, d]: Rect) -> f32 {
        floor(
            match self {
                Left => l - c,
                Right => a - r,
                Up => t - d,
                Down => u - b,
            },
            0.,
        )
    }

    fn beam_wins(self, source: Rect, first: Rect, second: Rect) -> bool {
        if self.beam(source, second) || !self.beam(source, first) {
            return false;
        }
        if !self.in_direction(source, second) {
            return true;
        }
        let far = match self {
            Left | Right => return true,
            Up => source[1] - second[1],
            Down => second[3] - source[3],
        };
        self.near(source, first) < floor(far, 1.)
    }

    fn weight(self, source @ [l, t, r, b]: Rect, candidate @ [a, u, c, d]: Rect) -> i64 {
        // Match JVM F2L saturation/NaN and Long wrap before the signed
        // comparison. Float distance is truncated *before* weighting.
        let major = self.near(source, candidate) as i64;
        let minor = match self {
            Left | Right => (t + (b - t) / 2.) - (u + (d - u) / 2.),
            Up | Down => (l + (r - l) / 2.) - (a + (c - a) / 2.),
        } as i64;
        major
            .wrapping_mul(13)
            .wrapping_mul(major)
            .wrapping_add(minor.wrapping_mul(minor))
    }

    fn better(self, source: Rect, proposed: Rect, current: Rect) -> bool {
        self.admitted(source, proposed)
            && (!self.admitted(source, current)
                || self.beam_wins(source, proposed, current)
                || (!self.beam_wins(source, current, proposed)
                    && self.weight(source, proposed) < self.weight(source, current)))
    }
}

fn floor(value: f32, minimum: f32) -> f32 {
    if value < minimum {
        minimum
    } else {
        value
    }
}

/// Incremental ranking lets a single ABI crossing accept any mounted View
/// count, without cloning native heap arrays or re-entering Android.
pub struct Ranking {
    direction: Direction,
    origin: Rect,
    best: Rect,
    selected: i32,
}

impl Ranking {
    pub fn new(mode: i32, header: [f32; HEAD]) -> Self {
        let [l, t, r, b, bl, bt, br, bb] = header;
        let direction = Direction::new(mode);
        let origin = [l, t, r, b];
        let best = if mode & 4 != 0 {
            [bl, bt, br, bb]
        } else {
            direction.seed(origin)
        };
        Self {
            direction,
            origin,
            best,
            selected: -1,
        }
    }

    pub fn consider(&mut self, index: i32, [placed, l, t, r, b]: [f32; STRIDE]) {
        let candidate = [l, t, r, b];
        if placed == 1. && self.direction.better(self.origin, candidate, self.best) {
            self.selected = index;
            self.best = candidate;
        }
    }

    pub fn selected(self) -> i32 {
        self.selected
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const ORIGIN: Rect = [0., 0., 10., 10.];
    const HEADER: [f32; HEAD] = [0., 0., 10., 10., 0., 0., 0., 0.];

    #[test]
    fn horizontal_beam_wins_and_vertical_beam_yields_to_closer_diagonal() {
        assert!(Right.better(ORIGIN, [100., 0., 110., 10.], [11., 11., 21., 21.]));
        assert!(!Down.better(ORIGIN, [0., 100., 10., 110.], [11., 11., 21., 21.]));
    }

    #[test]
    fn skip_unplaced_rather_than_confusing_it_with_signed_zero_or_nan() {
        let mut batch = Ranking::new(1, HEADER);
        batch.consider(0, [0., 10., 0., 100., 10.]); // excellent candidate, unplaced
        batch.consider(1, [1., 11., f32::NAN, 21., f32::NAN]); // valid on major axis
        batch.consider(2, [1., -20., -0., -10., 10.]); // wrong direction
        assert_eq!(batch.selected(), 1);
    }

    #[test]
    fn exact_tie_keeps_first_and_f32_is_truncated_before_weighting() {
        let mut batch = Ranking::new(1, HEADER);
        batch.consider(0, [1., 10.9, 0., 20.9, 10.]);
        batch.consider(64, [1., 10.1, 0., 20.1, 10.]);
        assert_eq!(batch.selected(), 0);
        assert_eq!(
            Right.weight(ORIGIN, [f32::INFINITY, 0., f32::INFINITY, 10.]),
            13
        );
    }
}
