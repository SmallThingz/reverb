//! Recorder foreground publication. Quick Save retains its historical PendingIntent identity.
use crate::{bridge::{Error,Result},notifications::{self,Channel},platform::Platform};
use jni::{JNIEnv,objects::{GlobalRef,JObject}};

pub(super) const ID:i32=458;
#[derive(Clone,Copy,PartialEq,Eq)]
pub(super) enum Content{Recording{silenced:Option<bool>},Saving,Clearing,Retaining}
impl Content{
    fn key(self,sdk:i32)->&'static str{match self{
        Self::Recording{silenced} if sdk>=29=>match silenced{
            Some(true)=>"recording_microphone_unavailable",
            Some(false)=>"quick_tile_recording",None=>"recording_microphone_status_unavailable",
        },
        Self::Recording{..}=>"quick_tile_recording",Self::Saving=>"saving",
        Self::Clearing=>"clearing_buffer",Self::Retaining=>"updating_buffer_retention",
    }}
}
#[derive(Clone,Copy,PartialEq,Eq)]
pub(super) struct Publication{pub types:i32,pub content:Content,pub quick_save:bool}
impl Publication{
    pub fn new(types:i32,content:Content,quick_save:bool)->Self{
        Self{types,content,quick_save:quick_save&&matches!(content,Content::Recording{..})}
    }
}
fn build<'a>(platform:&Platform,env:&mut JNIEnv<'a>,publication:Publication,only_once:bool)->Result<JObject<'a>>{
    env.with_local_frame_returning_local(32,|env|{
        let channel=env.new_string(Channel::Background.id())?;
        let builder=env.new_object("android/app/Notification$Builder","(Landroid/content/Context;Ljava/lang/String;)V",&[platform.context.as_obj().into(),(&channel).into()])?;
        let title_text=platform.text(env,"app_name")?;
        let title=env.new_string(title_text)?;
        let message_text=platform.text(env,publication.content.key(platform.sdk))?;
        let message=env.new_string(message_text)?;
        let icon=platform.resource(env,"drawable","ic_notification_recording")?;
        env.call_method(&builder,"setContentTitle","(Ljava/lang/CharSequence;)Landroid/app/Notification$Builder;",&[(&title).into()])?;
        env.call_method(&builder,"setContentText","(Ljava/lang/CharSequence;)Landroid/app/Notification$Builder;",&[(&message).into()])?;
        env.call_method(&builder,"setSmallIcon","(I)Landroid/app/Notification$Builder;",&[icon.into()])?;
        env.call_method(&builder,"setPriority","(I)Landroid/app/Notification$Builder;",&[(-1).into()])?;
        env.call_method(&builder,"setOngoing","(Z)Landroid/app/Notification$Builder;",&[true.into()])?;
        env.call_method(&builder,"setOnlyAlertOnce","(Z)Landroid/app/Notification$Builder;",&[only_once.into()])?;
        let open=platform.intent(env,"app.smallthingz.reverb.MainActivity",None)?;
        let pending=env.call_static_method("android/app/PendingIntent","getActivity","(Landroid/content/Context;ILandroid/content/Intent;I)Landroid/app/PendingIntent;",&[platform.context.as_obj().into(),0.into(),(&open).into(),0x04000000.into()])?.l()?;
        env.call_method(&builder,"setContentIntent","(Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;",&[(&pending).into()])?;
        if publication.quick_save&&matches!(publication.content,Content::Recording{..}){
            let intent=platform.intent(env,"app.smallthingz.reverb.ReverbService",Some("app.smallthingz.reverb.QUICK_SAVE"))?;
            // No extras/data: stale notification clicks are validated against current settings.
            let pending=env.call_static_method("android/app/PendingIntent","getForegroundService","(Landroid/content/Context;ILandroid/content/Intent;I)Landroid/app/PendingIntent;",&[platform.context.as_obj().into(),472.into(),(&intent).into(),0x0c000000.into()])?.l()?;
            let label_text=platform.text(env,"quick_save")?;
            let label=env.new_string(label_text)?;
            let icon=platform.resource(env,"drawable","ic_qs_quick_save")?;
            env.call_method(&builder,"addAction","(ILjava/lang/CharSequence;Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;",&[icon.into(),(&label).into(),(&pending).into()])?;
        }
        Ok(env.call_method(builder,"build","()Landroid/app/Notification;",&[])?.l()?)
    })
}
pub(super) fn publish(env:&mut JNIEnv<'_>,service:&GlobalRef,publication:Publication,promote:bool)->Result<()>{
    if !matches!(publication.types,1|128){return Err(Error::Invalid("recorder foreground type must be microphone or dataSync".into()))}
    let platform=Platform::get()?;
    env.with_local_frame(8,|env|{
        if promote{notifications::channel(&platform,env,Channel::Background,true)?;}
        let notice=build(&platform,env,publication,!promote)?;
        if promote{
            if platform.sdk>=29{
                env.call_method(service.as_obj(),"startForeground","(ILandroid/app/Notification;I)V",&[ID.into(),(&notice).into(),publication.types.into()])?;
            }else{
                env.call_method(service.as_obj(),"startForeground","(ILandroid/app/Notification;)V",&[ID.into(),(&notice).into()])?;
            }
        }else{
            let manager=platform.service(env,"notification")?;
            env.call_method(manager,"notify","(ILandroid/app/Notification;)V",&[ID.into(),(&notice).into()])?;
        }
        Ok(())
    })
}
