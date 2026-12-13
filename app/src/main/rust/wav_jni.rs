//! Only the JNI 1.2 slots used by WAV I/O. The C compiler verifies the ABI
//! against each selected SDK's jni.h, including on the host (jni_layout.h).
use core::{ffi::{c_char, c_void}, ptr};
use crate::wav::{reverb_wav_header, reverb_wav_scan};

type Object = *mut c_void;
type Env = *mut *const Table;

#[repr(C)]
union Value {
    long: i64,
    int: i32,
}

#[repr(C)]
struct Table {
    _up_to_31: [*const c_void; 31],
    get_object_class: unsafe extern "system" fn(Env, Object) -> Object,
    _slot_32: *const c_void,
    get_method_id: unsafe extern "system" fn(Env, Object, *const c_char, *const c_char) -> Object,
    _slots_34_to_38: [*const c_void; 5],
    call_boolean_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> u8,
    _slots_40_to_175: [*const c_void; 136],
    new_byte_array: unsafe extern "system" fn(Env, i32) -> Object,
    _slots_177_to_199: [*const c_void; 23],
    get_byte_region: unsafe extern "system" fn(Env, Object, i32, i32, *mut i8),
    _slots_201_to_207: [*const c_void; 7],
    set_byte_region: unsafe extern "system" fn(Env, Object, i32, i32, *const i8),
    _slots_209_to_211: [*const c_void; 3],
    set_long_region: unsafe extern "system" fn(Env, Object, i32, i32, *const i64),
    _slots_213_to_227: [*const c_void; 15],
    exception_check: unsafe extern "system" fn(Env) -> u8,
}

const _: () = {
    use core::mem::{offset_of, size_of};
    let pointer = size_of::<*const c_void>();
    assert!(offset_of!(Table, get_object_class) == 31 * pointer);
    assert!(offset_of!(Table, get_method_id) == 33 * pointer);
    assert!(offset_of!(Table, call_boolean_a) == 39 * pointer);
    assert!(offset_of!(Table, new_byte_array) == 176 * pointer);
    assert!(offset_of!(Table, get_byte_region) == 200 * pointer);
    assert!(offset_of!(Table, set_byte_region) == 208 * pointer);
    assert!(offset_of!(Table, set_long_region) == 212 * pointer);
    assert!(offset_of!(Table, exception_check) == 228 * pointer);
};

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
