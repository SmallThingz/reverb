//! Localize catalog metadata off the UI thread. Display text never becomes action authority.
use super::{recording_id, OutputConfig};
use crate::{bridge::{self, Error, Result}, localized_resources::Resources, platform::Platform};
use jni::{objects::{JObject, JValue}, JNIEnv};
use reverb_core::storage::{Destination, Recording, StorageType};
use reverb_ui as ui;
use std::{fs, io, path::{Path, PathBuf}, time::Duration};

pub(super) struct Roots { pub private: PathBuf, pub shared: PathBuf, pub scoped: bool }
impl Roots {
    pub fn load(platform: &Platform) -> Result<Self> {
        let roots = crate::content_provider::managed_file_roots()?;
        Ok(Self { private: roots.private, shared: roots.shared, scoped: platform.sdk >= 29 })
    }

    pub fn managed(&self) -> Vec<PathBuf> { vec![self.private.clone(), self.shared.clone()] }

    pub fn default(&self) -> io::Result<Destination> {
        if self.scoped { Ok(Destination::media_store()) } else { Destination::file(&self.shared) }
    }

    pub fn output(&self, config: &OutputConfig) -> io::Result<Destination> {
        match config.tree_uri.as_deref() {
            Some(uri) => Destination::document(uri),
            None => self.default(),
        }
    }

    /// A missing legacy root isn't a failure; a present or uncertain one goes through
    /// core's no-follow reconciliation. Don't create legacy folders merely to read.
    pub fn scopes(&self, config: &OutputConfig, known: &[Recording]) -> io::Result<Vec<Destination>> {
        use reverb_core::storage::StorageType;
        let default = self.default()?;
        let active = self.output(config)?;
        let mut results = vec![];
        let mut add = |dest: Destination| { if !results.contains(&dest) { results.push(dest); } };
        for dest in [active, default] {
            if dest.storage != StorageType::File || may_exist(Path::new(&dest.directory_id)) { add(dest); }
        }
        let private = Destination::file(&self.private)?;
        if may_exist(&self.private) { add(private); }
        // Scoped Android cannot enumerate the old public path as well as MediaStore;
        // core can still fail-closed probe known legacy FILE IDs without deleting bytes.
        for row in known {
            if row.key.storage == StorageType::Document {
                add(Destination { storage: row.key.storage, directory_id: row.key.directory_id.clone() });
            }
        }
        Ok(results)
    }

    pub fn writable(&self, config: &OutputConfig) -> io::Result<Destination> {
        let target = self.output(config)?;
        if target.storage == reverb_core::storage::StorageType::File {
            let parent = self.shared.parent().ok_or_else(|| io::Error::other("Invalid shared music path"))?;
            // The Android Environment directory may not exist before the first legacy
            // save. Never create beneath an existing symlink or untrusted non-directory.
            ensure_directory(parent)?;
            ensure_directory(&self.shared)?;
        }
        Ok(target)
    }
}

fn ensure_directory(path: &Path) -> io::Result<()> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_dir() => Ok(()),
        Ok(_) => Err(io::Error::other("Recording directory is not a real directory")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            let parent = path.parent().ok_or(e)?;
            if !fs::symlink_metadata(parent)?.is_dir() { return Err(io::Error::other("Unsafe recording directory parent")); }
            match fs::create_dir(path) {
                Ok(()) => std::fs::File::open(parent)?.sync_all(),
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists && fs::symlink_metadata(path)?.is_dir() => Ok(()),
                Err(e) => Err(e),
            }
        }
        Err(error) => Err(error),
    }
}

fn may_exist(path: &Path) -> bool {
    !matches!(fs::symlink_metadata(path), Err(e) if e.kind() == io::ErrorKind::NotFound)
}

fn date_format<'j>(env: &mut JNIEnv<'j>, platform: &Platform, method: &str) -> Result<JObject<'j>> {
    Ok(env.call_static_method("android/text/format/DateFormat", method,
        "(Landroid/content/Context;)Ljava/text/DateFormat;", &[platform.context.as_obj().into()])?.l()?)
}

