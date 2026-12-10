use super::*;
use controls::{Focus, Noisy, Session};
use grains::{Command as JogCommand, Scheduler};

fn trim_duration(asset: Option<&Asset>) -> Option<f64> {
    asset.and_then(|a| a.layout.saved).map(|layout|
        ((u128::from(layout.frames) * 1000 / u128::from(layout.format.sample_rate)).clamp(1, i32::MAX as u128) as f64) / 1000.)
}

struct Stream {
    output: Option<Output>, at: f64, bounds: Bounds, reading: Option<i64>, configuring: Option<i64>,
    eof: bool, permit: Cancel, last_position: f64,
}
impl Stream {
    fn new(at: f64, bounds: Bounds, permit: Cancel) -> Self {
        Self { output: None, at, bounds, reading: None, configuring: None, eof: false, permit, last_position: at }
    }
    fn quiet(&mut self) {
        self.permit.revoke();
        if let Some(output) = self.output.take() { self.last_position = output.quiet(); }
        self.reading = None;
        self.configuring = None;
        self.at = self.last_position;
    }
    fn position(&self) -> f64 { self.output.as_ref().map_or(self.last_position, |o| o.position) }
}
struct SavedOwner {
    input: PreviewSource, generation: i64, instance: i64, service: GlobalRef, start_id: i32,
    detail: Option<DetailProof>,
    asset: Option<Asset>, opening: Cancel, open_tag: i64, deadline: Instant,
    stream: Stream, wants: bool, playing: bool, focus: Option<Focus>, session: Option<Session>, noisy: Option<Noisy>,
    wake: Option<Wake>, paused: Instant, waveform: Waveform, error: Option<String>,
}
impl SavedOwner {
    fn selected(&self) -> &Recording { self.input.saved().expect("saved transport") }
    fn detail_owner(&self) -> DetailOwner {
        DetailOwner::Ordinary { instance: self.instance, generation: self.generation, source: self.open_tag }
    }
}
struct Passive {
    input: PreviewSource, window: i64, view: i64, tag: i64, cancel: Cancel,
    asset: Option<Asset>, waveform: Waveform, error: Option<String>, deadline: Instant, position: f64,
}
impl Passive {
    fn detail(&self) -> DetailProof {
        DetailProof { key: DetailKey { window: self.window, view: self.view }, owner: DetailOwner::Passive(self.tag) }
    }
}
impl Drop for Passive { fn drop(&mut self) { self.cancel.revoke(); } }
#[derive(Clone, Copy)]
enum PreviewMode { Gesture { ordinary: bool, shuttle: bool }, Play, Audition, Paused }
struct Preview {
    key: PreviewKey, input: PreviewSource, selection: Selection, format: storage::ExportFormat,
    asset: Option<Asset>, opening: Cancel, open_tag: i64, deadline: Instant,
    stream: Stream, mode: PreviewMode, scheduler: Option<Scheduler>, command: JogCommand,
    resume: bool, ordinary: Option<(i64, i64)>, suspended: bool, noisy: Option<Noisy>,
    error: Option<String>, serial: i64,
}
struct Wake { platform: Arc<Platform>, object: Option<GlobalRef> }
impl Wake {
    fn acquire(platform: &Arc<Platform>) -> Result<Self> {
        let object = platform.with_env(|env| {
            let power = platform.service(env, "power")?;
            let tag = env.new_string("Reverb:SavedPlayback")?;
            let object = env.call_method(power, "newWakeLock", "(ILjava/lang/String;)Landroid/os/PowerManager$WakeLock;", &[1.into(), (&tag).into()])?.l()?;
            bridge::global(env, &object)
        })?;
        let owned = Self { platform: platform.clone(), object: Some(object) };
        platform.with_env(|env| {
            let object = owned.object.as_ref().expect("owned wake lock");
            env.call_method(object.as_obj(), "setReferenceCounted", "(Z)V", &[false.into()])?;
            env.call_method(object.as_obj(), "acquire", "()V", &[])?;
            Ok(())
        })?;
        Ok(owned)
    }
}
impl Drop for Wake {
    fn drop(&mut self) {
        if let Some(object) = self.object.take() {
            let held = self.platform.with_env(|env| Ok(env.call_method(object.as_obj(), "isHeld", "()Z", &[])?.z()?));
            let result = if matches!(held, Ok(false)) { Ok(()) } else {
                self.platform.with_env(|env| { env.call_method(object.as_obj(), "release", "()V", &[])?; Ok(()) })
            };
            for e in [held.err(), result.err()].into_iter().flatten() {
                crate::report_unexpected(&format!("playback wake cleanup: {e}"));
                let _ = crate::application::cleanup_feedback("audio_preview_release_failed", "Couldn't release audio preview.");
            }
        }
    }
}

pub(super) struct Actor {
    shared: Arc<Shared>, release: Release,
    files: Lane, providers: Lane, decode_saved: Lane, decode_preview: Lane, peaks: Lane, configure: Lane,
    waveform_cancel: Cancel,
    ordinary: Option<SavedOwner>, passive: Option<Passive>, preview: Option<Preview>,
    retained: Option<(PreviewSource, f64)>,
    last_publish: Instant,
}
impl Actor {
    pub(super) fn new(shared: Arc<Shared>) -> Result<Self> {
        // Establish cleanup destinations before a decoder/track can be admitted.
        let release = Release::new()?;
        Ok(Self { shared, release, files: Lane::new("reverb-file-open")?, providers: Lane::new("reverb-provider-open")?,
            decode_saved: Lane::new("reverb-saved-decode")?, decode_preview: Lane::new("reverb-preview-decode")?,
            peaks: Lane::new("reverb-playback-peaks")?, configure: Lane::new("reverb-output-config")?, waveform_cancel: Cancel::default(), ordinary: None, passive: None, preview: None,
            retained: None, last_publish: Instant::now() })
    }
    pub(super) fn run(mut self) {
        loop {
            // Invalidated physical owners are silenced before any inbox work.
            self.quiet_invalid();
            while let Some(event) = { lock(&self.shared.inbox).pop_front() } {
                match crate::process_errors::guard("playback command", || self.event(event)) {
                    Some(Err(error)) => self.failure(error),
                    None => self.abort_current(),
                    _ => {},
                }
                self.quiet_invalid();
            }
            self.quiet_invalid();
            if let Some(mut p) = self.preview.take() {
                let result = crate::process_errors::guard("preview output", || self.tick_preview(&mut p))
                    .unwrap_or_else(|| Err(unavailable("Preview output owner failed")));
                if let Err(error) = result { self.preview_failure(&mut p, error); }
                self.preview = Some(p);
            }
            if let Some(mut s) = self.ordinary.take() {
                let result = crate::process_errors::guard("saved output", || self.tick_saved(&mut s))
                    .unwrap_or_else(|| Err(unavailable("Saved output owner failed")));
                if let Err(error) = result { self.saved_failure(&mut s, error); }
                self.ordinary = Some(s);
            }
            if self.last_publish.elapsed() >= PROGRESS {
                self.publish();
                self.last_publish = Instant::now();
            }
            let busy = self.preview.as_ref().is_some_and(|p| !matches!(p.mode, PreviewMode::Paused)) ||
                self.ordinary.as_ref().is_some_and(|s| s.wants);
            let inbox = lock(&self.shared.inbox);
            if inbox.is_empty() {
                let _ = self.shared.wake.wait_timeout(inbox, if busy { Duration::from_millis(3) } else { Duration::from_millis(200) })
                    .unwrap_or_else(|e| e.into_inner());
            }
        }
    }
    fn abort_current(&mut self) {
        {
            let mut gate = lock(&self.shared.gate);
            gate.revoke_preview(); gate.pending = None;
            if let Some(owner) = gate.authority.as_mut() { owner.permit.revoke(); owner.wants = false; }
        }
        self.retire_preview(false); self.retire_saved(true); self.passive.take(); self.waveform_cancel.revoke();
    }

