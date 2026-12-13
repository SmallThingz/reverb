//! Compile a self-contained browser preview. No application data, server or JS.
//! Android and this preview share page chrome, insets and English resources.
#![forbid(unsafe_code)]

#[path = "demo/app.rs"]
mod app;

use reverb_ui::{layout::Frame, onboarding};
use std::fmt::Write;

const STRINGS: [&str; 2] = [
    include_str!("../../../app/src/main/res/values/strings.xml"),
    include_str!("../../../app/src/main/res/values/feature_strings.xml"),
];

// Only plain single-line strings. Reject new markup instead of injecting it.
fn text(name: &str) -> &'static str {
    let prefix = format!("<string name=\"{name}\">");
    let value = STRINGS
        .iter()
        .flat_map(|xml| xml.lines())
        .find_map(|line| line.trim().strip_prefix(&prefix)?.strip_suffix("</string>"))
        .unwrap_or_else(|| panic!("missing Android string: {name}"));
    assert!(
        !value.contains(['<', '\\', '%']),
        "expected plain text: {name}"
    );
    value
}

const IDS: [&str; 6] = [
    "permissions",
    "buffers",
    "audio",
    "home",
    "library",
    "settings",
];

fn model(page: usize, mic: bool, notifications: bool) -> i32 {
    // Storage already available, runtime notification permission required.
    let grants = 4 | 32 | i32::from(mic) | (i32::from(notifications) << 6);
    onboarding::chrome(grants | (1 << 20) | ((page as i32) << 12) | ((page as i32) << 14))
}

fn footer(page: usize) -> String {
    let chrome = model(page, false, false);
    let current = (chrome & 3) as usize;
    let label = match (chrome >> 2) & 3 {
        2 => text("onboarding_get_started"),
        _ => text("onboarding_continue"),
    };
    let back = text("onboarding_back");
    let previous = if chrome & 32 != 0 {
        format!("<a href='#{}'>{back}</a>", IDS[current - 1])
    } else {
        format!("<button disabled>{back}</button>")
    };
    let dots: String = (0..3)
        .map(|i| if i == current { "<b></b>" } else { "<i></i>" })
        .collect();
    let paint = if chrome & 16 != 0 { "primary" } else { "quiet" };
    format!(
        "<footer><div role='img' aria-label='Page {} of 3'>{dots}</div>
        <nav>{previous}<a href='#{}' class='{paint}'>{label}</a></nav></footer>",
        current + 1,
        IDS[current + 1]
    )
}

fn row(marker: &str, name: &str, control: &str) -> String {
    let title = text(&format!("onboarding_{name}_title"));
    let body = text(&format!("onboarding_{name}_body"));
    format!(
        "<label><span aria-hidden='true'>{marker}</span>
        <span>{title}<small>{body}</small></span><input type='checkbox' {control}></label>"
    )
}

