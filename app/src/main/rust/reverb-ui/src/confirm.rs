//! Bottom-origin confirmation window. Android measures translated labels and supplies
//! focus, scrolling and cancellation. The portable footer chooses widths and stacking.
use crate::appearance::ReverbTheme;
use jni::{Env, EnvUnowned, JValue, errors::ThrowRuntimeExAndDefault, jni_sig, jni_str,
    objects::{JObject, JString}};
use native_ui::{IRect, RenderTarget, android::{AndroidTarget, MountError}, dsl::ActionId, ui};
use smallthingz_native_ui::footer::{self, Constraints, Size, Width};

fn find<'a>(env: &mut Env<'a>, dialog: &JObject, id: i32) -> Result<JObject<'a>, MountError> {
    Ok(env.call_method(dialog, jni_str!("findViewById"), jni_sig!("(I)Landroid/view/View;"), &[id.into()])?.l()?)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeConfirmationWindow_createDialog<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, activity: JObject<'a>, theme: i32, layout: i32,
    width: i32, title_id: i32, title: JString<'a>, message_id: i32, message: JString<'a>,
) -> JObject<'a> {
    incoming.with_env(|env| -> Result<_, MountError> {
        let dialog = env.new_object(jni_str!("app/smallthingz/reverb/NativeConfirmationDialog"),
            jni_sig!("(Landroid/content/Context;I)V"), &[(&activity).into(), theme.into()])?;
        env.call_method(&dialog, jni_str!("setTitle"), jni_sig!("(Ljava/lang/CharSequence;)V"), &[(&title).into()])?;
        env.call_method(&dialog, jni_str!("setContentView"), jni_sig!("(I)V"), &[layout.into()])?;
        for (id, text) in [(title_id, title), (message_id, message)] {
            let view = find(env, &dialog, id)?;
            env.call_method(&view, jni_str!("setText"), jni_sig!("(Ljava/lang/CharSequence;)V"), &[(&text).into()])?;
        }
        let window = env.call_method(&dialog, jni_str!("getWindow"), jni_sig!("()Landroid/view/Window;"), &[])?.l()?;
        env.call_method(&window, jni_str!("setGravity"), jni_sig!("(I)V"), &[81.into()])?;
        env.call_method(&window, jni_str!("setLayout"), jni_sig!("(II)V"), &[width.into(), (-2).into()])?;
        env.call_method(&dialog, jni_str!("setCanceledOnTouchOutside"), jni_sig!("(Z)V"), &[true.into()])?;
        Ok(dialog)
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeConfirmationWindow_addAction<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, dialog: JObject<'a>, host_id: i32,
    label: JString<'a>, enabled: bool, destructive: bool, icon: i32, primary: bool, dark: bool,
    density: f32, listener: JObject<'a>,
) {
    incoming.with_env(|env| -> Result<(), MountError> {
        let host = find(env, &dialog, host_id)?;
        let action = ActionId(1);
        let label = label.try_to_string(env)?;
        let scene = ui! { button(IRect::new(0, 0, 1, 1), None, &label, action, enabled) };
        let view = AndroidTarget::new(env, &host).with_actions(|id| (id == action).then_some(&listener)).render(&scene)?;
        let theme = ReverbTheme::resolve(env, &view, dark)?;
        let (fill, ink) = match (destructive, primary, dark) {
            (true, _, true) => (0xffffb4ab, 0xff690005),
            (true, _, false) => (0xffba1a1a, 0xffffffff),
            (_, true, _) => (theme.accent, theme.on_accent),
            _ => (theme.group, theme.ink),
        };
        let tint = env.call_static_method(jni_str!("android/content/res/ColorStateList"), jni_str!("valueOf"),
            jni_sig!("(I)Landroid/content/res/ColorStateList;"), &[(fill as i32).into()])?.l()?;
        env.call_method(&view, jni_str!("setBackgroundTintList"), jni_sig!("(Landroid/content/res/ColorStateList;)V"), &[(&tint).into()])?;
        env.call_method(&view, jni_str!("setTextColor"), jni_sig!("(I)V"), &[(ink as i32).into()])?;
        env.call_method(&view, jni_str!("setAllCaps"), jni_sig!("(Z)V"), &[false.into()])?;
        env.call_method(&view, jni_str!("setSingleLine"), jni_sig!("(Z)V"), &[false.into()])?;
        if icon != 0 {
            env.call_method(&view, jni_str!("setCompoundDrawablesRelativeWithIntrinsicBounds"), jni_sig!("(IIII)V"),
                &[icon.into(), 0.into(), 0.into(), 0.into()])?;
            let colors = env.call_method(&view, jni_str!("getTextColors"), jni_sig!("()Landroid/content/res/ColorStateList;"), &[])?.l()?;
            env.call_method(&view, jni_str!("setCompoundDrawableTintList"), jni_sig!("(Landroid/content/res/ColorStateList;)V"), &[(&colors).into()])?;
            env.call_method(&view, jni_str!("setCompoundDrawablePadding"), jni_sig!("(I)V"), &[((8. * density).round() as i32).into()])?;
        }
        let pad = (16. * density).round() as i32;
        env.call_method(&view, jni_str!("setPadding"), jni_sig!("(IIII)V"), &[pad.into(), 0.into(), pad.into(), 0.into()])?;
        env.call_method(&view, jni_str!("setMinHeight"), jni_sig!("(I)V"), &[((48. * density).round() as i32).into()])?;
        if !enabled {
            env.call_method(&view, jni_str!("setAlpha"), jni_sig!("(F)V"), &[0.5f32.into()])?;
        }
        Ok(())
    }).resolve::<ThrowRuntimeExAndDefault>()
}

fn measure(env: &mut Env, view: &JObject, width: Width) -> Result<Size, MountError> {
    let spec = match width {
        Width::Exact(w) => 0x40000000 | w,
        Width::AtMost(w) => 0x80000000 | w,
    };
    env.call_method(view, jni_str!("measure"), jni_sig!("(II)V"), &[(spec as i32).into(), 0.into()])?;
    Ok(Size {
        width: env.call_method(view, jni_str!("getMeasuredWidth"), jni_sig!("()I"), &[])?.i()? as u32,
        height: env.call_method(view, jni_str!("getMeasuredHeight"), jni_sig!("()I"), &[])?.i()? as u32,
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeConfirmationWindow_layoutActions<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, dialog: JObject<'a>, host_id: i32,
    width: i32, density: f32, rtl: bool,
) {
    incoming.with_env(|env| -> Result<(), MountError> {
        let host = find(env, &dialog, host_id)?;
        let count = env.call_method(&host, jni_str!("getChildCount"), jni_sig!("()I"), &[])?.i()?;
        let mut views = Vec::new();
        for index in 0..count {
            views.push(env.call_method(&host, jni_str!("getChildAt"), jni_sig!("(I)Landroid/view/View;"), &[index.into()])?.l()?);
        }
        let bounds = Constraints { width: width as u32, height_limit: None, rtl, density };
        let minimums = vec![(48. * density).round() as u32; views.len()];
        let mut failure = None;
        let layout = footer::layout(bounds, &minimums, |i, w| match measure(env, &views[i], w) {
            Ok(size) => Some(size),
            Err(error) => { failure = Some(error); None }
        });
        let layout = layout.ok_or_else(|| failure.unwrap_or(MountError::InvalidChildLayoutParams))?;
        for (index, (view, rect)) in views.iter().zip(layout.actions).enumerate() {
            let first = index == 0;
            let single = count == 1;
            let left = single || first != rtl;
            let right = single || first == rtl;
            let (top_left, top_right, bottom_right, bottom_left) = if layout.stacked {
                (first, first, !first, !first)
            } else { (left, right, right, left) };
            let radius = |outer| if outer { 14. * density } else { 0. };
            let corners = [top_left, top_right, bottom_right, bottom_left].map(radius);
            let radii = env.new_float_array(8)?;
            env.set_float_array_region(&radii, 0, &[corners[0], corners[0], corners[1], corners[1],
                corners[2], corners[2], corners[3], corners[3]])?;
            let shape = env.new_object(jni_str!("android/graphics/drawable/GradientDrawable"), jni_sig!("()V"), &[])?;
            env.call_method(&shape, jni_str!("setCornerRadii"), jni_sig!("([F)V"), &[(&radii).into()])?;
            let fill = env.call_method(view, jni_str!("getBackgroundTintList"), jni_sig!("()Landroid/content/res/ColorStateList;"), &[])?.l()?;
            env.call_method(&shape, jni_str!("setColor"), jni_sig!("(Landroid/content/res/ColorStateList;)V"), &[(&fill).into()])?;
            let pressed = env.call_static_method(jni_str!("android/content/res/ColorStateList"), jni_str!("valueOf"),
                jni_sig!("(I)Landroid/content/res/ColorStateList;"), &[0x33000000.into()])?.l()?;
            let ripple = env.new_object(jni_str!("android/graphics/drawable/RippleDrawable"),
                jni_sig!("(Landroid/content/res/ColorStateList;Landroid/graphics/drawable/Drawable;Landroid/graphics/drawable/Drawable;)V"),
                &[(&pressed).into(), (&shape).into(), JValue::Object(&JObject::null())])?;
            env.call_method(view, jni_str!("setBackgroundTintList"), jni_sig!("(Landroid/content/res/ColorStateList;)V"), &[JValue::Object(&JObject::null())])?;
            env.call_method(view, jni_str!("setBackground"), jni_sig!("(Landroid/graphics/drawable/Drawable;)V"), &[(&ripple).into()])?;
            let params = env.new_object(jni_str!("android/widget/FrameLayout$LayoutParams"), jni_sig!("(III)V"),
                &[(rect.width as i32).into(), (rect.height as i32).into(), 51.into()])?;
            env.set_field(&params, jni_str!("leftMargin"), jni_sig!("I"), (rect.x as i32).into())?;
            env.set_field(&params, jni_str!("topMargin"), jni_sig!("I"), (rect.y as i32).into())?;
            env.call_method(view, jni_str!("setLayoutParams"), jni_sig!("(Landroid/view/ViewGroup$LayoutParams;)V"), &[JValue::Object(&params)])?;
        }
        env.call_method(&host, jni_str!("setMinimumHeight"), jni_sig!("(I)V"), &[((layout.content_height as i32) + if count == 1 { (24. * density).round() as i32 } else { 0 }).into()])?;
        Ok(())
    }).resolve::<ThrowRuntimeExAndDefault>()
}
