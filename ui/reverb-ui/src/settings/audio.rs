//! Audio choices use stable recorder codes, not localized labels or enum
//! ordinals. The UI can resolve a saved draft without probing hardware.
const fn rows(codes: &[i32]) -> i32 {
    let mut bits = 0;
    let mut n = codes.len();
    while n > 0 {
        n -= 1;
        bits = (bits << 4) | (codes[n] + 1);
    }
    bits
}

// MediaRecorder source IDs: recognition, communication, performance (Q+),
// camcorder, default, mic, unprocessed. Never advertise privileged inputs.
pub const fn sources(sdk: i32) -> i32 {
    const BEFORE_Q: i32 = rows(&[6, 7, 5, 0, 1, 9]);
    const FROM_Q: i32 = rows(&[6, 7, 10, 5, 0, 1, 9]);
    if sdk >= 29 { FROM_Q } else { BEFORE_Q }
}

pub const fn routes(built_in: bool) -> i32 {
    if built_in { rows(&[0, 1]) } else { rows(&[0]) }
}

/// Fields: eligible source + 1, first source, requested route + 1,
/// durable/available/first route, output format, channels. Zero for an
/// absent choice. A durable load falls back to the first available route;
/// a restored draft keeps its explicit route even if the device vanished.
/// The export codec is PCM16 regardless of the selected input sample type.
pub fn resolve(facts: i32) -> i32 {
    let source = match facts & 15 {
        0 => (facts >> 4) & 15,
        choice => choice - 1,
    };
    let route = if facts & 0x3000 == 0x1000 {
        (facts >> 14) & 3
    } else {
        (((facts >> 8) & 15) - 1).max(0)
    };
    let output = ((facts >> 16) & 15).max(1); // WAV
    let channels = ((facts >> 20) & 15).max(1); // mono
    source | (route << 4) | (output << 8) | (channels << 12) | (1 << 16)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::settings::preferences;

    #[test]
    fn public_source_order_and_route_admission_are_exact() {
        for sdk in [0, 28, 29, 37, i32::MAX] {
            let mut rows = preferences(15, sdk);
            for id in [6, 7, 10, 5, 0, 1, 9] {
                if sdk < 29 && id == 10 { continue; }
                assert_eq!((rows & 15) - 1, id);
                rows >>= 4;
            }
            assert_eq!(rows, 0);
        }
        assert_eq!(preferences(16, 0), 1);
        assert_eq!(preferences(16, 1), 0x21);
    }

    #[test]
    fn unavailable_sources_always_fall_back_but_only_durable_routes_are_filtered() {
        for source in 0..=11 {
            for first in [0, 1, 6, 10] {
                for route in 0..=2 {
                    for observed in 0..=15 {
                        for output in 0..=2 {
                            for channels in 0..=2 {
                                let facts = source | (first << 4) | (route << 8) | (observed << 12)
                                    | (output << 16) | (channels << 20);
                                let selected = preferences(17, facts);
                                assert_eq!(selected & 15, if source == 0 { first } else { source - 1 });
                                let device = if observed & 3 == 1 { observed >> 2 }
                                    else if route == 2 { 1 } else { 0 };
                                assert_eq!((selected >> 4) & 15, device);
                                assert_eq!((selected >> 8) & 15, if output == 2 { 2 } else { 1 });
                                assert_eq!((selected >> 12) & 15, if channels == 2 { 2 } else { 1 });
                                assert_eq!(selected >> 16, 1);
                            }
                        }
                    }
                }
            }
        }
        assert_eq!(resolve(0), 0x11100);
    }
}
