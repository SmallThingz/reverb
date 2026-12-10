//! Process integration. Windows own presentation; these queues own accepted work.
//! Platform foreground admission is synchronous, while storage and audio never run
//! on the main looper. Every callback carries its originating capture generation.
use crate::{bridge::{self,Error,Result},platform::Platform,preferences::AndroidPreferences,
    incident_platform::AndroidIncidents,incident_ui::IncidentRuntime,capture::{CaptureRuntime,CaptureCommand,CaptureEvent,CaptureReply,CaptureSnapshot,StopReason},
    service::{self,Payload,AcceptedWork},window,dispatch};
use jni::{JNIEnv,objects::JObject};
use reverb_core::{preferences::{self as prefs,RecorderPreferences,RecorderConfiguration},incidents::RecordingIncidentStore,storage::RangeLease};
use reverb_ui::{Action,Update,Buffer,Timeline,Selection,TimelineData,Waveform,Feedback,Progress};
use std::{collections::{BTreeMap,BTreeSet,VecDeque},sync::{Arc,Mutex,OnceLock,mpsc,atomic::{AtomicBool,AtomicU8,AtomicU64,Ordering}},thread,time::{Duration,Instant}};

pub type Preferences=RecorderPreferences<Arc<AndroidPreferences>>;
pub type Incidents=RecordingIncidentStore<AndroidIncidents>;
pub struct Environment{pub platform:Arc<Platform>,pub prefs:Arc<Preferences>,pub incidents:Arc<Incidents>}
static ENVIRONMENT:OnceLock<Arc<Environment>>=OnceLock::new();
static APPLICATION:OnceLock<Arc<Application>>=OnceLock::new();
static COMMITTED_THEME:AtomicU8=AtomicU8::new(0);
pub fn committed_theme()->reverb_ui::Theme{match COMMITTED_THEME.load(Ordering::Acquire){1=>reverb_ui::Theme::Light,2=>reverb_ui::Theme::Dark,_=>reverb_ui::Theme::System}}
fn remember_theme(theme:reverb_ui::Theme){COMMITTED_THEME.store(match theme{reverb_ui::Theme::System=>0,reverb_ui::Theme::Light=>1,reverb_ui::Theme::Dark=>2},Ordering::Release);}
struct Application{send:mpsc::Sender<Event>,sticky:AtomicBool,feedback:AtomicU64,diagnostics:Mutex<String>,
    ingress:Mutex<Ingress>,feedback_queue:Mutex<VecDeque<Feedback>>,feedback_dirty:AtomicBool,feedback_posted:AtomicBool,library_start:AtomicBool,history:OnceLock<IncidentRuntime>}
struct FeedbackAttempt{owner:Arc<Application>,complete:bool}
impl Drop for FeedbackAttempt{fn drop(&mut self){
    if !self.complete{self.owner.feedback_dirty.store(true,Ordering::Release);}
    self.owner.feedback_posted.store(false,Ordering::Release);
}}
#[derive(Default)]
struct Ingress{
    boot:Option<BootCapture>,
    startup_pending:Option<bool>,startup_finish:Option<(i64,u64)>,startup_posted:bool,startup_dirty:bool,
    leases:BTreeMap<(i64,u64),TimelineOwner>,output:Option<ExportConfiguration>,output_error:Option<String>,
    calibration_episodes:BTreeMap<(i64,u64),CalibrationEpisode>,calibration_sequence:u64,output_revision:u64,
    desired:BTreeMap<i64,(bool,bool)>,visualizers:BTreeMap<i64,AppliedPresence>,
    authority:Option<CaptureStamp>,latest_capture:Option<(u64,Option<u64>,CaptureSnapshot)>,blob:Option<BlobDelivery>,blob_pending:bool,
    capture_updates:BTreeMap<i64,CaptureDelivery>,capture_posted:bool,
    capture:Option<Arc<CaptureRuntime>>,capture_epoch:u64,capture_revision:u64,capture_retiring:bool,retirement:Option<(u64,u64)>,attached_instance:Option<u64>,service_instance:Option<u64>,retired_instance:u64,
    revoked:BTreeMap<(i64,u64),String>,clear_cancellations:BTreeMap<(i64,u64),Arc<AtomicBool>>,
}
#[derive(Clone,Copy,PartialEq,Eq)]
struct CaptureStamp{epoch:u64,instance:u64,generation:u64,continuity:u64,input_epoch:u64,slot:Buffer}
#[derive(Clone,Copy,PartialEq,Eq)]
struct AppliedPresence{status:crate::capture_binding::BindingStatus,token:u64,foreground:bool,visualize:bool}
struct BlobDelivery{window:i64,lease:AppliedPresence,registration_epoch:u64,stamp:CaptureStamp,frame:reverb_ui::BlobFrame}
#[derive(Clone,Copy,PartialEq,Eq)]
struct BootProof{generation:u64,continuity:u64,input_epoch:u64,intent_revision:u64}
#[derive(Clone)]
struct BootCapture{request:u64,epoch:u64,instance:u64,admission:crate::boot::Admission,proof:Option<BootProof>}
struct CaptureDelivery{epoch:u64,status:crate::capture_binding::BindingStatus,value:reverb_ui::Capture}
#[derive(Clone)]
struct ExportConfiguration{config:RecorderConfiguration,destination:Option<String>}
impl ExportConfiguration{
    fn read(environment:&Environment,snapshot:Option<CaptureSnapshot>)->Result<Self>{
        // Read output preferences and destination from one committed transaction. The
        // current capture geometry includes a device's negotiated input fallback.
        let value=environment.prefs.read_settings()?.snapshot;
        let mut input=prefs::AudioInput{
            rate:value.sample_rate,sample_format:value.sample_format,
            channel:value.channel.ok_or_else(||unavailable("Output channels unavailable"))?,
            source:value.source.ok_or_else(||unavailable("Output source unavailable"))?,
            route:value.route.ok_or_else(||unavailable("Output route unavailable"))?,
        };
        if let Some(snapshot)=snapshot.filter(|snapshot|snapshot.ready){
            input.rate=i32::try_from(snapshot.format.sample_rate).map_err(|_|unavailable("Output rate overflow"))?;
            input.channel=match snapshot.format.channels{1=>prefs::ChannelMode::Mono,2=>prefs::ChannelMode::Stereo,_=>return Err(unavailable("Unsupported output channel count"))};
            input.sample_format=match snapshot.format.encoding{
                reverb_core::audio::SampleEncoding::U8=>prefs::PcmSampleFormat::Pcm8,
                reverb_core::audio::SampleEncoding::I16=>prefs::PcmSampleFormat::Pcm16,
                reverb_core::audio::SampleEncoding::F32=>prefs::PcmSampleFormat::Float,
            };
        }
        let config=RecorderConfiguration{input,
            output_format:value.format.ok_or_else(||unavailable("Output format unavailable"))?,
            output_codec:value.codec.ok_or_else(||unavailable("Output codec unavailable"))?,
            theme:value.theme,flac_compression:value.flac_compression,
            quick_save_enabled:value.quick_save_enabled,quick_save_seconds:value.quick_save_seconds,
            auto_start_after_restart:value.auto_start};
        let result=Self{config,destination:value.export_tree};result.limit()?;Ok(result)
    }
    fn with_applied(mut self,applied:crate::capture::AppliedCaptureConfiguration)->Result<Self>{
        self.config.input=applied.input;self.config.output_format=applied.output_format;
        self.config.output_codec=applied.output_codec;self.config.flac_compression=applied.flac_compression;
        self.config.quick_save_enabled=applied.quick_save_enabled;self.config.quick_save_seconds=applied.quick_save_seconds;
        self.limit()?;Ok(self)
    }
    fn limit(&self)->Result<f64>{
        let frames=prefs::export_frame_limit(self.config.output_format,self.config.input);
        if frames<=0||self.config.input.rate<=0{return Err(unavailable("Invalid export geometry"))}
        if self.config.output_format==prefs::ExportFormat::Flac&&
            (self.config.input.sample_format!=prefs::PcmSampleFormat::Pcm16||self.config.input.rate>384_000){
            return Err(unavailable("FLAC requires supported PCM16 capture"))
        }
        Ok(frames as f64/f64::from(self.config.input.rate))
    }
    fn selection(&self,selection:Selection,duration:f64)->Result<Selection>{
        if !duration.is_finite()||duration<=0.||!selection.start.is_finite()||!selection.end.is_finite()||
            selection.start<0.||selection.end<=selection.start||selection.start>=duration{
            return Err(unavailable("Invalid export range"))
        }
        let end=selection.end.min(duration);
        let start=selection.start.max(end-self.limit()?).max(0.);
        if start>=end{return Err(unavailable("No audio to export"))}
        Ok(Selection{start,end,edge:selection.edge})
    }
    fn validate_selected(&self,parent:&RangeLease,selection:Selection)->Result<()>{
        if self.config.output_format!=prefs::ExportFormat::Flac{return Ok(())}
        // FLAC cannot normalize retained mixed/float/PCM8 input. Only the selected
        // interval matters: incompatible audio before a valid suffix is irrelevant.
        let input=self.config.input;
        for segment in parent.segments().iter().filter(|segment|
            segment.timeline_end_seconds>selection.start&&segment.timeline_start_seconds<selection.end){
            let format=segment.format();
            if format.encoding!=reverb_core::audio::SampleEncoding::I16||
                i64::from(format.sample_rate)!=i64::from(input.rate)||
                i32::from(format.channels)!=input.channel.channels(){
                return Err(unavailable("Selected retained audio does not match the FLAC output configuration"))
            }
        }
        Ok(())
    }
}
enum Event{
    Ui(i64,Action),Attach(i64),Detach(i64),Configuration,Trim(i32),
    ServiceCreated(u64),ServiceWork(AcceptedWork),ServiceEnded(u64,bool,Option<(u64,Result<mpsc::Receiver<Result<CaptureReply>>>)>),
    Capture(u64,u64,CaptureEvent),
    Reply(u64,Purpose,Result<CaptureReply>),
    Unexpected(String),CleanupFeedback{resource:&'static str,fallback:&'static str},SettingsCommitted(bool),SettingsEvent(crate::settings::SettingsEvent),
    BindingChanged(i64,crate::capture_binding::BindingStatus),
    LibraryReady,
    Checkpoint(mpsc::Receiver<Result<CaptureReply>>),RetentionDeclined(u64,u64),CalibrationGesture(i64,u64),
    ProtectionLost(u64,Vec<i64>,String),
}
enum Purpose{
    Silent,Action{window:i64,request:u64,service:Option<(i64,u64)>},
    CalibrationStarted(u64),
    CalibrationControl(u64),
    BootResume{receipt:(i64,u64),admission:crate::boot::Admission},
    Retention{receipt:(i64,u64),generation:u64},
    Teardown(u64),
    Timeline{window:i64,request:u64,buffer:Buffer,instance:u64,output:ExportConfiguration},
    QuickSave{buffer:Option<Buffer>,seconds:Option<u32>,service:(i64,u64)},
    QuickPinned{service:(i64,u64),buffer:Buffer,seconds:u32,output:ExportConfiguration},
    Clear{window:i64,request:u64,buffer:Buffer,service:(i64,u64)},
}
#[derive(Clone)]
struct TimelineOwner{buffer:Buffer,lease:Arc<RangeLease>,output:ExportConfiguration}
struct TimelineDelivery{window:i64,request:u64,buffer:Buffer,epoch:u64,instance:Option<u64>,output:Option<ExportConfiguration>,result:std::result::Result<Option<RangeLease>,String>}
struct TerminalDelivery{window:i64,update:Update,failure:Option<String>}
struct RepositoryTerminal{window:i64,request:u64,opened:bool}
impl Drop for RepositoryTerminal{fn drop(&mut self){enqueue_terminal(self.window,Update::RepositoryOpened{request:self.request,opened:self.opened},None);}}
struct TerminalPost{delivery:Option<TerminalDelivery>,posting:bool,retry_at:Instant,backoff:Duration}
struct TerminalAttempt(Arc<Mutex<TerminalPost>>);
impl Drop for TerminalAttempt{fn drop(&mut self){retry_terminal(&self.0);}}
static TERMINALS:OnceLock<Mutex<VecDeque<Arc<Mutex<TerminalPost>>>>>=OnceLock::new();
struct TimelinePost{delivery:Option<TimelineDelivery>,posting:bool,retry_at:Instant,backoff:Duration}
struct TimelineAttempt(Arc<Mutex<TimelinePost>>);
impl Drop for TimelineAttempt{fn drop(&mut self){retry_timeline(&self.0);}}
struct CalibrationEpisode{id:u64,at_nanos:u64,control:Option<crate::capture::CalibrationAction>,active:Option<(u64,u64)>,
    callback:Arc<Mutex<Option<crate::settings::CalibrationCompletion>>>}
struct CalibrationOwner{request:crate::settings::CalibrationRequest,completion:Option<crate::settings::CalibrationCompletion>,service:(i64,u64),failure:Option<Error>}
struct ClearOwner{id:u64,service:(i64,u64),buffer:Buffer}
#[derive(Clone,Copy)]
enum TurnStage{Local,PendingOwned,OfferingCapture{epoch:u64,instance:u64},ReplyOwned,
    CalibrationOffering{id:u64,epoch:u64,instance:u64},CalibrationOwned(u64),LibraryOwned,Releasing,Settled}
#[derive(Clone,Copy,PartialEq,Eq)]
enum TurnRoute{Request{window:i64,request:u64,export:bool},Boot,
    Calibration{window:i64,request:u64},Timeline{window:i64,request:u64,buffer:Buffer,epoch:u64,instance:Option<u64>},Repository{window:i64,request:u64},Background}
#[derive(Clone,Copy)]
struct TurnReceipt{key:Option<(i64,u64)>,route:TurnRoute,stage:TurnStage}
impl TurnReceipt{
    fn work(work:&AcceptedWork)->Self{
        let route=match &work.payload{
            Payload::Ui{window,action}=>TurnRoute::Request{window:*window,request:action_request(action).unwrap_or(0),export:matches!(action,Action::Export{..})},
            Payload::FrozenExport(payload)=>TurnRoute::Request{window:payload.window,request:payload.request,export:true},
            Payload::Calibration{request,..}=>TurnRoute::Calibration{window:request.token,request:request.request},
            Payload::BootResume(_)=>TurnRoute::Boot,_=>TurnRoute::Background,
        };Self{key:Some((work.ticket,work.instance)),route,stage:TurnStage::Local}
    }
    fn reply(epoch:u64,purpose:&Purpose)->Option<Self>{
        let(key,route,stage)=match purpose{
            Purpose::Action{window,request,service}=>(*service,if *window==0&&*request==0{TurnRoute::Background}else{TurnRoute::Request{window:*window,request:*request,export:false}},TurnStage::Local),
            Purpose::Clear{window,request,service,..}=>(Some(*service),TurnRoute::Request{window:*window,request:*request,export:false},TurnStage::Local),
            Purpose::BootResume{receipt,..}=>(Some(*receipt),TurnRoute::Boot,TurnStage::Local),
            Purpose::Retention{receipt,..}|Purpose::QuickSave{service:receipt,..}|Purpose::QuickPinned{service:receipt,..}=>(Some(*receipt),TurnRoute::Background,TurnStage::Local),
            Purpose::Timeline{window,request,buffer,instance,..}=>(None,TurnRoute::Timeline{window:*window,request:*request,buffer:*buffer,epoch,instance:Some(*instance)},TurnStage::Local),
            Purpose::CalibrationStarted(id)|Purpose::CalibrationControl(id)=>(None,TurnRoute::Background,TurnStage::CalibrationOwned(*id)),
            _=>return None,
        };Some(Self{key,route,stage})
    }
}
struct State{
    turn:Option<TurnReceipt>,panic_drains:VecDeque<TurnReceipt>,
    environment:Arc<Environment>,history:IncidentRuntime,capture:Option<Arc<CaptureRuntime>>,epoch:u64,
    snapshot:Option<CaptureSnapshot>,service:Option<u64>,windows:BTreeSet<i64>,
    presence:BTreeMap<i64,(bool,Option<Buffer>)>,bindings:BTreeMap<i64,AppliedPresence>,next_presence:u64,
    foreground_service:Option<u64>,
    connections:BTreeMap<i64,(u64,crate::capture_binding::BindingStatus,u64)>,next_connection:u64,
    clears:BTreeMap<(i64,u64),ClearOwner>,save:Option<Progress>,clear:Option<Progress>,clear_key:Option<(i64,u64)>,
    calibration_next:u64,calibrations:BTreeMap<u64,CalibrationOwner>,
    capture_closing:bool,pending_work:VecDeque<AcceptedWork>,
    capture_retry:Duration,capture_retry_at:Option<Instant>,attachment_retry:Option<(u64,u64,Instant,Duration)>,terminal_retry:Option<(u64,u64,bool,Instant,Duration)>,
    last_generation:u64,sample_revision:u64,
    replies:VecDeque<(u64,Purpose,mpsc::Receiver<Result<CaptureReply>>)>,
    timelines:VecDeque<Arc<Mutex<TimelinePost>>>,
    startup_retry:Instant,startup_backoff:Duration,library_retry:Instant,
}
fn boot_failure(reason:crate::capture::CaptureFailure)->crate::boot::Failure{
    use crate::capture::CaptureFailure as C;use crate::boot::Failure as B;
    match reason{C::MicrophonePermission=>B::MicrophonePermission,C::AudioInput=>B::AudioInput,C::NoWritableBuffer=>B::NoWritableBuffer,C::Persistence=>B::Unexpected}
}
fn retire_boot(epoch:u64,receipt:(i64,u64)){
    if let Some(owner)=APPLICATION.get(){let mut ingress=owner.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.boot.as_ref().is_some_and(|boot|boot.epoch==epoch&&boot.instance==receipt.1&&boot.request==receipt.0 as u64){ingress.boot=None;}}
}
fn unavailable(message:impl Into<String>)->Error{Error::Unavailable(message.into())}
fn app()->Result<&'static Arc<Application>>{APPLICATION.get().ok_or_else(||unavailable("Application owner unavailable"))}
fn send(event:Event)->Result<()>{app()?.send.send(event).map_err(|_|unavailable("Application work owner stopped"))}
pub fn preferences()->Option<Arc<Preferences>>{ENVIRONMENT.get().map(|e|e.prefs.clone())}
pub fn settings_controller()->Option<&'static crate::settings::SettingsController>{crate::settings_host::controller()}
pub fn eligible_bound_instance()->Option<u64>{
    let instance=service::running_instance()?;
    let candidates={let ingress=APPLICATION.get()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        ingress.visualizers.iter().filter(|(window,lease)|lease.foreground&&lease.status.instance==Some(instance)&&
            ingress.desired.get(window).is_some_and(|(foreground,_)|*foreground))
            .map(|(&window,lease)|(window,lease.status)).collect::<Vec<_>>()};
    candidates.into_iter().any(|(owner,status)|window::get(owner).is_some()&&crate::capture_binding::status(owner)==status).then_some(instance)
}
pub fn environment()->Result<Arc<Environment>>{ENVIRONMENT.get().cloned().ok_or_else(||unavailable("Application storage is still loading"))}

