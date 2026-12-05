//! Reverb materials for retained Android views. Geometry is in dp, type sizes in sp.
//! Reference: main's ReverbDesign, settingsGroup and action-sheet recipes.
use jni::{Env, errors::Result, jni_sig, jni_str, objects::{JObject, JValue}};
use smallthingz_native_ui::surface;

pub const TOOLBAR_HEIGHT: f32 = 58.0;
pub const CONTROL_MIN_HEIGHT: f32 = 48.0;
pub const GROUP_RADIUS: f32 = 20.0;
pub const DIALOG_RADIUS: f32 = 28.0;
pub const BODY_SP: f32 = 16.0;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Material { Page, Group, Dialog, Status }

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ReverbTheme {
    pub page: u32,
    pub group: u32,
    pub ink: u32,
    pub muted: u32,
    pub accent: u32,
    pub on_accent: u32,
    pub edge: u32,
    outline: u32,
    pub dialog_ink: u32,
    pub scrim: u32,
    dark: bool,
}

impl ReverbTheme {
    pub fn new(dark: bool) -> Self {
        let role = |index| surface::stui_v1_inspection_color(u32::from(dark), index);
        let page = role(6);
        let ink = role(1);
        Self {
            page, group: role(0), ink, muted: role(5), accent: role(2), on_accent: role(3),
            edge: role(4), outline: if dark { 0xff938f99 } else { 0xff79747e }, scrim: 0x52000000,
            dialog_ink: surface::stui_v1_reader_page_ink(page, if dark {255} else {56}, ink) as u32,
            dark,
        }
    }

    pub fn button_ripple_color(self) -> i32 {
        (self.ink & 0xffffff | 0x1f000000) as i32
    }

    /// Resolve public system color resources against this view's window configuration.
    pub fn resolve(env: &mut Env, view: &JObject, dark: bool) -> Result<Self> {
        env.with_local_frame(8, |env| {
            let mut theme = Self::new(dark);
            let sdk = env.get_static_field(jni_str!("android/os/Build$VERSION"), jni_str!("SDK_INT"), jni_sig!("I"))?.i()?;
            if sdk < 31 { return Ok(theme); }
            let context = env.call_method(view, jni_str!("getContext"), jni_sig!("()Landroid/content/Context;"), &[])?.l()?;
            let colors = env.find_class(jni_str!("android/R$color"))?;
            let mut color = |field: &jni::strings::JNIStr| -> Result<u32> {
                let id = env.get_static_field(&colors, field, jni_sig!("I"))?.i()?;
                Ok(env.call_method(&context, jni_str!("getColor"), jni_sig!("(I)I"), &[id.into()])?.i()? as u32)
            };
            let roles = match (sdk >= 34, dark) {
                (true, true) => [jni_str!("system_primary_dark"), jni_str!("system_on_primary_dark"), jni_str!("system_on_surface_dark"), jni_str!("system_on_surface_variant_dark"), jni_str!("system_outline_dark")],
                (true, false) => [jni_str!("system_primary_light"), jni_str!("system_on_primary_light"), jni_str!("system_on_surface_light"), jni_str!("system_on_surface_variant_light"), jni_str!("system_outline_light")],
                (false, true) => [jni_str!("system_accent1_200"), jni_str!("system_accent1_800"), jni_str!("system_neutral2_100"), jni_str!("system_neutral2_200"), jni_str!("system_neutral2_400")],
                (false, false) => [jni_str!("system_accent1_600"), jni_str!("system_accent1_0"), jni_str!("system_neutral2_900"), jni_str!("system_neutral2_700"), jni_str!("system_neutral2_500")],
            };
            theme.accent = color(roles[0])?;
            theme.on_accent = color(roles[1])?;
            theme.ink = color(roles[2])?;
            theme.muted = color(roles[3])?;
            theme.outline = color(roles[4])?;
            if !dark { theme.edge = (theme.ink & 0xffffff) | 0x24000000; }
            theme.dialog_ink = surface::stui_v1_reader_page_ink(theme.page, theme.grain_alpha(Material::Dialog) as u8, theme.ink) as u32;
            Ok(theme)
        })
    }

