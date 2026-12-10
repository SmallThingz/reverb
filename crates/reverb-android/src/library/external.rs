//! Worker intent preparation and exact main-thread delivery. The Library actor
//! owns request generations and parked results; no Activity is retained by IO.
use super::{Event, ExternalReady, LibraryRuntime};
use crate::{bridge::{self, Error, Result}, content_provider, platform::Platform, recording_open, window};
use jni::{objects::{GlobalRef, JObject}, JNIEnv};
use reverb_core::storage::Recording;
use std::fmt::Display;

const READ_GRANT: i32 = 1;
const STREAM: &str = "android.intent.extra.STREAM";

fn mime(row: &Recording) -> &str {
    if row.mime_type.trim().is_empty() { "audio/*" } else { &row.mime_type }
}

fn uri<'j>(env: &mut JNIEnv<'j>, value: &str) -> Result<JObject<'j>> {
    let text = env.new_string(value)?;
    let text = env.auto_local(text);
    let uri = env.call_static_method("android/net/Uri", "parse", "(Ljava/lang/String;)Landroid/net/Uri;",
        &[(&*text).into()])?.l()?;
    if uri.is_null() { return Err(Error::Unavailable("Verified recording URI unavailable".into())); }
    Ok(uri)
}

/// Call off-main with the captured exact recording revisions. No partial batch
/// or URI grant escapes if one verification or intent-construction step fails.
pub(super) fn prepare(platform: &Platform, rows: &[Recording], share: bool) -> Result<GlobalRef> {
    let first = rows.first().ok_or_else(|| Error::Invalid("No recordings selected".into()))?;
    if !share {
        if rows.len() != 1 { return Err(Error::Invalid("External playback requires one recording".into())); }
        // The trampoline verifies this same receipt on its IO worker, and the
        // identity-bound provider verifies it again when the viewer opens it.
        return platform.with_env(|env| {
            let intent = recording_open::intent_for(platform, env, first)?;
            bridge::global(env, &intent)
        });
    }
    let count = i32::try_from(rows.len()).map_err(|_| Error::Invalid("Too many recordings to share".into()))?;
    let uris = rows.iter().map(content_provider::verified_uri).collect::<Result<Vec<_>>>()?;
    let common_mime = if rows.iter().all(|row| mime(row) == mime(first)) { mime(first) } else { "audio/*" };
    platform.with_env(|env| {
        let action = env.new_string(if count == 1 { "android.intent.action.SEND" } else { "android.intent.action.SEND_MULTIPLE" })?;
        let intent = env.new_object("android/content/Intent", "(Ljava/lang/String;)V", &[(&action).into()])?;
        let mime = env.new_string(common_mime)?;
        env.call_method(&intent, "setType", "(Ljava/lang/String;)Landroid/content/Intent;", &[(&mime).into()])?;
        env.call_method(&intent, "addFlags", "(I)Landroid/content/Intent;", &[READ_GRANT.into()])?;
        let first_uri = uri(env, &uris[0])?;
        let resolver = env.call_method(platform.context.as_obj(), "getContentResolver", "()Landroid/content/ContentResolver;", &[])?.l()?;
        if resolver.is_null() { return Err(Error::Unavailable("Recording resolver unavailable".into())); }
        let label = env.new_string(&first.display_name)?;
        let clip = env.call_static_method("android/content/ClipData", "newUri",
            "(Landroid/content/ContentResolver;Ljava/lang/CharSequence;Landroid/net/Uri;)Landroid/content/ClipData;",
            &[(&resolver).into(), (&label).into(), (&first_uri).into()])?.l()?;
        if clip.is_null() { return Err(Error::Unavailable("Recording share data unavailable".into())); }
        let stream = env.new_string(STREAM)?;
        if count == 1 {
            env.call_method(&intent, "putExtra", "(Ljava/lang/String;Landroid/os/Parcelable;)Landroid/content/Intent;",
                &[(&stream).into(), (&first_uri).into()])?;
        } else {
            let list = env.new_object("java/util/ArrayList", "(I)V", &[count.into()])?;
            env.call_method(&list, "add", "(Ljava/lang/Object;)Z", &[(&first_uri).into()])?;
            for value in &uris[1..] {
                // JNI local capacity is constant even for large multi-selections.
                bridge::rust_frame(env, 16, |env| {
                    let uri = uri(env, value)?;
                    env.call_method(&list, "add", "(Ljava/lang/Object;)Z", &[(&uri).into()])?;
                    let item = env.new_object("android/content/ClipData$Item", "(Landroid/net/Uri;)V", &[(&uri).into()])?;
                    env.call_method(&clip, "addItem", "(Landroid/content/ClipData$Item;)V", &[(&item).into()])?;
                    Ok(())
                })?;
            }
            env.call_method(&intent, "putParcelableArrayListExtra", "(Ljava/lang/String;Ljava/util/ArrayList;)Landroid/content/Intent;",
                &[(&stream).into(), (&list).into()])?;
        }
        env.call_method(&intent, "setClipData", "(Landroid/content/ClipData;)V", &[(&clip).into()])?;
        let title = platform.text(env, if count == 1 { "share_recording_title" } else { "share_recordings_title" })?;
        let title = env.new_string(title)?;
        let chooser = env.call_static_method("android/content/Intent", "createChooser",
            "(Landroid/content/Intent;Ljava/lang/CharSequence;)Landroid/content/Intent;",
            &[(&intent).into(), (&title).into()])?.l()?;
        if chooser.is_null() { return Err(Error::Unavailable("Recording chooser unavailable".into())); }
        // Both chooser and payload carry exactly the verified read-only batch.
        env.call_method(&chooser, "setClipData", "(Landroid/content/ClipData;)V", &[(&clip).into()])?;
        env.call_method(&chooser, "addFlags", "(I)Landroid/content/Intent;", &[READ_GRANT.into()])?;
        bridge::global(env, &chooser)
    })
}

