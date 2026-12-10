//! Shared native blob pigment and AGSL program. All uniforms use scene-local dp.
use crate::{Color, Rect};

#[derive(Clone, Copy, Debug)]
pub struct AudioBlobUniforms {
    pub time_seconds: f32, pub activity: f32, pub energy: f32, pub bands: [f32; 8],
    pub life: f32, pub presence: f32, pub silence: f32,
    pub primary: Color, pub tertiary: Color, pub paused: Color,
    /// Exact signed LightingColorFilter strength, in -255..=255.
    pub correction: i16,
}

// Ported from native-ui c337da0 AudioReactiveBlobView.SHADER_SOURCE (Apache-2.0).
pub const AUDIO_BLOB_SHADER: &str = r#"
uniform float2 resolution;
uniform float2 timeAndEnergy;
uniform float activity;
uniform float life;
uniform float active;
uniform float skipSilence;
uniform float4 bands0;
uniform float4 bands1;
layout(color) uniform half4 primaryColor;
layout(color) uniform half4 tertiaryColor;
layout(color) uniform half4 pausedColor;

half4 main(float2 fragCoord) {
    float minSize = min(resolution.x, resolution.y);
    float2 p = (fragCoord - resolution * 0.5) / minSize;
    float angle = atan(p.y, p.x);
    float radius = length(p);
    float low = dot(bands0, float4(0.34, 0.30, 0.21, 0.15));
    float high = dot(bands1, float4(0.34, 0.30, 0.21, 0.15));
    float h3 = sin(angle * 3.0 + timeAndEnergy.x * 0.78);
    float h7 = sin(angle * 7.0 - timeAndEnergy.x * 0.39 + 1.8);
    float fold = timeAndEnergy.y * (h3 * (0.035 + 0.035 * low) + h7 * (0.008 + 0.018 * high));
    float liveRadius = 0.330 + activity * 0.018;
    float baseRadius = mix(0.095, liveRadius, life);
    float blobRadius = baseRadius + fold;
    float distanceToEdge = radius - blobRadius;
    float body = smoothstep(0.012, -0.006, distanceToEdge);
    float glow = active * life * (1.0 - body) *
        smoothstep(0.024, 0.0, max(distanceToEdge, 0.0)) * (0.055 + activity * 0.12);
    float gradientMix = clamp(0.46 + p.x * 0.9 - p.y * 0.55, 0.0, 1.0);
    half4 activeColor = mix(primaryColor, tertiaryColor, half(gradientMix));
    float colorLife = smoothstep(0.36, 0.86, life) * active;
    half4 bodyColor = mix(pausedColor, activeColor, half(colorLife));
    float drain = skipSilence * active * colorLife *
        (0.35 + 0.65 * smoothstep(0.0, 0.7, radius / baseRadius));
    half luminance = dot(bodyColor.rgb, half3(0.2126, 0.7152, 0.0722));
    half3 mutedColor = mix(bodyColor.rgb, half3(luminance), half(0.42)) * half(0.72);
    bodyColor.rgb = mix(bodyColor.rgb, mutedColor, half(drain));
    half4 glowColor = mix(primaryColor, tertiaryColor, half(0.58));
    float alpha = body + glow;
    half3 premultiplied = bodyColor.rgb * half(body) + glowColor.rgb * half(glow);
    return half4(premultiplied, half(alpha));
}
"#;