    fn grain_alpha(self, material: Material) -> i32 {
        match (self.dark, material) {
            (true, Material::Group) => 128,
            (false, Material::Group) => 51,
            (true, _) => 255,
            (false, _) => 56,
        }
    }
}

/// Return a local reference for this mount. Only attached material drawables
/// need a strong owner; a recording service can outlive all renderer windows.
fn grain_bitmap<'local>(env: &mut Env<'local>) -> Result<JObject<'local>> {
    let cache = jni_str!("app/smallthingz/reverb/ReverbMaterialBinding");
    let cached = env.call_static_method(cache, jni_str!("cachedGrain"),
        jni_sig!("()Landroid/graphics/Bitmap;"), &[])?.l()?;
    if !cached.is_null() { return Ok(cached); }

    let side = surface::TILE_SIDE as i32;
    let rows = surface::STRIP_ROWS as i32;
    let config = env.get_static_field(jni_str!("android/graphics/Bitmap$Config"),
        jni_str!("ARGB_8888"), jni_sig!("Landroid/graphics/Bitmap$Config;"))?.l()?;
    let bitmap = env.call_static_method(jni_str!("android/graphics/Bitmap"), jni_str!("createBitmap"),
        jni_sig!("(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;"),
        &[side.into(), side.into(), (&config).into()])?.l()?;
    env.call_method(&bitmap, jni_str!("setDensity"), jni_sig!("(I)V"), &[0.into()])?;

    let mut grain = vec![0; surface::TILE_SIDE * surface::STRIP_ROWS];
    let pixels = env.new_int_array(grain.len())?;
    let mut state = surface::GRAIN_SEED;
    for y in (0..side).step_by(surface::STRIP_ROWS) {
        state = surface::fill_grain(&mut grain, state);
        // Android's signed IntArray carries the same ARGB bits as the native u32 strip.
        env.set_int_array_region(&pixels, 0, bytemuck::cast_slice(&grain))?;
        env.call_method(&bitmap, jni_str!("setPixels"), jni_sig!("([IIIIIII)V"),
            &[JValue::Object(pixels.as_ref()), 0.into(), side.into(), 0.into(), y.into(),
              side.into(), (side - y).min(rows).into()])?;
    }
    env.call_static_method(cache, jni_str!("publishGrain"), jni_sig!("(Landroid/graphics/Bitmap;)V"),
        &[(&bitmap).into()])?;
    Ok(bitmap)
}

pub fn release_background(env: &mut Env, view: &JObject) -> Result<()> {
    env.call_static_method(jni_str!("app/smallthingz/reverb/ReverbMaterialBinding"), jni_str!("release"),
        jni_sig!("(Landroid/view/View;)V"), &[JValue::Object(view)])?;
    Ok(())
}

impl Material {
    fn grain_phase(self) -> (i32, i32) {
        if self == Self::Status {
            // Prior main NoiseDrawable.SEED_TOP_BAR selects a phase of the common tile.
            let side = surface::TILE_SIDE as i32;
            ((0x5a17 * 37) % side, (0x5a17 * 61) % side)
        } else { (0, 0) }
    }

    fn geometry(self, theme: ReverbTheme) -> (u32, f32) {
        match self {
            Self::Page | Self::Status => (theme.page, 0.0),
            Self::Group => (theme.group, GROUP_RADIUS),
            Self::Dialog => (theme.page, DIALOG_RADIUS),
        }
    }

    fn key(self, theme: ReverbTheme) -> i32 {
        ((self as i32) << 8) | theme.grain_alpha(self)
    }
}

