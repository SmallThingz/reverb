//! One process-owned incident stream. A window submits an owned occurrence snapshot;
//! closing it cannot cancel an accepted durable mutation or select a newer occurrence.
use crate::{
    application, bridge::{self, Error, Result}, dispatch,
    incident_platform::{AndroidIncidents, elapsed_ms, wall_ms}, platform::Platform, window,
};
use jni::{JNIEnv, objects::{GlobalRef, JObject}};
use reverb_core::incidents::*;
use reverb_ui::{Action, Incident, IncidentId, IncidentsData, Update};
use std::{
    collections::{BTreeMap, BTreeSet}, io,
    sync::{Arc, Mutex, mpsc::{self, Receiver, Sender}},
    thread, time::{Duration, Instant},
};

type Store = RecordingIncidentStore<AndroidIncidents>;
const POLL: Duration = Duration::from_secs(1);
const PROBE_DISPLAY: Duration = Duration::from_secs(2);
const PENDING_EVIDENCE: Duration = Duration::from_secs(2);
const FIRST_RETRY: Duration = Duration::from_millis(250);
const MAX_RETRY: Duration = Duration::from_secs(30);

enum Command {
    Refresh,
    Visible(i64, bool),
    Mutate { window: i64, request: u64, mutation: HistoryMutation },
    Unexpected(String),
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct Stamp { revision: u64, generation: u64 }
struct Frame {
    stamp: Stamp,
    data: IncidentsData,
}
#[derive(Default)]
struct Delivery {
    generation: u64,
    pending: Option<Frame>,
    posted: bool,
}
impl Delivery {
    fn invalidate(&mut self) -> Result<()> {
        self.generation = self.generation.checked_add(1)
            .ok_or_else(|| Error::Unavailable("Incident display generation exhausted".into()))?;
        Ok(())
    }
}

#[derive(Clone)]
pub struct IncidentRuntime {
    send: Sender<Command>,
    delivery: Arc<Mutex<Delivery>>,
}
impl IncidentRuntime {
    pub fn start(platform: Arc<Platform>, store: Arc<Store>) -> Result<Self> {
        let (send, receive) = mpsc::channel();
        let delivery = Arc::new(Mutex::new(Delivery::default()));
        let worker_delivery = delivery.clone();
        thread::Builder::new().name("reverb-incident-history".into())
            .spawn(move || run(platform, store, worker_delivery, receive))?;
        Ok(Self { send, delivery })
    }

    fn send(&self, command: Command) -> Result<()> {
        self.send.send(command).map_err(|_| Error::Unavailable("Incident history worker stopped".into()))
    }
    pub fn refresh(&self) -> Result<()> { self.send(Command::Refresh) }
    /// Invalidate before returning from the platform configuration callback, so even an
    /// already posted main delivery cannot apply a frame formatted for the previous input.
    pub fn display_changed(&self) -> Result<()> {
        self.delivery.lock().unwrap_or_else(|e| e.into_inner()).invalidate()?;
        self.refresh()
    }
    pub fn unexpected(&self, message: &str) -> Result<()> {
        self.send(Command::Unexpected(message.to_owned()))
    }
    pub fn detach(&self, window: i64) -> Result<()> {
        self.send(Command::Visible(window, false))
    }
    pub fn submit(&self, window: i64, action: Action) -> Result<()> {
        let (request, mutation) = match action {
            Action::IncidentsVisible(visible) => return self.send(Command::Visible(window, visible)),
            Action::RefreshIncidents => return self.refresh(),
            Action::MarkIncident { request, target } =>
                (request, HistoryMutation::Toggle { incident: Arc::unwrap_or_clone(target), at_ms: wall_ms() }),
            Action::DeleteIncidents { request, targets } =>
                (request, HistoryMutation::Delete(targets.into_iter().map(Arc::unwrap_or_clone).collect())),
            _ => return Err(Error::Invalid("Action does not belong to incident history".into())),
        };
        // The caller is still inside the UI action callback. The process now owns the
        // exact target(s), even if the window disappears before the worker receives them.
        self.send(Command::Mutate { window, request, mutation })
    }
}

struct Prepared {
    stamp: Stamp,
    rows: Arc<[Incident]>,
    live: Vec<(usize, IncidentOccurrence)>,
}
impl Prepared {
    fn new(stamp: Stamp, presentation: IncidentHistoryPresentation, formatter: &Formatter) -> Self {
        let mut rows = Vec::new();
        let mut live = Vec::new();
        for day in presentation.days {
            for group in day.groups {
                for row in group.occurrences {
                    let mut detail = vec![row.time_label.clone(), row.process_label.clone()];
                    if let Some(ended) = &row.ended {
                        detail.push(formatter.template("incident_occurrence_end", ended));
                    }
                    detail.extend([&row.runtime, &row.age, &row.cause].into_iter()
                        .filter(|line| !line.is_empty()).cloned());
                    detail.extend(row.description.iter().cloned());
                    let copy_text = copy_text(&day.label, &group.title, &detail);
                    if row.ongoing_elapsed_start.is_some() { live.push((rows.len(), row.clone())); }
                    let checked = row.incident.acknowledged();
                    rows.push(Incident {
                        id: IncidentId(row.key), day: day.label.clone(), topic: group.title.clone(), message: row.summary,
                        day_epoch: day.epoch_day, topic_key: group.key.clone(), target: Arc::new(row.incident),
                        detail, copy_text, checked,
                    });
                }
            }
        }
        Self { stamp, rows: rows.into(), live }
    }

