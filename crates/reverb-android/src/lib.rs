//! Android application entrypoints. Generated DEX contains component declarations only;
//! all application policy, rendering, persistence and tooling are maintained Rust source.
mod bridge;
mod platform;
mod dispatch;
mod audio_device;
mod preferences;
mod documents;
mod provider_backend;
mod database;
mod notifications;
mod canvas;
mod window;
mod input;
mod accessibility;
mod incident_platform;
mod saved_state;
mod application;
mod capture;
mod capture_binding;
mod service;
mod settings;
mod settings_host;
mod mapping;
mod incident_ui;
mod permissions;
mod tiles;
mod boot;
mod library;
mod playback;
mod content_provider;
mod recording_open;
mod process_errors;
mod notification_request;
mod activity_intent;
mod localized_resources;
mod presentation_observer;
mod back;
mod appearance;
mod window_callbacks;

use jni::{JNIEnv,objects::JObject,sys::{jint,JavaVM,JNI_VERSION_1_6,jvalue}};
use std::panic::{catch_unwind,AssertUnwindSafe};

pub(crate) fn report_unexpected(message:&str){application::report_unexpected(message);}

pub(crate) fn entry<'j,T>(env:&mut JNIEnv<'j>,operation:&str,body:impl FnOnce(&mut JNIEnv<'j>)->bridge::Result<T>)->Option<T>{
    match catch_unwind(AssertUnwindSafe(||{
        let outcome=body(env);
        bridge::normalize_pending(env,outcome)
    })){
        Ok(Ok(result))=>Some(result),
        Ok(Err(error))=>{
            process_errors::guard("JNI failure diagnostics",||{
                let message=bridge::describe_failure(env,operation,&error);bridge::log(env,6,&message);report_unexpected(&message);
            });
            process_errors::guard("JNI failure cleanup",||drop(error));None
        },
        Err(panic)=>{
            process_errors::guard("JNI panic diagnostics",||{
                let text=panic.downcast_ref::<String>().map(String::as_str).or_else(||panic.downcast_ref::<&str>().copied()).unwrap_or("native panic");
                let message=bridge::describe_failure(env,operation,&bridge::Error::Unavailable(text.into()));bridge::log(env,6,&message);report_unexpected(&message);
            });
            process_errors::discard_panic(panic);None
        }
    }
}

#[no_mangle]
pub extern "system" fn JNI_OnLoad(_vm:*mut JavaVM,_reserved:*mut std::ffi::c_void)->jint{JNI_VERSION_1_6}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbApplication_onCreate(mut env:JNIEnv<'_>,application:JObject<'_>){
    if entry(&mut env,"application start",|env|{
        unsafe{bridge::super_void(env,&application,"android/app/Application","onCreate","()V",&[])?;}
        let platform=platform::Platform::initialize(env,&application)?;
        appearance::initialize_display_night(env,&platform);
        appearance::initialize_grain_lifecycle(env,&platform)?;
        application::initialize(platform.clone(),env)?;
        if let Err(error)=presentation_observer::initialize(env,&platform){
            let message=bridge::describe_failure(env,"Initialize presentation observers",&error);bridge::log(env,6,&message);report_unexpected(&message);
        }
        Ok(())
    }).is_none(){content_provider::library_attempt_failed("Application startup failed".into());}
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbApplication_onConfigurationChanged(mut env:JNIEnv<'_>,application:JObject<'_>,configuration:JObject<'_>){
    entry(&mut env,"configuration changed",|env|{
        unsafe{bridge::super_void(env,&application,"android/app/Application","onConfigurationChanged","(Landroid/content/res/Configuration;)V",&[jvalue{l:configuration.as_raw()}])?;}
        application::configuration_changed()?;
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbApplication_onTrimMemory(mut env:JNIEnv<'_>,application:JObject<'_>,level:jint){
    entry(&mut env,"trim memory",|env|{
        unsafe{bridge::super_void(env,&application,"android/app/Application","onTrimMemory","(I)V",&[jvalue{i:level}])?;}
        let grain=appearance::trim_grain_lifecycle(env,level);
        let grain=bridge::normalize_pending(env,grain);
        let playback=application::trim_memory(level);grain.and(playback)
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbApplication_onLowMemory(mut env:JNIEnv<'_>,application:JObject<'_>){
    entry(&mut env,"low memory",|env|{
        unsafe{bridge::super_void(env,&application,"android/app/Application","onLowMemory","()V",&[])?;}
        let grain=appearance::low_memory_grain_lifecycle(env);
        let grain=bridge::normalize_pending(env,grain);
        let playback=application::trim_memory(80);grain.and(playback)
    });
}
