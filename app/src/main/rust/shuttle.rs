#![no_std]
#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    extern "C" { fn abort() -> !; }
    unsafe { abort() }
}

/// Safety: called synchronously by shuttle_jni with disjoint, aligned scratch regions.
/// PCM contains frames × channels initialized i16 values, table has 32769 initialized
/// floats; PCM has space for radius extra frames on each side. Output can hold (end - first) × channels floats, initially uninitialized.
/// If non-null, packed points at (end - first) × channels PCM16 slots inside this
/// block's output, at or before out. Write samples in order so no unread float is overwritten.
/// JNI bounds: 1..=6913 frames, 1/2 channels, 0 <= first < end <= outputs <= frames,
/// radius = 0 at unity, otherwise ceil(32 * step / 0.9) <= 214.
unsafe fn shuttle_tile(
    pcm: *mut i16, table: &[f32; 32769], out: *mut f32,
    frames: i32, channels: i32, reverse: i32, outputs: i32,
    step: f64, radius: i32, first: i32, end: i32, packed: *mut [u8; 2],
) {
    let stride = if reverse == 0 { channels } else { -channels };
    let origin = if reverse == 0 { 0 } else { frames - 1 };
    if radius == 0 && !packed.is_null() && frames == outputs {
        // Reverse unity needs neither a float round-trip nor fractional positions.
        for frame in first..end {
            let src = pcm.offset((origin * channels + frame * stride) as isize);
            let dst = packed.add(((frame - first) * channels) as usize);
            src.cast::<[u8; 2]>().copy_to_nonoverlapping(dst, channels as usize);
        }
        return;
    }
    if first == 0 {
        // Once per grain, extend each endpoint so the hot loop needs no per-tap clamp.
        for k in 1..=radius {
            pcm.copy_to_nonoverlapping(pcm.sub((k * channels) as usize), channels as usize);
            pcm.add(((frames-1)*channels) as usize).copy_to_nonoverlapping(
                pcm.add(((frames-1+k)*channels) as usize), channels as usize);
        }
    }
    // Scaling by a power of two is exact throughout this bounded FIR domain.
    let table_scale = (0.9 / step) * 1024.0;
    let weight = |k: i32, phase: f64| {
        let x = (k as f64 - phase).abs() * table_scale;
        let i = x as u32 as usize;
        if i >= 32768 { 0.0 } else {
            // Subtract at f32 precision to match PcmRateConverter.
            table[i] as f64 + (table[i+1] - table[i]) as f64 * (x - i as f64)
        }
    };
    // For multiple outputs, integer spacing makes every phase exactly zero.
    // Fractional spacing never repeats adjacent phases: consume taps directly
    // instead of writing and rereading a coefficient buffer for each frame.
    let fixed = step == step as i32 as f64;
    let mut weights = [0.0; 429];
    let taps = &mut weights[..(2 * radius + 1) as usize];
    let mut norm = 0.0;
    if fixed && radius != 0 {
        for (k, tap) in (-radius..=radius).zip(taps.iter_mut()) {
            *tap = weight(k, 0.0);
            norm += *tap;
        }
    }
    for frame in first..end {
        // Prefix requests keep full-grain geometry. One output means integer midpoint.
        let position = if outputs == 1 { (frames / 2) as f64 }
            else { (frame * (frames - 1)) as f64 / (outputs - 1) as f64 };
        let center = position as i32;
        let src = pcm.offset((origin * channels + center * stride) as isize);
        let dst = out.add(((frame - first) * channels) as usize);
        if radius == 0 {
            for c in 0..channels as usize { dst.add(c).write(i16::from_le(*src.add(c)) as f32); }
            continue;
        }
        let mut sum = [0.0, 0.0];
        let mut sample = src.offset((-radius * stride) as isize);
        let phase = position - center as f64;
        if !fixed { norm = 0.0; }
        let calculated = (-radius..radius + 1).map(|k| {
            let w = weight(k, phase);
            norm += w;
            w
        });
        if channels == 2 {
            let accept = |w| {
                sum[0] += i16::from_le(*sample) as f64 * w;
                sum[1] += i16::from_le(*sample.add(1)) as f64 * w;
                sample = sample.wrapping_offset(stride as isize);
            };
            if fixed { taps.iter().copied().for_each(accept) }
            else { calculated.for_each(accept) }
        } else {
            let accept = |w| {
                sum[0] += i16::from_le(*sample) as f64 * w;
                sample = sample.wrapping_offset(stride as isize);
            };
            if fixed { taps.iter().copied().for_each(accept) }
            else { calculated.for_each(accept) }
        }
        dst.write((sum[0] / norm) as f32);
        if channels == 2 { dst.add(1).write((sum[1] / norm) as f32); }
    }
    if !packed.is_null() {
        for i in 0..((end - first) * channels) as usize {
            let sample = pcm::nearest(out.add(i).read()).clamp(-32768, 32767) as i16;
            packed.add(i).write(sample.to_le_bytes());
        }
    }
}

mod shuttle_jni;
mod grain;
mod silence;
mod library;

mod visualization;
mod visualization_ffi;
mod wav;
mod flac;
mod waveform;
mod pcm;
mod pcm_jni;
mod phase;
mod playback;
mod consent;
mod deletion_wire;
mod journal_wire;
mod receipts;
mod catalog;
mod service_command;
mod retention_scheduler;
mod boot_receiver;
mod recording_open;
mod capture_policy;
mod capture_ring_jni;
mod capture_mailbox;
mod recorder;
mod capture_writer;
mod wav_jni;
mod jni;
mod library_jni;
mod no_replace;
mod provider_identity;
mod utf16;
mod quick_tiles;
mod capture_writer_jni;
mod range_lease;
mod index_stream;
mod retirement;
mod store_boundary;
mod save_manifest;
mod pcm_reference;
mod pin_publication;
mod recording_name;
mod recording_path;
mod incident_marker;
mod incident_history;
mod cleanup_replay;
