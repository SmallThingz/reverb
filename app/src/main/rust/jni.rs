//! Subset of the JNI 1.4 table used by the Rust platform adapters. The C compiler verifies the ABI
//! against each selected SDK's jni.h, including on the host (jni_layout.h).
use core::ffi::{c_char, c_void};

pub(crate) type Object = *mut c_void;
pub(crate) type Env = *mut *const Table;

#[repr(C)]
pub(crate) union Value {
    pub object: Object,
    pub long: i64,
    pub int: i32,
}

#[repr(C)]
pub(crate) struct Table {
    _slots_0_to_5: [*const c_void; 6],
    pub find_class: unsafe extern "system" fn(Env, *const c_char) -> Object,
    _slots_7_to_12: [*const c_void; 6],
    pub throw: unsafe extern "system" fn(Env, Object) -> i32,
    pub throw_new: unsafe extern "system" fn(Env, Object, *const c_char) -> i32,
    pub exception_occurred: unsafe extern "system" fn(Env) -> Object,
    _slot_16: *const c_void,
    pub exception_clear: unsafe extern "system" fn(Env),
    _slot_18: *const c_void,
    pub push_local_frame: unsafe extern "system" fn(Env, i32) -> i32,
    pub pop_local_frame: unsafe extern "system" fn(Env, Object) -> Object,
    _slots_21_to_22: [*const c_void; 2],
    pub delete_local_ref: unsafe extern "system" fn(Env, Object),
    pub is_same_object: unsafe extern "system" fn(Env, Object, Object) -> u8,
    _slots_25_to_29: [*const c_void; 5],
    pub new_object_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> Object,
    pub get_object_class: unsafe extern "system" fn(Env, Object) -> Object,
    pub is_instance_of: unsafe extern "system" fn(Env, Object, Object) -> u8,
    pub get_method_id:
        unsafe extern "system" fn(Env, Object, *const c_char, *const c_char) -> Object,
    _slots_34_to_35: [*const c_void; 2],
    pub call_object_method_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> Object,
    _slots_37_to_38: [*const c_void; 2],
    pub call_boolean_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> u8,
    _slots_40_to_50: [*const c_void; 11],
    pub call_int_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> i32,
    _slots_52_to_53: [*const c_void; 2],
    pub call_long_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> i64,
    _slots_55_to_62: [*const c_void; 8],
    pub call_void_a: unsafe extern "system" fn(Env, Object, Object, *const Value),
    _slots_64_to_93: [*const c_void; 30],
    pub get_field_id: unsafe extern "system" fn(Env, Object, *const c_char, *const c_char) -> Object,
    pub get_object_field: unsafe extern "system" fn(Env, Object, Object) -> Object,
    _slots_96_to_99: [*const c_void; 4],
    pub get_int_field: unsafe extern "system" fn(Env, Object, Object) -> i32,
    _slots_101_to_103: [*const c_void; 3],
    pub set_object_field: unsafe extern "system" fn(Env, Object, Object, Object),
    _slots_105_to_108: [*const c_void; 4],
    pub set_int_field: unsafe extern "system" fn(Env, Object, Object, i32),
    _slots_110_to_112: [*const c_void; 3],
    pub get_static_method_id: unsafe extern "system" fn(Env, Object, *const c_char, *const c_char) -> Object,
    _slots_114_to_115: [*const c_void; 2],
    pub call_static_object_method_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> Object,
    _slots_117_to_118: [*const c_void; 2],
    pub call_static_boolean_method_a: unsafe extern "system" fn(Env, Object, Object, *const Value) -> u8,
    _slots_120_to_142: [*const c_void; 23],
    pub call_static_void_method_a: unsafe extern "system" fn(Env, Object, Object, *const Value),
    _slots_144_to_162: [*const c_void; 19],
    pub new_string: unsafe extern "system" fn(Env, *const u16, i32) -> Object,
    pub get_string_length: unsafe extern "system" fn(Env, Object) -> i32,
    pub get_string_chars: unsafe extern "system" fn(Env, Object, *mut u8) -> *const u16,
    pub release_string_chars: unsafe extern "system" fn(Env, Object, *const u16),
    _slots_167_to_170: [*const c_void; 4],
    pub get_array_length: unsafe extern "system" fn(Env, Object) -> i32,
    _slot_172: *const c_void,
    pub get_object_array_element: unsafe extern "system" fn(Env, Object, i32) -> Object,
    _slots_174_to_175: [*const c_void; 2],
    pub new_byte_array: unsafe extern "system" fn(Env, i32) -> Object,
    _slots_177_to_178: [*const c_void; 2],
    pub new_int_array: unsafe extern "system" fn(Env, i32) -> Object,
    pub new_long_array: unsafe extern "system" fn(Env, i32) -> Object,
    pub new_float_array: unsafe extern "system" fn(Env, i32) -> Object,
    _slots_182_to_186: [*const c_void; 5],
    pub get_int_elements: unsafe extern "system" fn(Env, Object, *mut u8) -> *mut i32,
    _slots_188_to_189: [*const c_void; 2],
    pub get_double_elements: unsafe extern "system" fn(Env, Object, *mut u8) -> *mut f64,
    _slots_191_to_194: [*const c_void; 4],
    pub release_int_elements: unsafe extern "system" fn(Env, Object, *mut i32, i32),
    _slots_196_to_197: [*const c_void; 2],
    pub release_double_elements: unsafe extern "system" fn(Env, Object, *mut f64, i32),
    _slot_199: *const c_void,
    pub get_byte_region: unsafe extern "system" fn(Env, Object, i32, i32, *mut i8),
    _slots_201_to_202: [*const c_void; 2],
    pub get_int_region: unsafe extern "system" fn(Env, Object, i32, i32, *mut i32),
    pub get_long_region: unsafe extern "system" fn(Env, Object, i32, i32, *mut i64),
    pub get_float_region: unsafe extern "system" fn(Env, Object, i32, i32, *mut f32),
    _slots_206_to_207: [*const c_void; 2],
    pub set_byte_region: unsafe extern "system" fn(Env, Object, i32, i32, *const i8),
    _slots_209_to_210: [*const c_void; 2],
    pub set_int_region: unsafe extern "system" fn(Env, Object, i32, i32, *const i32),
    pub set_long_region: unsafe extern "system" fn(Env, Object, i32, i32, *const i64),
    pub set_float_region: unsafe extern "system" fn(Env, Object, i32, i32, *const f32),
    _slots_214_to_219: [*const c_void; 6],
    pub get_string_region: unsafe extern "system" fn(Env, Object, i32, i32, *mut u16),
    _slot_221: *const c_void,
    pub get_critical: unsafe extern "system" fn(Env, Object, *mut u8) -> Object,
    pub release_critical: unsafe extern "system" fn(Env, Object, Object, i32),
    _slots_224_to_227: [*const c_void; 4],
    pub exception_check: unsafe extern "system" fn(Env) -> u8,
    _slot_229: *const c_void,
    pub direct_address: unsafe extern "system" fn(Env, Object) -> *mut c_void,
    pub direct_capacity: unsafe extern "system" fn(Env, Object) -> i64,
}

