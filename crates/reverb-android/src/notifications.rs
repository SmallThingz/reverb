use crate::{bridge::{Error, Result}, platform::Platform};
use jni::{JNIEnv, objects::JObject};

#[derive(Clone, Copy)]
pub enum Channel { Background, Saves, Playback, Restart, AutoStart }
impl Channel {
    pub fn id(self) -> &'static str { match self {
        Self::Background => "ReverbBackgroundRecorderChannel", Self::Saves => "ReverbRecorderChannel",
        Self::Playback => "saved_recording_playback", Self::Restart => "recording-resume", Self::AutoStart => "recording-auto-start",
    } }
    fn metadata(self) -> (&'static str, &'static str, i32) { match self {
        Self::Background => ("notification_channel_background", "notification_channel_background_description", 2),
        Self::Saves => ("notification_channel_save_results", "notification_channel_save_results_description", 3),
        Self::Playback => ("recording_playback_channel", "notification_channel_playback_description", 2),
        Self::Restart => ("boot_resume_channel", "notification_channel_restart_description", 2),
        Self::AutoStart => ("boot_auto_start_channel", "boot_auto_start_channel_description", 2),
    } }
}

pub fn channel(platform: &Platform, env: &mut JNIEnv<'_>, channel: Channel, create: bool) -> Result<()> {
    env.with_local_frame(16, |env| channel_in_frame(platform, env, channel, create))
}

fn channel_in_frame(platform: &Platform, env: &mut JNIEnv<'_>, channel: Channel, create: bool) -> Result<()> {
    let manager = platform.service(env, "notification")?;
    let id = env.new_string(channel.id())?;
    let existing = env.call_method(&manager, "getNotificationChannel", "(Ljava/lang/String;)Landroid/app/NotificationChannel;", &[(&id).into()])?.l()?;
    if existing.is_null() && !create { return Ok(()); }
    let (name_key, description_key, importance) = channel.metadata();
    let name = platform.text(env, name_key)?;
    let description = platform.text(env, description_key)?;
    let name = env.new_string(name)?;
    let description = env.new_string(description)?;
    let object = if existing.is_null() {
        env.new_object("android/app/NotificationChannel", "(Ljava/lang/String;Ljava/lang/CharSequence;I)V", &[(&id).into(), (&name).into(), importance.into()])?
    } else { existing };
    // Re-submit the existing object rather than resetting importance or user preferences.
    env.call_method(&object, "setName", "(Ljava/lang/CharSequence;)V", &[(&name).into()])?;
    env.call_method(&object, "setDescription", "(Ljava/lang/String;)V", &[(&description).into()])?;
    env.call_method(manager, "createNotificationChannel", "(Landroid/app/NotificationChannel;)V", &[(&object).into()])?;
    Ok(())
}

pub fn refresh_existing(platform: &Platform, env: &mut JNIEnv<'_>) -> Result<()> {
    for item in [Channel::Background, Channel::Saves, Channel::Playback, Channel::Restart, Channel::AutoStart] {
        channel(platform, env, item, false)?;
    }
    Ok(())
}

pub struct Action<'a> { pub icon: i32, pub label: &'a str, pub component: &'a str, pub action: &'a str, pub request: i32, pub generation: i64 }
pub struct Notice<'a> {
    pub channel: Channel, pub title: &'a str, pub message: &'a str, pub icon: &'a str,
    pub ongoing: bool, pub only_once: bool, pub progress: Option<(i32, i32)>,
    pub actions: &'a [Action<'a>],
}

pub fn build<'a>(platform: &Platform, env: &mut JNIEnv<'a>, notice: &Notice<'_>) -> Result<JObject<'a>> {
    // JObject/JValue drops do not delete JNI locals, including fluent builder returns.
    // Transfer only the finished notification into the caller's frame.
    env.with_local_frame_returning_local(32, |env| build_in_frame(platform, env, notice))
}

