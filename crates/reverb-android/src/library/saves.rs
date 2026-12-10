//! Durable save admission and materialization use the one core coordinator. An
//! accepted frozen parent is never reselected from the moving capture timeline.
use super::*;
use crate::notifications::{self, Channel, Notice};
use reverb_core::{audio, preferences::{RememberedRangeExport, BufferSlot},
    storage::{SaveCompletion, SaveCoordinator, SaveRecovery, SaveRequest, SaveStage}};

#[derive(Clone, Default)]
pub(super) struct State {
    pub rows: Vec<ui::PendingSave>,
    pub hidden: BTreeSet<RecordingId>,
    pub owners: BTreeMap<String, RecordingId>,
    pub retry: bool,
}
fn state(snapshot: &SaveRecovery, progress: Option<(&str, f32)>) -> State {
    let mut result = State::default();
    for job in &snapshot.jobs {
        // COMPLETE can still own source retirement. Only core's retired proof
        // removes that job from pending/busy rows and exact output suppression.
        if snapshot.retired.contains(&job.id) || job.stage == SaveStage::Cancelled { continue; }
        result.retry |= job.error.is_some() || job.stage == SaveStage::Failed;
        let status = if let Some(error) = &job.error { format!("Save paused: {error}") } else { match job.stage {
            SaveStage::Pinning | SaveStage::Queued => "Queued".into(),
            SaveStage::Writing => "Saving".into(), SaveStage::Verified | SaveStage::Publishing => "Verifying and publishing".into(),
            SaveStage::Published | SaveStage::Complete => "Finishing durable save".into(), SaveStage::Failed => "Save paused".into(),
            _ => "Recovering".into(),
        }};
        let fraction = progress.filter(|(id, _)| *id == job.id).map(|(_, fraction)| fraction.clamp(0., 0.99));
        result.rows.push(ui::PendingSave { id: job.id.clone(), name: job.name.clone(), status, fraction });
        if let (Some(key), Some(identity)) = (&job.published, &job.published_identity) {
            if !identity.trim().is_empty() {
                let identity = RecordingId { id: key.id.clone(), revision: identity.clone() };
                result.owners.insert(job.id.clone(), identity.clone());
                result.hidden.insert(identity);
            }
        }
    }
    result
}
fn publish(runtime: &LibraryRuntime, snapshot: &SaveRecovery, progress: Option<(&str, f32)>) {
    // A partial enumeration must not replace the actor's last pending identities.
    if !snapshot.authoritative { return; }
    let current = state(snapshot, progress);
    runtime.complete(Event::SaveState(current.clone()));
    if let Err(error) = progress_notifications(&runtime.storage.platform, &current) {
        // Delivery is optional; durable job/pins and retry UI remain authoritative.
        let _ = runtime.storage.platform.with_env(|env| { bridge::log(env, 5, &format!("Save progress notification: {error}")); Ok(()) });
    }
}

fn refresh_state(runtime: &LibraryRuntime, coordinator: &SaveCoordinator) -> Option<SaveRecovery> {
    match coordinator.recover_snapshot() {
        Ok(snapshot) => {
            if !snapshot.retired.is_empty() {
                runtime.complete(Event::SaveRetired(snapshot.retired.iter().cloned().collect()));
            }
            if !snapshot.authoritative {
                let reason = snapshot.jobs.iter().find_map(|job| job.error.as_deref()).unwrap_or("incomplete snapshot");
                runtime.complete(Event::SaveFailure(format!("Save recovery: {reason}; previous pending saves are retained")));
            }
            publish(runtime, &snapshot, None);
            for id in &snapshot.retired { clear_progress(runtime, id); }
            Some(snapshot)
        }
        Err(error) => {
            runtime.complete(Event::SaveFailure(format!("Save recovery status: {error}")));
            None
        }
    }
}
fn protect(lifetime: &Option<WorkLifetime>) {
    if let Some(lifetime) = lifetime {
        if let Err(error) = crate::service::durable_save(lifetime.0.0, lifetime.0.1) {
            // Protection is auxiliary after durable admission, never a second job.
            feedback(format!("Save admitted; progress protection: {error}"), true);
        }
    }
}
fn clear_progress(runtime: &LibraryRuntime, id: &str) {
    if let Err(error) = cancel_progress(&runtime.storage.platform, id) { feedback(error.to_string(), true); }
}

