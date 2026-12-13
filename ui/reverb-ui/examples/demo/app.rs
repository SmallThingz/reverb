//! Settled Android views as local, declarative browser controls.
//! All recordings, sizes and seek samples are display fixtures only.
use super::{text, EQ, LOOP, ONE_SHOT, SHIELD};
use reverb_ui::{home, library_chrome as library, retention, seek, settings_chrome};
use std::fmt::Write;

const BACK: &str = "M20 12H4M11 5L4 12L11 19";
const GEAR: &str = "M10 2H14L15 5L17 6L20 5L22 9L19 11V13L22 15L20 19L17 18L15 19L14 22H10L9 19L7 18L4 19L2 15L5 13V11L2 9L4 5L7 6L9 5Z M15 12A3 3 0 1 1 9 12A3 3 0 1 1 15 12Z";
const FILE: &str =
    "M5 2H14L19 7V22H5Z M14 2V7H19 M12 17V10L15 11 M12 17A2 2 0 1 1 8 17A2 2 0 1 1 12 17";
const CHECK: &str = "M4 12L9 17L20 6";
const SAVE: &str = "M4 3H17L21 7V21H3V3Z M8 3V9H16V3 M14 15A2 2 0 1 1 10 15A2 2 0 1 1 14 15";
const RANGE: &str = "M4 4V20M20 4V20M8 7H16M12 11V18M9 15L12 18L15 15";
const BIN: &str = "M4 6H20M9 3H15M6 6L7 21H17L18 6M10 10V17M14 10V17";
const LIST: &str = "M8 5H21M8 12H21M8 19H21M3 5H3.5M3 12H3.5M3 19H3.5";

fn icon(path: &str) -> String {
    format!("<svg aria-hidden='true' viewBox='0 0 24 24'><path d='{path}'/></svg>")
}

fn link(target: &str, name: &str, glyph: &str) -> String {
    format!("<a href='#{target}' aria-label='{name}' title='{name}'>{glyph}</a>")
}

fn bar(library: bool) -> String {
    let (left, target) = if library {
        (link("home", text("back"), &icon(BACK)), "library-settings")
    } else {
        (link("permissions", "Review setup", SHIELD), "settings")
    };
    let settings = link(target, text("open_settings"), &icon(GEAR));
    format!("<header>{left}<span class='brand' aria-hidden='true'>R</span>{settings}</header>")
}

// Compile the same pose facts as CapturePresentation.captureBufferUiState.
// The simulated switch may remain checked while a different page is visible;
// a disabled page must still show Off and offer setup, not a capture control.
pub fn buffer_styles() -> String {
    let mut css = String::new();
    for (slot, radio, slot_bits) in [("shot", "single", 4), ("loop", "repeating", 0)] {
        for enabled in [false, true] {
            let condition = if enabled {
                ":checked"
            } else {
                ":not(:checked)"
            };
            let page = format!("main:has(#{slot}{condition}) #home");
            if !enabled {
                writeln!(css, "{page} label:has(#{radio}){{opacity:.6}}").unwrap();
            }
            for listening in [false, true] {
                let facts = slot_bits | i32::from(enabled) | (i32::from(listening) << 1);
                let pose = (home::poses() >> (facts * 2)) & 3;
                let condition = if listening {
                    ":checked"
                } else {
                    ":not(:checked)"
                };
                let show = match pose {
                    0 => ".blob, .blob>.ready",
                    1 => ".blob, .blob>.listening",
                    3 => ".off",
                    _ => unreachable!("no full buffer in the preview"),
                };
                writeln!(css,
                    "{page}:has(#{radio}:checked):has(#simulate{condition}) :is({show}){{display:flex}}"
                ).unwrap();
            }
        }
    }
    css
}

