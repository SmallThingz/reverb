//! Raw, type-preserving Android preference adapter; transaction policy lives in Rust core.
use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::{JNIEnv, objects::{GlobalRef, JObject, JString, JValue}};
use reverb_core::preferences::{PrefKey, PrefValue, PreferenceMap, PreferenceChanges, PreferenceBackend};
use std::{collections::BTreeSet, io, sync::Arc};

// Match core's durable journal contract and Android String.length() units.
const MAX_JOURNAL_ENTRIES: i32 = 2048;
const MAX_JOURNAL_ENTRY_UNITS: i32 = 16 * 1024;
const MAX_JOURNAL_TOTAL_UNITS: i32 = 2 * 1024 * 1024;

fn preference_io_error(error: Error) -> io::Error {
    match error {
        Error::Io(error) => error,
        error => io::Error::other(error),
    }
}

fn string_length(env: &mut JNIEnv<'_>, text: &JString<'_>) -> Result<i32> {
    Ok(env.call_method(text, "length", "()I", &[])?.i()?)
}

enum PreferenceText { Unicode(String), Raw(Vec<u16>) }
fn decode_text(env: &mut JNIEnv<'_>, text: &JString<'_>, length: i32) -> Result<PreferenceText> {
    let count = usize::try_from(length).map_err(|_| Error::Invalid("negative Java String length".into()))?;
    let mut units = Vec::new();
    units.try_reserve_exact(count).map_err(io::Error::other)?;
    units.resize(count, 0);
    if length != 0 {
        let raw = env.get_raw();
        let get = unsafe { (**raw).GetStringRegion }
            .ok_or_else(|| Error::Unavailable("JNI GetStringRegion unavailable".into()))?;
        // The String local is live, length was read from it, and the output has length jchars.
        unsafe { get(raw, text.as_raw(), 0, length, units.as_mut_ptr()); }
        if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    }
    Ok(match String::from_utf16(&units) {
        Ok(text) => PreferenceText::Unicode(text),
        Err(_) => PreferenceText::Raw(units),
    })
}

/// Decode a Java String without lossy surrogate replacement (also usable by Bundle reads).
pub(crate) fn decode_preference_string(env: &mut JNIEnv<'_>, text: &JString<'_>) -> Result<PrefValue> {
    if text.is_null() || !env.is_instance_of(text, "java/lang/String")? {
        return Err(Error::Invalid("expected Java String preference".into()));
    }
    decode_validated_string(env, text)
}

fn decode_validated_string(env: &mut JNIEnv<'_>, text: &JString<'_>) -> Result<PrefValue> {
    let length = string_length(env, text)?;
    Ok(match decode_text(env, text, length)? {
        PreferenceText::Unicode(text) => PrefValue::String(text),
        PreferenceText::Raw(units) => PrefValue::Utf16String(units),
    })
}

fn new_utf16_string<'a>(env: &mut JNIEnv<'a>, units: &[u16]) -> Result<JObject<'a>> {
    let length = i32::try_from(units.len()).map_err(|_| Error::Invalid("Java String length overflow".into()))?;
    let raw = env.get_raw();
    let new = unsafe { (**raw).NewString }.ok_or_else(|| Error::Unavailable("JNI NewString unavailable".into()))?;
    // NewString copies the exact jchars, including unpaired surrogates, into a new local.
    let text = unsafe { new(raw, units.as_ptr(), length) };
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if text.is_null() { return Err(Error::Unavailable("cannot create Java String".into())); }
    Ok(unsafe { JObject::from_raw(text) })
}

fn put_string_set<'a, T>(env: &mut JNIEnv<'a>, editor: &JObject<'_>, key: &JObject<'_>,
    values: &BTreeSet<T>, make: impl Fn(&mut JNIEnv<'a>, &T) -> Result<JObject<'a>>) -> Result<()> {
    let set = env.new_object("java/util/HashSet", "()V", &[])?;
    for text in values {
        let value = make(env, text)?;
        env.call_method(&set, "add", "(Ljava/lang/Object;)Z", &[(&value).into()])?;
        env.delete_local_ref(value)?;
    }
    env.call_method(editor, "putStringSet", "(Ljava/lang/String;Ljava/util/Set;)Landroid/content/SharedPreferences$Editor;", &[key.into(), (&set).into()])?;
    Ok(())
}

