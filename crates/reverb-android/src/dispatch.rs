//! Process-owned Runnable handoffs. A callback is consumed once, not on a View's
//! lifetime. View work carries its own generation and can reject stale delivery separately.
use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::{JNIEnv, objects::JObject};
use std::{collections::BTreeMap, sync::{Mutex, OnceLock}};

type Job = Box<dyn FnOnce(&mut JNIEnv<'_>) -> Result<()> + Send + 'static>;
struct Queue { next: i64, jobs: BTreeMap<i64, Job> }
static QUEUE: OnceLock<Mutex<Queue>> = OnceLock::new();
fn queue() -> &'static Mutex<Queue> { QUEUE.get_or_init(|| Mutex::new(Queue { next: 0, jobs: BTreeMap::new() })) }

/// Registers a consume-once Runnable without posting it to a Handler.
/// The caller owns cancellation until Android accepts the handoff, and must retain
/// the token for lifecycle cancellation (including a deferred keyguard unlock).
pub fn callback<'j>(platform: &Platform, env: &mut JNIEnv<'j>,
    job: impl FnOnce(&mut JNIEnv<'_>) -> Result<()> + Send + 'static) -> Result<(i64, JObject<'j>)> {
    bridge::normalize_pending(env, Ok(()))?;
    let token = {
        let mut queue = queue().lock().map_err(|_| Error::Unavailable("main queue poisoned".into()))?;
        let next = queue.next.checked_add(1).ok_or_else(|| Error::Unavailable("main queue generation exhausted".into()))?;
        queue.next = next;
        queue.jobs.insert(next, Box::new(job));
        next
    };
    let result = env.with_local_frame_returning_local(8, |env| -> Result<JObject<'_>> {
        let class = platform.class(env, "app.smallthingz.reverb.NativeDispatch")?;
        let runnable = env.new_object(class, "(J)V", &[token.into()])?;
        if runnable.is_null() { return Err(Error::Unavailable("callback allocation returned null".into())); }
        Ok(runnable)
    });
    // Also validate promotion out of the inner frame before publishing the token.
    let result = result.and_then(|runnable| {
        let status = env.exception_check();
        if !matches!(status, Ok(false)) {
            let _ = env.delete_local_ref(runnable);
            return Err(status.err().unwrap_or(jni::errors::Error::JavaException).into());
        }
        if runnable.is_null() { return Err(Error::Unavailable("callback local reference unavailable".into())); }
        Ok(runnable)
    });
    // Preserve the Rust primary and capture/clear Java failure before cancellation.
    let result = bridge::normalize_pending(env, result);
    match result {
        Ok(runnable) => Ok((token, runnable)),
        Err(error) => {
            cancel(token);
            Err(error)
        }
    }
}

pub fn post(platform: &Platform, env: &mut JNIEnv<'_>, delay_ms: u64,
    job: impl FnOnce(&mut JNIEnv<'_>) -> Result<()> + Send + 'static) -> Result<i64> {
    let (token, runnable) = callback(platform, env, job)?;
    let runnable = env.auto_local(runnable);
    let result = bridge::rust_frame(env, 16, |env| -> Result<()> {
        let looper = env.call_static_method("android/os/Looper", "getMainLooper", "()Landroid/os/Looper;", &[])?.l()?;
        let handler = env.new_object("android/os/Handler", "(Landroid/os/Looper;)V", &[(&looper).into()])?;
        // postDelayed adds the current uptime internally and can overflow a clamped delay.
        let when = Platform::uptime(env)?.saturating_add(delay_ms).min(i64::MAX as u64) as i64;
        let accepted = env.call_method(handler, "postAtTime", "(Ljava/lang/Runnable;J)Z",
            &[(&*runnable).into(), when.into()])?.z()?;
        if !accepted { return Err(Error::Unavailable("main looper rejected callback".into())); }
        Ok(())
    });
    // Captured job owners may perform JNI cleanup when cancelled.
    let result = bridge::normalize_pending(env, result);
    if result.is_err() { cancel(token); }
    result.map(|_| token)
}

pub fn cancel(token: i64) -> bool {
    // Drop arbitrary captured owners outside the registry lock, just as delivery does.
    let job = queue().lock().unwrap_or_else(|e| e.into_inner()).jobs.remove(&token);
    job.is_some()
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeDispatch_run(mut env: JNIEnv<'_>, receiver: JObject<'_>) {
    crate::entry(&mut env, "main callback", |env| {
        bridge::normalize_pending(env, Ok(()))?;
        let result = (|| -> Result<()> {
            let token = env.get_field(receiver, "token", "J")?.j()?;
            // Consume once and release the lock before arbitrary app/JNI work.
            let job = queue().lock().unwrap_or_else(|e| e.into_inner()).jobs.remove(&token);
            if let Some(job) = job { job(env)?; }
            Ok(())
        })();
        bridge::normalize_pending(env, result)
    });
}
