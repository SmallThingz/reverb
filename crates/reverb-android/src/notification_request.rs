//! Released saved-notification wire contract. This leaf owns no Activity, route,
//! catalog or playback lifetime. A decoded request is a selection, never read proof.
use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::{JNIEnv, objects::{JObject, JThrowable}};
use reverb_core::storage::{Recording, StorageType};

pub(crate) const EXTRA: &str = "reverb_saved_recording_playback";
pub(crate) const SAVED_NOTIFICATION_ID: i32 = 43;
const TOKEN_LIMIT: usize = 128;
const VALUE_LIMIT: usize = 16_384;

#[derive(Clone, Debug, Eq, PartialEq)]
pub(crate) struct SavedRecordingRequest {
    pub token: String,
    pub recording_id: String,
    pub storage: StorageType,
    pub identity: String,
}

// Kotlin Char.isWhitespace includes the Java whitespace/space-character union,
// including U+001C..001F but not U+0085. Never trim or normalize selected bytes.
fn blank(value: &str) -> bool {
    value.chars().all(|c| matches!(c, '\u{0009}'..='\u{000d}' | '\u{001c}'..='\u{0020}' |
        '\u{00a0}' | '\u{1680}' | '\u{2000}'..='\u{200a}' | '\u{2028}' | '\u{2029}' |
        '\u{202f}' | '\u{205f}' | '\u{3000}'))
}
fn valid(value: &str, limit: usize) -> bool {
    !blank(value) && !value.contains('\0') && value.encode_utf16().count() <= limit
}
fn allocated(env: &JNIEnv<'_>, value: &JObject<'_>) -> Result<()> {
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if value.is_null() { return Err(Error::Unavailable("Saved request allocation failed".into())); }
    Ok(())
}
fn promoted<'j>(env: &JNIEnv<'j>, value: JObject<'j>) -> Result<JObject<'j>> {
    let value = env.auto_local(value);
    allocated(env, &value)?;
    Ok(value.forget())
}

// Only malformed external envelopes are ordinary rejection. Allocation/linkage
// failures remain errors. Classification failure preserves the original throwable.
fn malformed(env: &mut JNIEnv<'_>, thrown: &JThrowable<'_>) -> bool {
    for class in ["android/os/BadParcelableException", "java/lang/ClassCastException"] {
        match env.is_instance_of(thrown, class) {
            Ok(true) => return true,
            Ok(false) => {},
            Err(_) => { let _ = env.exception_clear(); return false; },
        }
    }
    false
}
fn restore(env: &mut JNIEnv<'_>, error: Error, thrown: Option<&JThrowable<'_>>) -> Error {
    if let Some(thrown) = thrown {
        if let Err(secondary) = env.throw(thrown) {
            return Error::Secondary { primary: Box::new(error), secondary: Box::new(secondary.into()) };
        }
    }
    error
}
fn inbound<T>(env: &mut JNIEnv<'_>, outcome: Result<Option<T>>) -> Result<Option<T>> {
    let Some(thrown) = bridge::take_exception(env)? else { return outcome; };
    if malformed(env, &thrown) { return Ok(None); }
    let error = outcome.err().unwrap_or_else(|| jni::errors::Error::JavaException.into());
    Err(restore(env, error, Some(&thrown)))
}
fn raw<'j>(env: &mut JNIEnv<'j>, bundle: &JObject<'_>, key: &str) -> Result<JObject<'j>> {
    let key = env.new_string(key)?;
    allocated(env, &key)?;
    Ok(env.call_method(bundle, "get", "(Ljava/lang/String;)Ljava/lang/Object;", &[(&key).into()])?.l()?)
}
fn text(env: &mut JNIEnv<'_>, bundle: &JObject<'_>, key: &str, limit: usize) -> Result<Option<String>> {
    bridge::rust_frame(env, 12, |env| {
        let value = raw(env, bundle, key)?;
        if value.is_null() || !env.is_instance_of(&value, "java/lang/String")? { return Ok(None); }
        let length = env.call_method(&value, "length", "()I", &[])?.i()?;
        if length <= 0 || length as usize > limit { return Ok(None); }
        let chars = env.new_char_array(length)?;
        allocated(env, &chars)?;
        env.call_method(&value, "getChars", "(II[CI)V", &[0.into(), length.into(), (&chars).into(), 0.into()])?;
        let mut units = vec![0u16; length as usize];
        env.get_char_array_region(&chars, 0, &mut units)?;
        // Never replace an unpaired surrogate and accidentally select another ID.
        Ok(String::from_utf16(&units).ok().filter(|s| valid(s, limit)))
    })
}