struct ExportWork {
    export: Export,
    job_id: Option<String>,
    admission_sent: bool,
    status_settled: bool,
    completion: Option<SaveCompletion>,
}
pub(super) fn enqueue_export(lane: &Sender<Job>, runtime: LibraryRuntime, export: Export) {
    let worker = runtime.clone();
    accepted(lane, "Library save", ExportWork { export, job_id: None, admission_sent: false,
        status_settled: false, completion: None },
        move |work| run_export(&worker, work),
        move |work, result| finish_export(&runtime, work, result));
}
fn run_export(runtime: &LibraryRuntime, work: &mut ExportWork) -> Result<()> {
    let export = &work.export;
    let coordinator = runtime.storage.coordinator()?;
    let mut check = || -> io::Result<()> {
        if export.cancelled.load(Ordering::Acquire) { return Err(io::Error::new(io::ErrorKind::Interrupted, "Save cancelled")); }
        if let Some(lifetime) = &export.lifetime { lifetime.check()?; }
        Ok(())
    };
    check()?;
    let (mut first, last) = bounds(export.selection, export.lease.duration_seconds)?;
    let maximum = match export.config.format {
        ExportFormat::Wav => audio::wav::max_frames(export.pcm)?,
        ExportFormat::Flac => { audio::flac::validate_format(export.pcm)?; audio::flac::MAX_SAMPLE_FRAMES },
    };
    // Clamp only against this accepted tuple and immutable Arc parent, never live
    // capture or subsequently changed output preferences.
    first = first.max(last - maximum as f64 / f64::from(export.pcm.sample_rate));
    let child = export.lease.acquire_sub_range(first, last)?.ok_or_else(|| invalid("Selected audio range is empty"))?;
    let destination = runtime.storage.roots.writable(&export.config)?;
    let submission = SaveRequest { name: format!("Reverb {}", child.ended_at_ms), destination,
        container: export.config.format, format: export.pcm, flac_compression: export.config.compression };
    check()?;
    let job = coordinator.admit_sealed(&child, submission)?;
    // Pin batches AND Queued manifest crossed their barriers. This state stays
    // outside the unwinding closure so a later failure cannot reject admission.
    work.job_id = Some(job.id.clone());
    protect(&export.lifetime);
    work.admission_sent = true;
    runtime.complete(Event::SaveAccepted(export.window, export.request, Ok(())));
    drop(child);
    let mut snapshot = refresh_state(runtime, &coordinator);
    let mut last_update = Instant::now() - Duration::from_secs(1);
    let result = coordinator.reserve_job(&job.id).and_then(|ticket|
        coordinator.materialize_reserved(&runtime.storage.library, ticket, &mut |fraction| {
            // These stage callbacks are outside the coordinator journal lock.
            // In particular 0.96 follows catalog registration but precedes marker
            // and pin retirement: publish its exact output ownership before the
            // core can expose the normal row. The 1.0 recovery callback may run
            // under that lock and must never reenter snapshot recovery.
            if (0.9..1.0).contains(&fraction) { snapshot = refresh_state(runtime, &coordinator); }
            if last_update.elapsed() >= Duration::from_millis(100) || fraction >= 0.98 {
                last_update = Instant::now();
                if let Some(snapshot) = &snapshot { publish(runtime, snapshot, Some((&job.id, fraction))); }
            }
        }, &mut check));
    match result {
        Ok(completion) => work.completion = Some(completion),
        Err(error) => {
            let _ = refresh_state(runtime, &coordinator);
            work.status_settled = true;
            return Err(error.into());
        }
    }
    // Keep the core terminal receipt in accepted's value before optional JNI or
    // preferences work, so even an unwind here still delivers the verified save.
    clear_progress(runtime, &job.id);
    let remembered = RememberedRangeExport {
        selection_millis: ((last - first) * 1000.).round().clamp(1., i64::MAX as f64) as i64,
        end_offset_millis: ((export.lease.duration_seconds - last) * 1000.).round().clamp(0., i64::MAX as f64) as i64,
    };
    let slot = if export.slot == ui::Buffer::Looping { BufferSlot::Looping } else { BufferSlot::OneShot };
    if let Err(error) = runtime.storage.prefs.remember_range_export(slot, remembered) {
        feedback(format!("Recording saved; couldn't remember range: {error}"), true);
    }
    let _ = refresh_state(runtime, &coordinator);
    work.status_settled = true;
    Ok(())
}
fn finish_export(runtime: &LibraryRuntime, work: ExportWork, result: Result<()>) {
    let ExportWork { export, job_id, admission_sent, status_settled, completion } = work;
    let admitted = job_id.is_some();
    if !admission_sent {
        let admission = if admitted { Ok(()) } else {
            Err(result.as_ref().err().map_or_else(|| "Save admission failed".into(), ToString::to_string))
        };
        runtime.complete(Event::SaveAccepted(export.window, export.request, admission));
    }
    if admitted && !status_settled {
        runtime.complete(Event::SaveFailure("Save follow-up interrupted; pending state retained for recovery".into()));
    }
    let (result, row) = match completion {
        Some(completion) => {
            // Unlike replacing a snapshot, this exact proof may retire a known
            // pending row even while an unrelated journal remains uncertain.
            if let Some(id) = job_id { runtime.complete(Event::SaveRetired(vec![id])); }
            (Ok(()), completion.fresh.then_some(completion.recording))
        }
        None => (Err(result.err().map_or_else(|| "Save did not complete".into(), |error| error.to_string())), None),
    };
    // fresh=false suppresses only saved/onReady delivery, not this request's
    // Finished or its counted Service lifetime. Actor rejection uses complete's
    // same terminal fallback. The frozen parent survives until this handoff.
    runtime.complete(Event::SaveDone(export.window, export.request, result, row, export.lifetime));
}