fn home_view() -> String {
    let readout = |class: &str, icon: &str, once: &str, looping: &str| {
        format!(
            "<span class='{class}'>{icon}<span>{once} MiB</span><span>{looping} MiB</span></span>"
        )
    };
    let pause = "<svg aria-hidden='true' viewBox='0 0 24 24'><path d='M9 5V19M15 5V19' style='stroke-width:4'/></svg>";
    let off = text("buffer_disabled");
    let once = text("buffer_one_shot");
    let looping = text("buffer_loop");
    format!(
        "<section id='home' tabindex='-1' aria-label='Reverb home'>{}
        <article>
          <label class='blob'><input id='simulate' type='checkbox' role='switch' aria-label='Simulate recording'>
            {}{}
          </label>
          <a class='off' href='#buffers' aria-label='{off} · Review buffers'>{off}</a>
          <div class='dock'>
            <div class='segments' role='radiogroup' aria-label='Buffer'>
              <label><input type='radio' name='slot' id='single'>{ONE_SHOT}{once}</label>
              <label><input type='radio' name='slot' id='repeating' checked>{LOOP}{looping}</label>
            </div>
            <div class='actions'>
              <button disabled aria-label='{}'>{}</button>
              <button popovertarget='preview-range' aria-label='{}'>{}</button>
              <button disabled aria-label='{}'>{}</button>
              {}
            </div>
          </div>
        </article>
        <div popover id='preview-range' role='dialog' aria-labelledby='range-title'>
          <h2 id='range-title'>{}</h2>{}
          <button popovertarget='preview-range' popovertargetaction='hide'>{}</button>
        </div></section>",
        bar(false),
        readout("ready", EQ, "9.3", "18.7"),
        readout("listening", pause, "9.4", "18.8"),
        text("record_all_memory"),
        icon(SAVE),
        text("export_range_title"),
        icon(RANGE),
        text("clear_buffer"),
        icon(BIN),
        link("library", "Library", &icon(LIST)),
        text("export_range_title"),
        waveform(222, true),
        text("cancel")
    )
}

// Match Android's transport clock, including hours on longer samples.
fn clock(seconds: u32) -> String {
    if seconds < 3600 {
        format!("{}:{:02}", seconds / 60, seconds % 60)
    } else {
        format!(
            "{}:{:02}:{:02}",
            seconds / 3600,
            seconds / 60 % 60,
            seconds % 60
        )
    }
}

fn waveform(seconds: u32, trim: bool) -> String {
    // The mock range ends at the sample's end. Allow only the start to
    // move, using the same minimum-gap rule as a real trim boundary.
    let (label, max, player) = if trim {
        let bounds = seek::project(20 | 1, seconds as i32 * 1000, 0, 0, 0, 0);
        (
            text("trim_start_accessibility"),
            bounds as u32 / 1000,
            seek::player(1 | 2 | 16 | 32),
        )
    } else {
        (
            "Preview position",
            seconds,
            seek::player(1 | 16 | 32 | 4096),
        )
    };
    let disabled = if player & 32 == 0 { "disabled" } else { "" };
    // Range labels include tenths; synthetic endpoints are whole seconds.
    let tenths = if trim { ".0" } else { "" };
    format!(
        "<div class='wave'><input type='range' aria-label='{label} in seconds'
        min='0' max='{max}' value='{}' {disabled}></div>
        <small class='times'>0:00{tenths}<span>{}{tenths}</span></small>",
        seconds / 2,
        clock(seconds)
    )
}