/// Main-thread handoff only after the actor's exact request and focus checks.
/// Start failure is returned to that owner; this helper never retries or reports twice.
pub(super) fn launch(env: &mut JNIEnv<'_>, activity: &JObject<'_>, intent: &GlobalRef) -> Result<()> {
    bridge::normalize_pending(env, Ok(()))?;
    let result = bridge::rust_frame(env, 8, |env| {
        if activity.is_null() || intent.as_obj().is_null() {
            return Err(Error::Invalid("Recording launch owner unavailable".into()));
        }
        env.call_method(activity, "startActivity", "(Landroid/content/Intent;)V", &[intent.as_obj().into()])?;
        Ok(())
    });
    bridge::normalize_pending(env, result)
}

/// One user-facing terminal notice. Diagnostics may contain provider paths or
/// tokens, so they go only to the log, never into the process feedback FIFO.
pub(super) fn failure(platform: &Platform, share: bool, error: &impl Display) {
    let (key, fallback) = if share {
        ("share_recording_failed", "Couldn't share recording.")
    } else {
        ("recording_open_failed", "The recording could not be opened.")
    };
    let text = platform.with_env(|env| {
        bridge::log(env, 5, &format!("Library external request: {error}"));
        let localized = platform.text(env, key);
        match bridge::normalize_pending(env, localized) {
            Ok(text) => Ok(text),
            Err(error) => {
                bridge::log(env, 5, &format!("Library external message: {error}"));
                Ok(fallback.to_owned())
            }
        }
    }).unwrap_or_else(|_| fallback.to_owned());
    if let Err(error) = crate::application::feedback(None, text, true) {
        // Feedback may already be queued even when its main-thread post fails.
        // Log the delivery error, but never enqueue a duplicate notice or retry.
        let _ = platform.with_env(|env| {
            bridge::log(env, 5, &format!("Library external feedback delivery: {error}"));
            Ok(())
        });
    }
}

/// The actor has consumed this pending result. Only temporary focus loss may
/// return the same receipt to it; retirement never retries or retargets a launch.
pub(super) fn deliver(runtime: LibraryRuntime, pending: ExternalReady) {
    let share = pending.share;
    let callback = runtime.clone();
    let posted = runtime.post(move |env| {
        if !callback.external_current(pending.owner, pending.generation, &pending.rows) { return Ok(()); }
        let Some(window) = window::get(pending.owner.window) else { return Ok(()); };
        if !window.is_resumed() { return Ok(()); }
        // None is a retired/unavailable host; Some(false) is focus-only loss.
        // Contain every JNI failure here so consuming the pending result cannot
        // turn an eligibility failure into a lost terminal notice.
        let host = (|| -> Result<Option<bool>> {
            bridge::normalize_pending(env, Ok(()))?;
            let activity = window.activity.as_obj();
            let view = window.view.as_obj();
            if env.call_method(activity, "isFinishing", "()Z", &[])?.z()?
                || env.call_method(activity, "isDestroyed", "()Z", &[])?.z()?
                || !env.call_method(view, "isAttachedToWindow", "()Z", &[])?.z()?
                || !env.call_method(view, "isShown", "()Z", &[])?.z()? {
                return Ok(None);
            }
            Ok(Some(env.call_method(view, "hasWindowFocus", "()Z", &[])?.z()?))
        })();
        let focused = match bridge::normalize_pending(env, host) {
            Ok(Some(focused)) => focused,
            Ok(None) => return Ok(()),
            Err(error) => {
                failure(&callback.storage.platform, share, &error);
                return Ok(());
            }
        };
        if !callback.external_current(pending.owner, pending.generation, &pending.rows)
            || !window.is_resumed() { return Ok(()); }
        if !focused {
            if let Err(error) = callback.send(Event::ExternalReady(pending.owner, pending.generation,
                pending.rows, share, Ok(pending.intent))) {
                failure(&callback.storage.platform, share, &error);
            }
            return Ok(());
        }
        if let Err(error) = launch(env, window.activity.as_obj(), &pending.intent) {
            failure(&callback.storage.platform, share, &error);
        }
        Ok(())
    });
    if let Err(error) = posted { failure(&runtime.storage.platform, share, &error); }
}
