//! Passive centered status for the admitted boot helper. No process-wide renderer or callbacks.
use native_ui::{
    dsl::{CenteredStatusSpacing, CenteredStatusStyle, StatusPhase},
    units::Density,
};

struct Presentation<'a> {
    phase: StatusPhase<'a>,
    spacing: CenteredStatusSpacing,
}

impl<'a> Presentation<'a> {
    fn new(message: &'a str, completed: bool, density: f32) -> Option<Self> {
        let phase = if completed {
            StatusPhase::Completed(message)
        } else {
            StatusPhase::Pending(message)
        };
        Some(Self {
            phase,
            spacing: CenteredStatusStyle::default().spacing(Density::new(density))?,
        })
    }

    fn progress_visibility(&self) -> i32 {
        // INVISIBLE keeps the progress slot in layout after confirmation.
        if self.phase.is_pending() { 0 } else { 4 }
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::Presentation;
    use crate::appearance::ReverbTheme;
    use crate::window::{Result, WindowError};
    use jni::{
        EnvUnowned, errors::ThrowRuntimeExAndDefault, jni_sig, jni_str,
        objects::{JObject, JString},
    };
    use native_ui::{IRect, android::{bind_text_label, mount_node}, ui};

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_smallthingz_reverb_BootResumeContentView_render<'j>(
        mut incoming: EnvUnowned<'j>, view: JObject<'j>, column: JObject<'j>, mark: JObject<'j>,
        host: JObject<'j>, progress: JObject<'j>, message: JString<'j>, completed: bool,
        density: f32, dark: bool,
    ) {
        incoming.with_env(|env| -> Result<()> {
            let text = message.try_to_string(env)?;
            let status = Presentation::new(&text, completed, density)
                .ok_or(WindowError::Invalid("Invalid boot window density"))?;
            let theme = ReverbTheme::resolve(env, &view, dark)?;
            let child = env.call_method(&host, jni_str!("getChildAt"),
                jni_sig!("(I)Landroid/view/View;"), &[0.into()])?.l()?;
            if child.is_null() {
                let node = ui! { text(IRect::new(0, 0, 1, 1), None, status.phase.message()) };
                let heading = mount_node(env, &host, &node, |_| None)?;
                let params = env.new_object(jni_str!("android/widget/FrameLayout$LayoutParams"),
                    jni_sig!("(II)V"), &[(-1).into(), (-2).into()])?;
                env.call_method(&heading, jni_str!("setLayoutParams"),
                    jni_sig!("(Landroid/view/ViewGroup$LayoutParams;)V"), &[(&params).into()])?;
                env.call_method(&heading, jni_str!("setGravity"), jni_sig!("(I)V"), &[17.into()])?;
                env.call_method(&heading, jni_str!("setTextSize"), jni_sig!("(F)V"), &[20f32.into()])?;
                env.call_method(&heading, jni_str!("setTextColor"), jni_sig!("(I)V"), &[(theme.ink as i32).into()])?;
                env.call_method(&heading, jni_str!("setAccessibilityHeading"), jni_sig!("(Z)V"), &[true.into()])?;
                env.call_method(&heading, jni_str!("setAccessibilityLiveRegion"), jni_sig!("(I)V"), &[1.into()])?;
                let pad = status.spacing.text;
                env.call_method(&heading, jni_str!("setPadding"), jni_sig!("(IIII)V"),
                    &[0.into(), pad.into(), 0.into(), pad.into()])?;
                let outer = status.spacing.outer;
                env.call_method(&column, jni_str!("setPadding"), jni_sig!("(IIII)V"), &[outer.into(); 4])?;
                let size = status.spacing.mark;
                let mark_params = env.new_object(jni_str!("android/widget/LinearLayout$LayoutParams"),
                    jni_sig!("(II)V"), &[size.into(), size.into()])?;
                env.call_method(&mark, jni_str!("setLayoutParams"),
                    jni_sig!("(Landroid/view/ViewGroup$LayoutParams;)V"), &[(&mark_params).into()])?;
                let tint = env.call_static_method(jni_str!("android/content/res/ColorStateList"),
                    jni_str!("valueOf"), jni_sig!("(I)Landroid/content/res/ColorStateList;"),
                    &[(theme.accent as i32).into()])?.l()?;
                env.call_method(&progress, jni_str!("setIndeterminateTintList"),
                    jni_sig!("(Landroid/content/res/ColorStateList;)V"), &[(&tint).into()])?;
                env.call_method(&view, jni_str!("setBackgroundColor"), jni_sig!("(I)V"), &[(theme.page as i32).into()])?;
            } else {
                bind_text_label(env, &child, status.phase.message())?;
            }
            env.call_method(&progress, jni_str!("setVisibility"), jni_sig!("(I)V"), &[status.progress_visibility().into()])?;
            Ok(())
        }).resolve::<ThrowRuntimeExAndDefault>()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn completed_heading_replaces_pending_text_and_reserves_progress_space() {
        let pending = Presentation::new("Reprise…", false, 1.31).unwrap();
        let done = Presentation::new("Enregistrement repris", true, 1.31).unwrap();
        assert_eq!(pending.phase.message(), "Reprise…");
        assert_eq!(pending.progress_visibility(), 0);
        assert_eq!(done.phase.message(), "Enregistrement repris");
        assert_eq!(done.progress_visibility(), 4);
        assert_eq!(pending.spacing, done.spacing);
        assert_eq!((done.spacing.outer, done.spacing.mark, done.spacing.text), (41, 82, 20));
    }
}