pub fn initialize(platform:Arc<Platform>,_env:&mut JNIEnv<'_>)->Result<()>{
    if APPLICATION.get().is_some(){return Ok(())}
    let(send,receive)=mpsc::channel();
    let owner=Arc::new(Application{send,sticky:AtomicBool::new(false),feedback:AtomicU64::new(0),diagnostics:Mutex::new("Initializing Rust process owners".into()),ingress:Mutex::new(Ingress::default()),feedback_queue:Mutex::new(VecDeque::new()),feedback_dirty:AtomicBool::new(false),feedback_posted:AtomicBool::new(false),library_start:AtomicBool::new(false),history:OnceLock::new()});
    let(start,started)=mpsc::sync_channel::<()>(1);let worker_owner=owner.clone();
    let spawned=thread::Builder::new().name("reverb-application".into()).spawn(move||{
        if started.recv().is_err(){crate::content_provider::library_attempt_failed("Application startup was cancelled".into());return}let owner=worker_owner;
        let mut bootstrap_delay=Duration::from_millis(250);
        let mut state=loop{
            let attempt=crate::process_errors::guard("Application bootstrap",||{
        let mut delay=Duration::from_millis(250);
        // Opening private stores is retryable; no input/action is replayed. Commands
        // already admitted remain queued until the same initialization succeeds.
        let environment=loop{
            if let Some(environment)=ENVIRONMENT.get(){break environment.clone()}
            let result=crate::process_errors::guard("Application storage initialization",||platform.with_env(|env|{
                let backend=Arc::new(AndroidPreferences::open(platform.clone(),env)?);
                let prefs=Arc::new(RecorderPreferences::open(backend,&platform.no_backup)?);
                let(identity,incident_platform)=AndroidIncidents::new(platform.clone(),env)?;
                let incidents=Arc::new(RecordingIncidentStore::open(&platform.no_backup,identity,incident_platform)?);
                Ok(Arc::new(Environment{platform:platform.clone(),prefs,incidents}))
            })).unwrap_or_else(||Err(unavailable("Application storage initialization panicked")));
            match result{Ok(value)=>break value,Err(error)=>{
                let message=format!("Initialize Reverb storage: {error}");crate::content_provider::library_attempt_failed(message.clone());log(&platform,&message);
                *owner.diagnostics.lock().unwrap_or_else(|e|e.into_inner())=message;
                thread::sleep(delay);delay=(delay*2).min(Duration::from_secs(30));
            }}
        };
        if ENVIRONMENT.get().is_none(){crate::process_errors::guard("Initial theme publication",||{
            if let Ok(config)=environment.prefs.configuration(){
                let theme=crate::mapping::ui_theme(config.theme);remember_theme(theme);
                let _=platform.with_env(|env|{crate::appearance::apply_launch_theme(env,&platform,theme);Ok(())});
            }
        });
        }
        let _=ENVIRONMENT.set(environment.clone());
        if let Err(error)=crate::process_errors::start_recovery(platform.clone(),environment.incidents.clone()){log(&platform,&error.to_string());}
        if let Err(error)=start_library(environment.clone()){log(&platform,&error.to_string());}
        let mut handler_delay=Duration::from_millis(250);
        loop{match crate::process_errors::guard("Process error handler installation",||platform.with_env(|env|crate::process_errors::install(&platform,env,environment.incidents.clone())))
            .unwrap_or_else(||Err(unavailable("Process error handler installation panicked"))){
            Ok(())=>break,Err(error)=>{log(&platform,&format!("Install process error handler: {error}"));
                thread::sleep(handler_delay);handler_delay=(handler_delay*2).min(Duration::from_secs(30));}
        }}
        if let Err(error)=crate::process_errors::start_recovery(platform.clone(),environment.incidents.clone()){log(&platform,&error.to_string());}
        if let Err(error)=start_library(environment.clone()){log(&platform,&error.to_string());}
        let mut delay=Duration::from_millis(250);
        loop{match crate::process_errors::guard("Application owner initialization",||State::open(environment.clone()))
            .unwrap_or_else(||Err(unavailable("Application owner initialization panicked"))){
            Ok(state)=>break state,
            Err(error)=>{
                let message=format!("Start Reverb process owners: {error}");log(&platform,&message);let _=feedback(None,message,true);
                thread::sleep(delay);delay=(delay*2).min(Duration::from_secs(30));
            }
        }}
            });
            if let Some(state)=attempt{break state}
            crate::content_provider::library_attempt_failed("Application bootstrap panicked".into());
            thread::sleep(bootstrap_delay);bootstrap_delay=(bootstrap_delay*2).min(Duration::from_secs(30));
        };
        let result=(||->Result<()>{
            loop{
                let received=match state.next_poll(){Some(wait)=>receive.recv_timeout(wait),
                    None=>receive.recv().map_err(|_|mpsc::RecvTimeoutError::Disconnected)};
                match received{
                    Ok(event)=>state.run_event(event),
                    Err(mpsc::RecvTimeoutError::Timeout)=>{},
                    Err(mpsc::RecvTimeoutError::Disconnected)=>break,
                }
                crate::process_errors::guard("Application reply polling",||state.receive_replies());
                crate::process_errors::guard("Application delivery maintenance",||{state.deliver_timelines();deliver_terminals();let _=flush_feedback();});
                if crate::process_errors::guard("Application owner maintenance",||state.maintain_startup()).is_none(){
                    crate::process_errors::guard("Application maintenance reconciliation",||state.reconcile_panicked_turn());
                }
                state.turn=None;
                crate::process_errors::guard("Application diagnostics",||{
                    *owner.diagnostics.lock().unwrap_or_else(|e|e.into_inner())=format!("Rust owner: capture epoch {}, service {:?}, windows {}, range leases {}, clears {}",
                        state.epoch,state.service,state.windows.len(),owner.ingress.lock().unwrap_or_else(|e|e.into_inner()).leases.len(),state.clears.len());
                });
            }
            Ok(())
        })();
        if let Err(error)=result{let message=format!("Start Reverb process owners: {error}");log(&platform,&message);let _=feedback(None,message,true);}
    });
    if let Err(error)=spawned{crate::content_provider::library_attempt_failed(error.to_string());return Err(error.into())}
    if APPLICATION.set(owner).is_err(){return Ok(())}
    if start.send(()).is_err(){crate::content_provider::library_attempt_failed("Application worker failed before initialization".into());return Err(unavailable("Application worker failed before initialization"))}
    Ok(())
}