/// Recognize only core's explicit canonical display text. These values never
/// leave presentation or supply a format, identity, MIME type or action receipt.
fn codec_detail(env: &mut JNIEnv<'_>, resources: &Resources<'_>, summary: &str) -> Result<String> {
    let parsed = (|| {
        let mut parts = summary.split(" · ");
        let container = match parts.next()? { "WAV" => "format_wav", "FLAC" => "format_flac", _ => return None };
        let decimal = |text: &str| -> Option<u32> {
            // The producer prints unsigned decimal without padding or a sign.
            if text.is_empty() || text.starts_with('0') || !text.bytes().all(|byte| byte.is_ascii_digit()) { return None; }
            text.parse().ok()
        };
        let rate = decimal(parts.next()?.strip_suffix(" Hz")?)?;
        if rate > i32::MAX as u32 { return None; }
        let channels = decimal(parts.next()?.strip_suffix(" ch")?)?;
        if channels > u16::MAX as u32 { return None; }
        let sample = match parts.next()? {
            "8-bit integer" => "sample_format_pcm_8",
            "16-bit integer" => "sample_format_pcm_16",
            "32-bit float" => "sample_format_float_32",
            _ => return None, // In particular, legacy "32 bit" does not imply float.
        };
        if parts.next().is_some() { return None; }
        Some((container, sample, rate, channels))
    })();
    let Some((container, sample, rate, channels)) = parsed else { return Ok(summary.to_owned()); };
    let label = |env: &mut JNIEnv<'_>, key: &str| -> Result<String> {
        resources.string(env, key, &[])?.ok_or_else(|| Error::Invalid("Missing recording codec resource".into()))
    };
    // RecorderPreferences.sampleRateLabel uses exact decimal kHz, not a rounded
    // floating point or locale-number formatter (e.g. 11025 -> "11.025 kHz").
    let rate_label = if rate % 1000 == 0 { format!("{} kHz", rate / 1000) } else {
        let fraction = format!("{:03}", rate % 1000);
        format!("{}.{} kHz", rate / 1000, fraction.trim_end_matches('0'))
    };
    let sample = label(env, sample)?;
    let container = label(env, container)?;
    let channels = label(env, if channels >= 2 { "channel_mode_stereo" } else { "channel_mode_mono" })?;
    Ok(format!("{sample} · {container} · {rate_label} · {channels}"))
}

fn location_text(env: &mut JNIEnv<'_>, resources: &Resources<'_>, key: &str,
    args: &[ui::ResourceArg<'_>]) -> Result<String> {
    resources.string(env, key, args)?.ok_or_else(|| Error::Invalid("Missing recording location resource".into()))
}

fn append_relative_path(base: &str, relative: &str) -> String {
    let relative = relative.trim_matches('/');
    if relative.is_empty() { base.to_owned() } else { format!("{base}/{relative}") }
}

/// Lexical display grouping only; this must never be used as a containment proof.
fn display_relative<'a>(path: &'a str, base: &str) -> Option<&'a str> {
    if path == base { Some("") } else { path.strip_prefix(base)?.strip_prefix('/') }
}

fn decode_uri(env: &mut JNIEnv<'_>, value: &str) -> Result<String> {
    bridge::normalize_pending(env, Ok(()))?;
    let result = bridge::rust_frame(env, 8, |env| {
        let value = env.new_string(value)?;
        let decoded = env.call_static_method("android/net/Uri", "decode",
            "(Ljava/lang/String;)Ljava/lang/String;", &[(&value).into()])?.l()?;
        bridge::string(env, decoded)
    });
    bridge::normalize_pending(env, result)
}

/// DocumentsContract only parses the supplied URI here; no resolver/provider IO.
/// A malformed document/tree is an expected display fallback, not a new receipt.
fn display_document_id(env: &mut JNIEnv<'_>, value: &str, tree: bool) -> Result<Option<String>> {
    bridge::normalize_pending(env, Ok(()))?;
    let result = bridge::rust_frame(env, 12, |env| {
        let value = env.new_string(value)?;
        let uri = env.call_static_method("android/net/Uri", "parse",
            "(Ljava/lang/String;)Landroid/net/Uri;", &[(&value).into()])?.l()?;
        let id = env.call_static_method("android/provider/DocumentsContract",
            if tree { "getTreeDocumentId" } else { "getDocumentId" },
            "(Landroid/net/Uri;)Ljava/lang/String;", &[(&uri).into()])?.l()?;
        bridge::string(env, id)
    });
    // Clear/capture the failed Java parse before logging or trying the tree path.
    match bridge::normalize_pending(env, result) {
        Ok(id) => Ok(Some(id)),
        Err(error) => { bridge::log(env, 5, &format!("Recording location document ID: {error}")); Ok(None) }
    }
}

