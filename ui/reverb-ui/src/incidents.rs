//! Incidents presentation only. Android keeps civil time, localized resources,
//! exact action targets, access to the durable store and all live process leases.

/// A millisecond timeout starts afresh on each revision. Keep signed JVM
/// overflow behaviour for compatibility even outside the normal retry range.
pub fn project(event: i32, facts: i32, value: i64) -> i64 {
    match event {
        0 => occurrence(facts, value),
        1 => history(facts),
        2 => value.wrapping_mul(2).min(30_000),
        _ => 0,
    }
}

fn history(facts: i32) -> i64 {
    // Each revision starts untrusted. Failure retains the last rows but
    // cannot grant mutation or claim that the retained history is empty.
    let current = facts & 3;
    let (status, replace) = match facts >> 3 {
        1 => (0, false), // start
        2 => (2, false), // unavailable
        3 => (1, true),  // authoritative result
        _ => (current, false),
    };
    let ready = status == 1;
    i64::from(status)
        | (i64::from(ready) << 2)
        | (i64::from(ready && facts & 4 != 0) << 3)
        | (i64::from(replace) << 4)
}

/// Elapsed milliseconds are nonnegative, or -1 if no end has been observed.
/// Full signed-millisecond precision fits in 54 bits after rounding to seconds.
fn occurrence(facts: i32, elapsed: i64) -> i64 {
    let error = facts & 3 == 2;
    let input = facts & 3 == 3;
    let pending = facts & 4 != 0;
    let known = elapsed >= 0;
    let seconds = (elapsed.max(0) as u64).div_ceil(1000) as i64;
    let summary = if error {
        3
    } else if input {
        if facts & 24 != 8 {
            4
        } else if known {
            6
        } else {
            5
        }
    } else if known {
        0
    } else if pending {
        1
    } else {
        2
    };
    let duration = if error {
        3
    } else if pending {
        1
    } else if known {
        0
    } else {
        2
    };
    let identity = if input { 2 } else { i64::from(facts & 32 != 0) };
    // Tombstones don't count against the bounded visible capacity.
    let admission = if facts & 64 != 0 {
        1
    } else if facts & 128 != 0 {
        2
    } else {
        0
    };
    seconds | (summary << 54) | (duration << 57) | (identity << 59) | (admission << 61)
}

// Diagnostic copy follows Android ApplicationExitInfo and RunningAppProcessInfo.
// Only fixed labels and at most two signed decimal codes enter this bounded
// UTF-16 buffer, with no intermediate lists, formatted strings or lossy UTF-8.
pub struct Label {
    data: [u16; 80],
    len: usize,
}

impl Label {
    pub fn text(&self) -> &[u16] {
        &self.data[..self.len]
    }

    fn push(&mut self, unit: u16) {
        if let Some(next) = self.data.get_mut(self.len) {
            *next = unit;
            self.len += 1;
        }
    }

    fn part(&mut self, name: &str) {
        if self.len > 0 {
            self.push(32);
            self.push(0xb7);
            self.push(32);
        }
        for unit in name.encode_utf16() {
            self.push(unit);
        }
    }

    // Only the decimal fallback needs digits. Format straight into the destination,
    // including i32::MIN, without pulling the full formatter into the mobile DSO.
    fn code(&mut self, prefix: &str, value: i32) {
        self.part(prefix);
        if value < 0 {
            self.push(b'-' as u16);
        }
        let start = self.len;
        let mut n = value.unsigned_abs();
        loop {
            self.push(b'0' as u16 + (n % 10) as u16);
            n /= 10;
            if n == 0 {
                break;
            }
        }
        self.data[start..self.len].reverse();
    }

    fn reason(&mut self, code: i32) {
        const NAMES: [&str; 19] = [
            "Unknown process exit",
            "Process exited",
            "Signaled",
            "Low memory",
            "Crash",
            "Native crash",
            "ANR",
            "Initialization failure",
            "Permission change",
            "Resource limit",
            "User requested stop",
            "User stopped",
            "Dependency died",
            "System stop",
            "Freezer",
            "Package state change",
            "Package updated",
            "Memory limiter",
            "Anomaly",
        ];
        match NAMES.get(code as usize) {
            Some(name) => self.part(name),
            None => self.code("Process exit ", code),
        }
    }

    fn importance(&mut self, code: i32) {
        self.part(match code {
            100 => "Foreground",
            125 => "Foreground service",
            200 => "Visible",
            230 => "Perceptible",
            300 => "Service",
            325 => "Sleeping",
            350 => "Unsavable",
            400 => "Cached",
            500 => "Empty",
            1000 => "Gone",
            i32::MIN => "",
            _ => return self.code("Importance ", code),
        })
    }

    fn cause(&mut self, error: bool, reason: i32, status: i32) {
        if error {
            self.part("App error");
        }
        if reason != 0 {
            self.reason(reason);
        }
        if status == i32::MIN {
            return;
        }
        if reason != 2 {
            return self.code("status ", status);
        }
        self.part(match status {
            1 => "SIGHUP (1)",
            2 => "SIGINT (2)",
            3 => "SIGQUIT (3)",
            6 => "SIGABRT (6)",
            9 => "SIGKILL (9)",
            11 => "SIGSEGV (11)",
            15 => "SIGTERM (15)",
            _ => return self.code("signal ", status),
        })
    }
}

pub fn label(mode: i32, code: i32, status: i32) -> Label {
    let mut out = Label {
        data: [0; 80],
        len: 0,
    };
    match mode {
        0 => out.reason(code),
        1 => out.importance(code),
        2 | 3 => out.cause(mode == 3, code, status),
        _ => {}
    };
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn loading_and_unavailable_are_never_authoritative() {
        for status in 0..3 {
            assert_eq!(history(8 | status | 4), 0);
            assert_eq!(history(16 | status | 4), 2);
            assert_eq!(history(24 | status | 4), 29);
            assert_eq!(history(24 | status), 21);
        }
        assert_eq!(project(2, 0, 500), 1000);
        assert_eq!(project(2, 0, 16_000), 30_000);
    }

    #[test]
    fn duration_priority_and_identity_are_independent() {
        assert_eq!(occurrence(1 | 4, -1), (1 << 54) | (1 << 57));
        assert_eq!(occurrence(2 | 32, -1), (3 << 54) | (3 << 57) | (1 << 59));
        assert_eq!(occurrence(3 | 8 | 32, 1001), 2 | (6 << 54) | (2 << 59));
        assert_eq!(
            occurrence(3 | 8 | 16, -1),
            (4 << 54) | (2 << 57) | (2 << 59)
        );
        assert_eq!(occurrence(1 | 64 | 128, 0) >> 61, 1);
        assert_eq!(occurrence(1 | 128, 0) >> 61, 2);
        assert_eq!(occurrence(1, i64::MAX), 9_223_372_036_854_776);
    }

    #[test]
    fn diagnostic_labels_are_bounded_and_exact() {
        let expected = "App error · Signaled · SIGKILL (9)";
        assert!(label(3, 2, 9)
            .text()
            .iter()
            .copied()
            .eq(expected.encode_utf16()));
        assert!(label(3, i32::MIN, i32::MIN + 1)
            .text()
            .iter()
            .copied()
            .eq("App error · Process exit -2147483648 · status -2147483647".encode_utf16()));
        assert!(label(2, 0, i32::MIN).text().is_empty());
        assert!(label(1, 125, 0)
            .text()
            .iter()
            .copied()
            .eq("Foreground service".encode_utf16()));
    }
}