    fn open(&self, input: PreviewSource, kind: OpenKind, tag: i64, cancel: Cancel) {
        let shared = self.shared.clone();
        let lane = if input.provider() { &self.providers } else { &self.files };
        lane.start(move || {
            let result = Asset::open(input, &shared.platform.cache, &cancel);
            if !cancel.alive() { output::dispose(result); return; }
            shared.send(Event::Opened { kind, tag, result });
        });
    }
    fn read(&self, asset: &Asset, kind: ReadKind, tag: i64, job: Job, permit: Cancel) {
        let shared = self.shared.clone();
        let asset = asset.clone();
        let lane = if kind == ReadKind::Ordinary { &self.decode_saved } else { &self.decode_preview };
        lane.start(move || {
            let result = asset.render(job, &permit);
            if permit.alive() { shared.send(Event::Rendered { kind, tag, job, result }); }
        });
    }
    fn configure_output(&self, kind: ReadKind, stream: &mut Stream, format: reverb_core::audio::pcm::PcmFormat, shuttle: bool, library: bool) {
        if stream.configuring.is_some() || !self.release.available() { return; }
        let tag = token();
        stream.configuring = Some(tag);
        let shared = self.shared.clone();
        let release = self.release.clone();
        let position = stream.at;
        let permit = stream.permit.clone();
        self.configure.start(move || {
            if !permit.alive() { return; }
            let result = Output::open(&shared.platform, &release, format, shuttle, library, position);
            if !permit.alive() { output::dispose(result); return; }
            shared.send(Event::Configured { kind, tag, result });
        });
    }
    fn configured(&mut self, kind: ReadKind, tag: i64, result: Result<Output>) {
        if kind == ReadKind::Ordinary {
            let Some(mut s) = self.ordinary.take() else { output::dispose(result); return; };
            if s.stream.configuring != Some(tag) || !s.stream.permit.alive() { self.ordinary = Some(s); output::dispose(result); return; }
            s.stream.configuring = None;
            match result { Ok(output) => s.stream.output = Some(output), Err(error) => self.saved_failure(&mut s, error) }
            self.ordinary = Some(s);
        } else {
            let Some(mut p) = self.preview.take() else { output::dispose(result); return; };
            if p.stream.configuring != Some(tag) || !lock(&self.shared.gate).queue_live(&p.key) { self.preview = Some(p); output::dispose(result); return; }
            p.stream.configuring = None;
            match result {
                Ok(output) => {
                    if matches!(p.mode, PreviewMode::Gesture { shuttle: true, .. }) { p.scheduler = Some(Scheduler::new(output.hz)); }
                    p.stream.output = Some(output);
                }
                Err(error) => self.preview_failure(&mut p, error),
            }
            self.preview = Some(p);
        }
    }
    fn waveform(&mut self, window: i64, view: i64, target: Timeline, input: PreviewSource) {
        self.waveform_cancel.revoke();
        self.waveform_cancel = Cancel::default();
        let cancel = self.waveform_cancel.clone();
        let shared = self.shared.clone();
        self.peaks.start(move || {
            let current = || {
                let g = lock(&shared.gate);
                cancel.alive() && g.window == window && g.view == view
            };
            if !current() { return; }
            let result = (|| -> io::Result<()> {
                // Independent same-selection session: waveform seeking cannot block
                // the transport's decoder mutex or disturb its streaming cursor.
                let asset = Asset::open(input, &shared.platform.cache, &cancel)?;
                for pass in [PeakPass::Coarse, PeakPass::Detail] {
                    if !current() { return Ok(()); }
                    let waveform = asset.waveform(pass, &cancel)?;
                    if current() { shared.send(Event::Peaks { window, view, target: target.clone(), waveform, detail: pass == PeakPass::Detail, permit: cancel.clone() }); }
                }
                Ok(())
            })();
            if let Err(error) = result {
                if current() { let _ = crate::application::feedback(None, format!("Read audio waveform: {error}"), true); }
            }
        });
    }