pub struct AndroidPreferences { platform: Arc<Platform>, object: GlobalRef }
impl AndroidPreferences {
    pub fn open(platform: Arc<Platform>, env: &mut JNIEnv<'_>) -> Result<Self> {
        let object = bridge::rust_frame(env, 16, |env| -> Result<GlobalRef> {
            let name = env.new_string(&platform.package)?;
            let prefs = env.call_method(platform.context.as_obj(), "getSharedPreferences",
                "(Ljava/lang/String;I)Landroid/content/SharedPreferences;", &[(&name).into(), 0.into()])?.l()?;
            if prefs.is_null() { return Err(Error::Unavailable("no SharedPreferences instance".into())); }
            let object = env.new_global_ref(prefs)?;
            // JNI 0.21 does not check NewGlobalRef's null/OOME result.
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            if object.as_obj().is_null() { return Err(Error::Unavailable("cannot retain SharedPreferences".into())); }
            Ok(object)
        })?;
        Ok(Self { platform, object })
    }
    fn value(env: &mut JNIEnv<'_>, key: PrefKey, value: JObject<'_>) -> Result<PrefValue> {
        if value.is_null() { return Ok(PrefValue::Null); }
        Ok(if env.is_instance_of(&value, "java/lang/String")? {
            decode_validated_string(env, &JString::from(value))?
        } else if env.is_instance_of(&value, "java/lang/Boolean")? {
            PrefValue::Boolean(env.call_method(&value, "booleanValue", "()Z", &[])?.z()?)
        } else if env.is_instance_of(&value, "java/lang/Integer")? {
            PrefValue::Int(env.call_method(&value, "intValue", "()I", &[])?.i()?)
        } else if env.is_instance_of(&value, "java/lang/Long")? {
            PrefValue::Long(env.call_method(&value, "longValue", "()J", &[])?.j()?)
        } else if env.is_instance_of(&value, "java/lang/Float")? {
            PrefValue::Float(env.call_method(&value, "floatValue", "()F", &[])?.f()?)
        } else if env.is_instance_of(&value, "java/util/Set")? {
            // Other keys may contain a wrong-typed but restorable set. Do not apply journal limits to them.
            let journal_size = if matches!(key, PrefKey::PENDING_RECORDING_DELETIONS |
                PrefKey::PENDING_OUTPUT_CLEANUP | PrefKey::VERIFIED_EXPORT_STAGING | PrefKey::FILE_COPY_PUBLICATIONS) {
                let size = env.call_method(&value, "size", "()I", &[])?.i()?;
                if !(0..=MAX_JOURNAL_ENTRIES).contains(&size) { return Ok(PrefValue::Unsupported); }
                Some(size as usize)
            } else { None };
            let iterator = env.call_method(&value, "iterator", "()Ljava/util/Iterator;", &[])?.l()?;
            let mut set = BTreeSet::new();
            let mut raw_set: Option<BTreeSet<Vec<u16>>> = None;
            let mut total_units = 0;
            while env.call_method(&iterator, "hasNext", "()Z", &[])?.z()? {
                let seen = raw_set.as_ref().map_or(set.len(), BTreeSet::len);
                if journal_size.is_some_and(|size| seen >= size) { return Ok(PrefValue::Unsupported); }
                let value = bridge::rust_frame(env, 16, |env| -> Result<Option<PreferenceText>> {
                    let value = env.call_method(&iterator, "next", "()Ljava/lang/Object;", &[])?.l()?;
                    if value.is_null() || !env.is_instance_of(&value, "java/lang/String")? { return Ok(None); }
                    let value = JString::from(value);
                    let units = string_length(env, &value)?;
                    if journal_size.is_some() {
                        if !(0..=MAX_JOURNAL_ENTRY_UNITS).contains(&units) ||
                            units > MAX_JOURNAL_TOTAL_UNITS - total_units { return Ok(None); }
                        total_units += units;
                    }
                    decode_text(env, &value, units).map(Some)
                })?;
                // Never salvage a malformed set as a smaller, apparently valid journal.
                let Some(value) = value else { return Ok(PrefValue::Unsupported); };
                let inserted = match value {
                    PreferenceText::Unicode(text) => match raw_set.as_mut() {
                        Some(raw) => raw.insert(text.encode_utf16().collect()),
                        None => set.insert(text),
                    },
                    PreferenceText::Raw(units) => raw_set.get_or_insert_with(|| {
                        std::mem::take(&mut set).into_iter().map(|text| text.encode_utf16().collect()).collect()
                    }).insert(units),
                };
                if !inserted && journal_size.is_some() { return Ok(PrefValue::Unsupported); }
            }
            let seen = raw_set.as_ref().map_or(set.len(), BTreeSet::len);
            if journal_size.is_some_and(|size| seen != size) { return Ok(PrefValue::Unsupported); }
            raw_set.map_or_else(|| PrefValue::StringSet(set), PrefValue::Utf16StringSet)
        } else { PrefValue::Unsupported })
    }

