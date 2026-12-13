//! Silence editor display geometry only. The rendering host supplies the
//! logarithmic axis and paints the original native graph, labels and focus.

/// Inclusive allowed Hz range (bits 16..31 and 32..47), followed by a mask
/// for previous/next, lower/higher frequency and raise/lower cutoff actions.
/// A missing neighbour is encoded as zero. Endpoints cannot move horizontally.
pub fn controls(previous: i32, hz: i32, next: i32, db: i32) -> i64 {
    let (low, high) = if previous == 0 {
        (20, 20)
    } else if next == 0 {
        (20000, 20000)
    } else {
        (previous.clamp(20, 19998) + 1, next.clamp(22, 20000) - 1)
    };
    (i64::from(high) << 32)
        | (i64::from(low) << 16)
        | i64::from(previous != 0)
        | (i64::from(next != 0) << 1)
        | (i64::from(hz > low) << 2)
        | (i64::from(hz < high) << 3)
        | (i64::from(db < 0) << 4)
        | (i64::from(db > -96) << 5)
}

pub struct Plot {
    pub left: f32,
    pub top: f32,
    pub width: f32,
    pub height: f32,
}

impl Plot {
    /// Delta is relative to the original DOWN, not the last projected point.
    /// A negative slop means the stream already crossed its initial threshold.
    pub fn drag(&self, x: f32, y: f32, dx: f32, dy: f32, slop: f32) -> i64 {
        if slop >= 0.0 && dx * dx + dy * dy <= slop * slop {
            return -1;
        }
        let position = ((x + dx - self.left) / self.width).clamp(0.0, 1.0);
        let level = (-96.0 * (y + dy - self.top) / self.height).clamp(-96.0, 0.0);
        let whole = level as i32;
        // Android roundToInt sends ties toward positive infinity.
        let db = whole - i32::from(whole as f32 - level > 0.5);
        (i64::from(position.to_bits()) << 32) | i64::from(db as u32)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn endpoints_and_adjacent_points_do_not_offer_impossible_actions() {
        assert_eq!(controls(0, 20, 30, 0) & 63, 2 | 32);
        assert_eq!(controls(100, 101, 102, -60) & 63, 1 | 2 | 16 | 32);
        assert_eq!(controls(200, 20000, 0, -96) & 63, 1 | 16);
    }

    #[test]
    fn drag_keeps_grab_offset_and_rounds_ties_up() {
        let plot = Plot {
            left: 37.0,
            top: 31.0,
            width: 360.0,
            height: 192.0,
        };
        assert_eq!(plot.drag(217.0, 132.0, 8.0, 0.0, 8.0), -1);
        let moved = plot.drag(217.0, 132.0, 0.0, 0.0, -1.0);
        assert_eq!((moved >> 32) as u32, 0.5f32.to_bits());
        assert_eq!(moved as i32, -50);
    }
}
