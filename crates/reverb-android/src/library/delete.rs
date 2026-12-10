//! Pure Undo deadline matching and Android permission transport. The Library actor
//! owns target snapshots, operation permits, prompt results and physical deletion.
use crate::{bridge::{self, Error, Result}, documents::{self, Cell, Documents}, platform::Platform};
use jni::{objects::{GlobalRef, JObject}, JNIEnv};
use reverb_core::storage::{storage_key, Recording, StorageType};
use std::{collections::HashSet, time::{Duration, Instant}};

pub(super) const WRITE_REQUEST_LIMIT: usize = 2_000;

pub(super) struct Undo<T> {
    pub id: u64,
    pub window: i64,
    pub deadline: Option<Instant>,
    pub targets: Vec<T>,
}

impl<T> Undo<T> {
    pub(super) fn matches(&self, id: u64, window: i64) -> bool {
        self.id == id && self.window == window
    }

    pub(super) fn arm(&mut self, now: Instant, delay: Duration) -> Option<Instant> {
        self.deadline = now.checked_add(delay);
        self.deadline
    }

    pub(super) fn suspend(&mut self) -> Option<Instant> { self.deadline.take() }

    /// A queued wake carries its exact deadline; a suspended or rearmed window
    /// cannot be committed by the timer admitted for an earlier deadline.
    pub(super) fn expires(&self, id: u64, window: i64, deadline: Instant, now: Instant) -> bool {
        self.matches(id, window) && self.deadline == Some(deadline) && now >= deadline
    }
}

fn resolver<'j>(env: &mut JNIEnv<'j>, platform: &Platform) -> Result<JObject<'j>> {
    let resolver = env.call_method(platform.context.as_obj(), "getContentResolver",
        "()Landroid/content/ContentResolver;", &[])?.l()?;
    if resolver.is_null() { return Err(Error::Unavailable("MediaStore resolver unavailable".into())); }
    Ok(resolver)
}

fn validate_media_target(row: &Recording) -> Result<()> {
    if row.key.storage != StorageType::MediaStore || row.identity.trim().is_empty()
        || storage_key(StorageType::MediaStore, row.key.id.clone())? != row.key
    {
        return Err(Error::Invalid("Consent requires an exact MediaStore recording".into()));
    }
    Ok(())
}

/// Grant write access only. createDeleteRequest would let Android delete the
/// URI's current object before the worker can revalidate the selected bytes.
pub(super) fn write_request(platform: &Platform, targets: &[Recording]) -> Result<GlobalRef> {
    if platform.sdk < 30 { return Err(Error::Unavailable("MediaStore write request requires Android 11".into())); }
    if targets.is_empty() || targets.len() > WRITE_REQUEST_LIMIT {
        return Err(Error::Invalid("Invalid MediaStore write request size".into()));
    }
    let mut seen = HashSet::with_capacity(targets.len());
    for target in targets {
        validate_media_target(target)?;
        if !seen.insert(target.key.id.as_str()) {
            return Err(Error::Invalid("Duplicate MediaStore consent target".into()));
        }
    }
    platform.with_env(|env| {
        let resolver = resolver(env, platform)?;
        let uris = env.new_object("java/util/ArrayList", "(I)V", &[(targets.len() as i32).into()])?;
        for target in targets {
            env.with_local_frame(8, |env| -> Result<()> {
                let uri = Documents::uri(env, &target.key.id)?;
                if uri.is_null() || !env.call_method(&uris, "add", "(Ljava/lang/Object;)Z", &[(&uri).into()])?.z()? {
                    return Err(Error::Unavailable("Unable to add exact MediaStore consent target".into()));
                }
                Ok(())
            })?;
        }
        let pending = env.call_static_method("android/provider/MediaStore", "createWriteRequest",
            "(Landroid/content/ContentResolver;Ljava/util/Collection;)Landroid/app/PendingIntent;",
            &[(&resolver).into(), (&uris).into()])?.l()?;
        if pending.is_null() { return Err(Error::Unavailable("MediaStore returned no consent request".into())); }
        let pending = env.new_global_ref(pending)?;
        if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
        if pending.as_obj().is_null() { return Err(Error::Unavailable("Cannot retain MediaStore consent request".into())); }
        Ok(pending)
    })
}

