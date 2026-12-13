//! Main-thread notification trampoline. No native Activity pointers or JNI globals:
//! only this Activity can retain its pending proof or failure between events.
use crate::jni::{Env, Object, Value};
use core::ptr::{null, null_mut};
use reverb_ui::library_rows::open_delivery;

// Lifecycle events sent directly by the generated class. Compare object identity,
// not AndroidX ordinal, name, or an Activity callback with different ordering.
#[export_name = "Java_app_smallthingz_reverb_RecordingOpenActivity_lifecycleSignal"]
pub unsafe extern "system" fn lifecycle(
    env: Env,
    activity: Object,
    event: Object,
    resume: Object,
    pause: Object,
    destroy: Object,
) {
    let same = (**env).is_same_object;
    if same(env, event, resume) != 0 {
        advance(env, activity, FOREGROUND, null_mut(), null_mut());
    } else if same(env, event, pause) != 0 || same(env, event, destroy) != 0 {
        advance(env, activity, RETIRE, null_mut(), null_mut());
    }
}

#[export_name = "Java_app_smallthingz_reverb_RecordingOpenActivity_signal"]
pub unsafe extern "system" fn signal(env: Env, activity: Object, kind: i32) {
    match kind {
        2 => advance(env, activity, CREATE, null_mut(), null_mut()),
        1 => advance(env, activity, FOREGROUND, null_mut(), null_mut()),
        _ => {} // lost focus is not a pause
    }
}

#[export_name = "Java_app_smallthingz_reverb_RecordingOpenActivity_verified"]
pub unsafe extern "system" fn verified(env: Env, activity: Object, value: Object, failure: Object) {
    advance(
        env,
        activity,
        if value.is_null() { FAILED } else { VERIFIED },
        value,
        failure,
    );
}

// The shared open_delivery input ABI. CREATE only starts the platform read.
const CREATE: i32 = -1;
const VERIFIED: i32 = 0;
const FAILED: i32 = 1;
const FOREGROUND: i32 = 2;
const RETIRE: i32 = 3;
const ALLOWED: i32 = 5;

unsafe fn advance(env: Env, activity: Object, mut event: i32, value: Object, error: Object) {
    let j = &**env;
    macro_rules! checked {
        ($call:expr) => {{
            let result = $call;
            if (j.exception_check)(env) != 0 {
                return;
            }
            result
        }};
    }
    macro_rules! lookup {
        ($call:expr) => {{
            let id = checked!($call);
            if id.is_null() {
                return;
            }
            id
        }};
    }
    let app = lookup!((j.find_class)(
        env,
        c"app/smallthingz/reverb/RecordingOpenActivityKt".as_ptr()
    ));
    let method = |name: &core::ffi::CStr, descriptor: &core::ffi::CStr| {
        (j.get_static_method_id)(env, app, name.as_ptr(), descriptor.as_ptr())
    };
    let owner = Value { object: activity };
    if event == CREATE {
        let read = lookup!(method(
            c"verifyOpen",
            c"(Lapp/smallthingz/reverb/RecordingOpenActivity;)V"
        ));
        (j.call_static_void_method_a)(env, app, read, &owner);
        return;
    }
    let class = lookup!((j.get_object_class)(env, activity));
    let phase = lookup!((j.get_field_id)(
        env,
        class,
        c"phase".as_ptr(),
        c"I".as_ptr()
    ));
    let result = lookup!((j.get_field_id)(
        env,
        class,
        c"result".as_ptr(),
        c"Landroid/content/Intent;".as_ptr()
    ));
    let failure = lookup!((j.get_field_id)(
        env,
        class,
        c"failure".as_ptr(),
        c"Ljava/lang/Throwable;".as_ptr()
    ));
    loop {
        let old = checked!((j.get_int_field)(env, activity, phase));
        let next = open_delivery(old | (event << 8));
        checked!((j.set_int_field)(env, activity, phase, next & 255));
        let effect = next >> 8;
        if effect == 0 {
            return;
        }
        if effect == 1 {
            if event == VERIFIED {
                checked!((j.set_object_field)(env, activity, result, value));
            } else if event == FAILED {
                checked!((j.set_object_field)(env, activity, failure, error));
            }
            let allowed = lookup!(method(
                c"navigationAllowed",
                c"(Lapp/smallthingz/reverb/RecordingOpenActivity;)Z"
            ));
            if checked!((j.call_static_boolean_method_a)(env, app, allowed, &owner)) == 0 {
                return;
            }
            // The focus read may have reentered and retired this request.
            event = ALLOWED;
            continue;
        }
        let payload = match effect {
            2 => checked!((j.get_object_field)(env, activity, result)),
            4 if event == FAILED => error, // failed read arrived after pause
            _ => checked!((j.get_object_field)(env, activity, failure)),
        };
        checked!((j.set_object_field)(env, activity, result, null_mut()));
        checked!((j.set_object_field)(env, activity, failure, null_mut()));
        let failure_sig = c"(Lapp/smallthingz/reverb/RecordingOpenActivity;Ljava/lang/Throwable;)V";
        let terminal = match effect {
            2 => lookup!(method(
                c"launchViewer",
                c"(Lapp/smallthingz/reverb/RecordingOpenActivity;Landroid/content/Intent;)V"
            )),
            3 => lookup!(method(c"visibleFailure", failure_sig)),
            4 => lookup!(method(c"passiveFailure", failure_sig)),
            _ => {
                let finish = lookup!((j.get_method_id)(
                    env,
                    class,
                    c"finish".as_ptr(),
                    c"()V".as_ptr()
                ));
                (j.call_void_a)(env, activity, finish, null());
                return;
            }
        };
        let args = [owner, Value { object: payload }];
        (j.call_static_void_method_a)(env, app, terminal, args.as_ptr());
        return;
    }
}