const _: () = {
    use core::mem::{offset_of, size_of};
    let pointer = size_of::<*const c_void>();
    assert!(offset_of!(Table, find_class) == 6 * pointer);
    assert!(offset_of!(Table, throw) == 13 * pointer);
    assert!(offset_of!(Table, throw_new) == 14 * pointer);
    assert!(offset_of!(Table, exception_occurred) == 15 * pointer);
    assert!(offset_of!(Table, exception_clear) == 17 * pointer);
    assert!(offset_of!(Table, push_local_frame) == 19 * pointer);
    assert!(offset_of!(Table, pop_local_frame) == 20 * pointer);
    assert!(offset_of!(Table, delete_local_ref) == 23 * pointer);
    assert!(offset_of!(Table, is_same_object) == 24 * pointer);
    assert!(offset_of!(Table, new_object_a) == 30 * pointer);
    assert!(offset_of!(Table, get_object_class) == 31 * pointer);
    assert!(offset_of!(Table, is_instance_of) == 32 * pointer);
    assert!(offset_of!(Table, get_method_id) == 33 * pointer);
    assert!(offset_of!(Table, call_object_method_a) == 36 * pointer);
    assert!(offset_of!(Table, call_boolean_a) == 39 * pointer);
    assert!(offset_of!(Table, call_int_a) == 51 * pointer);
    assert!(offset_of!(Table, call_long_a) == 54 * pointer);
    assert!(offset_of!(Table, call_void_a) == 63 * pointer);
    assert!(offset_of!(Table, get_field_id) == 94 * pointer);
    assert!(offset_of!(Table, get_object_field) == 95 * pointer);
    assert!(offset_of!(Table, get_int_field) == 100 * pointer);
    assert!(offset_of!(Table, set_object_field) == 104 * pointer);
    assert!(offset_of!(Table, set_int_field) == 109 * pointer);
    assert!(offset_of!(Table, get_static_method_id) == 113 * pointer);
    assert!(offset_of!(Table, call_static_object_method_a) == 116 * pointer);
    assert!(offset_of!(Table, call_static_boolean_method_a) == 119 * pointer);
    assert!(offset_of!(Table, call_static_void_method_a) == 143 * pointer);
    assert!(offset_of!(Table, new_string) == 163 * pointer);
    assert!(offset_of!(Table, get_string_length) == 164 * pointer);
    assert!(offset_of!(Table, get_string_chars) == 165 * pointer);
    assert!(offset_of!(Table, release_string_chars) == 166 * pointer);
    assert!(offset_of!(Table, get_string_region) == 220 * pointer);
    assert!(offset_of!(Table, get_array_length) == 171 * pointer);
    assert!(offset_of!(Table, get_object_array_element) == 173 * pointer);
    assert!(offset_of!(Table, new_byte_array) == 176 * pointer);
    assert!(offset_of!(Table, new_int_array) == 179 * pointer);
    assert!(offset_of!(Table, new_long_array) == 180 * pointer);
    assert!(offset_of!(Table, new_float_array) == 181 * pointer);
    assert!(offset_of!(Table, get_int_elements) == 187 * pointer);
    assert!(offset_of!(Table, get_double_elements) == 190 * pointer);
    assert!(offset_of!(Table, release_int_elements) == 195 * pointer);
    assert!(offset_of!(Table, release_double_elements) == 198 * pointer);
    assert!(offset_of!(Table, get_byte_region) == 200 * pointer);
    assert!(offset_of!(Table, get_int_region) == 203 * pointer);
    assert!(offset_of!(Table, get_long_region) == 204 * pointer);
    assert!(offset_of!(Table, get_float_region) == 205 * pointer);
    assert!(offset_of!(Table, set_byte_region) == 208 * pointer);
    assert!(offset_of!(Table, set_int_region) == 211 * pointer);
    assert!(offset_of!(Table, set_long_region) == 212 * pointer);
    assert!(offset_of!(Table, set_float_region) == 213 * pointer);
    assert!(offset_of!(Table, get_critical) == 222 * pointer);
    assert!(offset_of!(Table, release_critical) == 223 * pointer);
    assert!(offset_of!(Table, exception_check) == 228 * pointer);
    assert!(offset_of!(Table, direct_address) == 230 * pointer);
    assert!(offset_of!(Table, direct_capacity) == 231 * pointer);
};