fn describe_document_id_path(env: &mut JNIEnv<'_>, platform: &Platform, resources: &Resources<'_>,
    id: &str) -> Result<Option<String>> {
    let decoded = decode_uri(env, id)?;
    if decoded.trim().is_empty() { return Ok(None); }
    let Some((volume, relative)) = decoded.split_once(':').filter(|(volume, _)| !volume.is_empty()) else {
        return Ok(Some(decoded));
    };
    let relative = relative.trim_matches('/');
    let normalized = relative.replace('\\', "/");
    let private = format!("Android/data/{}/files/Music/Reverb", platform.package);
    if let Some(tail) = display_relative(normalized.trim_matches('/'), &private) {
        let label = location_text(env, resources, "app_storage_label", &[])?;
        return Ok(Some(append_relative_path(&format!("{label}/Reverb"), tail)));
    }
    let label = if volume.eq_ignore_ascii_case("primary") {
        location_text(env, resources, "volume_internal_shared_storage", &[])?
    } else if volume.eq_ignore_ascii_case("home") {
        location_text(env, resources, "volume_documents", &[])?
    } else {
        location_text(env, resources, "volume_storage_template", &[ui::ResourceArg::Text(volume)])?
    };
    Ok(Some(append_relative_path(&label, relative)))
}

/// Format the selected recording's known path, not just its directory. All
/// normalization is display-only; no catalog, filesystem or provider is queried.
fn describe_recording_location(env: &mut JNIEnv<'_>, platform: &Platform, resources: &Resources<'_>,
    record: &Recording) -> Result<String> {
    match record.key.storage {
        StorageType::File => {
            let path = record.key.id.replace('\\', "/");
            // Reuse the provider's immutable chosen-private snapshot. Never call
            // getExternalFilesDir again or choose a different fallback root here.
            let roots = crate::content_provider::managed_file_roots()?;
            let private = roots.private.to_string_lossy().replace('\\', "/");
            if let Some(relative) = display_relative(&path, private.trim_end_matches('/')) {
                let label = location_text(env, resources, "app_storage_label", &[])?;
                Ok(append_relative_path(&format!("{label}/Reverb"), relative))
            } else { Ok(path) }
        }
        StorageType::Document => {
            if let Some(id) = display_document_id(env, &record.key.id, false)? {
                if let Some(path) = describe_document_id_path(env, platform, resources, &id)? { return Ok(path); }
            }
            if !record.key.directory_id.trim().is_empty() {
                if let Some(id) = display_document_id(env, &record.key.directory_id, true)? {
                    if let Some(path) = describe_document_id_path(env, platform, resources, &id)? {
                        let base = path.trim_end_matches('/');
                        let suffix = format!("/{}", record.display_name);
                        return Ok(if base == record.display_name.as_str() || base.ends_with(suffix.as_str()) {
                            base.to_owned()
                        } else { format!("{base}/{}", record.display_name) });
                    }
                }
            }
            decode_uri(env, &record.key.id)
        }
        StorageType::MediaStore => Ok(format!("Music/Reverb/{}", record.display_name)),
    }
}

/// Baseline settings label: tree leaf only, or the original URI if it has no
/// nonblank leaf. This display result never becomes the configured destination.
pub(super) fn output_directory(platform: &Platform, tree: Option<&str>) -> Result<String> {
    let Some(tree) = tree else { return Ok("Music/Reverb".into()); };
    platform.with_env(|env| {
        if let Some(id) = display_document_id(env, tree, true)? {
            let tail = id.rsplit(':').next().unwrap_or(&id).trim_end_matches('/');
            let leaf = tail.rsplit('/').next().unwrap_or(tail);
            if !leaf.trim().is_empty() { return Ok(leaf.to_owned()); }
        }
        Ok(tree.to_owned())
    })
}