fn library_view() -> String {
    // Synthetic metadata only; no recording paths or file inputs.
    let groups: &[(&str, &[(u32, &str, &str)])] = &[
        (
            "Today",
            &[
                (110, "9.3", "11:57 pm"),
                (107, "9.0", "11:56 pm"),
                (6, "0.5", "11:54 pm"),
            ],
        ),
        (
            "Yesterday",
            &[(82, "6.9", "5:38 am"), (2, "0.2", "12:22 am")],
        ),
        (
            "14 November",
            &[
                (6047, "512.0", "10:47 pm"),
                (1878, "158.0", "7:00 pm"),
                (54, "4.5", "6:38 pm"),
            ],
        ),
    ];
    let chrome = library::project(0, library::LOADED | library::ACTIVE | library::NORMAL_BAR);
    let mut html = String::from("<section id='library' tabindex='-1' aria-label='Library'>");
    if chrome & 4 != 0 {
        html.push_str(&bar(true));
    }
    html.push_str("<article>");
    for (day, rows) in groups {
        write!(html, "<h2>{day}</h2><div class='group'>").unwrap();
        for &(seconds, size, time) in *rows {
            let duration = match seconds {
                0..60 => format!("{seconds}s"),
                60..3600 => format!("{}m {}s", seconds / 60, seconds % 60),
                _ => format!("{}h {}m", seconds / 3600, seconds % 3600 / 60),
            };
            write!(html,
                "<details name='recording'><summary>{}<span>Sample {seconds}.wav<small>{duration} · {size} MiB</small></span>
                 <span>{time}</span></summary>{}</details>",
                icon(FILE), waveform(seconds, false)
            ).unwrap();
        }
        html.push_str("</div>");
    }
    html.push_str("</article></section>");
    html
}

// Fixed draft values are independent: switching mode changes the estimate,
// not the other mode's input. Match Android's whole seconds then half-up
// tenths of a minute, and round the reverse estimate to the nearest MiB.
const SIZE_MIB: i64 = 512;
const TIME_SECONDS: i64 = 6087;

fn estimates() -> (String, String) {
    let bytes = retention::amount(true, SIZE_MIB as f64);
    let mut minutes = String::new();
    let mut sizes = String::new();
    for rate in [44_100, 48_000] {
        for frame in [2, 4, 8] {
            let bps = rate * frame;
            let tenths = (bytes / bps + 3) / 6;
            let mib = (TIME_SECONDS * bps + (1 << 19)) >> 20;
            let tag = format!("<small class='hz{rate} frame{frame}'>≈ ");
            write!(minutes, "{tag}{}.{} min</small>", tenths / 10, tenths % 10).unwrap();
            write!(sizes, "{tag}{mib} MiB</small>").unwrap();
        }
    }
    (minutes, sizes)
}