struct RecoveryWork { lifetime: Option<WorkLifetime>, completion: Option<(String, SaveCompletion)> }
pub(super) fn enqueue_recover(lane: &Sender<Job>, runtime: LibraryRuntime, lifetime: Option<WorkLifetime>) {
    let worker = runtime.clone();
    accepted(lane, "Library save recovery", RecoveryWork { lifetime, completion: None },
        move |work| run_recovery(&worker, work),
        move |mut work, result| {
            deliver_recovered(&runtime, &mut work);
            if let Err(error) = result { runtime.complete(Event::SaveFailure(format!("Save recovery: {error}"))); }
            drop(work.lifetime);
        });
}
fn deliver_recovered(runtime: &LibraryRuntime, work: &mut RecoveryWork) {
    if let Some((id, completion)) = work.completion.take() {
        runtime.complete(Event::SaveRetired(vec![id]));
        if completion.fresh { runtime.complete(Event::SaveDone(0, 0, Ok(()), Some(completion.recording), None)); }
    }
}
fn run_recovery(runtime: &LibraryRuntime, work: &mut RecoveryWork) -> Result<()> {
    let coordinator = runtime.storage.coordinator()?;
    let Some(initial) = refresh_state(runtime, &coordinator) else { return Ok(()); };
    if initial.pending_count != 0 { protect(&work.lifetime); }
    // Retired jobs are deliberately scheduled: core still owns their fresh
    // terminal delivery, even though they are absent from busy/hidden/pending.
    let ids: Vec<_> = initial.jobs.iter().filter(|job|
        !initial.owned.contains(&job.id) && !matches!(job.stage, SaveStage::Pinning | SaveStage::Cancelled))
        .map(|job| job.id.clone()).collect();
    let mut snapshot = Some(initial);
    let mut failure = None;
    for id in ids {
        if snapshot.as_ref().is_some_and(|snapshot| snapshot.owned.contains(&id)) { continue; }
        let ticket = match coordinator.reserve_job(&id) {
            Ok(ticket) => ticket,
            Err(error) if error.kind() == io::ErrorKind::WouldBlock => continue,
            Err(error) => {
                failure.get_or_insert_with(|| format!("Save recovery reservation: {error}"));
                continue;
            }
        };
        let mut last_update = Instant::now() - Duration::from_secs(1);
        let result = coordinator.materialize_reserved(&runtime.storage.library, ticket, &mut |fraction| {
            if (0.9..1.0).contains(&fraction) { snapshot = refresh_state(runtime, &coordinator); }
            if last_update.elapsed() >= Duration::from_millis(100) || fraction >= 0.98 {
                last_update = Instant::now();
                if let Some(snapshot) = &snapshot { publish(runtime, snapshot, Some((&id, fraction))); }
            }
        }, &mut || {
            // Core owns the publication boundary: do not reject already-published
            // cleanup or retired terminal delivery with an outer lifetime check.
            if let Some(lifetime) = &work.lifetime { lifetime.check()?; }
            Ok(())
        });
        match result {
            Ok(completion) => {
                work.completion = Some((id.clone(), completion));
                deliver_recovered(runtime, work);
                clear_progress(runtime, &id);
            }
            Err(error) => { failure.get_or_insert_with(|| format!("Save remains recoverable: {error}")); },
        }
        snapshot = refresh_state(runtime, &coordinator);
    }
    // A later successful job's snapshot/progress must not erase this pass's
    // retry signal, including failures core could not persist into a manifest.
    if let Some(error) = failure { runtime.complete(Event::SaveFailure(error)); }
    Ok(())
}