    fn quiet_invalid(&mut self) {
        if let Some(p) = self.preview.as_mut() {
            let gate = lock(&self.shared.gate);
            let live = gate.preview_live(&p.key);
            let queue = gate.queue_live(&p.key);
            drop(gate);
            if !queue { p.stream.quiet(); p.scheduler = None; }
            if !live {
                p.opening.revoke();
                p.noisy.take();
            }
        }
        if let Some(mut s) = self.ordinary.take() {
            if !s.stream.permit.alive() {
                s.stream.quiet();
                s.playing = false;
                let (paused, gesture) = {
                    let gate = lock(&self.shared.gate);
                    let paused = gate.authority.as_ref().is_some_and(|a| a.instance == s.instance && a.generation == s.generation && !a.wants);
                    let gesture = self.preview.as_ref().is_some_and(|p| p.ordinary == Some((s.instance,s.generation)) && p.resume &&
                        matches!(p.mode,PreviewMode::Gesture{ordinary:true,..}) && gate.preview_live(&p.key));
                    (paused, gesture)
                };
                // A later unrelated command can supersede the queued negative
                // command, but not its synchronous pause intent or focus release.
                if paused && !gesture && s.wants {
                    s.wants = false; s.paused = Instant::now(); self.release_focus(&mut s);
                    if let Err(error) = self.present(&mut s) { self.failure(error); }
                }
            }
            self.ordinary = Some(s);
        }
    }
    fn event(&mut self, event: Event) -> Result<()> {
        match event {
            Event::Window => {
                self.waveform_cancel.revoke();
                if self.preview.as_ref().is_some_and(|p| !lock(&self.shared.gate).preview_live(&p.key)) {
                    self.retire_preview(false);
                }
                self.publish();
            }
            Event::Memory(level) => {
                if level >= 10 { self.passive.take(); }
                if level >= 20 && self.preview.as_ref().is_some_and(|p| matches!(p.mode, PreviewMode::Paused)) { self.retire_preview(false); }
            }
            Event::Recording { window, view, serial, input, op } => {
                self.waveform_cancel.revoke();
                self.recording(window, view, serial, input, op)?;
            }
            Event::Preview { key, input, selection, phase, output, received } => self.preview_command(key, input, selection, phase, output, received)?,
            Event::Waveform { window, view, target, input } => self.waveform(window, view, target, input),
            Event::Peaks { window, view, target, waveform, detail: _, permit } => {
                if !permit.alive() || lock(&self.shared.gate).view != view { return Ok(()); }
                if let Timeline::Recording(id) = &target {
                    if let Some(s) = self.ordinary.as_mut().filter(|s| recording_id(s.selected()) == *id) { s.waveform = waveform.clone(); }
                    if let Some(p) = self.passive.as_mut().filter(|p| p.input.saved().is_some_and(|r| recording_id(r) == *id)) { p.waveform = waveform.clone(); }
                }
                self.shared.publish(window, UiProof::Peaks(view, permit), Update::Waveform { target, waveform });
            }
            Event::Opened { kind, tag, result } => self.opened(kind, tag, result)?,
            Event::Rendered { kind, tag, job, result } => self.rendered(kind, tag, job, result)?,
            Event::Configured { kind, tag, result } => self.configured(kind, tag, result),
            Event::ServiceStart(delivery) => self.service_start(delivery)?,
            Event::ServiceGone(instance) => {
                if self.ordinary.as_ref().is_some_and(|s| s.instance == instance) { self.retire_saved(false); }
            }
            Event::Control { instance, generation, serial, command } => {
                if lock(&self.shared.gate).serial != serial { return Ok(()); }
                if self.ordinary.as_ref().is_none_or(|s| s.instance != instance || s.generation != generation) { return Ok(()); }
                let op = match command {
                    Control::Play => RecordingCommand::Play,
                    Control::Pause | Control::Noisy | Control::FocusLoss => RecordingCommand::Pause,
                    Control::Stop => RecordingCommand::Stop,
                    Control::SeekMillis(ms) => RecordingCommand::Seek(ms.max(0) as f64 / 1000.),
                };
                self.saved_command(serial, op)?;
            }
            Event::Rename { before, after } => self.rename(before, after)?,
        }
        Ok(())
    }
    fn recording(&mut self, window: i64, view: i64, serial: i64, input: PreviewSource, op: RecordingCommand) -> Result<()> {
        let selected = input.saved().expect("recording input");
        let key = DetailKey { window, view };
        let matches = self.ordinary.as_ref().is_some_and(|s| same_recording(s.selected(), selected));
        if matches!(op, RecordingCommand::Prepare) {
            if !lock(&self.shared.gate).detail_key_live(key, &recording_id(selected)) { return Ok(()); }
            if matches {
                if let Some(mut s) = self.ordinary.take() {
                    self.refresh_detail(&mut s, key);
                    self.ordinary = Some(s);
                }
                self.publish(); return Ok(());
            }
            let tag = token();
            let cancel = Cancel::default();
            {
                let mut gate = lock(&self.shared.gate);
                if !gate.detail_key_live(key, &recording_id(selected)) { return Ok(()); }
                gate.detail = Some(DetailProof { key, owner: DetailOwner::Passive(tag) });
            }
            if let Some(prior) = self.passive.take() { prior.cancel.revoke(); }
            self.passive = Some(Passive { input: input.clone(), window, view, tag, cancel: cancel.clone(),
                asset: None, waveform: Waveform::default(), error: None, deadline: Instant::now() + START_TIMEOUT,
                position: self.retained.as_ref().filter(|(prior,_)|same_input(prior,&input)).map_or(0.,|(_,at)|*at) });
            self.open(input.clone(), OpenKind::Passive, tag, cancel);
            self.waveform(window, view, Timeline::Recording(recording_id(selected)), input);
            return Ok(());
        }
        if lock(&self.shared.gate).serial != serial { return Ok(()); }
        if matches {
            if matches!(op, RecordingCommand::Play | RecordingCommand::Toggle) {
                if let Some(mut s) = self.ordinary.take() {
                    self.refresh_detail(&mut s, key);
                    self.ordinary = Some(s);
                }
            }
            return self.saved_command(serial, op);
        }
        match op {
            RecordingCommand::Play | RecordingCommand::Toggle => {
                let position = self.retained.as_ref().filter(|(prior,_)|same_input(prior,&input)).map(|(_,at)|*at);
                notice::launch(&self.shared.platform, notice::Bootstrap { request: token(), serial, window, view, input, position })?;
            }
            RecordingCommand::Seek(at) => {
                if let Some(p) = self.passive.as_mut().filter(|p| p.input.saved().is_some_and(|r| same_recording(r, selected))) {
                    let duration = p.asset.as_ref().map_or(0., |a| a.layout.duration);
                    p.position = if at.is_finite() { at.max(0.).min(duration) } else { 0. };
                    self.shared.publish(p.window, UiProof::Recording(p.detail()), Update::Playback(Playback {
                        target: recording_id(selected), duration, trim_duration: trim_duration(p.asset.as_ref()), position: at.max(0.).min(duration), playing: false,
                        prepared: p.asset.is_some(), waveform: p.waveform.clone(), error: p.error.clone(),
                    }));
                }
            }
            RecordingCommand::Stop | RecordingCommand::Pause => {
                let mut gate = lock(&self.shared.gate);
                if gate.pending.as_ref().and_then(|p| p.input.saved()).is_some_and(|r| same_recording(r, selected)) { gate.pending = None; }
            }
            RecordingCommand::Prepare => {}
        }
        Ok(())
    }
    /// Attach only at an admitted row command, never while sampling progress.
    /// A previously failed/pending open is not completion of a new row request:
    /// replace its tag before attaching, so its late error keeps no successor.
    fn refresh_detail(&self, s: &mut SavedOwner, key: DetailKey) {
        {
            let gate = lock(&self.shared.gate);
            if !gate.detail_key_live(key, &recording_id(s.selected())) || gate.authority.as_ref()
                .is_none_or(|a| a.instance != s.instance || a.generation != s.generation) { return; }
        }
        if s.asset.is_none() && (s.detail.is_none_or(|proof| proof.key != key) || !s.opening.alive()) {
            self.reopen_saved(s);
        }
        self.bind_detail(s, key);
    }
    fn bind_detail(&self, s: &mut SavedOwner, key: DetailKey) {
        let proof = DetailProof { key, owner: s.detail_owner() };
        let mut gate = lock(&self.shared.gate);
        if gate.detail_key_live(key, &recording_id(s.selected())) && gate.authority.as_ref()
            .is_some_and(|a| a.instance == s.instance && a.generation == s.generation) {
            gate.detail = Some(proof);
            s.detail = Some(proof);
        }
    }
    fn mint(&self, s: &mut SavedOwner, serial: i64) -> bool {
        let mut gate = lock(&self.shared.gate);
        if gate.serial != serial || gate.authority.as_ref().is_none_or(|a| a.instance != s.instance || a.generation != s.generation) { return false; }
        let permit = Cancel::default();
        if let Some(authority) = gate.authority.as_mut() {
            authority.permit.revoke();
            authority.permit = permit.clone();
            authority.playing = None;
        }
        s.stream.permit = permit;
        true
    }
    fn saved_command(&mut self, serial: i64, op: RecordingCommand) -> Result<()> {
        let Some(mut s) = self.ordinary.take() else { return Ok(()); };
        let result = (|| -> Result<()> {
            let play = match op { RecordingCommand::Toggle => !s.wants, RecordingCommand::Play => true, _ => false };
            if matches!(op, RecordingCommand::Stop) {
                self.retained = None;
                s.opening.revoke();
                s.wants = false; s.stream.quiet();
                return Ok(());
            }
            if matches!(op, RecordingCommand::Prepare) { return Ok(()); }
            let was_wanted = {
                let gate = lock(&self.shared.gate);
                gate.serial == serial && gate.authority.as_ref().is_some_and(|a| a.instance == s.instance && a.generation == s.generation && a.wants)
            };
            s.stream.quiet();
            s.playing = false;
            if let RecordingCommand::Seek(at) = op {
                s.stream.last_position = if s.asset.is_some() { s.stream.bounds.clamp(at) } else { if at.is_finite() {at.max(0.)}else{0.} };
                s.stream.at = s.stream.last_position;
                s.wants = was_wanted;
            } else { s.wants = play; }
            if s.wants {
                if s.asset.is_some() && s.stream.at >= s.stream.bounds.hi { s.stream.at = 0.; s.stream.last_position = 0.; }
                if !self.mint(&mut s, serial) { s.wants = false; }
                s.stream.eof = false;
                s.error = None;
                if s.asset.is_none() && !s.opening.alive() { self.reopen_saved(&mut s); }
            }
            if !s.wants { self.release_focus(&mut s); s.paused = Instant::now(); }
            self.present(&mut s)?;
            Ok(())
        })();
        self.ordinary = Some(s);
        if result.is_err() || matches!(op, RecordingCommand::Stop) { self.retire_saved(true); }
        result
    }
    fn recover_delivery(&mut self, delivery: &notice::Delivery) -> Result<()> {
        if let Some(mut s) = self.ordinary.take() {
            let matches = s.instance == delivery.instance;
            let result = if matches { s.start_id = delivery.start_id; self.present(&mut s) } else { Ok(()) };
            self.ordinary = Some(s);
            if !matches { notice::finish(&self.shared.platform, &delivery.service, delivery.instance, 0); }
            result
        } else { notice::finish(&self.shared.platform, &delivery.service, delivery.instance, 0); Ok(()) }
    }
    fn service_start(&mut self, delivery: notice::Delivery) -> Result<()> {
        let Some(start) = delivery.request.clone() else { return self.recover_delivery(&delivery); };
        let admitted = {
            let gate = lock(&self.shared.gate);
            gate.service.is_some_and(|s| s.0 == delivery.instance) &&
                gate.pending.as_ref().is_some_and(|p| p.request == start.request)
        };
        if !admitted { return self.recover_delivery(&delivery); }
        let same = self.ordinary.as_ref().is_some_and(|s| start.input.saved().is_some_and(|r| same_recording(s.selected(), r)) && s.instance == delivery.instance);
        if same {
            let serial = {
                let mut gate = lock(&self.shared.gate);
                if gate.pending.as_ref().is_some_and(|p| p.request == start.request) && gate.service.is_some_and(|s| s.0 == delivery.instance) {
                    gate.pending = None;
                    Some(gate.serial)
                } else { None }
            };
            let Some(serial) = serial else { return self.recover_delivery(&delivery); };
            if let Some(mut s) = self.ordinary.take() {
                s.start_id = delivery.start_id;
                self.refresh_detail(&mut s, DetailKey { window: start.window, view: start.view });
                self.ordinary = Some(s);
            }
            if let Some(at) = start.position {
                self.saved_command(serial, RecordingCommand::Seek(at))?;
            }
            return self.saved_command(serial, RecordingCommand::Play);
        }
        self.retire_preview(false);
        self.retire_saved(false);
        let generation = token();
        let permit = Cancel::default();
        let selected = start.input.saved().expect("saved service input");
        let committed = {
            let mut gate = lock(&self.shared.gate);
            if gate.pending.as_ref().is_some_and(|p| p.request == start.request) && gate.service.is_some_and(|s| s.0 == delivery.instance) {
                gate.pending = None;
                gate.authority = Some(Authority { instance: delivery.instance, generation, id: recording_id(selected),
                    focus: None, permit: permit.clone(), wants: true, playing: None });
                true
            } else { false }
        };
        if !committed { return self.recover_delivery(&delivery); }
        let tag = token();
        let cancel = Cancel::default();
        let prepared = self.passive.as_ref().filter(|p| p.input.saved().is_some_and(|r| same_recording(r, selected)))
            .and_then(|p| p.asset.clone());
        let duration = prepared.as_ref().map_or(0., |a| a.layout.duration);
        let requested = start.position.filter(|v| v.is_finite()).unwrap_or(0.).max(0.);
        let at = if prepared.is_some() { requested.min(duration) } else { requested };
        let mut s = SavedOwner { input: start.input.clone(), generation, instance: delivery.instance,
            detail: None,
            service: delivery.service, start_id: delivery.start_id, asset: prepared, opening: cancel.clone(), open_tag: tag,
            deadline: Instant::now() + START_TIMEOUT, stream: Stream::new(at, Bounds { lo: 0., hi: duration }, permit),
            wants: true, playing: false, focus: None, session: None, noisy: None, wake: None,
            paused: Instant::now(), waveform: Waveform::default(), error: None };
        self.bind_detail(&mut s, DetailKey { window: start.window, view: start.view });
        let setup = (|| -> Result<()> {
            s.session = Some(Session::open(self.shared.platform.clone(), &s.service, generation)?);
            s.noisy = Some(Noisy::register(self.shared.platform.clone(), generation)?);
            self.present(&mut s)
        })();
        if let Err(error) = setup { self.ordinary = Some(s); self.retire_saved(true); return Err(error); }
        if s.asset.is_none() { self.open(start.input, OpenKind::Ordinary, tag, cancel); }
        self.ordinary = Some(s);
        Ok(())
    }

