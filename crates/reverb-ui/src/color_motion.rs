// ColorTransition / named sRGB-Oklab math, native-ui c337da0 (Apache-2.0).
// Copyright 2019-2021 The Android Open Source Project.
use crate::{Color, Millis};
use std::sync::LazyLock;

/// One bounded native color timeline; first bind and hidden binds snap.
pub(crate) struct PaletteMotion<const N: usize = 3> {
    pub colors: [Color; N],
    target: [Color; N],
    start_lab: [[f32; 4]; N], target_lab: [[f32; 4]; N],
    elapsed: f64, last: Option<Millis>,
}
impl<const N: usize> PaletteMotion<N> {
    pub fn new(colors: [Color; N]) -> Self {
        Self { colors, target: colors, start_lab: [[0.; 4]; N], target_lab: [[0.; 4]; N], elapsed: 0., last: None }
    }
    pub fn running(&self) -> bool { self.last.is_some() }
    pub fn interpolating(&self) -> bool { self.running() && self.elapsed > 0. }
    pub fn snap(&mut self) { self.colors = self.target; self.elapsed = 0.; self.last = None; }
    pub fn bind(&mut self, colors: [Color; N], now: Millis, scale: f32, visible: bool) {
        if colors != self.target {
            self.frame(now, scale);
            self.target = colors; self.elapsed = 0.;
            self.last = (self.colors != colors).then_some(now);
            if self.running() {
                self.start_lab = self.colors.map(to_lab);
                self.target_lab = colors.map(to_lab);
            }
        }
        if !visible || scale <= 0. { self.snap(); }
    }
    pub fn frame(&mut self, now: Millis, scale: f32) {
        let Some(last) = self.last else { return; };
        if scale <= 0. { self.snap(); return; }
        self.last = Some(now.max(last));
        self.elapsed += now.saturating_sub(last) as f64 / if scale.is_finite() { f64::from(scale) } else { 1. };
        let fraction = (self.elapsed / 160.).clamp(0., 1.) as f32;
        if fraction >= 1. { self.snap(); return; }
        let eased = fast_out_slow_in(fraction);
        for i in 0..N {
            let lab = std::array::from_fn(|j| (1. - eased) * self.start_lab[i][j] + eased * self.target_lab[i][j]);
            self.colors[i] = from_lab(pack_lab(lab));
        }
    }
}

