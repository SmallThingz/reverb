//! Started-Service admission. Accepted commands are process-owned, counted and consumed
//! exactly once. A later QS start ID cannot release an earlier Settings or export owner.
use crate::{bridge::{self,Error,Result},dispatch,platform::Platform};
#[path="service_notice.rs"] mod notice;
use notice::{Content,Publication};
use jni::{JNIEnv,objects::{GlobalRef,JObject},sys::{jboolean,jint,jobject,jvalue}};
use reverb_core::ownership::ServiceLease;
use reverb_ui::{Action,Buffer,CalibrationPhase};
use std::{collections::BTreeMap,sync::{Arc,Mutex,OnceLock}};

pub struct FrozenExport{
    pub window:i64,pub request:u64,pub slot:Buffer,
    pub parent:Arc<reverb_core::storage::RangeLease>,pub selection:reverb_ui::Selection,
    pub config:reverb_core::preferences::RecorderConfiguration,pub destination:Option<String>,
}

pub enum Payload {
    Ui{window:i64,action:Action},
    Tile(Buffer),
    QuickSave{buffer:Option<Buffer>,seconds:Option<u32>},
    RejectQuickSave{buffer:Option<Buffer>,reason:QuickSaveExtra},
    FrozenExport(FrozenExport),
    BootResume(crate::boot::Admission),
    Reconcile,
    SettingsApply,
    Retention{expected_generation:u64},
    Calibration{request:crate::settings::CalibrationRequest,completion:crate::settings::CalibrationCompletion},
    RecoverSaves,
    Recompress{id:String,identity:String,compression:i32},
}
pub enum QuickSaveExtra{Buffer,Duration}
impl Payload{
    fn foreground(&self)->Option<Foreground>{
        match self {
            Self::Tile(_)|Self::Reconcile|Self::BootResume(_)|
            Self::Ui{action:Action::ToggleCapture{..},..}=>Some(Foreground::Microphone),
            Self::Calibration{request,..} if matches!(request.phase,CalibrationPhase::Timed|CalibrationPhase::Hold{..})=>Some(Foreground::Microphone),
            Self::Ui{action:Action::Calibration{phase:CalibrationPhase::Timed|CalibrationPhase::Hold{..},..},..}=>Some(Foreground::Microphone),
            Self::Calibration{..}|Self::Ui{action:Action::Calibration{..},..}=>None,
            Self::SettingsApply=>None,
            _=>Some(Foreground::DataSync),
        }
    }
    fn content(&self)->Option<Content>{match self{
        Self::Ui{action:Action::Clear{..},..}=>Some(Content::Clearing),
        Self::Retention{..}=>Some(Content::Retaining),
        Self::QuickSave{..}|Self::RejectQuickSave{..}=>None,
        _ if self.foreground()==Some(Foreground::DataSync)=>Some(Content::Saving),
        _=>None,
    }}
}
pub struct AcceptedWork{pub ticket:i64,pub instance:u64,pub payload:Payload}
/// Owned, operation-local rejection. Diagnostics must not erase platform class
/// evidence or turn a superseded automatic request into an interruption.
pub enum AdmissionRejection{Failure(Error),Superseded}
#[derive(Clone,Copy,PartialEq,Eq)]
enum Foreground{Microphone,DataSync}
struct Pending{payload:Payload,bound_instance:Option<u64>,lease:Option<ServiceLease>,accepted:bool,arrived:Option<u64>}
struct Active{foreground:Option<Foreground>,content:Option<Content>,durable_save:bool,_lease:Option<ServiceLease>}
struct Service{
    instance:u64,object:GlobalRef,bind_binder:Option<GlobalRef>,last_start:Option<i32>,
    capture:bool,foreground:Option<Foreground>,timed_out:bool,
    policy:Option<bool>,policy_stamp:Option<(u64,u64,u64)>,capture_revision:u64,quick_save:bool,publication:Option<Publication>,refresh_queued:bool,sticky_refreshed:bool,sticky_pending:bool,
    active:BTreeMap<i64,Active>,
}
impl Service{
    fn required_foreground(&self,incoming:Option<Foreground>)->Option<Foreground>{
        let owns=|kind|incoming==Some(kind)||self.active.values().any(|value|value.foreground==Some(kind));
        if self.capture||owns(Foreground::Microphone){Some(Foreground::Microphone)}
        else if owns(Foreground::DataSync){Some(Foreground::DataSync)}
        else{None}
    }
    fn publication(&self,required:Foreground,incoming:Option<Content>)->Publication{
        let content=if required==Foreground::Microphone{
            if self.active.values().any(|v|v.durable_save){Content::Saving}else{Content::Recording{silenced:self.policy}}
        }else{
            let owns=|kind|incoming==Some(kind)||self.active.values().any(|v|v.content==Some(kind));
            if owns(Content::Saving){Content::Saving}else if owns(Content::Clearing){Content::Clearing}
            else if owns(Content::Retaining){Content::Retaining}else{Content::Saving}
        };
        Publication::new(if required==Foreground::Microphone{128}else{1},content,self.quick_save)
    }
}
#[derive(Default)]
struct State{next:i64,generation:u64,pending:BTreeMap<i64,Pending>,service:Option<Service>,detached:BTreeMap<(u64,i64),Active>}
impl State{
    fn reserve(&mut self,pending:Pending)->Result<i64>{
        self.next=self.next.checked_add(1).ok_or_else(||Error::Unavailable("service work IDs exhausted".into()))?;
        self.pending.insert(self.next,pending);Ok(self.next)
    }
}
static STATE:OnceLock<Mutex<State>>=OnceLock::new();
fn state()->&'static Mutex<State>{STATE.get_or_init(||Mutex::new(State::default()))}
const COMPONENT:&str="app.smallthingz.reverb.ReverbService";
const WORK_ACTION:&str="app.smallthingz.reverb.RUST_WORK";
const TICKET:&str="reverb.work.ticket";
const STICKY_REFRESH:&str="app.smallthingz.reverb.RUST_STICKY_REFRESH";

