//! Mount one Android Views backend action into a naturally measured, scrollable menu column.
use jni::{
    EnvUnowned, errors::ThrowRuntimeExAndDefault, jni_sig, jni_str,
    objects::{JObject, JString},
};
use native_ui::{IRect, RenderTarget, android::{AndroidTarget, MountError}, dsl::ActionId, ui};

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeAnchoredMenu_mountAction<'a>(
    mut incoming: EnvUnowned<'a>,
    _: JObject<'a>,
    column: JObject<'a>,
    label: JString<'a>,
    enabled: bool,
    listener: JObject<'a>,
) -> JObject<'a> {
    incoming.with_env(|env| -> Result<_, MountError> {
        let context = env.call_method(&column, jni_str!("getContext"),
            jni_sig!("()Landroid/content/Context;"), &[])?.l()?;
        let slot = env.new_object(jni_str!("android/widget/FrameLayout"),
            jni_sig!("(Landroid/content/Context;)V"), &[(&context).into()])?;
        let action = ActionId(1);
        let label = label.try_to_string(env)?;
        let scene = ui! { button(IRect::new(0, 0, 1, 1), None, &label, action, enabled) };
        let button = AndroidTarget::new(env, &slot)
            .with_actions(|id| (id == action).then_some(&listener))
            .render(&scene)?;
        let size = env.new_object(jni_str!("android/widget/FrameLayout$LayoutParams"),
            jni_sig!("(II)V"), &[(-1).into(), (-2).into()])?;
        env.call_method(&button, jni_str!("setLayoutParams"),
            jni_sig!("(Landroid/view/ViewGroup$LayoutParams;)V"), &[(&size).into()])?;
        env.call_method(&column, jni_str!("addView"), jni_sig!("(Landroid/view/View;II)V"),
            &[(&slot).into(), (-1).into(), (-2).into()])?;
        Ok(button)
    }).resolve::<ThrowRuntimeExAndDefault>()
}