    fn frame(&self, formatter: &Formatter, elapsed: i64, retrying: bool) -> Frame {
        let rows = if self.live.is_empty() {
            self.rows.clone()
        } else {
            // Static strings and identities were prepared once; only live labels change.
            let mut rows = self.rows.to_vec();
            for (index, occurrence) in &self.live {
                if let Some(label) = occurrence.ongoing_label_at(elapsed, formatter) {
                    let row = &mut rows[*index];
                    row.detail[0] = label;
                    row.copy_text = copy_text(&row.day, &row.topic, &row.detail);
                }
            }
            rows.into()
        };
        Frame {
            stamp: self.stamp,
            data: IncidentsData { revision: self.stamp.revision, rows, loaded: true, retrying },
        }
    }
}
fn copy_text(day: &str, topic: &str, detail: &[String]) -> String {
    format!("{day}\n{topic}\n{}", detail.join("\n"))
}

fn current_stamp(store: &Store, delivery: &Mutex<Delivery>) -> Stamp {
    let delivery = delivery.lock().unwrap_or_else(|e| e.into_inner());
    Stamp { revision: store.revision(), generation: delivery.generation }
}

fn post_pending(platform: &Platform, store: &Arc<Store>, delivery: &Arc<Mutex<Delivery>>) -> Result<()> {
    {
        let mut state = delivery.lock().unwrap_or_else(|e| e.into_inner());
        if state.posted || state.pending.is_none() { return Ok(()); }
        state.posted = true;
    }
    let target = delivery.clone();
    let store = store.clone();
    let posted = platform.with_env(|env| {
        dispatch::post(platform, env, 0, move |env| deliver_pending(env, &store, &target)).map(|_| ())
    });
    if posted.is_err() {
        // A failed enqueue does not drop the desired frame. A later worker pass posts
        // it (or its newer replacement). If already consumed, there is nothing to replay.
        delivery.lock().unwrap_or_else(|e| e.into_inner()).posted = false;
    }
    posted
}

fn deliver_pending(env: &mut JNIEnv<'_>, store: &Store, delivery: &Mutex<Delivery>) -> Result<()> {
    let now = Platform::uptime(env);
    let mut ready = Vec::new();
    let mut failure = None;
    {
        let mut state = delivery.lock().unwrap_or_else(|e| e.into_inner());
        state.posted = false;
        let now = now?; // retain pending if main cannot sample its UI clock
        let Some(frame) = state.pending.take() else { return Ok(()); };
        if frame.stamp.generation != state.generation || frame.stamp.revision != store.revision() {
            return Ok(());
        }
        for window in window::all() {
            let Ok(mut ui) = window.ui.lock() else {
                failure.get_or_insert_with(|| Error::Unavailable("window state poisoned".into()));
                continue;
            };
            if frame.stamp.revision != store.revision() { break; }
            // Each row carries its exact target. Do not dispatch actions while
            // holding the UI or delivery lock.
            let result = ui.update(Update::Incidents(frame.data.clone()), now);
            drop(ui);
            ready.push((window, result));
        }
    }
    for (window, result) in ready {
        if window::get(window.token).is_none() { continue; }
        let result = window.deliver(env, result);
        if let Err(error) = bridge::normalize_pending(env, result) { failure.get_or_insert(error); }
    }
    failure.map_or(Ok(()), Err)
}

fn run(platform: Arc<Platform>, store: Arc<Store>, delivery: Arc<Mutex<Delivery>>, receive: Receiver<Command>) {
    let mut visible = BTreeSet::new();
    let mut formatter: Option<(u64, Formatter)> = None;
    let mut prepared: Option<Prepared> = None;
    let mut seen = None;
    let mut read_at = None;
    let mut backoff = FIRST_RETRY;
    let mut retrying = false;
    let mut publish = true;
    let mut probe_at = Instant::now();
    let mut live_at = probe_at;
    let mut post_at = probe_at;
    let mut post_backoff = FIRST_RETRY;

    loop {
        if Instant::now() >= probe_at {
            // Also catch timezone changes that arrive without onConfigurationChanged.
            // Observing unchanged inputs never invalidates the disk snapshot.
            if let Some((generation, format)) = &formatter {
                if !window::all().is_empty() {
                    match platform.with_env(|env| DisplayInputs::sample(env).map(|(inputs, _, _)| inputs)) {
                        Ok(inputs) if inputs != format.inputs => {
                            let invalidated = {
                                let mut state = delivery.lock().unwrap_or_else(|e| e.into_inner());
                                if *generation == state.generation { state.invalidate() } else { Ok(()) }
                            };
                            if let Err(error) = invalidated { log(&platform, &error.to_string()); }
                        }
                        Err(error) => log(&platform, &format!("Incident display inputs: {error}")),
                        _ => {}
                    }
                }
            }
            probe_at = Instant::now() + PROBE_DISPLAY;
        }

        let stamp = current_stamp(&store, &delivery);
        if seen != Some(stamp) {
            seen = Some(stamp);
            read_at = Some(Instant::now());
            backoff = FIRST_RETRY;
            publish = true;
        }
        if read_at.is_some_and(|at| Instant::now() >= at) {
            let result = store.read_history().and_then(|snapshot| {
                if snapshot.revision != stamp.revision || current_stamp(&store, &delivery) != stamp {
                    return Ok(None);
                }
                let evidence = snapshot.pending_capture_evidence || snapshot.pending_app_evidence;
                if prepared.as_ref().is_none_or(|history| history.stamp != stamp) {
                    if formatter.as_ref().is_none_or(|(generation, _)| *generation != stamp.generation) {
                        formatter = Some((stamp.generation, Formatter::new(platform.clone()).map_err(as_io)?));
                    }
                    let format = &mut formatter.as_mut().expect("incident formatter prepared").1;
                    let history = prepare_incident_history(&snapshot, format)?;
                    prepared = Some(Prepared::new(stamp, history, format));
                    publish = true;
                }
                Ok(Some(evidence))
            });
            if current_stamp(&store, &delivery) == stamp {
                match result {
                    Ok(Some(evidence)) => {
                        publish |= retrying;
                        retrying = false;
                        backoff = FIRST_RETRY;
                        read_at = evidence.then(|| Instant::now() + PENDING_EVIDENCE);
                    }
                    Ok(None) => {} // read stamp retired; retry the new input on the next pass
                    Err(error) => {
                        log(&platform, &format!("Incident recovery: {error}"));
                        publish |= !retrying;
                        retrying = true;
                        read_at = Some(Instant::now() + backoff);
                        backoff = (backoff * 2).min(MAX_RETRY);
                    }
                }
            }
        }

        let history = prepared.as_ref().filter(|history| history.stamp == stamp);
        let ticking = !visible.is_empty() && history.is_some_and(|history| !history.live.is_empty());
        if (publish || (ticking && Instant::now() >= live_at)) && current_stamp(&store, &delivery) == stamp {
            let frame = if let (Some(history), Some((_, format))) = (history, &formatter) {
                history.frame(format, elapsed_ms(), retrying)
            } else {
                Frame {
                    stamp,
                    data: IncidentsData { revision: stamp.revision, retrying, ..IncidentsData::default() },
                }
            };
            delivery.lock().unwrap_or_else(|e| e.into_inner()).pending = Some(frame);
            publish = false;
            live_at = Instant::now() + POLL;
        }
        if Instant::now() >= post_at {
            match post_pending(&platform, &store, &delivery) {
                Ok(()) => post_backoff = FIRST_RETRY,
                Err(error) => {
                    log(&platform, &format!("Incident delivery: {error}"));
                    post_at = Instant::now() + post_backoff;
                    post_backoff = (post_backoff * 2).min(MAX_RETRY);
                }
            }
        }

        let now = Instant::now();
        let mut wake = (now + POLL).min(probe_at);
        if let Some(at) = read_at { wake = wake.min(at); }
        if ticking { wake = wake.min(live_at); }
        if post_at > now { wake = wake.min(post_at); }
        let failed = match receive.recv_timeout(wake.saturating_duration_since(now)) {
            Ok(Command::Refresh) => { publish = true; probe_at = Instant::now(); false }
            Ok(Command::Visible(owner, true)) => {
                if window::get(owner).is_some() { visible.insert(owner); }
                publish = true;
                probe_at = Instant::now();
                false
            }
            Ok(Command::Visible(owner, false)) => { visible.remove(&owner); false }
            Ok(Command::Unexpected(text)) => match store.record_unexpected_error(&text) {
                Ok(()) => false,
                Err(error) => { log(&platform, &format!("Incident persistence: {error}")); true }
            },
            Ok(Command::Mutate { window, request, mutation }) => {
                // Durability failure may already have published. Never replay a toggle.
                let result = store.apply_history_mutation(mutation).map(|_| ()).map_err(|e| e.to_string());
                let failed = result.is_err();
                if let Err(error) = application::settle_request(window, request, result) {
                    log(&platform, &error.to_string());
                }
                failed
            }
            Err(mpsc::RecvTimeoutError::Timeout) => false,
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
        };
        if failed {
            // Reconcile a failed transaction even when it failed before signaling a revision.
            let retry_at = Instant::now() + FIRST_RETRY;
            if !retrying { read_at = Some(read_at.map_or(retry_at, |at| at.min(retry_at))); }
        }
    }
}
fn log(platform:&Platform,text:&str){let _=platform.with_env(|env|{bridge::log(env,6,text);Ok(())});}
fn as_io(error:Error)->io::Error{io::Error::other(error.to_string())}
#[derive(PartialEq, Eq)]
struct DisplayInputs { locale: String, zone: String }
impl DisplayInputs {
    fn sample<'j>(env: &mut JNIEnv<'j>) -> Result<(Self, JObject<'j>, JObject<'j>)> {
        let zone = env.call_static_method("java/time/ZoneId", "systemDefault", "()Ljava/time/ZoneId;", &[])?.l()?;
        let locale = env.call_static_method("java/util/Locale", "getDefault", "()Ljava/util/Locale;", &[])?.l()?;
        let tag = env.call_method(&locale, "toLanguageTag", "()Ljava/lang/String;", &[])?.l()?;
        let id = env.call_method(&zone, "getId", "()Ljava/lang/String;", &[])?.l()?;
        let inputs = Self { locale: bridge::string(env, tag)?, zone: bridge::string(env, id)? };
        Ok((inputs, locale, zone))
    }
}
struct Formatter{platform:Arc<Platform>,inputs:DisplayInputs,date:GlobalRef,clock:GlobalRef,day:GlobalRef,zone:GlobalRef,labels:BTreeMap<&'static str,String>}
impl Formatter{
    fn new(platform:Arc<Platform>)->Result<Self>{
        let(inputs,date,clock,day,zone,labels)=platform.with_env(|env|{
            let(inputs,locale,zone)=DisplayInputs::sample(env)?;
            let make=|env:&mut JNIEnv<'_>,pattern:&str|->Result<GlobalRef>{
                let pattern=env.new_string(pattern)?;
                let format=env.call_static_method("java/time/format/DateTimeFormatter","ofPattern","(Ljava/lang/String;Ljava/util/Locale;)Ljava/time/format/DateTimeFormatter;",&[(&pattern).into(),(&locale).into()])?.l()?;
                bridge::global(env,&format)
            };
            let mut labels=BTreeMap::new();
            for name in ["incident_occurrence_pending_recovery","incident_duration_unknown","incident_pid_unknown","incident_shutdown_heading","incident_error_heading","incident_input_heading","incident_process_age","incident_occurrence_end","incident_occurrence_ongoing"]{
                labels.insert(name,platform.text(env,name)?);
            }
            Ok((inputs,make(env,"EEE, d MMM yyyy")?,make(env,"h:mm:ss a")?,make(env,"EEEE, d MMM yy")?,bridge::global(env,&zone)?,labels))
        })?;Ok(Self{platform,inputs,date,clock,day,zone,labels})
    }
    fn label(&self,name:&str)->String{self.labels.get(name).cloned().unwrap_or_default()}
    fn template(&self,name:&str,value:&str)->String{self.label(name).replace("%1$s",value).replace("%s",value)}
    fn format(env:&mut JNIEnv<'_>,formatter:&GlobalRef,value:&JObject<'_>)->Result<String>{
        let result=env.call_method(formatter.as_obj(),"format","(Ljava/time/temporal/TemporalAccessor;)Ljava/lang/String;",&[value.into()])?.l()?;bridge::string(env,result)
    }
}
impl IncidentFormatter for Formatter{
    fn local_time(&mut self,wall_ms:i64)->io::Result<IncidentLocalTime>{self.platform.with_env(|env|{
        let instant=env.call_static_method("java/time/Instant","ofEpochMilli","(J)Ljava/time/Instant;",&[wall_ms.into()])?.l()?;
        let local=env.call_method(instant,"atZone","(Ljava/time/ZoneId;)Ljava/time/ZonedDateTime;",&[self.zone.as_obj().into()])?.l()?;
        let date=env.call_method(&local,"toLocalDate","()Ljava/time/LocalDate;",&[])?.l()?;
        Ok(IncidentLocalTime{epoch_day:env.call_method(date,"toEpochDay","()J",&[])?.j()?,date:Self::format(env,&self.date,&local)?,time:Self::format(env,&self.clock,&local)?})
    }).map_err(as_io)}
    fn day_title(&mut self,epoch_day:i64)->io::Result<String>{self.platform.with_env(|env|{
        let date=env.call_static_method("java/time/LocalDate","ofEpochDay","(J)Ljava/time/LocalDate;",&[epoch_day.into()])?.l()?;Self::format(env,&self.day,&date)
    }).map_err(as_io)}
    fn text(&self,label:IncidentText)->String{self.label(match label{IncidentText::AwaitingCaptureResume=>"incident_occurrence_pending_recovery",IncidentText::UnknownDuration=>"incident_duration_unknown",IncidentText::PidUnknown=>"incident_pid_unknown",IncidentText::UnexpectedShutdown=>"incident_shutdown_heading",IncidentText::UnexpectedError=>"incident_error_heading",IncidentText::MicrophoneInput=>"incident_input_heading"})}
    fn process_age(&self,age:&str)->String{self.template("incident_process_age",age)}
    fn ongoing(&self,duration:&str)->String{self.template("incident_occurrence_ongoing",duration)}
}
