//! Android Bundle adapter for the versioned Rust navigation/editor snapshot. Released
//! SavedStateRegistry values are imported as display state; jobs and grants are not restored.
use crate::{bridge::{self, Error, Result}, mapping, platform::Platform};
use jni::{JNIEnv, objects::{JByteArray, JIntArray, JObject, JString}};
use reverb_core::preferences::{BufferSlot, PrefValue, SettingsUiDraft, SilenceGateConfig, SilenceHistogram,
    DEFAULT_FLAC_COMPRESSION, quick_tile_amount_and_unit, quick_tile_representable_seconds};
use reverb_ui::{LegacyUi, OnboardingDraft, Snapshot, TileDraft};

const RUST: &str = "reverb.rust.snapshot";
const NATIVE_MAIN: &str = "native_main_saveable";
const NATIVE_DRAFT: &str = "native_onboarding_draft";
const NATIVE_VIEWPORT: &str = "native_onboarding_viewport";
const REGISTRY: &str = "androidx.lifecycle.BundlableSavedStateRegistry.key";
const ROOT: &str = "SaveableStateRegistry:-1";
const MAX_SNAPSHOT_BYTES: i32 = 96 * 1024;

pub fn store(env: &mut JNIEnv<'_>, bundle: &JObject<'_>, snapshot: &Snapshot) -> Result<()> {
    let payload = snapshot.encode().map_err(|e| Error::Invalid(format!("UI snapshot: {e:?}")))?;
    env.with_local_frame(8, |env| {
        let key = env.new_string(RUST)?;
        let array = env.byte_array_from_slice(&payload)?;
        env.call_method(bundle, "putByteArray", "(Ljava/lang/String;[B)V", &[(&key).into(), (&array).into()])?;
        Ok(())
    })
}
pub fn restore(env: &mut JNIEnv<'_>, bundle: &JObject<'_>) -> Result<Snapshot> {
    if bundle.is_null() { return Ok(Snapshot::default()); }
    let restored = env.with_local_frame(96, |env| {
        // Even containsKey may lazily unparcel the Bundle. Set the application loader
        // before touching either the Rust key or any released compatibility object.
        set_app_loader(env, bundle)?;
        if has(env, bundle, RUST)? {
            let decoded = (|| -> Result<Snapshot> {
                let bytes = raw(env, bundle, RUST)?;
                if bytes.is_null() || !env.is_instance_of(&bytes, "[B")? {
                    return Err(Error::Invalid("invalid Rust snapshot type".into()));
                }
                let array = JByteArray::from(bytes);
                if env.get_array_length(&array)? > MAX_SNAPSHOT_BYTES {
                    return Err(Error::Invalid("oversized Rust snapshot".into()));
                }
                Snapshot::decode(&env.convert_byte_array(&array)?)
                    .map_err(|e| Error::Invalid(format!("Rust snapshot rejected: {e:?}")))
            })();
            match decoded {
                Ok(snapshot) => return Ok(snapshot),
                Err(error) => {
                    let message = bridge::describe_failure(env, "restore saved UI", &error);
                    bridge::log(env, 5, &message);
                }
            }
        }
        let platform = Platform::get()?;
        let density = platform.with_env(|env| {
            let resources = env.call_method(platform.context.as_obj(), "getResources",
                "()Landroid/content/res/Resources;", &[])?.l()?;
            let metrics = env.call_method(resources, "getDisplayMetrics", "()Landroid/util/DisplayMetrics;", &[])?.l()?;
            Ok(env.get_field(metrics, "density", "F")?.f()?)
        }).unwrap_or(1.0);
        match legacy(env, bundle, density.max(0.01)) {
            Ok(value) => Ok(Snapshot::from_legacy(value)),
            Err(error) => {
                let detail = bridge::describe_failure(env, "restore legacy UI", &error);
                bridge::log(env, 5, &detail);
                Ok(Snapshot::default())
            }
        }
    });
    Ok(reclaimed(env, "restore saved UI Bundle", restored).unwrap_or_default())
}