    fn release_focus(&self, s: &mut SavedOwner) {
        {
            let mut gate = lock(&self.shared.gate);
            if let Some(a) = gate.authority.as_mut().filter(|a| a.instance == s.instance && a.generation == s.generation) { a.focus = None; }
        }
        s.focus.take(); s.wake.take();
    }
    fn focus(&self, s: &mut SavedOwner) -> Result<bool> {
        if s.focus.is_some() { return Ok(true); }
        self.present(s)?; // Android15 foreground proof before focus request.
        let cookie = token();
        {
            let mut gate = lock(&self.shared.gate);
            let Some(a) = gate.authority.as_mut().filter(|a| a.generation == s.generation &&
                a.instance == s.instance && Arc::ptr_eq(&a.permit.0, &s.stream.permit.0) && a.permit.alive()) else { return Ok(false); };
            a.focus = Some(cookie);
        }
        let focus = Focus::request(self.shared.platform.clone(), cookie)?;
        let current = {
            let gate = lock(&self.shared.gate);
            gate.authority.as_ref().is_some_and(|a| a.focus == Some(cookie) && a.permit.alive() &&
                Arc::ptr_eq(&a.permit.0, &s.stream.permit.0))
        };
        if !current || focus.is_none() {
            self.release_focus(s);
            drop(focus);
            if current {
                let message = self.shared.platform.with_env(|env| self.shared.platform.text(env, "recording_playback_focus_denied"))?;
                let _ = crate::application::feedback(None, message, true);
            }
            return Ok(false);
        }
        s.focus = focus;
        match Wake::acquire(&self.shared.platform) {
            Ok(wake) => s.wake = Some(wake),
            Err(error) => { let _ = crate::application::feedback(None, format!("Playback background protection: {error}"), true); }
        }
        Ok(true)
    }
    fn present(&self, s: &mut SavedOwner) -> Result<()> {
        {
            let mut gate = lock(&self.shared.gate);
            if let Some(a) = gate.authority.as_mut().filter(|a| a.instance == s.instance && a.generation == s.generation &&
                Arc::ptr_eq(&a.permit.0, &s.stream.permit.0)) {
                a.wants = s.wants && a.permit.alive();
                // Positive native play acknowledgement, not requested intent or
                // a UI snapshot, establishes the Library restore observation.
                a.playing = if a.wants && s.playing && s.error.is_none() && s.asset.is_some() &&
                    s.stream.output.as_ref().is_some_and(|output| output.started) {
                    Some(PlayingSource { tag: s.open_tag, selected: s.selected().clone() })
                } else { None };
            }
        }
        let duration = s.asset.as_ref().map_or(0., |a| a.layout.duration);
        let title = s.selected().display_name.clone();
        if let Some(session) = s.session.as_mut() {
            session.publish(&title, duration, s.stream.position(), s.playing, s.wants)?;
        }
        notice::publish(&self.shared.platform, &s.service, s.instance, s.generation,
            Some(s.selected()), s.session.as_ref().map(Session::object), s.playing, s.wants, s.wants)
    }