pub(crate) fn luminance(color: Color) -> f64 {
    let channel = |shift| {
        let value = f64::from((color >> shift) & 255) / 255.;
        if value <= 0.04045 {value / 12.92} else {((value + 0.055) / 1.055).powf(2.4)}
    };
    0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
}
fn blend(a: Color, b: Color, fraction: f32) -> Color {
    let channel = |shift| (((a >> shift) & 255) as f32 * (1. - fraction) + ((b >> shift) & 255) as f32 * fraction).round() as u32;
    0xff000000 | channel(16) << 16 | channel(8) << 8 | channel(0)
}
pub(crate) fn muted(color: Color) -> Color {
    let r = ((color >> 16) & 255) as f64; let g = ((color >> 8) & 255) as f64; let b = (color & 255) as f64;
    let l = 0.2126*r + 0.7152*g + 0.0722*b;
    let channel = |v: f64| ((v + (l-v)*0.42)*0.72).round().clamp(0.,255.) as u32;
    0xff000000 | channel(r) << 16 | channel(g) << 8 | channel(b)
}
pub(crate) fn color_life(life: f32, presence: f32) -> f32 {
    let t = ((life-0.36)/0.5).clamp(0.,1.); t*t*(3.-2.*t)*presence
}
fn drain_weight(radius: f32) -> f32 { let t = (radius/0.7).clamp(0.,1.); 0.35 + 0.65*t*t*(3.-2.*t) }
fn sample(u: &AudioBlobUniforms, active: Color, fallback: bool, radius: f32) -> Color {
    let mix = color_life(u.life,u.presence);
    let body = blend(u.paused,active,mix);
    let drain = u.silence.clamp(0.,1.)*u.presence*drain_weight(radius)*if fallback {1.} else {mix};
    blend(body,muted(if fallback {active} else {body}),drain)
}