pub fn running_instance()->Option<u64>{
    state().lock().unwrap_or_else(|e|e.into_inner()).service.as_ref()
        .filter(|s|!s.timed_out).map(|s|s.instance)
}
/// Use before prepublication mutations, not as a cancellation check after a
/// durable publication fence has been claimed by the process worker.
pub fn work_is_current(ticket:i64,instance:u64)->bool{
    state().lock().unwrap_or_else(|e|e.into_inner()).service.as_ref()
        .is_some_and(|s|s.instance==instance&&!s.timed_out&&s.active.contains_key(&ticket))
}

pub fn request(payload:Payload)->Result<i64>{
    if matches!(&payload,Payload::BootResume(_)){return Err(Error::Invalid("Boot admission requires request_boot".into()))}
    let platform=Platform::get()?;
    let foreground=payload.foreground().is_some();
    // Reserve before asking Android to retain the Service. A simultaneous completion
    // cannot settle it while this start is on the way to onStartCommand.
    let ticket=state().lock().unwrap_or_else(|e|e.into_inner())
        .reserve(Pending{payload,bound_instance:None,lease:None,accepted:false,arrived:None})?;
    start_reserved(&platform,ticket,foreground,false).map(|_|ticket)
}
pub fn request_boot(admission:crate::boot::Admission)->Result<Option<i64>>{
    if !admission.current(){return Ok(None)}
    let platform=Platform::get()?;
    let ticket=state().lock().unwrap_or_else(|e|e.into_inner())
        .reserve(Pending{payload:Payload::BootResume(admission),bound_instance:None,lease:None,accepted:false,arrived:None})?;
    // The verified visible helper owns this plain started handoff. The accepted
    // payload promotes microphone on delivery; supersession must not leave an
    // unfulfilled startForegroundService deadline behind another Settings owner.
    start_reserved(&platform,ticket,false,false).map(|accepted|accepted.then_some(ticket))
}
/// `Some(instance)` is a bound-only attempt; `None` permits a cold Settings start.
/// Neither attempt can take a microphone foreground lease.
pub fn request_settings_apply(lease:ServiceLease,bound_instance:Option<u64>)->Result<Option<i64>>{
    let platform=Platform::get()?;
    let ticket={
        let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        if bound_instance.is_some_and(|id|s.service.as_ref().is_none_or(|s|s.instance!=id||s.timed_out))
            ||s.service.as_ref().is_some_and(|s|s.timed_out){return Ok(None)}
        s.reserve(Pending{payload:Payload::SettingsApply,bound_instance,lease:Some(lease),accepted:false,arrived:None})?
    };
    let started=start_reserved(&platform,ticket,false,true);
    match started{
        Ok(_)=>Ok(Some(ticket)),
        Err(Error::Unavailable(message)) if message=="service lifetime handoff rejected"||message=="Settings runtime start rejected"=>Ok(None),
        Err(error)=>Err(error),
    }
}
pub fn request_retention(instance:u64,expected_generation:u64)->Result<i64>{
    let platform=Platform::get()?;
    let ticket={let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        if s.service.as_ref().is_none_or(|s|s.instance!=instance||s.timed_out){
            return Err(Error::Unavailable("retention Service owner retired".into()))
        }
        s.reserve(Pending{payload:Payload::Retention{expected_generation},bound_instance:Some(instance),lease:None,accepted:false,arrived:None})?
    };
    start_reserved(&platform,ticket,true,false).map(|_|ticket)
}
fn start_reserved(platform:&Platform,ticket:i64,foreground:bool,settings:bool)->Result<bool>{
    let boot={let s=state().lock().unwrap_or_else(|e|e.into_inner());
        s.pending.get(&ticket).and_then(|p|match &p.payload{Payload::BootResume(admission)=>Some(admission.clone()),_=>None})};
    let mut starting=false;
    let result=platform.with_env(|env|{
        let intent=platform.intent(env,COMPONENT,Some(WORK_ACTION))?;
        let key=env.new_string(TICKET)?;
        env.call_method(&intent,"putExtra","(Ljava/lang/String;J)Landroid/content/Intent;",&[(&key).into(),ticket.into()])?;
        if boot.as_ref().is_some_and(|admission|!admission.current()){return Ok(false)}
        starting=true;
        platform.start_service(env,&intent,foreground)?;Ok(true)
    });
    if let Err(error)=result{
        // Never replay the command after a failed/null platform handoff.
        let (pending,instance)={
            let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
            (s.pending.remove(&ticket),s.service.as_ref().map(|s|s.instance))
        };
        drop(pending);
        if let Some(instance)=instance{let _=post_settle(instance);}
        if settings&&starting&&matches!(&error,Error::PendingJava{primary,exception}
            if matches!(primary.as_ref(),Error::Java(jni::errors::Error::JavaException))
                &&matches!(exception.class.as_deref(),Some("java.lang.IllegalStateException"|"android.app.BackgroundServiceStartNotAllowedException"|"android.app.ForegroundServiceStartNotAllowedException"))){
            // Only the actual plain-start denial is modeled as a cold fallback.
            // Setup JNI/IO failures, even with a secondary throwable, remain errors.
            return Err(Error::Unavailable("Settings runtime start rejected".into()))
        }
        if starting&&boot.is_some()&&!foreground&&matches!(&error,Error::PendingJava{primary,exception}
            if matches!(primary.as_ref(),Error::Java(jni::errors::Error::JavaException))
                &&exception.class.as_deref()==Some("java.lang.IllegalStateException")){
            // Boot models only this actual plain-start rejection, never an
            // IllegalStateException from setup or a secondary Rust/IO failure.
            return Err(Error::Unavailable("Boot runtime start rejected".into()))
        }
        return Err(error)
    }
    // A returned ComponentName owns the started lifetime, but automatic capture
    // authority is committed separately before the receipt can become dispatchable.
    if matches!(result,Ok(false))||boot.as_ref().is_some_and(|admission|!admission.accept()){
        let (pending,current)={let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
            (s.pending.remove(&ticket),s.service.as_ref().map(|s|s.instance))};
        drop(pending);
        if let Some(current)=current{let _=post_settle(current);}
        return Ok(false)
    }
    let (arrived,retired)={
        let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let current=s.service.as_ref().filter(|s|!s.timed_out).map(|s|s.instance);
        let generation=s.generation;
        let Some(pending)=s.pending.get_mut(&ticket)else{return Ok(true)};
        pending.accepted=true;
        let origin=pending.arrived.or(pending.bound_instance);
        let retired=origin.filter(|origin|*origin<=generation&&current!=Some(*origin));
        (pending.arrived,retired)
    };
    if let Some(instance)=retired.or(arrived){
        let posted=platform.with_env(|env|dispatch::post(platform,env,0,move|env|{
            if retired.is_some(){reject_pending(ticket,instance,"Recorder owner retired before work delivery".into())}
            else{deliver_ticket(env,instance,ticket)}
        }).map(|_|()));
        if let Err(error)=posted{
            let (pending,current)={let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
                (s.pending.remove(&ticket),s.service.as_ref().map(|s|s.instance))};
            if let Some(current)=current{let _=post_settle(current);}
            // A removed payload still belongs to the synchronous caller's failure
            // path. If already consumed, the process receiver owns its terminal.
            if pending.is_some(){return Err(error)}
        }
    }
    Ok(true)
}
// Main looper only. Actual type changes only after Android accepts the transition.
fn ensure_foreground(env:&mut JNIEnv<'_>,instance:u64,incoming_kind:Option<Foreground>,incoming:Option<Content>)->std::result::Result<(),(Error,Vec<i64>)>{
    let (object,mut publication,promote,affected,previous,stamp)={
        let s=state().lock().unwrap_or_else(|e|e.into_inner());
        let service=s.service.as_ref().filter(|s|s.instance==instance&&!s.timed_out)
            .ok_or_else(||(Error::Unavailable("recorder foreground owner retired".into()),Vec::new()))?;
        let Some(required)=service.required_foreground(incoming_kind)else{return Ok(())};
        let publication=service.publication(required,incoming);
        let affected=service.active.iter().filter(|(_,owner)|owner.foreground==Some(required)
            && !(service.foreground==Some(Foreground::Microphone)&&owner.content==Some(Content::Saving)))
            .map(|(ticket,_)|*ticket).collect();
        (service.object.clone(),publication,service.foreground!=Some(required),affected,service.publication,service.policy_stamp)
    };
    if matches!(publication.content,Content::Recording{..})&&!stamp.is_some_and(|(generation,continuity,input)|
        crate::application::capture_policy_current(instance,generation,continuity,input)){
        publication.content=Content::Recording{silenced:None};
    }
    if previous==Some(publication){return Ok(())}
    if let Err(error)=notice::publish(env,&object,publication,promote){
        if promote{return Err((error,affected))}
        // A best-effort status/action refresh is not lost foreground protection.
        // Keep the last successful publication so the next update can retry.
        let message=bridge::describe_failure(env,"refresh recorder notification",&error);
        bridge::log(env,5,&message);
        return Ok(())
    }
    let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
    if let Some(service)=s.service.as_mut().filter(|s|s.instance==instance&&!s.timed_out){service.foreground=Some(if publication.types==128{Foreground::Microphone}else{Foreground::DataSync});service.publication=Some(publication);}
    Ok(())
}
enum DeliveryFailure{Admission(Error),Dispatched(Error)}
impl From<Error> for DeliveryFailure{fn from(error:Error)->Self{Self::Admission(error)}}
fn deliver(env:&mut JNIEnv<'_>,instance:u64,ticket:i64)->std::result::Result<bool,DeliveryFailure>{
    let (kind,content)={
        let s=state().lock().unwrap_or_else(|e|e.into_inner());
        let Some(pending)=s.pending.get(&ticket)else{return Ok(false)};
        if !pending.accepted{return Ok(false)}
        if pending.arrived!=Some(instance){return Ok(false)}
        let service=s.service.as_ref().filter(|s|s.instance==instance&&!s.timed_out)
            .ok_or_else(||Error::Unavailable("recorder work owner retired".into()))?;
        if pending.bound_instance.is_some_and(|id|id!=instance){
            return Err(Error::Unavailable("bound work service instance retired".into()).into())
        }
        let kind=pending.payload.foreground();
        (kind,pending.payload.content())
    };
    if kind.is_some(){ensure_foreground(env,instance,kind,content).map_err(|(error,_)|error)?;}
    let payload={
        let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        if !s.pending.contains_key(&ticket){return Ok(false)}
        if s.service.as_ref().is_none_or(|service|service.instance!=instance||service.timed_out){return Err(Error::Unavailable("service changed during foreground admission".into()).into())}
        let Some(Pending{payload,lease,..})=s.pending.remove(&ticket)else{return Ok(false)};
        let service=s.service.as_mut().ok_or_else(||Error::Unavailable("service retired".into()))?;
        service.active.insert(ticket,Active{foreground:kind,content,durable_save:false,_lease:lease});payload
    };
    if let Err(error)=crate::application::service_work(AcceptedWork{ticket,instance,payload}){
        release(ticket,instance);return Err(DeliveryFailure::Dispatched(error))
    }
    Ok(true)
}
fn release(ticket:i64,instance:u64)->bool{
    let active={
        let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let active=s.service.as_mut().filter(|s|s.instance==instance).and_then(|s|s.active.remove(&ticket));
        active.or_else(||s.detached.remove(&(instance,ticket)))
    };
    active.is_some()
}
fn post_settle(instance:u64)->Result<()>{
    let platform=Platform::get()?;
    {let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let Some(service)=s.service.as_mut().filter(|s|s.instance==instance&&!s.timed_out)else{return Ok(())};
        if service.refresh_queued{return Ok(())}service.refresh_queued=true;
    }
    let posted=platform.with_env(|env|{
        dispatch::post(&platform,env,0,move|env|{
            {let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
                if let Some(service)=s.service.as_mut().filter(|s|s.instance==instance){service.refresh_queued=false;}}
            settle(env,instance)
        })?;Ok(())
    });
    if posted.is_err(){let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        if let Some(service)=s.service.as_mut().filter(|s|s.instance==instance){service.refresh_queued=false;}}
    posted
}
pub fn finish(ticket:i64,instance:u64)->Result<()>{
    if release(ticket,instance){post_settle(instance)?;}
    Ok(())
}
/// Validation alone can change an unvalidated Quick Save into a Saving owner;
/// a stale disabled action never contributes content before that boundary.
pub fn saving(ticket:i64,instance:u64)->Result<()>{set_save_notice(ticket,instance,false)}
/// Durable save protection may explicitly display Saving even while microphone
/// owns the FGS type. Policy callbacks cannot overwrite this exact ticket.
pub fn durable_save(ticket:i64,instance:u64)->Result<()>{set_save_notice(ticket,instance,true)}
fn set_save_notice(ticket:i64,instance:u64,durable:bool)->Result<()>{
    {let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let Some(service)=s.service.as_mut().filter(|s|s.instance==instance&&!s.timed_out)else{return Ok(())};
        let Some(active)=service.active.get_mut(&ticket)else{return Ok(())};
        if active.foreground!=Some(Foreground::DataSync)||matches!(active.content,Some(Content::Clearing|Content::Retaining)){
            return Err(Error::Invalid("non-save ticket cannot publish saving status".into()))
        }
        active.content=Some(Content::Saving);active.durable_save|=durable;
    }
    post_settle(instance)
}
/// Publish actual input ownership before finishing the work that caused the change.
/// The actor publishes false only after its Stop/interrupt input drain is terminal.
pub fn capture_state(instance:u64,running:bool)->Result<()>{
    {
        let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let Some(service)=s.service.as_mut().filter(|s|s.instance==instance&&!s.timed_out)else{return Ok(())};
        if service.capture==running{return Ok(())}
        service.capture=running;service.policy=None;service.policy_stamp=None;if !running{service.sticky_refreshed=false;service.sticky_pending=false;}
    }
    post_settle(instance)
}
/// Called only after the application validates the actor epoch and sampled Service
/// identity. Revision increases for every sample, not merely capture-intent changes.
pub fn capture_snapshot(instance:u64,revision:u64,snapshot:crate::capture::CaptureSnapshot)->Result<()>{
    if snapshot.service_instance!=Some(instance){return Ok(())}
    {let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let Some(service)=s.service.as_mut().filter(|s|s.instance==instance&&!s.timed_out)else{return Ok(())};
        if revision<=service.capture_revision{return Ok(())}
        service.capture_revision=revision;service.capture=snapshot.microphone_owned;service.policy=snapshot.policy_silenced;
        service.policy_stamp=Some((snapshot.generation,snapshot.continuity,snapshot.input_epoch));
        if !service.capture{service.sticky_refreshed=false;service.sticky_pending=false;}
    }
    post_settle(instance)
}
pub fn notice_preferences(instance:u64,quick_save_enabled:bool)->Result<()>{
    {let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let Some(service)=s.service.as_mut().filter(|s|s.instance==instance&&!s.timed_out)else{return Ok(())};
        service.quick_save=quick_save_enabled;
    }
    post_settle(instance)
}
fn settle(env:&mut JNIEnv<'_>,instance:u64)->Result<()>{
    let (required,stop,demote)={
        let s=state().lock().unwrap_or_else(|e|e.into_inner());
        let Some(service)=s.service.as_ref().filter(|s|s.instance==instance&&!s.timed_out)else{return Ok(())};
        let required=service.required_foreground(None);
        let stop=if required.is_none()&&service.active.is_empty()&&s.pending.is_empty(){
            service.last_start.map(|id|(service.object.clone(),id,service.foreground.is_some()))
        }else{None};
        let demote=if required.is_none()&&stop.is_none()&&service.foreground.is_some()
            &&!s.pending.values().any(|p|p.payload.foreground().is_some()){
            Some(service.object.clone())
        }else{None};
        (required,stop,demote)
    };
    if required.is_some(){
        if let Err((error,tickets))=ensure_foreground(env,instance,None,None){
            let message=bridge::describe_failure(env,"recorder foreground transition",&error);
            // The application revokes these exact prepublication owners before
            // posting UI feedback. The last successful publication stays tracked.
            crate::application::service_protection_failed(instance,tickets,message)?;
            return Err(error)
        }
        if let Err(error)=refresh_sticky(env,instance){
            let message=bridge::describe_failure(env,"refresh recorder sticky mode",&error);bridge::log(env,5,&message);
        }
        return Ok(())
    }
    if let Some((object,start,foreground))=stop{
        // Android can already hold a newer undelivered start. Never demote if it
        // refuses this ID, even when our in-process registry appears idle.
        if env.call_method(object.as_obj(),"stopSelfResult","(I)Z",&[start.into()])?.z()?{
            if foreground{env.call_method(object.as_obj(),"stopForeground","(I)V",&[1.into()])?;}
            let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
            if let Some(service)=s.service.as_mut().filter(|s|s.instance==instance){
                service.last_start=None;service.foreground=None;service.publication=None;
            }
        }
    }
    if let Some(object)=demote{
        // Settings has a counted started lifetime but does not own an FGS type.
        env.call_method(object.as_obj(),"stopForeground","(I)V",&[1.into()])?;
        let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        if let Some(service)=s.service.as_mut().filter(|s|s.instance==instance){service.foreground=None;service.publication=None;}
    }
    Ok(())
}
fn refresh_sticky(env:&mut JNIEnv<'_>,instance:u64)->Result<()>{
    if !crate::application::sticky_capture_allowed(){return Ok(())}
    let required={let s=state().lock().unwrap_or_else(|e|e.into_inner());
        s.service.as_ref().is_some_and(|s|s.instance==instance&&!s.timed_out&&s.capture&&!s.sticky_refreshed&&!s.sticky_pending)};
    if !required{return Ok(())}
    let platform=Platform::get()?;
    let intent=platform.intent(env,COMPONENT,Some(STICKY_REFRESH))?;
    let key=env.new_string("reverb.service.instance")?;
    env.call_method(&intent,"putExtra","(Ljava/lang/String;J)Landroid/content/Intent;",&[(&key).into(),(instance as i64).into()])?;
    // The initial cold command may have returned NOT_STICKY before its actor
    // started input. This ownership-neutral start updates Android's return mode.
    platform.start_service(env,&intent,false)?;
    let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
    if let Some(service)=s.service.as_mut().filter(|s|s.instance==instance&&!s.timed_out&&s.capture){service.sticky_pending=true;}
    Ok(())
}
fn deliver_ticket(env:&mut JNIEnv<'_>,instance:u64,ticket:i64)->Result<()>{
    if let Err(error)=deliver(env,instance,ticket){
        let (error,dispatched)=match error{DeliveryFailure::Admission(error)=>(error,false),DeliveryFailure::Dispatched(error)=>(error,true)};
        // Capture the Java class while it is pending. Formatting first would
        // destroy the evidence needed by Boot's modeled-denial classifier.
        let error=match bridge::normalize_pending::<()>(env,Err(error)){
            Err(error)=>error,Ok(())=>Error::Invalid("failed admission normalized as success".into()),
        };
        let (pending,current)={let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
            (s.pending.remove(&ticket),s.service.as_ref().map(|s|s.instance))};
        let report=if let Some(Pending{payload,lease,..})=pending{
            let result=crate::application::service_admission_rejected(AcceptedWork{ticket,instance,payload},AdmissionRejection::Failure(error));
            drop(lease);result
        }else{
            // Reentrant retirement may already have consumed/rejected a pending
            // payload. A dispatched payload's receiver owns its terminal, too.
            if dispatched{bridge::log(env,5,&format!("dispatch accepted recorder work: {error}"));}
            Ok(())
        };
        let settled=if let Some(current)=current{settle(env,current)}else{Ok(())};report?;return settled
    }
    settle(env,instance)
}
fn reject_pending(ticket:i64,instance:u64,message:String)->Result<()>{
    let (pending,current)={let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let matches=s.pending.get(&ticket).is_some_and(|p|p.accepted&&p.arrived.or(p.bound_instance)==Some(instance));
        (if matches{s.pending.remove(&ticket)}else{None},s.service.as_ref().map(|s|s.instance))
    };
    let rejected=if let Some(Pending{payload,lease,..})=pending{
        let rejected=if matches!(&payload,Payload::BootResume(_)){
            crate::application::service_admission_rejected(AcceptedWork{ticket,instance,payload},AdmissionRejection::Superseded)
        }else{crate::application::service_rejected(AcceptedWork{ticket,instance,payload},message)};
        drop(lease);rejected
    }else{Ok(())};
    let settled=current.map_or(Ok(()),post_settle);rejected.and(settled)
}
fn intent_payload(env:&mut JNIEnv<'_>,intent:&JObject<'_>,action:&str)->Result<Option<Payload>>{
    match action{
        "app.smallthingz.reverb.QUICK_TILE_COMMAND"=>{
            let buffer=match Platform::extra_int(env,intent,"bufferSlot",-1)?{0=>Buffer::OneShot,1=>Buffer::Looping,_=>return Ok(None)};
            Ok(Some(Payload::Tile(buffer)))
        }
        "app.smallthingz.reverb.QUICK_SAVE"=>{
            let buffer=match optional_int_extra(env,intent,"bufferSlot")?{
                None=>None,Some(0)=>Some(Buffer::OneShot),Some(1)=>Some(Buffer::Looping),
                Some(_)=>return Ok(Some(Payload::RejectQuickSave{buffer:None,reason:QuickSaveExtra::Buffer})),
            };
            let seconds=match optional_int_extra(env,intent,"quickSaveSeconds")?{
                None=>None,Some(value @ 1..=86_400)=>Some(value as u32),
                Some(_)=>return Ok(Some(Payload::RejectQuickSave{buffer,reason:QuickSaveExtra::Duration})),
            };
            Ok(Some(Payload::QuickSave{buffer,seconds}))
        }
        "app.smallthingz.reverb.EXPORT_KEEPALIVE"=>Ok(Some(Payload::RecoverSaves)),
        "app.smallthingz.reverb.APPLY_SETTINGS"=>Ok(Some(Payload::SettingsApply)),
        ""=>Ok(Some(Payload::Reconcile)),
        "app.smallthingz.reverb.UI_CAPTURE_KEEPALIVE"|"app.smallthingz.reverb.SETTINGS_RUNTIME_KEEPALIVE"|
        "app.smallthingz.reverb.BUFFER_CLEAR_KEEPALIVE"|"app.smallthingz.reverb.RETENTION_MAINTENANCE_KEEPALIVE"=>Ok(None),
        "app.smallthingz.reverb.RECOMPRESS"=>{
            let value=|env:&mut JNIEnv<'_>,name|->Result<String>{let key=env.new_string(name)?;let v=env.call_method(intent,"getStringExtra","(Ljava/lang/String;)Ljava/lang/String;",&[(&key).into()])?.l()?;if v.is_null(){Ok(String::new())}else{bridge::string(env,v)}};
            Ok(Some(Payload::Recompress{id:value(env,"recordingId")?,identity:value(env,"recordingIdentity")?,compression:Platform::extra_int(env,intent,"flacCompression",-1)?}))
        }
        _=>Ok(None)
    }
}
fn optional_int_extra(env:&mut JNIEnv<'_>,intent:&JObject<'_>,name:&str)->Result<Option<i32>>{
    let key=env.new_string(name)?;
    if !env.call_method(intent,"hasExtra","(Ljava/lang/String;)Z",&[(&key).into()])?.z()?{return Ok(None)}
    Ok(Some(Platform::extra_int(env,intent,name,-1)?))
}
// Tile authority changes on the JNI lifecycle boundary, not when the app actor
// eventually receives its event. Even a tile hook panic must not block cleanup.
fn tile_boundary(hook:impl FnOnce())->Result<()>{
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(hook))
        .map_err(|_|Error::Unavailable("Quick Settings recorder ownership hook panicked".into()))
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onCreate(mut env:JNIEnv<'_>,object:JObject<'_>){
    crate::entry(&mut env,"recorder service create",|env|{
        unsafe{bridge::super_void(env,&object,"android/app/Service","onCreate","()V",&[])?;}
        let global=bridge::global(env,&object)?;
        let instance={let mut s=state().lock().unwrap_or_else(|e|e.into_inner());s.generation=s.generation.checked_add(1).ok_or_else(||Error::Unavailable("service generation exhausted".into()))?;let instance=s.generation;
            s.service=Some(Service{instance,object:global,bind_binder:None,last_start:None,capture:false,foreground:None,timed_out:false,policy:None,policy_stamp:None,capture_revision:0,quick_save:false,publication:None,refresh_queued:false,sticky_refreshed:false,sticky_pending:false,active:BTreeMap::new()});instance};
        let tiles=tile_boundary(||crate::tiles::begin_recorder(instance));
        let created=crate::application::service_created(instance);
        created?;
        tiles
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onStartCommand(mut env:JNIEnv<'_>,object:JObject<'_>,intent:JObject<'_>,_flags:jint,start_id:jint)->jint{
    let mut sticky_instance=None;
    let mode=crate::entry(&mut env,"recorder service start",|env|{
        let instance={let mut s=state().lock().unwrap_or_else(|e|e.into_inner());let Some(service)=s.service.as_mut()else{return Ok(2)};
            if !env.is_same_object(service.object.as_obj(),&object)?{return Ok(2)}
            if start_id>0{service.last_start=Some(start_id);}service.instance};
        let admission=(||->Result<Option<i64>>{
            let mut ticket=if intent.is_null(){None}else{let key=env.new_string(TICKET)?;let value=env.call_method(&intent,"getLongExtra","(Ljava/lang/String;J)J",&[(&key).into(),0i64.into()])?.j()?;(value>0).then_some(value)};
            if ticket.is_none(){
                let payload=if intent.is_null(){Some(Payload::Reconcile)}else{
                    let action=env.call_method(&intent,"getAction","()Ljava/lang/String;",&[])?.l()?;
                    let action=if action.is_null(){String::new()}else{bridge::string(env,action)?};
                    if action==STICKY_REFRESH{
                        let key=env.new_string("reverb.service.instance")?;
                        let origin=env.call_method(&intent,"getLongExtra","(Ljava/lang/String;J)J",&[(&key).into(),0i64.into()])?.j()?;
                        if u64::try_from(origin).ok()==Some(instance){sticky_instance=Some(instance);}None
                    }else{intent_payload(env,&intent,&action)?}
                };
                if let Some(payload)=payload{
                    let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
                    ticket=Some(s.reserve(Pending{payload,bound_instance:None,lease:None,accepted:true,arrived:Some(instance)})?);
                }
            }
            Ok(ticket)
        })();
        match admission{
            Ok(Some(ticket))=>{
                {let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
                    if let Some(pending)=s.pending.get_mut(&ticket){pending.arrived.get_or_insert(instance);}}
                deliver_ticket(env,instance,ticket)?;
            },
            Ok(None)=>settle(env,instance)?,
            Err(error)=>{
                let message=bridge::describe_failure(env,"decode recorder command",&error);
                let reporting=crate::application::service_failed(instance,message);
                let settled=settle(env,instance);reporting?;settled?;
            }
        }
        let healthy=state().lock().unwrap_or_else(|e|e.into_inner()).service.as_ref()
            .is_some_and(|s|s.instance==instance&&!s.timed_out);
        Ok(if healthy&&crate::application::sticky_capture_allowed(){1}else{2})
    }).unwrap_or(2);
    // entry can report a JNI/dispatch error or contain a panic. A matching
    // refresh still acknowledges the actual Android return mode on that path.
    if let Some(instance)=sticky_instance{
        let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        if let Some(service)=s.service.as_mut().filter(|s|s.instance==instance){service.sticky_pending=false;service.sticky_refreshed=mode==1;}
    }
    mode
}
/// Check the exact Binder handed out by the current live Service, not merely that
/// an Android bind callback arrived. The client must also validate its own bind token.
pub fn instance_for_binder(env:&mut JNIEnv<'_>,binder:&JObject<'_>)->Result<Option<u64>>{
    let s=state().lock().unwrap_or_else(|e|e.into_inner());
    let Some(service)=s.service.as_ref().filter(|s|!s.timed_out)else{return Ok(None)};
    let Some(expected)=&service.bind_binder else{return Ok(None)};
    Ok(env.is_same_object(expected.as_obj(),binder)?.then_some(service.instance))
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onBind(mut env:JNIEnv<'_>,object:JObject<'_>,_intent:JObject<'_>)->jobject{
    crate::entry(&mut env,"recorder binder",|env|{
        let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
        let Some(service)=s.service.as_mut().filter(|s|!s.timed_out)else{return Ok(std::ptr::null_mut())};
        if !env.is_same_object(service.object.as_obj(),&object)?{return Ok(std::ptr::null_mut())}
        if let Some(binder)=&service.bind_binder{
            let local=env.new_local_ref(binder.as_obj())?;
            if env.exception_check()?{return Err(jni::errors::Error::JavaException.into())}
            if local.is_null(){return Err(Error::Unavailable("recorder Binder reference unavailable".into()))}
            return Ok(local.into_raw())
        }
        let binder=env.new_object("android/os/Binder","()V",&[])?;
        service.bind_binder=Some(bridge::global(env,&binder)?);
        Ok(binder.into_raw())
    }).unwrap_or(std::ptr::null_mut())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onUnbind(_env:JNIEnv<'_>,_object:JObject<'_>,_intent:JObject<'_>)->jboolean{0}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onRebind(mut env:JNIEnv<'_>,object:JObject<'_>,intent:JObject<'_>){crate::entry(&mut env,"recorder rebind",|env|unsafe{bridge::super_void(env,&object,"android/app/Service","onRebind","(Landroid/content/Intent;)V",&[jvalue{l:intent.as_raw()}])});}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onTaskRemoved(mut env:JNIEnv<'_>,object:JObject<'_>,intent:JObject<'_>){
    crate::entry(&mut env,"recorder task removed",|env|{
        let instance={let s=state().lock().unwrap_or_else(|e|e.into_inner());
            s.service.as_ref().filter(|s|!s.timed_out&&env.is_same_object(s.object.as_obj(),&object).unwrap_or(false)).map(|s|s.instance)};
        let checkpoint=instance.map_or(Ok(()),crate::application::service_task_removed);
        let superclass=unsafe{bridge::super_void(env,&object,"android/app/Service","onTaskRemoved","(Landroid/content/Intent;)V",&[jvalue{l:intent.as_raw()}])};
        checkpoint.and(superclass)
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onTimeout(mut env:JNIEnv<'_>,object:JObject<'_>,_start:jint,_types:jint){
    crate::entry(&mut env,"recorder timeout",|env|{
        let (instance,tickets)={
            let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
            let Some(service)=s.service.as_mut()else{return Ok(())};
            if !env.is_same_object(service.object.as_obj(),&object)?||service.timed_out{return Ok(())}
            service.timed_out=true;service.capture=false;(service.instance,service.active.keys().copied().collect())
        };
        let revoked=crate::application::service_protection_failed(instance,tickets,"Android foreground service time limit".into());
        let timeout=crate::application::service_timeout(instance)
            .map_err(|error|Error::Unavailable(bridge::describe_failure(env,"invalidate recorder after foreground timeout",&error)));
        let pending={let s=state().lock().unwrap_or_else(|e|e.into_inner());s.pending.iter()
            .filter(|(_,p)|p.accepted&&p.arrived.or(p.bound_instance)==Some(instance))
            .map(|(ticket,_)|*ticket).collect::<Vec<_>>()};
        for ticket in pending{
            if let Err(error)=reject_pending(ticket,instance,"Recorder timed out before work delivery".into()){
                bridge::log(env,5,&error.to_string());
            }
        }
        let tiles=tile_boundary(||crate::tiles::retire_recorder(instance));
        // Stop is required by Android even when invalidation/reporting failed.
        let demoted=env.call_method(&object,"stopForeground","(I)V",&[1.into()])
            .map_err(|error|Error::Unavailable(bridge::describe_failure(env,"remove timed-out recorder foreground",&error.into())));
        let stopped=env.call_method(object,"stopSelf","()V",&[]);
        timeout?;
        revoked?;
        demoted?;
        stopped?;
        tiles
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onDestroy(mut env:JNIEnv<'_>,object:JObject<'_>){
    crate::entry(&mut env,"recorder service destroy",|env|{
        let service={let mut s=state().lock().unwrap_or_else(|e|e.into_inner());
            if s.service.as_ref().is_some_and(|s|env.is_same_object(s.object.as_obj(),&object).unwrap_or(false)){
                let service=s.service.take().map(|mut service|{
                    // A detached export/Settings worker still owns its counted
                    // lease. Android teardown cannot masquerade as its terminal.
                    for (ticket,active) in std::mem::take(&mut service.active){s.detached.insert((service.instance,ticket),active);}
                    service
                });service
            }else{None}
        };
        let (tiles,ended)=if let Some(service)=service{
            let tiles=tile_boundary(||crate::tiles::retire_recorder(service.instance));
            let ended=crate::application::service_destroyed(service.instance)
                .map_err(|error|Error::Unavailable(bridge::describe_failure(env,"retire recorder application owner",&error)));
            let pending={let s=state().lock().unwrap_or_else(|e|e.into_inner());s.pending.iter()
                .filter(|(_,p)|p.accepted&&p.arrived.or(p.bound_instance)==Some(service.instance))
                .map(|(ticket,_)|*ticket).collect::<Vec<_>>()};
            for ticket in pending{
                if let Err(error)=reject_pending(ticket,service.instance,"Recorder owner ended before work delivery".into()){
                    bridge::log(env,5,&error.to_string());
                }
            }
            (tiles,ended)
        }else{(Ok(()),Ok(()))};
        unsafe{bridge::super_void(env,&object,"android/app/Service","onDestroy","()V",&[])?;}
        ended?;
        tiles
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onTrimMemory(mut env:JNIEnv<'_>,object:JObject<'_>,level:jint){crate::entry(&mut env,"service trim memory",|env|{unsafe{bridge::super_void(env,&object,"android/app/Service","onTrimMemory","(I)V",&[jvalue{i:level}])?;}crate::application::trim_memory(level) });}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_onLowMemory(mut env:JNIEnv<'_>,object:JObject<'_>){crate::entry(&mut env,"service low memory",|env|{unsafe{bridge::super_void(env,&object,"android/app/Service","onLowMemory","()V",&[])?;}crate::application::trim_memory(80) });}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbService_dump(mut env:JNIEnv<'_>,_object:JObject<'_>,_fd:JObject<'_>,writer:JObject<'_>,_args:JObject<'_>){crate::entry(&mut env,"service dump",|env|{let value=env.new_string(crate::application::diagnostics())?;env.call_method(writer,"println","(Ljava/lang/String;)V",&[(&value).into()])?;Ok(())});}