    fn retire_saved(&mut self, finish: bool) {
        if let Some(mut s) = self.ordinary.take() {
            {
                let mut gate = lock(&self.shared.gate);
                if gate.authority.as_ref().is_some_and(|a| a.instance == s.instance && a.generation == s.generation) {
                    if let Some(a) = gate.authority.take() { a.permit.revoke(); }
                }
                if gate.detail == s.detail { gate.detail = None; }
            }
            s.opening.revoke(); s.stream.quiet(); self.release_focus(&mut s);
            s.session.take(); s.noisy.take();
            if finish { notice::finish(&self.shared.platform, &s.service, s.instance, s.generation); }
        }
    }
    fn retire_preview(&mut self, resume: bool) {
        if let Some(mut p) = self.preview.take() {
            p.opening.revoke(); p.stream.quiet(); p.scheduler = None;
            if !resume && (p.suspended || matches!(p.mode, PreviewMode::Gesture { ordinary: true, .. })) {
                if let Some(mut s) = self.ordinary.take() {
                    if p.ordinary == Some((s.instance, s.generation)) {
                        s.stream.quiet(); s.playing = false; s.wants = false; s.paused = Instant::now();
                        self.release_focus(&mut s);
                        if let Err(error) = self.present(&mut s) { self.failure(error); }
                    }
                    self.ordinary = Some(s);
                }
            }
            p.noisy.take();
            let epoch = { let gate = lock(&self.shared.gate); gate.preview.is_none().then_some(gate.preview_epoch) };
            if let Some(epoch) = epoch {
                self.shared.publish(p.key.window, UiProof::Stopped(epoch, p.key.view), Update::Preview(PreviewState {
                    target: p.key.target, position: p.stream.position(), playing: false, error: p.error,
                }));
            }
        }
    }

    fn opened(&mut self, kind: OpenKind, tag: i64, result: io::Result<Asset>) -> Result<()> {
        match kind {
            OpenKind::Passive => {
                let Some(p) = self.passive.as_mut().filter(|p| p.tag == tag && p.cancel.alive()) else { output::dispose(result); return Ok(()); };
                match result { Ok(asset) => p.asset = Some(asset), Err(e) => p.error = Some(e.to_string()) }
            }
            OpenKind::Ordinary => {
                let Some(mut s) = self.ordinary.take() else { output::dispose(result); return Ok(()); };
                if s.open_tag != tag || !s.opening.alive() { self.ordinary = Some(s); output::dispose(result); return Ok(()); }
                match result {
                    Ok(asset) => {
                        s.stream.bounds = Bounds { lo: 0., hi: asset.layout.duration };
                        s.stream.at = s.stream.bounds.clamp(s.stream.at);
                        s.stream.last_position = s.stream.at;
                        s.asset = Some(asset);
                        if let Err(error) = self.present(&mut s) { self.saved_failure(&mut s, error); }
                    }
                    Err(error) => self.saved_failure(&mut s, error.into()),
                }
                self.ordinary = Some(s);
            }
            OpenKind::Preview => {
                let Some(mut p) = self.preview.take() else { output::dispose(result); return Ok(()); };
                if p.open_tag != tag || !p.opening.alive() || !lock(&self.shared.gate).preview_live(&p.key) {
                    self.preview = Some(p); output::dispose(result); return Ok(());
                }
                match result {
                    Ok(asset) => { p.asset = Some(asset); self.plan_preview(&mut p); }
                    Err(error) => self.preview_failure(&mut p, error.into()),
                }
                self.preview = Some(p);
            }
        }
        self.publish();
        Ok(())
    }
    fn rendered(&mut self, kind: ReadKind, tag: i64, job: Job, result: io::Result<Vec<[f32; 2]>>) -> Result<()> {
        if kind == ReadKind::Ordinary {
            if let Some(mut s) = self.ordinary.take() {
              if s.stream.reading == Some(tag) && s.stream.permit.alive() {
                s.stream.reading = None;
                match result {
                    Ok(samples) => {
                        let n = samples.len(); s.stream.at = job.edge(n);
                        s.stream.eof = n < job.frames || s.stream.at >= s.stream.bounds.hi - 1e-12;
                        if let Some(out) = s.stream.output.as_mut() { out.packet(job, samples); }
                    }
                    Err(error) => self.saved_failure(&mut s, error.into()),
                }
              }
              self.ordinary = Some(s);
            }
        } else {
            let Some(mut p) = self.preview.take() else { return Ok(()); };
            if p.stream.reading == Some(tag) && lock(&self.shared.gate).queue_live(&p.key) && !p.stream.bounds.contains(job.bounds) {
                p.stream.quiet(); p.scheduler = None;
                let mut gate = lock(&self.shared.gate);
                if gate.preview_live(&p.key) && gate.preview.as_ref().is_some_and(|key|Arc::ptr_eq(&key.queue.0,&p.key.queue.0)) {
                    let queue = Cancel::default();
                    if let Some(key) = gate.preview.as_mut() { key.queue = queue.clone(); }
                    p.key.queue = queue.clone(); p.stream.permit = queue;
                }
            } else if p.stream.reading == Some(tag) && lock(&self.shared.gate).queue_live(&p.key) {
                p.stream.reading = None;
                match result {
                    Ok(samples) => {
                        if let Some(scheduler) = p.scheduler.as_mut() {
                            if let Some(packet) = scheduler.submit(job, samples) {
                                if let Some(out) = p.stream.output.as_mut() { out.packet(packet.job, packet.pcm); }
                            }
                        } else {
                            let n = samples.len();
                            p.stream.at = job.edge(n);
                            p.stream.eof = n < job.frames || p.stream.at >= p.stream.bounds.hi - 1e-12;
                            if let Some(out) = p.stream.output.as_mut() { out.packet(job, samples); }
                        }
                    }
                    Err(error) => self.preview_failure(&mut p, error.into()),
                }
            }
            self.preview = Some(p);
        }
        Ok(())
    }