fn material_drawable<'j>(env: &mut Env<'j>, theme: ReverbTheme, material: Material,
    density: f32) -> Result<JObject<'j>> {
    let cache = jni_str!("app/smallthingz/reverb/ReverbMaterialBinding");
    let (fill, radius) = material.geometry(theme);
    let base = env.new_object(jni_str!("android/graphics/drawable/GradientDrawable"), jni_sig!("()V"), &[])?;
    env.call_method(&base, jni_str!("setColor"), jni_sig!("(I)V"), &[(fill as i32).into()])?;
    env.call_method(&base, jni_str!("setCornerRadius"), jni_sig!("(F)V"), &[(density * radius).into()])?;
    let bitmap = grain_bitmap(env)?;
    let (x, y) = material.grain_phase();
    let grain = env.call_static_method(cache, jni_str!("grainLayer"),
        jni_sig!("(Landroid/graphics/Bitmap;III)Landroid/graphics/drawable/Drawable;"),
        &[(&bitmap).into(), theme.grain_alpha(material).into(), x.into(), y.into()])?.l()?;
    let grouped = material == Material::Group;
    let layers = env.new_object_array(if grouped {3} else {2}, jni_str!("android/graphics/drawable/Drawable"), JObject::null())?;
    env.set_object_array_element(&layers, 0, &base)?;
    env.set_object_array_element(&layers, 1, &grain)?;
    if grouped {
        let border = env.new_object(jni_str!("android/graphics/drawable/GradientDrawable"), jni_sig!("()V"), &[])?;
        env.call_method(&border, jni_str!("setColor"), jni_sig!("(I)V"), &[0.into()])?;
        env.call_method(&border, jni_str!("setCornerRadius"), jni_sig!("(F)V"), &[(density * radius).into()])?;
        env.call_method(&border, jni_str!("setStroke"), jni_sig!("(II)V"),
            &[((density.round() as i32).max(1)).into(), (theme.edge as i32).into()])?;
        env.set_object_array_element(&layers, 2, border)?;
    }
    env.new_object(cache, jni_sig!("([Landroid/graphics/drawable/Drawable;IIIF)V"),
        &[JValue::Object(layers.as_ref()), (fill as i32).into(), (theme.edge as i32).into(),
          material.key(theme).into(), density.into()])
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbMaterialBinding_nativeWindowEdge<'j>(
    mut incoming: jni::EnvUnowned<'j>, _: jni::objects::JClass<'j>, view: JObject<'j>,
    dark: bool, status: bool, density: f32,
) -> JObject<'j> {
    incoming.with_env(|env| -> Result<JObject<'j>> {
        let theme = ReverbTheme::resolve(env, &view, status || dark)?;
        let material = if status { Material::Status } else { Material::Page };
        material_drawable(env, theme, material, density)
    }).resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

pub fn background(env: &mut Env, view: &JObject, theme: ReverbTheme, material: Material, density: f32) -> Result<()> {
    env.with_local_frame(16, |env| {
        let (fill, radius) = material.geometry(theme);
        let key = [JValue::Object(view), (fill as i32).into(), (theme.edge as i32).into(),
            material.key(theme).into(), density.into()];
        if env.call_static_method(jni_str!("app/smallthingz/reverb/ReverbMaterialBinding"), jni_str!("matches"),
            jni_sig!("(Landroid/view/View;IIIF)Z"), &key)?.z()? {
            return Ok(());
        }
        let drawable = material_drawable(env, theme, material, density)?;
        env.call_method(view, jni_str!("setClipToOutline"), jni_sig!("(Z)V"), &[(radius > 0.0).into()])?;
        env.call_method(view, jni_str!("setBackground"), jni_sig!("(Landroid/graphics/drawable/Drawable;)V"), &[(&drawable).into()])?;
        Ok(())
    })
}