fn render() -> String {
    // A CSS pixel plays the role of one dp. Obtain safe-area-independent
    // content margins from the same page placement rule as Android.
    let frame = Frame {
        width: 390,
        height: 844,
        density: 1.,
        left: 0,
        top: 0,
        right: 0,
        bottom: 0,
    };
    let origin = frame.slot(5, 86, 0, 0);
    let (x, y) = (origin >> 32, origin as i32);
    let mut html = format!("<!doctype html>
        <html lang='en'><meta charset='utf-8'><title>Reverb · UI preview</title>
        <meta name='viewport' content='width=device-width,initial-scale=1,viewport-fit=cover'>
        <meta http-equiv='Content-Security-Policy' content=\"default-src 'none'; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'\">
        <style>:root{{--x:{x}px;--y:{y}px}}{STYLE}");
    // Precompute the four permission poses. The browser merely selects the
    // matching color, without running permission or lifecycle callbacks.
    for mic in [false, true] {
        for notifications in [false, true] {
            let checked = |yes| if yes { ":checked" } else { ":not(:checked)" };
            let style = if model(0, mic, notifications) & 16 != 0 {
                PRIMARY
            } else {
                QUIET
            };
            writeln!(
                html,
                "#permissions:has(#mic{}):has(#notifications{}) nav a{{{style}}}",
                checked(mic),
                checked(notifications)
            )
            .unwrap();
        }
    }
    write!(
        html,
        ".primary{{{PRIMARY}}}.quiet{{{QUIET}}}{}{}</style><body><main>",
        app::STYLE,
        app::buffer_styles()
    )
    .unwrap();
    let pages = [
        (
            "onboarding_permissions_title",
            SHIELD,
            format!(
                "<p>{}</p><div class='group'>{}{}{}</div>",
                text("onboarding_permissions_body"),
                row("●", "microphone", "id='mic'"),
                row("N", "notifications", "id='notifications'"),
                row("B", "background", "")
            ),
        ),
        (
            "onboarding_title",
            ONE_SHOT,
            format!(
                "<div class='group switches'>{}{}{}{}</div><p>{}</p>",
                row(ONE_SHOT, "one_shot", "id='shot' role='switch' checked"),
                row(ONE_SHOT, "one_shot", "role='switch' checked disabled"),
                row(LOOP, "looping", "id='loop' role='switch' checked"),
                row(LOOP, "looping", "role='switch' checked disabled"),
                text("onboarding_order")
            ),
        ),
        (
            "recording_settings_title",
            EQ,
            format!(
                "<div class='group switches'>
            <label>{}<input role='switch' type='checkbox'></label>
            <label>{}<input role='switch' type='checkbox'></label></div>",
                text("output_compression"),
                text("silence_title")
            ),
        ),
    ];
    for (i, (title, icon, content)) in pages.into_iter().enumerate() {
        write!(
            html,
            "<section id='{}' tabindex='-1' aria-labelledby='h{i}'>
            <article>{icon}<h1 id='h{i}'>{}</h1>{content}</article>{}</section>",
            IDS[i],
            text(title),
            footer(i)
        )
        .unwrap();
    }
    html.push_str(&app::views());
    html.push_str("</main><aside>Preview only · No recording</aside></body></html>");
    html
}

fn main() {
    println!("{}", render());
}

// Inline linework uses the same 24-unit viewport as Reverb's native glyphs.
const SHIELD: &str = "<svg viewBox='0 0 24 24' aria-hidden='true'><path fill='currentColor' d='M12 2Q12 2 19 4.6Q20 5 20 6.5V11Q19.6 19.4 12 22Q4.4 19.4 4 11V6.5Q4 5 5 4.6Z M11 8V12A1 1 0 0 0 13 12V8A1 1 0 0 0 11 8 M11 16A1 1 0 1 0 13 16A1 1 0 1 0 11 16' fill-rule='evenodd'/></svg>";
const ONE_SHOT: &str = "<svg viewBox='0 0 24 24' aria-hidden='true'><path d='M5 5V19 M8.5 12H19 M15 8L19 12L15 16'/></svg>";
const LOOP: &str = "<svg viewBox='0 0 24 24' aria-hidden='true'><path d='M5 13V11Q5 5 11 5H15M12 2L15 5L12 8 M19 11V13Q19 19 13 19H9M12 16L9 19L12 22'/></svg>";
const EQ: &str = "<svg viewBox='0 0 24 24' aria-hidden='true'><path d='M4 10V14M8 7V17M12 3V21M16 7V17M20 10V14'/></svg>";

// NativeColorScheme fallback palettes, NativeDetailCardStyle and
// NativeOnboardingFooterRecipe. Browser text layout uses local fonts.
const PRIMARY: &str = "background:var(--accent);color:var(--on)";
const QUIET: &str = "background:var(--field);color:var(--ink)";
const STYLE: &str = r#"
:root{color-scheme:light dark;--accent:light-dark(#6750a4,#d0bcff);--on:light-dark(#fff,#381e72);
 --marker:light-dark(#eaddff,#4f378b);--glyph:light-dark(#21005d,#eaddff);--bg:light-dark(#fef7ff,#141218);
 --ink:light-dark(#1d1b20,#e6e0e9);--muted:light-dark(#49454f,#cac4d0);--field:light-dark(#ece6f0,#2b2930);
 --outline:light-dark(#79747e,#938f99);--dot:light-dark(#cac4d0,#49454f);--track:light-dark(#e6e0e9,#36343b)}
:root:has(#dark:checked){color-scheme:dark}
:root:has(#light:checked){color-scheme:light}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--ink);font:400 .875rem/1.25rem Roboto,system-ui,sans-serif;
 letter-spacing:.0156rem;display:flex;flex-direction:column;align-items:center;height:100vh;height:100dvh;
 padding:env(safe-area-inset-top) env(safe-area-inset-right) env(safe-area-inset-bottom) env(safe-area-inset-left)}
main{container-type:inline-size;width:min(100%,476px);flex:1;min-height:0;padding:var(--y) var(--x) 0}
section{display:none;height:100%;flex-direction:column;outline:none}
section:target,main:not(:has(:target)) #permissions{display:flex}
article{overflow:auto;flex:1;overscroll-behavior:contain;overflow-wrap:anywhere}
h1{font:400 1.75rem/2.25rem Roboto,system-ui,sans-serif;letter-spacing:0;margin:16px 0 24px}
svg{display:block;fill:none;stroke:currentColor;stroke-linecap:round;stroke-linejoin:round;stroke-width:2.2;
 width:40px;color:var(--accent)}
svg path[fill]{stroke:none}
p{margin:0 0 16px;color:var(--muted)}
.group+p{margin:18px 0 0}
.group{background:var(--field);border-radius:20px;overflow:hidden}
label{display:flex;align-items:center;gap:14px;padding:16px;cursor:pointer;
 font-size:1rem;font-weight:500;line-height:1.5rem;letter-spacing:.0094rem}
label+label{border-top:1px solid color-mix(in srgb,var(--ink) 14%,transparent)}
label>span:first-child{color:var(--glyph);background:var(--marker);border-radius:14px;min-width:44px;height:44px;display:grid;place-items:center}
label svg{width:22px;color:inherit}
small{display:block;margin-top:2px;color:var(--muted);font-size:.875rem;font-weight:400;line-height:1.25rem;letter-spacing:.0156rem}
input{appearance:none;flex:none;cursor:inherit;margin:0 0 0 auto;width:20px;height:20px;border:2px solid var(--muted);
 border-radius:100px;background:transparent;display:grid;place-items:center}
input:checked{background:var(--accent);border-color:var(--accent)}
input:checked:after{content:"";width:9px;height:5px;border:solid var(--on);border-width:0 0 2px 2px;transform:translateY(-1px) rotate(-45deg)}
.switches input{width:52px;height:32px;display:flex;align-items:center;background:var(--track);border-color:var(--outline)}
.switches input:after{content:"";margin-left:6px;width:16px;height:16px;border:0;background:var(--outline);border-radius:50%}
.switches input:checked{background:var(--accent);border-color:var(--accent)}
.switches input:checked:after{margin-left:22px;width:24px;height:24px;background:var(--on);transform:none}
label:has(input:disabled){cursor:default;opacity:.55}
.switches label:has(input:disabled){display:none}
/* The last enabled buffer cannot be switched off, even with the keyboard. */
#buffers:has(#loop:not(:checked)) label:has(#shot),#buffers:has(#shot:not(:checked)) label:has(#loop){display:none}
#buffers:has(#loop:not(:checked)) label:has(#shot)+label,#buffers:has(#shot:not(:checked)) label:has(#loop)+label{display:flex}
#buffers label:nth-child(2){border:0}
footer>div{display:flex;align-items:center;justify-content:center;gap:8px;height:8px;margin:16px 0 14px}
b,i{background:var(--dot);height:6px;width:6px;border-radius:8px}
b{width:18px;background:var(--accent)}
nav{display:flex;gap:10px}
nav>*{flex:1;min-height:48px;display:grid;place-items:center;text-decoration:none;border-radius:100px;
 padding:0 8px;font:500 .875rem/1.25rem Roboto,system-ui,sans-serif;color:var(--accent);background:none;border:none}
button:disabled{color:var(--muted)}
a:focus-visible,input:focus-visible{outline:3px solid var(--accent);outline-offset:3px}
a:active,label:active{filter:brightness(.9)}
aside{font-size:.75rem;text-align:center;color:var(--muted);padding:8px 4px}
@media(max-width:360px){label{padding:12px;gap:8px}}
@container(max-width:14rem){
 h1{font-size:min(1.75rem,15cqw);line-height:1.28}
 label{flex-wrap:wrap}
 label span+span{order:1;width:100%}
 #audio label{display:grid;grid-template-columns:1fr auto}
}
@media(max-width:290px){nav{flex-direction:column}}
@media(max-height:300px){body{height:auto}section{height:auto}}
@media(forced-colors:active){input,.switches input{appearance:auto}input:after{display:none}}
"#;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn offline_preview_contains_only_local_routes() {
        let page = render();
        for link in page.split("href='").skip(1) {
            let target = link.split('\'').next().unwrap().strip_prefix('#').unwrap();
            assert!(IDS.contains(&target) || target == "library-settings");
            assert_eq!(page.matches(&format!(" id='{target}'")).count(), 1);
        }
        assert_eq!(page.matches("<form").count(), 1);
        assert!(page.contains("<form method='dialog' autocomplete='off'>"));
        for blocked in [
            "<script", "<audio", " action=", "submit", "src=", "url(", "http://", "https://",
        ] {
            assert!(!page.contains(blocked));
        }
    }

    #[test]
    fn sample_flows_reach_each_screen_without_audio_or_submission() {
        let page = render();
        for id in IDS {
            assert!(page.contains(&format!("href='#{id}'")));
        }
        assert!(footer(2).contains("href='#home'"));
        assert!(page.contains("aria-label='Trim start in seconds'"));
        assert!(page.contains("max='221'"));
        assert_eq!(page.matches("<details name='recording'>").count(), 8);
        assert!(page.contains("form-action 'none'"));
        assert!(!page.contains("type='file'"));
    }

    #[test]
    fn permission_highlight_is_not_a_navigation_gate() {
        assert!(footer(0).contains("href='#buffers'"));
        assert!(footer(0).contains("<button disabled>Back"));
        assert!(footer(2).contains("Get started"));
        for a in [true, false] {
            for b in [true, false] {
                assert_eq!(model(0, a, b) & 16 != 0, a && b);
                assert_ne!(model(1, a, b) & 16, 0);
            }
        }
    }
}
