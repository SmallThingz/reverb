use crate::{range::unit, state::{Hit, Transition}, *};

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Palette {
    pub background: Color, pub field: Color, pub surface_highest: Color, pub popup: Color, pub ink: Color, pub muted: Color,
    pub primary: Color, pub on_primary: Color, pub secondary: Color, pub on_secondary: Color,
    pub tertiary: Color, pub on_tertiary: Color, pub primary_container: Color, pub on_primary_container: Color,
    pub error: Color, pub error_container: Color, pub on_error_container: Color, pub border: Color,
    pub background_grain: f32, pub field_grain: f32,
}
impl Palette {
    pub const LIGHT: Self = Self {
        background: 0xfff6f6f6, field: 0xfffcfcfc, surface_highest: 0xffe6e0e9, popup: 0xffffffff, ink: 0xff1d1b20, muted: 0xff49454f,
        primary: 0xff6750a4, on_primary: 0xffffffff, secondary: 0xffe8def8, on_secondary: 0xff1d192b,
        tertiary: 0xff7d5260, on_tertiary: 0xffffffff, primary_container: 0xffeaddff, on_primary_container: 0xff21005d,
        error: 0xffb3261e, error_container: 0xfff9dedc, on_error_container: 0xff410e0b, border: 0x241d1b20,
        background_grain: 0.22, field_grain: 0.20,
    };
    pub const DARK: Self = Self {
        background: 0xff000000, field: 0xff0e0e0e, surface_highest: 0xff36343b, popup: 0xff181818, ink: 0xffe6e0e9, muted: 0xffcac4d0,
        primary: 0xffd0bcff, on_primary: 0xff381e72, secondary: 0xff4a4458, on_secondary: 0xffe8def8,
        tertiary: 0xffefb8c8, on_tertiary: 0xff492532, primary_container: 0xff4f378b, on_primary_container: 0xffeaddff,
        error: 0xfff2b8b5, error_container: 0xff8c1d18, on_error_container: 0xfff9dedc, border: 0xff262626,
        background_grain: 1., field_grain: 0.5,
    };
}
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Appearance {
    pub system_dark: bool, pub light: Palette, pub dark: Palette,
    /// 0 disables decorative animations (never audio transport).
    pub animator_scale: f32,
}
impl Default for Appearance {
    fn default() -> Self { Self { system_dark: false, light: Palette::LIGHT, dark: Palette::DARK, animator_scale: 1. } }
}

#[derive(Clone, Copy)]
pub(crate) enum Icon { Back, Library, Settings, Warning, OneShot, Looping, Capture, Stop,
    Clear, Save, Range, Play, Pause, Check, SelectAll, Share, Info, Close, Undo, Folder,
    Mic, Notifications, Battery, Plus, More, Copy, Edit, AudioFile, Trim, BackgroundWarning, GitHub }