type Matrix = [f32; 9];
fn vector(m: Matrix, v: [f32; 3]) -> [f32; 3] {
    std::array::from_fn(|i| m[i] * v[0] + m[i + 3] * v[1] + m[i + 6] * v[2])
}
fn product(a: Matrix, b: Matrix) -> Matrix {
    std::array::from_fn(|i| { let row = i % 3; let col = i / 3 * 3;
        a[row] * b[col] + a[row + 3] * b[col + 1] + a[row + 6] * b[col + 2] })
}
fn inverse(m: Matrix) -> Matrix {
    let [a, d, g, b, e, h, c, f, i] = m;
    let x = e*i-f*h; let y = f*g-d*i; let z = d*h-e*g;
    let det = a*x+b*y+c*z;
    [x/det,y/det,z/det,(c*h-b*i)/det,(a*i-c*g)/det,(b*g-a*h)/det,
        (b*f-c*e)/det,(c*d-a*f)/det,(a*e-b*d)/det]
}
fn white(x: f32, y: f32) -> [f32; 3] { [x/y,1.,(1.-x-y)/y] }
fn adaptation(from: [f32; 3], to: [f32; 3]) -> Matrix {
    let bradford = [0.8951,-0.7502,0.0389,0.2664,1.7135,-0.0685,-0.1614,0.0367,1.0296];
    let from = vector(bradford,from); let to = vector(bradford,to);
    product(inverse(bradford),std::array::from_fn(|i| (to[i%3]/from[i%3])*bradford[i]))
}
fn srgb_matrix() -> Matrix {
    let (rx,ry,gx,gy,bx,by,wx,wy) = (0.640_f32,0.330_f32,0.300_f32,0.600_f32,0.150_f32,0.060_f32,0.31271_f32,0.32902_f32);
    let (r,g,b,w) = ((1.-rx)/ry,(1.-gx)/gy,(1.-bx)/by,(1.-wx)/wy);
    let (rxry,gxgy,bxby,wxwy) = (rx/ry,gx/gy,bx/by,wx/wy);
    let blue = ((w-r)*(gxgy-rxry)-(wxwy-rxry)*(g-r))/((b-r)*(gxgy-rxry)-(bxby-rxry)*(g-r));
    let green = (wxwy-rxry-blue*(bxby-rxry))/(gxgy-rxry); let red = 1.-green-blue;
    [red/ry*rx,red,red/ry*(1.-rx-ry),green/gy*gx,green,green/gy*(1.-gx-gy),blue/by*bx,blue,blue/by*(1.-bx-by)]
}
struct LabMatrices { rgb: Matrix, rgb_inverse: Matrix, m1: Matrix, m1_inverse: Matrix, m2_inverse: Matrix }
const M2: Matrix = [0.2104542553,1.9779984951,0.0259040371,0.7936177850,-2.4285922050,0.7827717662,-0.0040720468,0.4505937099,-0.8086757660];
static LAB: LazyLock<LabMatrices> = LazyLock::new(|| {
    let d50 = white(0.34567,0.35850); let d65 = white(0.31271,0.32902);
    let rgb = product(adaptation(d65,d50),srgb_matrix());
    let m1 = product([0.8189330101,0.0329845436,0.0482003018,0.3618667424,0.9293118715,0.2643662691,-0.1288597137,0.0361456387,0.6338517070],adaptation(d50,d65));
    LabMatrices { rgb, rgb_inverse: inverse(rgb), m1, m1_inverse: inverse(m1), m2_inverse: inverse(M2) }
});
fn to_lab(color: Color) -> [f32; 4] {
    let rgb = [16,8,0].map(|shift| {
        let c = f64::from(((color >> shift) & 255) as f32 / 255.);
        (if c >= 0.04045 { ((1./1.055)*c+0.055/1.055).powf(2.4) } else { (1./12.92)*c }) as f32
    });
    let lms = vector(LAB.m1,vector(LAB.rgb,rgb)).map(fast_cbrt);
    let [l,a,b] = vector(M2,lms);
    pack_lab([l.clamp(0.,1.),a.clamp(-0.5,0.5),b.clamp(-0.5,0.5),(color>>24) as f32/255.])
}
fn from_lab([l,a,b,alpha]: [f32; 4]) -> Color {
    let lms = vector(LAB.m2_inverse,[l.clamp(0.,1.),a.clamp(-0.5,0.5),b.clamp(-0.5,0.5)]).map(|v|v*v*v);
    let rgb = vector(LAB.rgb_inverse,vector(LAB.m1_inverse,lms));
    let [r,g,b] = rgb.map(|c| {
        let c = f64::from(c);
        let value = if c >= 0.04045*(1./12.92) {(c.powf(1./2.4)-0.055/1.055)/(1./1.055)} else {c/(1./12.92)};
        (value.clamp(0.,1.) as f32 * 255. + 0.5) as u32
    });
    ((alpha.clamp(0.,1.)*255.+0.5) as u32)<<24 | r<<16 | g<<8 | b
}
fn pack_lab([l,a,b,alpha]: [f32; 4]) -> [f32; 4] {
    [half(l),half(a),half(b),((alpha.clamp(0.,1.)*1023.+0.5) as u32) as f32/1023.]
}
// Native Color packs Oklab channels as FP16, including each interpolated color.
fn half(value: f32) -> f32 {
    let bits = value.to_bits(); let sign = (bits>>16)&0x8000;
    let exponent = ((bits>>23)&255) as i32-127+15; let mut mantissa = bits&0x7fffff;
    let packed = if exponent >= 31 {0x7c00} else if exponent < -10 {0}
        else if exponent <= 0 {
            mantissa = (mantissa|0x800000) >> (1-exponent);
            if mantissa&0x1000 != 0 {mantissa += 0x2000;}
            mantissa>>13
        } else { ((exponent as u32)<<10 | mantissa>>13) + u32::from(mantissa&0x1000 != 0) };
    let exponent = (packed>>10)&31; let mantissa = packed&1023;
    let value = if exponent == 0 {f32::from_bits((126<<23)+mantissa)-f32::from_bits(126<<23)}
        else {f32::from_bits((exponent+127-15)<<23 | mantissa<<13)};
    if sign == 0 {value} else {-value}
}
fn fast_cbrt(x: f32) -> f32 {
    let bits = u64::from(x.to_bits()) | if x.is_sign_negative() {1<<32} else {0};
    let mut estimate = f32::from_bits(0x2a510554_u32.wrapping_add((bits/3) as u32));
    for _ in 0..2 {estimate -= (estimate-x/(estimate*estimate))*(1./3.);}
    estimate
}
fn fast_out_slow_in(fraction: f32) -> f32 {
    if fraction <= 0. || fraction >= 1. {return fraction;}
    // Native Cardano solver specialized to the monotonic (.4,0,.2,1) curve:
    // its derivative has no real roots, so the discriminant is always positive.
    let f = fraction.max(f32::EPSILON);
    let (p0,p1,p2,p3) = (-f,0.4-f,0.2-f,1.-f);
    let d = f64::from(-p0)+3.*f64::from(p1-p2)+f64::from(p3);
    let a = 3.*(f64::from(p0)-2.*f64::from(p1)+f64::from(p2))/d;
    let b = 3.*f64::from(p1-p0)/d; let c = f64::from(p0)/d;
    let o3 = (3.*b-a*a)/9.; let q2 = (2.*a*a*a-9.*a*b+27.*c)/54.;
    let sd = (q2*q2+o3*o3*o3).sqrt();
    let u = fast_cbrt((-q2+sd) as f32); let v = fast_cbrt((q2+sd) as f32);
    let t = ((f64::from(u-v)-a/3.) as f32).clamp(0.,1.);
    (3.*(((1_f32/3.-1.)*t+1.)*t)*t).clamp(0.,1.)
}
