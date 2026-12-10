//! Android services backing the pure Rust durable Settings controller.
use crate::{application,bridge::{self,Error,Result},dispatch,platform::Platform,service,settings::{self,SettingsHost},window};
use reverb_core::ownership::{ServiceLease,ServiceLifetimes};
use jni::{JNIEnv,objects::JObject};
use std::{collections::BTreeMap,io,sync::{Arc,Mutex,OnceLock}};

static CONTROLLER:OnceLock<settings::SettingsController>=OnceLock::new();
pub fn controller()->Option<&'static settings::SettingsController>{CONTROLLER.get()}
pub fn initialize(environment:Arc<application::Environment>)->Result<()>{
    if CONTROLLER.get().is_some(){return Ok(())}
    let controller=settings::SettingsController::new(environment.platform.clone(),environment.prefs.clone(),Arc::new(Host),ServiceLifetimes::default())?;
    CONTROLLER.set(controller).map_err(|_|Error::Unavailable("Settings initialized concurrently".into()))
}
struct Host;
impl SettingsHost for Host{
    fn accept_bound_reload(&self,lease:ServiceLease)->io::Result<bool>{
        let Some(instance)=application::eligible_bound_instance()else{return Ok(false)};
        service::request_settings_apply(lease,Some(instance)).map(|ticket|ticket.is_some()).map_err(io::Error::other)
    }
    fn start_reload(&self,lease:ServiceLease)->io::Result<bool>{service::request_settings_apply(lease,None).map(|ticket|ticket.is_some()).map_err(io::Error::other)}
    fn refresh_stopped_tiles(&self){let tiles=crate::tiles::refresh_stopped();let settings=application::settings_committed(false);if let Err(error)=tiles.and(settings){application::report_unexpected(&error.to_string());}}
    fn inspect_directory(&self,tree:Option<&str>)->Result<settings::DirectoryInfo>{crate::library::inspect_directory(tree)}
    fn move_existing(&self,tree:Option<String>)->Result<()>{crate::library::move_existing(tree)}
    fn request_add_tile(&self,slot:usize,title:&str,completion:settings::TileAddCompletion)->Result<()>{request_tile(slot,title,completion)}
    fn calibrate(&self,request:settings::CalibrationRequest,completion:settings::CalibrationCompletion)->Result<()>{
        application::request_calibration(request,completion)
    }
    fn feedback(&self,message:String,error:bool){let _=application::feedback(None,message,error);}
    fn event(&self,event:settings::SettingsEvent){if let Err(error)=application::settings_event(event){application::report_unexpected(&error.to_string());}}
}
#[derive(Default)]
struct Adds{next:i64,callbacks:BTreeMap<i64,settings::TileAddCompletion>}
static ADDS:OnceLock<Mutex<Adds>>=OnceLock::new();
fn adds()->&'static Mutex<Adds>{ADDS.get_or_init(||Mutex::new(Adds::default()))}
fn take_tile_completion(token:i64)->Option<settings::TileAddCompletion>{
    // Removal claims the only terminal; invocation always happens outside the lock.
    adds().lock().unwrap_or_else(|e|e.into_inner()).callbacks.remove(&token)
}
fn request_tile(slot:usize,title:&str,completion:settings::TileAddCompletion)->Result<()>{
    const COMPONENTS:[&str;8]=["LoopingQuickSaveTileService","OneShotQuickSaveTileService","QuickSaveTile3","QuickSaveTile4","QuickSaveTile5","QuickSaveTile6","QuickSaveTile7","QuickSaveTile8"];
    let component=COMPONENTS.get(slot).ok_or_else(||Error::Invalid("Quick Save tile slot invalid".into()))?;
    let platform=Platform::get()?;
    if platform.sdk<33{return Err(Error::Unavailable("Add this tile from Quick Settings edit controls".into()))}
    let token={let mut adds=adds().lock().unwrap_or_else(|e|e.into_inner());adds.next=adds.next.checked_add(1).ok_or_else(||Error::Unavailable("Tile add owner exhausted".into()))?;let token=adds.next;adds.callbacks.insert(token,completion);token};
    let title=title.to_owned();let component=format!("app.smallthingz.reverb.{component}");let worker_platform=platform.clone();
    let result=platform.with_env(|env|{
        dispatch::post(&platform,env,0,move|env|{
            let result=(||->Result<()>{
                let mut live=None;
                for window in window::all(){
                    if env.call_method(window.activity.as_obj(),"isFinishing","()Z",&[])?.z()?{continue}
                    if env.call_method(window.view.as_obj(),"hasWindowFocus","()Z",&[])?.z()?{live=Some(window);break}
                }
                let window=live.ok_or_else(||Error::Unavailable("No focused window to add tile".into()))?;
                let manager_name=env.new_string("statusbar")?;
                let manager=env.call_method(window.activity.as_obj(),"getSystemService","(Ljava/lang/String;)Ljava/lang/Object;",&[(&manager_name).into()])?.l()?;
                let package=env.new_string(&worker_platform.package)?;let component=env.new_string(component)?;
                let component=env.new_object("android/content/ComponentName","(Ljava/lang/String;Ljava/lang/String;)V",&[(&package).into(),(&component).into()])?;
                let resource=worker_platform.resource(env,"drawable","ic_qs_quick_save")?;
                let icon=env.call_static_method("android/graphics/drawable/Icon","createWithResource","(Landroid/content/Context;I)Landroid/graphics/drawable/Icon;",&[worker_platform.context.as_obj().into(),resource.into()])?.l()?;
                let title=env.new_string(title)?;
                let executor=env.call_method(worker_platform.context.as_obj(),"getMainExecutor","()Ljava/util/concurrent/Executor;",&[])?.l()?;
                let class=worker_platform.class(env,"app.smallthingz.reverb.NativeTileAddConsumer")?;
                let callback=env.new_object(class,"(J)V",&[token.into()])?;
                env.call_method(manager,"requestAddTileService","(Landroid/content/ComponentName;Ljava/lang/CharSequence;Landroid/graphics/drawable/Icon;Ljava/util/concurrent/Executor;Ljava/util/function/Consumer;)V",&[(&component).into(),(&title).into(),(&icon).into(),(&executor).into(),(&callback).into()])?;Ok(())
            })();
            if let Err(error)=result{
                let message=bridge::describe_failure(env,"Add Quick Save tile",&error);
                if let Some(callback)=take_tile_completion(token){callback(false);}
                application::feedback(None,message,true)?;
            }
            Ok(())
        })?;Ok(())
    });
    if result.is_err(){if let Some(callback)=take_tile_completion(token){callback(false);}}
    result
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeTileAddConsumer_accept(mut env:JNIEnv<'_>,object:JObject<'_>,value:JObject<'_>){
    crate::entry(&mut env,"Quick Save tile add result",|env|{
        let token=env.get_field(&object,"token","J")?.j()?;
        let callback=take_tile_completion(token);
        let Some(callback)=callback else{return Ok(())};
        let result=(||->Result<bool>{
            if value.is_null(){return Err(Error::Unavailable("Missing Quick Save tile result".into()))}
            let code=env.call_method(value,"intValue","()I",&[])?.i()?;
            let added=env.get_static_field("android/app/StatusBarManager","TILE_ADD_REQUEST_RESULT_TILE_ADDED","I")?.i()?;
            let already=env.get_static_field("android/app/StatusBarManager","TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED","I")?.i()?;
            Ok(code==added||code==already)
        })();
        // Clear Java failure before arbitrary completion work, but retain it for
        // the native error boundary. Even failed decoding consumes the completion.
        let result=bridge::normalize_pending(env,result);
        callback(matches!(&result,Ok(true)));
        result.map(|_|())
    });
}