fn build_in_frame<'a>(platform: &Platform, env: &mut JNIEnv<'a>, notice: &Notice<'_>) -> Result<JObject<'a>> {
    channel(platform, env, notice.channel, true)?;
    let channel_id = env.new_string(notice.channel.id())?;
    let builder = env.new_object("android/app/Notification$Builder", "(Landroid/content/Context;Ljava/lang/String;)V",
        &[platform.context.as_obj().into(), (&channel_id).into()])?;
    let title = env.new_string(notice.title)?;
    let message = env.new_string(notice.message)?;
    let icon = platform.resource(env, "drawable", notice.icon)?;
    env.call_method(&builder, "setContentTitle", "(Ljava/lang/CharSequence;)Landroid/app/Notification$Builder;", &[(&title).into()])?;
    env.call_method(&builder, "setContentText", "(Ljava/lang/CharSequence;)Landroid/app/Notification$Builder;", &[(&message).into()])?;
    env.call_method(&builder, "setSmallIcon", "(I)Landroid/app/Notification$Builder;", &[icon.into()])?;
    env.call_method(&builder, "setOngoing", "(Z)Landroid/app/Notification$Builder;", &[notice.ongoing.into()])?;
    env.call_method(&builder, "setOnlyAlertOnce", "(Z)Landroid/app/Notification$Builder;", &[notice.only_once.into()])?;
    let open = platform.intent(env, "app.smallthingz.reverb.MainActivity", None)?;
    let pending = env.call_static_method("android/app/PendingIntent", "getActivity", "(Landroid/content/Context;ILandroid/content/Intent;I)Landroid/app/PendingIntent;",
        &[platform.context.as_obj().into(), 0.into(), (&open).into(), 0x04000000.into()])?.l()?;
    env.call_method(&builder, "setContentIntent", "(Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;", &[(&pending).into()])?;
    if let Some((maximum, current)) = notice.progress {
        env.call_method(&builder, "setProgress", "(IIZ)Landroid/app/Notification$Builder;", &[maximum.into(), current.into(), (maximum <= 0).into()])?;
    }
    for action in notice.actions {
        // The builder retains the Java action; temporary native handles need not
        // accumulate with the caller-supplied action count, even on failure.
        env.with_local_frame(16, |env| -> Result<()> {
            let intent = platform.intent(env, action.component, Some(action.action))?;
            let generation = env.new_string("generation")?;
            env.call_method(&intent, "putExtra", "(Ljava/lang/String;J)Landroid/content/Intent;", &[(&generation).into(), action.generation.into()])?;
            // PendingIntent identity includes generation, not just mutable extras.
            let data = env.new_string(format!("reverb-control://{}/{}/{}", action.request, action.generation, action.action))?;
            let data = env.call_static_method("android/net/Uri", "parse", "(Ljava/lang/String;)Landroid/net/Uri;", &[(&data).into()])?.l()?;
            env.call_method(&intent, "setData", "(Landroid/net/Uri;)Landroid/content/Intent;", &[(&data).into()])?;
            let pending = env.call_static_method("android/app/PendingIntent", "getForegroundService", "(Landroid/content/Context;ILandroid/content/Intent;I)Landroid/app/PendingIntent;",
                &[platform.context.as_obj().into(), action.request.into(), (&intent).into(), 0x0c000000.into()])?.l()?;
            let label = env.new_string(action.label)?;
            env.call_method(&builder, "addAction", "(ILjava/lang/CharSequence;Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;",
                &[action.icon.into(), (&label).into(), (&pending).into()])?;
            Ok(())
        })?;
    }
    Ok(env.call_method(builder, "build", "()Landroid/app/Notification;", &[])?.l()?)
}

pub fn promote(platform: &Platform, env: &mut JNIEnv<'_>, service: &JObject<'_>, id: i32, types: i32, notice: &Notice<'_>) -> Result<()> {
    if types == 0 { return Err(Error::Invalid("foreground service has no owner type".into())); }
    env.with_local_frame(8, |env| {
        let notification = build(platform, env, notice)?;
        if platform.sdk >= 29 {
            env.call_method(service, "startForeground", "(ILandroid/app/Notification;I)V", &[id.into(), (&notification).into(), types.into()])?;
        } else {
            env.call_method(service, "startForeground", "(ILandroid/app/Notification;)V", &[id.into(), (&notification).into()])?;
        }
        Ok(())
    })
}
pub fn publish(platform: &Platform, env: &mut JNIEnv<'_>, id: i32, notice: &Notice<'_>) -> Result<()> {
    env.with_local_frame(8, |env| {
        let notification = build(platform, env, notice)?;
        let manager = platform.service(env, "notification")?;
        env.call_method(manager, "notify", "(ILandroid/app/Notification;)V", &[id.into(), (&notification).into()])?;
        Ok(())
    })
}
pub fn cancel(platform: &Platform, env: &mut JNIEnv<'_>, id: i32) -> Result<()> {
    env.with_local_frame(4, |env| {
        let manager = platform.service(env, "notification")?;
        env.call_method(manager, "cancel", "(I)V", &[id.into()])?;
        Ok(())
    })
}
