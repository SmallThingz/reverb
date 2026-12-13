//! Subset of the JNI 1.4 table used by the Rust platform adapters. The C compiler verifies the ABI
//! against each selected SDK's jni.h, including on the host (jni_layout.h).
use core::ffi::{c_char, c_void};

pub(crate) type Object = *mut c_void;
pub(crate) type Env = *mut *const Table;

#[repr(C)]
pub(crate) union Value {
    pub long: i64,
    pub int: i32,
}

#[repr(C)]
pub(crate) struct Table {
    _up_to_31: [*const c_void; 31],
    pub get_object_class: unsafe extern "system" fn(Env, Object) -> Object,
    _slot_32: *const c_void,
    pub get_method_id: unsafe extern "system" fn(Env, Object, *const c_char, *const c_char) -> Object,
    _slots_34_to_38: [*const c_void; 5],
    pub call_boolean_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> u8,
    _slots_40_to_170: [*const c_void; 131],
    pub get_array_length: unsafe extern "system" fn(Env, Object) -> i32,
    _slots_172_to_175: [*const c_void; 4],
    pub new_byte_array: unsafe extern "system" fn(Env, i32) -> Object,
    _slots_177_to_199: [*const c_void; 23],
    pub get_byte_region: unsafe extern "system" fn(Env, Object, i32, i32, *mut i8),
    _slots_201_to_207: [*const c_void; 7],
    pub set_byte_region: unsafe extern "system" fn(Env, Object, i32, i32, *const i8),
    _slots_209_to_211: [*const c_void; 3],
    pub set_long_region: unsafe extern "system" fn(Env, Object, i32, i32, *const i64),
    pub set_float_region: unsafe extern "system" fn(Env, Object, i32, i32, *const f32),
    _slots_214_to_227: [*const c_void; 14],
    pub exception_check: unsafe extern "system" fn(Env) -> u8,
    _slot_229: *const c_void,
    pub direct_address: unsafe extern "system" fn(Env, Object) -> *mut c_void,
    pub direct_capacity: unsafe extern "system" fn(Env, Object) -> i64,
}

const _: () = {
    use core::mem::{offset_of, size_of};
    let pointer = size_of::<*const c_void>();
    assert!(offset_of!(Table, get_object_class) == 31 * pointer);
    assert!(offset_of!(Table, get_method_id) == 33 * pointer);
    assert!(offset_of!(Table, call_boolean_a) == 39 * pointer);
    assert!(offset_of!(Table, get_array_length) == 171 * pointer);
    assert!(offset_of!(Table, new_byte_array) == 176 * pointer);
    assert!(offset_of!(Table, get_byte_region) == 200 * pointer);
    assert!(offset_of!(Table, set_byte_region) == 208 * pointer);
    assert!(offset_of!(Table, set_long_region) == 212 * pointer);
    assert!(offset_of!(Table, set_float_region) == 213 * pointer);
    assert!(offset_of!(Table, exception_check) == 228 * pointer);
    assert!(offset_of!(Table, direct_address) == 230 * pointer);
    assert!(offset_of!(Table, direct_capacity) == 231 * pointer);
};
