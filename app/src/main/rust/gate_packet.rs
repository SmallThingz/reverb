//! A capture packet contains up to 60 overlapping full windows. Run them in
//! one crossing and return only contiguous retained spans and gap boundaries.
//! No Java arrays are pinned across FFTs, and no PCM is retained by Rust.
use super::{reverb_silence_analyze, reverb_silence_words, workspace};
use crate::jni::{Env, Object};

const MAX_HOPS: usize = 64;

#[export_name = "Java_app_smallthingz_reverb_SilenceSpectrum_packetNative"]
pub unsafe extern "system" fn packet(
    env: Env,
    _: Object,
    scratch: Object,
    carry: Object,
    held: i32,
    bytes: Object,
    offset: i32,
    length: i32,
    n: i32,
    channels: i32,
    width: i32,
    rate: i32,
    start: u8,
    plans: Object,
) -> i32 {
    let words = reverb_silence_words(n, channels);
    if words == 0
        || !(0..n).contains(&held)
        || !matches!(width, 1 | 2 | 4)
        || !(7000..=192000).contains(&rate)
        || carry.is_null()
        || bytes.is_null()
        || plans.is_null()
        || offset < 0
        || length < 0
    {
        return -1;
    }
    let j = &**env;
    let stride = channels * width;
    let window = n * stride;
    let carried = held * stride;
    let hop = n / 2;
    if length % stride != 0
        || length / stride > rate
        || (j.get_array_length)(env, bytes) - length < offset
        || (j.get_array_length)(env, carry) < carried
    {
        return -1;
    }
    let hops = (held + length / stride) / hop - 1;
    if !(2..=MAX_HOPS as i32).contains(&hops) || (j.get_array_length)(env, plans) < hops {
        return -1;
    }
    let Some(data) = workspace(env, scratch, words, window) else {
        return -1;
    };
    let pcm = data.add(words as usize).cast::<u8>();
    let mut output = [0i64; MAX_HOPS];
    let mut spans = 0;
    let mut kept = 0;
    let mut consumed = 0;
    for index in 0..hops {
        // The held window and the packet form a virtual concatenation. Copy
        // directly to the FFT arena; a boundary probe may mutate that arena.
        let pos = index * hop * stride;
        let prefix = (carried - pos).max(0);
        if prefix > 0 {
            (j.get_byte_region)(env, carry, pos, prefix, pcm.cast());
            if (j.exception_check)(env) != 0 {
                pcm.write_bytes(0, window as usize);
                return -1;
            }
        }
        let src = offset + (pos - carried).max(0);
        (j.get_byte_region)(
            env,
            bytes,
            src,
            window - prefix,
            pcm.add(prefix as usize).cast(),
        );
        if (j.exception_check)(env) != 0 {
            pcm.write_bytes(0, window as usize);
            return -1;
        }
        let edges = (index == 0 && start != 0) as i32;
        let mut result = reverb_silence_analyze(data, pcm, n, channels, width, n, rate, edges, hop);
        if result >= 0 && result & 6 != 0 {
            result = reverb_silence_analyze(data, pcm, n, channels, width, n, rate, 0, -1);
        }
        if result < 0 || result & 30 != 0 || result >> 6 > hop {
            pcm.write_bytes(0, window as usize);
            return -1;
        }
        let count = result >> 6;
        kept += count;
        consumed += hop;
        if count < hop || index + 1 == hops {
            // [consumed frames:32 | gap:1 | retained prefix frames:31].
            output[spans] =
                (i64::from(consumed) << 32) | (i64::from(result & 32) << 26) | i64::from(kept);
            spans += 1;
            kept = 0;
            consumed = 0;
        }
    }
    pcm.write_bytes(0, window as usize);
    (j.set_long_region)(env, plans, 0, spans as i32, output.as_ptr());
    spans as i32
}

#[export_name = "Java_app_smallthingz_reverb_SilenceSpectrum_timestampNative"]
pub extern "system" fn timestamp(
    _: Env,
    _: Object,
    start: i64,
    source: i64,
    rate: i32,
    hop: i32,
    overflow: i32,
    offset: i32,
) -> i64 {
    if start < 0 || source < 0 || rate <= 0 || hop <= 0 || overflow < 0 || offset < 0 {
        return -1;
    }
    let (rate, hop, overflow, offset) = (
        i64::from(rate),
        i64::from(hop),
        i64::from(overflow),
        i64::from(offset),
    );
    let millis = |frames: i64| {
        (frames / rate)
            .saturating_mul(1000)
            .saturating_add(frames % rate * 1000 / rate)
    };
    // Preserve the original independent floors on either side of the overflow
    // point; rolling them into one sum would move some sample boundaries by 1ms.
    let partial = offset < hop - overflow % hop;
    let frame = if partial { overflow } else { overflow + offset };
    let within = frame % hop;
    let base = source.saturating_add(frame - within);
    let time = start
        .saturating_add(millis(base))
        .saturating_add(millis(within));
    if partial {
        time.saturating_add(millis(offset))
    } else {
        time
    }
}