pub(super) fn rows(platform: &Platform, records: &[Recording]) -> Result<Vec<ui::Recording>> {
    if records.is_empty() { return Ok(Vec::new()); }
    platform.with_env(|env| {
        let resources = Resources::from_context(env, platform.context.as_obj())?;
        let day_formatter = date_format(env, platform, "getLongDateFormat")?;
        let time_formatter = date_format(env, platform, "getTimeFormat")?;
        let date = env.new_object("java/util/Date", "()V", &[])?;
        // Formatters.kt deliberately uses US decimal symbols and binary MiB,
        // not Android Formatter's locale-dependent units or rounding policy.
        let us = env.get_static_field("java/util/Locale", "US", "Ljava/util/Locale;")?.l()?;
        let symbols = env.new_object("java/text/DecimalFormatSymbols", "(Ljava/util/Locale;)V", &[(&us).into()])?;
        let pattern = env.new_string("0.0")?;
        let size_formatter = env.new_object("java/text/DecimalFormat",
            "(Ljava/lang/String;Ljava/text/DecimalFormatSymbols;)V", &[(&pattern).into(), (&symbols).into()])?;
        let location = platform.text(env, "recording_details_location")?;
        let format_label = platform.text(env, "recording_details_codec")?;
        let size_label = platform.text(env, "recording_details_size")?;
        let duration_label = platform.text(env, "recording_details_duration")?;
        records.iter().map(|record| env.with_local_frame(12, |env| {
            let fmt = |env: &mut JNIEnv<'_>, formatter: &JObject<'_>| -> Result<String> {
                let result = env.call_method(formatter, "format", "(Ljava/util/Date;)Ljava/lang/String;", &[JValue::Object(&date)])?.l()?;
                bridge::string(env, result)
            };
            env.call_method(&date, "setTime", "(J)V", &[(record.started_at_ms.min(i64::MAX as u64) as i64).into()])?;
            let day = fmt(env, &day_formatter)?;
            let time = fmt(env, &time_formatter)?;
            let (name, extension) = record.display_name.rsplit_once('.')
                .filter(|(name, ext)| !name.is_empty() && (ext.eq_ignore_ascii_case("wav") || ext.eq_ignore_ascii_case("flac")))
                .map_or((record.display_name.as_str(), ""), |parts| parts);
            let extension = extension.to_ascii_lowercase();
            let duration = record.duration_ms as f64 / 1000.;
            let seconds = (record.duration_ms.min(i64::MAX as u64) / 1000) as i64;
            let duration_text = if seconds >= 3600 {
                resources.string(env, "duration_hours_minutes", &[ui::ResourceArg::I64(seconds / 3600), ui::ResourceArg::I64(seconds / 60 % 60)])?
            } else if seconds >= 60 {
                resources.string(env, "duration_minutes_seconds", &[ui::ResourceArg::I64(seconds / 60), ui::ResourceArg::I64(seconds % 60)])?
            } else {
                resources.string(env, "duration_seconds", &[ui::ResourceArg::I64(seconds)])?
            }.ok_or_else(|| Error::Invalid("Missing recording duration resource".into()))?;
            let mebibytes = record.size_bytes.min(i64::MAX as u64) as f64 / 1_048_576.;
            let size = env.call_method(&size_formatter, "format", "(D)Ljava/lang/String;", &[mebibytes.into()])?.l()?;
            let size = format!("{} MiB", bridge::string(env, size)?);
            let metadata = format!("{duration_text} • {size}");
            let codec = codec_detail(env, &resources, &record.codec_summary)?;
            let recording_location = describe_recording_location(env, platform, &resources, record)?;
            Ok(ui::Recording {
                id: recording_id(record), name: name.to_owned(), extension: extension.clone(), day, time, duration, metadata,
                details: vec![(duration_label.clone(), duration_text), (size_label.clone(), size),
                    (format_label.clone(), codec),
                    (location.clone(), recording_location)],
                // Positive frame counts may floor to zero catalog milliseconds.
                // Presentation eligibility is not proof of decodable trim bytes.
                busy: false, can_trim: !record.identity.trim().is_empty() && record.missing_since_ms.is_none() && record.size_bytes > 0,
            })
        })).collect()
    })
}

pub(super) fn undo_timeout(platform: &Platform) -> Duration {
    let millis = if platform.sdk >= 29 {
        platform.with_env(|env| {
            let service = platform.service(env, "accessibility")?;
            Ok(env.call_method(service, "getRecommendedTimeoutMillis", "(II)I",
                &[4500.into(), 6.into()])?.i()?)
        }).unwrap_or(4500).max(4500)
    } else { 4500 };
    Duration::from_millis(millis as u64)
}
