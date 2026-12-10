//! Main-window appearance. Insets belong to the dispatched root, not the display or a
//! child/editor. Reverb draws under transparent bars and paints the status protection last.
use crate::{bridge::{self, Error, Result}, dispatch, platform::Platform, window};
use jni::{JNIEnv, objects::{GlobalRef, JObject}, sys::{jint, jobject}};
use reverb_ui::{Appearance, Insets, Palette, Theme, Viewport};
use std::sync::{Arc, Mutex, OnceLock, atomic::{AtomicBool, Ordering}};

pub(crate) fn is_dark(mode: Theme, system_dark: bool) -> bool {
    match mode { Theme::System => system_dark, Theme::Light => false, Theme::Dark => true }
}

fn night(env: &mut JNIEnv<'_>, config: &JObject<'_>) -> Result<Option<bool>> {
    Ok(match env.get_field(config, "uiMode", "I")?.i()? & 0x30 {
        0x10 => Some(false), 0x20 => Some(true), _ => None,
    })
}

fn configuration_night(env: &mut JNIEnv<'_>, context: &JObject<'_>) -> Result<Option<bool>> {
    bridge::rust_frame(env, 8, |env| {
        let resources = env.call_method(context, "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
        let config = env.call_method(resources, "getConfiguration", "()Landroid/content/res/Configuration;", &[])?.l()?;
        night(env, &config)
    })
}

struct DisplayNight { context: GlobalRef, dark: AtomicBool }
static DISPLAY_NIGHT: OnceLock<Option<DisplayNight>> = OnceLock::new();

/// Once per process on Application's main thread. The overlay *context* has its own
/// default-display token; no window is added and no overlay permission is requested.
pub(crate) fn initialize_display_night(env: &mut JNIEnv<'_>, platform: &Platform) {
    if platform.sdk < 32 || DISPLAY_NIGHT.get().is_some() { return; }
    let observer = bridge::rust_frame(env, 24, |env| -> Result<DisplayNight> {
        let manager = platform.service(env, "display")?;
        let display = env.call_method(manager, "getDisplay", "(I)Landroid/view/Display;", &[0.into()])?.l()?;
        if display.is_null() { return Err(Error::Unavailable("default display unavailable".into())); }
        let context = env.call_method(platform.context.as_obj(), "createWindowContext",
            "(Landroid/view/Display;ILandroid/os/Bundle;)Landroid/content/Context;",
            &[(&display).into(), 2038.into(), (&JObject::null()).into()])?.l()?;
        let dark = configuration_night(env, &context)?
            .ok_or_else(|| Error::Unavailable("default display night mode unresolved".into()))?;
        let class = platform.class(env, "app.smallthingz.reverb.NativeDisplayNightCallback")?;
        let callback = env.new_object(class, "()V", &[])?;
        let retained = bridge::global(env, &context)?;
        env.call_method(&context, "registerComponentCallbacks", "(Landroid/content/ComponentCallbacks;)V", &[(&callback).into()])?;
        Ok(DisplayNight { context: retained, dark: AtomicBool::new(dark) })
    });
    let observer = match observer {
        Ok(value) => Some(value),
        Err(error) => {
            let message = bridge::describe_failure(env, "independent display night observation unavailable", &error);
            bridge::log(env, 5, &message);
            None
        }
    };
    let _ = DISPLAY_NIGHT.set(observer);
}

fn publish_night(env: &mut JNIEnv<'_>, observer: &DisplayNight, dark: Option<bool>) -> Result<()> {
    let Some(dark) = dark else { return Ok(()); }; // Keep last delivered value on an undefined mask.
    if observer.dark.swap(dark, Ordering::Relaxed) == dark { return Ok(()); }
    // One bad/stale host must not prevent the remaining windows from updating.
    for host in window::all() {
        crate::entry(env, "display night appearance", |env| host.refresh_appearance(env));
    }
    Ok(())
}

pub(crate) fn resample_display_night(env: &mut JNIEnv<'_>) -> Result<()> {
    if let Some(Some(observer)) = DISPLAY_NIGHT.get() {
        let dark = configuration_night(env, observer.context.as_obj())?;
        publish_night(env, observer, dark)?;
    }
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeDisplayNightCallback_onConfigurationChanged(
    mut env: JNIEnv<'_>, _receiver: JObject<'_>, config: JObject<'_>,
) {
    crate::entry(&mut env, "display configuration", |env| {
        if let Some(Some(observer)) = DISPLAY_NIGHT.get() {
            let dark = night(env, &config)?;
            publish_night(env, observer, dark)?;
        }
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeDisplayNightCallback_onLowMemory(
    _env: JNIEnv<'_>, _receiver: JObject<'_>,
) {
    // ComponentCallbacks requires this callback. No display-token resources can be retired.
}

/// Only call after a durable settings commit or serialized startup repair, never for a draft.
/// Platform rejection does not undo persisted Settings or skip recorder convergence.
pub(crate) fn apply_launch_theme(env: &mut JNIEnv<'_>, platform: &Platform, theme: Theme) {
    if platform.sdk < 32 { return; }
    let mode = if !matches!(DISPLAY_NIGHT.get(), Some(Some(_))) { 0 } else {
        match theme { Theme::System => 0, Theme::Light => 1, Theme::Dark => 2 }
    };
    if let Err(error) = bridge::rust_frame(env, 8, |env| -> Result<()> {
        let manager = platform.service(env, "uimode")?;
        env.call_method(manager, "setApplicationNightMode", "(I)V", &[mode.into()])?;
        Ok(())
    }) {
        let message = bridge::describe_failure(env, "unable to apply Android starting-window night mode", &error);
        bridge::log(env, 5, &message);
    }
}

pub(crate) fn configure_orientation(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<()> {
    bridge::rust_frame(env, 8, |env| {
        let resources = env.call_method(activity, "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
        let config = env.call_method(resources, "getConfiguration", "()Landroid/content/res/Configuration;", &[])?.l()?;
        let min_dp = env.get_field(config, "smallestScreenWidthDp", "I")?.i()?;
        let orientation = if min_dp >= 600 { -1 } else { 1 };
        env.call_method(activity, "setRequestedOrientation", "(I)V", &[orientation.into()])?;
        Ok(())
    })
}

pub(crate) fn bind_platform_theme(env: &mut JNIEnv<'_>, platform: &Platform, activity: &JObject<'_>, dark: bool) -> Result<()> {
    let name = if dark { "Theme.Reverb.Dark" } else { "Theme.Reverb.Light" };
    let theme = platform.resource(env, "style", name)?;
    env.call_method(activity, "setTheme", "(I)V", &[theme.into()])?;
    Ok(())
}

fn with_window<T>(env: &mut JNIEnv<'_>, activity: &JObject<'_>, f: impl FnOnce(&mut JNIEnv<'_>, &JObject<'_>, &JObject<'_>) -> Result<T>) -> Result<T> {
    bridge::rust_frame(env, 16, |env| {
        let window = env.call_method(activity, "getWindow", "()Landroid/view/Window;", &[])?.l()?;
        let decor = env.call_method(&window, "getDecorView", "()Landroid/view/View;", &[])?.l()?;
        f(env, &window, &decor)
    })
}

fn visibility(env: &mut JNIEnv<'_>, view: &JObject<'_>, mask: i32, bits: i32) -> Result<()> {
    let old = env.call_method(view, "getSystemUiVisibility", "()I", &[])?.i()?;
    let new = old & !mask | bits;
    if new != old { env.call_method(view, "setSystemUiVisibility", "(I)V", &[new.into()])?; }
    Ok(())
}

pub(crate) fn configure_window(env: &mut JNIEnv<'_>, activity: &JObject<'_>, sdk: i32) -> Result<()> {
    with_window(env, activity, |env, win, decor| {
        if sdk >= 30 {
            env.call_method(win, "setDecorFitsSystemWindows", "(Z)V", &[false.into()])?;
            // WindowCompat also keeps LAYOUT_STABLE until Android 14.
            if sdk < 35 { visibility(env, decor, 0x100, 0x100)?; }
        } else {
            visibility(env, decor, 0x700, 0x700)?; // LAYOUT_STABLE | LAYOUT_FULLSCREEN | LAYOUT_HIDE_NAVIGATION
        }
        for method in ["setStatusBarColor", "setNavigationBarColor"] {
            env.call_method(win, method, "(I)V", &[0.into()])?;
        }
        // Preserve Android's navigation contrast policy (notably three-button navigation).
        // The fixed, opaque AMOLED foreground is the status contrast authority.
        Ok(())
    })
}

/// Update only when the effective window palette changes. No application night override here.
pub(crate) fn apply_theme(env: &mut JNIEnv<'_>, platform: &Platform, activity: &JObject<'_>, dark: bool) -> Result<()> {
    bind_platform_theme(env, platform, activity, dark)?;
    with_window(env, activity, |env, win, decor| {
        if platform.sdk < 30 && !dark {
            // Legacy WindowInsetsControllerCompat must relinquish translucent navigation
            // before Android honors SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.
            env.call_method(win, "clearFlags", "(I)V", &[0x0800_0000.into()])?;
            env.call_method(win, "addFlags", "(I)V", &[i32::MIN.into()])?;
        }
        visibility(env, decor, 0x2010, if dark { 0 } else { 0x10 })?;
        if platform.sdk >= 30 {
            let controller = env.call_method(win, "getInsetsController", "()Landroid/view/WindowInsetsController;", &[])?.l()?;
            if !controller.is_null() {
                // APPEARANCE_LIGHT_STATUS_BARS (8) always clear; LIGHT_NAVIGATION_BARS (16)
                // means dark icons and therefore follows the window's selected light palette.
                let appearance = if dark { 0 } else { 16 };
                env.call_method(controller, "setSystemBarsAppearance", "(II)V", &[appearance.into(), 24.into()])?;
            }
        }
        let backdrop: i32 = if dark { 0xff000000u32 as i32 } else { 0xfff6f6f6u32 as i32 };
        let drawable = env.new_object("android/graphics/drawable/ColorDrawable", "(I)V", &[backdrop.into()])?;
        env.call_method(win, "setBackgroundDrawable", "(Landroid/graphics/drawable/Drawable;)V", &[(&drawable).into()])?;
        Ok(())
    })
}

struct ColorReader<'a, 'b> { resources: &'a JObject<'b> }
impl ColorReader<'_, '_> {
    fn color(&self, env: &mut JNIEnv<'_>, name: &str, fallback: u32) -> Result<u32> {
        Ok(self.optional_color(env, name)?.unwrap_or(fallback))
    }

    fn optional_color(&self, env: &mut JNIEnv<'_>, name: &str) -> Result<Option<u32>> {
        bridge::rust_frame(env, 8, |env| {
            let name = env.new_string(name)?;
            let kind = env.new_string("color")?;
            let package = env.new_string("android")?;
            let id = env.call_method(self.resources, "getIdentifier", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I",
                &[(&name).into(), (&kind).into(), (&package).into()])?.i()?;
            if id == 0 { return Ok(None); }
            Ok(Some(env.call_method(self.resources, "getColor", "(ILandroid/content/res/Resources$Theme;)I",
                &[id.into(), (&JObject::null()).into()])?.i()? as u32))
        })
    }

    fn palette(&self, env: &mut JNIEnv<'_>, sdk: i32, dark: bool) -> Result<Palette> {
        let mut p = if dark { Palette::DARK } else { Palette::LIGHT };
        // AMOLED menu uses the shared foreground with 4% neutral-white lift.
        if dark { p.popup = 0xff181818; }
        if sdk >= 34 {
            let suffix = if dark { "_dark" } else { "_light" };
            for (role, dst) in [
                ("primary", &mut p.primary), ("on_primary", &mut p.on_primary),
                ("primary_container", &mut p.primary_container), ("on_primary_container", &mut p.on_primary_container),
                ("secondary_container", &mut p.secondary), ("on_secondary_container", &mut p.on_secondary),
                ("tertiary", &mut p.tertiary), ("on_tertiary", &mut p.on_tertiary),
                ("on_surface", &mut p.ink), ("on_surface_variant", &mut p.muted),
                ("surface_container_highest", &mut p.surface_highest),
            ] {
                *dst = self.color(env, &format!("system_{role}{suffix}"), *dst)?;
            }
        } else if sdk >= 31 {
            let names = if dark {
                ["accent1_200", "accent1_800", "accent1_700", "accent1_100", "accent2_700",
                    "accent2_100", "accent3_200", "accent3_800", "neutral2_100", "neutral2_200"]
            } else {
                ["accent1_600", "accent1_0", "accent1_100", "accent1_900", "accent2_100",
                    "accent2_900", "accent3_600", "accent3_0", "neutral2_900", "neutral2_700"]
            };
            for (name, dst) in names.into_iter().zip([
                &mut p.primary, &mut p.on_primary, &mut p.primary_container, &mut p.on_primary_container,
                &mut p.secondary, &mut p.on_secondary, &mut p.tertiary, &mut p.on_tertiary, &mut p.ink, &mut p.muted,
            ]) {
                *dst = self.color(env, &format!("system_{name}"), *dst)?;
            }
            if dark {
                if let Some(base) = self.optional_color(env, "system_neutral2_600")? {
                    p.surface_highest = hct_tone_from_argb(base, 22.0);
                }
            } else {
                p.surface_highest = self.color(env, "system_neutral2_100", p.surface_highest)?;
            }
        }
        // Error and error-container roles remain the fixed baseline Palette values.
        if !dark { p.border = (p.ink & 0xffffff) | 0x24000000; }
        Ok(p)
    }
}

/*
 * Copyright 2021, 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Rust translation of Reverb native-ui graphics/hct default-frame subset:
 * Cam16Color, CamUtils, Frame, HCTSolver; original provenance in hct/SOURCE.md.
 * AndroidX Compose Material3 Android 1.4.0 sources.jar:
 * https://dl.google.com/dl/android/maven2/androidx/compose/material3/material3-android/1.4.0/material3-android-1.4.0-sources.jar
 * SHA256 3e3209422a382566a780e2c1410edd866e4474498098fdbcf942c690ade1ddaa.
 * CamUtils/Frame fork frameworks/base/core/java/com/android/internal/graphics/cam.
 * HCT algorithm by Tianguang Zhang, copied from libmonet/hct May 22, 2022.
 * Retains both Newton search and full boundary fallback, not the older Core CAM search.
 */
const CAM_WHITE: [f32; 3] = [95.047, 100.0, 108.883];
const CAM_FROM_XYZ: [[f32; 3]; 3] = [
    [0.401288, 0.650173, -0.051461],
    [-0.250268, 1.204414, 0.045854],
    [-0.002079, 0.048952, 0.953127],
];
const CAM_XYZ_FROM_SRGB: [[f64; 3]; 3] = [
    [0.41233895, 0.35762064, 0.18051042],
    [0.2126, 0.7152, 0.0722],
    [0.01932141, 0.11916382, 0.95034478],
];
const CAM_SRGB_FROM_XYZ: [[f64; 3]; 3] = [
    [3.2413774792388685, -1.5376652402851851, -0.49885366846268053],
    [-0.9691452513005321, 1.8758853451067872, 0.04156585616912061],
    [0.05562093689691305, -0.20395524564742123, 1.0571799111220335],
];
const HCT_DISCOUNT_FROM_LINRGB: [[f64; 3]; 3] = [
    [0.001200833568784504, 0.002389694492170889, 0.0002795742885861124],
    [0.0005891086651375999, 0.0029785502573438758, 0.0003270666104008398],
    [0.00010146692491640572, 0.0005364214359186694, 0.0032979401770712076],
];
const HCT_LINRGB_FROM_DISCOUNT: [[f64; 3]; 3] = [
    [1373.2198709594231, -1100.4251190754821, -7.278681089101213],
    [-271.815969077903, 559.6580465940733, -32.46047482791194],
    [1.9622899599665666, -57.173814538844006, 308.7233197812385],
];
const HCT_Y_FROM_LINRGB: [f64; 3] = [0.2126, 0.7152, 0.0722];
// Literal HCTSolver critical planes; preserve source values, not a regenerated curve.
const HCT_CRITICAL_PLANES: [f64; 255] = [
    0.015176349177441876, 0.045529047532325624, 0.07588174588720938, 0.10623444424209313,
    0.13658714259697685, 0.16693984095186062, 0.19729253930674434, 0.2276452376616281,
    0.2579979360165119, 0.28835063437139563, 0.3188300904430532, 0.350925934958123,
    0.3848314933096426, 0.42057480301049466, 0.458183274052838, 0.4976837250274023,
    0.5391024159806381, 0.5824650784040898, 0.6277969426914107, 0.6751227633498623,
    0.7244668422128921, 0.775853049866786, 0.829304845476233, 0.8848452951698498,
    0.942497089126609, 1.0022825574869039, 1.0642236851973577, 1.1283421258858297,
    1.1946592148522128, 1.2631959812511864, 1.3339731595349034, 1.407011200216447,
    1.4823302800086415, 1.5599503113873272, 1.6398909516233677, 1.7221716113234105,
    1.8068114625156377, 1.8938294463134073, 1.9832442801866852, 2.075074464868551,
    2.1693382909216234, 2.2660538449872063, 2.36523901573795, 2.4669114995532007,
    2.5710888059345764, 2.6777882626779785, 2.7870270208169257, 2.898822059350997,
    3.0131901897720907, 3.1301480604002863, 3.2497121605402226, 3.3718988244681087,
    3.4967242352587946, 3.624204428461639, 3.754355295633311, 3.887192587735158,
    4.022731918402185, 4.160988767090289, 4.301978482107941, 4.445716283538092,
    4.592217266055746, 4.741496401646282, 4.893568542229298, 5.048448422192488,
    5.20615066083972, 5.3666897647573375, 5.5300801301023865, 5.696336044816294,
    5.865471690767354, 6.037501145825082, 6.212438385869475, 6.390297286737924,
    6.571091626112461, 6.7548350853498045, 6.941541251256611, 7.131223617812143,
    7.323895587840543, 7.5195704746346665, 7.7182615035334345, 7.919981813454504,
    8.124744458384042, 8.332562408825165, 8.543448553206703, 8.757415699253682,
    8.974476575321063, 9.194643831691977, 9.417930041841839, 9.644347703669503,
    9.873909240696694, 10.106627003236781, 10.342513269534024, 10.58158024687427,
    10.8238400726681, 11.069304815507364, 11.317986476196008, 11.569896988756009,
    11.825048221409341, 12.083451977536606, 12.345119996613247, 12.610063955123938,
    12.878295467455942, 13.149826086772048, 13.42466730586372, 13.702830557985108,
    13.984327217668513, 14.269168601521828, 14.55736596900856, 14.848930523210871,
    15.143873411576273, 15.44220572664832, 15.743938506781891, 16.04908273684337,
    16.35764934889634, 16.66964922287304, 16.985093187232053, 17.30399201960269,
    17.62635644741625, 17.95219714852476, 18.281524751807332, 18.614349837764564,
    18.95068293910138, 19.290534541298456, 19.633915083172692, 19.98083495742689,
    20.331304511189067, 20.685334046541502, 21.042933821039977, 21.404114048223256,
    21.76888489811322, 22.137256497705877, 22.50923893145328, 22.884842241736916,
    23.264076429332462, 23.6469514538663, 24.033477234264016, 24.42366364919083,
    24.817520537484558, 25.21505769858089, 25.61628489293138, 26.021211842414342,
    26.429848230738664, 26.842203703840827, 27.258287870275353, 27.678110301598522,
    28.10168053274597, 28.529008062403893, 28.96010235337422, 29.39497283293396,
    29.83362889318845, 30.276079891419332, 30.722335150426627, 31.172403958865512,
    31.62629557157785, 32.08401920991837, 32.54558406207592, 33.010999283389665,
    33.4802739966603, 33.953417292456834, 34.430438229418264, 34.911345834551085,
    35.39614910352207, 35.88485700094671, 36.37747846067349, 36.87402238606382,
    37.37449765026789, 37.87891309649659, 38.38727753828926, 38.89959975977785,
    39.41588851594697, 39.93615253289054, 40.460400508064545, 40.98864111053629,
    41.520882981230194, 42.05713473317016, 42.597404951718396, 43.141702194811224,
    43.6900349931913, 44.24241185063697, 44.798841244188324, 45.35933162437017,
    45.92389141541209, 46.49252901546552, 47.065252796817916, 47.64207110610409,
    48.22299226451468, 48.808024568002054, 49.3971762874833, 49.9904556690408,
    50.587870934119984, 51.189430279724725, 51.79514187861014, 52.40501387947288,
    53.0190544071392, 53.637271562750364, 54.259673423945976, 54.88626804504493,
    55.517063457223934, 56.15206766869424, 56.79128866487574, 57.43473440856916,
    58.08241284012621, 58.734331877617365, 59.39049941699807, 60.05092333227251,
    60.715611475655585, 61.38457167773311, 62.057811747619894, 62.7353394731159,
    63.417162620860914, 64.10328893648692, 64.79372614476921, 65.48848194977529,
    66.18756403501224, 66.89098006357258, 67.59873767827808, 68.31084450182222,
    69.02730813691093, 69.74813616640164, 70.47333615344107, 71.20291564160104,
    71.93688215501312, 72.67524319850172, 73.41800625771542, 74.16517879925733,
    74.9167682708136, 75.67278210128072, 76.43322770089146, 77.1981124613393,
    77.96744375590167, 78.74122893956174, 79.51947534912904, 80.30219030335869,
    81.08938110306934, 81.88105503125999, 82.67721935322541, 83.4778813166706,
    84.28304815182372, 85.09272707154808, 85.90692527145302, 86.72564993000343,
    87.54890820862819, 88.3767072518277, 89.2090541872801, 90.04595612594655,
    90.88742016217518, 91.73345337380438, 92.58406282226491, 93.43925555268066,
    94.29903859396902, 95.16341895893969, 96.03240364439274, 96.9059996312159,
    97.78421388448044, 98.6670533535366, 99.55452497210776,
];

// Kotlin/JVM Float transcendental functions widen the arguments, then narrow the
// result. Ordinary Float operations below stay f32; do not fuse/reassociate them.
fn cam_pow(base: f32, exponent: f32) -> f32 { (base as f64).powf(exponent as f64) as f32 }
fn cam_sqrt(value: f32) -> f32 { (value as f64).sqrt() as f32 }
fn cam_dot(a: [f32; 3], b: [f32; 3]) -> f32 { a[0] * b[0] + a[1] * b[1] + a[2] * b[2] }
fn hct_dot(a: [f64; 3], b: [f64; 3]) -> f64 { a[0] * b[0] + a[1] * b[1] + a[2] * b[2] }
fn hct_sign(value: f64) -> f64 { if value < 0.0 { -1.0 } else if value == 0.0 { 0.0 } else { 1.0 } }
fn cam_sign(value: f32) -> f32 {
    if value == 0.0 || value.is_nan() { value } else if value < 0.0 { -1.0 } else { 1.0 }
}
fn hct_y_from_lstar(lstar: f64) -> f64 {
    if lstar > 8.0 { ((lstar + 16.0) / 116.0).powf(3.0) * 100.0 }
    else { lstar / (24389.0 / 27.0) * 100.0 }
}
fn cam_linearized(channel: u32) -> f32 {
    let normalized = channel as f32 / 255.0;
    if normalized <= 0.04045 { normalized / 12.92 * 100.0 }
    else { cam_pow((normalized + 0.055) / 1.055, 2.4) * 100.0 }
}
fn hct_delinearized(channel: f64) -> f64 {
    let normalized = channel / 100.0;
    let value = if normalized <= 0.0031308 { normalized * 12.92 }
        else { 1.055 * normalized.powf(1.0 / 2.4) - 0.055 };
    value * 255.0
}
fn hct_argb_from_linrgb(rgb: [f64; 3]) -> u32 {
    // Math.round for positive channels; every negative result clamps to zero.
    let [r, g, b] = rgb.map(|v| hct_delinearized(v).round().clamp(0.0, 255.0) as u32);
    0xff000000 | (r << 16) | (g << 8) | b
}
fn hct_argb_from_lstar(lstar: f64) -> u32 {
    let fy = (lstar + 16.0) / 116.0;
    let kappa = 24389.0 / 27.0;
    let epsilon = 216.0 / 24389.0;
    let y = if lstar > 8.0 { fy * fy * fy } else { lstar / kappa };
    let x = if fy * fy * fy > epsilon { fy * fy * fy } else { lstar / kappa };
    let z = if fy * fy * fy > epsilon { fy * fy * fy } else { lstar / kappa };
    let xyz = [x * CAM_WHITE[0] as f64, y * CAM_WHITE[1] as f64, z * CAM_WHITE[2] as f64];
    hct_argb_from_linrgb(CAM_SRGB_FROM_XYZ.map(|row| hct_dot(row, xyz)))
}

struct CamFrame { n: f32, aw: f32, nbb: f32, ncb: f32, c: f32, nc: f32, rgb_d: [f32; 3], fl: f32, z: f32 }
fn cam_default_frame() -> &'static CamFrame {
    static FRAME: OnceLock<CamFrame> = OnceLock::new();
    FRAME.get_or_init(|| {
        let adapting = (200.0_f64 / std::f64::consts::PI * hct_y_from_lstar(50.0) / 100.0) as f32;
        let rgb_w = CAM_FROM_XYZ.map(|row| cam_dot(CAM_WHITE, row));
        let f = 0.8_f32 + 2.0_f32 / 10.0;
        let amount = (f - 0.9) * 10.0;
        let c = (1.0 - amount) * 0.59 + amount * 0.69;
        let d = (f * (1.0 - (1.0 / 3.6) * (((-adapting - 42.0) / 92.0) as f64).exp() as f32)).clamp(0.0, 1.0);
        let rgb_d = rgb_w.map(|w| d * (100.0 / w) + 1.0 - d);
        let k = 1.0 / (5.0 * adapting + 1.0);
        let k4 = k * k * k * k;
        let k4f = 1.0 - k4;
        let fl = k4 * adapting + 0.1 * k4f * k4f * (5.0 * adapting as f64).cbrt() as f32;
        let n = hct_y_from_lstar(50.0) as f32 / CAM_WHITE[1];
        let z = 1.48 + cam_sqrt(n);
        let nbb = 0.725 / cam_pow(n, 0.2);
        let rgb_a: [f32; 3] = std::array::from_fn(|i| {
            let af = cam_pow(fl * rgb_d[i] * rgb_w[i] / 100.0, 0.42);
            400.0 * af / (af + 27.13)
        });
        let aw = (2.0 * rgb_a[0] + rgb_a[1] + 0.05 * rgb_a[2]) * nbb;
        CamFrame { n, aw, nbb, ncb: nbb, c, nc: f, rgb_d, fl, z }
    })
}

fn cam_hue_chroma(argb: u32) -> (f32, f32) {
    let frame = cam_default_frame();
    let linear = [cam_linearized((argb >> 16) & 255) as f64,
        cam_linearized((argb >> 8) & 255) as f64, cam_linearized(argb & 255) as f64];
    // CamUtils accumulates XYZ in Double, then narrows each component to Float.
    let xyz = CAM_XYZ_FROM_SRGB.map(|row| hct_dot(linear, row) as f32);
    let adapted: [f32; 3] = std::array::from_fn(|i| {
        let discounted = frame.rgb_d[i] * cam_dot(xyz, CAM_FROM_XYZ[i]);
        let af = cam_pow(frame.fl * discounted.abs() / 100.0, 0.42);
        cam_sign(discounted) * 400.0 * af / (af + 27.13)
    });
    let [r, g, b] = adapted;
    let a = (11.0 * r + -12.0 * g + b) / 11.0;
    let yellow_blue = (r + g - 2.0 * b) / 9.0;
    let u = (20.0 * r + 20.0 * g + 21.0 * b) / 20.0;
    let p2 = (40.0 * r + 20.0 * g + b) / 20.0;
    let atan = (yellow_blue as f64).atan2(a as f64) as f32;
    let degrees = atan * 180.0 / std::f32::consts::PI;
    let hue = if degrees < 0.0 { degrees + 360.0 } else if degrees >= 360.0 { degrees - 360.0 } else { degrees };
    let ac = p2 * frame.nbb;
    let j = 100.0 * cam_pow(ac / frame.aw, frame.c * frame.z);
    let hue_prime = if (hue as f64) < 20.14 { hue + 360.0 } else { hue };
    let hue_angle = hue_prime * std::f32::consts::PI / 180.0 + 2.0;
    let e_hue = 0.25 * ((hue_angle as f64).cos() as f32 + 3.8);
    let p1 = 50000.0 / 13.0 * e_hue * frame.nc * frame.ncb;
    let t = p1 * cam_sqrt(a * a + yellow_blue * yellow_blue) / (u + 0.305);
    let alpha = cam_pow(t, 0.9) * cam_pow(1.64 - cam_pow(0.29, frame.n), 0.73);
    (hue, alpha * cam_sqrt(j / 100.0))
}

fn hct_adapt(component: f64) -> f64 {
    let af = component.abs().powf(0.42);
    hct_sign(component) * 400.0 * af / (af + 27.13)
}
fn hct_inverse_adapt(adapted: f64) -> f64 {
    let magnitude = adapted.abs();
    let base = (27.13 * magnitude / (400.0 - magnitude)).max(0.0);
    hct_sign(adapted) * base.powf(1.0 / 0.42)
}
fn hct_hue_of(rgb: [f64; 3]) -> f64 {
    let [r, g, b] = HCT_DISCOUNT_FROM_LINRGB.map(|row| hct_adapt(hct_dot(rgb, row)));
    let a = (11.0 * r + -12.0 * g + b) / 11.0;
    let yellow_blue = (r + g - 2.0 * b) / 9.0;
    yellow_blue.atan2(a)
}
fn hct_sanitize_radians(angle: f64) -> f64 {
    (angle + std::f64::consts::PI * 8.0) % (std::f64::consts::PI * 2.0)
}
fn hct_cyclic(a: f64, b: f64, c: f64) -> bool {
    hct_sanitize_radians(b - a) < hct_sanitize_radians(c - a)
}
fn hct_set_coordinate(source: [f64; 3], coordinate: f64, target: [f64; 3], axis: usize) -> [f64; 3] {
    let t = if target[axis] == source[axis] { target[axis] }
        else { (coordinate - source[axis]) / (target[axis] - source[axis]) };
    std::array::from_fn(|i| source[i] + (target[i] - source[i]) * t)
}
fn hct_nth_vertex(y: f64, n: usize) -> [f64; 3] {
    let [kr, kg, kb] = HCT_Y_FROM_LINRGB;
    let a = if n % 4 <= 1 { 0.0 } else { 100.0 };
    let b = if n % 2 == 0 { 0.0 } else { 100.0 };
    let (value, vertex) = if n < 4 {
        let r = (y - a * kg - b * kb) / kr;
        (r, [r, a, b])
    } else if n < 8 {
        let g = (y - b * kr - a * kb) / kg;
        (g, [b, g, a])
    } else {
        let blue = (y - a * kr - b * kg) / kb;
        (blue, [a, b, blue])
    };
    if (0.0..=100.0).contains(&value) { vertex } else { [-1.0; 3] }
}
fn hct_bisect_segment(y: f64, target_hue: f64) -> [[f64; 3]; 2] {
    let mut left = [-1.0; 3];
    let mut right = left;
    let (mut left_hue, mut right_hue) = (0.0, 0.0);
    let (mut initialized, mut uncut) = (false, true);
    for n in 0..12 {
        let mid = hct_nth_vertex(y, n);
        if mid[0] < 0.0 { continue; }
        let mid_hue = hct_hue_of(mid);
        if !initialized {
            left = mid; right = mid; left_hue = mid_hue; right_hue = mid_hue;
            initialized = true;
            continue;
        }
        if uncut || hct_cyclic(left_hue, mid_hue, right_hue) {
            uncut = false;
            if hct_cyclic(left_hue, target_hue, mid_hue) { right = mid; right_hue = mid_hue; }
            else { left = mid; left_hue = mid_hue; }
        }
    }
    [left, right]
}
fn hct_plane_below(x: f64) -> i32 { (x - 0.5).floor() as i32 }
fn hct_plane_above(x: f64) -> i32 { (x - 0.5).ceil() as i32 }
fn hct_bisect_limit(y: f64, target_hue: f64) -> u32 {
    let [mut left, mut right] = hct_bisect_segment(y, target_hue);
    let mut left_hue = hct_hue_of(left);
    for axis in 0..3 {
        if left[axis] == right[axis] { continue; }
        // Endpoints deliberately remain signed: valid outer planes are -1 and 255.
        let (mut l_plane, mut r_plane) = if left[axis] < right[axis] {
            (hct_plane_below(hct_delinearized(left[axis])), hct_plane_above(hct_delinearized(right[axis])))
        } else {
            (hct_plane_above(hct_delinearized(left[axis])), hct_plane_below(hct_delinearized(right[axis])))
        };
        for _ in 0..8 {
            if ((r_plane - l_plane) as f64).abs() <= 1.0 { break; }
            let m_plane = ((l_plane + r_plane) as f64 / 2.0).floor() as i32;
            let mid = hct_set_coordinate(left, HCT_CRITICAL_PLANES[m_plane as usize], right, axis);
            let mid_hue = hct_hue_of(mid);
            if hct_cyclic(left_hue, target_hue, mid_hue) { right = mid; r_plane = m_plane; }
            else { left = mid; left_hue = mid_hue; l_plane = m_plane; }
        }
    }
    hct_argb_from_linrgb(std::array::from_fn(|i| (left[i] + right[i]) / 2.0))
}
fn hct_find_result_by_j(hue: f64, chroma: f64, y: f64) -> u32 {
    let mut j = y.sqrt() * 11.0;
    let frame = cam_default_frame();
    let t_inner = 1.0 / (1.64 - 0.29_f64.powf(frame.n as f64)).powf(0.73);
    let e_hue = 0.25 * ((hue + 2.0).cos() + 3.8);
    let p1 = e_hue * (50000.0 / 13.0) * frame.nc as f64 * frame.ncb as f64;
    let (h_sin, h_cos) = (hue.sin(), hue.cos());
    for round in 0..5 {
        let normalized = j / 100.0;
        let alpha = if chroma == 0.0 || j == 0.0 { 0.0 } else { chroma / normalized.sqrt() };
        let t = (alpha * t_inner).powf(1.0 / 0.9);
        let ac_exponent = 1.0 / frame.c as f64 / frame.z as f64;
        let ac = frame.aw as f64 * normalized.powf(ac_exponent);
        let p2 = ac / frame.nbb as f64;
        let gamma = 23.0 * (p2 + 0.305) * t / (23.0 * p1 + 11.0 * t * h_cos + 108.0 * t * h_sin);
        let a = gamma * h_cos;
        let b = gamma * h_sin;
        let scaled = [hct_inverse_adapt((460.0 * p2 + 451.0 * a + 288.0 * b) / 1403.0),
            hct_inverse_adapt((460.0 * p2 - 891.0 * a - 261.0 * b) / 1403.0),
            hct_inverse_adapt((460.0 * p2 - 220.0 * a - 6300.0 * b) / 1403.0)];
        let [r, g, b] = HCT_LINRGB_FROM_DISCOUNT.map(|row| hct_dot(scaled, row));
        if r < 0.0 || g < 0.0 || b < 0.0 { return 0; }
        let fnj = hct_dot(HCT_Y_FROM_LINRGB, [r, g, b]);
        if fnj <= 0.0 { return 0; }
        if round == 4 || (fnj - y).abs() < 0.002 {
            if r > 100.01 || g > 100.01 || b > 100.01 { return 0; }
            return hct_argb_from_linrgb([r, g, b]);
        }
        j -= (fnj - y) * j / (2.0 * fnj);
    }
    0 // Failure sentinel is transparent zero, never opaque black.
}
fn hct_solve(hue: f64, chroma: f64, lstar: f64) -> u32 {
    if chroma < 0.0001 || lstar < 0.0001 || lstar > 99.9999 { return hct_argb_from_lstar(lstar); }
    let mut degrees = hue % 360.0;
    if degrees < 0.0 { degrees += 360.0; }
    // libcore Math.java at android-{12.0.0,12.1.0,13.0.0}_r1 uses this multiply,
    // not the old divide-by-180 then multiply-by-PI Math.toRadians implementation.
    let radians = degrees * 0.017453292519943295_f64;
    let y = hct_y_from_lstar(lstar);
    let exact = hct_find_result_by_j(radians, chroma, y);
    if exact != 0 { exact } else { hct_bisect_limit(y, radians) }
}
fn hct_tone_from_argb(argb: u32, lstar: f32) -> u32 {
    let (hue, chroma) = cam_hue_chroma(argb);
    hct_solve(hue as f64, chroma as f64, lstar as f64)
}

pub(crate) fn system_dark(env: &mut JNIEnv<'_>, context: &JObject<'_>) -> Result<bool> {
    Ok(match DISPLAY_NIGHT.get() {
        Some(Some(observer)) => observer.dark.load(Ordering::Relaxed),
        _ => configuration_night(env, context)?.unwrap_or(false),
    })
}

pub(crate) fn read(env: &mut JNIEnv<'_>, platform: &Platform, activity: &JObject<'_>) -> Result<Appearance> {
    bridge::rust_frame(env, 16, |env| {
        let resources = env.call_method(activity, "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
        let colors = ColorReader { resources: &resources };
        Ok(Appearance { system_dark: system_dark(env, activity)?, light: colors.palette(env, platform.sdk, false)?,
            dark: colors.palette(env, platform.sdk, true)?, animator_scale: animator_scale(env, platform.sdk, activity)? })
    })
}

fn animator_scale(env: &mut JNIEnv<'_>, sdk: i32, context: &JObject<'_>) -> Result<f32> {
    if !env.call_static_method("android/animation/ValueAnimator", "areAnimatorsEnabled", "()Z", &[])?.z()? {
        return Ok(0.);
    }
    bridge::rust_frame(env, 8, |env| {
        let scale = if sdk >= 33 {
            env.call_static_method("android/animation/ValueAnimator", "getDurationScale", "()F", &[])?.f()?
        } else {
            let resolver = env.call_method(context, "getContentResolver", "()Landroid/content/ContentResolver;", &[])?.l()?;
            let key = env.new_string("animator_duration_scale")?;
            match env.call_static_method("android/provider/Settings$Global", "getFloat",
                "(Landroid/content/ContentResolver;Ljava/lang/String;F)F", &[(&resolver).into(), (&key).into(), 1f32.into()]) {
                Ok(value) => value.f()?,
                Err(jni::errors::Error::JavaException) => {
                    let denied = env.exception_occurred()?;
                    env.exception_clear()?;
                    if !env.is_instance_of(&denied, "java/lang/SecurityException")? {
                        env.throw(denied)?;
                        return Err(jni::errors::Error::JavaException.into());
                    }
                    // Optional Settings provider query. The public enablement result remains valid.
                    1.
                }
                Err(error) => return Err(error.into()),
            }
        };
        Ok(if scale.is_finite() { scale.max(0.) } else { 1. })
    })
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct Edges { left: i32, top: i32, right: i32, bottom: i32 }
impl Edges {
    fn union(self, rhs: Self) -> Self {
        Self { left: self.left.max(rhs.left), top: self.top.max(rhs.top),
            right: self.right.max(rhs.right), bottom: self.bottom.max(rhs.bottom) }
    }
    fn dp(self, density: f32) -> Insets {
        Insets { left: self.left as f32 / density, top: self.top as f32 / density,
            right: self.right as f32 / density, bottom: self.bottom as f32 / density }
    }
    fn remaining(self, consumed: Self) -> Self {
        Self { left: (self.left - consumed.left).max(0), top: (self.top - consumed.top).max(0),
            right: (self.right - consumed.right).max(0), bottom: (self.bottom - consumed.bottom).max(0) }
    }
    fn lerp(self, to: Self, t: f32) -> Self {
        Self { left: lerp_px(self.left, to.left, t), top: lerp_px(self.top, to.top, t),
            right: lerp_px(self.right, to.right, t), bottom: lerp_px(self.bottom, to.bottom, t) }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct Sources {
    bars_cutout: Edges, status: Edges, incident_header: Edges, ime: Edges,
    about_outer: Edges, navigation_bottom: i32,
}
fn lerp_px(from: i32, to: i32, t: f32) -> i32 { (from as f32 + (to - from) as f32 * t).round() as i32 }
const STATUS_BARS: i32 = 1;
const NAVIGATION_BARS: i32 = 2;
const CAPTION_BAR: i32 = 4;
const IME: i32 = 8;
const DISPLAY_CUTOUT: i32 = 128;

fn typed(env: &mut JNIEnv<'_>, insets: &JObject<'_>, method: &str, types: i32) -> Result<Edges> {
    let value = env.call_method(insets, method, "(I)Landroid/graphics/Insets;", &[types.into()])?.l()?;
    Ok(Edges { left: env.get_field(&value, "left", "I")?.i()?.max(0), top: env.get_field(&value, "top", "I")?.i()?.max(0),
        right: env.get_field(&value, "right", "I")?.i()?.max(0), bottom: env.get_field(&value, "bottom", "I")?.i()?.max(0) })
}

fn decode_insets(env: &mut JNIEnv<'_>, sdk: i32, view: &JObject<'_>, insets: &JObject<'_>) -> Result<Sources> {
    bridge::rust_frame(env, 24, |env| {
        if sdk >= 30 {
            let bars = env.call_static_method("android/view/WindowInsets$Type", "systemBars", "()I", &[])?.i()?;
            return Ok(Sources { bars_cutout: typed(env, insets, "getInsets", bars | DISPLAY_CUTOUT)?,
                status: typed(env, insets, "getInsets", STATUS_BARS)?,
                incident_header: typed(env, insets, "getInsetsIgnoringVisibility", STATUS_BARS | CAPTION_BAR | DISPLAY_CUTOUT)?,
                ime: typed(env, insets, "getInsets", IME)?,
                about_outer: typed(env, insets, "getInsets", NAVIGATION_BARS | DISPLAY_CUTOUT)?,
                navigation_bottom: typed(env, insets, "getInsets", NAVIGATION_BARS)?.bottom });
        }
        let read = |env: &mut JNIEnv<'_>, obj: &JObject<'_>, name: &str| -> Result<i32> {
            Ok(env.call_method(obj, name, "()I", &[])?.i()?.max(0))
        };
        let system = Edges {
            left: read(env, insets, "getSystemWindowInsetLeft")?, top: read(env, insets, "getSystemWindowInsetTop")?,
            right: read(env, insets, "getSystemWindowInsetRight")?, bottom: read(env, insets, "getSystemWindowInsetBottom")?,
        };
        let root = env.call_method(view, "getRootWindowInsets", "()Landroid/view/WindowInsets;", &[])?.l()?;
        let stable = if root.is_null() { insets } else { &root };
        let stable_top = read(env, stable, "getStableInsetTop")?;
        let stable_bottom = read(env, stable, "getStableInsetBottom")?;
        let cutout = env.call_method(stable, "getDisplayCutout", "()Landroid/view/DisplayCutout;", &[])?.l()?;
        let cutout = if cutout.is_null() { Edges::default() } else {
            Edges { left: read(env, &cutout, "getSafeInsetLeft")?, top: read(env, &cutout, "getSafeInsetTop")?,
                right: read(env, &cutout, "getSafeInsetRight")?, bottom: read(env, &cutout, "getSafeInsetBottom")? }
        };
        let status = Edges { top: system.top, ..Edges::default() };
        // WindowInsetsCompat's pre-30 navigation role has no top edge; retain its
        // lateral navigation in landscape without importing status or keyboard padding.
        let navigation = Edges { top: 0, bottom: system.bottom.min(stable_bottom), ..system };
        let bars = navigation.union(status);
        let ime_bottom = if system.bottom > stable_bottom { system.bottom } else {
            // Public equivalent of the legacy visible-insets fallback for adjustPan. Do not
            // classify a nav-bar inset alone as IME. Compare in the same screen coordinates.
            let frame = env.new_object("android/graphics/Rect", "()V", &[])?;
            env.call_method(view, "getWindowVisibleDisplayFrame", "(Landroid/graphics/Rect;)V", &[(&frame).into()])?;
            let bottom = env.get_field(frame, "bottom", "I")?.i()?;
            let height = read(env, view, "getHeight")?;
            let occlusion = if bottom > 0 && height > 0 {
                location_y(env, view)?.saturating_add(height).saturating_sub(bottom).min(height)
            } else { 0 };
            if occlusion > stable_bottom { occlusion } else { 0 }
        };
        Ok(Sources { bars_cutout: bars.union(cutout), status,
            incident_header: cutout.union(Edges { top: stable_top.max(system.top), ..Edges::default() }),
            ime: Edges { bottom: ime_bottom, ..Edges::default() },
            about_outer: navigation.union(cutout), navigation_bottom: navigation.bottom })
    })
}

fn location_y(env: &mut JNIEnv<'_>, view: &JObject<'_>) -> Result<i32> {
    let location = env.new_int_array(2)?;
    env.call_method(view, "getLocationOnScreen", "([I)V", &[(&location).into()])?;
    let mut values = [0; 2];
    env.get_int_array_region(&location, 0, &mut values)?;
    Ok(values[1])
}

#[derive(Clone, Copy)]
struct LegacyAnimation { from: Sources, to: Sources, start: u64, duration: u64 }
impl LegacyAnimation {
    fn current(self, now: u64) -> (Sources, bool) {
        let t = (now.saturating_sub(self.start) as f32 / self.duration as f32).clamp(0., 1.);
        if t == 1. { return (self.to, false); }
        let eased = 1. - (1. - t) * (1. - t);
        let Self { from, to, .. } = self;
        (Sources { bars_cutout: from.bars_cutout.lerp(to.bars_cutout, eased), status: from.status.lerp(to.status, eased),
            // Ignoring visibility means this reserved header is not driven by bar animations.
            incident_header: to.incident_header, ime: from.ime.lerp(to.ime, eased),
            about_outer: from.about_outer.lerp(to.about_outer, eased),
            navigation_bottom: lerp_px(from.navigation_bottom, to.navigation_bottom, eased) }, true)
    }
}

struct RunningAnimation { reference: GlobalRef, started: bool }
#[derive(Default)]
struct InsetDelivery {
    visible: Sources, target: Option<Sources>, running: Vec<RunningAnimation>, generation: u64,
    legacy: Option<LegacyAnimation>, callback: Option<GlobalRef>,
    invalidated_status: Edges,
}

#[derive(Default)]
pub(crate) struct WindowInsetsState(Mutex<InsetDelivery>);

/// Independent window inset roles. A retained Home layer must not inherit a Settings
/// animation's IME padding, and an Incidents header must reserve a hidden caption bar.
pub(crate) struct LayoutInsets {
    pub system: Insets,
    pub safe_drawing: Insets,
    pub incident_header: Insets,
    pub panel_bottom: f32,
    pub navigation_bottom: f32,
    pub ime_bottom: f32,
    pub about_outer: Insets,
    pub about_status: Insets,
}

impl WindowInsetsState {
    pub(crate) fn clear(&self) {
        let mut state = self.0.lock().unwrap_or_else(|e| e.into_inner());
        let generation = state.generation.wrapping_add(1);
        *state = InsetDelivery { generation, ..InsetDelivery::default() };
    }

    pub(crate) fn layout_insets(&self, env: &mut JNIEnv<'_>, view: &JObject<'_>, height: i32, density: f32) -> Result<LayoutInsets> {
        let src = self.0.lock().unwrap_or_else(|e| e.into_inner()).visible;
        bridge::rust_frame(env, 16, |env| {
            let raw_bottom = src.bars_cutout.bottom.max(src.ime.bottom);
            let mut panel_bottom = raw_bottom;
            if src.ime.bottom > 0 && height > 0 && Platform::get()?.sdk >= 30 {
                // The default platform pan/resize policy may already avoid part of the window-
                // relative occlusion. Match Reverb's reference correction instead of padding twice.
                let context = env.call_method(view, "getContext", "()Landroid/content/Context;", &[])?.l()?;
                let service = env.new_string("window")?;
                let manager = env.call_method(context, "getSystemService",
                    "(Ljava/lang/String;)Ljava/lang/Object;", &[(&service).into()])?.l()?;
                if !manager.is_null() {
                    let metrics = env.call_method(manager, "getCurrentWindowMetrics", "()Landroid/view/WindowMetrics;", &[])?.l()?;
                    let bounds = env.call_method(metrics, "getBounds", "()Landroid/graphics/Rect;", &[])?.l()?;
                    if !env.call_method(&bounds, "isEmpty", "()Z", &[])?.z()? {
                        let window_bottom = env.get_field(bounds, "bottom", "I")?.i()?;
                        let protected_bottom = window_bottom.saturating_sub(raw_bottom);
                        panel_bottom = location_y(env, view)?.saturating_add(height)
                            .saturating_sub(protected_bottom).clamp(0, raw_bottom);
                    }
                }
            }
            Ok(LayoutInsets { system: src.bars_cutout.dp(density),
                safe_drawing: src.bars_cutout.union(src.ime).dp(density),
                incident_header: src.incident_header.dp(density), panel_bottom: panel_bottom as f32 / density,
                navigation_bottom: src.navigation_bottom as f32 / density, ime_bottom: src.ime.bottom as f32 / density,
                about_outer: src.about_outer.dp(density), about_status: src.status.remaining(src.about_outer).dp(density) })
        })
    }

    pub(crate) fn viewport(&self, env: &mut JNIEnv<'_>, view: &JObject<'_>, width: i32, height: i32, density: f32) -> Result<Viewport> {
        let direction = env.call_method(view, "getLayoutDirection", "()I", &[])?.i()?;
        let layout = self.layout_insets(env, view, height, density)?;
        Ok(Viewport { width: width.max(0) as f32 / density, height: height.max(0) as f32 / density,
            system: layout.system, ime_bottom: layout.ime_bottom,
            safe_drawing: layout.safe_drawing, incident_header: layout.incident_header,
            panel_bottom: layout.panel_bottom, navigation_bottom: layout.navigation_bottom,
            about_outer: layout.about_outer, about_status: layout.about_status,
            rtl: direction == 1 })
    }
}

pub(crate) fn install_insets_animation(env: &mut JNIEnv<'_>, platform: &Platform, view: &JObject<'_>, token: i64) -> Result<()> {
    if platform.sdk < 30 { return Ok(()); }
    let Some(host) = window::from_view(env, view)? else { return Ok(()); };
    if host.token != token { return Err(Error::Invalid("inset callback window mismatch".into())); }
    if host.appearance.0.lock().unwrap_or_else(|e| e.into_inner()).callback.is_some() { return Ok(()); }
    bridge::rust_frame(env, 12, |env| {
        let class = platform.class(env, "app.smallthingz.reverb.NativeInsetsAnimation")?;
        let callback = env.new_object(class, "(I)V", &[0.into()])?; // DISPATCH_MODE_STOP
        env.set_field(&callback, "token", "J", token.into())?;
        let reference = bridge::global(env, &callback)?;
        let identity = reference.as_obj().as_raw();
        {
            let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
            state.callback = Some(reference.clone());
        }
        if let Err(error) = env.call_method(view, "setWindowInsetsAnimationCallback",
            "(Landroid/view/WindowInsetsAnimation$Callback;)V", &[(&callback).into()]) {
            let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
            // Keep the local GlobalRef alive across the setter/rollback so clear/reinstall
            // cannot recycle its handle. Compare without JNI while an exception is pending.
            if state.callback.as_ref().is_some_and(|value| value.as_obj().as_raw() == identity) { state.callback = None; }
            return Err(error.into());
        }
        Ok(())
    })
}

fn animation_host(env: &mut JNIEnv<'_>, receiver: &JObject<'_>) -> Result<Option<Arc<window::Window>>> {
    let Some(candidate) = window::get(env.get_field(receiver, "token", "J")?.j()?) else { return Ok(None); };
    let Some(host) = window::from_view(env, candidate.view.as_obj())? else { return Ok(None); };
    if !env.call_method(host.view.as_obj(), "isAttachedToWindow", "()Z", &[])?.z()? { return Ok(None); }
    let current = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner()).callback.clone();
    // clear() retires this exact Java callback. A delayed prepare/progress/end cannot
    // revive it while detached or mutate the replacement installed on the next attach.
    let Some(current) = current else { return Ok(None); };
    if !env.is_same_object(current.as_obj(), receiver)? { return Ok(None); }
    Ok(Some(host))
}

fn consumed<'a>(env: &mut JNIEnv<'a>, sdk: i32, insets: &JObject<'_>) -> Result<JObject<'a>> {
    if sdk >= 30 { return Ok(env.get_static_field("android/view/WindowInsets", "CONSUMED", "Landroid/view/WindowInsets;")?.l()?); }
    let mut value = env.new_local_ref(insets)?;
    for method in ["consumeDisplayCutout", "consumeSystemWindowInsets", "consumeStableInsets"] {
        value = env.call_method(value, method, "()Landroid/view/WindowInsets;", &[])?.l()?;
    }
    Ok(value)
}

fn publish_insets(env: &mut JNIEnv<'_>, host: &window::Window) -> Result<()> {
    let dirty_status = {
        let state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
        (state.visible.status != state.invalidated_status).then_some((state.generation, state.visible.status))
    };
    // A status strip can change while caption/cutout keep every scene inset equal.
    // Invalidate that foreground independently; unchanged geometry remains reducer-free.
    let repaint = if let Some((generation, status)) = dirty_status {
        let result = env.call_method(host.view.as_obj(), "postInvalidateOnAnimation", "()V", &[])
            .map(|_| ()).map_err(Error::from);
        let result = bridge::normalize_pending(env, result);
        if result.is_ok() {
            let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
            if state.generation == generation { state.invalidated_status = status; }
        }
        result
    } else { Ok(()) };
    let layout = host.appearance_layout(env);
    let layout = bridge::normalize_pending(env, layout);
    combine_inset_effects(repaint, layout)
}

fn combine_inset_effects(first: Result<()>, next: Result<()>) -> Result<()> {
    match (first, next) {
        (Err(primary), Err(secondary)) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }),
        (Err(error), _) | (_, Err(error)) => Err(error),
        _ => Ok(()),
    }
}

fn legacy_frame(env: &mut JNIEnv<'_>, platform: &Platform, token: i64, generation: u64) -> Result<()> {
    dispatch::post(platform, env, 16, move |env| {
        let Some(host) = window::get(token) else { return Ok(()); };
        let now = Platform::uptime(env)?;
        let pending = {
            let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
            if state.generation != generation { return Ok(()); }
            let Some(animation) = state.legacy else { return Ok(()); };
            let (visible, pending) = animation.current(now);
            state.visible = visible;
            if !pending { state.legacy = None; }
            pending
        };
        let publication = publish_insets(env, &host);
        let rearm = if pending {
            Platform::get().and_then(|platform| legacy_frame(env, &platform, token, generation))
        } else { Ok(()) };
        combine_inset_effects(publication, bridge::normalize_pending(env, rearm))
    })?;
    Ok(())
}

fn apply_insets(env: &mut JNIEnv<'_>, platform: &Platform, host: &window::Window, src: Sources) -> Result<()> {
    let unchanged = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner()).target == Some(src);
    if unchanged { return publish_insets(env, host); }
    let sdk = platform.sdk;
    let now = Platform::uptime(env)?;
    let scale = if sdk < 30 { animator_scale(env, sdk, host.activity.as_obj())? } else { 1. };
    let (generation, relayout, legacy, missing_start) = {
        let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
        if state.target == Some(src) {
            drop(state);
            // Retry a failed status invalidation/geometry observation without advancing
            // generation, restarting the legacy curve, or queuing another frame chain.
            return publish_insets(env, host);
        }
        let from = state.legacy.map_or(state.visible, |animation| animation.current(now).0);
        let animate = sdk < 30 && scale > 0. && state.target.is_some_and(|old|
            old.bars_cutout != src.bars_cutout || old.ime != src.ime || old.status != src.status || old.about_outer != src.about_outer);
        state.generation = state.generation.wrapping_add(1);
        state.target = Some(src);
        let running = !state.running.is_empty();
        let missing_start = sdk == 30 && running && state.running.iter().all(|a| !a.started);
        state.legacy = animate.then(|| LegacyAnimation { from, to: src, start: now,
            duration: (160. * scale.clamp(0., 10.)).round().max(1.) as u64 });
        if !running {
            state.visible = state.legacy.map_or(src, |animation| animation.current(now).0);
        }
        (state.generation, !running, animate, missing_start)
    };
    let mut result = if relayout { publish_insets(env, host) } else { Ok(()) };
    if legacy {
        let rearm = legacy_frame(env, platform, host.token, generation);
        result = combine_inset_effects(result, bridge::normalize_pending(env, rearm));
    }
    if missing_start {
        let token = host.token;
        let recovery = dispatch::post(platform, env, 0, move |env| {
            let Some(host) = window::get(token) else { return Ok(()); };
            {
                let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
                if state.generation != generation || state.running.iter().any(|a| a.started) { return Ok(()); }
                state.running.clear();
                state.visible = src;
            }
            publish_insets(env, &host)
        }).map(|_| ());
        result = combine_inset_effects(result, bridge::normalize_pending(env, recovery));
    }
    result
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onApplyWindowInsets(
    mut env: JNIEnv<'_>, view: JObject<'_>, insets: JObject<'_>,
) -> jobject {
    crate::entry(&mut env, "window insets", |env| {
        let platform = Platform::get()?;
        let Some(host) = window::from_view(env, &view)? else { return Ok(None); };
        let source = decode_insets(env, platform.sdk, &view, &insets)?;
        apply_insets(env, &platform, &host, source)?;
        Ok(Some(consumed(env, platform.sdk, &insets)?.into_raw()))
    }).flatten().unwrap_or_else(|| insets.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInsetsAnimation_onPrepare(
    mut env: JNIEnv<'_>, receiver: JObject<'_>, animation: JObject<'_>,
) {
    crate::entry(&mut env, "prepare inset animation", |env| {
        let Some(host) = animation_host(env, &receiver)? else { return Ok(()); };
        let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
        for active in &state.running {
            if env.is_same_object(active.reference.as_obj(), &animation)? { return Ok(()); }
        }
        // Framework animations can overlap, but must never accumulate unbounded
        // retained objects when a broken producer omits its terminal callbacks.
        if state.running.len() >= 16 {
            return Err(Error::Unavailable("too many simultaneous inset animations".into()));
        }
        let reference = bridge::global(env, &animation)?;
        state.running.push(RunningAnimation { reference, started: false });
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInsetsAnimation_onStart(
    mut env: JNIEnv<'_>, receiver: JObject<'_>, animation: JObject<'_>, bounds: JObject<'_>,
) -> jobject {
    crate::entry(&mut env, "start inset animation", |env| {
        let Some(host) = animation_host(env, &receiver)? else { return Ok(()); };
        let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
        for active in &mut state.running {
            if env.is_same_object(active.reference.as_obj(), &animation)? { active.started = true; break; }
        }
        Ok(())
    });
    bounds.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInsetsAnimation_onProgress(
    mut env: JNIEnv<'_>, receiver: JObject<'_>, insets: JObject<'_>, _running: JObject<'_>,
) -> jobject {
    crate::entry(&mut env, "inset animation frame", |env| {
        let Some(host) = animation_host(env, &receiver)? else { return Ok(None); };
        let src = decode_insets(env, 30, host.view.as_obj(), &insets)?;
        {
            let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
            if !state.running.is_empty() { state.visible = src; }
        }
        // Unchanged frames still retry dirty status publication; layout itself skips equal
        // Viewports, and samples a moving pan origin without adopting an obsolete animation.
        publish_insets(env, &host)?;
        Ok(Some(consumed(env, 30, &insets)?.into_raw()))
    }).flatten().unwrap_or_else(|| insets.into_raw())
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInsetsAnimation_onEnd(
    mut env: JNIEnv<'_>, receiver: JObject<'_>, animation: JObject<'_>,
) {
    crate::entry(&mut env, "finish inset animation", |env| {
        let Some(host) = animation_host(env, &receiver)? else { return Ok(()); };
        {
            let mut state = host.appearance.0.lock().unwrap_or_else(|e| e.into_inner());
            let mut ended = None;
            for (index, active) in state.running.iter().enumerate() {
                if env.is_same_object(active.reference.as_obj(), &animation)? { ended = Some(index); break; }
            }
            if let Some(index) = ended {
                state.running.swap_remove(index);
                if let (true, Some(last)) = (state.running.is_empty(), state.target) { state.visible = last; }
            }
        }
        // Duplicate ends cannot mutate a newer animation but may retry a dirty foreground.
        publish_insets(env, &host)
    });
}

const GRAIN_GRACE_MS: u64 = 10_000;
const ACTIVITY_CALLBACK_SIG: &str = "(Landroid/app/Application$ActivityLifecycleCallbacks;)V";
#[derive(Clone, Copy)]
struct GrainGrace { generation: u64, deadline: u64, job: i64 }
#[derive(Default)]
struct GrainLifecycle {
    callback: Option<GlobalRef>, registered: bool,
    started: Vec<GlobalRef>, generation: u64, pending: Option<GrainGrace>,
    prewarmed: bool, coverage_uncertain: bool,
}
static GRAIN_LIFECYCLE: OnceLock<Mutex<GrainLifecycle>> = OnceLock::new();
fn grain_lifecycle() -> &'static Mutex<GrainLifecycle> {
    GRAIN_LIFECYCLE.get_or_init(|| Mutex::new(GrainLifecycle::default()))
}

fn appearance_main_thread(env: &mut JNIEnv<'_>) -> Result<()> {
    bridge::rust_frame(env, 8, |env| {
        let current = env.call_static_method("android/os/Looper", "myLooper", "()Landroid/os/Looper;", &[])?.l()?;
        let main = env.call_static_method("android/os/Looper", "getMainLooper", "()Landroid/os/Looper;", &[])?.l()?;
        if current.is_null() || main.is_null() || !env.is_same_object(current, main)? {
            return Err(Error::Invalid("appearance lifecycle requires the main looper".into()));
        }
        Ok(())
    })
}

/// Application.onCreate, synchronously on main before workers/first Activity.
/// Registers every Activity, not a reconstruction from the Main-window registry.
pub(crate) fn initialize_grain_lifecycle(env: &mut JNIEnv<'_>, platform: &Platform) -> Result<()> {
    appearance_main_thread(env)?;
    let existing = {
        let state = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner());
        if state.registered { return Ok(()); }
        state.callback.clone()
    };
    // A previous throwing registration may already have installed the callback.
    // Keep its exact owner until unregister succeeds, never register a duplicate.
    if let Some(callback) = existing {
        env.call_method(platform.context.as_obj(), "unregisterActivityLifecycleCallbacks",
            ACTIVITY_CALLBACK_SIG, &[callback.as_obj().into()])?;
        grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner()).callback = None;
    }
    bridge::rust_frame(env, 12, |env| {
        let class = platform.class(env, "app.smallthingz.reverb.NativeActivityLifecycleCallback")?;
        let callback = env.new_object(class, "()V", &[])?;
        let reference = bridge::global(env, &callback)?;
        grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner()).callback = Some(reference);
        let registered = env.call_method(platform.context.as_obj(), "registerActivityLifecycleCallbacks",
            ACTIVITY_CALLBACK_SIG, &[(&callback).into()]).map(|_| ()).map_err(Error::from);
        bridge::normalize_pending(env, registered)?;
        grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner()).registered = true;
        Ok(())
    })
}

fn grain_receiver(env: &mut JNIEnv<'_>, receiver: &JObject<'_>) -> Result<bool> {
    appearance_main_thread(env)?;
    let callback = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner()).callback.clone();
    match callback { Some(callback) => Ok(env.is_same_object(callback.as_obj(), receiver)?), None => Ok(false) }
}

fn grain_activity_started(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<bool> {
    let pending = {
        let mut state = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner());
        for owner in &state.started {
            if env.is_same_object(owner.as_obj(), activity)? { return Ok(false); }
        }
        if state.started.is_empty() { state.prewarmed = false; }
        state.generation = state.generation.wrapping_add(1);
        state.pending.take()
    };
    if let Some(pending) = pending { dispatch::cancel(pending.job); }
    // Cancel hidden-release authority before allocation or class lookup can fail.
    let retained = bridge::global(env, activity)?;
    grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner()).started.push(retained);
    Ok(true)
}

fn grain_activity_prewarm(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<()> {
    let platform = Platform::get()?;
    let main_activity = platform.class(env, "app.smallthingz.reverb.MainActivity")?;
    if env.is_instance_of(activity, &main_activity)? {
        let prewarm = {
            let mut state = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner());
            let prewarm = !state.prewarmed;
            state.prewarmed = true;
            prewarm
        };
        if prewarm { prepare_grain(platform); }
    }
    Ok(())
}

fn grain_activity_stopped(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<()> {
    let generation = {
        let mut state = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner());
        let mut index = None;
        for (i, owner) in state.started.iter().enumerate() {
            if env.is_same_object(owner.as_obj(), activity)? { index = Some(i); break; }
        }
        let Some(index) = index else { return Ok(()); }; // Duplicate stop/destroy cannot restart grace.
        state.started.swap_remove(index);
        if !state.started.is_empty() || state.coverage_uncertain { return Ok(()); }
        state.generation = state.generation.wrapping_add(1);
        state.generation
    };
    let deadline = Platform::uptime(env)?.saturating_add(GRAIN_GRACE_MS);
    schedule_grain_grace(env, generation, deadline)
}

fn schedule_grain_grace(env: &mut JNIEnv<'_>, generation: u64, deadline: u64) -> Result<()> {
    let platform = Platform::get()?;
    let delay = deadline.saturating_sub(Platform::uptime(env)?);
    let job = dispatch::post(&platform, env, delay, move |env| {
        appearance_main_thread(env)?;
        let current = {
            let state = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner());
            state.pending.is_some_and(|p| p.generation == generation && p.deadline == deadline) &&
                state.generation == generation && state.started.is_empty() && !state.coverage_uncertain
        };
        if !current { return Ok(()); }
        if Platform::uptime(env)? < deadline { return schedule_grain_grace(env, generation, deadline); }
        release_hidden_grain(Some(generation));
        Ok(())
    })?;
    let keep = {
        let mut state = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner());
        if state.generation == generation && state.started.is_empty() && !state.coverage_uncertain {
            // A pending grace means the main Handler actually accepted its timer.
            state.pending = Some(GrainGrace { generation, deadline, job });
            true
        } else { false }
    };
    if !keep { dispatch::cancel(job); }
    Ok(())
}

fn release_hidden_grain(expected: Option<u64>) {
    let job = {
        let mut state = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner());
        if !state.registered || state.coverage_uncertain || !state.started.is_empty() { return; }
        let Some(pending) = state.pending else { return; };
        if pending.generation != state.generation || expected.is_some_and(|g| pending.generation != g) { return; }
        state.pending = None;
        state.generation = state.generation.wrapping_add(1);
        state.prewarmed = false;
        pending.job
    };
    dispatch::cancel(job);
    retire_grain();
}

/// Application.onTrimMemory on main, independently of worker trim handling.
/// UI_HIDDEN=20 and running-pressure levels never shorten an armed hidden grace.
pub(crate) fn trim_grain_lifecycle(env: &mut JNIEnv<'_>, level: i32) -> Result<()> {
    appearance_main_thread(env)?;
    if level >= 40 { release_hidden_grain(None); }
    Ok(())
}

/// Application.onLowMemory on main. Like BACKGROUND, only an already-armed,
/// still-all-hidden interval may retire; no Activity pause is release authority.
pub(crate) fn low_memory_grain_lifecycle(env: &mut JNIEnv<'_>) -> Result<()> {
    appearance_main_thread(env)?;
    release_hidden_grain(None);
    Ok(())
}

fn grain_activity(env: &mut JNIEnv<'_>, receiver: &JObject<'_>, activity: &JObject<'_>, started: bool) -> Result<()> {
    let result = (|| {
        if !grain_receiver(env, receiver)? { return Ok(false); }
        if started { grain_activity_started(env, activity) } else { grain_activity_stopped(env, activity).map(|_| false) }
    })();
    let result = bridge::normalize_pending(env, result);
    if result.is_err() && started {
        // If an Activity could not be retained/identified, absence cannot be proven.
        // Preserve grain rather than release under an untracked visible Activity.
        let pending = {
            let mut state = grain_lifecycle().lock().unwrap_or_else(|e| e.into_inner());
            state.coverage_uncertain = true;
            state.generation = state.generation.wrapping_add(1);
            state.pending.take()
        };
        if let Some(pending) = pending { dispatch::cancel(pending.job); }
    }
    // Identity is already protected. An optional MainActivity classification/prewarm
    // failure must be reported without poisoning otherwise complete lifecycle coverage.
    if result? {
        let prewarm = grain_activity_prewarm(env, activity);
        bridge::normalize_pending(env, prewarm)?;
    }
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeActivityLifecycleCallback_onActivityStarted(
    mut env: JNIEnv<'_>, receiver: JObject<'_>, activity: JObject<'_>,
) { crate::entry(&mut env, "Activity grain start", |env| grain_activity(env, &receiver, &activity, true)); }
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeActivityLifecycleCallback_onActivityStopped(
    mut env: JNIEnv<'_>, receiver: JObject<'_>, activity: JObject<'_>,
) { crate::entry(&mut env, "Activity grain stop", |env| grain_activity(env, &receiver, &activity, false)); }
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeActivityLifecycleCallback_onActivityDestroyed(
    mut env: JNIEnv<'_>, receiver: JObject<'_>, activity: JObject<'_>,
) { crate::entry(&mut env, "Activity grain destroy", |env| grain_activity(env, &receiver, &activity, false)); }

// These mandatory interface notifications intentionally do not change the STARTED
// identity set. In particular PAUSED windows still protect grain used by their dialogs.
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeActivityLifecycleCallback_onActivityCreated(
    _env: JNIEnv<'_>, _receiver: JObject<'_>, _activity: JObject<'_>, _state: JObject<'_>,
) {}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeActivityLifecycleCallback_onActivitySaveInstanceState(
    _env: JNIEnv<'_>, _receiver: JObject<'_>, _activity: JObject<'_>, _state: JObject<'_>,
) {}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeActivityLifecycleCallback_onActivityResumed(
    _env: JNIEnv<'_>, _receiver: JObject<'_>, _activity: JObject<'_>,
) {}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeActivityLifecycleCallback_onActivityPaused(
    _env: JNIEnv<'_>, _receiver: JObject<'_>, _activity: JObject<'_>,
) {}

// Both standard phases share one reconstructible bitmap. Build away from the splash/main thread.
#[derive(Default)]
struct Grain { generation: u64, started: bool, shaders: Option<[GlobalRef; 2]> }
static GRAIN: OnceLock<Mutex<Grain>> = OnceLock::new();
fn grain() -> &'static Mutex<Grain> { GRAIN.get_or_init(|| Mutex::new(Grain::default())) }

pub(crate) fn prepare_grain(platform: Arc<Platform>) {
    let generation = {
        let mut state = grain().lock().unwrap_or_else(|e| e.into_inner());
        if state.started || state.shaders.is_some() { return; }
        state.generation = state.generation.wrapping_add(1);
        state.started = true;
        state.generation
    };
    let spawned = std::thread::Builder::new().name("reverb-ui-grain".into()).spawn(move || {
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| platform.with_env(|env| {
            let shaders = build_grain(env)?;
            {
                let mut state = grain().lock().unwrap_or_else(|e| e.into_inner());
                if state.generation != generation { return Ok(()); }
                state.shaders = Some(shaders);
            }
            dispatch::post(&platform, env, 0, move |env| {
                if grain().lock().unwrap_or_else(|e| e.into_inner()).generation != generation { return Ok(()); }
                for host in window::all() {
                    crate::entry(env, "invalidate prepared grain", |env| {
                        if window::from_view(env, host.view.as_obj())?.is_some() {
                            env.call_method(host.view.as_obj(), "invalidate", "()V", &[])?;
                        }
                        Ok(())
                    });
                }
                Ok(())
            })?;
            Ok(())
        })));
        match result {
            Ok(Ok(())) => {}
            Ok(Err(error)) => {
                retry_failed_grain(generation);
                crate::report_unexpected(&format!("UI grain: {error}"));
            }
            Err(payload) => {
                retry_failed_grain(generation);
                let detail = payload.downcast_ref::<String>().map(String::as_str)
                    .or_else(|| payload.downcast_ref::<&str>().copied()).unwrap_or("native panic");
                crate::report_unexpected(&format!("UI grain: {detail}"));
            }
        }
    });
    if let Err(error) = spawned {
        retry_failed_grain(generation);
        crate::report_unexpected(&format!("start UI grain: {error}"));
    }
}

fn retry_failed_grain(generation: u64) {
    let mut state = grain().lock().unwrap_or_else(|e| e.into_inner());
    // A retired worker cannot reset a newer attempt. Failure after bitmap publication
    // (e.g. a rejected invalidation post) must also preserve the already-ready shaders.
    if state.generation == generation && state.shaders.is_none() { state.started = false; }
}

/// Main-thread lifecycle owner must prove no started Activities and an armed last-stop
/// grace: release after 10s, or sooner on BACKGROUND (>=40)/low-memory. UI_HIDDEN alone
/// does not shorten that grace. Never recycle bitmaps still referenced by display lists.
pub(crate) fn retire_grain() {
    let mut state = grain().lock().unwrap_or_else(|e| e.into_inner());
    let generation = state.generation.wrapping_add(1);
    *state = Grain { generation, ..Grain::default() };
}

pub(crate) fn grain_shader(top_bar: bool) -> Option<GlobalRef> {
    grain().lock().unwrap_or_else(|e| e.into_inner()).shaders.as_ref().map(|r| r[usize::from(top_bar)].clone())
}

fn build_grain(env: &mut JNIEnv<'_>) -> Result<[GlobalRef; 2]> {
    const SIZE: i32 = 1024;
    const STRIP: i32 = 16;
    let config = env.get_static_field("android/graphics/Bitmap$Config", "ARGB_8888", "Landroid/graphics/Bitmap$Config;")?.l()?;
    let bitmap = env.call_static_method("android/graphics/Bitmap", "createBitmap", "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;",
        &[SIZE.into(), SIZE.into(), (&config).into()])?.l()?;
    env.call_method(&bitmap, "setDensity", "(I)V", &[0.into()])?;
    let transfer = env.new_int_array(SIZE * STRIP)?;
    let mut strip = vec![0; (SIZE * STRIP) as usize];
    let mut state = 0x5245_5642u32;
    for y in (0..SIZE).step_by(STRIP as usize) {
        for px in &mut strip {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            let sample = (state >> 1) % 26;
            *px = (((5 + sample % 13) << 24) | if sample < 13 { 0 } else { 0x00ff_ffff }) as jint;
        }
        env.set_int_array_region(&transfer, 0, &strip)?;
        env.call_method(&bitmap, "setPixels", "([IIIIIII)V",
            &[(&transfer).into(), 0.into(), SIZE.into(), 0.into(), y.into(), SIZE.into(), STRIP.into()])?;
    }
    let repeat = env.get_static_field("android/graphics/Shader$TileMode", "REPEAT", "Landroid/graphics/Shader$TileMode;")?.l()?;
    let shader = |env: &mut JNIEnv<'_>, seed: i32| -> Result<GlobalRef> {
        let value = env.new_object("android/graphics/BitmapShader",
            "(Landroid/graphics/Bitmap;Landroid/graphics/Shader$TileMode;Landroid/graphics/Shader$TileMode;)V",
            &[(&bitmap).into(), (&repeat).into(), (&repeat).into()])?;
        if seed != 0 {
            let matrix = env.new_object("android/graphics/Matrix", "()V", &[])?;
            let x = (seed * 37).rem_euclid(SIZE) as f32;
            let y = (seed * 61).rem_euclid(SIZE) as f32;
            env.call_method(&matrix, "setTranslate", "(FF)V", &[x.into(), y.into()])?;
            env.call_method(&value, "setLocalMatrix", "(Landroid/graphics/Matrix;)V", &[(&matrix).into()])?;
        }
        bridge::global(env, &value)
    };
    Ok([shader(env, 0)?, shader(env, 0x5a17)?])
}

pub(crate) fn paint_status_bar(env: &mut JNIEnv<'_>, canvas: &JObject<'_>, insets: &WindowInsetsState, width: i32, height: i32) -> Result<()> {
    let status = insets.0.lock().unwrap_or_else(|e| e.into_inner()).visible.status;
    if width <= 0 || height <= 0 || status == Edges::default() { return Ok(()); }
    let top = status.top.min(height);
    let bottom = (height - status.bottom).max(top);
    let left = status.left.min(width);
    let right = (width - status.right).max(left);
    let regions = [(0, 0, width, top), (0, bottom, width, height), (0, top, left, bottom), (right, top, width, bottom)];
    bridge::rust_frame(env, 12, |env| {
        let paint = env.new_object("android/graphics/Paint", "(I)V", &[7.into()])?;
        env.call_method(&paint, "setColor", "(I)V", &[(-16777216).into()])?;
        let draw = |env: &mut JNIEnv<'_>| -> Result<()> {
            for (left, top, right, bottom) in regions {
                if left < right && top < bottom {
                    env.call_method(canvas, "drawRect", "(FFFFLandroid/graphics/Paint;)V",
                        &[(left as f32).into(), (top as f32).into(), (right as f32).into(), (bottom as f32).into(), (&paint).into()])?;
                }
            }
            Ok(())
        };
        draw(env)?;
        if let Some(shader) = grain_shader(true) {
            env.call_method(&paint, "setShader", "(Landroid/graphics/Shader;)Landroid/graphics/Shader;", &[shader.as_obj().into()])?;
            draw(env)?;
        }
        Ok(())
    })
}