fn settings_view() -> String {
    let clean = settings_chrome(64 | 256);
    let dirty = settings_chrome(65 | 256);
    let mut html = String::from(
        "<section id='settings' tabindex='-1' aria-label='Settings'>
        <div id='library-settings' tabindex='-1' role='group' aria-label='Settings'>
        <form method='dialog' autocomplete='off'><header>",
    );
    // This non-submitting form exists only for the browser's native reset action.
    let exits = |glyph: &str, name: &str| {
        format!(
            "{}{}",
            link("home", name, glyph),
            link("library", name, glyph)
        )
    };
    if clean & 4 != 0 {
        html.push_str(&exits(&icon(BACK), text("back")));
    }
    if dirty & 1 != 0 {
        write!(html, "<button type='reset'>{}</button>", text("undo")).unwrap();
    }
    write!(
        html,
        "<h1>{}</h1><button disabled type='button' aria-label='{}'>{}</button>",
        text("settings_title"),
        text("done"),
        icon(CHECK)
    )
    .unwrap();
    if dirty & 2 != 0 {
        html.push_str(&exits(&icon(CHECK), text("done")));
    }
    let (minutes, sizes) = estimates();
    let time = clock(TIME_SECONDS as u32);
    write!(
        html,
        "</header><article>
        <div class='option'>Theme<div class='segments' role='radiogroup' aria-label='Theme'>
          <label><input type='radio' name='theme' checked>Auto</label>
          <label><input type='radio' name='theme' id='light'>Light</label>
          <label><input type='radio' name='theme' id='dark'>Dark</label>
        </div></div>
        <div class='option'>{0}<div class='segments' role='radiogroup' aria-label='{0}'>
          <label><input type='radio' name='retention' id='time'>{1}</label>
          <label><input type='radio' name='retention' checked>{2}</label>
        </div></div>
        <div class='group limits' aria-live='polite' aria-atomic='true'>",
        text("retention_mode_title"),
        text("retention_time_label"),
        text("retention_size_mode_label")
    )
    .unwrap();
    for (glyph, name) in [
        (ONE_SHOT, "buffer_one_shot"),
        (LOOP, "retention_loop_label"),
    ] {
        write!(html,
            "<div><small>{glyph}{}</small><div class='size'>{SIZE_MIB} <small>MiB</small>{minutes}</div>
            <div class='time'>{time}{sizes}</div></div>", text(name)).unwrap();
    }
    write!(
        html,
        "</div><h2>{}</h2><div class='group switches'>",
        text("recording_settings_title")
    )
    .unwrap();
    for (label, choices) in [
        (
            "channel_mode_label",
            [text("channel_mode_mono"), text("channel_mode_stereo")],
        ),
        (
            "sample_format_label",
            [text("sample_format_pcm_16"), text("sample_format_float_32")],
        ),
        ("sample_rate_label", ["44.1 kHz", "48 kHz"]),
        (
            "audio_source_label",
            [
                text("audio_source_voice_recognition"),
                text("audio_source_mic"),
            ],
        ),
        (
            "input_route_label",
            [text("input_route_auto"), text("input_route_builtin_mic")],
        ),
    ] {
        write!(html, "<label class='choice'>{}<select><option selected>{}</option><option id='{label}-alt'>{}</option></select></label>",
            text(label), choices[0], choices[1]).unwrap();
    }
    for (name, glyph, checked) in [
        ("output_compression", icon(FILE), ""),
        ("silence_title", EQ.to_string(), ""),
        ("feature_notification_save", icon(SAVE), "checked"),
    ] {
        write!(
            html,
            "<label>{glyph}{}<input role='switch' type='checkbox' {checked}></label>",
            text(name)
        )
        .unwrap();
    }
    html.push_str("</div></article></form></div></section>");
    html
}

pub fn views() -> String {
    home_view() + &library_view() + &settings_view()
}

pub const STYLE: &str = r#"
:root{--hair:color-mix(in srgb,var(--ink) 14%,transparent)}
header,.actions,.segments,.option,summary,.times{display:flex;align-items:center;justify-content:space-between}
header{padding:4px 0 12px;gap:4px}
header h1{margin:0;font-size:1.325rem;font-weight:600;text-align:center}
.brand,header a,header button,.actions>*,.dock,[popover],#library .group,#settings .group{
 background:var(--field);border:1px solid var(--hair);color:var(--ink);border-radius:15px}
.brand,header a,header button,.actions>*{display:grid;place-items:center;min-width:44px;min-height:44px;
 font:inherit;text-decoration:none;cursor:pointer}
button:disabled{opacity:.48;cursor:default}
header svg,.actions svg,summary svg,#settings label svg{width:21px;flex:none;color:inherit;stroke-width:1.9}
.brand{font:italic 500 25px system-ui;border-radius:50%;letter-spacing:-.1rem;padding-right:3px;cursor:default}
button:focus-visible,summary:focus-visible,select:focus-visible,
.segments label:has(:focus-visible),.blob:has(:focus-visible){outline:3px solid var(--accent);outline-offset:-3px}
#home article{display:grid;grid-template-rows:1fr auto;justify-items:center;align-items:center;padding-bottom:10px}
.blob,.segments label{position:relative}
.blob input,.segments input{position:absolute;inset:0;width:100%;height:100%;opacity:0}
.off{align-items:center;justify-content:center;text-decoration:none;font:1rem ui-monospace,monospace;color:var(--muted)}
.blob,.off{display:none;border-radius:50%;padding:0;background:var(--field);width:min(132px,70cqw);aspect-ratio:1;margin:16px 0}
.blob>span{display:none;flex-direction:column;text-align:center;align-items:center;gap:8px;width:100%;font:1rem ui-monospace,monospace;color:var(--muted)}
.blob:has(:checked){background:var(--marker)}
.blob svg{color:inherit;width:35px}
#home:has(#single:checked) .blob span span:last-child,#home:not(:has(#single:checked)) .blob span span:first-of-type{display:none}
.dock{width:min(100%,252px);padding:5px;border-radius:26px}
.segments{padding:3px;gap:2px;flex-wrap:wrap}
.segments label{flex:1;justify-content:center;gap:5px;border:0;padding:6px 8px;min-height:40px;
 color:var(--muted);font-size:.875rem;border-radius:18px;white-space:nowrap}
