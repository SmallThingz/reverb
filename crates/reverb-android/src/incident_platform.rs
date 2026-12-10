use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::JNIEnv;
use reverb_core::incidents::{IncidentClock, IncidentPlatform, ProcessIdentity, ProcessExitEvidence};
use std::{io, sync::Arc, time::{SystemTime, UNIX_EPOCH}};

pub struct AndroidIncidents { platform:Arc<Platform>, boot:i32, updated:i64 }
fn read_wall_ms()->io::Result<i64>{
    let time=SystemTime::now().duration_since(UNIX_EPOCH).map_err(io::Error::other)?;
    i64::try_from(time.as_millis()).map_err(io::Error::other)
}
fn read_elapsed_ms()->io::Result<i64>{
    let mut value=libc::timespec{tv_sec:0,tv_nsec:0};
    if unsafe{libc::clock_gettime(libc::CLOCK_BOOTTIME,&mut value)}!=0{return Err(io::Error::last_os_error())}
    if value.tv_sec<0||!(0..1_000_000_000).contains(&value.tv_nsec){return Err(io::Error::other("invalid boot clock sample"))}
    i64::try_from(value.tv_sec as i128*1000+value.tv_nsec as i128/1_000_000).map_err(io::Error::other)
}
// Presentation-only compatibility clocks; incident authority uses fallible samples below.
pub fn wall_ms()->i64{SystemTime::now().duration_since(UNIX_EPOCH).map(|v|v.as_millis().min(i64::MAX as u128) as i64).unwrap_or(0)}
pub fn elapsed_ms()->i64{
    let mut value=libc::timespec{tv_sec:0,tv_nsec:0};
    if unsafe{libc::clock_gettime(libc::CLOCK_BOOTTIME,&mut value)}!=0{return 0}
    (value.tv_sec as i128*1000+value.tv_nsec as i128/1_000_000).clamp(0,i64::MAX as i128) as i64
}
fn optional_metadata<T>(env:&mut JNIEnv<'_>,fallback:T,read:impl FnOnce(&mut JNIEnv<'_>)->Result<T>)->Result<T>{
    // Only this optional read's exception may be discarded, never a prior failure.
    if env.exception_check()?{return Err(jni::errors::Error::JavaException.into())}
    let result=bridge::rust_frame(env,16,read);
    let pending=env.exception_check()?;
    if pending{env.exception_clear()?;}
    Ok(match result{Ok(value) if !pending=>value,_=>fallback})
}
impl AndroidIncidents{
    pub fn new(platform:Arc<Platform>,env:&mut JNIEnv<'_>)->Result<(ProcessIdentity,Self)>{
        if env.exception_check()?{return Err(jni::errors::Error::JavaException.into())}
        let pid=env.call_static_method("android/os/Process","myPid","()I",&[])?.i()?;
        let start=env.call_static_method("android/os/Process","getStartElapsedRealtime","()J",&[])?.j()?;
        let now=read_elapsed_ms()?;let wall=read_wall_ms()?;
        if pid<=0||start<0||start>now{return Err(Error::Invalid("invalid authoritative incident process identity".into()))}
        let boot=optional_metadata(env,-1,|env|{
            let resolver=env.call_method(platform.context.as_obj(),"getContentResolver","()Landroid/content/ContentResolver;",&[])?.l()?;
            let boot_key=env.new_string("boot_count")?;
            let value=env.call_static_method("android/provider/Settings$Global","getInt","(Landroid/content/ContentResolver;Ljava/lang/String;I)I",&[(&resolver).into(),(&boot_key).into(),(-1).into()])?.i()?;
            Ok(value.max(-1))
        })?;
        let updated=optional_metadata(env,0,|env|{
            let manager=env.call_method(platform.context.as_obj(),"getPackageManager","()Landroid/content/pm/PackageManager;",&[])?.l()?;
            let name=env.new_string(&platform.package)?;
            let package=env.call_method(manager,"getPackageInfo","(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;",&[(&name).into(),0.into()])?.l()?;
            Ok(env.get_field(package,"lastUpdateTime","J")?.j()?)
        })?;
        let identity=ProcessIdentity{pid,started_elapsed_ms:start,started_wall_ms:wall.saturating_sub(now.saturating_sub(start)),supports_exit_evidence:platform.sdk>=30};
        Ok((identity,Self{platform,boot,updated}))
    }
}
impl IncidentPlatform for AndroidIncidents{
    fn clock(&self)->io::Result<IncidentClock>{Ok(IncidentClock{wall_ms:read_wall_ms()?,elapsed_ms:read_elapsed_ms()?,boot_count:self.boot,package_last_update_ms:self.updated})}
    fn exit_evidence(&self,pid:i32,limit:usize)->io::Result<Vec<ProcessExitEvidence>>{
        if self.platform.sdk<30{return Ok(Vec::new())}
        self.platform.with_env(|env|{
            let manager=self.platform.service(env,"activity")?;
            let package=env.new_string(&self.platform.package)?;
            let limit=i32::try_from(limit).map_err(|_|Error::Invalid("exit evidence limit out of range".into()))?;
            let list=env.call_method(manager,"getHistoricalProcessExitReasons","(Ljava/lang/String;II)Ljava/util/List;",&[(&package).into(),pid.into(),limit.into()])?.l()?;
            if list.is_null(){return Err(Error::Unavailable("process exit evidence unavailable".into()))}
            let count=env.call_method(&list,"size","()I",&[])?.i()?.min(limit);
            let mut result=Vec::with_capacity(count.max(0) as usize);
            for index in 0..count{
                let evidence=env.with_local_frame(32,|env|->Result<ProcessExitEvidence>{
                    let item=env.call_method(&list,"get","(I)Ljava/lang/Object;",&[index.into()])?.l()?;
                    let integer=|env:&mut JNIEnv<'_>,name|->Result<i32>{Ok(env.call_method(&item,name,"()I",&[])?.i()?)};
                    let long=|env:&mut JNIEnv<'_>,name|->Result<i64>{Ok(env.call_method(&item,name,"()J",&[])?.j()?)};
                    let description=env.call_method(&item,"getDescription","()Ljava/lang/String;",&[])?.l()?;
                    Ok(ProcessExitEvidence{pid:integer(env,"getPid")?,timestamp_ms:long(env,"getTimestamp")?,reason:integer(env,"getReason")?,status:integer(env,"getStatus")?,
                        importance:integer(env,"getImportance")?,pss_kb:long(env,"getPss")?,rss_kb:long(env,"getRss")?,description:if description.is_null(){None}else{Some(bridge::string(env,description)?)}})
                })?;
                result.push(evidence);
            }
            Ok(result)
        }).map_err(|e|io::Error::other(e.to_string()))
    }
}