pub fn submit(window:i64,action:Action)->Result<()>{
    // This call, made before the UI callback returns, is the ownership transfer.
    // It must never capture an Activity-owned coroutine or defer service admission.
    if let Some(controller)=settings_controller(){if controller.submit(window,&action)?{return Ok(())}}
    if let Action::Preview{target,selection,phase}=&action{
        if *phase==reverb_ui::PreviewPhase::Stop{return crate::playback::stop_target(window,target)}
        if let reverb_ui::PreviewPhase::End{gesture,cancelled:true,..}=phase{return crate::playback::cancel_gesture(window,target,*gesture)}
        if let Timeline::Buffer{slot,lease}=target{
            let held=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).leases.get(&(window,*lease))
                .filter(|held|held.buffer==*slot).cloned().ok_or_else(||unavailable("Range preview expired"))?;
            return crate::playback::buffer_preview(window,target.clone(),held.lease,*selection,*phase)
        }
        return crate::playback::submit(window,action)
    }
    if matches!(&action,Action::LibraryVisible(_)|Action::RefreshLibrary{..}|Action::Share(_)|Action::OpenExternal(_)|
        Action::Rename{..}|Action::Trim{..}|Action::DeleteRecordings{..}){
        // The facade owns synchronous reservation and exact rejection settlement.
        let _=crate::library::submit(window,action);return Ok(())
    }
    if matches!(&action,Action::PrepareRecording(_)|Action::PlayRecording(_)|Action::PauseRecording(_)|Action::TogglePlayback(_)|Action::Seek{..}){
        return crate::playback::submit(window,action)
    }
    if let Action::ReleaseTimeline(request)=&action{
        let retired=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).leases.remove(&(window,*request));
        drop(retired);return Ok(())
    }
    if matches!(&action,Action::IncidentsVisible(_)|Action::RefreshIncidents|Action::MarkIncident{..}|Action::DeleteIncidents{..}){
        let request=match &action{Action::MarkIncident{request,..}|Action::DeleteIncidents{request,..}=>Some(*request),_=>None};
        let accepted=app()?.history.get().ok_or_else(||unavailable("Incident owner is still loading")).and_then(|history|history.submit(window,action));
        return match accepted{Ok(())=>Ok(()),Err(error)=>if let Some(request)=request{settle_request(window,request,Err(error.to_string()))}else{Err(error)}}
    }
    if let Action::CaptureUi{foreground,visualizer}=&action{
        let desired=(*foreground,visualizer.is_some());
        let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.desired.insert(window,desired)!=Some(desired){ingress.visualizers.remove(&window);}
    }
    if let Action::Export{request,target:Timeline::Buffer{slot,lease},selection}=&action{
        let request=*request;
        // The callback claims an immutable parent, selection and output tuple before
        // any JNI handoff. Detach can remove only the unclaimed registry reference.
        let prepared=(||->Result<service::FrozenExport>{
            let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            let held=ingress.leases.get(&(window,*lease)).filter(|held|held.buffer==*slot)
                .ok_or_else(||unavailable("Range snapshot expired"))?;
            if let Some(error)=&ingress.output_error{return Err(unavailable(error.clone()))}
            let output=&held.output;
            let selection=output.selection(*selection,held.lease.duration_seconds)?;
            output.validate_selected(&held.lease,selection)?;
            let payload=service::FrozenExport{window,request,slot:*slot,parent:held.lease.clone(),selection,
                config:output.config.clone(),destination:output.destination.clone()};
            ingress.leases.remove(&(window,*lease));
            Ok(payload)
        })();
        let accepted=prepared.and_then(|payload|service::request(Payload::FrozenExport(payload)).map(|_|()));
        if let Err(error)=accepted{
            let retired={let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
                if ingress.leases.get(&(window,*lease)).is_some_and(|held|held.buffer==*slot){ingress.leases.remove(&(window,*lease))}else{None}};
            drop(retired);return export_rejected(window,request,None,error.to_string())
        }
        Ok(())
    }else if matches!(&action,Action::ToggleCapture{..}|Action::Clear{..}){
        let request=action_request(&action);
        match service::request(Payload::Ui{window,action}){
            Ok(_)=>Ok(()),Err(error)=>terminal(window,request.unwrap_or(0),None,Err(error.to_string())),
        }
    }else{send(Event::Ui(window,action))}
}
pub fn attach_window(window:i64)->Result<()>{send(Event::Attach(window))}
pub fn detach_window(window:i64)->Result<()>{
    if let Some(controller)=settings_controller(){controller.detach_window(window);}
    // Remove under the ingress lock; release potentially large held ranges outside it.
    let retired={let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        ingress.desired.remove(&window);ingress.visualizers.remove(&window);ingress.capture_updates.remove(&window);
        let keys:Vec<_>=ingress.leases.keys().filter(|(owner,_)|*owner==window).copied().collect();
        keys.into_iter().filter_map(|key|ingress.leases.remove(&key)).collect::<Vec<_>>()};
    drop(retired);send(Event::Detach(window))
}
pub fn configuration_changed()->Result<()>{
    // Invalidate formatted history before returning from Android's callback, not
    // when the process event happens to reach its worker.
    let presentation=presentation_changed();
    let queued=send(Event::Configuration);presentation.and(queued)
}
pub fn presentation_changed()->Result<()>{
    let history=APPLICATION.get().and_then(|owner|owner.history.get()).map_or(Ok(()),IncidentRuntime::display_changed);
    let library=crate::library::presentation_changed();history.and(library)
}
pub fn trim_memory(level:i32)->Result<()>{send(Event::Trim(level))}
pub fn service_created(instance:u64)->Result<()>{
    {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if instance<=ingress.retired_instance{return Ok(())}ingress.service_instance=Some(instance);}
    send(Event::ServiceCreated(instance))
}
pub fn service_work(work:AcceptedWork)->Result<()>{
    let Some(owner)=APPLICATION.get()else{return service_rejected(work,"Application owner unavailable".into())};
    match owner.send.send(Event::ServiceWork(work)){
        Ok(())=>Ok(()),
        Err(mpsc::SendError(Event::ServiceWork(work)))=>service_rejected(work,"Application work owner stopped".into()),
        Err(_)=>unreachable!("only ServiceWork submitted"),
    }
}
pub(crate) fn cleanup_feedback(resource:&'static str,fallback:&'static str)->Result<()>{
    send(Event::CleanupFeedback{resource,fallback})
}
pub fn service_failed(_instance:u64,message:String)->Result<()>{feedback(None,message,true)}
/// A generic onDestroy never revokes accepted process saves. Only the exact
/// Android protection failure fences these prepublication tickets.
pub fn service_protection_failed(instance:u64,tickets:Vec<i64>,message:String)->Result<()>{
    {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        for &ticket in &tickets{
            ingress.revoked.entry((ticket,instance)).or_insert_with(||message.clone());
            if let Some(cancel)=ingress.clear_cancellations.get(&(ticket,instance)){cancel.store(true,Ordering::Release);}
        }
    }
    send(Event::ProtectionLost(instance,tickets,message))
}
/// Library's accepted owner checks this at its prepublication fence. Do not
/// replace it with service::running_instance: teardown does not own process work.
pub fn check_service_work(ticket:i64,instance:u64)->Result<()>{
    match app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).revoked.get(&(ticket,instance)){
        Some(message)=>Err(unavailable(message.clone())),None=>Ok(()),
    }
}
/// Called only by the exact terminal owner, after its durable publication or
/// cancellation has resolved. It never releases the Android Service ticket.
pub fn forget_service_work(ticket:i64,instance:u64){
    if let Some(app)=APPLICATION.get(){let mut ingress=app.ingress.lock().unwrap_or_else(|e|e.into_inner());
        ingress.revoked.remove(&(ticket,instance));ingress.clear_cancellations.remove(&(ticket,instance));}
}
pub fn service_admission_rejected(work:AcceptedWork,rejection:service::AdmissionRejection)->Result<()>{
    if matches!(&work.payload,Payload::BootResume(_)){
        let reported=match rejection{
            service::AdmissionRejection::Failure(error)=>crate::boot::admission_failed(work.ticket,error),
            service::AdmissionRejection::Superseded=>crate::boot::admission_superseded(work.ticket),
        };
        let settled=service::finish(work.ticket,work.instance);forget_service_work(work.ticket,work.instance);return reported.and(settled)
    }
    let message=match rejection{service::AdmissionRejection::Failure(error)=>error.to_string(),service::AdmissionRejection::Superseded=>"Service admission superseded".into()};
    service_rejected(work,message)
}
pub fn service_rejected(work:AcceptedWork,message:String)->Result<()>{
    let receipt=Some((work.ticket,work.instance));
    match work.payload{
        Payload::Calibration{request,completion}=>{
            let settled=service::finish(work.ticket,work.instance);
            forget_service_work(work.ticket,work.instance);
            crate::process_errors::guard("Calibration rejection callback",||completion(Err(unavailable(message))));settled
        }
        Payload::BootResume(_)=>{
            let reported=crate::boot::admission_superseded(work.ticket);let settled=service::finish(work.ticket,work.instance);
            forget_service_work(work.ticket,work.instance);reported.and(settled)
        }
        Payload::Retention{expected_generation}=>{
            let declined=send(Event::RetentionDeclined(work.instance,expected_generation));
            let settled=terminal(0,0,receipt,Err(message));declined.and(settled)
        }
        Payload::FrozenExport(payload)=>export_rejected(payload.window,payload.request,receipt,message),
        Payload::Ui{window,action}=>terminal(window,action_request(&action).unwrap_or(0),receipt,Err(message)),
        _=>terminal(0,0,receipt,Err(message)),
    }
}
fn complete_episode(key:(i64,u64),callback:&Arc<Mutex<Option<crate::settings::CalibrationCompletion>>>,result:Result<crate::settings::CalibratedAudio>){
    if let Some(owner)=APPLICATION.get(){let mut ingress=owner.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.calibration_episodes.get(&key).is_some_and(|episode|Arc::ptr_eq(&episode.callback,callback)){ingress.calibration_episodes.remove(&key);}}
    let completion=callback.lock().unwrap_or_else(|e|e.into_inner()).take();
    if let Some(completion)=completion{crate::process_errors::guard("Calibration callback",||completion(result));}
}
pub fn request_calibration(request:crate::settings::CalibrationRequest,completion:crate::settings::CalibrationCompletion)->Result<()>{
    use reverb_ui::CalibrationPhase as Phase;use crate::capture::CalibrationAction as Control;
    let key=(request.token,request.request);
    let control=match request.phase{
        Phase::UseTimed{released_at}=>Some(Control::UseTimedAt{at_nanos:released_at.saturating_mul(1_000_000)}),
        Phase::Finish{released_at}=>Some(Control::Release{at_nanos:released_at.saturating_mul(1_000_000)}),
        Phase::Cancel=>Some(Control::Cancel),_=>None,
    };
    if let Some(control)=control{
        drop(completion);
        let present={let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            if let Some(episode)=ingress.calibration_episodes.get_mut(&key){
                if episode.control!=Some(Control::Cancel){episode.control=Some(control);}true
            }else{false}};
        return if present{send(Event::CalibrationGesture(key.0,key.1))}else{Ok(())}
    }
    crate::mapping::input(request.input)?;
    let at_nanos=match request.phase{
        Phase::Hold{pressed_at}=>pressed_at.saturating_mul(1_000_000),
        _=>{let mut time=libc::timespec{tv_sec:0,tv_nsec:0};
            if unsafe{libc::clock_gettime(libc::CLOCK_MONOTONIC,&mut time)}!=0{return Err(std::io::Error::last_os_error().into())}
            (time.tv_sec as u64).checked_mul(1_000_000_000).and_then(|n|n.checked_add(time.tv_nsec as u64)).ok_or_else(||unavailable("Calibration clock overflow"))?},
    };
    let callback=Arc::new(Mutex::new(Some(completion)));
    {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.calibration_episodes.contains_key(&key){return Err(unavailable("Calibration request already admitted"))}
        ingress.calibration_sequence=ingress.calibration_sequence.checked_add(1).ok_or_else(||unavailable("Calibration identity exhausted"))?;
        let id=ingress.calibration_sequence;
        ingress.calibration_episodes.insert(key,CalibrationEpisode{id,at_nanos,control:None,active:None,callback:callback.clone()});}
    let delivered=callback.clone();
    let result=service::request(Payload::Calibration{request,completion:Box::new(move|result|complete_episode(key,&delivered,result))});
    if let Err(error)=result{complete_episode(key,&callback,Err(error));}
    // Callback ownership was accepted above; never cause a second Settings fallback.
    Ok(())
}
pub fn service_destroyed(instance:u64)->Result<()>{retire_service(instance,false)}
pub fn service_timeout(instance:u64)->Result<()>{retire_service(instance,true)}
pub fn capture_policy_current(instance:u64,generation:u64,continuity:u64,input_epoch:u64)->bool{
    let Some(owner)=APPLICATION.get()else{return false};
    let capture={let ingress=owner.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.capture_retiring||ingress.service_instance!=Some(instance){return false}
        ingress.capture.clone()};
    capture.is_some_and(|capture|capture.is_current(instance,generation,continuity,input_epoch))
}
pub fn service_task_removed(instance:u64)->Result<()>{
    let capture={let ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.capture_retiring||ingress.service_instance!=Some(instance){return Ok(())}ingress.capture.clone()};
    if let Some(capture)=capture{let receive=capture.submit_for(instance,CaptureCommand::Checkpoint)?;
        send(Event::Checkpoint(receive))?;}
    Ok(())
}
fn retire_service(instance:u64,timeout:bool)->Result<()>{
    let capture={let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if instance<=ingress.retired_instance{return Ok(())}ingress.retired_instance=instance;
        if ingress.service_instance!=Some(instance){return Ok(())}
        ingress.service_instance=None;ingress.authority=None;ingress.latest_capture=None;ingress.visualizers.clear();
        // A successor created/destroyed during A's fence never acquired the actor.
        // It may retire Service/UI authority but cannot replace A's receiver.
        if ingress.retirement.is_some()||ingress.attached_instance!=Some(instance){None}else{
            let capture=ingress.capture.as_ref().map(|capture|(ingress.capture_epoch,capture.clone()));
            ingress.retirement=capture.as_ref().map(|(epoch,_)|(*epoch,instance));
            ingress.capture_retiring=capture.is_some();capture
        }
    };
    app()?.sticky.store(false,Ordering::Release);
    // CaptureRuntime::submit closes new PCM admission synchronously for this
    // terminal command; only the already-admitted prefix remains actor-owned.
    let stopped=capture.map(|(epoch,capture)|(epoch,if timeout{capture.service_timeout(instance,"Android foreground service time limit".into())}else{capture.service_teardown(instance)}));
    send(Event::ServiceEnded(instance,timeout,stopped))
}
pub fn sticky_capture_allowed()->bool{APPLICATION.get().is_some_and(|a|a.sticky.load(Ordering::Acquire))}
pub fn diagnostics()->String{APPLICATION.get().map(|a|a.diagnostics.lock().unwrap_or_else(|e|e.into_inner()).clone()).unwrap_or_else(||"Rust application not initialized".into())}
pub fn settings_committed(move_existing:bool)->Result<()>{send(Event::SettingsCommitted(move_existing))}
pub fn settings_event(event:crate::settings::SettingsEvent)->Result<()>{
    if let crate::settings::SettingsEvent::SettingsCommitted{theme,configuration,destination,..}=&event{
        remember_theme(*theme);
        crate::boot::policy_changed(configuration.auto_start_after_restart);
        // Called under the Settings commit transaction: no JNI or durable reread.
        // Revoke the old tuple synchronously before the success acknowledgement.
        let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        ingress.output_revision=ingress.output_revision.checked_add(1).ok_or_else(||unavailable("Output configuration revision exhausted"))?;
        ingress.output=Some(ExportConfiguration{config:configuration.clone(),destination:destination.clone()});ingress.output_error=None;
    }
    {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());match &event{
        crate::settings::SettingsEvent::OnboardingFinishing{window,request}=>{
            ingress.startup_finish=Some((*window,*request));ingress.startup_dirty=true;
        }
        crate::settings::SettingsEvent::OnboardingFinished{window,request,result}=>{
            if ingress.startup_finish==Some((*window,*request)){
                ingress.startup_finish=None;
                if result.is_ok(){ingress.startup_pending=Some(false);}
                ingress.startup_dirty=true;
            }
        }
        _=>{},
    }}
    send(Event::SettingsEvent(event))
}
fn publish_theme(owner:Option<i64>)->Result<()>{
    let platform=Platform::get()?;platform.with_env(|env|dispatch::post(&platform,env,0,move|env|{
        let windows=owner.map_or_else(window::all,|token|window::get(token).into_iter().collect());
        let mut failure=None;
        for window in windows{if let Err(error)=window.update(env,Update::CommittedTheme(committed_theme())){
            let error=bridge::normalize_pending::<()>(env,Err(error)).unwrap_err();if failure.is_none(){failure=Some(error);}
        }}
        failure.map_or(Ok(()),Err)
    }).map(|_|()))
}
fn publish_startup()->Result<()>{
    let environment=environment()?;
    {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        ingress.startup_dirty=true;if ingress.startup_posted{return Ok(())}ingress.startup_posted=true;}
    let platform=environment.platform.clone();
    let posted=platform.with_env(|env|dispatch::post(&platform,env,0,move|env|{
        // Never enqueue a copied Startup value: Finish may commit while this waits.
        let value={let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            ingress.startup_posted=false;ingress.startup_dirty=false;
            match environment.prefs.onboarding_finish.state(){
                prefs::OnboardingFinishState::Succeeded=>{ingress.startup_pending=Some(false);reverb_ui::Startup::Ready}
                prefs::OnboardingFinishState::Running=>reverb_ui::Startup::Onboarding{finishing:true},
                prefs::OnboardingFinishState::Idle=>match ingress.startup_pending{
                    Some(false)=>reverb_ui::Startup::Ready,
                    Some(true)=>reverb_ui::Startup::Onboarding{finishing:ingress.startup_finish.is_some()},
                    None=>reverb_ui::Startup::Loading,
                },
            }};
        let mut failed=None;
        for window in window::all(){
            let updated=window.update(env,Update::Startup(value));
            let result=bridge::normalize_pending(env,updated).and_then(|()|
                if value==reverb_ui::Startup::Ready{crate::permissions::advance_flow(window.token)}else{Ok(())});
            if let Err(error)=result{if failed.is_none(){failed=Some(error)}}
        }
        if failed.is_some(){app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).startup_dirty=true;}
        failed.map_or(Ok(()),Err)
    }).map(|_|()));
    if posted.is_err(){app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).startup_posted=false;}
    posted
}
pub fn report_unexpected(message:&str){
    // Error reporting must not recursively require JNI or successful disk access.
    if let Some(owner)=APPLICATION.get(){let _=owner.send.send(Event::Unexpected(message.into()));}
}
pub fn permissions_changed(window:i64,value:reverb_ui::Permissions)->Result<()>{window::publish(window,Update::Permissions(value))}
pub fn capture_binding_changed(window:i64,status:crate::capture_binding::BindingStatus)->Result<()>{
    app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).visualizers.remove(&window);
    send(Event::BindingChanged(window,status))
}
pub fn directory_result(window:i64,request:u64,result:std::result::Result<Option<(String,String)>,String>)->Result<()>{window::publish(window,Update::Directory{request,result})}
pub fn feedback(_window:Option<i64>,text:String,error:bool)->Result<()>{
    let text=text.trim();if text.is_empty(){return Ok(())}
    let duration_ms=if error{(text.encode_utf16().count() as u64).saturating_mul(50).clamp(4_500,20_000)}else{2_800};
    let id=app()?.feedback.fetch_add(1,Ordering::Relaxed).checked_add(1).ok_or_else(||unavailable("Feedback identity exhausted"))?;
    {let mut queue=app()?.feedback_queue.lock().unwrap_or_else(|e|e.into_inner());
        // Never evict the unacknowledged displayed head, even with no live window.
        if queue.len()==16{queue.remove(1);}
        queue.push_back(Feedback{id,text:text.to_owned(),error,duration_ms});}
    publish_feedback()
}
fn publish_feedback()->Result<()>{
    app()?.feedback_dirty.store(true,Ordering::Release);flush_feedback()
}
fn flush_feedback()->Result<()>{
    let owner=app()?;
    if !owner.feedback_dirty.load(Ordering::Acquire)||owner.feedback_posted.swap(true,Ordering::AcqRel){return Ok(())}
    let attempt=FeedbackAttempt{owner:owner.clone(),complete:false};
    owner.feedback_dirty.store(false,Ordering::Release);
    let platform=Platform::get()?;
    let result=platform.with_env(|env|dispatch::post(&platform,env,0,move|env|{
        let mut attempt=attempt;let mut delivered=true;
        let head=app()?.feedback_queue.lock().unwrap_or_else(|e|e.into_inner()).front().cloned();
        // Sample again at dispatch, not when the post was queued. An old ACK/post
        // cannot overwrite a later head or consume feedback from another window.
        for window in window::all(){
            if let Err(error)=window.update(env,Update::Feedback(head.clone())){
                delivered=false;
                let message=bridge::describe_failure(env,"deliver process feedback",&error);bridge::log(env,6,&message);
            }
        }
        attempt.complete=delivered;
        Ok(())
    }).map(|_|()));
    // Delivery failure must not recursively enqueue more process feedback.
    if let Err(error)=&result{log(&platform,&format!("Deliver process feedback: {error}"));}
    result
}
fn acknowledge_feedback(id:u64)->Result<()>{
    {let mut queue=app()?.feedback_queue.lock().unwrap_or_else(|e|e.into_inner());
        if !queue.front().is_some_and(|head|head.id==id){return Ok(())}queue.pop_front();}
    publish_feedback()
}
fn queue_capture(owner:i64,delivery:CaptureDelivery)->Result<()>{
    let platform=Platform::get()?;
    {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        ingress.capture_updates.insert(owner,delivery);
        if ingress.capture_posted{return Ok(())}ingress.capture_posted=true;
    }
    let result=platform.with_env(|env|dispatch::post(&platform,env,0,move|env|{
        let updates={let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            ingress.capture_posted=false;std::mem::take(&mut ingress.capture_updates)};
        let mut failed=None;
        for(owner,mut delivery)in updates{
            let current={let ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
                if let Some((_,_,snapshot))=ingress.latest_capture.filter(|(epoch,instance,_)|
                    *epoch==delivery.epoch&&*instance==delivery.status.instance){
                    apply_capture_snapshot(&mut delivery.value,snapshot);
                }
                ingress.capture_epoch==delivery.epoch&&!ingress.capture_retiring&&ingress.service_instance==delivery.status.instance};
            // Native destruction/binding changes happen before the process queue
            // catches up. A queued positive snapshot must fail closed at delivery.
            if !current||delivery.status.instance.is_none()||
                service::running_instance()!=delivery.status.instance||
                crate::capture_binding::status(owner)!=delivery.status{
                delivery.value.ready=false;delivery.value.recording=None;
            }
            if let Some(window)=window::get(owner){
                let result=window.update(env,Update::Capture(delivery.value));
                if let Err(error)=bridge::normalize_pending(env,result){if failed.is_none(){failed=Some(error)}}
            }
        }
        failed.map_or(Ok(()),Err)
    }).map(|_|()));
    if result.is_err(){app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).capture_posted=false;}
    result
}
fn blob_current(delivery:&BlobDelivery)->bool{
    let Some(owner)=APPLICATION.get()else{return false};
    let capture={let ingress=owner.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.capture_epoch!=delivery.stamp.epoch||ingress.capture_retiring{return false}ingress.capture.clone()};
    let stamp=delivery.stamp;
    capture.is_some_and(|capture|capture.is_current(stamp.instance,stamp.generation,stamp.continuity,stamp.input_epoch)&&
        capture.visualization_current(stamp.instance,delivery.lease.token,delivery.registration_epoch))
}
fn queue_blob(delivery:BlobDelivery)->Result<()>{
    let platform=Platform::get()?;
    {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.authority!=Some(delivery.stamp)||ingress.visualizers.get(&delivery.window)!=Some(&delivery.lease){return Ok(())}
        ingress.blob=Some(delivery);
        if ingress.blob_pending{return Ok(())}ingress.blob_pending=true;
    }
    let posted=platform.with_env(|env|dispatch::post(&platform,env,0,move|env|{
        let delivery={let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            ingress.blob_pending=false;
            ingress.blob.take().filter(|delivery|ingress.authority==Some(delivery.stamp)&&
                ingress.visualizers.get(&delivery.window)==Some(&delivery.lease)&&
                ingress.desired.get(&delivery.window).is_some_and(|(_,visualize)|*visualize))
        };
        if let Some(delivery)=delivery{
            if service::running_instance()==Some(delivery.stamp.instance)&&
                crate::capture_binding::status(delivery.window)==delivery.lease.status&&blob_current(&delivery){
                if let Some(window)=window::get(delivery.window){window.update(env,Update::Blob(delivery.frame))?;}
            }
        }
        Ok(())
    }).map(|_|()));
    if posted.is_err(){let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());ingress.blob_pending=false;ingress.blob=None;}
    posted
}
fn retry_timeline(pending:&Arc<Mutex<TimelinePost>>){
    let mut pending=pending.lock().unwrap_or_else(|e|e.into_inner());
    if pending.posting&&pending.delivery.is_some(){
        pending.posting=false;pending.retry_at=Instant::now()+pending.backoff;
        pending.backoff=(pending.backoff*2).min(Duration::from_secs(30));
    }
}
fn post_timeline(pending:Arc<Mutex<TimelinePost>>)->Result<()>{
    let attempt=TimelineAttempt(pending.clone());let platform=Platform::get()?;let callback=pending.clone();
    let posted=platform.with_env(|env|dispatch::post(&platform,env,0,move|env|{
        let _attempt=attempt;
        let owner=callback.lock().unwrap_or_else(|e|e.into_inner()).delivery.as_ref().map(|d|d.window);
        let Some(owner)=owner else{return Ok(())};
        let Some(window)=window::get(owner)else{let retired=callback.lock().unwrap_or_else(|e|e.into_inner()).delivery.take();drop(retired);return Ok(())};
        let now=Platform::uptime(env)?;
        let mut ui=window.ui.lock().map_err(|_|unavailable("Window state poisoned"))?;
        // All fallible preflight precedes the consume/installation point. A post or
        // effect failure after the reducer commits can never replay UI actions.
        let Some(TimelineDelivery{window:_,request,buffer,epoch,instance,output,result})=callback.lock().unwrap_or_else(|e|e.into_inner()).delivery.take()else{return Ok(())};
        let result=result.and_then(|lease|{
            let Some(lease)=lease else{return Ok(None)};
            let output=output.ok_or_else(||"Range output configuration unavailable".to_owned())?;
            let limit=output.limit().map_err(|error|error.to_string())?;
            let data=TimelineData{duration:lease.duration_seconds,waveform:Waveform::default(),initial:None,
                minimum_gap:0.05_f64.min(lease.duration_seconds),export_limit:Some(limit)};
            let mut ingress=app().map_err(|error|error.to_string())?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            if ingress.capture_epoch!=epoch||ingress.capture_retiring||ingress.retirement.is_some()||
                instance.is_none()||ingress.service_instance!=instance||service::running_instance()!=instance{
                drop(ingress);drop(lease);return Ok(None)
            }
            ingress.leases.insert((owner,request),TimelineOwner{buffer,lease:Arc::new(lease),output});
            Ok(Some(data))
        });
        let effects=ui.update(Update::Timeline{request,result},now);drop(ui);window.deliver(env,effects)
    }).map(|_|()));
    posted
}
fn start_library(environment:Arc<Environment>)->Result<()>{
    let owner=app()?;
    if owner.library_start.compare_exchange(false,true,Ordering::AcqRel,Ordering::Acquire).is_err(){return Ok(())}
    let started=thread::Builder::new().name("reverb-library-readiness".into()).spawn(move||{
        let mut delay=Duration::from_millis(250);
        loop{
            // Library owns its journal-import and verified-provider barrier. The
            // saved transport receives that same ready core, never a second store.
            let result=crate::process_errors::guard("Library readiness",||
                crate::library::initialize(environment.platform.clone(),environment.prefs.clone())
                    .and_then(|()|crate::library::core())
                    .and_then(|library|crate::playback::initialize(environment.platform.clone(),library)))
                .unwrap_or_else(||Err(unavailable("Library readiness worker panicked")));
            match result{
                Ok(())=>{let _=send(Event::LibraryReady);break},
                Err(error)=>{crate::content_provider::library_attempt_failed(error.to_string());log(&environment.platform,&format!("Library readiness: {error}"));thread::sleep(delay);delay=(delay*2).min(Duration::from_secs(30));}
            }
        }
    });
    if let Err(error)=started{crate::content_provider::library_attempt_failed(error.to_string());owner.library_start.store(false,Ordering::Release);return Err(error.into())}
    Ok(())
}
fn log(platform:&Platform,message:&str){let _=platform.with_env(|env|{bridge::log(env,6,message);Ok(())});}

