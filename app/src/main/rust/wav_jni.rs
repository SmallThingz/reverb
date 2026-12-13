//! WAV JNI using the typed shared VM table.
use core::{ffi::c_void, ptr};
use crate::jni::{Env, Object, Value};
use crate::wav::{reverb_wav_header, reverb_wav_scan};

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

struct Io {
    env: Env,
    source: Object,
    transfer: Object,
    scratch: Object,
}

extern "C" fn read(context: *mut c_void, mode: i32, offset: i64, count: i64, dst: *mut u8) -> bool {
    // The Rust scanner calls only on this JVM thread while its bridge owns
    // the local references. Dynamic stack borrows are never held across I/O.
    unsafe {
        if mode == 0 && !(0..=16).contains(&count) {
            return false;
        }
        let io = &*context.cast::<Io>();
        let table = &**io.env;
        // Initialize the complete jvalue slots even for the final jint.
        let mut args = [Value { long: offset }, Value { long: count }, Value { long: 0 }];
        args[2].int = mode;
        let ok = (table.call_boolean_a)(io.env, io.source, io.transfer, args.as_ptr());
        if (table.exception_check)(io.env) != 0 || ok == 0 {
            return false;
        }
        if mode == 0 {
            (table.get_byte_region)(io.env, io.scratch, 0, count as i32, dst.cast());
            return (table.exception_check)(io.env) == 0;
        }
        true
    }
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
    let mut io = Io { env, source, transfer, scratch };
    let mut layout = [0; 7];
    let status = reverb_wav_scan(size, read, (&mut io as *mut Io).cast(), &mut layout);
    if status == 0 {
        (table.set_long_region)(env, output, 0, layout.len() as i32, layout.as_ptr());
    }
    status
}
