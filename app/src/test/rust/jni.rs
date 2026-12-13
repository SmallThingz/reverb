//! rustc --edition 2021 --test app/src/test/rust/jni.rs -o /tmp/jni-test && /tmp/jni-test
#[path = "../../main/rust/jni.rs"]
mod jni;
use jni::{critical, Env, Object, Table};
use std::ptr::null_mut;

// Exercise the two real JNIEnv slots without requiring a JVM to simulate allocation failure.
#[derive(Default)]
struct Mock {
    fail: bool,
    releases: Vec<i32>,
}

unsafe extern "system" fn get(_: Env, array: Object, _: *mut u8) -> Object {
    if (*array.cast::<Mock>()).fail {
        null_mut()
    } else {
        array
    }
}

unsafe extern "system" fn release(_: Env, array: Object, _: Object, mode: i32) {
    (*array.cast::<Mock>()).releases.push(mode);
}

#[test]
fn inner_failure_releases_outer_and_readers_never_commit() {
    let mut slots = [std::ptr::null::<()>(); std::mem::size_of::<Table>() / size_of::<usize>()];
    slots[222] = get as *const ();
    slots[223] = release as *const ();
    let mut table = slots.as_ptr().cast::<Table>();
    let env = &raw mut table;
    let mut outer = Mock::default();
    let mut inner = Mock::default();
    unsafe {
        for fail in [false, true] {
            inner.fail = fail;
            let result = critical(env, (&raw mut outer).cast(), true, |_| {
                critical(env, (&raw mut inner).cast(), false, |_| 7)
            });
            assert_eq!(result, Some((!fail).then_some(7)));
        }
    }
    assert_eq!(outer.releases, [0, 0]);
    assert_eq!(inner.releases, [2]);
}