/// A rejected saved field is display-state loss, not a window-creation failure. Clear
/// the Java exception before trying another independent provider group.
fn reclaimed<T>(env: &mut JNIEnv<'_>, label: &str, result: Result<T>) -> Option<T> {
    match result {
        Ok(value) => Some(value),
        Err(error) => {
            let detail = bridge::describe_failure(env, label, &error);
            bridge::log(env, 5, &detail);
            None
        }
    }
}

fn has(env: &mut JNIEnv<'_>, bundle: &JObject<'_>, key: &str) -> Result<bool> {
    if bundle.is_null() { return Ok(false); }
    let key = env.new_string(key)?;
    let result = env.call_method(bundle, "containsKey", "(Ljava/lang/String;)Z", &[(&key).into()])
        .and_then(|v| v.z()).map_err(Error::from);
    let result = reclaimed(env, "read saved UI key", result).unwrap_or(false);
    env.delete_local_ref(key)?;
    Ok(result)
}
fn raw<'a>(env: &mut JNIEnv<'a>, bundle: &JObject<'_>, key: &str) -> Result<JObject<'a>> {
    if bundle.is_null() { return Ok(JObject::null()); }
    env.with_local_frame_returning_local(8, |env| -> Result<JObject<'_>> {
        let key = env.new_string(key)?;
        let result = env.call_method(bundle, "get", "(Ljava/lang/String;)Ljava/lang/Object;", &[(&key).into()]);
        match result {
            Ok(value) => Ok(value.l()?),
            Err(error) => {
                let message = bridge::describe_failure(env, "read saved UI field", &error.into());
                bridge::log(env, 5, &message);
                Ok(JObject::null())
            }
        }
    })
}
fn bundle<'a>(env: &mut JNIEnv<'a>, b: &JObject<'_>, key: &str) -> Result<JObject<'a>> {
    let value = raw(env, b, key)?;
    if !value.is_null() && env.is_instance_of(&value, "android/os/Bundle")? {
        set_app_loader(env, &value)?;
        Ok(value)
    } else { Ok(JObject::null()) }
}
fn set_app_loader(env: &mut JNIEnv<'_>, bundle: &JObject<'_>) -> Result<()> {
    env.with_local_frame(8, |env| {
        let platform = Platform::get()?;
        let loader = env.call_method(platform.context.as_obj(), "getClassLoader", "()Ljava/lang/ClassLoader;", &[])?.l()?;
        env.call_method(bundle, "setClassLoader", "(Ljava/lang/ClassLoader;)V", &[(&loader).into()])?;
        Ok(())
    })
}
fn list<'a>(env: &mut JNIEnv<'a>, value: &JObject<'_>, count: i32) -> Result<Vec<JObject<'a>>> {
    if value.is_null() || !env.is_instance_of(value, "java/util/List")? { return Ok(Vec::new()); }
    let size = env.call_method(value, "size", "()I", &[])?.i()?;
    if size != count { return Ok(Vec::new()); }
    let mut values = Vec::with_capacity(count as usize);
    for index in 0..count {
        let slot = env.call_method(value, "get", "(I)Ljava/lang/Object;", &[index.into()])?.l()?;
        values.push(slot);
    }
    Ok(values)
}
fn primitive(env: &mut JNIEnv<'_>, value: &JObject<'_>) -> Result<PrefValue> {
    Ok(if value.is_null() { PrefValue::Null }
    else if env.is_instance_of(value, "java/lang/Integer")? { PrefValue::Int(env.call_method(value, "intValue", "()I", &[])?.i()?) }
    else if env.is_instance_of(value, "java/lang/Long")? { PrefValue::Long(env.call_method(value, "longValue", "()J", &[])?.j()?) }
    else if env.is_instance_of(value, "java/lang/Boolean")? { PrefValue::Boolean(env.call_method(value, "booleanValue", "()Z", &[])?.z()?) }
    else if env.is_instance_of(value, "java/lang/Float")? { PrefValue::Float(env.call_method(value, "floatValue", "()F", &[])?.f()?) }
    else if env.is_instance_of(value, "java/lang/String")? {
        let local = JString::from(env.new_local_ref(value)?);
        crate::preferences::decode_preference_string(env, &local)?
    } else { PrefValue::Unsupported })
}
fn primitives(env: &mut JNIEnv<'_>, value: &JObject<'_>) -> Result<Vec<PrefValue>> {
    if value.is_null() || !env.is_instance_of(value, "java/util/List")? { return Ok(Vec::new()); }
    let size = env.call_method(value, "size", "()I", &[])?.i()?;
    if !(0..=26).contains(&size) { return Ok(Vec::new()); }
    let mut owned = Vec::with_capacity(size as usize);
    for index in 0..size {
        owned.push(env.with_local_frame(8, |env| {
            let x = env.call_method(value, "get", "(I)Ljava/lang/Object;", &[index.into()])?.l()?;
            primitive(env, &x)
        })?);
    }
    Ok(owned)
}
fn field(env: &mut JNIEnv<'_>, bundle: &JObject<'_>, key: &str) -> Result<PrefValue> {
    let result = env.with_local_frame(10, |env| {
        let x = raw(env, bundle, key)?;
        primitive(env, &x)
    });
    Ok(reclaimed(env, "decode saved UI field", result).unwrap_or(PrefValue::Unsupported))
}
fn value_at(env: &mut JNIEnv<'_>, vals: &[JObject<'_>], index: usize) -> Result<PrefValue> {
    vals.get(index).map_or(Ok(PrefValue::Null), |v| primitive(env, v))
}
fn boolean(value: PrefValue) -> Option<bool> { if let PrefValue::Boolean(v) = value { Some(v) } else { None } }
fn integer(value: PrefValue) -> Option<i32> { if let PrefValue::Int(v) = value { Some(v) } else { None } }
fn string(value: PrefValue) -> Option<String> { if let PrefValue::String(v) = value { Some(v) } else { None } }
fn array<const N: usize>(env: &mut JNIEnv<'_>, b: &JObject<'_>, key: &str) -> Result<Option<[i32; N]>> {
    let a = raw(env, b, key)?;
    if a.is_null() || !env.is_instance_of(&a, "[I")? { return Ok(None); }
    let a = JIntArray::from(a);
    if env.get_array_length(&a)? != N as i32 { return Ok(None); }
    let mut buf = [0; N];
    env.get_int_array_region(&a, 0, &mut buf)?;
    Ok(Some(buf))
}
fn scroll(offset: i32, density: f32) -> f32 { offset.max(0) as f32 / density }
fn list_scroll([index, offset]: [i32; 2], density: f32) -> f32 {
    // Rust scenes use dp offsets, not virtualized row indices. The residual is only a
    // meaningful absolute offset while the released list is still on its first row.
    if index == 0 { scroll(offset, density) } else { 0.0 }
}
fn take_settings(legacy: &mut LegacyUi, values: Vec<PrefValue>) {
    if let Some((draft, auto)) = SettingsUiDraft::restore_values(&values) {
        if let Ok(draft) = mapping::ui_settings_draft(draft) {
            legacy.settings = Some(draft);
            legacy.settings_auto_start_untouched = auto.is_none();
        }
    }
}
fn tile(values: Vec<PrefValue>) -> Option<TileDraft> {
    let [PrefValue::Int(1), PrefValue::Int(buffer), PrefValue::Int(seconds), PrefValue::String(target)] = values.as_slice()
        else { return None; };
    if !target.is_empty() || *seconds != quick_tile_representable_seconds(*seconds) { return None; }
    let (amount, unit) = quick_tile_amount_and_unit(*seconds)?;
    Some(TileDraft { buffer: mapping::ui_buffer(BufferSlot::from_code(*buffer)?), amount: amount.to_string(), unit: mapping::ui_unit(unit) })
}