pub(super) fn completed(platform: &Platform, row: &Recording) -> Result<()> {
    platform.with_env(|env| {
        let title = platform.text(env, "recording_saved")?;
        let notification = notifications::build(platform, env, &Notice { channel: Channel::Saves, title: &title,
            message: &row.display_name, icon: "ic_notification_recording", ongoing: false, only_once: false, progress: None, actions: &[] })?;
        let pending = crate::playback::open_pending_intent(platform, env, row)?;
        env.set_field(&notification, "contentIntent", "Landroid/app/PendingIntent;", (&pending).into())?;
        let manager = platform.service(env, "notification")?;
        let tag = env.new_string(format!("reverb-saved:{}:{}", row.key.id, row.identity))?;
        env.call_method(manager, "notify", "(Ljava/lang/String;ILandroid/app/Notification;)V",
            &[(&tag).into(), 44.into(), (&notification).into()])?;
        Ok(())
    })
}
fn progress_notifications(platform: &Platform, state: &State) -> Result<()> {
    platform.with_env(|env| {
        let title = platform.text(env, "saving")?;
        for row in &state.rows {
            env.with_local_frame(16, |env| -> Result<()> {
                let message = format!("{} · {}", row.name, row.status);
                let notification = notifications::build(platform, env, &Notice { channel: Channel::Saves, title: &title,
                    message: &message, icon: "ic_notification_recording", ongoing: row.fraction.is_some(), only_once: true,
                    progress: Some(row.fraction.map_or((0, 0), |value| (100, (value * 100.) as i32))), actions: &[] })?;
                let tag = env.new_string(format!("reverb-save-job:{}", row.id))?;
                let manager = platform.service(env, "notification")?;
                env.call_method(manager, "notify", "(Ljava/lang/String;ILandroid/app/Notification;)V",
                    &[(&tag).into(), 44.into(), (&notification).into()])?;
                Ok(())
            })?;
        }
        Ok(())
    })
}
fn cancel_progress(platform: &Platform, id: &str) -> Result<()> {
    platform.with_env(|env| {
        let manager = platform.service(env, "notification")?;
        let tag = env.new_string(format!("reverb-save-job:{id}"))?;
        env.call_method(manager, "cancel", "(Ljava/lang/String;I)V", &[(&tag).into(), 44.into()])?;
        Ok(())
    })
}
