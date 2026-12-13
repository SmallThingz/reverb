//! No worker or recorder is created here. All JNI references are local to onReceive.
//! The existing controller retains the application context and owns serialized work.
use crate::jni::{Env, Object, Value};
use core::ptr::null;

#[export_name = "Java_app_smallthingz_reverb_BootCompletedReceiver_deliver"]
pub unsafe extern "system" fn receive(env: Env, receiver: Object, context: Object, intent: Object) {
    let j = &**env;
    if intent.is_null() || context.is_null() { return; }
    // Lookup and token allocation failures must precede transfer of platform ownership.
    macro_rules! require {
        ($call:expr) => {{
            let value = $call;
            if (j.exception_check)(env) != 0 || value.is_null() { return; }
            value
        }};
    }
    let intent_class = require!((j.find_class)(env, c"android/content/Intent".as_ptr()));
    let get_action = require!((j.get_method_id)(env, intent_class, c"getAction".as_ptr(), c"()Ljava/lang/String;".as_ptr()));
    let action = require!((j.call_object_method_a)(env, intent, get_action, null()));
    const BOOT: &[u8] = b"android.intent.action.BOOT_COMPLETED";
    if (j.get_string_length)(env, action) != BOOT.len() as i32 { return; }
    let mut units = [0u16; BOOT.len()];
    (j.get_string_region)(env, action, 0, units.len() as i32, units.as_mut_ptr());
    if (j.exception_check)(env) != 0 || !units.iter().copied().eq(BOOT.iter().copied().map(u16::from)) {
        return;
    }
    let receiver_class = require!((j.find_class)(env, c"android/content/BroadcastReceiver".as_ptr()));
    let go_async = require!((j.get_method_id)(env, receiver_class, c"goAsync".as_ptr(),
        c"()Landroid/content/BroadcastReceiver$PendingResult;".as_ptr()));
    let context_class = require!((j.find_class)(env, c"android/content/Context".as_ptr()));
    let app_context = require!((j.get_method_id)(env, context_class, c"getApplicationContext".as_ptr(),
        c"()Landroid/content/Context;".as_ptr()));
    let exception = require!((j.find_class)(env, c"java/lang/Exception".as_ptr()));
    let token = require!((j.find_class)(env, c"java/util/concurrent/atomic/AtomicBoolean".as_ptr()));
    let init = require!((j.get_method_id)(env, token, c"<init>".as_ptr(), c"()V".as_ptr()));
    let done = require!((j.new_object_a)(env, token, init, null()));
    let adapter = require!((j.find_class)(env, c"app/smallthingz/reverb/BootResumeNotification".as_ptr()));
    let enqueue = require!((j.get_static_method_id)(env, adapter, c"enqueueBroadcast".as_ptr(),
        c"(Landroid/content/Context;Landroid/content/BroadcastReceiver$PendingResult;Ljava/util/concurrent/atomic/AtomicBoolean;)V".as_ptr()));
    let finish = require!((j.get_static_method_id)(env, adapter, c"finishBroadcast".as_ptr(),
        c"(Landroid/content/BroadcastReceiver$PendingResult;Ljava/util/concurrent/atomic/AtomicBoolean;)V".as_ptr()));
    let report = require!((j.get_static_method_id)(env, adapter, c"rejectedBroadcast".as_ptr(),
        c"(Landroid/content/Context;Ljava/lang/Exception;)V".as_ptr()));

    let pending = require!((j.call_object_method_a)(env, receiver, go_async, null()));
    let app = (j.call_object_method_a)(env, context, app_context, null());
    let args = [Value { object: app }, Value { object: pending }, Value { object: done }];
    if (j.exception_check)(env) == 0 {
        (j.call_static_void_method_a)(env, adapter, enqueue, args.as_ptr());
        if (j.exception_check)(env) == 0 { return; } // worker finally owns completion
    }
    // Only the pending throwable APIs are valid until ExceptionClear. A synchronous
    // callback may already have completed this ticket; never double-finish it.
    let error = (j.exception_occurred)(env);
    (j.exception_clear)(env);
    let recoverable = (j.is_instance_of)(env, error, exception) != 0;
    (j.call_static_void_method_a)(env, adapter, finish, args[1..].as_ptr());
    if (j.exception_check)(env) != 0 {
        if recoverable { return; } // Original catch(Exception): finish failure escapes.
        let cleanup = (j.exception_occurred)(env);
        (j.exception_clear)(env);
        // Preserve the fatal identity even if suppression itself runs out of memory.
        if !cleanup.is_null() && (j.is_same_object)(env, error, cleanup) == 0 {
            let class = (j.get_object_class)(env, error);
            if !class.is_null() {
                let add = (j.get_method_id)(env, class, c"addSuppressed".as_ptr(), c"(Ljava/lang/Throwable;)V".as_ptr());
                if !add.is_null() { (j.call_void_a)(env, error, add, &Value { object: cleanup }); }
            }
            if (j.exception_check)(env) != 0 { (j.exception_clear)(env); }
        }
    }
    if recoverable {
        let args = [Value { object: context }, Value { object: error }];
        (j.call_static_void_method_a)(env, adapter, report, args.as_ptr());
    } else {
        (j.throw)(env, error);
    }
}