fn native_main(env: &mut JNIEnv<'_>, main: &JObject<'_>, density: f32, old: &mut LegacyUi) -> Result<()> {
    old.show_settings = boolean(field(env, main, "settings")?).unwrap_or(false);
    old.show_library = boolean(field(env, main, "library")?).unwrap_or(false);
    old.show_incidents = boolean(field(env, main, "incidents")?).unwrap_or(false);
    old.about = boolean(field(env, main, "about")?).unwrap_or(false);
    old.buffer_code = integer(field(env, main, "capture_buffer")?);
    old.settings_buffer_code = integer(field(env, main, "buffer_target")?).unwrap_or(-1);
    let draft = raw(env, main, "settings_draft")?;
    take_settings(old, primitives(env, &draft)?);
    let editor = raw(env, main, "tile_editor")?;
    old.tile = tile(primitives(env, &editor)?);
    old.settings_scroll = array(env, main, "settings_position")?.map_or(0.0, |p| list_scroll(p, density));
    old.incidents_scroll = array(env, main, "incidents_position")?.map_or(0.0, |p| list_scroll(p, density));
    let library = bundle(env, main, "library_position")?;
    old.library_scroll = if let Some(position) = array(env, &library, "list")? { list_scroll(position, density) }
        else { scroll(integer(field(env, &library, "empty")?).unwrap_or(0), density) };
    old.about_scroll = scroll(integer(field(env, main, "about_scroll")?).unwrap_or(0), density);
    Ok(())
}
fn native_onboarding(env: &mut JNIEnv<'_>, b: &JObject<'_>, old: &mut LegacyUi) -> Result<()> {
    let one = boolean(field(env, b, "one_shot")?);
    let looping = boolean(field(env, b, "looping")?);
    let selected_compression = boolean(field(env, b, "compression")?);
    let selected_silence = boolean(field(env, b, "silence")?);
    old.onboarding_partial.one_shot = one;
    old.onboarding_partial.looping = looping;
    old.onboarding_partial.compression = selected_compression;
    old.onboarding_partial.skip_silence = selected_silence;
    if integer(field(env, b, "audio_editor_version")?) != Some(1) { return Ok(()); }
    // A partially restored old editor must join fresh durable audio, not a made-up baseline.
    let Some((one_shot, looping)) = one.zip(looping) else { return Ok(()); };
    let Some((original_output, original_skip)) = boolean(field(env, b, "original_compression")?)
        .zip(boolean(field(env, b, "original_silence")?)) else { return Ok(()); };
    let Some((output, skip)) = selected_compression.zip(selected_silence) else { return Ok(()); };
    let editor = |env: &mut JNIEnv<'_>, compression, skip, level: &str, curve: &str, histogram: &str| {
        let level = integer(field(env, b, level)?).filter(|n| (0..=8).contains(n)).unwrap_or(DEFAULT_FLAC_COMPRESSION);
        let raw = string(field(env, b, curve)?);
        let Some(mut curve) = raw.as_deref().and_then(|s| SilenceGateConfig::decode(Some(s)).ok()) else { return Ok::<_, Error>(None); };
        curve.enabled = skip;
        let raw = string(field(env, b, histogram)?);
        let histogram = SilenceHistogram::decode(raw.as_deref());
        Ok(Some(mapping::ui_audio(if compression { reverb_core::preferences::ExportFormat::Flac }
            else { reverb_core::preferences::ExportFormat::Wav }, level, &curve, histogram.as_ref())))
    };
    if let (Some(original_audio), Some(audio)) = (editor(env, original_output, original_skip, "original_level", "original_curve", "original_histogram")?,
        editor(env, output, skip, "level", "curve", "histogram")?) {
        old.onboarding_draft = Some(OnboardingDraft { enabled: [one_shot, looping], original_audio, audio });
        old.onboarding_partial = Default::default();
    }
    Ok(())
}
fn group<'a>(env: &mut JNIEnv<'a>, owner: &JObject<'_>, key: &str, count: i32) -> Result<Vec<JObject<'a>>> {
    let value = match raw(env, owner, key) {
        Ok(value) => value,
        Err(error) => {
            // Android can still restore other list groups when one old Parcelable class
            // no longer exists (e.g. Compose wrapper or the JVM BufferSlot enum).
            let message = bridge::describe_failure(env, "restore released UI group", &error);
            bridge::log(env, 5, &message);
            return Ok(Vec::new());
        }
    };
    let result = list(env, &value, count);
    Ok(reclaimed(env, "decode released UI group", result).unwrap_or_default())
}
const LEGACY_STATE: &str = "androidx.compose.runtime.ParcelableSnapshotMutableState";
const LEGACY_INT_STATE: &str = "androidx.compose.runtime.ParcelableSnapshotMutableIntState";
fn class_name(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<String> {
    let class = env.call_method(object, "getClass", "()Ljava/lang/Class;", &[])?.l()?;
    let name = env.call_method(class, "getName", "()Ljava/lang/String;", &[])?.l()?;
    bridge::string(env, name)
}
fn released_primitive(env: &mut JNIEnv<'_>, values: &[JObject<'_>], at: usize) -> Result<PrefValue> {
    let Some(value) = values.get(at).filter(|v| !v.is_null()) else { return Ok(PrefValue::Null); };
    let result = env.with_local_frame(16, |env| {
        match class_name(env, value)?.as_str() {
            LEGACY_INT_STATE => Ok(PrefValue::Int(env.call_method(value, "getSavedValue", "()I", &[])?.i()?)),
            LEGACY_STATE => {
                let inner = env.call_method(value, "getSavedValue", "()Ljava/lang/Object;", &[])?.l()?;
                primitive(env, &inner)
            }
            _ => Ok(PrefValue::Unsupported),
        }
    });
    Ok(reclaimed(env, "decode released state value", result).unwrap_or(PrefValue::Unsupported))
}
fn slot_value(env: &mut JNIEnv<'_>, v: &JObject<'_>) -> Result<Option<i32>> {
    if v.is_null() { return Ok(None); }
    // Exact released JVM enum, never an ordinal from another class.
    if class_name(env, v)? != LEGACY_STATE { return Ok(None); }
    let value = env.call_method(v, "getSavedValue", "()Ljava/lang/Object;", &[])?.l()?;
    if value.is_null() || class_name(env, &value)? != "app.smallthingz.reverb.ReverbService$BufferSlot" { return Ok(None); }
    let name = env.call_method(value, "name", "()Ljava/lang/String;", &[])?.l()?;
    Ok(BufferSlot::from_legacy(&bridge::string(env, name)?).map(BufferSlot::code))
}
fn released_main(env: &mut JNIEnv<'_>, registry: &JObject<'_>, root: &JObject<'_>, density: f32, old: &mut LegacyUi) -> Result<()> {
    env.with_local_frame(80, |env| {
        let nav = group(env, root, "12yje4gxvitua", 5)?;
        old.show_settings = boolean(released_primitive(env, &nav, 0)?).unwrap_or(false);
        old.settings_buffer_code = integer(released_primitive(env, &nav, 1)?).unwrap_or(-1);
        old.about = boolean(released_primitive(env, &nav, 2)?).unwrap_or(false);
        old.show_incidents = boolean(released_primitive(env, &nav, 3)?).unwrap_or(false);
        old.show_library = boolean(released_primitive(env, &nav, 4)?).unwrap_or(false);
        let settings = group(env, root, "-eyaoidljb495", 5)?;
        let position = |env: &mut JNIEnv<'_>, value: Option<&JObject<'_>>| -> Result<Option<[i32; 2]>> {
            let Some(v) = value else { return Ok(None); };
            let raw = list(env, v, 2)?;
            Ok(integer(value_at(env, &raw, 0)?).zip(integer(value_at(env, &raw, 1)?)).map(|(a, b)| [a, b]))
        };
        old.settings_scroll = position(env, settings.first())?.map_or(0.0, |p| list_scroll(p, density));
        if let Some(v) = settings.get(2) { old.tile = tile(primitives(env, v)?); }
        if let Some(v) = settings.get(3) { take_settings(old, primitives(env, v)?); }
        let capture = group(env, root, "-x054okhhwefm", 1)?;
        if let Some(v) = capture.first() {
            let result = slot_value(env, v);
            old.buffer_code = reclaimed(env, "decode released buffer", result).flatten();
        }
        let incidents = group(env, root, "-h1ef73a0fn2b", 1)?;
        old.incidents_scroll = position(env, incidents.first())?.map_or(0.0, |p| list_scroll(p, density));
        let library = group(env, root, "9bedv091amy9", 1)?;
        old.library_scroll = if let Some(p) = position(env, library.first())? { list_scroll(p, density) }
        else {
            let empty = group(env, root, "-jqtks9ihe1uc", 1)?;
            scroll(integer(value_at(env, &empty, 0)?).unwrap_or(0), density)
        };
        let about = group(env, root, "-eyaka9qcu04x", 1)?;
        if let Some(uuid) = about.first().filter(|v| !v.is_null()) {
            if env.is_instance_of(uuid, "java/util/UUID")? {
                let text = env.call_method(uuid, "toString", "()Ljava/lang/String;", &[])?.l()?;
                let uuid = bridge::string(env, text)?;
                let dialog = bundle(env, registry, &format!("SaveableStateRegistry:Dialog:{uuid}"))?;
                let vals = group(env, &dialog, "-10hrid7x1ppih", 1)?;
                old.about_scroll = scroll(integer(value_at(env, &vals, 0)?).unwrap_or(0), density);
            }
        }
        Ok(())
    })
}
fn legacy(env: &mut JNIEnv<'_>, state: &JObject<'_>, density: f32) -> Result<LegacyUi> {
    let mut old = LegacyUi { settings_buffer_code: -1, ..LegacyUi::default() };
    set_app_loader(env, state)?;
    let registry = bundle(env, state, REGISTRY)?;
    let root = bundle(env, &registry, ROOT)?;
    if has(env, state, NATIVE_MAIN)? {
        let main = bundle(env, state, NATIVE_MAIN)?;
        native_main(env, &main, density, &mut old)?;
    } else { released_main(env, &registry, &root, density, &mut old)?; }
    let native_draft_present = has(env, state, NATIVE_DRAFT)?;
    let native_viewport_present = has(env, state, NATIVE_VIEWPORT)?;
    if native_draft_present {
        let draft = bundle(env, state, NATIVE_DRAFT)?;
        old.onboarding |= !draft.is_null();
        native_onboarding(env, &draft, &mut old)?;
    }
    if native_viewport_present {
        let viewport = bundle(env, state, NATIVE_VIEWPORT)?;
        old.onboarding |= !viewport.is_null();
        old.onboarding_page = integer(field(env, &viewport, "page")?).filter(|n| (0..=2).contains(n)).unwrap_or(0) as u8;
        if let Some(vertical) = array::<3>(env, &viewport, "vertical")? { old.onboarding_scroll = vertical.map(|n| scroll(n, density)); }
    }
    if !native_draft_present || !native_viewport_present {
        let onboarding = group(env, &root, "1gsfs1w2f79p1", 7)?;
        if !native_draft_present {
            old.onboarding_partial.one_shot = boolean(released_primitive(env, &onboarding, 1)?);
            old.onboarding_partial.looping = boolean(released_primitive(env, &onboarding, 2)?);
            old.onboarding_partial.compression = boolean(released_primitive(env, &onboarding, 5)?);
            old.onboarding_partial.skip_silence = boolean(released_primitive(env, &onboarding, 6)?);
            old.onboarding |= [old.onboarding_partial.one_shot, old.onboarding_partial.looping,
                old.onboarding_partial.compression, old.onboarding_partial.skip_silence].iter().any(Option::is_some);
        }
        if !native_viewport_present {
            if let Some(v) = onboarding.first() {
                let page = list(env, v, 3)?;
                let offset_ok = matches!(value_at(env, &page, 1)?, PrefValue::Float(n) if (-0.5..=0.5).contains(&n));
                if let Some(n) = integer(value_at(env, &page, 0)?).filter(|n| (0..=2).contains(n) && offset_ok) {
                    if integer(value_at(env, &page, 2)?).is_some() { old.onboarding_page = n as u8; old.onboarding = true; }
                }
            }
            let vertical = group(env, &root, "eyp6nl39l1ig", 3)?;
            for (index, position) in old.onboarding_scroll.iter_mut().enumerate() {
                *position = scroll(integer(value_at(env, &vertical, index)?).unwrap_or(0), density);
            }
        }
    }
    Ok(old)
}