impl State{
    fn stage(&mut self,stage:TurnStage){if let Some(turn)=self.turn.as_mut(){turn.stage=stage;}}
    fn owned_library(&mut self,receipt:Option<(i64,u64)>)->Option<crate::library::WorkLifetime>{
        let lifetime=receipt.map(|(ticket,instance)|crate::library::WorkLifetime::service(ticket,instance));
        self.stage(TurnStage::LibraryOwned);lifetime
    }
    fn settle(&mut self,window:i64,request:u64,receipt:Option<(i64,u64)>,result:std::result::Result<(),String>)->Result<()>{
        self.stage(TurnStage::Releasing);let result=terminal(window,request,receipt,result);self.stage(TurnStage::Settled);result
    }
    fn run_event(&mut self,event:Event){
        self.turn=match &event{
            Event::ServiceWork(work)=>Some(TurnReceipt::work(work)),Event::Reply(epoch,purpose,_)=>TurnReceipt::reply(*epoch,purpose),
            Event::Capture(epoch,_,CaptureEvent::CalibrationFinished{id,..}) if *epoch==self.epoch=>self.calibrations.get(id).map(|owner|TurnReceipt{key:Some(owner.service),route:TurnRoute::Calibration{window:owner.request.token,request:owner.request.request},stage:TurnStage::Local}),
            Event::Ui(window,Action::PrepareTimeline{request,buffer})=>Some(TurnReceipt{key:None,route:TurnRoute::Timeline{window:*window,request:*request,buffer:*buffer,epoch:self.epoch,instance:self.service},stage:TurnStage::Local}),
            Event::Ui(window,Action::OpenRepository(request))=>Some(TurnReceipt{key:None,route:TurnRoute::Repository{window:*window,request:*request},stage:TurnStage::Local}),
            _=>None,
        };
        if let Some(TurnReceipt{stage:TurnStage::CalibrationOwned(id),..})=self.turn{
            if let Some(owner)=self.calibrations.get(&id){self.turn=Some(TurnReceipt{key:Some(owner.service),route:TurnRoute::Calibration{window:owner.request.token,request:owner.request.request},stage:TurnStage::CalibrationOwned(id)});}
        }
        match crate::process_errors::guard("Application event",||self.event(event)){
            Some(Ok(()))=>{},Some(Err(error))=>{
                crate::process_errors::guard("Application error delivery",||{log(&self.environment.platform,&error.to_string());let _=feedback(None,error.to_string(),true);});
                crate::process_errors::guard("Application error cleanup",||drop(error));
            },
            None=>{crate::process_errors::guard("Application panic reconciliation",||self.reconcile_panicked_turn());},
        }
        self.turn=None;
    }
    fn reconcile_panicked_turn(&mut self){
        // No destructor guesses whether an offer or an owned handoff was accepted.
        let Some(turn)=self.turn.take()else{return};
        match turn.stage{
            TurnStage::Local|TurnStage::Releasing=>self.retry_interrupted_terminal(turn),
            TurnStage::OfferingCapture{epoch,instance}|TurnStage::CalibrationOffering{epoch,instance,..}=>{
                self.panic_drains.push_back(turn);
                self.capture_closing=true;
                if let Some(owner)=APPLICATION.get(){let mut ingress=owner.ingress.lock().unwrap_or_else(|e|e.into_inner());
                    if ingress.capture_epoch==epoch&&ingress.retirement.is_none(){
                        ingress.retirement=Some((epoch,instance));ingress.capture_retiring=true;ingress.authority=None;ingress.latest_capture=None;
                        if ingress.service_instance==Some(instance){ingress.service_instance=None;}
                        ingress.retired_instance=ingress.retired_instance.max(instance);
                        self.terminal_retry=Some((epoch,instance,true,Instant::now(),Duration::from_millis(250)));
                    }
                }
                if self.service==Some(instance){self.service=None;}
            }
            TurnStage::CalibrationOwned(id)=>{
                if let Some(owner)=self.calibrations.get_mut(&id){
                    owner.failure.get_or_insert_with(||unavailable("Application calibration continuation panicked"));
                    if let Some(app)=APPLICATION.get(){let mut ingress=app.ingress.lock().unwrap_or_else(|e|e.into_inner());
                        if let Some(episode)=ingress.calibration_episodes.get_mut(&(owner.request.token,owner.request.request)){episode.control=Some(crate::capture::CalibrationAction::Cancel);}}
                }
            }
            TurnStage::PendingOwned|TurnStage::ReplyOwned|TurnStage::LibraryOwned|TurnStage::Settled=>{},
        }
    }
    fn fail_turn(&mut self,turn:TurnReceipt)->Result<()>{
        let message="Application operation was interrupted".to_owned();
        match turn.route{
            TurnRoute::Request{window,request,export:true}=>export_rejected(window,request,turn.key,message),
            TurnRoute::Request{window,request,..}=>terminal(window,request,turn.key,Err(message)),
            TurnRoute::Boot=>{if let Some(receipt)=turn.key{retire_boot(self.epoch,receipt);let reported=crate::boot::capture_failed(receipt.0,crate::boot::Failure::Unexpected,false);let settled=service::finish(receipt.0,receipt.1);forget_service_work(receipt.0,receipt.1);reported.and(settled)}else{Ok(())}}
            TurnRoute::Calibration{window,request}=>{
                let id=self.calibrations.iter().find(|(_,owner)|owner.request.token==window&&owner.request.request==request).map(|(&id,_)|id);
                if let Some(id)=id{self.complete_calibration(id,Err(unavailable(message)))}else{
                    let callback=APPLICATION.get().and_then(|owner|owner.ingress.lock().unwrap_or_else(|e|e.into_inner()).calibration_episodes.get(&(window,request)).map(|episode|episode.callback.clone()));
                    let settled=turn.key.map_or(Ok(()),|(ticket,instance)|{let result=service::finish(ticket,instance);forget_service_work(ticket,instance);result});
                    if let Some(callback)=callback{complete_episode((window,request),&callback,Err(unavailable(message)));}settled
                }
            }
            TurnRoute::Timeline{window,request,buffer,epoch,instance}=>{self.queue_timeline(TimelineDelivery{window,request,buffer,epoch,instance,output:None,result:Ok(None)});Ok(())}
            TurnRoute::Repository{window,request}=>{enqueue_terminal(window,Update::RepositoryOpened{request,opened:false},None);Ok(())}
            TurnRoute::Background=>terminal(0,0,turn.key,Err(message)),
        }
    }
    fn retry_interrupted_terminal(&mut self,mut turn:TurnReceipt){
        // Admission is resolved. Retain exact terminal ownership if cleanup itself
        // unwinds; this retry never reoffers capture or repeats Library work.
        turn.stage=TurnStage::Releasing;
        let previous=self.turn.replace(turn);
        let result=crate::process_errors::guard("Application interrupted terminal",||self.fail_turn(turn));
        self.turn=previous;
        match result{
            None=>self.panic_drains.push_back(turn),
            Some(result)=>{
                crate::process_errors::guard("Interrupted terminal diagnostic",||{if let Err(error)=&result{log(&self.environment.platform,&error.to_string());}});
                crate::process_errors::guard("Interrupted terminal result cleanup",||drop(result));
            }
        }
    }
    fn finish_panic_drains(&mut self,epoch:u64,instance:Option<u64>){
        for _ in 0..self.panic_drains.len(){
            let Some(turn)=self.panic_drains.pop_front()else{break};
            let matches=match turn.stage{TurnStage::OfferingCapture{epoch:e,instance:i}|TurnStage::CalibrationOffering{epoch:e,instance:i,..}=>e==epoch&&instance.is_none_or(|value|value==i),_=>false};
            if matches{self.retry_interrupted_terminal(turn);}else{self.panic_drains.push_back(turn);}
        }
    }
    fn maintain_startup(&mut self){
        for _ in 0..self.panic_drains.len(){
            let Some(turn)=self.panic_drains.pop_front()else{break};
            if matches!(turn.stage,TurnStage::Releasing){self.retry_interrupted_terminal(turn);}else{self.panic_drains.push_back(turn);}
        }
        let pending=app().map(|owner|owner.ingress.lock().unwrap_or_else(|e|e.into_inner()).calibration_episodes.iter()
            .filter(|(_,episode)|episode.active.is_some()&&episode.control.is_some()).map(|(key,_)|*key).collect::<Vec<_>>()).unwrap_or_default();
        for key in pending{self.run_event(Event::CalibrationGesture(key.0,key.1));}
        let now=Instant::now();
        if self.capture.is_none()&&self.capture_retry_at.is_some_and(|due|now>=due){
            match self.open_capture(){
                Ok(())=>{self.capture_retry_at=None;self.drain_pending();}
                Err(error)=>{log(&self.environment.platform,&error.to_string());self.capture_retry_at=Some(now+self.capture_retry);self.capture_retry=(self.capture_retry*2).min(Duration::from_secs(30));}
            }
        }
        if let Some((epoch,instance,_,_))=self.attachment_retry.filter(|(_,_,due,_)|now>=*due){
            if epoch!=self.epoch||self.service!=Some(instance)||service::running_instance()!=Some(instance){self.attachment_retry=None;}
            else if !self.capture_closing{
                if let Err(error)=self.attach_capture(){log(&self.environment.platform,&error.to_string());}
                if self.capture_attached(instance){self.drain_pending();}
            }
        }
        if let Some((epoch,instance,timeout,due,delay))=self.terminal_retry.filter(|(_,_,_,due,_)|now>=*due){
            let current=app().is_ok_and(|owner|owner.ingress.lock().unwrap_or_else(|e|e.into_inner()).retirement==Some((epoch,instance)));
            if !current||epoch!=self.epoch{self.terminal_retry=None;}else if let Some(capture)=&self.capture{
                let result=if timeout{capture.service_timeout(instance,"Android foreground service time limit".into())}else{capture.service_teardown(instance)};
                match result{
                    Ok(receive)=>{self.terminal_retry=None;self.replies.push_back((epoch,Purpose::Teardown(instance),receive));}
                    Err(error)=>{log(&self.environment.platform,&error.to_string());let delay=(delay*2).min(Duration::from_secs(30));self.terminal_retry=Some((epoch,instance,timeout,now+delay,delay));}
                }
            }
        }
        if now>=self.library_retry{
            if let Err(error)=start_library(self.environment.clone()){log(&self.environment.platform,&error.to_string());}
            self.library_retry=now+Duration::from_secs(1);
            if let Err(error)=crate::process_errors::start_recovery(self.environment.platform.clone(),self.environment.incidents.clone()){log(&self.environment.platform,&error.to_string());}
        }
        if now>=self.startup_retry{
            let missing=app().is_ok_and(|owner|owner.ingress.lock().unwrap_or_else(|e|e.into_inner()).startup_pending.is_none());
            if missing{match self.environment.prefs.onboarding_pending(){
                Ok(pending)=>{
                    let mut ingress=app().unwrap().ingress.lock().unwrap_or_else(|e|e.into_inner());
                    if ingress.startup_pending.is_none(){ingress.startup_pending=Some(pending);}
                    ingress.startup_dirty=true;self.startup_backoff=Duration::from_millis(250);
                }
                Err(error)=>{log(&self.environment.platform,&format!("Read first-run state: {error}"));self.startup_backoff=(self.startup_backoff*2).min(Duration::from_secs(30));}
            }}
            self.startup_retry=now+self.startup_backoff;
            let dirty=app().is_ok_and(|owner|owner.ingress.lock().unwrap_or_else(|e|e.into_inner()).startup_dirty);
            if dirty{if let Err(error)=publish_startup(){log(&self.environment.platform,&error.to_string());}}
        }
    }
    fn read_output(&self)->Result<ExportConfiguration>{
        let (cached,revision)={let ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());(ingress.output.clone(),ingress.output_revision)};
        if let Some(value)=cached{return Ok(value)}
        let value=ExportConfiguration::read(&self.environment,None)?;
        let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.output_revision==revision{ingress.output=Some(value.clone());ingress.output_error=None;}
        Ok(ingress.output.clone().unwrap_or(value))
    }
    fn refresh_output(&self)->Result<()>{self.read_output().map(|_|())}
    fn refresh_notice_preferences(&self)->Result<()>{
        if let Some(instance)=self.service.filter(|id|service::running_instance()==Some(*id)){
            service::notice_preferences(instance,self.read_output()?.config.quick_save_enabled)?;
        }
        Ok(())
    }
    fn reconcile_binding(&mut self,owner:i64)->Result<()>{
        // The notification is a wake, not authority. A stale STOP still revokes an
        // older applied lease while the latest STARTED binding is only pending.
        let latest=crate::capture_binding::status(owner);
        if !self.connections.get(&owner).is_some_and(|(epoch,status,_)|*epoch==self.epoch&&*status==latest){
            self.next_connection=self.next_connection.checked_add(1).ok_or_else(||unavailable("UI capture connection exhausted"))?;
            self.connections.insert(owner,(self.epoch,latest,self.next_connection));
        }
        let previous=self.bindings.get(&owner).copied();
        let wanted=self.presence.get(&owner).copied().unwrap_or((false,None));
        let valid=self.windows.contains(&owner)&&window::get(owner).is_some()&&
            latest.instance.is_some()&&latest.instance==service::running_instance()&&
            latest.instance==self.service&&!self.capture_closing;
        if self.capture.is_none(){self.bindings.remove(&owner);return Ok(())}
        let unchanged=previous.is_some_and(|old|old.status==latest&&old.foreground==wanted.0&&old.visualize==wanted.1.is_some());
        if !unchanged||!valid{
            if let Some(old)=previous{self.command(CaptureCommand::UiPresence{owner:old.token,foreground:false,visualize:false},Purpose::Silent)?;}
            self.bindings.remove(&owner);
            app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).visualizers.remove(&owner);
        }
        if valid{
            let applied=if unchanged{previous.expect("unchanged applied binding")}else{
                self.next_presence=self.next_presence.checked_add(1).ok_or_else(||unavailable("Capture visualizer lease exhausted"))?;
                let applied=AppliedPresence{status:latest,token:self.next_presence,foreground:wanted.0,visualize:wanted.1.is_some()};
                self.command(CaptureCommand::UiPresence{owner:applied.token,foreground:applied.foreground,visualize:applied.visualize},Purpose::Silent)?;
                self.bindings.insert(owner,applied);applied
            };
            let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            if ingress.desired.get(&owner)==Some(&(applied.foreground,applied.visualize))&&crate::capture_binding::status(owner)==latest{
                ingress.visualizers.insert(owner,applied);
            }
        }
        self.reconcile_foreground()
    }
    fn reconcile_foreground(&mut self)->Result<()>{
        if self.capture_closing||self.capture.is_none(){self.foreground_service=None;return Ok(())}
        let candidate=self.bindings.iter().find_map(|(&owner,&lease)|{
            let instance=lease.status.instance?;
            let desired=app().ok()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).desired.get(&owner).copied();
            (lease.foreground&&desired.is_some_and(|(foreground,_)|foreground)&&
                Some(instance)==self.service&&service::running_instance()==Some(instance)&&
                crate::capture_binding::status(owner)==lease.status&&window::get(owner).is_some())
                .then_some((owner,lease,instance))
        });
        let next=candidate.map(|(_,_,instance)|instance);
        if next==self.foreground_service{return Ok(())}
        self.foreground_service=next;
        let Some((owner,lease,instance))=candidate else{return Ok(())};
        if self.snapshot.is_some_and(|snapshot|snapshot.active.is_some()){
            return Ok(())
        }
        // A bind alone grants no microphone authority. Sample durable intent off
        // main only on the first actual foreground edge for this Service, then
        // acquire a counted foreground lifetime on a still-current main delivery.
        if !self.environment.prefs.capture_intent()?.1.enabled{return Ok(())}
        let platform=self.environment.platform.clone();
        platform.with_env(|env|dispatch::post(&platform,env,0,move|_env|{
            let valid={let ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
                !ingress.capture_retiring&&ingress.service_instance==Some(instance)&&
                    ingress.visualizers.get(&owner)==Some(&lease)&&
                    ingress.desired.get(&owner).is_some_and(|(foreground,_)|*foreground)};
            if !valid||window::get(owner).is_none()||crate::capture_binding::status(owner)!=lease.status||
                service::running_instance()!=Some(instance){return Ok(())}
            if let Err(error)=service::request(Payload::Reconcile){feedback(None,error.to_string(),true)?;}
            Ok(())
        }).map(|_|()))
    }
    fn reconcile_bindings(&mut self)->Result<()>{
        let owners:Vec<_>=self.presence.keys().chain(self.bindings.keys()).copied().collect::<BTreeSet<_>>().into_iter().collect();
        let mut failure=None;
        for owner in owners{if let Err(error)=self.reconcile_binding(owner){if failure.is_none(){failure=Some(error)}}}
        failure.map_or(Ok(()),Err)
    }
    fn open(environment:Arc<Environment>)->Result<Self>{
        let history=if let Some(history)=app()?.history.get(){history.clone()}else{
            let history=IncidentRuntime::start(environment.platform.clone(),environment.incidents.clone())?;
            let _=app()?.history.set(history.clone());history
        };
        crate::settings_host::initialize(environment.clone())?;
        crate::tiles::initialize(environment.prefs.clone())?;
        crate::boot::initialize(environment.prefs.clone(),service::request_boot)?;
        let state=Self{turn:None,panic_drains:VecDeque::new(),environment,history,capture:None,epoch:0,snapshot:None,service:None,windows:BTreeSet::new(),presence:BTreeMap::new(),bindings:BTreeMap::new(),next_presence:0,foreground_service:None,connections:BTreeMap::new(),next_connection:0,clears:BTreeMap::new(),save:None,clear:None,clear_key:None,calibration_next:0,calibrations:BTreeMap::new(),capture_closing:false,pending_work:VecDeque::new(),capture_retry:Duration::from_millis(250),capture_retry_at:Some(Instant::now()),attachment_retry:None,terminal_retry:None,last_generation:0,sample_revision:0,replies:VecDeque::new(),timelines:VecDeque::new(),startup_retry:Instant::now(),startup_backoff:Duration::from_millis(250),library_retry:Instant::now()};
        Ok(state)
    }
    fn open_capture(&mut self)->Result<()>{
        if self.capture.is_some(){return Ok(())}
        self.epoch=self.epoch.checked_add(1).ok_or_else(||unavailable("Capture identity exhausted"))?;
        self.last_generation=0;self.sample_revision=0;
        let epoch=self.epoch;
        self.bindings.clear();
        {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            // Only initial construction or exact Terminated reaches capture=None.
            ingress.capture_epoch=epoch;ingress.authority=None;ingress.latest_capture=None;
            ingress.capture_retiring=false;ingress.retirement=None;ingress.attached_instance=None;}
        self.capture=Some(Arc::new(CaptureRuntime::start(self.environment.platform.clone(),self.environment.prefs.clone(),self.environment.incidents.clone(),Arc::new(move|event|{
            let mut boot_terminal=None;let mut intent_notice=None;
            let revision=if let Some(application)=APPLICATION.get(){
                let mut ingress=application.ingress.lock().unwrap_or_else(|e|e.into_inner());
                match &event{
                    CaptureEvent::State(snapshot) if ingress.capture_epoch==epoch&&!ingress.capture_retiring&&snapshot.service_instance==ingress.service_instance=>{
                        let Some(revision)=ingress.capture_revision.checked_add(1)else{return};ingress.capture_revision=revision;
                        ingress.latest_capture=Some((epoch,snapshot.service_instance,*snapshot));
                        ingress.authority=snapshot.service_instance.zip(snapshot.active).filter(|_|snapshot.ready)
                            .map(|(instance,slot)|CaptureStamp{epoch,instance,generation:snapshot.generation,continuity:snapshot.continuity,input_epoch:snapshot.input_epoch,slot:crate::mapping::ui_buffer(slot)});
                        revision
                    }
                    CaptureEvent::State(_)=>return,
                    CaptureEvent::CaptureFailed{service_instance,generation,continuity,input_epoch,intent_revision,request,requested_revision,reason,intent_cleared}
                        if ingress.capture_epoch==epoch=>{
                        let proof=BootProof{generation:*generation,continuity:*continuity,input_epoch:*input_epoch,intent_revision:*intent_revision};
                        if ingress.boot.as_ref().is_some_and(|boot|boot.epoch==epoch&&boot.instance==*service_instance&&boot.request==*request&&
                            boot.admission.capture_revision==*requested_revision&&boot.proof.is_none_or(|bound|bound.generation==proof.generation&&bound.continuity==proof.continuity&&bound.intent_revision==proof.intent_revision&&proof.input_epoch>=bound.input_epoch)){
                            ingress.boot=None;boot_terminal=Some((*request as i64,*reason,*intent_cleared));
                        }0
                    }
                    CaptureEvent::IntentAccepted{enabled,..} if ingress.capture_epoch==epoch=>{intent_notice=Some(*enabled);0}
                    CaptureEvent::IntentHydrated{enabled:false} if ingress.capture_epoch==epoch=>{intent_notice=Some(false);0}
                    CaptureEvent::Terminated if ingress.capture_epoch==epoch=>{ingress.capture_retiring=true;ingress.authority=None;ingress.latest_capture=None;0}
                    _=>0,
                }
            }else{return};
            // Reserve the exact typed failure before the actor can publish disabled
            // State; never call boot while holding ingress or infer failure from State.
            if let Some((ticket,reason,cleared))=boot_terminal{
                if let Err(error)=crate::boot::capture_failed(ticket,boot_failure(reason),cleared){crate::report_unexpected(&error.to_string());}
            }
            if let Some(enabled)=intent_notice{if enabled{crate::boot::dismiss_automatic_status();}else{crate::boot::dismiss();}}
            let _=send(Event::Capture(epoch,revision,event));
        }))?));
        {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            ingress.capture_epoch=epoch;ingress.capture=self.capture.clone();ingress.visualizers.clear();}
        if let Err(error)=self.attach_capture(){log(&self.environment.platform,&error.to_string());}
        if let Err(error)=self.reconcile_bindings(){log(&self.environment.platform,&error.to_string());}
        Ok(())
    }
    fn forget_capture(&mut self){
        let retired=APPLICATION.get().and_then(|app|{
            let mut ingress=app.ingress.lock().unwrap_or_else(|e|e.into_inner());
            if ingress.capture_epoch==self.epoch{
                ingress.authority=None;ingress.latest_capture=None;ingress.capture_retiring=false;ingress.retirement=None;ingress.attached_instance=None;
                if ingress.boot.as_ref().is_some_and(|boot|boot.epoch==self.epoch){ingress.boot=None;}
                ingress.capture.take()
            }else{None}
        });
        self.capture=None;self.foreground_service=None;self.attachment_retry=None;drop(retired);
    }
    fn capture_attached(&self,instance:u64)->bool{
        self.capture.is_some()&&!self.capture_closing&&self.service==Some(instance)&&APPLICATION.get().is_some_and(|owner|{
            let ingress=owner.ingress.lock().unwrap_or_else(|e|e.into_inner());
            ingress.capture_epoch==self.epoch&&!ingress.capture_retiring&&ingress.retirement.is_none()&&
                ingress.attached_instance==Some(instance)&&ingress.service_instance==Some(instance)
        })
    }
    fn attach_capture(&mut self)->Result<()>{
        if self.capture_closing{return Ok(())}
        let Some(instance)=self.service else{self.attachment_retry=None;return Ok(())};
        let result=self.offer_attachment(instance);
        if result.is_err(){
            let delay=self.attachment_retry.filter(|(epoch,owner,_,_)|*epoch==self.epoch&&*owner==instance)
                .map_or(Duration::from_millis(250),|(_,_,_,delay)|(delay*2).min(Duration::from_secs(30)));
            self.attachment_retry=Some((self.epoch,instance,Instant::now()+delay,delay));
        }else if self.capture_attached(instance){self.attachment_retry=None;}
        result
    }
    fn offer_attachment(&mut self,instance:u64)->Result<()>{
        let capture=self.capture.as_ref().ok_or_else(||unavailable("Recorder owner unavailable"))?;
        self.replies.try_reserve(1).map_err(|_|unavailable("Recorder result capacity unavailable"))?;
        let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        if ingress.capture_retiring||ingress.retirement.is_some()||ingress.service_instance!=Some(instance)||instance<=ingress.retired_instance||ingress.attached_instance==Some(instance){return Ok(())}
        self.panic_drains.try_reserve(1).map_err(|_|unavailable("Recorder terminal capacity unavailable"))?;
        let previous=self.turn;
        self.turn=Some(TurnReceipt{stage:TurnStage::OfferingCapture{epoch:self.epoch,instance},..previous.unwrap_or(TurnReceipt{key:None,route:TurnRoute::Background,stage:TurnStage::Local})});
        let receive=match capture.submit(CaptureCommand::AttachService(instance)){Ok(receive)=>receive,Err(error)=>{self.turn=previous;return Err(error)}};
        self.replies.push_back((self.epoch,Purpose::Silent,receive));ingress.attached_instance=Some(instance);
        self.turn=previous;drop(ingress);Ok(())
    }
    fn command_for(&mut self,instance:u64,command:CaptureCommand,purpose:Purpose)->Result<()>{
        let capture=self.capture.as_ref().ok_or_else(||unavailable("Recorder storage unavailable"))?;
        self.replies.try_reserve(1).map_err(|_|unavailable("Recorder result capacity unavailable"))?;
        if self.turn.is_some(){self.panic_drains.try_reserve(1).map_err(|_|unavailable("Capture terminal capacity unavailable"))?;}
        let previous=self.turn.map(|turn|turn.stage);
        let transfers=self.turn.is_some_and(|turn|TurnReceipt::reply(self.epoch,&purpose).is_some_and(|reply|
            reply.key==turn.key&&reply.route==turn.route));
        let calibration=match &command{CaptureCommand::CalibrationControl{id,..}=>Some(*id),_=>None};
        if let Some(turn)=self.turn.as_mut(){turn.stage=calibration.map_or(TurnStage::OfferingCapture{epoch:self.epoch,instance},|id|TurnStage::CalibrationOffering{id,epoch:self.epoch,instance});}
        let receive=match capture.submit_for(instance,command){Ok(receive)=>receive,Err(error)=>{if let Some(previous)=previous{self.stage(previous);}return Err(error)}};
        self.replies.push_back((self.epoch,purpose,receive));
        if let Some(previous)=previous{self.stage(if transfers{TurnStage::ReplyOwned}else{previous});}Ok(())
    }
    fn command(&mut self,command:CaptureCommand,purpose:Purpose)->Result<()>{
        let instance=match &purpose{
            Purpose::Action{service:Some((_,instance)),..}|Purpose::QuickSave{service:(_,instance),..}|
            Purpose::QuickPinned{service:(_,instance),..}|Purpose::Clear{service:(_,instance),..}|
            Purpose::BootResume{receipt:(_,instance),..}|Purpose::Retention{receipt:(_,instance),..}=>Some(*instance),
            _=>self.service,
        };
        if let Some(instance)=instance{return self.command_for(instance,command,purpose)}
        if !matches!(&command,CaptureCommand::ReadSnapshot|CaptureCommand::RetentionDeclined{..}|CaptureCommand::UiPresence{foreground:false,visualize:false,..}){
            return Err(unavailable("Recorder has no current Service owner"))
        }
        let capture=self.capture.as_ref().ok_or_else(||unavailable("Recorder storage unavailable"))?;
        self.replies.try_reserve(1).map_err(|_|unavailable("Recorder result capacity unavailable"))?;
        let receive=capture.submit(command)?;self.replies.push_back((self.epoch,purpose,receive));Ok(())
    }
    fn receive_replies(&mut self){
        for _ in 0..self.replies.len(){
            let Some((epoch,purpose,receive))=self.replies.pop_front()else{break};
            let result=match receive.try_recv(){
                Ok(result)=>result,
                Err(mpsc::TryRecvError::Empty)=>{self.replies.push_back((epoch,purpose,receive));continue},
                Err(mpsc::TryRecvError::Disconnected) if matches!(purpose,Purpose::Teardown(_))=>{
                    log(&self.environment.platform,"Recorder terminal channel closed without retirement proof");continue
                }
                Err(mpsc::TryRecvError::Disconnected)=>Err(unavailable("Recorder command terminated without a result")),
            };
            // Capture emits State before completing its command. Put the ready
            // reply behind those events instead of overtaking them in this poll;
            // foreground protection must see running State before count release.
            if let Err(error)=send(Event::Reply(epoch,purpose,result)){
                log(&self.environment.platform,&error.to_string());
            }
        }
    }
    fn next_poll(&self)->Option<Duration>{
        let reply=(!self.replies.is_empty()).then_some(Duration::from_millis(10));
        let timeline=self.timelines.iter().map(|pending|{let pending=pending.lock().unwrap_or_else(|e|e.into_inner());if pending.posting{Duration::from_millis(10)}else{pending.retry_at.saturating_duration_since(Instant::now())}}).min();
        Some(reply.into_iter().chain(timeline).chain([Duration::from_millis(250)]).min().unwrap())
    }
    fn queue_timeline(&mut self,delivery:TimelineDelivery){
        if window::get(delivery.window).is_none(){return}
        self.timelines.push_back(Arc::new(Mutex::new(TimelinePost{delivery:Some(delivery),posting:false,
            retry_at:Instant::now(),backoff:Duration::from_millis(250)})));
    }
    fn deliver_timelines(&mut self){
        self.timelines.retain(|pending|{
            let mut pending=pending.lock().unwrap_or_else(|e|e.into_inner());
            if pending.delivery.as_ref().is_some_and(|d|window::get(d.window).is_none()){pending.delivery=None;}
            pending.delivery.is_some()
        });
        for pending in &self.timelines{
            let post={let mut pending=pending.lock().unwrap_or_else(|e|e.into_inner());
                if pending.delivery.is_none()||pending.posting||Instant::now()<pending.retry_at{false}else{pending.posting=true;true}};
            if post{if let Err(error)=post_timeline(pending.clone()){log(&self.environment.platform,&format!("Deliver range snapshot: {error}"));}}
        }
    }
    fn event(&mut self,event:Event)->Result<()>{
        match event{
            Event::Attach(owner)=>{
                self.windows.insert(owner);let _=publish_feedback();let _=publish_startup();
                let binding=self.reconcile_binding(owner);let capture=self.publish_capture();let history=self.history.refresh();
                let library=start_library(self.environment.clone());
                let theme=publish_theme(Some(owner));
                let version=self.environment.platform.with_env(|env|bridge::rust_frame(env,12,|env|{
                    let manager=env.call_method(self.environment.platform.context.as_obj(),"getPackageManager","()Landroid/content/pm/PackageManager;",&[])?.l()?;
                    let name=env.new_string(&self.environment.platform.package)?;
                    let info=env.call_method(manager,"getPackageInfo","(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;",&[(&name).into(),0.into()])?.l()?;
                    let version=env.get_field(info,"versionName","Ljava/lang/String;")?.l()?;
                    Ok(if version.is_null(){String::new()}else{bridge::string(env,version)?})
                })).and_then(|version|window::publish(owner,Update::Version(version)));
                let permissions=refresh_permissions(owner);
                binding.and(capture).and(history).and(library).and(theme).and(version).and(permissions)
            }
            Event::Detach(owner)=>{
                self.windows.remove(&owner);self.presence.remove(&owner);let previous=self.bindings.remove(&owner);self.connections.remove(&owner);
                let history=self.history.detach(owner);let library=crate::library::detach(owner);let playback=crate::playback::detach(owner);
                let capture=if let Some(previous)=previous.filter(|_|self.capture.is_some()){
                    self.command(CaptureCommand::UiPresence{owner:previous.token,foreground:false,visualize:false},Purpose::Silent)
                }else{Ok(())};
                let foreground=self.reconcile_foreground();history.and(library).and(playback).and(capture).and(foreground)
            }
            Event::Ui(owner,action)=>self.ui(owner,action,None),
            Event::BindingChanged(owner,_observed)=>{self.reconcile_binding(owner)?;self.publish_capture()},
            Event::Configuration=>{
                let channels=self.environment.platform.with_env(|env|crate::notifications::refresh_existing(&self.environment.platform,env));
                let history=self.history.refresh();let mut permissions=Ok(());
                for &owner in &self.windows{let result=refresh_permissions(owner);permissions=permissions.and(result);}
                channels.and(history).and(permissions)
            }
            Event::Trim(level)=>crate::playback::trim_memory(level),
            Event::LibraryReady=>crate::library::configuration_changed(false),
            Event::ProtectionLost(instance,tickets,message)=>{
                let ids:Vec<_>=self.calibrations.iter().filter(|(_,owner)|owner.service.1==instance&&tickets.contains(&owner.service.0)).map(|(&id,_)|id).collect();
                for id in ids{
                    if let Err(error)=self.command(CaptureCommand::CalibrationControl{id,action:crate::capture::CalibrationAction::Cancel},Purpose::Silent){
                        if let Some(owner)=self.calibrations.get_mut(&id){if owner.failure.is_none(){owner.failure=Some(error);}}
                    }
                }
                feedback(None,message,true)
            }
            Event::ServiceCreated(instance)=>{
                if service::running_instance()!=Some(instance){return Ok(())}
                self.service=Some(instance);let capture=self.open_capture().and_then(|()|self.attach_capture());
                let _=crate::boot::discover_existing_notice();
                let notice=self.refresh_notice_preferences();let bindings=self.reconcile_bindings();
                capture.and(notice).and(bindings)
            }
            Event::ServiceWork(work)=>{
                let process_owned=matches!(&work.payload,Payload::FrozenExport(_)|Payload::RecoverSaves|Payload::Recompress{..}|
                    Payload::Ui{action:Action::Trim{..}|Action::Export{target:Timeline::Recording(_),..},..});
                if !process_owned&&service::running_instance()==Some(work.instance)&&!self.capture_attached(work.instance){
                    self.pending_work.push_back(work);self.stage(TurnStage::PendingOwned);Ok(())
                }else{self.work(work)}
            },
            Event::ServiceEnded(instance,timeout,stopped)=>{
                let current=self.service==Some(instance)||stopped.as_ref().is_some_and(|(epoch,_)|*epoch==self.epoch);
                let submitted=match stopped{
                    Some((epoch,Ok(receive)))=>{
                        self.replies.push_back((epoch,Purpose::Teardown(instance),receive));
                        if epoch==self.epoch{self.capture_closing=true;}Ok(())
                    }
                    Some((epoch,Err(error)))=>{
                        if epoch==self.epoch{
                            self.capture_closing=true;
                            self.terminal_retry=Some((epoch,instance,timeout,Instant::now()+Duration::from_millis(250),Duration::from_millis(250)));
                        }Err(error)
                    }
                    None=>Ok(()),
                };
                self.reject_pending_for(Some(instance),"Recorder Service ended before accepting pending work");
                if !current{return submitted}
                if self.service==Some(instance){self.service=None;}
                self.foreground_service=None;app()?.sticky.store(false,Ordering::Release);
                {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());ingress.authority=None;ingress.visualizers.clear();}
                self.snapshot=None;let published=self.publish_capture();submitted.and(published)
            }
            Event::Capture(epoch,instance,event)=>self.capture_event(epoch,instance,event),
            Event::Reply(epoch,purpose,result)=>self.reply(epoch,purpose,result),
            Event::Unexpected(message)=>self.history.unexpected(&message),
            Event::CleanupFeedback{resource,fallback}=>{
                let text=self.environment.platform.with_env(|env|self.environment.platform.text(env,resource)).unwrap_or_else(|_|fallback.into());
                feedback(None,text,true)
            }
            Event::RetentionDeclined(instance,expected_generation)=>self.command_for(instance,CaptureCommand::RetentionDeclined{expected_generation},Purpose::Silent),
            Event::CalibrationGesture(window,request)=>self.calibration_control((window,request)),
            Event::Checkpoint(receive)=>{self.replies.push_back((self.epoch,Purpose::Silent,receive));Ok(())}
            Event::SettingsCommitted(move_existing)=>{
                let theme=publish_theme(None);
                let output=self.refresh_output();let notice=self.refresh_notice_preferences();
                let library=crate::library::configuration_changed(move_existing);
                theme.and(output).and(notice).and(library)
            }
            Event::SettingsEvent(crate::settings::SettingsEvent::SettingsCommitted{..})=>{
                let output=Ok(());let notice=self.refresh_notice_preferences();
                let theme=publish_theme(None);let library=crate::library::configuration_changed(false);
                output.and(notice).and(theme).and(library)
            }
            Event::SettingsEvent(crate::settings::SettingsEvent::OnboardingFinishing{..})=>publish_startup(),
            Event::SettingsEvent(crate::settings::SettingsEvent::OnboardingFinished{result,..})=>{
                let startup=publish_startup();let library=if result.is_ok(){crate::library::configuration_changed(false)}else{Ok(())};startup.and(library)
            }
        }
    }
    fn work(&mut self,work:AcceptedWork)->Result<()>{
        let receipt=(work.ticket,work.instance);
        if let Err(error)=check_service_work(receipt.0,receipt.1){return self.reject_work(work,error.to_string())}
        // Process-owned saves already hold their immutable authority. A generic
        // Service teardown, capture restart or window detach cannot revoke them.
        let work=match work.payload{
            Payload::FrozenExport(payload)=>{let lifetime=self.owned_library(Some(receipt)).unwrap();return crate::library::export_frozen_owned(payload,lifetime)},
            Payload::Ui{window,action:action @ (Action::Trim{..}|Action::Export{target:Timeline::Recording(_),..})}=>
                return self.ui(window,action,Some(receipt)),
            Payload::Ui{window,action:Action::Export{request,target:Timeline::Buffer{..},..}}=>
                return export_rejected(window,request,Some(receipt),"Export was not frozen at its admission boundary".into()),
            Payload::RecoverSaves=>{let lifetime=self.owned_library(Some(receipt));return crate::library::recover_saves_owned(lifetime)},
            Payload::Recompress{id,identity,compression}=>{let lifetime=self.owned_library(Some(receipt));return crate::library::recompress_owned(id,identity,compression,lifetime)},
            payload=>AcceptedWork{ticket:work.ticket,instance:work.instance,payload},
        };
        if self.service!=Some(work.instance)||service::running_instance()!=Some(work.instance){
            return self.reject_work(work,"Recorder foreground owner changed".into())
        }
        if let Err(error)=self.open_capture(){return self.reject_work(work,error.to_string())}
        let terminal_owner=match &work.payload{Payload::Ui{window,action}=>(*window,action_request(action).unwrap_or(0)),_=>(0,0)};
        let result=match work.payload{
            Payload::Ui{window,action}=>self.ui(window,action,Some(receipt)),
            Payload::Tile(buffer)=>self.command(CaptureCommand::Toggle(crate::mapping::buffer(buffer)),Purpose::Action{window:0,request:0,service:Some(receipt)}),
            Payload::Reconcile=>self.command(CaptureCommand::Reconcile,Purpose::Action{window:0,request:0,service:Some(receipt)}),
            Payload::QuickSave{buffer,seconds}=>self.command(CaptureCommand::ReadSnapshot,Purpose::QuickSave{buffer,seconds,service:receipt}),
            Payload::BootResume(admission)=>{
                let request=u64::try_from(receipt.0).map_err(|_|unavailable("Invalid boot proof request"))?;
                app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).boot=Some(BootCapture{request,epoch:self.epoch,instance:receipt.1,admission:admission.clone(),proof:None});
                let prepared=self.command_for(receipt.1,CaptureCommand::RequestPcmProof{request,after_nanos:admission.after_nanos},Purpose::Silent)
                    .and_then(|()|self.command_for(receipt.1,CaptureCommand::ResumeIfIntent{expected_revision:admission.capture_revision},Purpose::BootResume{receipt,admission}));
                if let Err(error)=prepared{
                    retire_boot(self.epoch,receipt);let report=crate::boot::admission_failed(receipt.0,error);
                    let settled=service::finish(receipt.0,receipt.1);forget_service_work(receipt.0,receipt.1);return report.and(settled)
                }Ok(())
            }
            Payload::Retention{expected_generation}=>self.command_for(receipt.1,CaptureCommand::MaintainRetention{expected_generation},Purpose::Retention{receipt,generation:expected_generation}),
            Payload::SettingsApply=>self.command(CaptureCommand::SettingsApply,Purpose::Action{window:0,request:0,service:Some(receipt)}),
            Payload::Calibration{request,completion}=>return self.calibrate(request,completion,receipt),
            Payload::RejectQuickSave{..}=>return self.settle(0,0,Some(receipt),Err("Invalid Quick Save duration or buffer".into())),
            Payload::FrozenExport(_)|Payload::RecoverSaves|Payload::Recompress{..}=>unreachable!("process-owned payload dispatched above"),
        };
        match result{Ok(())=>Ok(()),Err(error)=>self.settle(terminal_owner.0,terminal_owner.1,Some(receipt),Err(error.to_string()))}
    }
    fn reject_work(&mut self,work:AcceptedWork,message:String)->Result<()>{
        self.stage(TurnStage::Releasing);let result=service_rejected(work,message);self.stage(TurnStage::Settled);result
    }
    fn reject_pending(&mut self,message:&str){
        self.reject_pending_for(None,message);
    }
    fn reject_pending_for(&mut self,instance:Option<u64>,message:&str){
        for _ in 0..self.pending_work.len(){
            let Some(work)=self.pending_work.pop_front()else{break};
            if instance.is_some_and(|instance|instance!=work.instance){self.pending_work.push_back(work);continue}
            let previous=self.turn.replace(TurnReceipt::work(&work));
            match crate::process_errors::guard("Reject pending capture work",||self.reject_work(work,message.into())){
                Some(Ok(()))=>{},Some(Err(error))=>{
                    crate::process_errors::guard("Pending rejection diagnostic",||log(&self.environment.platform,&error.to_string()));
                    crate::process_errors::guard("Pending rejection error cleanup",||drop(error));
                },
                None=>self.reconcile_panicked_turn(),
            }
            self.turn=previous;
        }
    }
    fn drain_pending(&mut self){
        // A rejected attachment retains work; never spin on an item requeued by
        // run_event while the exact attachment's bounded retry is pending.
        for _ in 0..self.pending_work.len(){
            let Some(work)=self.pending_work.pop_front()else{break};self.run_event(Event::ServiceWork(work));
        }
    }
    fn ui(&mut self,owner:i64,action:Action,receipt:Option<(i64,u64)>)->Result<()>{
        match action{
            Action::CaptureUi{foreground,visualizer}=>{
                self.presence.insert(owner,(foreground,visualizer));
                self.reconcile_binding(owner)
            }
            Action::ToggleCapture{request,buffer,connection,command_generation}=>{
                let binding=crate::capture_binding::status(owner);
                if !self.connections.get(&owner).is_some_and(|(epoch,status,token)|*epoch==self.epoch&&*status==binding&&*token==connection)||
                    binding.instance.is_none()||binding.instance!=self.service||binding.instance!=service::running_instance()||
                    !self.snapshot.is_some_and(|snapshot|snapshot.generation==command_generation){
                    return Err(unavailable("Recorder connection changed"))
                }
                self.command(CaptureCommand::ToggleIf{slot:crate::mapping::buffer(buffer),expected_generation:command_generation},Purpose::Action{window:owner,request,service:receipt})
            }
            Action::PrepareTimeline{request,buffer}=>{
                let result=(||->Result<()>{
                    let output=self.read_output()?;
                    let instance=self.service.ok_or_else(||unavailable("Recorder Service unavailable"))?;
                    self.command_for(instance,CaptureCommand::PinRange{slot:crate::mapping::buffer(buffer),start_seconds:0.,end_seconds:f64::MAX},Purpose::Timeline{window:owner,request,buffer,instance,output})
                })();
                if let Err(error)=result{self.queue_timeline(TimelineDelivery{window:owner,request,buffer,epoch:self.epoch,instance:self.service,output:None,result:Err(error.to_string())});}
                Ok(())
            }
            Action::ReleaseTimeline(request)=>{let retired=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).leases.remove(&(owner,request));drop(retired);Ok(())}
            Action::Export{request,target:Timeline::Buffer{..},..}=>export_rejected(owner,request,receipt,"Export was not frozen at its admission boundary".into()),
            Action::Clear{request,buffer}=>{
                let receipt=receipt.ok_or_else(||unavailable("Clear has no started lifetime"))?;
                if !self.clears.is_empty(){return Err(unavailable("A buffer Clear is already in progress"))}
                let key=(owner,request);
                let id=u64::try_from(receipt.0).map_err(|_|unavailable("Invalid clear ticket"))?;
                let expected_generation=self.snapshot.ok_or_else(||unavailable("Clear snapshot unavailable"))?.generation;
                self.clears.insert(key,ClearOwner{id,service:receipt,buffer});
                if let Err(error)=self.command(CaptureCommand::Clear{id,slot:crate::mapping::buffer(buffer),expected_generation},Purpose::Clear{window:owner,request,buffer,service:receipt}){
                    self.clears.remove(&key);return Err(error)
                }
                self.clear_key=Some(key);self.clear=Some(Progress{owner:request,message:"Clearing…".into(),fraction:None,cancellable:true});
                if let Err(error)=self.publish_capture(){log(&self.environment.platform,&error.to_string());}
                Ok(())
            }
            Action::CancelClear(request)=>{if let Some(clear)=self.clears.get(&(owner,request)).filter(|clear|service::running_instance()==Some(clear.service.1)){
                let instance=clear.service.1;let id=clear.id;
                self.command_for(instance,CaptureCommand::CancelClear{id},Purpose::Silent)?;
            }Ok(())}
            Action::Preview{target,phase:reverb_ui::PreviewPhase::Stop,..}=>crate::playback::stop_target(owner,&target),
            Action::Preview{target:Timeline::Buffer{slot,lease},selection,phase}=>{
                let held=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).leases.get(&(owner,lease)).filter(|held|held.buffer==slot).cloned().ok_or_else(||unavailable("Range preview expired"))?;
                crate::playback::buffer_preview(owner,Timeline::Buffer{slot,lease},held.lease,selection,phase)
            }
            Action::LoadWaveform(target@Timeline::Buffer{lease,..})=>{
                let held=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).leases.get(&(owner,lease)).cloned().ok_or_else(||unavailable("Range waveform expired"))?;
                crate::library::buffer_waveform(owner,target,held.lease)
            }
            Action::RetryTiles=>settings_controller().ok_or_else(||unavailable("Settings owner unavailable"))?.refresh_tiles(),
            action@(Action::HydrateSettings(_)|Action::CancelSettingsHydration(_)|Action::ResolveAudio{..}|Action::SaveSettings{..}|Action::ChooseDirectory(_)|Action::InspectDirectory(_)|Action::HydrateOnboarding(_)|Action::FinishOnboarding{..}|Action::Calibration{..}|Action::PutTile{..}|Action::AddTile(_)|Action::DeleteTile{..})=>{
                if settings_controller().ok_or_else(||unavailable("Settings owner unavailable"))?.submit(owner,&action)?{Ok(())}else{Err(Error::Invalid("Settings action was not consumed".into()))}
            }
            Action::RequestPermissions=>crate::permissions::request_all(owner),
            Action::ReviewAutoStart(request)=>crate::permissions::review_auto_start(owner,request),
            Action::RequestPermission(permission)=>crate::permissions::request(owner,permission),
            Action::RestartOffer{review}=>crate::permissions::restart_offer(owner,review),
            action@(Action::IncidentsVisible(_)|Action::RefreshIncidents|Action::MarkIncident{..}|Action::DeleteIncidents{..})=>self.history.submit(owner,action),
            action@(Action::PrepareRecording(_)|Action::PlayRecording(_)|Action::PauseRecording(_)|Action::TogglePlayback(_)|Action::Seek{..}|Action::Preview{..})=>crate::playback::submit(owner,action),
            action@(Action::RefreshLibrary{..}|Action::LibraryVisible(_)|Action::RetrySaves|Action::LoadWaveform(_)|Action::CancelExport(_)|Action::Trim{..}|Action::Rename{..}|Action::Share(_)|Action::OpenExternal(_)|Action::DeleteRecordings{..}|Action::UndoDelete(_)|Action::CommitDelete(_))=>{let lifetime=self.owned_library(receipt);crate::library::submit_with_owned_lifetime(owner,action,lifetime)},
            Action::Copy{label,text}=>self.clipboard(label,text),
            Action::OpenRepository(request)=>self.open_repository(owner,request),
            Action::AckFeedback(id)=>acknowledge_feedback(id),
            Action::Export{target:Timeline::Recording(target),request,selection}=>{let action=Action::Trim{request,target,selection};let lifetime=self.owned_library(receipt);crate::library::submit_with_owned_lifetime(owner,action,lifetime)},
            Action::EditText(_)|Action::EndTextEdit(_)|Action::Announce(_)|Action::AnnounceResource(_)=>Err(Error::Invalid("Window-local action escaped its owner".into())),
        }
    }
    fn calibrate(&mut self,request:crate::settings::CalibrationRequest,completion:crate::settings::CalibrationCompletion,receipt:(i64,u64))->Result<()>{
        let key=(request.token,request.request);let mut completion=Some(completion);let mut inserted=None;
        let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
        let prepared=(||->Result<()>{
            let episode=ingress.calibration_episodes.get_mut(&key).ok_or_else(||unavailable("Calibration owner retired"))?;
            if episode.control==Some(crate::capture::CalibrationAction::Cancel){return Err(unavailable("Calibration cancelled"))}
            if !matches!(request.phase,reverb_ui::CalibrationPhase::Timed|reverb_ui::CalibrationPhase::Hold{..}){return Err(unavailable("Calibration control has no start authority"))}
            let input=crate::mapping::input(request.input)?;
            self.replies.try_reserve(1).map_err(|_|unavailable("Recorder result capacity unavailable"))?;
            self.panic_drains.try_reserve(1).map_err(|_|unavailable("Recorder terminal capacity unavailable"))?;
            let capture=self.capture.clone().ok_or_else(||unavailable("Recorder storage unavailable"))?;
            let id=episode.id;let held=matches!(request.phase,reverb_ui::CalibrationPhase::Hold{..});
            self.calibrations.insert(id,CalibrationOwner{request,completion:completion.take(),service:receipt,failure:None});inserted=Some(id);
            self.stage(TurnStage::CalibrationOffering{id,epoch:self.epoch,instance:receipt.1});
            let receive=match capture.submit_for(receipt.1,CaptureCommand::StartCalibration{id,pressed_at_nanos:episode.at_nanos,held,expected:Some(input),initial_control:episode.control}){
                Ok(receive)=>receive,Err(error)=>{self.stage(TurnStage::Local);return Err(error)}
            };
            self.replies.push_back((self.epoch,Purpose::CalibrationStarted(id),receive));self.stage(TurnStage::CalibrationOwned(id));
            // Pending control, native admission and active destination form one ingress transaction.
            episode.control=None;episode.active=Some((self.epoch,receipt.1));Ok(())
        })();
        drop(ingress);
        if let Err(error)=prepared{
            self.stage(TurnStage::Local);
            if let Some(id)=inserted{return self.complete_calibration(id,Err(error))}
            let settled=service::finish(receipt.0,receipt.1);forget_service_work(receipt.0,receipt.1);
            if let Some(completion)=completion{crate::process_errors::guard("Calibration completion",||completion(Err(error)));}
            self.stage(TurnStage::Settled);return settled
        }Ok(())
    }
    fn complete_calibration(&mut self,id:u64,result:Result<crate::settings::CalibratedAudio>)->Result<()>{
        let Some(owner)=self.calibrations.get(&id)else{return Ok(())};
        self.turn=Some(TurnReceipt{key:Some(owner.service),route:TurnRoute::Calibration{window:owner.request.token,request:owner.request.request},stage:TurnStage::Local});
        let result=finish_calibration(self.calibrations.get_mut(&id).unwrap(),result);
        self.calibrations.remove(&id);self.stage(TurnStage::Settled);result
    }
    fn calibration_control(&mut self,key:(i64,u64))->Result<()>{
        let command={let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            ingress.calibration_episodes.get_mut(&key).and_then(|episode|{
                let(epoch,instance)=episode.active?;if epoch!=self.epoch{return None}
                episode.control.take().map(|action|(episode.id,instance,action))
            })};
        let Some((id,instance,action))=command else{return Ok(())};
        if !self.calibrations.contains_key(&id){return Ok(())}
        if self.turn.is_none(){if let Some(owner)=self.calibrations.get(&id){self.turn=Some(TurnReceipt{key:Some(owner.service),route:TurnRoute::Calibration{window:owner.request.token,request:owner.request.request},stage:TurnStage::CalibrationOwned(id)});}}
        if let Err(error)=self.command_for(instance,CaptureCommand::CalibrationControl{id,action},Purpose::CalibrationControl(id)){
            if let Some(owner)=self.calibrations.get_mut(&id){if owner.failure.is_none(){owner.failure=Some(error);}}
            let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
            if let Some(episode)=ingress.calibration_episodes.get_mut(&key){episode.control=Some(crate::capture::CalibrationAction::Cancel);}
        }
        Ok(())
    }
    fn clipboard(&self,label:String,text:String)->Result<()>{self.environment.platform.with_env(|env|{
        let clipboard=self.environment.platform.service(env,"clipboard")?;let label=env.new_string(label)?;let text=env.new_string(text)?;
        let clip=env.call_static_method("android/content/ClipData","newPlainText","(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Landroid/content/ClipData;",&[(&label).into(),(&text).into()])?.l()?;
        env.call_method(clipboard,"setPrimaryClip","(Landroid/content/ClipData;)V",&[(&clip).into()])?;Ok(())
    })}
    fn open_repository(&self,owner:i64,request:u64)->Result<()>{
        let platform=self.environment.platform.clone();let claimed=Arc::new(AtomicBool::new(false));let callback_claim=claimed.clone();
        let posted=platform.with_env(|env|dispatch::post(&platform,env,0,move|env|{
            if callback_claim.swap(true,Ordering::AcqRel){return Ok(())}
            let mut terminal=RepositoryTerminal{window:owner,request,opened:false};
            let Some(window)=window::get(owner)else{return Ok(())};
            if !window.ui.lock().map_err(|_|unavailable("Window state poisoned"))?.repository_pending(request){return Ok(())}
            let launched=bridge::rust_frame(env,16,|env|{
                let action=env.new_string("android.intent.action.VIEW")?;let url=env.new_string("https://github.com/SmallThingz/reverb")?;
                let uri=env.call_static_method("android/net/Uri","parse","(Ljava/lang/String;)Landroid/net/Uri;",&[(&url).into()])?.l()?;
                let intent=env.new_object("android/content/Intent","(Ljava/lang/String;Landroid/net/Uri;)V",&[(&action).into(),(&uri).into()])?;
                env.call_method(window.activity.as_obj(),"startActivity","(Landroid/content/Intent;)V",&[(&intent).into()])?;Ok(())
            });
            let classified=(||->Result<bool>{match launched{
                Ok(())=>Ok(true),
                Err(primary)=>{
                    let Some(thrown)=bridge::take_exception(env)? else{return Err(primary)};
                    let modeled=env.is_instance_of(&*thrown,"java/lang/RuntimeException");
                    match modeled{
                        Ok(true) if matches!(primary,Error::Java(jni::errors::Error::JavaException))=>Ok(false),
                        other=>{
                            if other.is_err(){let _=env.exception_clear();}
                            match env.throw(&*thrown){Ok(())=>Err(primary),Err(secondary)=>Err(Error::Secondary{primary:Box::new(primary),secondary:Box::new(secondary.into())})}
                        }
                    }
                }
            }})();
            let classified=bridge::normalize_pending(env,classified);
            // Only the request terminal may retry, never the ACTION_VIEW side effect.
            terminal.opened=classified.as_ref().is_ok_and(|opened|*opened);
            classified.map(|_|())
        }).map(|_|()));
        if posted.is_err()&&!claimed.swap(true,Ordering::AcqRel){enqueue_terminal(owner,Update::RepositoryOpened{request,opened:false},None);}
        posted
    }
    fn capture_event(&mut self,epoch:u64,revision:u64,event:CaptureEvent)->Result<()>{
        if epoch!=self.epoch{return Ok(())}
        match event{
            CaptureEvent::State(snapshot)=>{
                if self.capture_closing||snapshot.service_instance!=self.service||snapshot.service_instance!=service::running_instance()||revision<=self.sample_revision{return Ok(())}
                if snapshot.ready{self.capture_retry=Duration::from_millis(250);}
                let geometry_changed=self.snapshot.is_none_or(|previous|previous.ready!=snapshot.ready||previous.format!=snapshot.format);
                self.last_generation=self.last_generation.max(snapshot.generation);
                self.snapshot=Some(snapshot);
                app()?.sticky.store(snapshot.ready&&snapshot.intent.enabled&&snapshot.active.is_some(),Ordering::Release);
                self.sample_revision=revision;
                let notice=if let Some(service)=self.service.filter(|id|service::running_instance()==Some(*id)){
                    service::capture_snapshot(service,self.sample_revision,snapshot)
                }else{Ok(())};
                if geometry_changed{if let Err(error)=self.refresh_output(){log(&self.environment.platform,&error.to_string());}}
                let tiles=self.publish_tiles(snapshot,false);let published=self.publish_capture();notice.and(tiles).and(published)
            }
            CaptureEvent::MaintenanceNeeded{generation}=>{
                let Some(instance)=self.service.filter(|id|service::running_instance()==Some(*id))else{return Ok(())};
                if let Err(error)=service::request_retention(instance,generation){
                    let declined=self.command_for(instance,CaptureCommand::RetentionDeclined{expected_generation:generation},Purpose::Silent);
                    log(&self.environment.platform,&error.to_string());declined
                }else{Ok(())}
            }
            CaptureEvent::IntentAccepted{..}|CaptureEvent::IntentHydrated{..}|CaptureEvent::CaptureFailed{..}=>Ok(()), // synchronously reserved by ingress
            CaptureEvent::PcmAdmitted{service_instance,generation,continuity,input_epoch,intent_revision,request,read_started_at_nanos,read_ended_at_nanos}=>{
                let Some(capture)=self.capture.clone()else{return Ok(())};
                if Some(service_instance)!=self.service||read_ended_at_nanos<read_started_at_nanos{return Ok(())}
                let proof=BootProof{generation,continuity,input_epoch,intent_revision};
                let check:Arc<dyn Fn()->bool+Send+Sync>=Arc::new(move||{
                    let same_actor=APPLICATION.get().is_some_and(|owner|{let ingress=owner.ingress.lock().unwrap_or_else(|e|e.into_inner());
                        ingress.capture_epoch==epoch&&!ingress.capture_retiring&&ingress.service_instance==Some(service_instance)});
                    same_actor&&service::running_instance()==Some(service_instance)&&capture.is_proof_current(service_instance,generation,continuity,input_epoch,intent_revision,request)
                });
                // A current manual PCM proof clears notices independently of a retired
                // helper. A stale event never rearms an older demand over a newer one.
                if !check(){return Ok(())}
                let helper_current=move||APPLICATION.get().is_some_and(|owner|owner.ingress.lock().unwrap_or_else(|e|e.into_inner()).boot.as_ref()
                    .is_some_and(|boot|boot.request==request&&boot.epoch==epoch&&boot.instance==service_instance&&boot.proof.is_some_and(|bound|bound.generation==proof.generation&&bound.continuity==proof.continuity&&bound.intent_revision==proof.intent_revision&&proof.input_epoch>=bound.input_epoch)&&read_started_at_nanos>=boot.admission.after_nanos));
                let helper=if request!=0&&helper_current(){
                    let current=check.clone();crate::boot::capture_confirmed_checked(request as i64,Arc::new(move||helper_current()&&current()))
                }else{Ok(())};
                let notices=crate::boot::capture_resumed_checked(check);helper.and(notices)
            }
            CaptureEvent::Visualization{service_instance:instance,owner,registration_epoch,generation,continuity,slot,frame}=>{
                if Some(instance)!=self.service||service::running_instance()!=Some(instance){return Ok(())}
                let Some((&window,&lease))=self.bindings.iter().find(|(_,lease)|lease.token==owner&&lease.visualize)else{return Ok(())};
                if !self.capture_closing&&self.windows.contains(&window)&&
                    self.snapshot.is_some_and(|snapshot|snapshot.ready&&snapshot.active==Some(slot)&&snapshot.generation==generation&&snapshot.continuity==continuity)&&
                    self.presence.get(&window).is_some_and(|(_,visualizer)|visualizer.is_some()){
                    queue_blob(BlobDelivery{window,lease,registration_epoch,stamp:CaptureStamp{epoch,instance,generation,continuity,input_epoch:self.snapshot.unwrap().input_epoch,slot:crate::mapping::ui_buffer(slot)},
                        frame:reverb_ui::BlobFrame{buffer:crate::mapping::ui_buffer(slot),activity:frame.activity,
                            silence_suppressed:frame.silence_suppressed,bands:Arc::from(frame.bins)}})?;
                }
                Ok(())
            }
            CaptureEvent::ClearProgress{slot,original,remaining}=>{
                if self.clear_key.and_then(|key|self.clears.get(&key)).is_some_and(|owner|crate::mapping::buffer(owner.buffer)==slot){
                    if let Some(progress)=self.clear.as_mut(){progress.fraction=Some(if original.filled_bytes==0{1.}else{1.-remaining.filled_bytes as f32/original.filled_bytes as f32});}
                }
                self.publish_capture()
            }
            CaptureEvent::CalibrationProgress{id,state}=>{
                if let Some(owner)=self.calibrations.get(&id){
                    window::publish(owner.request.token,Update::CalibrationProgress(reverb_ui::CalibrationProgress{
                        request:owner.request.request,fraction:state.fraction,sample_rate:state.sample_rate.unwrap_or(0),
                        elapsed_millis:state.elapsed_millis,held:state.held,peaks:state.peaks,
                    }))?;
                }
                Ok(())
            }
            CaptureEvent::CalibrationFinished{id,result}=>{
                if let Some(owner)=self.calibrations.get(&id){
                    let result=result.map_err(|failure|unavailable(format!("Calibration {failure:?}")))
                        .and_then(|result|crate::settings::CalibratedAudio::from_capture(&owner.request,result));
                    return self.complete_calibration(id,result)
                }Ok(())
            }
            CaptureEvent::IncidentRevision(_)=>self.history.refresh(),
            CaptureEvent::Fault{operation,message}=>feedback(None,format!("{operation}: {message}"),true),
            CaptureEvent::Terminated=>{
                self.finish_panic_drains(epoch,None);
                self.forget_capture();self.snapshot=None;self.capture_closing=false;
                self.reject_pending("Recorder ended before accepting pending work");
                let ids:Vec<_>=self.calibrations.keys().copied().collect();
                for id in ids{self.run_event(Event::Reply(epoch,Purpose::CalibrationStarted(id),Err(unavailable("Recorder ended during calibration"))));}
                let published=self.publish_capture();
                self.terminal_retry=None;self.capture_retry_at=Some(Instant::now()+self.capture_retry);
                self.capture_retry=(self.capture_retry*2).min(Duration::from_secs(30));published
            }
        }
    }
    fn publish_tiles(&self,snapshot:CaptureSnapshot,refresh_system:bool)->Result<()>{
        let Some(instance)=snapshot.service_instance.filter(|id|Some(*id)==self.service&&service::running_instance()==Some(*id))else{return Ok(())};
        if self.capture_closing{return Ok(())}
        crate::tiles::publish_runtime(instance,self.epoch,prefs::RecordingTileSnapshot{
            listening:snapshot.active.is_some(),active:snapshot.active.or(snapshot.intent.slot),
            one_shot_enabled:snapshot.enabled[0],one_shot_full:snapshot.one_shot.full,looping_enabled:snapshot.enabled[1],
            one_shot_seconds:snapshot.one_shot.duration_seconds as f32,looping_seconds:snapshot.looping.duration_seconds as f32,
            duration_counters_known:true,command_generation:Some(snapshot.generation),capture_pending:false,
        },refresh_system)
    }
    fn publish_capture(&self)->Result<()>{
        let mut value=reverb_ui::Capture{command_generation:self.last_generation,save:self.save.clone(),clear:self.clear.clone(),..Default::default()};
        if let Some(snapshot)=self.snapshot{apply_capture_snapshot(&mut value,snapshot);}
        let mut failure=None;
        for &owner in &self.windows{
            let status=crate::capture_binding::status(owner);
            let mut next=value.clone();next.connection=self.connections.get(&owner).map_or(0,|(_,_,token)|*token);
            if status.instance.is_none()||status.instance!=service::running_instance()||status.instance!=self.service||self.capture_closing{
                next.ready=false;next.recording=None;
            }
            if let Err(error)=queue_capture(owner,CaptureDelivery{epoch:self.epoch,status,value:next}){if failure.is_none(){failure=Some(error)}}
        }
        failure.map_or(Ok(()),Err)
    }
    fn reply(&mut self,epoch:u64,purpose:Purpose,result:Result<CaptureReply>)->Result<()>{
        let completed=matches!((&purpose,&result),
            (Purpose::QuickPinned{..},Ok(CaptureReply::Range(_)))|(Purpose::Clear{..},Ok(CaptureReply::Clear(_)))|
            (Purpose::BootResume{..},Ok(CaptureReply::Resume(_))));
        let result=if epoch==self.epoch||completed{result}else{Err(unavailable("Recorder owner changed before reply"))};
        if epoch==self.epoch&&result.is_ok(){
            let receipt=match &purpose{
                Purpose::Action{service,..}=>*service,Purpose::Clear{service,..}=>Some(*service),
                Purpose::Retention{receipt,..}|Purpose::BootResume{receipt,..}=>Some(*receipt),_=>None,
            };
            if let Some((_,instance))=receipt{if let Err(error)=crate::tiles::refresh_runtime(instance,epoch){crate::report_unexpected(&format!("Refresh tiles: {error}"));}}
        }
        match purpose{
            Purpose::BootResume{receipt,admission:_}=>{
                use crate::capture::ResumeOutcome;
                let report=match result{
                    Ok(CaptureReply::Resume(ResumeOutcome::AwaitingPcm(snapshot)))=>{
                        (||->Result<()>{
                            self.replies.try_reserve(1).map_err(|_|unavailable("Recorder result capacity unavailable"))?;
                            let capture=self.capture.as_ref().ok_or_else(||unavailable("Recorder owner unavailable"))?;
                            let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
                            if ingress.capture_epoch!=epoch||ingress.capture_retiring||ingress.service_instance!=Some(receipt.1){return Ok(())}
                            let Some(boot)=ingress.boot.as_mut().filter(|boot|boot.epoch==epoch&&boot.instance==receipt.1&&boot.request==receipt.0 as u64)else{return Ok(())};
                            if snapshot.service_instance!=Some(receipt.1){return Err(unavailable("Boot reply Service mismatch"))}
                            boot.proof=Some(BootProof{generation:snapshot.generation,continuity:snapshot.continuity,input_epoch:snapshot.input_epoch,intent_revision:snapshot.intent_revision});
                            // The exact typed outcome, not State, binds fallback Select.
                            // Rearm once here to cover PCM emitted before this reply.
                            let receive=capture.submit_for(receipt.1,CaptureCommand::RequestPcmProof{request:boot.request,after_nanos:boot.admission.after_nanos})?;
                            drop(ingress);self.replies.push_back((epoch,Purpose::Silent,receive));Ok(())
                        })().or_else(|error|{retire_boot(epoch,receipt);crate::boot::admission_failed(receipt.0,error)})
                    }
                    Ok(CaptureReply::Resume(ResumeOutcome::Superseded))=>{retire_boot(epoch,receipt);crate::boot::admission_superseded(receipt.0)}
                    Ok(CaptureReply::Resume(ResumeOutcome::Failed{reason,intent_cleared,error}))=>{
                        retire_boot(epoch,receipt);
                        let terminal=crate::boot::capture_failed(receipt.0,boot_failure(reason),intent_cleared);
                        if let Some(error)=error{log(&self.environment.platform,&error.to_string());}
                        terminal
                    }
                    Ok(_)=>{retire_boot(epoch,receipt);crate::boot::admission_failed(receipt.0,unavailable("Boot resume reply mismatch"))}
                    Err(error)=>{retire_boot(epoch,receipt);crate::boot::admission_failed(receipt.0,error)}
                };
                let settled=service::finish(receipt.0,receipt.1);forget_service_work(receipt.0,receipt.1);report.and(settled)
            }
            Purpose::Retention{receipt,generation}=>{
                if result.is_err(){let _=self.command_for(receipt.1,CaptureCommand::RetentionDeclined{expected_generation:generation},Purpose::Silent);}
                self.settle(0,0,Some(receipt),result.map(|_|()).map_err(|error|error.to_string()))
            }
            Purpose::CalibrationControl(id)=>{
                if let Err(error)=result{if let Some(owner)=self.calibrations.get_mut(&id){
                    if owner.failure.is_none(){owner.failure=Some(error);}
                    let key=(owner.request.token,owner.request.request);
                    if let Some(episode)=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner()).calibration_episodes.get_mut(&key){episode.control=Some(crate::capture::CalibrationAction::Cancel);}
                }}Ok(())
            }
            Purpose::Silent=>result.map(|_|()),
            Purpose::Teardown(instance)=>{
                if epoch!=self.epoch{return Ok(())}
                let outcome=match result{
                    Ok(CaptureReply::Retired{service_instance:Some(retired),outcome}) if retired==instance=>outcome,
                    Err(error)=>{log(&self.environment.platform,&format!("Recorder terminal has no retirement proof: {error}"));return Ok(())},
                    _=>{crate::report_unexpected("Recorder terminal lacks matching retirement proof");return Ok(())},
                };
                {let mut ingress=app()?.ingress.lock().unwrap_or_else(|e|e.into_inner());
                    if ingress.retirement!=Some((epoch,instance)){return Ok(())}
                    // Only this owner-minted typed boundary proves native retirement.
                    // Generic error/channel loss leaves the exact owner quarantined.
                    ingress.retirement=None;ingress.capture_retiring=false;
                    if ingress.attached_instance==Some(instance){ingress.attached_instance=None;}
                }
                self.capture_closing=false;self.terminal_retry=None;
                if self.panic_drains.iter().any(|turn|matches!(turn.stage,TurnStage::OfferingCapture{epoch:e,instance:i}|TurnStage::CalibrationOffering{epoch:e,instance:i,..} if e==epoch&&i==instance)){
                    if let Err(error)=service::capture_state(instance,false){log(&self.environment.platform,&error.to_string());}
                }
                self.finish_panic_drains(epoch,Some(instance));
                match outcome{
                    Ok(snapshot)=>self.snapshot=Some(snapshot),
                    Err(error)=>{self.snapshot=None;let _=feedback(None,error.to_string(),true);}
                }
                // Retain the same process-owned stores through native Service churn.
                let attached=self.attach_capture();let bindings=self.reconcile_bindings();let published=self.publish_capture();
                self.drain_pending();attached.and(bindings).and(published)
            }
            Purpose::CalibrationStarted(id)=>{
                if let Err(error)=result{return self.complete_calibration(id,Err(error))}
                Ok(())
            }
            Purpose::Action{window,request,service}=>self.settle(window,request,service,result.map(|_|()).map_err(|e|e.to_string())),
            Purpose::Clear{window,request,buffer:_,service}=>{
                self.clears.remove(&(window,request));if self.clear_key==Some((window,request)){self.clear=None;self.clear_key=None;}
                let published=self.publish_capture();let ended=self.settle(window,request,Some(service),result.map(|_|()).map_err(|e|e.to_string()));
                published.and(ended)
            }
            Purpose::Timeline{window:owner,request,buffer,instance,output}=>{
                let mut pinned_output=Some(output.clone());
                let result=result.and_then(|reply|match reply{
                    CaptureReply::Range(range)=>range.map(|range|{pinned_output=Some(output.with_applied(range.applied)?);Ok(range.lease)}).transpose(),
                    _=>Err(Error::Invalid("Range reply mismatch".into()))});
                self.queue_timeline(TimelineDelivery{window:owner,request,buffer,epoch,instance:Some(instance),output:pinned_output,result:result.map_err(|error|error.to_string())});
                Ok(())
            }
            Purpose::QuickSave{buffer,seconds,service}=>{
                let prepared=(||->Result<()>{
                    let snapshot=match result?{CaptureReply::Snapshot(snapshot)=>snapshot,_=>return Err(unavailable("Quick save snapshot unavailable"))};
                    let output=self.read_output()?.with_applied(snapshot.applied)?;
                    if buffer.is_none()&&!output.config.quick_save_enabled{return Err(unavailable("Notification Quick Save is disabled"))}
                    let slot=buffer.or_else(||snapshot.intent.slot.map(crate::mapping::ui_buffer))
                        .or_else(||snapshot.active.map(crate::mapping::ui_buffer)).ok_or_else(||unavailable("No audio buffer selected"))?;
                    let seconds=seconds.unwrap_or(output.config.quick_save_seconds.max(1) as u32);
                    if !(1..=86_400).contains(&seconds){return Err(unavailable("Invalid Quick Save duration"))}
                    // Pin the entire post-flush immutable range. Resolve the suffix
                    // against its returned duration, never stale live-buffer offsets.
                    service::saving(service.0,service.1)?;
                    self.command(CaptureCommand::PinRecent{slot:Some(crate::mapping::buffer(slot)),seconds:f64::from(seconds)},
                        Purpose::QuickPinned{service,buffer:slot,seconds,output})
                })();
                match prepared{Ok(())=>Ok(()),Err(error)=>self.settle(0,0,Some(service),Err(error.to_string()))}
            }
            Purpose::QuickPinned{service,buffer,seconds,output}=>{
                if let Err(error)=check_service_work(service.0,service.1){return self.settle(0,0,Some(service),Err(error.to_string()))}
                match result{
                    Ok(CaptureReply::Range(Some(range)))=>{
                        let output=match output.with_applied(range.applied){Ok(value)=>value,Err(error)=>return self.settle(0,0,Some(service),Err(error.to_string()))};
                        let lease=range.lease;let end=lease.duration_seconds;
                        let selection=match output.selection(Selection{start:(end-f64::from(seconds)).max(0.),end,edge:reverb_ui::Edge::Start},end){
                            Ok(selection)=>selection,Err(error)=>return self.settle(0,0,Some(service),Err(error.to_string()))};
                        if let Err(error)=output.validate_selected(&lease,selection){return self.settle(0,0,Some(service),Err(error.to_string()))}
                        let payload=service::FrozenExport{window:0,request:0,slot:buffer,parent:Arc::new(lease),selection,config:output.config,destination:output.destination};
                        let lifetime=self.owned_library(Some(service)).unwrap();crate::library::export_frozen_owned(payload,lifetime)
                    }
                    Ok(CaptureReply::Range(None))=>{let settled=self.settle(0,0,Some(service),Ok(()));let report=feedback(None,"No audio to save".into(),false);settled.and(report)}
                    Err(error)=>self.settle(0,0,Some(service),Err(error.to_string())),
                    _=>self.settle(0,0,Some(service),Err("Quick save range reply mismatch".into())),
                }
            }
        }
    }
}
fn finish_calibration(owner:&mut CalibrationOwner,result:Result<crate::settings::CalibratedAudio>)->Result<()>{
    let result=owner.failure.take().map_or(result,Err);
    let result=check_service_work(owner.service.0,owner.service.1).and(result);
    let settled=service::finish(owner.service.0,owner.service.1);
    forget_service_work(owner.service.0,owner.service.1);
    if let Some(completion)=owner.completion.take(){crate::process_errors::guard("Calibration completion",||completion(result));}
    settled
}
fn apply_capture_snapshot(value:&mut reverb_ui::Capture,snapshot:CaptureSnapshot){
    value.command_generation=snapshot.generation;value.ready=snapshot.ready;
    value.recording=snapshot.active.map(crate::mapping::ui_buffer);
    value.preferred=snapshot.intent.slot.map(crate::mapping::ui_buffer);
    value.retention=Some(crate::mapping::ui_mode(snapshot.retention));
    for(index,data)in [snapshot.one_shot,snapshot.looping].into_iter().enumerate(){
        value.buffers[index]=reverb_ui::BufferData{enabled:snapshot.enabled[index],full:data.full,seconds:data.duration_seconds,bytes:data.filled_bytes};
    }
}
pub fn settle_request(window:i64,request:u64,result:std::result::Result<(),String>)->Result<()>{terminal(window,request,None,result)}
fn retry_terminal(pending:&Arc<Mutex<TerminalPost>>){
    let mut pending=pending.lock().unwrap_or_else(|e|e.into_inner());
    if pending.delivery.is_some(){pending.posting=false;pending.retry_at=Instant::now()+pending.backoff;pending.backoff=(pending.backoff*2).min(Duration::from_secs(30));}
}
fn post_terminal(pending:Arc<Mutex<TerminalPost>>)->Result<()>{
    let attempt=TerminalAttempt(pending.clone());let callback=pending.clone();
    let posted=Platform::get().and_then(|platform|platform.with_env(|env|dispatch::post(&platform,env,0,move|env|{
        let _attempt=attempt;
        let owner=callback.lock().unwrap_or_else(|e|e.into_inner()).delivery.as_ref().map(|delivery|delivery.window);
        let Some(owner)=owner else{return Ok(())};
        let Some(window)=window::get(owner)else{
            if let Some(delivery)=callback.lock().unwrap_or_else(|e|e.into_inner()).delivery.take(){if let Some(error)=delivery.failure{feedback(None,error,true)?;}}
            return Ok(())
        };
        let now=Platform::uptime(env)?;
        let mut ui=window.ui.lock().map_err(|_|unavailable("Window state poisoned"))?;
        let visible=APPLICATION.get().is_some_and(|owner|owner.ingress.lock().unwrap_or_else(|e|e.into_inner()).desired.get(&window.token).is_some_and(|(foreground,_)|*foreground));
        let Some(TerminalDelivery{update,failure,..})=callback.lock().unwrap_or_else(|e|e.into_inner()).delivery.take()else{return Ok(())};
        // All fallible preflight is done. Consume only at the reducer commit; effects
        // may fail afterwards, but cannot replay the accepted work or UI terminal.
        let effects=ui.update(update,now);drop(ui);
        let delivered=window.deliver(env,effects);let delivered=bridge::normalize_pending(env,delivered);
        if !visible||delivered.is_err(){if let Some(error)=failure{let _=feedback(None,error,true);}}
        delivered
    }).map(|_|())));
    posted
}
fn deliver_terminals(){
    let pending={let mut queue=TERMINALS.get_or_init(Default::default).lock().unwrap_or_else(|e|e.into_inner());
        queue.retain(|pending|pending.lock().unwrap_or_else(|e|e.into_inner()).delivery.is_some());queue.iter().cloned().collect::<Vec<_>>()};
    for pending in pending{
        let post={let mut item=pending.lock().unwrap_or_else(|e|e.into_inner());if item.delivery.is_none()||item.posting||Instant::now()<item.retry_at{false}else{item.posting=true;true}};
        if post{if let Err(error)=post_terminal(pending){if let Ok(platform)=Platform::get(){log(&platform,&format!("Deliver UI terminal: {error}"));}}}
    }
}
fn enqueue_terminal(window:i64,update:Update,failure:Option<String>){
    TERMINALS.get_or_init(Default::default).lock().unwrap_or_else(|e|e.into_inner()).push_back(Arc::new(Mutex::new(TerminalPost{
        delivery:Some(TerminalDelivery{window,update,failure}),posting:false,retry_at:Instant::now(),backoff:Duration::from_millis(250)})));
}
fn terminal(owner:i64,request:u64,service:Option<(i64,u64)>,result:std::result::Result<(),String>)->Result<()>{
    let result=service.map_or(Ok(()),|(ticket,instance)|check_service_work(ticket,instance).map_err(|e|e.to_string())).and(result);
    let settled=service.map_or(Ok(()),|(ticket,instance)|crate::service::finish(ticket,instance));
    if let Some((ticket,instance))=service{forget_service_work(ticket,instance);}
    let delivered=if owner!=0{
        let failure=result.as_ref().err().cloned();enqueue_terminal(owner,Update::Finished{request,result},failure);
        Ok(())
    }else if let Err(error)=result{feedback(None,error,true)}else{Ok(())};
    settled.and(delivered)
}
fn export_rejected(owner:i64,request:u64,receipt:Option<(i64,u64)>,message:String)->Result<()>{
    let admitted=if owner!=0{enqueue_terminal(owner,Update::ExportAdmitted{request,result:Err(message.clone())},None);Ok(())}else{Ok(())};
    let finished=terminal(owner,request,receipt,Err(message));
    admitted.and(finished)
}
fn action_request(action:&Action)->Option<u64>{match action{
    Action::ToggleCapture{request,..}|Action::Clear{request,..}|Action::Export{request,..}|
    Action::Trim{request,..}|Action::Rename{request,..}|Action::DeleteRecordings{request,..}=>Some(*request),_=>None,
}}
fn refresh_permissions(owner:i64)->Result<()>{crate::permissions::refresh(owner)}

