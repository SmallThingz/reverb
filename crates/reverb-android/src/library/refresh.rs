//! Blocking Library reconciliation. The Library actor owns admission and publication.
use super::{presentation::{self, Roots}, recording_id, waveform, OutputConfig};
use crate::{bridge::{self, Error, Result}, database::AndroidSql, platform::Platform};
use reverb_core::{audio::{wav, FlacReader}, storage::{self, Destination}};
use reverb_ui as ui;
use std::{
    collections::BTreeSet,
    fs::{File, Metadata},
    io::{self, Read, Seek, SeekFrom},
    os::unix::fs::MetadataExt,
};

pub(super) struct Snapshot {
    pub recordings: Vec<storage::Recording>,
    pub rows: Vec<ui::Recording>,
    /// Core-reconciled keys whose exact selected identities were revalidated.
    /// Not proof of a valid waveform, full audio payload or a later open.
    pub proven: BTreeSet<ui::RecordingId>,
    /// Fresh guarded absence/replacement evidence, never filtered-list absence.
    pub unavailable: Vec<(storage::AssetKey, String)>,
}

pub(super) fn reconcile(
    platform: &Platform,
    roots: &Roots,
    library: &storage::Library,
    sql: &AndroidSql,
    config: &OutputConfig,
    check: &mut dyn FnMut() -> io::Result<()>,
) -> Result<Snapshot> {
    check()?;
    let configured = roots.output(config)?;
    // Corruption recovery retries the whole catalog read + storage scan, never
    // just a final list against a newly reset empty database. Keep the core's
    // typed I/O errors intact so AndroidSql can recognize its rebuild signal.
    // Core owns one cleanup replay per scan; the adapter must not replay it too.
    let storage::RefreshSnapshot { mut recordings, proven: reconciled, unavailable, issues } = sql.reconcile(|| {
        check()?;
        let known = library.list_known(false)?;
        let mut scopes = roots.scopes(config, &known)?;
        // Keep the configured location explicit even if the root helper omitted a
        // missing FILE directory. Never manufacture success from a skipped scope.
        if let Some(index) = scopes.iter().position(|scope| scope == &configured) {
            scopes.swap(0, index);
        } else {
            scopes.insert(0, configured.clone());
        }
        match persisted_trees(platform, check) {
            Ok(grants) => for grant in grants {
                if !scopes.contains(&grant) { scopes.push(grant); }
            },
            Err(Error::Io(error)) if error.kind() == io::ErrorKind::Interrupted => return Err(error),
            Err(error) => warn(platform, &format!("Persisted Library read grants unavailable: {error}")),
        }
        check()?;
        library.refresh_configured(&configured, &scopes, check)
    })?;
    for (scope, error) in issues {
        warn(platform, &format!("Library reconciliation pending for {scope}: {error}"));
    }
    let mut proven = BTreeSet::new();
    // Retained uncertain rows cannot gain authority from an ad hoc open. Only
    // core-proven keys can acquire exact selected-identity admission here.
    // Cache geometry remains separate from that admission.
    for recording in &mut recordings {
        check()?;
        let mut cache_proven = false;
        if reconciled.contains(&recording.key) && !recording.identity.trim().is_empty() {
            let wants_cache = !recording.waveform_data.is_empty()
                && recording.waveform_revision == waveform::revision(recording);
            let observed = library.with_verified_read(&recording.key, &recording.identity, |file| {
                check()?;
                // Preserve the same-opening identity/terminal checks even when
                // geometry is invalid. Only geometry errors are returned as data.
                Ok(if wants_cache { matching_geometry(file, recording, check) } else { Ok(false) })
            });
            match observed {
                Ok(geometry) => {
                    cache_proven = match geometry {
                        Ok(matched) => matched,
                        Err(error) if error.kind() == io::ErrorKind::Interrupted => return Err(error.into()),
                        Err(_) => false,
                    };
                    proven.insert(recording_id(recording));
                }
                Err(error) if error.kind() == io::ErrorKind::Interrupted => return Err(error.into()),
                Err(_) => {}
            }
        }
        if !cache_proven {
            recording.waveform_data.clear();
            recording.waveform_revision.clear();
        }
    }
    check()?;
    let rows = presentation::rows(platform, &recordings)?;
    check()?;
    Ok(Snapshot { recordings, rows, proven, unavailable })
}

fn persisted_trees(platform: &Platform, check: &mut dyn FnMut() -> io::Result<()>) -> Result<Vec<Destination>> {
    platform.with_env(|env| {
        let resolver = env.call_method(platform.context.as_obj(), "getContentResolver",
            "()Landroid/content/ContentResolver;", &[])?.l()?;
        let permissions = env.call_method(&resolver, "getPersistedUriPermissions", "()Ljava/util/List;", &[])?.l()?;
        if permissions.is_null() { return Err(Error::Unavailable("No persisted URI permission list".into())); }
        let count = env.call_method(&permissions, "size", "()I", &[])?.i()?;
        let mut trees = Vec::new();
        for index in 0..count {
            check()?;
            let tree = env.with_local_frame(12, |env| -> Result<Option<Destination>> {
                let permission = env.call_method(&permissions, "get", "(I)Ljava/lang/Object;", &[index.into()])?.l()?;
                if permission.is_null() || !env.call_method(&permission, "isReadPermission", "()Z", &[])?.z()? {
                    return Ok(None);
                }
                let uri = env.call_method(&permission, "getUri", "()Landroid/net/Uri;", &[])?.l()?;
                if uri.is_null() { return Ok(None); }
                let raw = env.call_method(&uri, "toString", "()Ljava/lang/String;", &[])?.l()?;
                Ok(Destination::document(&bridge::string(env, raw)?).ok())
            })?;
            if let Some(tree) = tree { trees.push(tree); }
        }
        Ok(trees)
    })
}

fn matching_geometry(mut file: &File, recording: &storage::Recording,
    check: &mut dyn FnMut() -> io::Result<()>,
) -> io::Result<bool> {
    check()?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.len() != recording.size_bytes { return Ok(false); }
    file.seek(SeekFrom::Start(0))?;
    let mut magic = [0; 4];
    file.read_exact(&mut magic)?;
    file.seek(SeekFrom::Start(0))?;
    let (frames, rate) = if &magic == b"fLaC" {
        let info = FlacReader::new(file)?.info();
        (info.frame_count, info.format.sample_rate)
    } else {
        let layout = wav::read_layout_checked(&mut file, check)?;
        (layout.frame_count(), layout.format.sample_rate)
    };
    let current = file.metadata()?;
    Ok(stamp(&meta) == stamp(&current) && frames != 0 && rate != 0
        && u128::from(frames) * 1000 / u128::from(rate) == u128::from(recording.duration_ms))
}

fn stamp(meta: &Metadata) -> (u64, u64, u64, i64, i64) {
    (meta.dev(), meta.ino(), meta.len(), meta.ctime(), meta.ctime_nsec())
}

fn warn(platform: &Platform, message: &str) {
    let _ = platform.with_env(|env| { bridge::log(env, 5, message); Ok(()) });
}
