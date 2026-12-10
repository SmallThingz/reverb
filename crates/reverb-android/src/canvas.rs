use crate::{bridge::{Error, Result}, localized_resources::Resources, platform::Platform};
use jni::{JNIEnv, objects::{AutoLocal, GlobalRef, JObject}};
use reverb_ui::{Align, AudioBlobUniforms, Canvas, Color, FontFamily, Paint, PathVerb, Point, RadialMask, Rect, ResourceArg, TextMetrics, TextStyle, Weight, AUDIO_BLOB_SHADER};
use std::sync::{Arc, Mutex};

/// Context-free native renderer resources retained by exactly one Window.
/// Cache locks protect publication only; JNI/draw operations must use pinned refs
/// after releasing the lock. No View, Activity or Context is retained here.
#[derive(Default)]
pub(crate) struct BlobResources {
    cache: Mutex<BlobCache>,
}
#[derive(Default)]
struct BlobCache {
    shader: BlobShaderState,
    darkening: Option<(i32, GlobalRef)>,
    lightening: Option<(i32, GlobalRef)>,
}
#[derive(Default)]
enum BlobShaderState {
    #[default]
    Uninitialized,
    Constructing,
    Ready { shader: GlobalRef, paint: GlobalRef },
    Fallback,
}

/// A failed or unwound setup does not strand the cache in Constructing. This
/// guard changes Rust state only, never calls JNI or changes a published owner.
struct BlobConstruction<'a>(&'a BlobResources);
impl Drop for BlobConstruction<'_> {
    fn drop(&mut self) {
        let mut cache = self.0.cache.lock().unwrap_or_else(|error| error.into_inner());
        if matches!(&cache.shader, BlobShaderState::Constructing) {
            cache.shader = BlobShaderState::Uninitialized;
        }
    }
}
impl BlobResources {
    fn runtime(&self, env: &mut JNIEnv<'_>) -> Result<Option<(GlobalRef, GlobalRef)>> {
        crate::bridge::normalize_pending(env, Ok(()))?;
        {
            let mut cache = self.cache.lock().map_err(|_| Error::Unavailable("blob cache poisoned".into()))?;
            match &cache.shader {
                BlobShaderState::Ready { shader, paint } => return Ok(Some((shader.clone(), paint.clone()))),
                BlobShaderState::Fallback => return Ok(None),
                BlobShaderState::Constructing => return Err(Error::Unavailable("blob construction already admitted".into())),
                BlobShaderState::Uninitialized => cache.shader = BlobShaderState::Constructing,
            }
        }
        let _construction = BlobConstruction(self);
        let result = (|| -> Result<Option<(GlobalRef, GlobalRef)>> {
            let source = env.new_string(AUDIO_BLOB_SHADER)?;
            crate::bridge::normalize_pending(env, Ok(()))?;
            if source.is_null() { return Err(Error::Unavailable("cannot allocate blob shader source".into())); }
            // Native ShaderRenderer construction is the sole fallback boundary.
            // A real Java construction failure is cleared before selecting CPU;
            // a JNI dispatch defect is an error, never a successful fallback.
            let shader = match env.new_object("android/graphics/RuntimeShader", "(Ljava/lang/String;)V", &[(&source).into()]) {
                Ok(shader) => shader,
                Err(jni::errors::Error::JavaException) => {
                    if crate::bridge::take_exception(env)?.is_some() { return Ok(None); }
                    return Err(jni::errors::Error::JavaException.into());
                }
                Err(error) => return Err(error.into()),
            };
            crate::bridge::normalize_pending(env, Ok(()))?;
            if shader.is_null() { return Err(Error::Unavailable("blob shader constructor returned null".into())); }
            let paint = env.new_object("android/graphics/Paint", "(I)V", &[1.into()])?;
            env.call_method(&paint, "setShader", "(Landroid/graphics/Shader;)Landroid/graphics/Shader;", &[(&shader).into()])?;
            // Retaining owners is outside the constructor-fallback boundary.
            Ok(Some((crate::bridge::global(env, &shader)?, crate::bridge::global(env, &paint)?)))
        })();
        let result = crate::bridge::normalize_pending(env, result);
        if let Ok(ready) = &result {
            let mut cache = self.cache.lock().map_err(|_| Error::Unavailable("blob cache poisoned".into()))?;
            cache.shader = match ready {
                Some((shader, paint)) => BlobShaderState::Ready { shader: shader.clone(), paint: paint.clone() },
                None => BlobShaderState::Fallback,
            };
        }
        result
    }

    fn correction(&self, env: &mut JNIEnv<'_>, correction: i32) -> Result<Option<GlobalRef>> {
        if !(-255..=255).contains(&correction) { return Err(Error::Invalid("invalid blob material correction".into())); }
        if correction == 0 { return Ok(None); }
        {
            let cache = self.cache.lock().map_err(|_| Error::Unavailable("blob cache poisoned".into()))?;
            let cached = if correction < 0 { &cache.darkening } else { &cache.lightening };
            if let Some((value, filter)) = cached {
                if *value == correction { return Ok(Some(filter.clone())); }
            }
        }
        let (multiply, add) = if correction < 0 {
            (0x00ffffff + correction * 0x010101, 0)
        } else {
            let amount = correction * 0x010101;
            (0x00ffffff - amount, amount)
        };
        let filter = env.new_object("android/graphics/LightingColorFilter", "(II)V", &[multiply.into(), add.into()])?;
        let filter = crate::bridge::global(env, &filter)?;
        let retired = {
            let mut cache = self.cache.lock().map_err(|_| Error::Unavailable("blob cache poisoned".into()))?;
            let cached = if correction < 0 { &mut cache.darkening } else { &mut cache.lightening };
            cached.replace((correction, filter.clone()))
        };
        // Last-filter release can invoke JNI: never drop it under the cache lock.
        drop(retired);
        Ok(Some(filter))
    }
}