/// Opaque sRGB compositing for disabled switch roles on the page surface.
fn composite(ink: u32, page: u32, alpha: u32) -> u32 {
    let channel = |shift: u32| {
        let fg = (ink >> shift) & 255;
        let bg = (page >> shift) & 255;
        ((fg * alpha + bg * (255 - alpha) + 127) / 255) << shift
    };
    0xff000000 | channel(16) | channel(8) | channel(0)
}

fn switch_colors(theme: ReverbTheme, checked: bool, enabled: bool) -> (u32, u32, u32) {
    let (track_fill, thumb_fill) = match (enabled, checked) {
        (true, true) => (theme.accent, theme.on_accent),
        (true, false) => (theme.group, theme.outline),
        (false, true) => (composite(theme.ink, theme.page, 31), theme.page),
        (false, false) => (composite(theme.group, theme.page, 31), composite(theme.ink, theme.page, 97)),
    };
    let outline = if checked { 0 } else if theme.dark { theme.edge } else if enabled {
        theme.outline
    } else { composite(theme.ink, theme.page, 31) };
    (track_fill, thumb_fill, outline)
}

fn switch_drawable(env: &mut Env, view: &JObject, theme: ReverbTheme, density: f32, checked: bool, enabled: bool) -> Result<()> {
    let (track_fill, thumb_fill, outline) = switch_colors(theme, checked, enabled);
    let tile = grain_bitmap(env)?;
    env.call_static_method(jni_str!("app/smallthingz/reverb/ReverbSwitchMark"), jni_str!("bind"),
        jni_sig!("(Landroid/widget/CheckedTextView;FZZIIIILandroid/graphics/Bitmap;I)V"),
        &[JValue::Object(view), density.into(), checked.into(), enabled.into(), (track_fill as i32).into(),
          (thumb_fill as i32).into(), (outline as i32).into(), (theme.ink as i32).into(),
          (&tile).into(), theme.grain_alpha(Material::Group).into()])?;
    Ok(())
}

/// Sample native-ui's 160 ms Oklab transition using framework-scaled play time.
/// No native handles or JNI references survive the call.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_ReverbSwitchMark_sampleColor(
    _: jni::EnvUnowned, _: jni::objects::JClass, from: i32, to: i32, time_ns: i64,
) -> i32 {
    use native_ui::{Color, color_transition::ViewColorTransition};
    let mut color = ViewColorTransition::new([Color(from as u32)]);
    color.retarget([Color(to as u32)], 0, 1., true);
    color.frame(time_ns, 1., true);
    color.displayed()[0].0 as i32
}

/// Use the same nonlinear font curves on every supported Android version.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_nativeui_ReverbAndroidTypography_convert(
    _: jni::EnvUnowned<'_>, _: jni::objects::JClass<'_>, value: f32, density: f32,
    font_scale: f32, inverse: bool,
) -> f32 {
    use native_ui::units::{Density, FontScaleFactory, Sp};
    thread_local! {
        static SCALES: std::cell::RefCell<FontScaleFactory> = Default::default();
    }
    SCALES.with_borrow_mut(|factory| {
        let scale = factory.for_scale(font_scale);
        let density = Density::new(density);
        if inverse { scale.px_to_sp(value, density).value() }
        else { scale.sp_to_px(Sp::new(value), density) }
    })
}