/// Also accepts the exact API 29 RecoverableSecurityException PendingIntent supplied
/// by the actor. The caller must claim the request code before launching.
pub(super) fn launch(env: &mut JNIEnv<'_>, activity: &JObject<'_>, request: i32, pending: &GlobalRef) -> Result<()> {
    if request < 0 || activity.is_null() || pending.as_obj().is_null() {
        return Err(Error::Invalid("Invalid recording consent launch".into()));
    }
    if env.exception_check()? {
        let error = Error::from(jni::errors::Error::JavaException);
        return Err(Error::Unavailable(bridge::describe_failure(env, "Before recording consent launch", &error)));
    }
    let result = env.with_local_frame(8, |env| -> Result<()> {
        if env.call_method(activity, "isFinishing", "()Z", &[])?.z()?
            || env.call_method(activity, "isDestroyed", "()Z", &[])?.z()?
        {
            return Err(Error::Unavailable("Recording consent host retired".into()));
        }
        let sender = env.call_method(pending.as_obj(), "getIntentSender", "()Landroid/content/IntentSender;", &[])?.l()?;
        if sender.is_null() { return Err(Error::Unavailable("Recording consent sender unavailable".into())); }
        let fill_in = JObject::null();
        env.call_method(activity, "startIntentSenderForResult",
            "(Landroid/content/IntentSender;ILandroid/content/Intent;III)V",
            &[(&sender).into(), request.into(), (&fill_in).into(), 0i32.into(), 0i32.into(), 0i32.into()])?;
        Ok(())
    });
    result.map_err(|error| {
        if env.exception_check().unwrap_or(false) {
            Error::Unavailable(bridge::describe_failure(env, "Launch recording consent", &error))
        } else { error }
    })
}

fn granted(status: i32) -> Result<bool> {
    match status {
        0 => Ok(true),
        -1 => Ok(false),
        _ => Err(Error::Unavailable("Indeterminate MediaStore permission status".into())),
    }
}

/// Advisory only: false keeps ordinary Undo, not permission to mutate. A missing
/// or ambiguous ownership row must not send an unproven selection to system UI.
pub(super) fn needs_consent(platform: &Platform, target: &Recording) -> Result<bool> {
    if platform.sdk < 30 || target.key.storage != StorageType::MediaStore { return Ok(false); }
    validate_media_target(target)?;
    platform.with_env(|env| {
        let context = platform.context.as_obj();
        if env.call_static_method("android/os/Environment", "isExternalStorageManager", "()Z", &[])?.z()?
            || (platform.sdk >= 31 && env.call_static_method("android/provider/MediaStore", "canManageMedia",
                "(Landroid/content/Context;)Z", &[context.into()])?.z()?)
        {
            return Ok(false);
        }
        let uri = Documents::uri(env, &target.key.id)?;
        if uri.is_null() { return Err(Error::Unavailable("MediaStore URI unavailable".into())); }
        let pid = env.call_static_method("android/os/Process", "myPid", "()I", &[])?.i()?;
        let uid = env.call_static_method("android/os/Process", "myUid", "()I", &[])?.i()?;
        let args = [(&uri).into(), pid.into(), uid.into(), 2i32.into()]; // FLAG_GRANT_WRITE_URI_PERMISSION
        let permission = "(Landroid/net/Uri;III)I";
        if granted(env.call_method(context, "checkUriPermission", permission, &args)?.i()?)?
            || (platform.sdk >= 35 && granted(env.call_method(context, "checkContentUriPermissionFull", permission, &args)?.i()?)?)
        {
            return Ok(false);
        }
        let resolver = resolver(env, platform)?;
        let column = "owner_package_name";
        let columns = documents::strings(env, &[column.to_owned()])?;
        let null = JObject::null();
        let cursor = env.call_method(&resolver, "query",
            "(Landroid/net/Uri;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;",
            &[(&uri).into(), (&columns).into(), (&null).into(), (&null).into(), (&null).into()])?.l()?;
        let table = documents::read_cursor(env, cursor, 1)?;
        let ([name], [row]) = (table.columns.as_slice(), table.rows.as_slice()) else {
            return Err(Error::Unavailable("MediaStore consent target missing or ambiguous".into()));
        };
        if name != column { return Err(Error::Unavailable("MediaStore ownership column unavailable".into())); }
        let owner = match row.as_slice() {
            [Cell::Text(owner)] => owner.as_str(),
            [Cell::Null] => "",
            _ => return Err(Error::Unavailable("Indeterminate MediaStore owner".into())),
        };
        // Before API 35 explicit-grant denial alone cannot rule out implicit access.
        Ok(owner != platform.package.as_str() && (platform.sdk >= 35 || !owner.trim().is_empty()))
    })
}