/// Lend a primitive array for bounded, synchronous work only. Prior to entry,
/// check lengths and disjointness. The pointer must not escape the closure.
/// No blocking, callbacks or JNI calls except nested critical sections.
/// A failed pin leaves any pending exception intact and never invokes action.
#[inline]
pub(crate) unsafe fn critical<T>(
    env: Env,
    array: Object,
    write: bool,
    action: impl FnOnce(*mut u8) -> T,
) -> Option<T> {
    const JNI_ABORT: i32 = 2;
    if array.is_null() {
        return None;
    }
    let data = ((**env).get_critical)(env, array, core::ptr::null_mut());
    if data.is_null() {
        return None;
    }
    let result = action(data.cast());
    ((**env).release_critical)(env, array, data, if write { 0 } else { JNI_ABORT });
    Some(result)
}

pub(crate) struct ByteStream {
    env: Env,
    pub(crate) stream: Object,
    class: Object,
    method: Object,
}

impl ByteStream {
    pub(crate) unsafe fn new(env: Env, stream: Object, name: &core::ffi::CStr) -> Option<Self> {
        let j = &**env;
        if stream.is_null() { return None; }
        let class = (j.get_object_class)(env, stream);
        if class.is_null() { return None; }
        let method = (j.get_method_id)(env, class, name.as_ptr(), c"([BII)V".as_ptr());
        (!method.is_null()).then_some(Self { env, stream, class, method })
    }

    pub(crate) unsafe fn run(&self, buffer: Object, size: usize) -> Option<()> {
        let j = &**self.env;
        let args = [Value { object: buffer }, Value { int: 0 }, Value { int: size as i32 }];
        (j.call_void_a)(self.env, self.stream, self.method, args.as_ptr());
        ((j.exception_check)(self.env) == 0).then_some(())
    }

    pub(crate) unsafe fn read(&self, buffer: Object, bytes: &mut [u8]) -> Option<()> {
        self.run(buffer, bytes.len())?;
        let j = &**self.env;
        (j.get_byte_region)(self.env, buffer, 0, bytes.len() as i32, bytes.as_mut_ptr().cast());
        ((j.exception_check)(self.env) == 0).then_some(())
    }

    pub(crate) unsafe fn method(&self, name: &core::ffi::CStr, signature: &core::ffi::CStr) -> Option<Object> {
        let m = ((**self.env).get_method_id)(self.env, self.class, name.as_ptr(), signature.as_ptr());
        (!m.is_null()).then_some(m)
    }

    pub(crate) unsafe fn write(&self, buffer: Object, bytes: &[u8]) -> Option<()> {
        let j = &**self.env;
        (j.set_byte_region)(self.env, buffer, 0, bytes.len() as i32, bytes.as_ptr().cast());
        if (j.exception_check)(self.env) != 0 { return None; }
        self.run(buffer, bytes.len())
    }
}