pub fn style_control(env: &mut Env, view: &JObject, theme: ReverbTheme, kind: &str,
    checked: bool, enabled: bool, density: f32, dialog: bool) -> Result<()> {
    env.with_local_frame(12, |env| {
        env.call_method(view, jni_str!("setAccessibilityHeading"), jni_sig!("(Z)V"),
            &[matches!(kind, "heading" | "title" | "library-trim-heading").into()])?;
        if !env.is_instance_of(view, jni_str!("android/widget/TextView"))? { return Ok(()); }
        let ink = if !enabled || kind == "library-trim-interval" { theme.muted } else if dialog { theme.dialog_ink } else { theme.ink };
        env.call_method(view, jni_str!("setTextColor"), jni_sig!("(I)V"), &[(ink as i32).into()])?;
        // Android mounts a stock Button. Keep the full caption, including hard breaks,
        // on that same accessible action and wrap within its scene bounds.
        if env.is_instance_of(view, jni_str!("android/widget/Button"))? {
            env.call_method(view, jni_str!("setSingleLine"), jni_sig!("(Z)V"), &[false.into()])?;
        }
        let text_kind = env.new_string(kind)?;
        env.call_static_method(jni_str!("app/smallthingz/reverb/nativeui/ReverbAndroidTypography"),
            jni_str!("bind"), jni_sig!("(Landroid/widget/TextView;Ljava/lang/String;)V"),
            &[JValue::Object(view), JValue::Object(text_kind.as_ref())])?;
        if kind == "button" {
            // The group's drawable owns the fill. Keep focus and press feedback on each row.
            let tint = env.call_static_method(jni_str!("android/content/res/ColorStateList"), jni_str!("valueOf"),
                jni_sig!("(I)Landroid/content/res/ColorStateList;"), &[theme.button_ripple_color().into()])?.l()?;
            let mask = env.new_object(jni_str!("android/graphics/drawable/ColorDrawable"), jni_sig!("(I)V"), &[(-1).into()])?;
            let ripple = env.new_object(jni_str!("android/graphics/drawable/RippleDrawable"),
                jni_sig!("(Landroid/content/res/ColorStateList;Landroid/graphics/drawable/Drawable;Landroid/graphics/drawable/Drawable;)V"),
                &[(&tint).into(), JValue::Object(&JObject::null()), (&mask).into()])?;
            env.call_method(view, jni_str!("setBackgroundTintList"), jni_sig!("(Landroid/content/res/ColorStateList;)V"),
                &[JValue::Object(&JObject::null())])?;
            env.call_method(view, jni_str!("setBackground"), jni_sig!("(Landroid/graphics/drawable/Drawable;)V"), &[(&ripple).into()])?;
            env.call_method(view, jni_str!("setAllCaps"), jni_sig!("(Z)V"), &[false.into()])?;
        }
        if kind == "toggle" && env.is_instance_of(view, jni_str!("android/widget/CheckedTextView"))? {
            switch_drawable(env, view, theme, density, checked, enabled)?;
        }
        Ok(())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn toggle_mark_paints_follow_bound_state_and_window_palette() {
        for (dark, disabled_track, disabled_group, disabled_thumb) in [
            (false, 0xffdcdbdc, 0xfff7f7f7, 0xffa3a3a5),
            (true, 0xff1c1b1c, 0xff020202, 0xff575559),
        ] {
            let theme = ReverbTheme::new(dark);
            let edge = |light| if dark { theme.edge } else { light };
            assert_eq!(switch_colors(theme, true, true), (theme.accent, theme.on_accent, 0));
            assert_eq!(switch_colors(theme, false, true), (theme.group, theme.outline, edge(theme.outline)));
            assert_eq!(switch_colors(theme, true, false), (disabled_track, theme.page, 0));
            assert_eq!(switch_colors(theme, false, false), (disabled_group, disabled_thumb, edge(disabled_track)));
        }
    }

    #[test]
    fn sheets_use_backdrop_contrast_even_at_grain_extremes() {
        for (dark, background, group, alpha) in [(false, 0xfff6f6f6, 0xfffcfcfc, 56), (true, 0xff000000, 0xff0e0e0e, 255)] {
            let theme = ReverbTheme::new(dark);
            assert_eq!((theme.page, theme.group), (background, group));
            assert_eq!(theme.grain_alpha(Material::Dialog), alpha);
            assert_eq!(theme.dialog_ink, if dark {0xffe6e0e9} else {0xff1d1b20});
            assert_ne!(theme.grain_alpha(Material::Group), alpha);
        }
    }
}