#[cfg(test)]
mod regression {
    use super::*;

    fn output() -> ExportConfiguration {
        ExportConfiguration {
            config: RecorderConfiguration {
                input: prefs::AudioInput {
                    rate: 44_100, sample_format: prefs::PcmSampleFormat::Float,
                    channel: prefs::ChannelMode::Mono, source: prefs::AudioSourceMode::Default,
                    route: prefs::InputRouteMode::Auto,
                },
                output_format: prefs::ExportFormat::Wav, output_codec: prefs::ExportCodec::Pcm16,
                theme: prefs::AppThemeMode::Dark, flac_compression: 1,
                quick_save_enabled: false, quick_save_seconds: 15, auto_start_after_restart: true,
            },
            destination: Some("content://example/tree/pinned-destination".into()),
        }
    }

    fn applied() -> crate::capture::AppliedCaptureConfiguration {
        crate::capture::AppliedCaptureConfiguration {
            input: prefs::AudioInput {
                rate: 48_000, sample_format: prefs::PcmSampleFormat::Pcm16,
                channel: prefs::ChannelMode::Stereo, source: prefs::AudioSourceMode::Mic,
                route: prefs::InputRouteMode::BuiltinMic,
            },
            output_format: prefs::ExportFormat::Flac, output_codec: prefs::ExportCodec::Pcm16,
            flac_compression: 8, quick_save_enabled: true, quick_save_seconds: 120,
        }
    }