    fn tick_saved(&mut self, s: &mut SavedOwner) -> Result<()> {
        if s.asset.is_none() && s.opening.alive() && Instant::now() >= s.deadline {
            s.opening.revoke();
            return Err(unavailable("Recording source did not respond in time"));
        }
        if !s.wants || !s.stream.permit.alive() { return Ok(()); }
        let Some(format) = s.asset.as_ref().map(|a|a.layout.format) else { return Ok(()); };
        if s.stream.bounds.hi <= s.stream.bounds.lo { s.wants = false; return Ok(()); }
        if s.stream.output.is_none() {
            if !self.release.available() { return Ok(()); }
            if !self.focus(s)? { s.wants = false; s.stream.permit.revoke(); self.present(s)?; return Ok(()); }
            self.configure_output(ReadKind::Ordinary, &mut s.stream, format, false, true);
            return Ok(());
        }
        let output = s.stream.output.as_mut().expect("configured saved output");
        output.pump(&s.stream.permit)?;
        let mut newly_started = false;
        if output.admitted() && !output.started {
            if output.play(&s.stream.permit)? { s.playing = true; newly_started = true; }
        }
        if s.stream.eof && output.drained() {
            // EOF is a physical stop, even though no UI command changes serial.
            // Invalidate restore observations before any fallible native quiet.
            s.stream.permit.revoke();
            s.stream.last_position = s.stream.bounds.hi;
            if let Some(out) = s.stream.output.take() { out.quiet(); }
            s.stream.at = s.stream.bounds.hi; s.wants = false; s.playing = false; s.paused = Instant::now();
            self.release_focus(s); self.present(s)?; return Ok(());
        }
        if output.can_read() && !s.stream.eof && s.stream.reading.is_none() {
            let job = Job { at: s.stream.at, step: 1. / f64::from(output.hz), frames: (output.hz as usize / 50).max(1), bounds: s.stream.bounds };
            let tag = token(); s.stream.reading = Some(tag);
            if let Some(asset) = &s.asset { self.read(asset, ReadKind::Ordinary, tag, job, s.stream.permit.clone()); }
        }
        if newly_started { self.present(s)?; }
        Ok(())
    }

