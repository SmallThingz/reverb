// No hardware queries here. Keep Android's integer arithmetic, including wrapping on
// an implausibly large reported minimum, and apply the same floor for probe and open.
#[no_mangle]
pub extern "C" fn reverb_input_buffer(minimum: i32) -> i32 {
    if minimum <= 0 {
        return 0;
    }
    minimum.wrapping_mul(2).max(16 * 1024)
}

#[no_mangle]
pub extern "C" fn reverb_input_supported(flac: u8, pcm16: u8, rate: i32, channels: i32) -> u8 {
    (pcm16 != 0 && rate > 0 && (1..=2).contains(&channels) && (flac == 0 || rate <= 655350)) as u8
}

#[no_mangle]
pub extern "C" fn reverb_read_bytes(
    rate: i32,
    frame: i32,
    capacity: i32,
    visual: u8,
    foreground: u8,
) -> i32 {
    let millis = if visual != 0 {
        8
    } else if foreground != 0 {
        40
    } else {
        1000
    };
    let frame = frame.max(1);
    let frames = (i64::from(rate.max(1)) * millis / 1000).max(1);
    let bytes = (frames * i64::from(frame)).min(i64::from(capacity.max(frame))) as i32;
    bytes - bytes % frame
}

/// Safety: JNI lends an exclusive initialized IntArray for this call.
#[no_mangle]
pub unsafe extern "C" fn reverb_order_rates(ptr: *mut i32, len: i32, requested: i32) -> i32 {
    if len <= 0 || len as usize > isize::MAX as usize / 4 || ptr.is_null() {
        return 0;
    }
    let rates = core::slice::from_raw_parts_mut(ptr, len as usize);
    // At most 13 standard rates plus one user preference in the app. Insertion sort
    // avoids two generic sorting kernels. Exact/ascending higher, then descending lower.
    for i in 1..rates.len() {
        let value = rates[i];
        let mut j = i;
        while j > 0 {
            let prev = rates[j - 1];
            let before = if requested <= 0 {
                value > prev
            } else {
                match (value < requested, prev < requested) {
                    (false, false) => value < prev,
                    (true, true) => value > prev,
                    (left, _) => !left,
                }
            };
            if !before {
                break;
            }
            rates[j] = prev;
            j -= 1;
        }
        rates[j] = value;
    }
    // No preference intentionally retains duplicates.
    if requested <= 0 {
        return len;
    }
    let mut count = 1;
    for i in 1..rates.len() {
        if rates[i] != rates[count - 1] {
            rates[count] = rates[i];
            count += 1;
        }
    }
    count as i32
}
