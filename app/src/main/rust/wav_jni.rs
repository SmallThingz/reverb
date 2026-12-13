//! WAV JNI using the typed shared VM table.
use core::ptr;
use crate::jni::{Env, Object, Value};
use crate::wav::{interrupted_prefix, reverb_wav_header, scan};

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_WavHeader_capacity(
    _env: Env, _this: Object, rate: i32, channels: i32, format: i32,
) -> i64 {
    crate::wav::capacity(rate, channels, format)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_WavHeader_encode(
    env: Env, _this: Object, rate: i32, channels: i32, format: i32, bytes: i64,
) -> Object {
    let table = &**env;
    let mut header = [0; 58];
    let len = reverb_wav_header(rate, channels, format, bytes, &mut header);
    if len <= 0 || len > header.len() as i32 {
        return ptr::null_mut();
    }
    let output = (table.new_byte_array)(env, len);
    if !output.is_null() {
        (table.set_byte_region)(env, output, 0, len, header.as_ptr().cast());
    }
    output
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_WavHeader_prefix(
    env: Env, _this: Object, rate: i32, channels: i32, format: i32, observed: i64, header: Object,
) -> i64 {
    if header.is_null() { return interrupted_prefix(rate, channels, format, observed, None); }
    let table = &**env;
    let len = (table.get_array_length)(env, header);
    if !matches!(len, 44 | 58) { return -1; }
    let mut bytes = [0; 58];
    (table.get_byte_region)(env, header, 0, len, bytes.as_mut_ptr().cast());
    if (table.exception_check)(env) != 0 { return -1; }
    interrupted_prefix(rate, channels, format, observed, Some(&bytes[..len as usize]))
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_WavReader_scan(
    env: Env, _this: Object, size: i64, source: Object, scratch: Object, output: Object,
) -> i32 {
    let table = &**env;
    let class = (table.get_object_class)(env, source);
    if class.is_null() {
        return 1;
    }
    let transfer = (table.get_method_id)(env, class, c"transfer".as_ptr(), c"(JJI)Z".as_ptr());
    if transfer.is_null() {
        return 1;
    }
    // Scanner calls synchronously on this JVM thread; local references never
    // outlive the native invocation. No array is pinned across stream reads.
    match scan(u64::try_from(size).ok(), |mode, offset, count, bytes| {
        let mut args = [
            Value { long: offset as i64 }, Value { long: count as i64 }, Value { long: 0 },
        ];
        args[2].int = mode;
        let ok = (table.call_boolean_a)(env, source, transfer, args.as_ptr());
        if (table.exception_check)(env) != 0 || ok == 0 {
            return false;
        }
        if mode == 0 {
            (table.get_byte_region)(env, scratch, 0, count as i32, bytes.as_mut_ptr().cast());
            return (table.exception_check)(env) == 0;
        }
        true
    }) {
        Ok(layout) => {
            (table.set_long_region)(env, output, 0, layout.len() as i32, layout.as_ptr());
            0
        }
        Err(error) => error as i32,
    }
}

#[export_name = "Java_app_smallthingz_reverb_WavReader_admit"]
pub unsafe extern "system" fn admit(
    env: Env, this: Object, rate: i32, source: i64, mode: i32, start: i64, end: i64,
    channels: i32, output: i32, flac: u8, custom: u8, limit: i64, out: Object,
) -> i32 {
    let j = &**env;
    if out.is_null() || (j.get_array_length)(env, out) != 2 { return 1; }
    let limit = if custom != 0 { limit } else {
        crate::capture_policy::export_frames(env, this, flac, 1, rate, channels, output)
    };
    let (status, result) = match crate::wav::admit(rate, source, mode, start, end, limit) {
        Ok(range) => (0, range),
        Err(2) => (2, [limit.wrapping_mul(1000) / i64::from(rate), 0]),
        Err(_) => return 1,
    };
    (j.set_long_region)(env, out, 0, 2, result.as_ptr());
    if (j.exception_check)(env) != 0 { return 1; }
    status
}
