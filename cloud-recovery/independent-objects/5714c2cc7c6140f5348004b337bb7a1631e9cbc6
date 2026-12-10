//! The About route owns a floating platform window. Its independent scroll viewport
//! measures to its content on tall displays and to the available height on short ones.
use jni::{
    EnvUnowned, JValue, errors::ThrowRuntimeExAndDefault, jni_sig, jni_str,
    objects::{JObject, JString},
};
use native_ui::{IRect, RenderTarget, android::{AndroidTarget, MountError}, dsl::ActionId, ui};

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeAboutScreen_createDialog<'j>(
    mut incoming: EnvUnowned<'j>, listener: JObject<'j>, activity: JObject<'j>,
    theme: i32, layout: i32, link_slot: i32, github_icon: i32, title: JString<'j>,
    repository: JString<'j>,
) -> JObject<'j> {
    incoming.with_env(|env| -> Result<JObject<'j>, MountError> {
        let dialog = env.new_object(jni_str!("androidx/activity/ComponentDialog"),
            jni_sig!("(Landroid/content/Context;I)V"), &[JValue::Object(&activity), JValue::Int(theme)])?;
        env.call_method(&dialog, jni_str!("setTitle"), jni_sig!("(Ljava/lang/CharSequence;)V"), &[JValue::Object(&title)])?;
        env.call_method(&dialog, jni_str!("setContentView"), jni_sig!("(I)V"), &[JValue::Int(layout)])?;
        let window = env.call_method(&dialog, jni_str!("getWindow"), jni_sig!("()Landroid/view/Window;"), &[])?.l()?;
        env.call_method(&window, jni_str!("setGravity"), jni_sig!("(I)V"), &[JValue::Int(48)])?;
        env.call_method(&window, jni_str!("setLayout"), jni_sig!("(II)V"), &[JValue::Int(-1), JValue::Int(-2)])?;
        env.call_method(&dialog, jni_str!("setCanceledOnTouchOutside"), jni_sig!("(Z)V"), &[JValue::Bool(true)])?;

        let host = env.call_method(&dialog, jni_str!("findViewById"), jni_sig!("(I)Landroid/view/View;"),
            &[JValue::Int(link_slot)])?.l()?;
        let label = repository.try_to_string(env)?;
        let action = ActionId(1);
        let scene = ui! { button(IRect::new(0, 0, 1, 1), None, &label, action, true) };
        let link = AndroidTarget::new(env, &host)
            .with_actions(|id| (id == action).then_some(&listener)).render(&scene)?;
        let params = env.new_object(jni_str!("android/widget/FrameLayout$LayoutParams"), jni_sig!("(II)V"),
            &[JValue::Int(-1), JValue::Int(-2)])?;
        env.call_method(&link, jni_str!("setLayoutParams"), jni_sig!("(Landroid/view/ViewGroup$LayoutParams;)V"),
            &[JValue::Object(&params)])?;
        env.call_method(&link, jni_str!("setAllCaps"), jni_sig!("(Z)V"), &[JValue::Bool(false)])?;
        env.call_method(&link, jni_str!("setCompoundDrawablesRelativeWithIntrinsicBounds"), jni_sig!("(IIII)V"),
            &[JValue::Int(github_icon), JValue::Int(0), JValue::Int(0), JValue::Int(0)])?;
        let tint = env.call_method(&link, jni_str!("getTextColors"), jni_sig!("()Landroid/content/res/ColorStateList;"), &[])?.l()?;
        env.call_method(&link, jni_str!("setCompoundDrawableTintList"), jni_sig!("(Landroid/content/res/ColorStateList;)V"),
            &[JValue::Object(&tint)])?;
        Ok(dialog)
    }).resolve::<ThrowRuntimeExAndDefault>()
}