    #[test]
    fn applied_export_adopts_the_whole_cohort_but_not_destination_or_ui_policy() {
        let original = output();
        let cohort = applied();
        let bound = original.clone().with_applied(cohort).expect("supported applied cohort");
        assert_eq!(bound.config.input, cohort.input);
        assert_eq!(bound.config.output_format, cohort.output_format);
        assert_eq!(bound.config.output_codec, cohort.output_codec);
        assert_eq!(bound.config.flac_compression, cohort.flac_compression);
        assert_eq!(bound.config.quick_save_enabled, cohort.quick_save_enabled);
        assert_eq!(bound.config.quick_save_seconds, cohort.quick_save_seconds);
        assert_eq!(bound.destination, original.destination);
        assert_eq!(bound.config.theme, original.config.theme);
        assert_eq!(bound.config.auto_start_after_restart, original.config.auto_start_after_restart);
        assert_eq!(bound.limit().expect("bound limit"),
            prefs::export_frame_limit(cohort.output_format, cohort.input) as f64 / 48_000.);
    }

    #[test]
    fn invalid_applied_geometry_is_not_replaced_with_requested_preferences() {
        let mut cohort = applied();
        cohort.input.sample_format = prefs::PcmSampleFormat::Float;
        assert!(output().with_applied(cohort).is_err());
        cohort.input.sample_format = prefs::PcmSampleFormat::Pcm16;
        cohort.input.rate = 0;
        assert!(output().with_applied(cohort).is_err());
        cohort.input.rate = 384_001;
        assert!(output().with_applied(cohort).is_err());
    }

    #[test]
    fn background_action_receipt_matches_the_exact_accepted_work() {
        for payload in [Payload::Tile(Buffer::OneShot), Payload::Reconcile, Payload::SettingsApply] {
            let work = AcceptedWork { ticket: 17, instance: 23, payload };
            let before = TurnReceipt::work(&work);
            let reply = TurnReceipt::reply(31, &Purpose::Action {
                window: 0, request: 0, service: Some((17, 23)),
            }).expect("action owns its receipt");
            assert!(before.route == TurnRoute::Background);
            assert!(reply.route == before.route && reply.key == before.key);
            let other = TurnReceipt::reply(31, &Purpose::Action {
                window: 0, request: 0, service: Some((17, 24)),
            }).expect("other service receipt");
            assert_ne!(reply.key, other.key);
        }
        // Auxiliary capture replies and terminal drains cannot acquire an
        // unrelated outer work receipt merely by entering the reply queue.
        assert!(TurnReceipt::reply(31, &Purpose::Silent).is_none());
        assert!(TurnReceipt::reply(31, &Purpose::Teardown(23)).is_none());
    }
}