    fn preview_command(&mut self, key: PreviewKey, input: PreviewSource, selection: Selection, phase: PreviewPhase,
        format: storage::ExportFormat, received: Instant) -> Result<()> {
        let key = {
            let gate = lock(&self.shared.gate);
            if matches!(phase, PreviewPhase::Begin { .. }) {
                if !gate.preview_live(&key) { return Ok(()); }
                gate.preview.as_ref().expect("live preview").clone()
            } else {
                if !gate.queue_live(&key) { return Ok(()); }
                key
            }
        };
        match phase {
            PreviewPhase::Begin { .. } | PreviewPhase::Toggle | PreviewPhase::Audition => {
                let (ordinary, shuttle) = match phase { PreviewPhase::Begin { ordinary, shuttle, .. } => (ordinary, shuttle), _ => (false, false) };
                let mut resume = false;
                if matches!(phase, PreviewPhase::Toggle) && self.preview.as_ref().is_some_and(|p| p.key.target == key.target && matches!(p.mode, PreviewMode::Play)) {
                    { let mut gate = lock(&self.shared.gate); if gate.preview_live(&key) { gate.revoke_preview(); } }
                    self.retire_preview(false); return Ok(());
                }
                let prior_asset = self.preview.as_ref().filter(|p| p.error.is_none() && p.key.target == key.target && same_input(&p.input, &input)).and_then(|p| {
                    resume = matches!(p.mode, PreviewMode::Play) || p.resume; p.asset.clone()
                });
                self.retire_preview(true);
                let ordinary_owner = self.ordinary.as_ref().filter(|s| input.saved().is_some_and(|r| same_recording(r, s.selected())));
                if ordinary { resume = ordinary_owner.is_some_and(|s| s.wants); }
                let parent = ordinary_owner.map(|s| (s.instance, s.generation));
                let asset = prior_asset.or_else(|| ordinary_owner.and_then(|s| s.asset.clone()))
                    .or_else(|| self.passive.as_ref().filter(|p| p.input.saved().zip(input.saved()).is_some_and(|(a,b)|same_recording(a,b))).and_then(|p| p.asset.clone()));
                let tag = token();
                let cancel = Cancel::default();
                let mode = match phase { PreviewPhase::Toggle => PreviewMode::Play, PreviewPhase::Audition => PreviewMode::Audition,
                    _ => PreviewMode::Gesture { ordinary, shuttle } };
                let at = if ordinary { ordinary_owner.map_or(selection.start, |s| s.stream.position()) }
                    else if selection.edge == Edge::Start { selection.start } else { selection.end };
                let bounds = Bounds::new(selection.start, selection.end, asset.as_ref().map_or(selection.end, |a| a.layout.duration));
                let mut p = Preview { key: key.clone(), input: input.clone(), selection, format, asset, opening: cancel.clone(),
                    open_tag: tag, deadline: Instant::now() + START_TIMEOUT,
                    stream: Stream::new(at, bounds, key.queue.clone()), mode, scheduler: None,
                    command: JogCommand { position: at, rate: 0., sampled_at: received, bounds },
                    resume, ordinary: parent, suspended: false, noisy: None, error: None, serial: lock(&self.shared.gate).serial };
                if !shuttle { self.suspend_ordinary(&mut p)?; }
                self.plan_preview(&mut p);
                p.noisy = Some(Noisy::register(self.shared.platform.clone(), key.epoch)?);
                if p.asset.is_none() { self.open(input, OpenKind::Preview, tag, cancel); }
                self.preview = Some(p);
            }
            PreviewPhase::Jog { position, source_seconds_per_second, .. } => {
                let Some(mut p) = self.preview.take() else { return Ok(()); };
                if p.key.epoch != key.epoch { self.preview = Some(p); return Ok(()); }
                if !Arc::ptr_eq(&p.key.queue.0, &key.queue.0) {
                    p.stream.quiet(); p.scheduler = None; p.stream.eof = false; p.stream.permit = key.queue.clone();
                }
                p.key = key;
                p.selection = selection;
                p.format = format;
                p.input = input;
                if let Some(asset) = &p.asset { p.stream.bounds = asset.bounds(selection, format, p.input.saved().map(|r| r.display_name.as_str())); }
                p.stream.eof = false;
                p.command = JogCommand { position: p.stream.bounds.clamp(position), rate: if source_seconds_per_second.is_finite() {source_seconds_per_second.clamp(-4096.,4096.)} else {0.},
                    sampled_at: received, bounds: p.stream.bounds };
                if matches!(p.mode, PreviewMode::Gesture { shuttle: false, .. }) { p.stream.last_position = p.command.position; }
                self.preview = Some(p);
            }
            PreviewPhase::End { position, .. } => {
                let Some(mut p) = self.preview.take() else { return Ok(()); };
                if p.key.epoch != key.epoch { self.preview = Some(p); return Ok(()); }
                p.stream.quiet(); p.scheduler = None; p.key = key; p.selection = selection; p.format = format;
                p.stream.permit = p.key.queue.clone();
                if matches!(p.mode, PreviewMode::Gesture { ordinary: true, .. }) {
                    let resume = p.resume;
                    self.resume_ordinary(&mut p, position, resume)?;
                    p.mode = PreviewMode::Paused;
                } else {
                    p.mode = if p.resume { PreviewMode::Play } else { PreviewMode::Paused };
                    self.plan_preview(&mut p);
                }
                p.resume = false;
                self.preview = Some(p);
            }
            PreviewPhase::Stop => self.retire_preview(false),
        }
        self.publish();
        Ok(())
    }
    fn plan_preview(&self, p: &mut Preview) {
        let Some(asset) = &p.asset else { return; };
        let bounds = asset.bounds(p.selection, p.format, p.input.saved().map(|r| r.display_name.as_str()));
        p.stream.bounds = bounds;
        p.command.bounds = bounds;
        match p.mode {
            PreviewMode::Play => {
                let at = if p.selection.edge == Edge::End {
                    if asset.layout.saved.is_some() {
                        let end_ms = (p.selection.end * 1000.).round();
                        let start_ms = (p.selection.start * 1000.).round();
                        let lead = Selection { start: (end_ms - 3000.).max(start_ms) / 1000., ..p.selection };
                        asset.bounds(lead, p.format, p.input.saved().map(|r| r.display_name.as_str())).lo
                    } else { (bounds.hi - 3.).max(bounds.lo) }
                } else { bounds.lo };
                p.stream.at = at; p.stream.last_position = at; p.stream.eof = bounds.hi <= at;
            }
            PreviewMode::Audition => {
                let edge = if p.selection.edge == Edge::Start { bounds.lo } else { bounds.hi };
                // Marker selection auditions a small source window, still clipped
                // to the selected interval; normal gesture End never enters here.
                p.stream.bounds = Bounds { lo: (edge - 0.020).max(bounds.lo), hi: (edge + 0.140).min(bounds.hi) };
                p.stream.at = p.stream.bounds.lo; p.stream.last_position = p.stream.at;
                p.stream.eof = p.stream.bounds.hi <= p.stream.at;
            }
            PreviewMode::Gesture { .. } | PreviewMode::Paused => {
                p.stream.at = bounds.clamp(p.command.position); p.stream.last_position = p.stream.at;
            }
        }
    }
    fn suspend_ordinary(&mut self, p: &mut Preview) -> Result<()> {
        if let Some(mut s) = self.ordinary.take() {
            if p.ordinary.is_none() || p.ordinary == Some((s.instance, s.generation)) {
                if s.wants || s.playing {
                    s.stream.quiet(); s.playing = false;
                    p.suspended = p.ordinary == Some((s.instance, s.generation));
                    if !matches!(p.mode, PreviewMode::Gesture { ordinary: true, .. }) { s.wants = false; self.release_focus(&mut s); }
                    if let Err(error) = self.present(&mut s) { self.saved_failure(&mut s, error); }
                }
            }
            self.ordinary = Some(s);
        }
        Ok(())
    }
    fn resume_ordinary(&mut self, p: &mut Preview, at: f64, resume: bool) -> Result<()> {
        let serial = {
            let gate = lock(&self.shared.gate);
            if !gate.preview_live(&p.key) || gate.serial != p.serial { return Ok(()); }
            p.serial
        };
        let Some(mut s) = self.ordinary.take() else { return Ok(()); };
        if p.ordinary != Some((s.instance, s.generation)) { self.ordinary = Some(s); return Ok(()); }
        s.stream.quiet(); s.playing = false;
        s.stream.at = s.stream.bounds.clamp(at);
        s.stream.last_position = s.stream.at; s.stream.eof = false;
        s.wants = resume;
        {
            let mut gate = lock(&self.shared.gate);
            if gate.serial == serial && gate.preview_live(&p.key) && gate.authority.as_ref().is_some_and(|a| a.instance == s.instance && a.generation == s.generation) {
                let permit = Cancel::default();
                if let Some(a) = gate.authority.as_mut() { a.permit.revoke(); a.permit = permit.clone(); a.playing = None; }
                s.stream.permit = permit;
            } else { s.wants = false; }
        }
        if !s.wants { self.release_focus(&mut s); s.paused = Instant::now(); }
        else if s.asset.is_none() && !s.opening.alive() { self.reopen_saved(&mut s); }
        p.suspended = false;
        let result = self.present(&mut s);
        self.ordinary = Some(s);
        if result.is_err() { self.retire_saved(true); }
        result
    }
    fn tick_preview(&mut self, p: &mut Preview) -> Result<()> {
        if !lock(&self.shared.gate).queue_live(&p.key) || matches!(p.mode, PreviewMode::Paused) { return Ok(()); }
        if p.asset.is_none() && p.opening.alive() && Instant::now() >= p.deadline {
            p.opening.revoke(); return Err(unavailable("Preview source did not respond in time"));
        }
        let Some(format) = p.asset.as_ref().map(|a|a.layout.format) else { return Ok(()); };
        let shuttle = matches!(p.mode, PreviewMode::Gesture { shuttle: true, .. });
        if matches!(p.mode, PreviewMode::Gesture { shuttle: false, .. }) { return Ok(()); }
        if p.stream.bounds.hi <= p.stream.bounds.lo {
            // No resampler padding can make an empty selected interval audible.
            // Keep the gesture lease for later expansion; quiet just its native
            // owner without invalidating this already admitted queue permit.
            if let Some(output) = p.stream.output.take() { output.quiet(); }
            p.stream.reading = None; p.stream.configuring = None; p.scheduler = None;
            p.stream.eof = true; p.stream.at = p.stream.bounds.lo; p.stream.last_position = p.stream.at;
            if !matches!(p.mode, PreviewMode::Gesture { .. }) { p.mode = PreviewMode::Paused; }
            return Ok(());
        }
        if shuttle && p.command.rate == 0. && p.stream.output.is_none() { return Ok(()); }
        if p.stream.output.is_none() {
            if !self.release.available() { return Ok(()); }
            let library_shuttle = matches!(p.mode, PreviewMode::Gesture { ordinary: true, .. });
            self.configure_output(ReadKind::Preview, &mut p.stream, format, shuttle, library_shuttle);
            return Ok(());
        }
        {
            let output = p.stream.output.as_mut().expect("configured preview");
            output.pump(&p.key.queue)?;
        }
        let handoff = p.stream.output.as_ref().is_some_and(|o| o.admitted() && !o.started);
        if handoff && lock(&self.shared.gate).queue_live(&p.key) {
            // Positive write to a PAUSED track precedes ordinary suspension. Failed
            // decode/open leaves the existing ordinary stream audible.
            self.suspend_ordinary(p)?;
            if self.release.quiet() {
                if let Some(out) = p.stream.output.as_mut() { out.play(&p.key.queue)?; }
            }
        }
        let output = p.stream.output.as_mut().expect("configured preview");
        if !shuttle && p.stream.eof && output.drained() {
            p.stream.last_position = p.stream.bounds.hi;
            if let Some(out) = p.stream.output.take() { out.quiet(); }
            p.mode = PreviewMode::Paused; return Ok(());
        }
        if output.can_read() && p.stream.reading.is_none() {
            let job = if let Some(scheduler) = p.scheduler.as_mut() {
                if let Some(job) = scheduler.next(p.command, Instant::now()) { Some(job) }
                else {
                    if let Some(packet) = scheduler.settle(p.command, Instant::now()) { output.packet(packet.job, packet.pcm); }
                    None
                }
            } else if !p.stream.eof {
                Some(Job { at: p.stream.at, step: 1. / f64::from(output.hz), frames: (output.hz as usize / 50).max(1), bounds: p.stream.bounds })
            } else { None };
            if let Some(job) = job {
                let tag = token(); p.stream.reading = Some(tag);
                if let Some(asset) = &p.asset { self.read(asset, ReadKind::Preview, tag, job, p.key.queue.clone()); }
            }
        }
        Ok(())
    }
    fn preview_failure(&mut self, p: &mut Preview, error: Error) {
        let current = lock(&self.shared.gate).queue_live(&p.key);
        p.stream.quiet(); p.scheduler = None;
        if let Some(asset) = p.asset.take() { self.invalidate_aliases(&asset); }
        if current && p.suspended && p.resume && matches!(p.mode, PreviewMode::Gesture { ordinary: true, .. }) {
            let position = p.command.position;
            if let Err(e) = self.resume_ordinary(p, position, true) { self.failure(e); }
        }
        p.mode = PreviewMode::Paused; p.error = Some(error.to_string()); p.opening.revoke();
        if current { let _ = crate::application::feedback(None, format!("Could not play audio preview: {error}"), true); }
    }
    fn saved_failure(&mut self, s: &mut SavedOwner, error: Error) {
        s.stream.quiet(); s.wants = false; s.playing = false; s.opening.revoke(); s.error = Some(error.to_string());
        if let Some(asset) = s.asset.take() { self.invalidate_aliases(&asset); }
        self.release_focus(s); s.paused = Instant::now();
        let _ = self.present(s);
        let _ = crate::application::feedback(None, format!("Could not play recording: {error}"), true);
    }
    fn reopen_saved(&self, s: &mut SavedOwner) {
        s.opening.revoke(); s.opening = Cancel::default(); s.open_tag = token();
        s.deadline = Instant::now() + START_TIMEOUT; s.error = None;
        if let Some(proof) = s.detail { self.bind_detail(s, proof.key); }
        self.open(s.input.clone(), OpenKind::Ordinary, s.open_tag, s.opening.clone());
    }
    fn invalidate_aliases(&mut self, failed: &Asset) {
        if let Some(p) = self.passive.as_mut().filter(|p| p.asset.as_ref().is_some_and(|a| a.same_reader(failed))) {
            p.cancel.revoke(); p.asset.take(); p.error = Some("Recording source changed".into());
        }
        if let Some(p) = self.preview.as_mut().filter(|p| p.asset.as_ref().is_some_and(|a| a.same_reader(failed))) {
            p.stream.quiet(); p.opening.revoke(); p.asset.take(); p.mode = PreviewMode::Paused; p.scheduler = None;
        }
        if let Some(mut s) = self.ordinary.take() {
            if s.asset.as_ref().is_some_and(|a| a.same_reader(failed)) {
                s.stream.quiet(); s.opening.revoke(); s.asset.take(); s.wants = false; s.playing = false;
                s.error = Some("Recording source changed".into()); self.release_focus(&mut s); s.paused = Instant::now();
            }
            self.ordinary = Some(s);
        }
    }
    fn failure(&self, error: Error) { let _ = crate::application::feedback(None, error.to_string(), true); }
    fn rename(&mut self, before: Recording, after: Recording) -> Result<()> {
        // The storage terminal is the only authority for this rebind. A fresh
        // exact reader also handles provider copy-fallback without stale stamps.
        if let Some(mut s) = self.ordinary.take() {
            if same_recording(s.selected(), &before) {
                s.stream.quiet(); s.playing = false; s.asset.take(); s.opening.revoke();
                if let PreviewSource::Recording { selected, .. } = &mut s.input { *selected = after.clone(); }
                {
                    let mut gate = lock(&self.shared.gate);
                    if let Some(a) = gate.authority.as_mut().filter(|a| a.generation == s.generation) { a.id = recording_id(&after); }
                }
                let serial = lock(&self.shared.gate).serial;
                self.mint(&mut s, serial);
                self.reopen_saved(&mut s);
                if let Err(error) = self.present(&mut s) { self.saved_failure(&mut s, error); }
            }
            self.ordinary = Some(s);
        }
        if self.passive.as_ref().is_some_and(|p| p.input.saved().is_some_and(|r| same_recording(r, &before))) { self.passive.take(); }
        let mut gate = lock(&self.shared.gate);
        if let Some(start) = gate.pending.as_mut() {
            if let PreviewSource::Recording { selected, .. } = &mut start.input {
                if same_recording(selected, &before) { *selected = after; }
            }
        }
        Ok(())
    }
    fn publish(&mut self) {
        let (window, view, target) = {
            let g = lock(&self.shared.gate); (g.window, g.view, g.target.clone())
        };
        if let Some(p) = &mut self.passive {
            if p.asset.is_none() && p.cancel.alive() && Instant::now() >= p.deadline {
                p.cancel.revoke(); p.error = Some("Recording source did not respond in time".into());
            }
        }
        if let Some(s) = &self.ordinary {
            if let Some(proof) = s.detail.filter(|proof| proof.owner == s.detail_owner() &&
                lock(&self.shared.gate).detail_live(*proof, &recording_id(s.selected()))) {
                self.shared.publish(proof.key.window, UiProof::Recording(proof), Update::Playback(Playback {
                    target: recording_id(s.selected()), duration: s.asset.as_ref().map_or(0., |a| a.layout.duration),
                    trim_duration: trim_duration(s.asset.as_ref()),
                    position: s.stream.position(), playing: s.playing, prepared: s.asset.is_some(),
                    waveform: s.waveform.clone(), error: s.error.clone(),
                }));
            }
        }
        if let Some(p) = &self.passive {
            if p.window == window && p.view == view && target.as_ref() == p.input.saved().map(recording_id).as_ref() &&
                self.ordinary.as_ref().is_none_or(|s| target.as_ref() != Some(&recording_id(s.selected()))) {
                self.shared.publish(p.window, UiProof::Recording(p.detail()), Update::Playback(Playback {
                    target: p.input.saved().map(recording_id).expect("saved preparation"), duration: p.asset.as_ref().map_or(0., |a| a.layout.duration),
                    trim_duration: trim_duration(p.asset.as_ref()),
                    position: p.position, playing: false, prepared: p.asset.is_some(), waveform: p.waveform.clone(), error: p.error.clone(),
                }));
            }
        }
        if let Some(p) = &self.preview {
            self.shared.publish(p.key.window, UiProof::Preview(p.key.epoch, p.key.queue.clone(), p.key.view), Update::Preview(PreviewState {
                target: p.key.target.clone(), position: p.stream.position(),
                playing: p.stream.output.as_ref().is_some_and(|o| o.started) && lock(&self.shared.gate).queue_live(&p.key),
                error: p.error.clone(),
            }));
        }
        let retire = self.ordinary.as_ref().is_some_and(|s| !s.wants && s.paused.elapsed() >= PAUSED_TIMEOUT &&
            self.preview.as_ref().is_none_or(|p| p.ordinary != Some((s.instance, s.generation)) || matches!(p.mode, PreviewMode::Paused)));
        if retire {
            self.retained = self.ordinary.as_ref().map(|s|(s.input.clone(),s.stream.position()));
            self.retire_saved(true);
        }
    }
}