.segments label:has(:checked){background:var(--marker);color:var(--glyph)}
.segments svg{width:16px;color:inherit}
.actions{margin:2px 0;flex-wrap:wrap}
.actions>*{flex:1;border:0}
[popover]{padding:18px;width:min(100% - 32px,390px);border-radius:24px}
[popover]::backdrop{background:#0006}
[popover] button{background:none;color:var(--accent);border:0;font:inherit;min-height:44px;cursor:pointer}
h2,.option{font-size:1.125rem;font-weight:500;margin:20px 0 12px}
#library h2{font-size:.875rem;color:var(--muted);margin:22px 0 8px}
#library h2:first-child{margin-top:0}
#library article,#settings article{padding-bottom:12px}
summary{gap:14px;cursor:pointer;padding:14px;list-style:none;font-size:1rem;line-height:1.4rem;font-weight:500}
summary::-webkit-details-marker{display:none}
summary span:last-child{margin-left:auto;font-size:.875rem}
details+details{border-top:1px solid var(--hair)}
details[open] summary,summary:hover{background:color-mix(in srgb,var(--accent) 8%,transparent)}
.wave{position:relative;height:68px;margin:6px 16px;display:grid;align-items:center}
.wave:before{content:"";position:absolute;inset:8px 0;
 background:repeating-linear-gradient(90deg,var(--accent) 0 2px,transparent 2px 3px);
 clip-path:polygon(0 42%,5% 22%,9% 35%,14% 18%,20% 45%,25% 34%,30% 39%,33% 20%,36% 25%,42% 3%,51% 41%,60% 22%,65% 35%,74% 5%,82% 31%,90% 14%,100% 42%,100% 58%,90% 86%,82% 69%,74% 95%,65% 65%,60% 78%,51% 59%,42% 97%,36% 75%,33% 80%,30% 61%,25% 66%,20% 55%,14% 82%,9% 65%,5% 78%,0 58%)}
.wave input{position:relative;width:100%;height:100%;cursor:ew-resize;border:0;border-radius:0;background:none}
.wave input::-webkit-slider-thumb{appearance:none;background:var(--ink);width:4px;height:60px;border-radius:4px}
.wave input::-moz-range-thumb{background:var(--ink);width:4px;height:60px;border:0}
.times{margin:0 16px 12px;font: .8rem ui-monospace,monospace}
#settings:has(:target),#library-settings,form{display:flex;flex-direction:column;min-height:0;flex:1;outline:none}
#settings header>:is(a,button){padding:0 9px}
#library-settings:not(:target) a[href='#library'],#library-settings:target a[href='#home'],
form:not(:has(input[checked]:not(:checked),input:not([checked]):checked,option:not([selected]):checked)) :is(h1~a,[type=reset]),
form:has(input[checked]:not(:checked),input:not([checked]):checked,option:not([selected]):checked) :is(a:has(~h1),button:disabled){display:none}
.option{gap:8px;flex-wrap:wrap;margin-top:10px}
.option .segments{background:var(--field);border-radius:22px;min-width:min(100%,120px)}
.limits{display:grid;grid-template-columns:1fr 1fr;padding:16px;gap:12px}
.limits small{display:flex;align-items:center;gap:6px}
.limits svg{width:18px;color:var(--muted)}
.size,.time{font-size:1.6rem;line-height:2.25rem;margin-top:6px}
.size small:first-child{display:inline-block}
#settings:not(:has(#time:checked)) .time,#settings:has(#time:checked) .size{display:none}
/* Stereo and float each double the frame size. Select the corresponding
   estimate from the six pre-rendered rate/width pairs, including on Undo. */
#settings:has(#sample_rate_label-alt:checked) .hz44100,
#settings:not(:has(#sample_rate_label-alt:checked)) .hz48000,
#settings:has(#channel_mode_label-alt:checked,#sample_format_label-alt:checked) .frame2,
#settings:not(:has(#channel_mode_label-alt:checked,#sample_format_label-alt:checked)) .frame4,
#settings:has(#channel_mode_label-alt:checked):has(#sample_format_label-alt:checked) .frame4,
#settings:not(:has(#channel_mode_label-alt:checked)) .frame8,
#settings:not(:has(#sample_format_label-alt:checked)) .frame8{display:none}
#settings .switches{display:grid;grid-template-columns:repeat(2,minmax(0,1fr))}
#settings label{font-size:.95rem;gap:8px}
#settings .switches label:not(.choice),.choice:first-child{grid-column:1/-1}
#settings .choice{display:block;padding:12px;font-size:.8rem;color:var(--muted)}
.choice:nth-child(3),.choice:nth-child(5){border-left:1px solid var(--hair)}
select{display:block;font:400 .935rem/1.4rem system-ui;color:var(--ink);width:100%;min-height:28px;
 background:var(--field);border:0;cursor:pointer}
@container(max-width:17rem){
 .segments label{white-space:normal;min-width:min(100%,5.1rem);flex-wrap:wrap}
 .limits,#settings .switches{grid-template-columns:1fr}
 summary{flex-wrap:wrap;padding:9px;gap:6px}
 summary span:last-child{width:100%}
 header{flex-wrap:wrap}header h1{font-size:1rem}
}
@media(forced-colors:active){
 .segments label:has(:checked),.blob:has(:checked){outline:2px solid Highlight;outline-offset:-3px}
 .wave input{appearance:auto}.wave:before{display:none}
}
"#;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disabled_slot_only_exposes_setup_even_with_the_simulated_switch_checked() {
        let css = buffer_styles();
        assert_eq!(css.matches("{display:flex}").count(), 8);
        for (slot, radio) in [("shot", "single"), ("loop", "repeating")] {
            for (switch, pose) in [(":checked", ".listening"), (":not(:checked)", ".ready")] {
                for (when, control) in [
                    (":checked", format!(".blob, .blob>{pose}")),
                    (":not(:checked)", ".off".into()),
                ] {
                    assert!(css.contains(&format!(
                        "main:has(#{slot}{when}) #home:has(#{radio}:checked):has(#simulate{switch}) :is({control})"
                    )));
                }
            }
        }
        assert!(home_view().contains("href='#buffers' aria-label='Off · Review buffers'"));
    }

    #[test]
    fn waveform_axes_match_playback_and_range_clocks() {
        assert_eq!(clock(2), "0:02");
        assert_eq!(clock(3599), "59:59");
        assert_eq!(clock(3600), "1:00:00");
        assert!(waveform(6047, false).contains("0:00<span>1:40:47</span>"));
        assert!(waveform(222, true).contains("0:00.0<span>3:42.0</span>"));
    }

    #[test]
    fn both_buffers_offer_native_estimates_for_every_sample_layout() {
        let page = settings_view();
        for (rate, frame, minutes, mib) in [
            (44100, 2, "101.4", 512),
            (44100, 4, "50.7", 1024),
            (44100, 8, "25.4", 2048),
            (48000, 2, "93.2", 557),
            (48000, 4, "46.6", 1115),
            (48000, 8, "23.3", 2229),
        ] {
            let tag = format!("<small class='hz{rate} frame{frame}'>≈ ");
            for value in [format!("{minutes} min"), format!("{mib} MiB")] {
                assert_eq!(page.matches(&format!("{tag}{value}</small>")).count(), 2);
            }
        }
    }
}