fn name_uuid(env: &mut JNIEnv<'_>, bytes: &[u8]) -> Result<String> {
    bridge::rust_frame(env, 8, |env| {
        let bytes = env.byte_array_from_slice(bytes)?;
        allocated(env, &bytes)?;
        let uuid = env.call_static_method("java/util/UUID", "nameUUIDFromBytes", "([B)Ljava/util/UUID;", &[(&bytes).into()])?.l()?;
        let value = env.call_method(uuid, "toString", "()Ljava/lang/String;", &[])?.l()?;
        bridge::string(env, value)
    })
}

/// Visible notifications replace only by logical recording ID; never by a 32-bit hash.
pub(crate) fn saved_tag(env: &mut JNIEnv<'_>, recording_id: &str) -> Result<String> {
    if !valid(recording_id, VALUE_LIMIT) { return Err(Error::Invalid("Invalid saved recording ID".into())); }
    Ok(format!("recording-saved:{}", name_uuid(env, recording_id.as_bytes())?))
}

impl SavedRecordingRequest {
    fn validate(&self) -> Result<()> {
        if !valid(&self.token, TOKEN_LIMIT) || !valid(&self.recording_id, VALUE_LIMIT) || !valid(&self.identity, VALUE_LIMIT) {
            return Err(Error::Invalid("Invalid saved recording request".into()));
        }
        Ok(())
    }

