//! Passive, content-sized window feedback. The parent is outside the route's scroll viewport.
use crate::appearance::{self, Material, ReverbTheme};
use crate::window::Result;
use jni::{EnvUnowned, errors::ThrowRuntimeExAndDefault, jni_sig, jni_str, objects::{JObject, JString}};
use native_ui::{IRect, android::mount_node, ui};

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFeedbackOverlay_mount<'j>(
    mut incoming: EnvUnowned<'j>, _: JObject<'j>, parent: JObject<'j>, message: JString<'j>,
    tone: JString<'j>, dark: bool, density: f32,
) {
    incoming.with_env(|env| -> Result<()> {
        let message = message.try_to_string(env)?;
        let node = ui! { text(IRect::new(0, 0, 1, 1), None, &message) };
        let label = mount_node(env, &parent, &node, |_| None)?;
        let theme = ReverbTheme::new(dark);
        appearance::background(env, &label, theme, Material::Group, density)?;
        let ink = match tone.try_to_string(env)?.as_str() {
            "SUCCESS" => theme.accent,
            "ERROR" => if dark { 0xffffb4ab } else { 0xffba1a1a },
            _ => theme.ink,
        };
        let horizontal = (16. * density).round() as i32;
        let vertical = (10. * density).round() as i32;
        env.call_method(&label, jni_str!("setTextColor"), jni_sig!("(I)V"), &[(ink as i32).into()])?;
        env.call_method(&label, jni_str!("setTextSize"), jni_sig!("(F)V"), &[appearance::BODY_SP.into()])?;
        env.call_method(&label, jni_str!("setPadding"), jni_sig!("(IIII)V"),
            &[horizontal.into(), vertical.into(), horizontal.into(), vertical.into()])?;
        env.call_method(&label, jni_str!("setAccessibilityLiveRegion"), jni_sig!("(I)V"), &[1.into()])?;
        let params = env.new_object(jni_str!("android/widget/FrameLayout$LayoutParams"), jni_sig!("(II)V"),
            &[(-2).into(), (-2).into()])?;
        env.call_method(&label, jni_str!("setLayoutParams"), jni_sig!("(Landroid/view/ViewGroup$LayoutParams;)V"),
            &[(&params).into()])?;
        Ok(())
    }).resolve::<ThrowRuntimeExAndDefault>()
}