#[derive(Clone, Copy, Default)]
pub(crate) struct ReadoutGeometry { pub radius: f32, agsl: [f32;2], fallback: [f32;2] }
impl ReadoutGeometry {
    pub fn measured(surface: Rect, children: &[Rect]) -> Self {
        let center = surface.center(); let size = surface.width().min(surface.height());
        if size <= 0. {return Self::default();}
        let diagonal = surface.width()*surface.width()+surface.height()*surface.height();
        let mut result = Self {radius:0.,agsl:[f32::INFINITY,f32::NEG_INFINITY],fallback:[f32::INFINITY,f32::NEG_INFINITY]};
        for child in children.iter().filter(|r| r.width()>0. && r.height()>0.) {
            let l=child.left-center.x; let r=child.right-center.x; let t=child.top-center.y; let b=child.bottom-center.y;
            result.radius=result.radius.max((l.abs().max(r.abs()).powi(2)+t.abs().max(b.abs()).powi(2)).sqrt()+2.);
            result.agsl[0]=result.agsl[0].min(0.46+(0.9*(l-2.)-0.55*(b+2.))/size);
            result.agsl[1]=result.agsl[1].max(0.46+(0.9*(r+2.)-0.55*(t-2.))/size);
            result.fallback[0]=result.fallback[0].min(0.5+((l-2.)*surface.width()+(t-2.)*surface.height())/diagonal);
            result.fallback[1]=result.fallback[1].max(0.5+((r+2.)*surface.width()+(b+2.)*surface.height())/diagonal);
        }
        if result.radius == 0. { return Self::default(); }
        result.agsl=result.agsl.map(|v|v.clamp(0.,1.)); result.fallback=result.fallback.map(|v|v.clamp(0.,1.)); result
    }
}
#[derive(Clone, Copy)]
pub(crate) struct ReadoutInk { pub color: Color, pub correction: i16 }
pub(crate) struct ReadoutStyle {
    pub background: Color, pub idle: Color, pub filled: Color, pub active: bool,
    pub is_filled: bool, pub dimmed_ready: bool, pub transitioning: bool,
    pub layer_opacity: f32, pub content_opacity: f32,
}
impl ReadoutStyle {
    pub fn resolve(&self, u: &AudioBlobUniforms, geometry: ReadoutGeometry, size: f32, fallback: bool) -> ReadoutInk {
        let base = 0.095+u.life*0.235;
        let covered = size>0. && geometry.radius>0. && !(fallback && u.paused>>24!=255 && color_life(u.life,u.presence)<1.) &&
            geometry.radius/size <= base-0.079*u.life*u.presence-0.012;
        let radius = if size>0. {(geometry.radius/size/base).clamp(0.,1.)} else {1.};
        let backdrop_ink = !covered;
        let mut dark = if backdrop_ink {luminance(self.background)>=0.179}
            else {luminance(sample(u,blend(u.primary,u.tertiary,0.5),fallback,0.5))>=luminance(0xff757575)};
        let support = |dark| geometry.radius<=0. || size<=0. || self.needs_support(u,if fallback {geometry.fallback} else {geometry.agsl},radius,covered,fallback,dark);
        let mut needed = support(dark);
        if !backdrop_ink && needed && !support(!dark) {dark=!dark;needed=false;}
        let color = if self.transitioning || self.active && !self.is_filled {if dark {0xff000000} else {0xffffffff}}
            else if self.is_filled {self.filled} else if self.dimmed_ready {if luminance(self.background)>=0.179 {0xff000000} else {0xffffffff}} else {self.idle};
        let mut correction=0;
        if needed && (self.transitioning || self.active && !self.is_filled) && geometry.radius>0. && self.content_opacity>0. {
            let shade = self.support_shade(if dark {119} else if self.transitioning {117} else {109},dark);
            let amount = if dark {shade} else {255-shade};
            let alpha=(self.content_opacity.clamp(0.,1.)*255.).round() as i32;
            let strength=(amount*alpha+127)/255;
            correction=(if dark {strength} else {-strength}) as i16;
        }
        ReadoutInk {color,correction}
    }
    fn support_shade(&self, shade: i32, dark: bool) -> i32 {
        if self.layer_opacity>=1. {return shade;}
        let ink=luminance(blend(self.background,if dark {0xff000000} else {0xffffffff},self.layer_opacity));
        let meets=|shade:i32| {
            let under=luminance(blend(self.background,0xff000000|shade as u32*0x010101,self.layer_opacity));
            if dark {(under+0.05)/(ink+0.05)>=4.6} else {(ink+0.05)/(under+0.05)>=4.6}
        };
        if meets(shade) {return shade;}
        let (mut insufficient,mut strongest)=(shade,if dark {255} else {0});
        while (insufficient-strongest).abs()>1 {let middle=(insufficient+strongest)/2; if meets(middle) {strongest=middle;} else {insufficient=middle;}}
        strongest
    }
    fn needs_support(&self,u:&AudioBlobUniforms,gradient:[f32;2],radius:f32,covered:bool,fallback:bool,dark:bool)->bool {
        let first=blend(u.primary,u.tertiary,gradient[0]); let last=blend(u.primary,u.tertiary,gradient[1]);
        let samples=[sample(u,first,fallback,0.),sample(u,last,fallback,0.),sample(u,first,fallback,radius),sample(u,last,fallback,radius)];
        let channel=|shift| {
            let values=samples.map(|c|(c>>shift)&255);
            if dark {let min=values.into_iter().min().unwrap_or(0);if covered {min} else {min.min((self.background>>shift)&255)}}
            else {values.into_iter().max().unwrap_or(255)}
        };
        let bound=0xff000000|channel(16)<<16|channel(8)<<8|channel(0);
        let ink=if dark {0xff010101} else {0xfffefefe};
        let ink=luminance(if self.layer_opacity<1. {blend(self.background,ink,self.layer_opacity)} else {ink});
        let safe=|color| {
            let under=if self.layer_opacity<1. {blend(self.background,color,self.layer_opacity)} else {color};
            let ch=|shift| ((((under>>shift)&255) as i32+if dark {-2} else {2}).clamp(0,255)) as u32;
            let l=luminance(0xff000000|ch(16)<<16|ch(8)<<8|ch(0));
            if dark {(l+0.05)/(ink+0.05)>=4.5} else {(ink+0.05)/(l+0.05)>=4.5}
        };
        !safe(bound) || !covered && !safe(self.background)
    }
}