    pub(crate) fn to_bundle<'j>(&self, env: &mut JNIEnv<'j>) -> Result<JObject<'j>> {
        self.validate()?;
        let bundle = env.with_local_frame_returning_local(16, |env| -> Result<JObject<'_>> {
            let bundle = env.new_object("android/os/Bundle", "()V", &[])?;
            allocated(env, &bundle)?;
            for (key, value) in [("token", &self.token), ("id", &self.recording_id), ("identity", &self.identity)] {
                let key = env.new_string(key)?;
                allocated(env, &key)?;
                let value = env.new_string(value)?;
                allocated(env, &value)?;
                env.call_method(&bundle, "putString", "(Ljava/lang/String;Ljava/lang/String;)V", &[(&key).into(), (&value).into()])?;
            }
            let key = env.new_string("storage")?;
            allocated(env, &key)?;
            env.call_method(&bundle, "putInt", "(Ljava/lang/String;I)V", &[(&key).into(), (self.storage as i32).into()])?;
            Ok(bundle)
        })?;
        promoted(env, bundle)
    }

    pub(crate) fn from_bundle(env: &mut JNIEnv<'_>, bundle: &JObject<'_>) -> Result<Option<Self>> {
        if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
        if bundle.is_null() { return Ok(None); }
        bridge::rust_frame(env, 16, |env| {
            let result = (|| -> Result<Option<Self>> {
                if !env.is_instance_of(bundle, "android/os/Bundle")? { return Ok(None); }
                let Some(token) = text(env, bundle, "token", TOKEN_LIMIT)? else { return Ok(None); };
                let Some(recording_id) = text(env, bundle, "id", VALUE_LIMIT)? else { return Ok(None); };
                let Some(identity) = text(env, bundle, "identity", VALUE_LIMIT)? else { return Ok(None); };
                let value = raw(env, bundle, "storage")?;
                if value.is_null() || !env.is_instance_of(&value, "java/lang/Integer")? { return Ok(None); }
                let code = env.call_method(value, "intValue", "()I", &[])?.i()?;
                let Some(storage) = u32::try_from(code).ok().and_then(StorageType::from_code) else { return Ok(None); };
                Ok(Some(Self { token, recording_id, storage, identity }))
            })();
            inbound(env, result)
        })
    }

    /// Call after Activity.setIntent. Removal is attempted exactly once even when
    /// getBundleExtra throws; unexpected read failure remains the primary throwable.
    pub(crate) fn consume(env: &mut JNIEnv<'_>, intent: &JObject<'_>) -> Result<Option<Self>> {
        if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
        if intent.is_null() { return Ok(None); }
        bridge::rust_frame(env, 16, |env| {
            let key = env.new_string(EXTRA)?;
            allocated(env, &key)?;
            let read = env.call_method(intent, "getBundleExtra", "(Ljava/lang/String;)Landroid/os/Bundle;", &[(&key).into()])
                .and_then(|v| v.l()).map_err(Error::from);
            let read_thrown = bridge::take_exception(env)?;
            // No diagnostics/class inspection between the failed read and cleanup.
            let removed = env.call_method(intent, "removeExtra", "(Ljava/lang/String;)V", &[(&key).into()])
                .map(|_| ()).map_err(Error::from);
            let remove_thrown = bridge::take_exception(env)?;
            let read_bad = read_thrown.as_ref().is_some_and(|e| malformed(env, e));
            let remove_bad = remove_thrown.as_ref().is_some_and(|e| malformed(env, e));
            let read = if read_thrown.is_some() && read.is_ok() { Err(jni::errors::Error::JavaException.into()) } else { read };
            let removed = if remove_thrown.is_some() && removed.is_ok() { Err(jni::errors::Error::JavaException.into()) } else { removed };
            let bundle = match read {
                Err(primary) if !read_bad => {
                    let error = match removed {
                        Err(secondary) if !remove_bad => Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) },
                        _ => primary,
                    };
                    return Err(restore(env, error, read_thrown.as_ref().map(|e| &**e)));
                },
                Ok(bundle) => Some(bundle),
                _ => None,
            };
            if let Err(error) = removed {
                if !remove_bad { return Err(restore(env, error, remove_thrown.as_ref().map(|e| &**e))); }
            }
            if read_bad || remove_bad { return Ok(None); }
            match bundle { Some(bundle) => Self::from_bundle(env, &bundle), None => Ok(None) }
        })
    }

    /// Input must be the proof-bound final Recording, not a pathname re-resolved later.
    /// The PendingIntent caller uses IMMUTABLE|UPDATE_CURRENT and request 0 (save)
    /// or 7391 (playback). Revision lives in the action, not only mutable extras.
    pub(crate) fn intent_for<'j>(platform: &Platform, env: &mut JNIEnv<'j>, recording: &Recording) -> Result<JObject<'j>> {
        if !valid(&recording.key.id, VALUE_LIMIT) || !valid(&recording.identity, VALUE_LIMIT) {
            return Err(Error::Invalid("Saved recording lacks a usable revision".into()));
        }
        let intent = env.with_local_frame_returning_local(20, |env| -> Result<JObject<'_>> {
            let mut exact = Vec::with_capacity(recording.key.id.len() + 1 + recording.identity.len());
            exact.extend_from_slice(recording.key.id.as_bytes());
            exact.push(0);
            exact.extend_from_slice(recording.identity.as_bytes());
            let action = format!("{}.action.OPEN_SAVED_RECORDING.{}", platform.package, name_uuid(env, &exact)?);
            let uuid = env.call_static_method("java/util/UUID", "randomUUID", "()Ljava/util/UUID;", &[])?.l()?;
            let token = env.call_method(uuid, "toString", "()Ljava/lang/String;", &[])?.l()?;
            let bundle = Self { token: bridge::string(env, token)?, recording_id: recording.key.id.clone(),
                storage: recording.key.storage, identity: recording.identity.clone() }.to_bundle(env)?;
            let intent = platform.intent(env, "app.smallthingz.reverb.MainActivity", Some(&action))?;
            env.call_method(&intent, "addFlags", "(I)Landroid/content/Intent;", &[0x24000000.into()])?;
            let key = env.new_string(EXTRA)?;
            allocated(env, &key)?;
            env.call_method(&intent, "putExtra", "(Ljava/lang/String;Landroid/os/Bundle;)Landroid/content/Intent;", &[(&key).into(), (&bundle).into()])?;
            Ok(intent)
        })?;
        promoted(env, intent)
    }

    /// Catalog match only, not physical proof. Retain storage, identity and route token
    /// through Library admission and the final descriptor open; do not project by ID.
    pub(crate) fn matches(&self, recording: &Recording) -> bool {
        self.validate().is_ok() && self.recording_id == recording.key.id && self.storage == recording.key.storage &&
            !blank(&recording.identity) && (self.identity == recording.identity ||
                (self.storage == StorageType::File && legacy_birth_matches(&self.identity, &recording.identity)))
    }
}

fn legacy_birth_matches(expected: &str, actual: &str) -> bool {
    let Some((prefix, old_birth)) = expected.rsplit_once(':') else { return false; };
    let Some((current, new_birth)) = actual.rsplit_once(':') else { return false; };
    prefix == current && prefix.starts_with("stat:") && prefix.split(':').count() == 5 &&
        (old_birth == "0" || new_birth == "0") && old_birth.parse::<i64>().is_ok() && new_birth.parse::<i64>().is_ok()
}