pub(crate) struct Scene<'a> {
    pub app: &'a mut AppUi, pub c: &'a mut dyn Canvas, pub p: Palette,
    pub interactive: bool, pub clip: Rect, static_index: u64,
}
impl<'a> Scene<'a> {
    pub fn new(app: &'a mut AppUi, c: &'a mut dyn Canvas) -> Self {
        let p = app.palette();
        let clip = app.clip;
        Self { app, c, p, interactive: true, clip, static_index: 0 }
    }
    pub fn render(&mut self) {
        let v = self.app.viewport;
        let all = self.app.clip;
        let active = self.app.screen();
        if all.width() <= 0. || all.height() <= 0. { return; }
        let content = self.content_rect(active);
        let home = self.content_rect(Screen::Home);
        self.c.save();
        self.c.clip_rect(all);
        self.background(all);
        if self.app.startup == Startup::Loading {
            self.interactive = false;
            self.progress(Rect::xywh(all.center().x - 24., all.center().y - 2., 48., 4.), None);
            self.c.restore();
            return;
        }
        let modal = self.app.modal.clone();
        let about = self.app.saved.about;
        let restart_offer = active == Screen::Home && modal.is_none() && !about && self.app.permissions.restart_offer;
        let live = self.app.active_transition();
        let closing = live.is_some_and(|(_, _, reverse)| reverse);
        let register = !about && modal.is_none() && !restart_offer && !closing;
        let mut painted = false;
        if let Some((Transition::Panel(panel), p, reverse)) = live {
            let open = if reverse { 1. - p } else { p };
            if panel != active && active != Screen::Home || !matches!(panel, Screen::Settings | Screen::Library | Screen::Incidents) {
                self.surface(active, content, register);
            } else {
                match panel {
                    Screen::Settings => {
                        self.surface(panel, self.content_rect(panel), register && active == panel && !reverse);
                        let moved = home.offset(0., all.height() * open);
                        self.background(all.offset(0., all.height() * open));
                        self.surface(Screen::Home, moved, register && active == Screen::Home && open == 0.);
                    }
                    Screen::Library => {
                        self.surface(Screen::Home, home, register && active == Screen::Home && open == 0.);
                        let library = self.content_rect(Screen::Library);
                        let content_top = library.top + crate::screens::BAR;
                        let backdrop = Rect::xywh(all.left, content_top, all.width(), (all.bottom - content_top).max(0.));
                        self.fill(backdrop, 0., alpha(0xff000000, 0.32 * open));
                        let dy = all.height() * (1. - open);
                        self.background(backdrop.offset(0., dy));
                        let interactive = register && active == panel && !reverse;
                        self.library_content(library.offset(0., dy), interactive);
                        if !self.app.selected.is_empty() {
                            self.library_toolbar(library.offset(0., dy), interactive, open);
                        } else if open > 0. || active == panel {
                            // Normal chrome is an independent, stationary overlay. Only the
                            // list and its below-toolbar backdrop belong to the reveal layer.
                            self.background(Rect::xywh(all.left, all.top, all.width(), library.top - all.top));
                            self.library_toolbar(library, interactive, open);
                        }
                    }
                    Screen::Incidents => {
                        self.surface(Screen::Home, home, register && active == Screen::Home && open == 0.);
                        let dx = all.width() * (1. - open);
                        self.background(all.offset(dx, 0.));
                        self.surface(panel, self.content_rect(panel).offset(dx, 0.), register && active == panel && !reverse && open >= 1.);
                    }
                    _ => {}
                }
            }
            painted = true;
        }
        if !painted { self.surface(active, content, register); }
        if about {
            let motion = match live {
                Some((Transition::About, p, reverse)) => if reverse { 1. - p } else { p },
                _ => 1.,
            };
            self.interactive = modal.is_none() && !closing;
            self.about(all, motion);
        }
        if restart_offer { self.interactive = true; self.restart_offer(content); }
        if let Some(modal) = modal {
            let close = self.app.child_close(Transition::ChildBack);
            self.interactive = !closing;
            self.modal(content, modal, close);
        }
        self.interactive = false;
        let feedback = if active == Screen::Home { Rect::xywh(home.left, home.top, home.width(), v.height - home.top - v.navigation_bottom) } else { content };
        if let Some((message, _)) = self.app.notice.clone() {
            let message = match message {
                crate::state::NoticeText::Text(text) => text,
                crate::state::NoticeText::Resource(key, fallback) => self.label(key, fallback),
            };
            self.notice(feedback, &message, false);
        } else if let Some(f) = self.app.shown_feedback().cloned() {
            self.notice(feedback, &f.text, f.error);
        }
        self.c.restore();
    }
    fn content_rect(&self, screen: Screen) -> Rect {
        let v = self.app.viewport;
        let inset = match screen { Screen::Onboarding => v.safe_drawing, Screen::Incidents => v.incident_header, _ => v.system };
        let bottom = match screen { Screen::Settings | Screen::Library => v.panel_bottom,
            Screen::Onboarding => v.safe_drawing.bottom, _ => v.system.bottom };
        Rect::xywh(inset.left, inset.top, v.width - inset.left - inset.right, v.height - inset.top - bottom)
    }
    fn surface(&mut self, screen: Screen, body: Rect, interactive: bool) {
        self.interactive = interactive;
        match screen {
            Screen::Home => self.home(body),
            Screen::Settings => self.settings(body),
            Screen::Library => self.library(body, interactive, 1.),
            Screen::Incidents => self.incidents(body),
            Screen::Onboarding => self.onboarding(body),
        }
    }
    pub fn label(&mut self, resource: &str, fallback: &str) -> String {
        self.c.string(resource).unwrap_or_else(|| fallback.into())
    }
    pub fn fill(&mut self, r: Rect, radius: f32, color: Color) {
        if self.clip.intersect(r).is_some() { self.c.round_rect(r, [radius; 4], Paint::Fill(color)); }
    }
    pub fn stroke(&mut self, r: Rect, radius: f32, color: Color, width: f32) {
        if self.clip.intersect(r).is_some() { self.c.round_rect(r, [radius; 4], Paint::Stroke { color, width }); }
    }
    pub fn background(&mut self, r: Rect) {
        self.fill(r, 0., self.p.background);
        if self.clip.intersect(r).is_some() { self.c.grain(r, [0.; 4], self.p.background_grain); }
    }
    pub fn card(&mut self, r: Rect, radius: f32) { self.corners(r, [radius; 4]); }
    pub fn corners(&mut self, r: Rect, radii: [f32; 4]) {
        if self.clip.intersect(r).is_none() { return; }
        self.c.round_rect(r, radii, Paint::Fill(self.p.field));
        self.c.grain(r, radii, self.p.field_grain);
        self.c.round_rect(r, radii, Paint::Stroke { color: self.p.border, width: 1. });
    }
    pub fn clipped(&mut self, rect: Rect, render: impl FnOnce(&mut Self)) {
        let old = self.clip;
        if let Some(next) = old.intersect(rect) {
            self.clip = next;
            self.c.save();
            self.c.clip_rect(next);
            render(self);
            self.c.restore();
            self.clip = old;
        }
    }
    pub fn line(&mut self, a: Point, b: Point, color: Color, width: f32) {
        self.c.path(&[PathVerb::Move(a), PathVerb::Line(b)], Paint::Stroke { color, width });
    }
    pub fn style(&self, sp: f32, color: Color, align: Align, max_lines: u8, weight: Weight) -> TextStyle {
        TextStyle { sp, line_height: sp * 1.32, weight, align, family: FontFamily::Default, color, max_lines, rtl: self.app.viewport.rtl }
    }
    pub fn text(&mut self, text: &str, r: Rect, sp: f32, ink: Color, align: Align, weight: Weight, lines: u8) {
        if self.clip.intersect(r).is_none() || text.is_empty() { return; }
        let style = self.style(sp, ink, align, lines, weight);
        self.c.text(text, r, style);
    }
    pub fn text_center(&mut self, text: &str, r: Rect, sp: f32, ink: Color, align: Align, weight: Weight) {
        if self.clip.intersect(r).is_none() || text.is_empty() { return; }
        let style = self.style(sp, ink, align, 1, weight);
        let height = self.c.measure_text(text, r.width(), style).height.clamp(0., r.height());
        self.c.text(text, Rect::xywh(r.left, r.top + (r.height() - height) * 0.5, r.width(), height), style);
    }
    pub fn paragraph(&mut self, text: &str, x: f32, y: f32, width: f32, sp: f32, ink: Color, role: Role) -> f32 {
        let weight = if role == Role::Heading { Weight::Medium } else { Weight::Regular };
        let style = self.style(sp, ink, Align::Start, 0, weight);
        let h = self.c.measure_text(text, width.max(0.), style).height.max(style.line_height);
        let r = Rect::xywh(x, y, width, h);
        self.text(text, r, sp, ink, Align::Start, weight, 0);
        self.static_node(text, r, role);
        h
    }
    pub fn paragraph_key(&mut self, control: Control, text: &str, x: f32, y: f32, width: f32, sp: f32, ink: Color, role: Role) -> f32 {
        let style = self.style(sp, ink, Align::Start, 0, if role == Role::Heading { Weight::Medium } else { Weight::Regular });
        let height = self.c.measure_text(text, width.max(0.), style).height.max(style.line_height);
        let rect = Rect::xywh(x, y, width, height);
        self.c.text(text, rect, style);
        self.node(control, rect, role, text.into(), None, true, false, None, &[]);
        height
    }
    pub fn logical(&self, r: Rect, start: f32, y: f32, width: f32, height: f32) -> Rect {
        let x = if self.app.viewport.rtl { r.right - start - width } else { r.left + start };
        Rect::xywh(x, y, width, height)
    }
    pub fn static_node(&mut self, text: &str, rect: Rect, role: Role) {
        // Text-only IDs do not grant action authority. Actionable identities use domain keys.
        let index = self.static_index;
        self.static_index += 1;
        self.node(Control::Static(index), rect, role, text.into(), None, true, false, None, &[]);
    }
    pub fn node(&mut self, control: Control, rect: Rect, role: Role, label: String, value: Option<String>,
        enabled: bool, selected: bool, checked: Option<bool>, available: &[SemanticAction]) {
        if !self.interactive { return; }
        let Some(bounds) = self.clip.intersect(rect) else { return; };
        let id = self.app.semantic_id(&control);
        let mut actions = if enabled { available.to_vec() } else { Vec::new() };
        if enabled && role == Role::Slider {
            if let Some(range) = self.app.range_for(&control) {
                if !actions.contains(&SemanticAction::SetProgress) { actions.push(SemanticAction::SetProgress); }
                actions.retain(|a| (*a != SemanticAction::Increment || range.current < range.max) &&
                    (*a != SemanticAction::Decrement || range.current > range.min));
            }
        }
        if enabled && !available.is_empty() && !actions.contains(&SemanticAction::Focus) {
            actions.extend([SemanticAction::Focus, SemanticAction::ClearFocus]);
        }
        self.app.hits.push(Hit { node: SemanticNode { id, bounds, role, label, value, enabled, selected, checked,
            focused: self.app.focus == Some(id), actions }, control });
    }
    pub fn action(&mut self, control: Control, rect: Rect, label: &str, enabled: bool) {
        self.node(control, rect, Role::Button, label.into(), None, enabled, false, None, &[SemanticAction::Activate]);
    }
    pub fn indication(&mut self, control: &Control, r: Rect, radius: f32) {
        if !self.interactive { return; }
        let id = self.app.semantic_id(control);
        let a = if self.app.is_pressed(id) { 0.16 } else if self.app.hover == Some(id) { 0.08 } else { 0. };
        if a > 0. { self.fill(r, radius, alpha(self.p.ink, a)); }
        if self.app.focus == Some(id) { self.stroke(r.inset(1., 1.), radius, self.p.primary, 2.); }
    }
    pub fn button(&mut self, control: Control, rect: Rect, label: &str, enabled: bool, primary: bool) {
        let fill = if primary && enabled { self.p.primary } else { self.p.field };
        let ink = if !enabled { alpha(self.p.muted, 0.48) } else if primary { self.p.on_primary } else { self.p.ink };
        let radius = rect.height().min(48.) * 0.5;
        self.fill(rect, radius, fill);
        if !primary { self.stroke(rect, radius, self.p.border, 1.); }
        self.indication(&control, rect, radius);
        self.text_center(label, rect.inset(8., 0.), 14., ink, Align::Center, Weight::Medium);
        self.action(control, rect, label, enabled);
    }
    pub fn icon_button(&mut self, control: Control, r: Rect, icon: Icon, label: &str, enabled: bool, ink: Color) {
        let center = r.center();
        let size = r.width().min(r.height()).min(24.);
        let r_draw = Rect::xywh(center.x - size * 0.5, center.y - size * 0.5, size, size);
        self.indication(&control, r.inset(2., 2.), 24.);
        self.icon(icon, r_draw, if enabled { ink } else { alpha(self.p.muted, 0.28) });
        self.action(control, r, label, enabled);
    }
    pub fn toggle(&mut self, control: Control, r: Rect, label: &str, checked: bool, enabled: bool) {
        let inset = self.logical(r, 14., r.top, (r.width() - 86.).max(0.), r.height());
        self.text_center(label, inset, 14., if enabled { self.p.ink } else { alpha(self.p.muted, 0.54) }, Align::Start, Weight::Medium);
        self.switch(self.logical(r, (r.width() - 66.).max(0.), r.center().y - 16., 52., 32.), checked, enabled);
        self.indication(&control, r, 20.);
        self.node(control, r, Role::Toggle, label.into(), None, enabled, false, Some(checked), &[SemanticAction::Activate]);
    }
    pub fn switch(&mut self, r: Rect, checked: bool, enabled: bool) {
        let tint = if checked { self.p.primary } else { self.p.field };
        self.fill(r, 16., if enabled { tint } else { alpha(tint, 0.45) });
        if !checked { self.stroke(r.inset(1., 1.), 16., self.p.muted, 2.); }
        let toward_right = checked != self.app.viewport.rtl;
        let x = if toward_right { r.right - 16. } else { r.left + 16. };
        let size = if checked { 24. } else { 16. };
        self.c.oval(Rect::xywh(x - size / 2., r.center().y - size / 2., size, size),
            Paint::Fill(if checked { self.p.on_primary } else { self.p.muted }));
    }
    pub fn progress(&mut self, r: Rect, value: Option<f32>) {
        self.fill(r, 2., alpha(self.p.muted, 0.2));
        let (start, width) = value.map_or_else(|| {
            let p = (self.app.now % 1100) as f32 / 1100.;
            (p * 0.72, 0.28)
        }, |v| (0., unit(v)));
        let part = self.logical(r, r.width() * start, r.top, r.width() * width, r.height());
        self.fill(part, 2., self.p.primary);
    }
    pub fn heading(&mut self, control: Control, r: Rect, title: &str, icon: Icon, label: &str) {
        self.icon_button(control, self.logical(r, 4., r.top + 5., 48., 48.), icon, label, true, self.p.ink);
        self.text_center(title, r.inset(58., 0.), 22., self.p.ink, Align::Center, Weight::Medium);
    }
    pub fn scroll_view(&mut self, r: Rect, offset: f32, draw: impl FnOnce(&mut Self, f32) -> f32) {
        let mut end = r.top;
        let offset = if offset.is_finite() { offset.max(0.) } else { 0. };
        self.clipped(r, |s| { end = draw(s, r.top - offset); });
        if self.interactive {
            self.app.body_clip = r;
            self.app.scroll_max = (end + offset - r.bottom).max(0.);
            let max = self.app.scroll_max;
            if max > 0. {
                let length = (r.height() * r.height() / (r.height() + max)).clamp(18_f32.min(r.height()), r.height());
                let t = offset.clamp(0., max) / max;
                let thumb = self.logical(r, (r.width() - 5.).max(0.), r.top + t * (r.height() - length), 3., length);
                self.fill(thumb, 2., alpha(self.p.muted, 0.45));
                let mut actions = Vec::with_capacity(2);
                if t < 1. { actions.push(SemanticAction::ScrollForward); }
                if t > 0. { actions.push(SemanticAction::ScrollBackward); }
                self.node(Control::Scroll, r, Role::List, String::new(), None, true, false, None, &actions);
            }
        }
    }
    pub fn icon(&mut self, icon: Icon, r: Rect, color: Color) {
        if self.clip.intersect(r).is_none() || crate::glyph::draw(self.c, icon, r, color, self.app.viewport.rtl) { return; }
        let q = |x: f32, y: f32| Point::new(r.left + x * r.width() / 24., r.top + y * r.height() / 24.);
        let rect = |x: f32, y: f32, w: f32, h: f32| {
            let p = q(x, y);
            Rect::xywh(p.x, p.y, w * r.width() / 24., h * r.height() / 24.)
        };
        let width = (r.width() * 2. / 24.).max(1.);
        let paint = Paint::Stroke { color, width };
        let oval = |s: &mut Self, x, y, w, h| s.c.oval(rect(x, y, w, h), Paint::Fill(color));
        let path = |s: &mut Self, points: &[(f32, f32)], closed: bool, p| {
            let mut verbs = Vec::with_capacity(points.len() + 1);
            for (i, (x, y)) in points.iter().enumerate() {
                let pos = q(*x, *y);
                verbs.push(if i == 0 { PathVerb::Move(pos) } else { PathVerb::Line(pos) });
            }
            if closed { verbs.push(PathVerb::Close); }
            s.c.path(&verbs, p);
        };
        use Icon::*;
        match icon {
            Stop => self.fill(rect(5., 5., 14., 14.), 2., color),
            Mic => {
                self.fill(rect(9., 2., 6., 13.), 3., color);
                self.c.path(&[PathVerb::Move(q(5.,11.)), PathVerb::Cubic(q(5.,21.),q(19.,21.),q(19.,11.)),
                    PathVerb::Move(q(12.,19.)), PathVerb::Line(q(12.,23.))], paint);
            }
            Notifications => {
                path(self, &[(6., 8.), (8.,4.), (16.,4.), (18.,8.), (18.,14.), (21.,18.), (3.,18.), (6.,14.)], true, paint);
                oval(self, 10., 19., 4., 3.);
            }
            Battery => {
                self.stroke(rect(6., 4., 12., 17.), 2., color, width);
                self.fill(rect(9., 1., 6., 3.), 1., color);
                self.fill(rect(8., 12., 8., 7.), 1., color);
            }
            More => for x in [5., 10., 15.] { oval(self, x, 10., 4., 4.); },
            // These use their exact retained path masks above.
            Back | Library | Settings | Warning | OneShot | Looping | Capture | Clear |
            Save | Range | Play | Pause | Check | SelectAll | Share | Info | Close | Undo |
            Folder | Plus | Copy | Edit | AudioFile | Trim | BackgroundWarning | GitHub => {}

        }
    }
}

pub(crate) fn alpha(color: Color, opacity: f32) -> Color {
    (color & 0x00ff_ffff) | ((((color >> 24) as f32) * unit(opacity)).round() as u32) << 24
}
pub(crate) fn mix(a: Color, b: Color, t: f32) -> Color {
    let t = unit(t);
    let mut color = 0;
    for shift in [0, 8, 16, 24] {
        let low = ((a >> shift) & 255) as f32;
        let high = ((b >> shift) & 255) as f32;
        color |= ((low + (high - low) * t).round() as u32) << shift;
    }
    color
}