// Pinned conversion from native-ui/.../unit/fontscaling/FontScaleConverterFactory.kt
// and FontScaleConverterTable.kt, Copyright 2023 The Android Open Source Project.
// Licensed under the Apache License, Version 2.0 (http://www.apache.org/licenses/LICENSE-2.0).
// Distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.
// Keep these shared-baseline curves on every SDK, not the device's evolving curves.
pub(crate) fn font_sp_to_dp(sp: f32, scale: f32) -> f32 {
    const SIZES: [f32; 10] = [0., 8., 10., 12., 14., 18., 20., 24., 30., 100.];
    const KEYS: [u32; 6] = [100, 115, 130, 150, 180, 200];
    const ROWS: [[f32; 10]; 6] = [
        SIZES,
        [0., 9.2, 11.5, 13.8, 16.4, 19.8, 21.8, 25.2, 30., 100.],
        [0., 10.4, 13., 15.6, 18.8, 21.6, 23.6, 26.4, 30., 100.],
        [0., 12., 15., 18., 22., 24., 26., 28., 30., 100.],
        [0., 14.4, 18., 21.6, 24.4, 27.6, 30.8, 32.8, 34.8, 100.],
        [0., 16., 20., 24., 26., 30., 34., 36., 38., 100.],
    ];
    if scale < 1.03 { return sp * scale; }
    let (lower, upper, mix) = match KEYS.binary_search(&((scale * 100.) as u32)) {
        Ok(index) => (index, index, 0.),
        Err(upper) if upper == KEYS.len() => return sp * scale,
        Err(upper) => {
            let lower = upper - 1; // scale >= 1.03, so the identity row is always below.
            let start = KEYS[lower] as f32 / 100.;
            let end = KEYS[upper] as f32 / 100.;
            (lower, upper, ((scale - start) / (end - start)).clamp(0., 1.))
        }
    };
    let target = |index: usize| ROWS[lower][index] + (ROWS[upper][index] - ROWS[lower][index]) * mix;
    let Some(high) = SIZES.iter().position(|value| sp <= *value) else { return sp; };
    if high == 0 || sp == SIZES[high] { return target(high); }
    let low = high - 1;
    let amount = (sp - SIZES[low]) / (SIZES[high] - SIZES[low]);
    target(low) + (target(high) - target(low)) * amount
}