    fn edit(&self, env: &mut JNIEnv<'_>, changes: &PreferenceChanges, durable: bool) -> Result<bool> {
        let editor = env.call_method(self.object.as_obj(), "edit", "()Landroid/content/SharedPreferences$Editor;", &[])?.l()?;
        for (key, value) in changes {
            bridge::rust_frame(env, 32, |env| -> Result<()> {
                let key = env.new_string(key.as_str())?;
                let signature = match value {
                    None => { env.call_method(&editor, "remove", "(Ljava/lang/String;)Landroid/content/SharedPreferences$Editor;", &[(&key).into()])?; return Ok(()); }
                    Some(PrefValue::Boolean(v)) => ("putBoolean", "(Ljava/lang/String;Z)Landroid/content/SharedPreferences$Editor;", JValue::Bool(u8::from(*v))),
                    Some(PrefValue::Int(v)) => ("putInt", "(Ljava/lang/String;I)Landroid/content/SharedPreferences$Editor;", JValue::Int(*v)),
                    Some(PrefValue::Long(v)) => ("putLong", "(Ljava/lang/String;J)Landroid/content/SharedPreferences$Editor;", JValue::Long(*v)),
                    Some(PrefValue::Float(v)) => ("putFloat", "(Ljava/lang/String;F)Landroid/content/SharedPreferences$Editor;", JValue::Float(*v)),
                    Some(PrefValue::String(v)) => {
                        let value = env.new_string(v)?;
                        env.call_method(&editor, "putString", "(Ljava/lang/String;Ljava/lang/String;)Landroid/content/SharedPreferences$Editor;", &[(&key).into(), (&value).into()])?;
                        return Ok(());
                    }
                    Some(PrefValue::Utf16String(units)) => {
                        let value = new_utf16_string(env, units)?;
                        env.call_method(&editor, "putString", "(Ljava/lang/String;Ljava/lang/String;)Landroid/content/SharedPreferences$Editor;", &[(&key).into(), (&value).into()])?;
                        return Ok(());
                    }
                    Some(PrefValue::StringSet(values)) => {
                        return put_string_set(env, &editor, &key, values, |env, text| Ok(env.new_string(text)?.into()));
                    }
                    Some(PrefValue::Utf16StringSet(values)) => {
                        return put_string_set(env, &editor, &key, values, |env, units| new_utf16_string(env, units));
                    }
                    Some(PrefValue::Null | PrefValue::Unsupported) => return Err(Error::Invalid("unrepresentable preference value".into())),
                };
                env.call_method(&editor, signature.0, signature.1, &[(&key).into(), signature.2])?;
                Ok(())
            })?;
        }
        if durable { Ok(env.call_method(editor, "commit", "()Z", &[])?.z()?) }
        else { env.call_method(editor, "apply", "()V", &[])?; Ok(true) }
    }
}
impl PreferenceBackend for AndroidPreferences {
    fn snapshot(&self) -> io::Result<PreferenceMap> {
        self.platform.with_env(|env| {
            let all = env.call_method(self.object.as_obj(), "getAll", "()Ljava/util/Map;", &[])?.l()?;
            let mut map = PreferenceMap::new();
            for &key in PrefKey::ALL {
                let value = bridge::rust_frame(env, 64, |env| -> Result<Option<PrefValue>> {
                    let name = env.new_string(key.as_str())?;
                    if !env.call_method(&all, "containsKey", "(Ljava/lang/Object;)Z", &[(&name).into()])?.z()? { return Ok(None); }
                    let value = env.call_method(&all, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", &[(&name).into()])?.l()?;
                    Self::value(env, key, value).map(Some)
                })?;
                if let Some(value) = value { map.insert(key, value); }
            }
            Ok(map)
        }).map_err(preference_io_error)
    }
    fn commit(&self, changes: &PreferenceChanges) -> io::Result<bool> {
        self.platform.with_env(|env| self.edit(env, changes, true)).map_err(preference_io_error)
    }
    fn apply(&self, changes: &PreferenceChanges) -> io::Result<()> {
        self.platform.with_env(|env| self.edit(env, changes, false).map(|_| ())).map_err(preference_io_error)
    }
}
