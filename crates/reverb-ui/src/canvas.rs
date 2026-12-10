//! Android-independent drawing contract. All geometry is in dp; Android scales once.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Point { pub x: f32, pub y: f32 }
impl Point { pub const fn new(x: f32, y: f32) -> Self { Self { x, y } } }

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Rect { pub left: f32, pub top: f32, pub right: f32, pub bottom: f32 }
impl Rect {
    pub fn xywh(x: f32, y: f32, w: f32, h: f32) -> Self {
        Self { left: x, top: y, right: x + w.max(0.), bottom: y + h.max(0.) }
    }
    pub fn width(self) -> f32 { self.right - self.left }
    pub fn height(self) -> f32 { self.bottom - self.top }
    pub fn center(self) -> Point { Point::new((self.left + self.right) * 0.5, (self.top + self.bottom) * 0.5) }
    pub fn offset(self, dx: f32, dy: f32) -> Self { Self::xywh(self.left + dx, self.top + dy, self.width(), self.height()) }
    pub fn inset(self, x: f32, y: f32) -> Self {
        let x = x.min(self.width() * 0.5);
        let y = y.min(self.height() * 0.5);
        Self::xywh(self.left + x, self.top + y, self.width() - 2. * x, self.height() - 2. * y)
    }
    pub fn contains(self, p: Point) -> bool { p.x >= self.left && p.x < self.right && p.y >= self.top && p.y < self.bottom }
    pub fn intersect(self, r: Self) -> Option<Self> {
        let left = self.left.max(r.left);
        let top = self.top.max(r.top);
        let right = self.right.min(r.right);
        let bottom = self.bottom.min(r.bottom);
        (right > left && bottom > top).then_some(Self { left, top, right, bottom })
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Insets { pub left: f32, pub top: f32, pub right: f32, pub bottom: f32 }

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Viewport {
    pub width: f32, pub height: f32,
    /// In the same unshifted coordinate system as pointer coordinates.
    pub system: Insets,
    /// Raw window-relative IME bottom. panel_bottom is the corrected panel occlusion.
    pub ime_bottom: f32,
    pub safe_drawing: Insets, pub incident_header: Insets,
    pub panel_bottom: f32, pub navigation_bottom: f32,
    /// About's own visible navigation/cutout padding; excludes IME and the active panel's insets.
    pub about_outer: Insets,
    /// Visible status insets remaining after about_outer, applied inside its surface.
    pub about_status: Insets,
    pub rtl: bool,
}

pub type Color = u32; // non-premultiplied ARGB
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Paint { Fill(Color), Stroke { color: Color, width: f32 } }
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum PathVerb {
    Move(Point), Line(Point), Quad(Point, Point), Cubic(Point, Point, Point), Close,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Align { Start, Center, End }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Weight { Regular, Medium, Semibold, Bold }
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FontFamily { Default, Monospace }
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct TextStyle {
    pub sp: f32, pub line_height: f32, pub weight: Weight, pub align: Align, pub family: FontFamily,
    pub color: Color, pub max_lines: u8, pub rtl: bool,
}
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct TextMetrics { pub width: f32, pub height: f32 }

#[derive(Clone, Copy, Debug)]
pub enum ResourceArg<'a> { Text(&'a str), I32(i32), I64(i64), F64(f64) }
#[derive(Clone, Copy, Debug)]
pub struct RadialMask<'a> {
    pub center: Point, pub radius: f32, pub stops: &'a [(f32, f32)], pub opacity: f32,
}
pub trait Canvas {
    fn save(&mut self);
    /// Composite a whole scene-dp group with raw paint alpha; restore() balances
    /// both this native layer and the material-correction scope, just like save().
    fn save_layer_alpha(&mut self, rect: Rect, opacity: u8);
    fn restore(&mut self);
    fn clip_rect(&mut self, rect: Rect);
    fn clip_round_rect(&mut self, rect: Rect, radii: [f32; 4]);
    /// Transform around the given *scene* pivot; do not translate the layout.
    fn rotate_y(&mut self, pivot: Point, degrees: f32, scale: f32);
    /// Independent-axis scale around a scene-dp pivot in the caller's current save scope.
    fn scale(&mut self, pivot: Point, x: f32, y: f32);
    /// False only for unsupported/runtime-construction fallback, before drawing. A selected
    /// shader's uniform/draw failures remain host errors. Draw its own .495-radius circle.
    fn runtime_blob(&mut self, rect: Rect, uniforms: &crate::AudioBlobUniforms) -> bool;
    /// Exact signed LightingColorFilter for material paints, scoped by save()/restore().
    /// Range -255..=255; zero clears it. Does not affect text or runtime_blob's own filter.
    fn material_correction(&mut self, correction: i32);
    /// Corner radii in top-left, top-right, bottom-right, bottom-left order.
    fn round_rect(&mut self, rect: Rect, radii: [f32; 4], paint: Paint);
    fn oval(&mut self, rect: Rect, paint: Paint);
    fn path(&mut self, path: &[PathVerb], paint: Paint);
    /// Shared audio blob's live primary-to-tertiary material.
    fn gradient_path(&mut self, path: &[PathVerb], from: Point, to: Point, start: Color, end: Color, opacity: u8);
    /// Linear material with radial alpha mask; stop pairs are radius fraction and alpha.
    fn masked_gradient_path(&mut self, path: &[PathVerb], from: Point, to: Point, start: Color, end: Color, mask: RadialMask<'_>);
    /// Constrain to rect width, wrap or ellipsize according to max_lines (0 = no line cap).
    /// Position the text block at rect.top and honor logical start/end and platform font scaling.
    fn text(&mut self, text: &str, rect: Rect, style: TextStyle);
    /// One unwrapped line centered using the same paint's fractional ascent/descent.
    /// No ellipsis/layout-height rounding; caller owns any cylinder transform/clip.
    fn centered_text(&mut self, text: &str, center: Point, style: TextStyle);
    fn measure_text(&mut self, text: &str, width: f32, style: TextStyle) -> TextMetrics;
    /// Unwrapped desired width using the same font/locale/scale as text(), in scene dp.
    fn intrinsic_text_width(&mut self, text: &str, style: TextStyle) -> f32;
    /// Paint original shared brand plate. Home adds its fixed outline; other callers do not.
    fn brand_mark(&mut self, rect: Rect, home_ring: bool);
    /// Lookup existing app/shared Android string resource names. Return None when unknown.
    fn string(&mut self, key: &str) -> Option<String>;
    fn string_args(&mut self, _key: &str, _args: &[ResourceArg<'_>]) -> Option<String> { None }
    fn quantity_string(&mut self, _key: &str, _quantity: i32, _args: &[ResourceArg<'_>]) -> Option<String> { None }
    /// Optional shared grain texture; placement follows the reference foreground/background role.
    fn grain(&mut self, _rect: Rect, _radii: [f32; 4], _opacity: f32) {}
}