/// Uses the real Android Canvas/text shaping pipeline. The Rust scene supplies every
/// paint and interaction; no foreign-language UI implementation is embedded.
pub struct AndroidCanvas<'e, 'j, 'c> {
    env: &'e mut JNIEnv<'j>,
    canvas: JObject<'c>,
    platform: &'e Platform,
    context: AutoLocal<'j, JObject<'j>>,
    density: f32,
    error: Option<Error>,
    saved_count: Option<i32>,
    blob_resources: Option<Arc<BlobResources>>,
    material_filter: Option<GlobalRef>,
    material_stack: Vec<Option<GlobalRef>>,
}
impl<'e, 'j, 'c> AndroidCanvas<'e, 'j, 'c> {
    pub fn new(env: &'e mut JNIEnv<'j>, canvas: JObject<'c>, platform: &'e Platform, density: f32, scaled_density: f32) -> Result<Self> {
        Self::new_with_context(env, canvas, platform, platform.context.as_obj(), density, scaled_density)
    }
    /// A render-scoped local reference, never an Activity retained across frames.
    pub fn new_with_context(env: &'e mut JNIEnv<'j>, canvas: JObject<'c>, platform: &'e Platform,
        context: &JObject<'_>, density: f32, scaled_density: f32) -> Result<Self> {
        if density <= 0. || !density.is_finite() || scaled_density <= 0. || !scaled_density.is_finite() {
            return Err(Error::Invalid("invalid display density".into()));
        }
        if context.is_null() { return Err(Error::Invalid("missing view context".into())); }
        let context = env.new_local_ref(context)?;
        let context = env.auto_local(context);
        crate::bridge::normalize_pending(env, Ok(()))?;
        if context.is_null() { return Err(Error::Unavailable("cannot retain render context".into())); }
        let saved_count = env.call_method(&canvas, "save", "()I", &[])?.i()?;
        let scaled = env.call_method(&canvas, "scale", "(FF)V", &[density.into(), density.into()]).map(|_| ()).map_err(Error::from);
        if scaled.is_err() { Self::restore_saved(env, &canvas, saved_count, scaled)?; }
        Ok(Self { env, canvas, platform, context, density, error: None, saved_count: Some(saved_count),
            blob_resources: None, material_filter: None, material_stack: Vec::new() })
    }
    pub(crate) fn set_blob_resources(&mut self, resources: Arc<BlobResources>) {
        self.blob_resources = Some(resources);
    }
    fn save_scope(&mut self, layer: Option<(Rect, u8)>) {
        if self.error.is_some() { return; }
        if let Err(error) = self.material_stack.try_reserve(1) {
            self.error = Some(Error::Unavailable(format!("material save scope: {error}")));
            return;
        }
        self.run(|env, canvas| {
            if let Some((rect, opacity)) = layer {
                if ![rect.left, rect.top, rect.right, rect.bottom].iter().all(|value| value.is_finite())
                    || rect.right < rect.left || rect.bottom < rect.top {
                    return Err(Error::Invalid("invalid layer bounds".into()));
                }
                env.call_method(canvas, "saveLayerAlpha", "(FFFFI)I",
                    &[rect.left.into(), rect.top.into(), rect.right.into(), rect.bottom.into(), i32::from(opacity).into()])?.i()?;
            } else {
                env.call_method(canvas, "save", "()I", &[])?.i()?;
            }
            Ok(())
        });
        if self.error.is_none() { self.material_stack.push(self.material_filter.clone()); }
    }
    fn run(&mut self, draw: impl FnOnce(&mut JNIEnv<'_>, &JObject<'c>) -> Result<()>) {
        self.run_with_context(|env, canvas, _| draw(env, canvas));
    }
    fn run_with_context(&mut self, draw: impl FnOnce(&mut JNIEnv<'_>, &JObject<'c>, &JObject<'j>) -> Result<()>) {
        if self.error.is_some() { return; }
        let result = crate::bridge::rust_frame(self.env, 64, |env| draw(env, &self.canvas, &self.context));
        let result = crate::bridge::normalize_pending(self.env, result);
        if let Err(error) = result {
            self.error = Some(error);
        }
    }
    pub fn finish(mut self) -> Result<()> {
        let result = self.error.take().map_or(Ok(()), Err);
        if let Some(count) = self.saved_count.take() {
            Self::restore_saved(self.env, &self.canvas, count, result)
        } else { result }
    }
    fn restore_saved(env: &mut JNIEnv<'_>, canvas: &JObject<'_>, count: i32, primary: Result<()>) -> Result<()> {
        let primary = crate::bridge::normalize_pending(env, primary);
        // A failed text/drawable draw may leave additional saves on the stack.
        let cleanup = env.call_method(canvas, "restoreToCount", "(I)V", &[count.into()]).map(|_| ()).map_err(Error::from);
        let cleanup = crate::bridge::normalize_pending(env, cleanup);
        match (primary, cleanup) {
            (Err(primary), Err(cleanup)) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(cleanup) }),
            (Err(error), _) | (_, Err(error)) => Err(error),
            _ => Ok(()),
        }
    }
    fn paint<'a>(env: &mut JNIEnv<'a>, style: Paint) -> Result<JObject<'a>> {
        let paint = env.new_object("android/graphics/Paint", "(I)V", &[3.into()])?;
        let (color, width, kind) = match style { Paint::Fill(c) => (c, 0., "FILL"), Paint::Stroke { color, width } => (color, width, "STROKE") };
        env.call_method(&paint, "setColor", "(I)V", &[(color as i32).into()])?;
        env.call_method(&paint, "setStrokeWidth", "(F)V", &[width.into()])?;
        let kind = env.get_static_field("android/graphics/Paint$Style", kind, "Landroid/graphics/Paint$Style;")?.l()?;
        env.call_method(&paint, "setStyle", "(Landroid/graphics/Paint$Style;)V", &[(&kind).into()])?;
        let round = env.get_static_field("android/graphics/Paint$Cap", "ROUND", "Landroid/graphics/Paint$Cap;")?.l()?;
        env.call_method(&paint, "setStrokeCap", "(Landroid/graphics/Paint$Cap;)V", &[(&round).into()])?;
        let round = env.get_static_field("android/graphics/Paint$Join", "ROUND", "Landroid/graphics/Paint$Join;")?.l()?;
        env.call_method(&paint, "setStrokeJoin", "(Landroid/graphics/Paint$Join;)V", &[(&round).into()])?;
        Ok(paint)
    }
    fn apply_filter(env: &mut JNIEnv<'_>, paint: &JObject<'_>, filter: Option<&GlobalRef>) -> Result<()> {
        let none = JObject::null();
        let filter = filter.map(GlobalRef::as_obj).unwrap_or(&none);
        env.call_method(paint, "setColorFilter", "(Landroid/graphics/ColorFilter;)Landroid/graphics/ColorFilter;", &[filter.into()])?;
        Ok(())
    }
    fn float_uniform(env: &mut JNIEnv<'_>, shader: &JObject<'_>, name: &str, values: &[f32]) -> Result<()> {
        let name = env.new_string(name)?;
        let name = env.auto_local(name);
        crate::bridge::normalize_pending(env, Ok(()))?;
        if name.is_null() { return Err(Error::Unavailable("cannot allocate blob uniform name".into())); }
        match values {
            [x] => { env.call_method(shader, "setFloatUniform", "(Ljava/lang/String;F)V", &[(&*name).into(), (*x).into()])?; }
            [x, y] => { env.call_method(shader, "setFloatUniform", "(Ljava/lang/String;FF)V", &[(&*name).into(), (*x).into(), (*y).into()])?; }
            [x, y, z, w] => { env.call_method(shader, "setFloatUniform", "(Ljava/lang/String;FFFF)V", &[(&*name).into(), (*x).into(), (*y).into(), (*z).into(), (*w).into()])?; }
            _ => return Err(Error::Invalid("invalid blob uniform arity".into())),
        }
        Ok(())
    }
    fn rect<'a>(env: &mut JNIEnv<'a>, rect: Rect) -> Result<JObject<'a>> {
        Ok(env.new_object("android/graphics/RectF", "(FFFF)V", &[rect.left.into(), rect.top.into(), rect.right.into(), rect.bottom.into()])?)
    }
    fn rounded_path<'a>(env: &mut JNIEnv<'a>, rect: Rect, radii: [f32; 4]) -> Result<JObject<'a>> {
        let rect = Self::rect(env, rect)?;
        let path = env.new_object("android/graphics/Path", "()V", &[])?;
        let values = [radii[0], radii[0], radii[1], radii[1], radii[2], radii[2], radii[3], radii[3]];
        let radii = env.new_float_array(8)?;
        env.set_float_array_region(&radii, 0, &values)?;
        let direction = env.get_static_field("android/graphics/Path$Direction", "CW", "Landroid/graphics/Path$Direction;")?.l()?;
        env.call_method(&path, "addRoundRect", "(Landroid/graphics/RectF;[FLandroid/graphics/Path$Direction;)V",
            &[(&rect).into(), (&radii).into(), (&direction).into()])?;
        Ok(path)
    }
    fn path_object<'a>(env: &mut JNIEnv<'a>, values: &[PathVerb]) -> Result<JObject<'a>> {
        let path = env.new_object("android/graphics/Path", "()V", &[])?;
        for verb in values {
            match *verb {
                PathVerb::Move(p) => { env.call_method(&path, "moveTo", "(FF)V", &[p.x.into(), p.y.into()])?; }
                PathVerb::Line(p) => { env.call_method(&path, "lineTo", "(FF)V", &[p.x.into(), p.y.into()])?; }
                PathVerb::Quad(c,p) => { env.call_method(&path, "quadTo", "(FFFF)V", &[c.x.into(), c.y.into(), p.x.into(), p.y.into()])?; }
                PathVerb::Cubic(a,b,p) => { env.call_method(&path, "cubicTo", "(FFFFFF)V", &[a.x.into(), a.y.into(), b.x.into(), b.y.into(), p.x.into(), p.y.into()])?; }
                PathVerb::Close => { env.call_method(&path, "close", "()V", &[])?; }
            }
        }
        Ok(path)
    }
    fn linear_gradient<'a>(env: &mut JNIEnv<'a>, from: Point, to: Point, start: Color, end: Color,
        tile: &JObject<'_>) -> Result<JObject<'a>> {
        if ![from.x, from.y, to.x, to.y].iter().all(|v| v.is_finite()) {
            return Err(Error::Invalid("invalid gradient endpoints".into()));
        }
        Ok(env.new_object("android/graphics/LinearGradient", "(FFFFIILandroid/graphics/Shader$TileMode;)V",
            &[from.x.into(), from.y.into(), to.x.into(), to.y.into(), (start as i32).into(), (end as i32).into(), tile.into()])?)
    }
    fn text_paint<'a>(env: &mut JNIEnv<'a>, context: &JObject<'_>, style: TextStyle, density: f32)
        -> Result<(JObject<'a>, Option<f32>)> {
        if !style.sp.is_finite() || style.sp <= 0. || !style.line_height.is_finite() {
            return Err(Error::Invalid("invalid text style geometry".into()));
        }
        let resources = env.call_method(context, "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
        let configuration = env.call_method(&resources, "getConfiguration", "()Landroid/content/res/Configuration;", &[])?.l()?;
        let font_scale = env.get_field(&configuration, "fontScale", "F")?.f()?;
        if !font_scale.is_finite() || font_scale <= 0. { return Err(Error::Invalid("invalid configured font scale".into())); }
        let sp = |value: f32| -> Result<f32> {
            let pixels = font_sp_to_dp(value, font_scale) * density;
            if !pixels.is_finite() || pixels <= 0. { return Err(Error::Invalid("invalid scaled text dimension".into())); }
            Ok(pixels)
        };
        let text_size = sp(style.sp)?;
        let line_height = if style.line_height > 0. { Some(sp(style.line_height)?) } else { None };
        let paint = env.new_object("android/text/TextPaint", "(I)V", &[3.into()])?;
        let locales = env.call_method(configuration, "getLocales", "()Landroid/os/LocaleList;", &[])?.l()?;
        env.call_method(&paint, "setTextLocales", "(Landroid/os/LocaleList;)V", &[(&locales).into()])?;
        env.call_method(&paint, "setColor", "(I)V", &[(style.color as i32).into()])?;
        env.call_method(&paint, "setTextSize", "(F)V", &[text_size.into()])?;
        let family = env.new_string(match style.family { FontFamily::Default => "sans-serif", FontFamily::Monospace => "monospace" })?;
        let base = env.call_static_method("android/graphics/Typeface", "create", "(Ljava/lang/String;I)Landroid/graphics/Typeface;", &[(&family).into(), 0.into()])?.l()?;
        let weight = match style.weight { Weight::Regular => 400, Weight::Medium => 500, Weight::Semibold => 600, Weight::Bold => 700 };
        let face = env.call_static_method("android/graphics/Typeface", "create", "(Landroid/graphics/Typeface;IZ)Landroid/graphics/Typeface;", &[(&base).into(), weight.into(), false.into()])?.l()?;
        env.call_method(&paint, "setTypeface", "(Landroid/graphics/Typeface;)Landroid/graphics/Typeface;", &[(&face).into()])?;
        Ok((paint, line_height))
    }
    fn text_layout<'a>(env: &mut JNIEnv<'a>, context: &JObject<'_>, text: &str, width: f32, style: TextStyle, density: f32) -> Result<JObject<'a>> {
        if !width.is_finite() || width < 0. { return Err(Error::Invalid("invalid text width".into())); }
        let width = (width * density).ceil().max(1.);
        if !width.is_finite() || width as f64 > i32::MAX as f64 {
            return Err(Error::Invalid("invalid text layout geometry".into()));
        }
        let (paint, line_height) = Self::text_paint(env, context, style, density)?;
        let count = i32::try_from(text.encode_utf16().count()).map_err(|_| Error::Invalid("text too long".into()))?;
        let text_object = env.new_string(text)?;
        let layout = env.call_static_method("android/text/StaticLayout$Builder", "obtain",
            "(Ljava/lang/CharSequence;IILandroid/text/TextPaint;I)Landroid/text/StaticLayout$Builder;",
            &[(&text_object).into(), 0.into(), count.into(), (&paint).into(), (width.ceil().max(1.) as i32).into()])?.l()?;
        let alignment = match style.align { Align::Start => "ALIGN_NORMAL", Align::Center => "ALIGN_CENTER", Align::End => "ALIGN_OPPOSITE" };
        let alignment = env.get_static_field("android/text/Layout$Alignment", alignment, "Landroid/text/Layout$Alignment;")?.l()?;
        env.call_method(&layout, "setAlignment", "(Landroid/text/Layout$Alignment;)Landroid/text/StaticLayout$Builder;", &[(&alignment).into()])?;
        let direction = env.get_static_field("android/text/TextDirectionHeuristics", if style.rtl { "RTL" } else { "LTR" }, "Landroid/text/TextDirectionHeuristic;")?.l()?;
        env.call_method(&layout, "setTextDirection", "(Landroid/text/TextDirectionHeuristic;)Landroid/text/StaticLayout$Builder;", &[(&direction).into()])?;
        env.call_method(&layout, "setIncludePad", "(Z)Landroid/text/StaticLayout$Builder;", &[false.into()])?;
        if style.max_lines > 0 {
            env.call_method(&layout, "setMaxLines", "(I)Landroid/text/StaticLayout$Builder;", &[(style.max_lines as i32).into()])?;
            let truncate = env.get_static_field("android/text/TextUtils$TruncateAt", "END", "Landroid/text/TextUtils$TruncateAt;")?.l()?;
            env.call_method(&layout, "setEllipsize", "(Landroid/text/TextUtils$TruncateAt;)Landroid/text/StaticLayout$Builder;", &[(&truncate).into()])?;
        }
        if let Some(line_height) = line_height {
            let metrics = env.call_method(&paint, "getFontMetrics", "()Landroid/graphics/Paint$FontMetrics;", &[])?.l()?;
            let ascent = env.get_field(&metrics, "ascent", "F")?.f()?;
            let descent = env.get_field(&metrics, "descent", "F")?.f()?;
            let spacing = line_height - (descent - ascent);
            env.call_method(&layout, "setLineSpacing", "(FF)Landroid/text/StaticLayout$Builder;", &[spacing.into(), 1f32.into()])?;
        }
        Ok(env.call_method(layout, "build", "()Landroid/text/StaticLayout;", &[])?.l()?)
    }
}
impl Drop for AndroidCanvas<'_, '_, '_> {
    fn drop(&mut self) {
        if let Some(count) = self.saved_count.take() {
            let result = self.error.take().map_or(Ok(()), Err);
            if let Err(error) = Self::restore_saved(self.env, &self.canvas, count, result) {
                crate::report_unexpected(&format!("canvas cleanup: {error}"));
            }
        }
    }
}
impl Canvas for AndroidCanvas<'_, '_, '_> {
    fn save(&mut self) { self.save_scope(None); }
    fn save_layer_alpha(&mut self, rect: Rect, opacity: u8) { self.save_scope(Some((rect, opacity))); }
    fn restore(&mut self) {
        let base = self.saved_count;
        let has_scope = !self.material_stack.is_empty();
        self.run(|env, canvas| {
            let count = env.call_method(canvas, "getSaveCount", "()I", &[])?.i()?;
            if !has_scope || base.is_none_or(|base| count <= base.saturating_add(1)) {
                return Err(Error::Invalid("unbalanced scene canvas restore".into()));
            }
            env.call_method(canvas, "restore", "()V", &[])?;
            Ok(())
        });
        if self.error.is_none() {
            if let Some(filter) = self.material_stack.pop() { self.material_filter = filter; }
        }
    }
    fn clip_rect(&mut self, r: Rect) { self.run(|env, canvas| { env.call_method(canvas, "clipRect", "(FFFF)Z", &[r.left.into(), r.top.into(), r.right.into(), r.bottom.into()])?; Ok(()) }); }
    fn clip_round_rect(&mut self, rect: Rect, radii: [f32; 4]) {
        self.run(|env, canvas| {
            let path = Self::rounded_path(env, rect, radii)?;
            // Intersect the current clip; the caller's save/restore owns its lifetime.
            // false means an empty resulting clip, not a failed operation.
            env.call_method(canvas, "clipPath", "(Landroid/graphics/Path;)Z", &[(&path).into()])?;
            Ok(())
        });
    }
    fn rotate_y(&mut self, p: Point, degrees: f32, scale: f32) {
        if degrees == 0. && scale == 1. { return; }
        self.run(move |env, canvas| {
            if ![p.x, p.y, degrees, scale].iter().all(|v| v.is_finite()) || scale <= 0. {
                return Err(Error::Invalid("invalid depth transform".into()));
            }
            let camera = env.new_object("android/graphics/Camera", "()V", &[])?;
            let matrix = env.new_object("android/graphics/Matrix", "()V", &[])?;
            env.call_method(&camera, "setLocation", "(FFF)V", &[0f32.into(), 0f32.into(), (-24f32).into()])?;
            env.call_method(&camera, "rotateY", "(F)V", &[degrees.into()])?;
            env.call_method(&camera, "getMatrix", "(Landroid/graphics/Matrix;)V", &[(&matrix).into()])?;
            env.call_method(&matrix, "preTranslate", "(FF)Z", &[(-p.x).into(), (-p.y).into()])?;
            env.call_method(&matrix, "postScale", "(FF)Z", &[1f32.into(), scale.into()])?;
            env.call_method(&matrix, "postTranslate", "(FF)Z", &[p.x.into(), p.y.into()])?;
            env.call_method(canvas, "concat", "(Landroid/graphics/Matrix;)V", &[(&matrix).into()])?;
            Ok(())
        });
    }
    fn scale(&mut self, pivot: Point, x: f32, y: f32) {
        self.run(|env, canvas| {
            if ![pivot.x, pivot.y, x, y].iter().all(|value| value.is_finite()) {
                return Err(Error::Invalid("invalid canvas scale".into()));
            }
            // The canvas already maps scene dp to pixels. The caller owns the
            // save scope; zero factors retain Android's collapsed-transform semantics.
            env.call_method(canvas, "scale", "(FFFF)V", &[x.into(), y.into(), pivot.x.into(), pivot.y.into()])?;
            Ok(())
        });
    }
    fn runtime_blob(&mut self, rect: Rect, uniforms: &AudioBlobUniforms) -> bool {
        // An existing frame error is not authority to paint a successful fallback.
        if self.error.is_some() { return true; }
        if self.platform.sdk < 33 { return false; }
        let resources = self.blob_resources.clone();
        let mut selected = true;
        self.run(|env, canvas| {
            let resources = resources.as_ref().ok_or_else(|| Error::Invalid("Window blob resources not attached".into()))?;
            let width = rect.width();
            let height = rect.height();
            if ![rect.left, rect.top, rect.right, rect.bottom, width, height, uniforms.time_seconds,
                uniforms.activity, uniforms.energy, uniforms.life, uniforms.presence, uniforms.silence]
                .iter().chain(uniforms.bands.iter()).all(|value| value.is_finite())
                || width < 0. || height < 0. || !(-255..=255).contains(&uniforms.correction) {
                return Err(Error::Invalid("invalid runtime blob geometry or uniforms".into()));
            }
            let Some((shader, paint)) = resources.runtime(env)? else { selected = false; return Ok(()); };
            if width == 0. || height == 0. { return Ok(()); }
            // Window render serialization owns mutation. These cloned refs pin the
            // native owners; no cache guard is held during any uniform or draw call.
            Self::float_uniform(env, shader.as_obj(), "resolution", &[width, height])?;
            Self::float_uniform(env, shader.as_obj(), "timeAndEnergy", &[uniforms.time_seconds, uniforms.energy])?;
            for (name, value) in [("activity", uniforms.activity), ("life", uniforms.life),
                ("active", uniforms.presence), ("skipSilence", uniforms.silence)] {
                Self::float_uniform(env, shader.as_obj(), name, &[value])?;
            }
            Self::float_uniform(env, shader.as_obj(), "bands0", &uniforms.bands[..4])?;
            Self::float_uniform(env, shader.as_obj(), "bands1", &uniforms.bands[4..])?;
            for (name, color) in [("primaryColor", uniforms.primary), ("tertiaryColor", uniforms.tertiary), ("pausedColor", uniforms.paused)] {
                let name = env.new_string(name)?;
                let name = env.auto_local(name);
                crate::bridge::normalize_pending(env, Ok(()))?;
                if name.is_null() { return Err(Error::Unavailable("cannot allocate blob color name".into())); }
                env.call_method(shader.as_obj(), "setColorUniform", "(Ljava/lang/String;I)V", &[(&*name).into(), (color as i32).into()])?;
            }
            let filter = resources.correction(env, i32::from(uniforms.correction))?;
            // Always reapply OR clear the reused paint's filter after a failed frame.
            Self::apply_filter(env, paint.as_obj(), filter.as_ref())?;
            env.call_method(paint.as_obj(), "setAlpha", "(I)V", &[255.into()])?;
            let saved = env.call_method(canvas, "save", "()I", &[])?.i()?;
            let drawn = (|| -> Result<()> {
                env.call_method(canvas, "translate", "(FF)V", &[rect.left.into(), rect.top.into()])?;
                // The AGSL owns its edge, glow and premultiplied output. No CPU
                // outline clip or additional material-opacity multiplication.
                env.call_method(canvas, "drawCircle", "(FFFLandroid/graphics/Paint;)V",
                    &[(width * 0.5).into(), (height * 0.5).into(), (width.min(height) * 0.495).into(), paint.as_obj().into()])?;
                Ok(())
            })();
            Self::restore_saved(env, canvas, saved, drawn)
        });
        if self.error.is_some() { true } else { selected }
    }
    fn material_correction(&mut self, correction: i32) {
        let resources = self.blob_resources.clone();
        let mut filter = None;
        self.run(|env, _| {
            if !(-255..=255).contains(&correction) { return Err(Error::Invalid("invalid material correction".into())); }
            if correction != 0 {
                let resources = resources.as_ref().ok_or_else(|| Error::Invalid("Window blob resources not attached".into()))?;
                filter = resources.correction(env, correction)?;
            }
            Ok(())
        });
        if self.error.is_none() { self.material_filter = filter; }
    }
    fn round_rect(&mut self, rect: Rect, radii: [f32; 4], style: Paint) {
        self.run(|env, canvas| {
            let paint = Self::paint(env, style)?;
            let path = Self::rounded_path(env, rect, radii)?;
            env.call_method(canvas, "drawPath", "(Landroid/graphics/Path;Landroid/graphics/Paint;)V", &[(&path).into(), (&paint).into()])?;
            Ok(())
        });
    }
    fn oval(&mut self, rect: Rect, style: Paint) {
        self.run(|env, canvas| {
            let paint = Self::paint(env, style)?;
            let rect = Self::rect(env, rect)?;
            env.call_method(canvas, "drawOval", "(Landroid/graphics/RectF;Landroid/graphics/Paint;)V", &[(&rect).into(), (&paint).into()])?;
            Ok(())
        });
    }
    fn path(&mut self, values: &[PathVerb], style: Paint) {
        let filter = self.material_filter.clone();
        self.run(|env, canvas| {
            let paint = Self::paint(env, style)?;
            Self::apply_filter(env, &paint, filter.as_ref())?;
            let path = Self::path_object(env, values)?;
            env.call_method(canvas, "drawPath", "(Landroid/graphics/Path;Landroid/graphics/Paint;)V", &[(&path).into(), (&paint).into()])?;
            Ok(())
        });
    }
    fn gradient_path(&mut self, values: &[PathVerb], from: Point, to: Point, start: Color, end: Color, opacity: u8) {
        let filter = self.material_filter.clone();
        self.run(|env, canvas| {
            // Apply the caller's exact native paint alpha once, independently of
            // the original shader endpoints and the scene's paused-path underlay.
            let paint = Self::paint(env, Paint::Fill(0xff000000))?;
            Self::apply_filter(env, &paint, filter.as_ref())?;
            env.call_method(&paint, "setAlpha", "(I)V", &[i32::from(opacity).into()])?;
            let tile = env.get_static_field("android/graphics/Shader$TileMode", "CLAMP", "Landroid/graphics/Shader$TileMode;")?.l()?;
            let shader = Self::linear_gradient(env, from, to, start, end, &tile)?;
            env.call_method(&paint, "setShader", "(Landroid/graphics/Shader;)Landroid/graphics/Shader;", &[(&shader).into()])?;
            let path = Self::path_object(env, values)?;
            env.call_method(canvas, "drawPath", "(Landroid/graphics/Path;Landroid/graphics/Paint;)V", &[(&path).into(), (&paint).into()])?;
            Ok(())
        });
    }
    fn masked_gradient_path(&mut self, values: &[PathVerb], from: Point, to: Point, start: Color, end: Color,
        mask: RadialMask<'_>) {
        let filter = self.material_filter.clone();
        self.run(|env, canvas| {
            if ![mask.center.x, mask.center.y, mask.radius, mask.opacity].iter().all(|v| v.is_finite())
                || mask.radius <= 0. || !(0. ..=1.).contains(&mask.opacity) || mask.stops.len() < 2 {
                return Err(Error::Invalid("invalid radial mask geometry or opacity".into()));
            }
            let count = i32::try_from(mask.stops.len()).map_err(|_| Error::Invalid("too many radial mask stops".into()))?;
            let mut previous = 0.;
            for &(position, alpha) in mask.stops {
                if !position.is_finite() || !alpha.is_finite() || !(0. ..=1.).contains(&position)
                    || !(0. ..=1.).contains(&alpha) || position < previous {
                    return Err(Error::Invalid("invalid radial mask stops".into()));
                }
                previous = position;
            }
            let mut colors = Vec::new();
            let mut positions = Vec::new();
            colors.try_reserve_exact(mask.stops.len()).map_err(|error| Error::Unavailable(format!("radial mask colors: {error}")))?;
            positions.try_reserve_exact(mask.stops.len()).map_err(|error| Error::Unavailable(format!("radial mask positions: {error}")))?;
            for &(position, alpha) in mask.stops {
                positions.push(position);
                colors.push(((((alpha * 255.).round() as u32) << 24) | 0x00ffffff) as i32);
            }
            let color_array = env.new_int_array(count)?;
            env.set_int_array_region(&color_array, 0, &colors)?;
            let position_array = env.new_float_array(count)?;
            env.set_float_array_region(&position_array, 0, &positions)?;
            let tile = env.get_static_field("android/graphics/Shader$TileMode", "CLAMP", "Landroid/graphics/Shader$TileMode;")?.l()?;
            let linear = Self::linear_gradient(env, from, to, start, end, &tile)?;
            let radial = env.new_object("android/graphics/RadialGradient", "(FFF[I[FLandroid/graphics/Shader$TileMode;)V",
                &[mask.center.x.into(), mask.center.y.into(), mask.radius.into(), (&color_array).into(), (&position_array).into(), (&tile).into()])?;
            let mode = env.get_static_field("android/graphics/PorterDuff$Mode", "DST_IN", "Landroid/graphics/PorterDuff$Mode;")?.l()?;
            // ComposeShader A is destination; B is source. Keep the supplied muted
            // linear colors and multiply only by the radial source's alpha.
            let shader = env.new_object("android/graphics/ComposeShader",
                "(Landroid/graphics/Shader;Landroid/graphics/Shader;Landroid/graphics/PorterDuff$Mode;)V",
                &[(&linear).into(), (&radial).into(), (&mode).into()])?;
            let paint = Self::paint(env, Paint::Fill(0xff000000))?;
            Self::apply_filter(env, &paint, filter.as_ref())?;
            // Native silencePaint truncates whole-layer opacity; its stop alphas round.
            env.call_method(&paint, "setAlpha", "(I)V", &[((mask.opacity * 255.) as i32).into()])?;
            env.call_method(&paint, "setShader", "(Landroid/graphics/Shader;)Landroid/graphics/Shader;", &[(&shader).into()])?;
            let path = Self::path_object(env, values)?;
            env.call_method(canvas, "drawPath", "(Landroid/graphics/Path;Landroid/graphics/Paint;)V", &[(&path).into(), (&paint).into()])?;
            Ok(())
        });
    }
    fn text(&mut self, text: &str, rect: Rect, style: TextStyle) {
        let density = self.density;
        self.run_with_context(|env, canvas, context| {
            let layout = Self::text_layout(env, context, text, rect.width(), style, density)?;
            env.call_method(canvas, "save", "()I", &[])?;
            env.call_method(canvas, "clipRect", "(FFFF)Z", &[rect.left.into(), rect.top.into(), rect.right.into(), rect.bottom.into()])?;
            env.call_method(canvas, "translate", "(FF)V", &[rect.left.into(), rect.top.into()])?;
            env.call_method(canvas, "scale", "(FF)V", &[(1. / density).into(), (1. / density).into()])?;
            env.call_method(layout, "draw", "(Landroid/graphics/Canvas;)V", &[canvas.into()])?;
            env.call_method(canvas, "restore", "()V", &[])?;
            Ok(())
        });
    }
    fn centered_text(&mut self, text: &str, center: Point, style: TextStyle) {
        let density = self.density;
        self.run_with_context(|env, canvas, context| {
            let x = center.x * density;
            let y = center.y * density;
            if ![center.x, center.y, x, y].iter().all(|value| value.is_finite()) {
                return Err(Error::Invalid("invalid centered text position".into()));
            }
            i32::try_from(text.encode_utf16().count()).map_err(|_| Error::Invalid("text too long".into()))?;
            // Use the same physical-pixel font, locale and pinned SP conversion as
            // text(), without StaticLayout's integer line geometry or ellipsis.
            let (paint, _) = Self::text_paint(env, context, style, density)?;
            let align = env.get_static_field("android/graphics/Paint$Align", "CENTER", "Landroid/graphics/Paint$Align;")?.l()?;
            env.call_method(&paint, "setTextAlign", "(Landroid/graphics/Paint$Align;)V", &[(&align).into()])?;
            let metrics = env.call_method(&paint, "getFontMetrics", "()Landroid/graphics/Paint$FontMetrics;", &[])?.l()?;
            let ascent = env.get_field(&metrics, "ascent", "F")?.f()?;
            let descent = env.get_field(&metrics, "descent", "F")?.f()?;
            let baseline = y - (ascent + descent) * 0.5;
            if ![ascent, descent, baseline].iter().all(|value| value.is_finite()) {
                return Err(Error::Invalid("invalid centered text metrics".into()));
            }
            let text = env.new_string(text)?;
            crate::bridge::normalize_pending(env, Ok(()))?;
            if text.is_null() { return Err(Error::Unavailable("cannot allocate centered text".into())); }
            let saved = env.call_method(canvas, "save", "()I", &[])?.i()?;
            let drawn = (|| -> Result<()> {
                // Cancel only our base dp scale; retain the caller's cylinder
                // transform and clip. This private save is balanced before return.
                env.call_method(canvas, "scale", "(FF)V", &[(1. / density).into(), (1. / density).into()])?;
                env.call_method(canvas, "drawText", "(Ljava/lang/String;FFLandroid/graphics/Paint;)V",
                    &[(&text).into(), x.into(), baseline.into(), (&paint).into()])?;
                Ok(())
            })();
            Self::restore_saved(env, canvas, saved, drawn)
        });
    }
    fn measure_text(&mut self, text: &str, width: f32, style: TextStyle) -> TextMetrics {
        if self.error.is_some() { return TextMetrics::default(); }
        let result = crate::bridge::rust_frame(self.env, 64, |env| -> Result<TextMetrics> {
            let layout = Self::text_layout(env, &self.context, text, width, style, self.density)?;
            let height = env.call_method(&layout, "getHeight", "()I", &[])?.i()? as f32;
            let lines = env.call_method(&layout, "getLineCount", "()I", &[])?.i()?;
            let mut used = 0f32;
            for line in 0..lines { used = used.max(env.call_method(&layout, "getLineWidth", "(I)F", &[line.into()])?.f()?); }
            Ok(TextMetrics { width: used / self.density, height: height / self.density })
        });
        let result = crate::bridge::normalize_pending(self.env, result);
        match result { Ok(value) => value, Err(error) => {
            self.error = Some(error);
            TextMetrics::default()
        } }
    }
    fn intrinsic_text_width(&mut self, text: &str, style: TextStyle) -> f32 {
        let density = self.density;
        let mut width = 0.;
        self.run_with_context(|env, _, context| {
            i32::try_from(text.encode_utf16().count()).map_err(|_| Error::Invalid("text too long".into()))?;
            let (paint, _) = Self::text_paint(env, context, style, density)?;
            let text = env.new_string(text)?;
            let pixels = env.call_static_method("android/text/Layout", "getDesiredWidth",
                "(Ljava/lang/CharSequence;Landroid/text/TextPaint;)F", &[(&text).into(), (&paint).into()])?.f()?;
            let measured = pixels / density;
            if !pixels.is_finite() || pixels < 0. || !measured.is_finite() {
                return Err(Error::Invalid("invalid intrinsic text width".into()));
            }
            width = measured;
            Ok(())
        });
        if self.error.is_some() { 0. } else { width }
    }
    fn brand_mark(&mut self, rect: Rect, home_ring: bool) {
        let platform = self.platform;
        let density = self.density;
        self.run_with_context(move |env, canvas, context| {
            if ![rect.left, rect.top, rect.right, rect.bottom, rect.width(), rect.height()].iter().all(|v| v.is_finite()) {
                return Err(Error::Invalid("invalid brand bounds".into()));
            }
            let size = rect.width().min(rect.height());
            if size <= 0. { return Ok(()); }
            let bounds = Rect::xywh(rect.left + (rect.width() - size) * 0.5, rect.top + (rect.height() - size) * 0.5, size, size);
            let resources = env.call_method(context, "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
            let background_id = platform.resource(env, "color", "launcher_background")?;
            let background = env.call_method(context, "getColor", "(I)I", &[background_id.into()])?.i()? as u32;
            let background = Self::paint(env, Paint::Fill(background))?;
            let oval = Self::rect(env, bounds)?;
            env.call_method(canvas, "drawOval", "(Landroid/graphics/RectF;Landroid/graphics/Paint;)V", &[(&oval).into(), (&background).into()])?;

            // Inflate the generated SVG export unchanged: no duplicate paths, palette,
            // echo opacity, viewport, or artwork offsets in the Rust renderer.
            let art_id = platform.resource(env, "drawable", "ic_launcher_foreground")?;
            let art = env.call_method(&resources, "getDrawable", "(ILandroid/content/res/Resources$Theme;)Landroid/graphics/drawable/Drawable;",
                &[art_id.into(), (&JObject::null()).into()])?.l()?;
            let width = env.call_method(&art, "getIntrinsicWidth", "()I", &[])?.i()?;
            let height = env.call_method(&art, "getIntrinsicHeight", "()I", &[])?.i()?;
            if width <= 0 || height <= 0 { return Err(Error::Invalid("brand drawable has no intrinsic size".into())); }
            env.call_method(&art, "setBounds", "(IIII)V", &[0.into(), 0.into(), width.into(), height.into()])?;
            let saved = env.call_method(canvas, "save", "()I", &[])?.i()?;
            let clip = env.new_object("android/graphics/Path", "()V", &[])?;
            let direction = env.get_static_field("android/graphics/Path$Direction", "CW", "Landroid/graphics/Path$Direction;")?.l()?;
            env.call_method(&clip, "addOval", "(Landroid/graphics/RectF;Landroid/graphics/Path$Direction;)V", &[(&oval).into(), (&direction).into()])?;
            env.call_method(canvas, "clipPath", "(Landroid/graphics/Path;)Z", &[(&clip).into()])?;
            // Original brand-specific pixel tile, beneath the SVG and inside its oval.
            // This is not the independently generated general surface grain shader.
            let grain_id = platform.resource(env, "drawable", "reverb_brand_grain")?;
            let grain = env.call_method(&resources, "getDrawable", "(ILandroid/content/res/Resources$Theme;)Landroid/graphics/drawable/Drawable;",
                &[grain_id.into(), (&JObject::null()).into()])?.l()?;
            let grain = env.call_method(grain, "mutate", "()Landroid/graphics/drawable/Drawable;", &[])?.l()?;
            env.call_method(&grain, "setAlpha", "(I)V", &[128.into()])?;
            let pixels = (size * density).ceil();
            if !pixels.is_finite() || pixels as f64 > i32::MAX as f64 { return Err(Error::Invalid("brand pixel bounds overflow".into())); }
            env.call_method(&grain, "setBounds", "(IIII)V", &[0.into(), 0.into(), (pixels as i32).into(), (pixels as i32).into()])?;
            let grain_save = env.call_method(canvas, "save", "()I", &[])?.i()?;
            env.call_method(canvas, "translate", "(FF)V", &[bounds.left.into(), bounds.top.into()])?;
            env.call_method(canvas, "scale", "(FF)V", &[(1. / density).into(), (1. / density).into()])?;
            env.call_method(&grain, "draw", "(Landroid/graphics/Canvas;)V", &[canvas.into()])?;
            env.call_method(canvas, "restoreToCount", "(I)V", &[grain_save.into()])?;
            env.call_method(canvas, "translate", "(FF)V", &[bounds.left.into(), bounds.top.into()])?;
            env.call_method(canvas, "scale", "(FF)V", &[(size / width as f32).into(), (size / height as f32).into()])?;
            env.call_method(&art, "draw", "(Landroid/graphics/Canvas;)V", &[canvas.into()])?;
            env.call_method(canvas, "restoreToCount", "(I)V", &[saved.into()])?;

            if home_ring {
                // Fixed shared AMOLED outline, never the current scene/theme palette.
                let color_id = platform.resource(env, "color", "native_amoled_outline")?;
                let color = env.call_method(context, "getColor", "(I)I", &[color_id.into()])?.i()? as u32;
                let width_id = platform.resource(env, "dimen", "native_thin_outline_width")?;
                let width = env.call_method(&resources, "getDimension", "(I)F", &[width_id.into()])?.f()?;
                if !width.is_finite() || width < 0. { return Err(Error::Invalid("invalid brand outline width".into())); }
                // Match shared roundedGroupGeometry's device-pixel rounding and tiny-size fill.
                let pixels = (size * density).max(0.);
                let stroke = width.ceil().min((pixels * 0.5).ceil());
                if stroke > 0. {
                    let fill = stroke * 2. > pixels;
                    let stroke_dp = stroke / density;
                    let ring = Self::rect(env, if fill { bounds } else { bounds.inset(stroke_dp * 0.5, stroke_dp * 0.5) })?;
                    let paint = Self::paint(env, if fill { Paint::Fill(color) } else { Paint::Stroke { color, width: stroke_dp } })?;
                    env.call_method(canvas, "drawOval", "(Landroid/graphics/RectF;Landroid/graphics/Paint;)V", &[(&ring).into(), (&paint).into()])?;
                }
            }
            Ok(())
        });
    }
    fn string(&mut self, key: &str) -> Option<String> {
        self.string_args(key, &[])
    }
    fn string_args(&mut self, key: &str, args: &[ResourceArg<'_>]) -> Option<String> {
        let mut text = None;
        self.run_with_context(|env, _, context| {
            let resources = Resources::from_context(env, context)?;
            // Empty arguments deliberately preserve raw resource text, including '%'.
            text = resources.string(env, key, args)?;
            Ok(())
        });
        if self.error.is_some() { None } else { text }
    }
    fn quantity_string(&mut self, key: &str, quantity: i32, args: &[ResourceArg<'_>]) -> Option<String> {
        let mut text = None;
        self.run_with_context(|env, _, context| {
            let resources = Resources::from_context(env, context)?;
            text = resources.quantity(env, key, quantity, args)?;
            Ok(())
        });
        if self.error.is_some() { None } else { text }
    }
    fn grain(&mut self, rect: Rect, radii: [f32; 4], opacity: f32) {
        let density = self.density;
        self.run(|env, canvas| {
            if !opacity.is_finite() || !(0. ..=1.).contains(&opacity)
                || ![rect.left, rect.top, rect.right, rect.bottom].iter().chain(radii.iter()).all(|v| v.is_finite())
                || radii.iter().any(|v| *v < 0.) {
                return Err(Error::Invalid("invalid grain geometry or opacity".into()));
            }
            if opacity == 0. || rect.width() <= 0. || rect.height() <= 0. { return Ok(()); }
            // The window starts shared generation asynchronously. Missing while loading
            // is intentional; never synthesize a different tile or mutate shared phase.
            let Some(shader) = crate::appearance::grain_shader(false) else { return Ok(()); };
            let width = rect.width() * density;
            let height = rect.height() * density;
            if !width.is_finite() || !height.is_finite() { return Err(Error::Invalid("grain pixel bounds overflow".into())); }
            let values = [radii[0], radii[0], radii[1], radii[1], radii[2], radii[2], radii[3], radii[3]].map(|v| v * density);
            if !values.iter().all(|v| v.is_finite()) { return Err(Error::Invalid("grain radii overflow".into())); }
            let array = env.new_float_array(8)?;
            env.set_float_array_region(&array, 0, &values)?;
            let path = env.new_object("android/graphics/Path", "()V", &[])?;
            let bounds = Self::rect(env, Rect::xywh(0., 0., width, height))?;
            let direction = env.get_static_field("android/graphics/Path$Direction", "CW", "Landroid/graphics/Path$Direction;")?.l()?;
            env.call_method(&path, "addRoundRect", "(Landroid/graphics/RectF;[FLandroid/graphics/Path$Direction;)V",
                &[(&bounds).into(), (&array).into(), (&direction).into()])?;
            let paint = Self::paint(env, Paint::Fill(0xff000000))?;
            env.call_method(&paint, "setAlpha", "(I)V", &[((opacity * 255.).round() as i32).into()])?;
            env.call_method(&paint, "setShader", "(Landroid/graphics/Shader;)Landroid/graphics/Shader;", &[shader.as_obj().into()])?;
            let saved = env.call_method(canvas, "save", "()I", &[])?.i()?;
            env.call_method(canvas, "translate", "(FF)V", &[rect.left.into(), rect.top.into()])?;
            env.call_method(canvas, "scale", "(FF)V", &[(1. / density).into(), (1. / density).into()])?;
            env.call_method(canvas, "drawPath", "(Landroid/graphics/Path;Landroid/graphics/Paint;)V", &[(&path).into(), (&paint).into()])?;
            env.call_method(canvas, "restoreToCount", "(I)V", &[saved.into()])?;
            Ok(())
        });
    }
}
