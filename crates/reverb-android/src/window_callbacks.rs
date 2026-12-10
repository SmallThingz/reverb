//! Framework callbacks whose policy belongs to the live, generation-bound window.
use crate::{bridge::{self, Error, Result}, input, window};
use jni::{JNIEnv, objects::JObject, sys::{jboolean, jint, jvalue}};
use reverb_ui::{Input, Point};

fn super_bool(env: &mut JNIEnv<'_>, view: &JObject<'_>, method: &str,
    signature: &str, arguments: &[jvalue]) -> Result<bool> {
    let class = env.find_class("android/view/View")?;
    let class = env.auto_local(class);
    let method = env.get_method_id(&*class, method, signature)?;
    let raw = env.get_raw();
    let call = unsafe { (**raw).CallNonvirtualBooleanMethodA }
        .ok_or_else(|| Error::Unavailable("JNI nonvirtual boolean call unavailable".into()))?;
    let result = unsafe { call(raw, view.as_raw(), class.as_raw(), method.into_raw(), arguments.as_ptr()) };
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    Ok(result != 0)
}

// A failed framework notification must not leave native input/Back authority live.
// Clear its exception before refreshing the host, but retain both error reports.
fn refreshed(env: &mut JNIEnv<'_>, framework: Result<()>,
    refresh: impl FnOnce(&mut JNIEnv<'_>) -> Result<()>) -> Result<()> {
    let primary = framework.err().map(|error| bridge::describe_failure(env, "framework host notification", &error));
    let secondary = refresh(env).err().map(|error| bridge::describe_failure(env, "refresh native host", &error));
    match (primary, secondary) {
        (Some(a), Some(b)) => Err(Error::Unavailable(format!("{a}; additionally: {b}"))),
        (Some(error), None) | (None, Some(error)) => Err(Error::Unavailable(error)),
        (None, None) => Ok(()),
    }
}

fn observed_viewport(env: &mut JNIEnv<'_>, view: &JObject<'_>) -> Result<()> {
    let Some(host) = window::from_view(env, view)? else { return Ok(()); };
    // ViewTreeObserver may have queued its final callback before detach. Only
    // the current attached View may publish geometry; no saved Activity is used.
    if env.call_method(view, "isAttachedToWindow", "()Z", &[])?.z()? {
        host.appearance_layout(env)?;
    }
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onPreDraw(
    mut env: JNIEnv<'_>, view: JObject<'_>) -> jboolean {
    crate::entry(&mut env, "pre-draw window geometry", |env| observed_viewport(env, &view));
    // A failed geometry observation is diagnosed, never a permanent draw veto.
    true.into()
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onGlobalLayout(
    mut env: JNIEnv<'_>, view: JObject<'_>) {
    crate::entry(&mut env, "global window geometry", |env| observed_viewport(env, &view));
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onVisibilityChanged(
    mut env: JNIEnv<'_>, view: JObject<'_>, changed: JObject<'_>, visibility: jint) {
    crate::entry(&mut env, "view ancestor visibility", |env| {
        let framework = unsafe { bridge::super_void(env, &view, "android/view/View", "onVisibilityChanged",
            "(Landroid/view/View;I)V", &[jvalue { l: changed.as_raw() }, jvalue { i: visibility }]) };
        refreshed(env, framework, |env| window::refresh_view_visibility(env, &view, visibility == 0))
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onWindowFocusChanged(
    mut env: JNIEnv<'_>, view: JObject<'_>, focused: jboolean) {
    crate::entry(&mut env, "view window focus", |env| {
        let framework = unsafe { bridge::super_void(env, &view, "android/view/View", "onWindowFocusChanged",
            "(Z)V", &[jvalue { z: focused }]) };
        refreshed(env, framework, |env| window::refresh_view_host_with_focus(env, &view, focused != 0))
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onKeyMultiple(
    mut env: JNIEnv<'_>, view: JObject<'_>, code: jint, count: jint, event: JObject<'_>) -> jboolean {
    crate::entry(&mut env, "repeated text key", |env| {
        if code != 4 {
            if let Some(host) = window::from_view(env, &view)? {
                if host.accepts_input() && input::hardware(&host, env, &event)? { return Ok(true); }
            }
        }
        super_bool(env, &view, "onKeyMultiple", "(IILandroid/view/KeyEvent;)Z",
            &[jvalue { i: code }, jvalue { i: count }, jvalue { l: event.as_raw() }])
    }).unwrap_or(false).into()
}

fn scroll(env: &mut JNIEnv<'_>, view: &JObject<'_>, event: &JObject<'_>) -> Result<bool> {
    let Some(host) = window::from_view(env, view)? else { return Ok(false); };
    if !host.accepts_input() { return Ok(false); }
    if env.call_method(event, "getActionMasked", "()I", &[])?.i()? != 8 { return Ok(false); }
    let source = env.call_method(event, "getSource", "()I", &[])?.i()?;
    let pointer = source & 2 != 0;
    let rotary = source & 0x0040_0000 != 0;
    if !pointer && !rotary { return Ok(false); }
    let axis = if pointer { 9 } else { 26 };
    let delta = env.call_method(event, "getAxisValue", "(I)F", &[axis.into()])?.f()?;
    if !delta.is_finite() || delta == 0. { return Ok(false); }
    let context = env.call_method(view, "getContext", "()Landroid/content/Context;", &[])?.l()?;
    let config = env.call_static_method("android/view/ViewConfiguration", "get",
        "(Landroid/content/Context;)Landroid/view/ViewConfiguration;", &[(&context).into()])?.l()?;
    let factor = env.call_method(config, "getScaledVerticalScrollFactor", "()F", &[])?.f()?;
    if !factor.is_finite() || factor <= 0. || !host.density.is_finite() || host.density <= 0. { return Ok(false); }
    let delta_y = -delta * factor / host.density;
    if !delta_y.is_finite() { return Ok(false); }
    if pointer {
        let point = Point::new(env.call_method(event, "getX", "()F", &[])?.f()? / host.density,
            env.call_method(event, "getY", "()F", &[])?.f()? / host.density);
        if !point.x.is_finite() || !point.y.is_finite() || !host.accepts_input() { return Ok(false); }
        host.input(env, Input::Scroll { point, delta_y })
    } else {
        // A rotary encoder has no pointer location: the scene owns focused wheel
        // versus viewport routing, never a fabricated center-point hit.
        if !host.accepts_input() { return Ok(false); }
        host.input(env, Input::RotaryScroll { delta_y })
    }
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onGenericMotionEvent(
    mut env: JNIEnv<'_>, view: JObject<'_>, event: JObject<'_>) -> jboolean {
    crate::entry(&mut env, "generic pointer motion", |env| {
        if env.with_local_frame(24, |env| scroll(env, &view, &event))? { return Ok(true); }
        super_bool(env, &view, "onGenericMotionEvent", "(Landroid/view/MotionEvent;)Z",
            &[jvalue { l: event.as_raw() }])
    }).unwrap_or(false).into()
}
