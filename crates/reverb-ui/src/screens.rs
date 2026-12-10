use crate::{draw::{alpha, mix, Icon, Scene}, range::{duration, range_time, size, unit}, state::Transition, *};

pub(crate) const BAR: f32 = 58.;
const ACTIVATE: &[SemanticAction] = &[SemanticAction::Activate];
const LONG: &[SemanticAction] = &[SemanticAction::Activate, SemanticAction::LongPress];
const SLIDER: &[SemanticAction] = &[SemanticAction::Activate, SemanticAction::Increment, SemanticAction::Decrement];

impl Scene<'_> {
    fn top(&self, r: Rect) -> Rect { Rect::xywh(r.left, r.top, r.width(), BAR.min(r.height())) }
    fn start_slot(&self, r: Rect) -> Rect { self.logical(r, 4., r.top + 5., 48., 48.) }
    fn end_slot(&self, r: Rect, index: usize) -> Rect {
        self.logical(r, (r.width() - 52. - 48. * index as f32).max(0.), r.top + 5., 48., 48.)
    }
    fn brand(&mut self, top: Rect) {
        let c = top.center();
        let r = Rect::xywh(c.x - 22., c.y - 22., 44., 44.);
        self.c.brand_mark(r, true);
        let label = self.label("reverb_brand_name", "Reverb");
        self.indication(&Control::About, r, 22.);
        self.action(Control::About, r, &label, true);
    }
    pub(crate) fn home(&mut self, r: Rect) {
        let top = self.top(r);
        let alerts = self.app.incidents.rows.iter().any(|row| !row.checked);
        let incidents = self.label("open_incidents", "Open incidents");
        let settings = self.label("open_settings", "Open settings");
        let transitioning_library = matches!(self.app.active_transition(), Some((Transition::Panel(Screen::Library), p, reverse)) if if reverse { p < 1. } else { p > 0. });
        if !transitioning_library {
            self.icon_button(Control::Incidents, self.start_slot(top), Icon::Warning, &incidents, true,
                if alerts { self.p.error } else { self.p.ink });
        }
        self.brand(top);
        self.icon_button(Control::Settings, self.end_slot(top, 0), Icon::Settings, &settings, true, self.p.ink);
        let content = Rect::xywh(r.left, top.bottom, r.width(), (r.bottom - top.bottom).max(0.));
        if !self.app.permissions.required() {
            let title = self.label("permission_required", "Permission required");
            let message = if self.app.permissions.microphone != Access::Allowed {
                self.label("permission_required_message", "Microphone access required.")
            } else { self.label("storage_permission_required_message", "Storage access is required to save recordings.") };
            let width = (content.width() - 36.).clamp(0., 340.);
            let center = content.center();
            let card = Rect::xywh(center.x - width / 2., center.y - 92., width, 184.);
            self.card(card, 28.);
            self.icon(Icon::Mic, Rect::xywh(center.x - 13., card.top + 17., 26., 26.), self.p.primary);
            self.text_center(&title, Rect::xywh(card.left, card.top + 49., card.width(), 32.), 22., self.p.ink, Align::Center, Weight::Medium);
            self.text(&message, card.inset(18., 0.).offset(0., 88.), 14., self.p.muted, Align::Center, Weight::Regular, 2);
            let allow = self.label("allow", "Allow");
            self.button(Control::Permissions, Rect::xywh(center.x - 52., card.bottom - 56., 104., 42.), &allow, true, true);
            // Library remains reachable even when capture permissions are revoked.
            let label = self.label("files_tab", "Files");
            self.icon_button(Control::Library, Rect::xywh(center.x - 24., content.bottom - 66., 48., 48.), Icon::Library, &label, self.app.capture.save.is_none() && !self.app.export_starting(), self.p.ink);
            return;
        }
        if self.app.editor.as_ref().is_some_and(|e| !e.full && matches!(e.target, Timeline::Buffer { .. })) {
            self.range_export(content);
        } else {
            self.home_body(content);
        }
    }
    fn home_body(&mut self, r: Rect) {
        let (slot, angle, depth) = self.app.render_buffer();
        let buffer = self.app.capture.buffers[slot.index()];
        let playing = self.app.capture.recording == Some(slot);
        let enabled = self.app.can_capture(slot) || (self.app.capture_ready() && !buffer.enabled);
        let width = (r.width() - 36.).max(0.);
        let controls_width = 256_f32.min(width.max(r.width().min(232.)));
        let controls_height = r.height().min(112.);
        let bottom_space = (r.height() - controls_height).clamp(0., 18.);
        let blob_height = (r.height() - controls_height - bottom_space).max(0.);
        if self.interactive { self.app.home_swipe = Rect::xywh(r.left + 18., r.top, width, blob_height); }
        let blob_size = (width * 0.9).min(blob_height * 0.94).min(372.);
        let center = Point::new(r.center().x, r.top + blob_height / 2.);
        let surface = Rect::xywh(center.x - blob_size / 2., center.y - blob_size / 2., blob_size, blob_size);
        let visual = self.app.blob_visual[slot.index()];
        let activity = visual.activity;
        let life = self.app.blob_life(slot);
        let body_diameter = 2. * blob_size * (0.095 + life * (0.235 + activity * 0.018));
        if self.interactive { self.app.blob_geometry = Some((center, body_diameter)); }
        let ret = self.app.capture.retention;
        let (main, other) = if !self.app.capture.ready || ret.is_none() {
            ("—".into(), "—".into())
        } else if !buffer.enabled {
            (self.label("buffer_disabled", "Off"), String::new())
        } else if ret == Some(Retention::Size) {
            (size(buffer.bytes), duration(buffer.seconds))
        } else { (duration(buffer.seconds), size(buffer.bytes)) };
        let [primary, tertiary, paint] = self.app.blob_colors();
        let two_lines = (playing || buffer.full) && !other.is_empty();
        let mut primary_style = self.style(18., self.p.ink, Align::Center, 1, Weight::Medium);
        primary_style.line_height = 22.; primary_style.family = FontFamily::Monospace;
        let mut secondary_style = primary_style;
        secondary_style.sp = 14.; secondary_style.line_height = 18.;
        let mut readout = [Rect::default(); 3];
        if self.app.capture.ready && surface.width() > 0. && surface.height() > 0. {
            let primary = self.c.measure_text(&main, surface.width(), primary_style);
            let secondary = if two_lines { self.c.measure_text(&other, surface.width(), secondary_style) } else { TextMetrics::default() };
            let primary_h = primary.height.min(surface.height());
            let above = (surface.height() - primary_h).max(0.);
            let primary_gap = above.min(10.);
            let icon_h = (above-primary_gap).min(38.); let icon_w = icon_h.min(surface.width());
            let first_h = icon_h+primary_gap+primary_h;
            let secondary_gap = if two_lines {(surface.height()-first_h).max(0.).min(2.)} else {0.};
            let secondary_h = secondary.height.min((surface.height()-first_h-secondary_gap).max(0.));
            let top = center.y-(first_h+secondary_gap+secondary_h)*0.5;
            readout[0] = Rect::xywh(center.x-icon_w*0.5,top,icon_w,icon_h);
            let pw = primary.width.min(surface.width()); let sw = secondary.width.min(surface.width());
            readout[1] = Rect::xywh(center.x-pw*0.5,top+icon_h+primary_gap,pw,primary_h);
            if two_lines {readout[2] = Rect::xywh(center.x-sw*0.5,readout[1].bottom+secondary_gap,sw,secondary_h);}
        }
        let geometry = crate::blob::ReadoutGeometry::measured(surface,&readout);
        let saving = self.app.capture.save.is_some() || self.app.export_starting();
        let dimmed = !buffer.enabled || self.app.capture.recording.is_some_and(|b| b != slot);
        let capture_enabled = self.app.capture.ready && !self.app.preparing() &&
            (playing || buffer.enabled && !buffer.full);
        let layer_opacity = if dimmed || !(capture_enabled || buffer.full) || saving {0.56} else {1.};
        let readout_style = crate::blob::ReadoutStyle {background:self.p.background,idle:self.p.muted,filled:self.p.on_primary_container,
            active:playing,is_filled:buffer.full,dimmed_ready:dimmed && capture_enabled && enabled && !saving,
            transitioning:self.app.blob_transitioning(slot),layer_opacity,content_opacity:if self.app.capture.ready {1.} else {0.}};
        let uniforms = AudioBlobUniforms {time_seconds:self.app.blob_phase,activity:visual.activity,
            energy:visual.activity*visual.activity*(3.-2.*visual.activity)*(1.-0.92*visual.silence)*visual.life*visual.presence,
            bands:visual.bands,life:visual.life,presence:visual.presence,silence:visual.silence,
            primary:primary|0xff000000,tertiary:tertiary|0xff000000,paused:paint,correction:0};
        let shader_ink = readout_style.resolve(&uniforms,geometry,blob_size,false);
        let fallback_ink = readout_style.resolve(&uniforms,geometry,blob_size,true);
        self.c.save();
        self.c.rotate_y(center, angle, depth);
        self.c.save_layer_alpha(surface, (layer_opacity * 255.).round() as u8);
        let shader = self.blob(surface,AudioBlobUniforms {correction:shader_ink.correction,..uniforms},fallback_ink.correction);
        let ink = if shader {shader_ink.color} else {fallback_ink.color};
        if self.app.capture.ready {
            let glyph = if buffer.full { Icon::Check } else if playing { Icon::Pause } else { Icon::Capture };
            self.icon(glyph,readout[0],ink);
            primary_style.color=ink; secondary_style.color=ink;
            self.c.text(&main,readout[1],primary_style);
            if two_lines {self.c.text(&other,readout[2],secondary_style);}
        }
        self.indication(&Control::Capture(slot), surface.inset(blob_size * 0.16, blob_size * 0.16), blob_size * 0.34);
        self.c.restore();
        self.c.restore();
        let label = if !buffer.enabled { format!("{}, {}", self.slot(slot), self.label("open_settings", "Open settings")) }
            else if playing { self.label("tap_to_pause_buffer", "Tap to pause capture") }
            else { self.label("tap_to_start_buffer", "Tap to start capture") };
        self.node(Control::Capture(slot), surface, Role::Button, label, Some(format!("{main} {other}").trim().into()),
            enabled, false, None, ACTIVATE);

        let cluster = Rect::xywh(center.x - controls_width / 2., r.bottom - bottom_space - controls_height, controls_width, controls_height);
        let shared = self.app.capture_history_ready(slot);
        let selector_height = cluster.height().min(54.);
        let selector_width = cluster.width().min(242.);
        let selector = Rect::xywh(center.x - selector_width / 2., cluster.top, selector_width, selector_height);
        let action_row = Rect::xywh(cluster.left, cluster.bottom - cluster.height().min(70.),
            cluster.width(), cluster.height().min(70.));
        let shape = capture_control_outline(cluster);
        self.c.path(&shape, Paint::Fill(self.p.field));
        self.c.path(&shape, Paint::Stroke { color: self.p.border, width: 1. });
        let selector_gap = 6_f32.min(((selector.width() - 2.).max(0.)) / 3.);
        let segment_width = ((selector.width() - selector_gap * 3.).max(0.) / 2.).min(112.);
        for b in Buffer::ALL {
            let seg = self.logical(selector, selector_gap + (segment_width + selector_gap) * b.index() as f32,
                selector.top + 6., segment_width, (selector.height() - 12.).max(0.));
            let title = self.slot(b);
            let selected = slot == b;
            let data = self.app.capture.buffers[b.index()];
            let recording = self.app.capture.ready && self.app.capture.recording == Some(b);
            let filled = self.app.capture.ready && data.full;
            let (fill, ink) = if selected && recording { (self.p.primary, self.p.on_primary) }
                else if selected && filled { (self.p.tertiary, self.p.on_tertiary) }
                else if selected { (alpha(self.p.primary_container, 0.74), alpha(self.p.on_primary_container, if data.enabled { 1. } else { 0.62 })) }
                else { (if recording { self.p.popup } else { 0 }, alpha(self.p.muted, if data.enabled { 1. } else { 0.30 })) };
            if fill != 0 { self.fill(seg, 16., fill); }
            let mut label_style = self.style(14., ink, Align::Start, 1, Weight::Semibold);
            label_style.line_height = 20.;
            let intrinsic = self.c.intrinsic_text_width(&title, label_style);
            let compact = seg.width() < 112.;
            let decoration = if compact { (seg.width() - intrinsic).max(0.) } else { seg.width() };
            let padding = if compact { 12_f32.min(((decoration - 25.).max(0.)) / 2.) } else { 12. };
            let available = (seg.width() - 2. * padding).max(0.);
            let glyph_space = (decoration - 2. * padding).max(0.);
            let glyph_width = 18_f32.min(glyph_space);
            let glyph_height = 18_f32.min((selector.height() - 12. - 22.).max(0.));
            let gap = 7_f32.min((glyph_space - glyph_width).max(0.));
            let measured = self.c.measure_text(&title, (available - glyph_width - gap).max(0.), label_style);
            let text_width = measured.width.min((available - glyph_width - gap).max(0.));
            let text_height = measured.height.min(seg.height());
            let start = (seg.width() - glyph_width - gap - text_width) / 2.;
            self.icon(if filled && b == Buffer::OneShot { Icon::Check } else if b == Buffer::OneShot { Icon::OneShot } else { Icon::Looping },
                self.logical(seg, start, seg.center().y - glyph_height / 2., glyph_width, glyph_height), ink);
            self.c.text(&title, self.logical(seg, start + glyph_width + gap, seg.center().y - text_height / 2., text_width, text_height), label_style);
            self.indication(&Control::Buffer(b), seg, 16.);
            self.node(Control::Buffer(b), seg, Role::Tab, title, None, !self.app.preparing(), selected, None, ACTIVATE);
        }
        let actions = [
            (Control::Full(slot), Icon::Save, self.label("record_all_memory", "Export full"), shared, self.p.ink),
            (Control::Range(slot), Icon::Range, self.label("export_range_title", "Export range"), shared, self.p.ink),
            (Control::Clear(slot), Icon::Clear, self.label("clear_buffer", "Clear"), shared && !playing, self.p.error),
            (Control::Library, Icon::Library, self.label("files_tab", "Files"), self.app.capture.save.is_none() && !self.app.export_starting(), self.p.ink),
        ];
        let spacing = 8_f32.min((action_row.width() - 48. * 4.).max(0.) / 5.);
        let mut remaining = (action_row.width() - spacing * 5.).max(0.);
        let share = remaining / 4.;
        let mut start = spacing;
        let height = (action_row.height() - 16.).clamp(0., 54.);
        for (i, (control, icon, label, enabled, ink)) in actions.into_iter().enumerate() {
            let width = if share < 48. { share } else { 54_f32.min(remaining - 48. * (3 - i) as f32) };
            remaining -= width;
            let rect = self.logical(action_row, start, action_row.top + 8., width, height);
            start += width + spacing;
            self.indication(&control, rect, 27.);
            self.c.save();
            if i != 3 { self.c.rotate_y(rect.center(), angle, depth); }
            let size = 25_f32.min(rect.width().min(rect.height()));
            self.icon(icon, Rect::xywh(rect.center().x - size / 2., rect.center().y - size / 2., size, size),
                if enabled { ink } else { alpha(self.p.muted, 0.28) });
            self.c.restore();
            self.action(control, rect, &label, enabled);
        }
        if let Some(progress) = self.app.capture.clear.clone().or_else(|| self.app.capture.save.clone()) {
            let cancel = if self.app.capture.clear.is_some() { Control::CancelClear(progress.owner) } else { Control::CancelExport(progress.owner) };
            self.home_progress(r, cluster.top - 12., &progress, cancel);
        } else if self.app.preparing() || self.app.export_starting() {
            let status = self.label("preparing_audio_selection", "Preparing audio selection");
            let request = self.app.preparation_request();
            self.home_progress(r, cluster.top - 12., &Progress { owner: 0, message: status, fraction: None, cancellable: request.is_some() },
                request.map_or(Control::Dismiss, Control::CancelPreparation));
        }
    }
    fn blob(&mut self, r: Rect, u: AudioBlobUniforms, fallback_correction: i16) -> bool {
        if r.width() <= 0. || r.height() <= 0. { return false; }
        // Renderer construction can fall back. Only the backend that actually draws
        // selects the readout ink and its own native pigment equation.
        if self.c.runtime_blob(r,&u) {return true;}
        let c = r.center();
        let base = r.width().min(r.height())*(0.095+u.life*(0.235+u.activity*0.018));
        let phase = u.time_seconds;
        let energy = u.energy;
        let average = |i| u.bands[i] * 0.34 + u.bands[i + 1] * 0.30 + u.bands[i + 2] * 0.21 + u.bands[i + 3] * 0.15;
        let low = average(0); let high = average(4);
        let mut pts = [Point::default(); 40];
        for (i, p) in pts.iter_mut().enumerate() {
            let a = i as f32 * std::f32::consts::TAU / 40. - std::f32::consts::FRAC_PI_2;
            let h3 = (a * 3. + phase * 0.78).sin();
            let h7 = (a * 7. - phase * 0.39 + 1.8).sin();
            let fold = energy * (h3 * (0.035 + 0.035 * low) + h7 * (0.008 + 0.018 * high));
            let radius = base + r.width().min(r.height()) * fold;
            *p = Point::new(c.x + radius * a.cos(), c.y + radius * a.sin());
        }
        let material = crate::blob::color_life(u.life,u.presence);
        let path = outline(&pts);
        let from = Point::new(r.left, r.top); let to = Point::new(r.right, r.bottom);
        self.c.save(); self.c.material_correction(i32::from(fallback_correction));
        self.c.path(&path, Paint::Fill(u.paused));
        self.c.gradient_path(&path, from, to, u.primary, u.tertiary, (unit(material) * 255.) as u8);
        if u.silence > 0. && u.presence > 0. {
            let positions = [0., 0.175, 0.35, 0.525, 0.7, 1.];
            let stops = positions.map(|position| {
                let t = unit(position / 0.7);
                (position, 0.35 + 0.65 * t * t * (3. - 2. * t))
            });
            self.c.masked_gradient_path(&path, from, to, crate::blob::muted(u.primary), crate::blob::muted(u.tertiary),
                RadialMask { center: c, radius: r.width().min(r.height()) * 0.33, stops: &stops,
                    opacity: unit(u.silence) * u.presence });
        }
        self.c.restore(); false
    }
    fn slot(&mut self, b: Buffer) -> String {
        if b == Buffer::OneShot { self.label("buffer_one_shot", "One-shot") } else { self.label("buffer_loop", "Looping") }
    }
    fn home_progress(&mut self, bounds: Rect, bottom: f32, progress: &Progress, cancel: Control) {
        let width = (bounds.width() - 36.).clamp(0., 420.);
        let r = Rect::xywh(bounds.center().x - width / 2., bottom - 66., width, 66.);
        self.card(r, 20.);
        self.text(&progress.message, self.logical(r, 14., r.top + 12., r.width() - if progress.cancellable { 66. } else { 28. }, 36.),
            14., self.p.ink, Align::Start, Weight::Medium, 2);
        self.progress(Rect::xywh(r.left + 14., r.bottom - 12., r.width() - 28., 4.), progress.fraction);
        if progress.cancellable {
            let label = if matches!(cancel, Control::CancelPreparation(_)) { self.label("close_sheet", "Close sheet") } else { self.label("cancel", "Cancel") };
            self.icon_button(cancel, self.end_slot(r, 0), Icon::Close, &label, true, self.p.ink);
        }
        self.static_node(&progress.message, r, Role::Progress);
    }
    pub(crate) fn library_incident_glyph(&mut self, r: Rect, open: f32) {
        let button = self.start_slot(self.top(r));
        let c = button.center();
        let size = 24.;
        let g = Rect::xywh(c.x - size / 2., c.y - size / 2., size, size);
        let hot = self.app.incidents.rows.iter().any(|i| !i.checked);
        let target = if hot { self.p.error } else { self.p.ink };
        // Interpolate the actual contours, preserving winding and the retained start slot.
        crate::glyph::back_to_warning(self.c, g, 1. - open, mix(self.p.ink, target, 1. - open), self.app.viewport.rtl);
    }
    pub(crate) fn library(&mut self, r: Rect, interactive: bool, open: f32) {
        self.library_toolbar(r, interactive, open);
        self.library_content(r, interactive);
    }
    pub(crate) fn library_toolbar(&mut self, r: Rect, interactive: bool, open: f32) {
        self.interactive = interactive;
        let top = Rect::xywh(r.left, r.top, r.width(), BAR);
        self.background(Rect::xywh(self.app.clip.left, top.top, self.app.clip.width(), top.height()));
        let selecting = !self.app.selected.is_empty();
        if selecting {
            let label = self.label("clear_selection", "Clear selection");
            self.icon_button(Control::Back, self.start_slot(top), Icon::Close, &label, true, self.p.ink);
            let label = self.label("multi_select", "Select all");
            self.icon_button(Control::SelectAll, self.end_slot(top, 2), Icon::SelectAll, &label, true, self.p.ink);
            let label = self.label("share_recording", "Share");
            self.icon_button(Control::ShareSelected, self.end_slot(top, 1), Icon::Share, &label, self.app.selected_batch_ready(), self.p.ink);
            let label = self.label("delete_recording", "Delete");
            self.icon_button(Control::DeleteSelected, self.end_slot(top, 0), Icon::Clear, &label, self.app.selected_batch_ready() && self.app.recording_delete_ready(), self.p.error);
            let count = self.app.selected.len();
            let title = i32::try_from(count).ok().and_then(|n|
                self.c.quantity_string("recordings_selected", n, &[ResourceArg::I32(n)]))
                .unwrap_or_else(|| format!("{count} selected"));
            self.text_center(&title, self.logical(top, 56., top.top, (top.width() - 204.).max(0.), top.height()), 18., self.p.ink, Align::Start, Weight::Medium);
            self.static_node(&title, top.inset(60., 0.), Role::Heading);
        } else {
            let label = self.label("back", "Back");
            if open >= 1. || !matches!(self.app.active_transition(), Some((Transition::Panel(Screen::Library), _, true))) {
                self.icon_button(Control::Back, self.start_slot(top), Icon::Back, &label, true, self.p.ink);
            } else {
                self.library_incident_glyph(top, open);
            }
            self.brand(top);
            let label = self.label("open_settings", "Open settings");
            self.icon_button(Control::Settings, self.end_slot(top, 0), Icon::Settings, &label,
                self.app.trim_save.is_none() && self.app.rename_save.is_none(), self.p.ink);
        }
    }
    pub(crate) fn library_content(&mut self, r: Rect, interactive: bool) {
        self.interactive = interactive;
        let top = self.top(r);
        let selecting = !self.app.selected.is_empty();
        let data = self.app.library.clone();
        let bottom = if data.undo.is_some() { 74. } else { 0. };
        let list = Rect::xywh(r.left, top.bottom, r.width(), r.bottom - top.bottom - bottom);
        let pull = self.app.pull + if data.refreshing { 20. } else { 0. };
        if pull > 0. {
            let w = 56.;
            self.progress(Rect::xywh(list.center().x - w * 0.5, list.top + 8., w, 4.),
                (!data.refreshing).then_some((pull / 40.).min(1.)));
        }
        let scroll = self.app.saved.library_scroll;
        let reveal = if interactive { self.app.playing_restore_reveal().cloned() } else { None };
        self.scroll_view(list, scroll, |s, start| {
            let mut y = start + 14. + pull.min(72.);
            let side = 18.;
            let w = (list.width() - 2. * side).max(0.);
            let x = list.left + side;
            if !data.pending.is_empty() {
                let title = s.label("saving", "Saving…");
                y += s.paragraph(&title, x, y, w, 16., s.p.ink, Role::Heading) + 8.;
                for job in data.pending.iter() {
                    let card = Rect::xywh(x, y, w, 65.);
                    if s.clip.intersect(card).is_some() {
                        s.card(card, 20.);
                        s.text(&job.name, card.inset(14., 0.).offset(0., 8.), 15., s.p.ink, Align::Start, Weight::Medium, 1);
                        s.text(&job.status, card.inset(14., 0.).offset(0., 30.), 12., s.p.muted, Align::Start, Weight::Regular, 1);
                        if let Some(f) = job.fraction { s.progress(Rect::xywh(x + 14., y + 52., w - 28., 3.), Some(f)); }
                        s.node(Control::Pending(job.id.clone()), card, Role::Progress, format!("{} · {}", job.name, job.status), None, true, false, None, &[]);
                    }
                    y += 73.;
                }
                if data.retry_saves {
                    let label = s.label("library_retry", "Retry");
                    s.button(Control::RetrySaves, Rect::xywh(x, y, w, 44.), &label, true, false);
                    y += 52.;
                }
            }
            if let Some(error) = &data.failure {
                let h = s.paragraph(error, x, y, w, 14., s.p.error, Role::Text);
                y += h + 6.;
                let label = s.label("library_retry", "Retry");
                s.button(Control::Refresh, Rect::xywh(x, y, w.min(120.), 42.), &label, !data.refreshing, false);
                y += 52.;
            }
            if data.visible_rows().next().is_none() && data.pending.is_empty() && data.failure.is_none() {
                let label = if data.authoritative { s.label("reverb_library_empty", "No recordings") }
                    else { s.label("reverb_loading_recordings", "Loading recordings…") };
                let mid = (list.top + list.bottom) * 0.5;
                s.text_center(&label, Rect::xywh(x, mid - 24., w, 48.), 18., s.p.muted, Align::Center, Weight::Medium);
                s.static_node(&label, Rect::xywh(x, mid - 24., w, 48.), Role::Text);
            }
            let mut previous: Option<&str> = None;
            let mut reveal_top = None;
            for row in data.visible_rows() {
                if previous != Some(row.day.as_str()) {
                    previous = Some(&row.day);
                    y += s.paragraph_key(Control::RecordingDay(row.day.clone()), &row.day, x + 3., y + 6., (w - 6.).max(0.), 14., s.p.muted, Role::Heading) + 14.;
                }
                let expanded = s.app.expanded.as_ref() == Some(&row.id);
                let trim = expanded && s.app.editor.as_ref().is_some_and(|e| e.target == Timeline::Recording(row.id.clone()));
                let close = if !selecting && s.app.modal.is_none() && !s.app.saved.about { s.app.child_close(Transition::ChildBack) } else { 0. };
                let height = 72. + if trim { 268. - 78. * close } else if expanded { 190. * (1. - close) } else { 0. };
                let card = Rect::xywh(x, y, w, height);
                if reveal.as_ref() == Some(&row.id) { reveal_top = Some(y - start); }
                if s.clip.intersect(card).is_some() { s.recording_row(card, row, expanded, trim); }
                y += height + 8.;
            }
            let end = y + 8.;
            if let Some(top) = reveal_top { s.app.measure_playing_restore(top.clamp(0.,(end-start-list.height()).max(0.))); }
            end
        });
        if let Some(undo) = data.undo {
            let outer = Rect::xywh(r.left + 18., r.bottom - 66., (r.width() - 36.).max(0.), 54.);
            self.card(outer, 19.);
            self.text_center(&undo.message, self.logical(outer, 12., outer.top, (outer.width() - 92.).max(0.), 54.), 13., self.p.ink, Align::Start, Weight::Medium);
            let label = self.label("undo", "Undo");
            self.button(Control::UndoDelete(undo.id), self.logical(outer, (outer.width() - 76.).max(0.), outer.top + 7., 66., 40.), &label, true, false);
        }
    }
    fn recording_row(&mut self, r: Rect, row: &Recording, expanded: bool, trim: bool) {
        let selected = self.app.selected.contains(&row.id);
        let enabled = self.app.row_actionable(row);
        self.card(r, 24.);
        let body = Rect::xywh(r.left, r.top, r.width(), 72.);
        if selected { self.fill(body, 24., self.p.secondary); }
        let leading = self.logical(body, 0., body.top, 72_f32.min(body.width()), 72.);
        let disc = leading.inset(13., 13.);
        self.fill(disc, 24., if selected { self.p.primary } else { self.p.secondary });
        self.icon(if selected { Icon::Check } else if self.app.playback.as_ref().is_some_and(|p| p.target == row.id && p.playing) {
            Icon::Pause
        } else { Icon::AudioFile }, disc.inset(11., 11.), if selected { self.p.on_primary } else { self.p.on_secondary });
        let text_w = (body.width() - 154.).max(0.);
        self.text(&row.name, self.logical(body, 72., body.top + 14., text_w, 26.), 16., self.p.ink, Align::Start, Weight::Medium, 1);
        self.text(&row.metadata, self.logical(body, 72., body.top + 40., text_w, 24.), 12., self.p.muted, Align::Start, Weight::Regular, 1);
        self.text_center(&row.time, self.logical(body, (body.width() - 82.).max(0.), body.top, 70., body.height()), 12., self.p.muted, Align::End, Weight::Regular);
        let control = Control::Recording(row.id.clone());
        self.indication(&control, body, 24.);
        self.node(control, body, Role::Row, row.name.clone(), Some(format!("{} · {}", row.time, row.metadata)),
            enabled, selected, None, LONG);
        self.node(Control::Leading(row.id.clone()), leading, Role::Button, row.name.clone(), None, enabled, selected, None, LONG);
        if expanded {
            self.line(Point::new(r.left + 14., body.bottom), Point::new(r.right - 14., body.bottom), self.p.border, 1.);
            let inner = Rect::xywh(r.left + 16., body.bottom + 12., r.width() - 32., r.bottom - body.bottom - 20.);
            self.clipped(inner, |s| {
                if trim { s.inline_trim(inner); } else { s.inline_player(inner, &row.id); }
            });
        }
    }

    fn waveform(&mut self, r: Rect, wave: &Waveform, start: f32, end: f32, morph: f32, frozen: Option<(Point, f32)>) {
        if self.clip.intersect(r).is_none() && frozen.is_none() { return; }
        let center = r.center();
        let p = unit(morph);
        if let Some((source, diameter)) = frozen {
            if p < 1. {
                let c = Point::new(source.x + (center.x - source.x) * p, source.y + (center.y - source.y) * p);
                let width = diameter + (r.width() - diameter) * p;
                let height = diameter + (r.height() - diameter) * p;
                // The zero pass is an analytic oval at both geometrically constrained endpoints.
                // Once settled, both playback and editors use the same waveform material.
                self.c.oval(Rect::xywh(c.x - width / 2., c.y - height / 2., width, height), Paint::Fill(self.p.primary));
                return;
            }
        }
        let columns = 112usize;
        let visible = unit(wave.visible_fraction);
        let phase = (self.app.now % 5000) as f32 * 0.004;
        let chord = |t: f32| (1. - (t * 2. - 1.).powi(2)).max(0.).sqrt();
        let mut outline = Vec::with_capacity(columns * 2 + 2);
        let envelope = |i: usize| {
            let t = i as f32 / columns as f32;
            if t <= visible && !wave.samples.is_empty() {
                let ix = ((wave.samples.len() - 1) as f32 * t).round() as usize;
                let amp = wave.samples[ix].abs();
                (0.035 + 0.915 * unit(amp)) * chord(t).powf(0.12)
            } else {
                (0.50 + (phase + 9. * t).sin() * 0.07) * chord(t)
            }
        };
        for i in 0..=columns { outline.push(Point::new(r.left + r.width() * i as f32 / columns as f32, center.y - r.height() * 0.5 * envelope(i))); }
        for i in (0..=columns).rev() { outline.push(Point::new(r.left + r.width() * i as f32 / columns as f32, center.y + r.height() * 0.5 * envelope(i))); }
        if wave.samples.is_empty() {
            self.c.oval(r, Paint::Fill(self.p.primary));
        } else {
            smooth_outline(self.c, &outline, alpha(self.p.primary, 0.28));
            let start = unit(start);
            let end = unit(end).max(start);
            let selected = Rect::xywh(r.left + r.width() * start, r.top, r.width() * (end - start), r.height());
            let primary = self.p.primary;
            self.clipped(selected, |s| smooth_outline(s.c, &outline, primary));
        }
    }
    fn puck(&mut self, r: Rect, playing: bool, enabled: bool) {
        if self.interactive {
            self.app.puck_rect = r;
            self.app.puck_hit_rect = self.clip.intersect(r).unwrap_or_default();
        }
        let center = r.center();
        let off = self.app.puck_offset(r);
        let pos = Point::new(center.x + off.x.clamp(-(r.width() / 2. - 25.).max(0.), (r.width() / 2. - 25.).max(0.)),
            center.y + off.y.clamp(-(r.height() / 2. - 24.).max(0.), (r.height() / 2. - 24.).max(0.)));
        let bend = (off.x.abs() / 60.).min(1.);
        let field = Rect::xywh(r.left + 10., center.y - 7., r.width() - 20., 14.);
        self.fill(field, 7., alpha(self.p.primary, 0.10 + bend * 0.06));
        let mid = |a: Point, b: Point| Point::new((a.x + b.x) * 0.5, (a.y + b.y) * 0.5);
        let span = mid(center, pos);
        let a = Point::new(field.left, center.y);
        let b = Point::new(field.right, center.y);
        self.c.path(&[PathVerb::Move(a),
            PathVerb::Cubic(Point::new(span.x, a.y - 7.), Point::new(pos.x - 30., pos.y - 26.), Point::new(pos.x, pos.y - 24.)),
            PathVerb::Cubic(Point::new(pos.x + 30., pos.y - 24.), Point::new(span.x, b.y - 7.), b),
            PathVerb::Cubic(Point::new(span.x, b.y + 7.), Point::new(pos.x + 30., pos.y + 24.), Point::new(pos.x, pos.y + 24.)),
            PathVerb::Cubic(Point::new(pos.x - 30., pos.y + 24.), Point::new(span.x, a.y + 7.), a), PathVerb::Close],
            Paint::Fill(alpha(self.p.primary, 0.12)));
        self.c.oval(Rect::xywh(center.x - 1.6, center.y - 1.6, 3.2, 3.2), Paint::Fill(alpha(self.p.ink, 0.18)));
        let puck = Rect::xywh(pos.x - 24., pos.y - 24., 48., 48.);
        self.card(puck, 24.);
        self.indication(&Control::Puck, puck, 24.);
        self.icon(if playing { Icon::Pause } else { Icon::Play }, puck.inset(12.5, 12.5),
            if enabled { self.p.ink } else { alpha(self.p.ink, 0.28) });
        let label = if playing { self.label("player_pause", "Pause") } else { self.label("player_play", "Play") };
        self.action(Control::Puck, Rect::xywh(pos.x - 32., pos.y - 32., 64., 64.), &label, enabled);
    }
    fn inline_player(&mut self, r: Rect, target: &RecordingId) {
        let play = self.app.playback.clone().filter(|p| &p.target == target);
        let Some(play) = play else {
            let label = self.label("recording_playback_preparing", "Preparing audio");
            self.progress(Rect::xywh(r.left + 14., r.center().y - 10., r.width() - 28., 4.), None);
            self.text_center(&label, r, 14., self.p.muted, Align::Center, Weight::Regular);
            return;
        };
        if let Some(err) = &play.error {
            self.paragraph(err, r.left, r.top + 14., r.width(), 14., self.p.error, Role::Text);
            let label = self.label("recording_open_external", "Open with another app");
            self.button(Control::External(target.clone()), Rect::xywh(r.left, r.bottom - 48., r.width(), 44.), &label, true, false);
            return;
        }
        let wave = Rect::xywh(r.left, r.top + 12., r.width(), 58.);
        let t = if play.duration > 0. { unit((play.position / play.duration) as f32) } else { 0. };
        self.waveform(wave, &play.waveform, 0., t, 1., None);
        let x = wave.left + wave.width() * t;
        self.line(Point::new(x, wave.top), Point::new(x, wave.bottom), self.p.ink, 1.);
        if self.interactive { self.app.timeline_rect = wave; }
        let time = format!("{} / {}", duration(play.position), duration(play.duration));
        self.text_center(&time, Rect::xywh(r.left, wave.bottom, r.width(), 24.), 12., self.p.muted, Align::Center, Weight::Regular);
        let label = self.tracking_label();
        self.node(Control::PlayerSeek, wave, Role::Slider, label, Some(time), play.prepared, false, None, SLIDER);
        self.puck(Rect::xywh(r.left, wave.bottom + 22., r.width(), (r.bottom - wave.bottom - 22.).max(0.)),
            play.playing, play.prepared);
    }
    fn tracking_label(&mut self) -> String { self.label("player_position", "Playback position") }
    fn inline_trim(&mut self, r: Rect) {
        if self.app.editor.is_none() { return; }
        let wave = Rect::xywh(r.left, r.top + 32., r.width(), 60.);
        self.selection_wave(wave, false, 1.);
        self.selection_times(Rect::xywh(r.left, r.top, r.width(), 26.));
        let playing = self.active_preview();
        let ready = self.app.trim_save.is_none() && !self.app.wheel_pending();
        self.puck(Rect::xywh(r.left, r.top + 99., r.width(), 96.), playing, ready);
        let cancel = self.label("cancel", "Cancel");
        let save = if ready { self.label("trim_save_copy", "Save copy") } else { self.label("trim_saving", "Saving trim…") };
        let w = (r.width() - 8.) * 0.5;
        self.button(Control::TrimCancel, self.logical(r, 0., r.bottom - 49., w, 45.), &cancel, ready, false);
        self.button(Control::TrimSave, self.logical(r, w + 8., r.bottom - 49., w, 45.), &save, ready, true);
    }
    fn range_export(&mut self, r: Rect) {
        let w = (r.width() - 36.).max(0.);
        let x = r.left + 18.;
        let title = self.label("export_range_title", "Export range");
        let morph = self.app.editor.as_ref().map_or(1., |e| {
            if self.app.appearance.animator_scale == 0. { 1. } else {
                1. - (1. - (self.app.now.saturating_sub(e.opened_at) as f32 / 300.).min(1.)).powi(3)
            }
        });
        let close = self.app.child_close(Transition::Range);
        let morph = morph * (1. - close);
        let ready = morph >= 0.995 && close == 0. && self.app.capture.ready;
        let controls_h = r.height().min(70.);
        let bottom = (r.height()-controls_h).clamp(0.,18.);
        let body_h = (r.height()-controls_h-bottom).max(0.);
        let compact = !self.app.range_wheel_visible();
        let wheel_h = if compact {0.} else {body_h.min(160.)};
        let wheel_gap = if compact {0.} else {(body_h-wheel_h).min(4.)};
        let timeline_h = (body_h-wheel_h-wheel_gap).min(if compact {232.} else {250.});
        let fine_gap = (body_h-wheel_h-wheel_gap-timeline_h).min(if compact {2.} else {8.});
        let fine_h = (body_h-wheel_h-wheel_gap-timeline_h-fine_gap).min(if compact {120.} else {132.});
        let content_h = wheel_h+wheel_gap+timeline_h+fine_gap+fine_h;
        let top = r.top+(body_h-content_h)*0.5;
        let timeline_top = top+wheel_h+wheel_gap;
        let wave = Rect::xywh(x,timeline_top+timeline_h.min(70.),w,(timeline_h-70.).clamp(0.,162.));
        self.selection_wave(wave, true, morph);
        if morph <= 0.7 { return; }
        self.text_center(&title, Rect::xywh(x,timeline_top,w,timeline_h.min(34.)), 22., self.p.ink, Align::Center, Weight::Medium);
        self.selection_times(Rect::xywh(x, wave.top - 36., w, 32.));
        if !compact {
            let label = self.label("range_export_duration", "Range duration");
            self.duration_wheel(crate::state::WheelKind::Duration,Rect::xywh(r.left+24.,top,(r.width()-48.).max(0.),wheel_h),label,ready);
        }
        let unlocked = ready && !self.app.wheel_pending();
        self.puck(Rect::xywh(x,timeline_top+timeline_h+fine_gap,w,fine_h), self.active_preview(), unlocked);
        let cancel = self.label("cancel", "Cancel");
        let export = self.label("export", "Export");
        let button_w = (w - 8.).max(0.) * 0.5;
        let controls = Rect::xywh(x,r.top+body_h,w,controls_h);
        let button_h = controls_h.min(44.);
        let button_y = controls.top+(controls_h-button_h)*0.5;
        self.button(Control::Back, self.logical(controls, 0., button_y, button_w, button_h), &cancel, unlocked, false);
        self.button(Control::Export, self.logical(controls, button_w + 8., button_y, button_w, button_h), &export, unlocked, true);
    }
    fn duration_wheel(&mut self, kind: crate::state::WheelKind, r: Rect, label: String, enabled: bool) {
        if r.width() <= 0. || r.height() <= 0. { return; }
        if self.interactive { self.app.place_wheel(kind,r); }
        let wheel = self.app.wheel(kind);
        let columns = wheel.columns; let parts = wheel.parts(); let maximum = wheel.maximum;
        let error = wheel.error_mask(); let description = wheel.description();
        let [ink,muted,border,error_color] = self.app.wheel_colors();
        let profile_width = r.width()*0.19;
        let profile_start = r.right-profile_width;
        let time_width = (r.width()-profile_width-14.).max(1.);
        let column_width = time_width/3.;
        let center_y = r.center().y-0.75;
        let centers = [r.left+column_width*0.5,r.left+column_width*1.5,r.left+column_width*2.5,profile_start+profile_width*0.5];
        self.c.save(); self.c.clip_rect(r);
        let pigment = |color: Color, opacity: f32| (color&0x00ffffff)|((unit(opacity)*255.) as u32)<<24;
        for (i,column) in columns.iter().enumerate() {
            let base = column.position.floor() as i64;
            let half_width = if i == 3 {profile_width*0.34} else {column_width*0.38};
            let mut previous: Option<(f32,f32,f32,f32)> = None;
            for offset in -4..=3 {
                let relative = (base.saturating_add(offset) as f64+0.5-column.position) as f32;
                let absolute = relative.abs();
                if absolute >= 2.12 { continue; }
                let radians = relative*42.*std::f32::consts::PI/180.;
                let cosine = radians.cos();
                if cosine <= 0. { continue; }
                let y = center_y+radians.sin()*52.;
                let projection = 320./(320.-(cosine*52.-52.));
                let half_width = half_width*projection*(1.-absolute.min(1.8)*0.035);
                let (left,right) = (centers[i]-half_width,centers[i]+half_width);
                let opacity = 0.36*cosine*(0.35+unit((2.12-absolute)/0.75)*0.65);
                self.line(Point::new(left,y),Point::new(right,y),pigment(border,opacity),1.);
                if let Some((pl,pr,py,pa)) = previous {
                    let color = pigment(border,opacity.min(pa));
                    self.line(Point::new(pl,py),Point::new(left,y),color,1.);
                    self.line(Point::new(pr,py),Point::new(right,y),color,1.);
                }
                previous = Some((left,right,y,opacity));
            }
        }
        self.line(Point::new(profile_start-7.,r.top),Point::new(profile_start-7.,r.bottom),pigment(border,0.60),1.);
        let mut colon = self.style(25.,muted,Align::Center,1,Weight::Bold);
        colon.line_height = 0.; colon.rtl = false;
        for (i,mask) in [(1,1),(2,3)] {
            colon.color = if error&mask != 0 {error_color} else {muted};
            self.c.centered_text(":",Point::new(r.left+column_width*i as f32,center_y),colon);
        }
        for (i,column) in columns.iter().enumerate() {
            let base = column.position.floor() as i64;
            let selected = column.position.round_ties_even() as i64;
            for offset in -3..=3 {
                let logical = base.saturating_add(offset);
                let relative = (logical as f64-column.position) as f32;
                let absolute = relative.abs();
                if absolute >= 2.34 { continue; }
                let radians = relative*42.*std::f32::consts::PI/180.;
                let cosine = radians.cos();
                if cosine <= 0. { continue; }
                let value = column.value(logical);
                let over = if i == 3 {false} else if logical == selected {error&(1<<i) != 0} else {
                    let mut candidate = parts; candidate[i] = value;
                    f64::from(candidate[0])*3600.+f64::from(candidate[1])*60.+f64::from(candidate[2]) > maximum
                };
                let center_mix = unit(1.-absolute/0.85);
                let channel = |shift| {
                    let from = ((muted>>shift)&255) as f32; let to = ((ink>>shift)&255) as f32;
                    (from+(to-from)*center_mix) as u32
                };
                let face_ink = if over {error_color} else {0xff000000|channel(16)<<16|channel(8)<<8|channel(0)};
                let opacity = (cosine.max(0.18)*(0.55+unit((2.34-absolute)/0.42)*0.45)).min(1.);
                let mut style = self.style(if i == 3 {14.} else {25.},pigment(face_ink,opacity),Align::Center,1,if i == 3 {Weight::Bold} else {Weight::Regular});
                style.line_height = 0.; style.rtl = false;
                let center = Point::new(centers[i],center_y+radians.sin()*52.);
                let scale = 320./(320.-(cosine*52.-52.))*(1.-absolute.min(1.5)*0.05);
                let text = if i == 3 {format!("{}x",[1,5,15][value as usize])} else {format!("{value:02}")};
                self.c.save(); self.c.scale(center,scale,scale*cosine);
                self.c.centered_text(&text,center,style);
                self.c.restore();
            }
        }
        self.c.restore();
        let control = if kind == crate::state::WheelKind::Duration {Control::Duration} else {Control::NotificationWheel};
        let ready = enabled && self.app.wheel_ready(kind);
        self.node(control,r,Role::Slider,label,Some(description),ready,false,None,
            if self.app.wheel_pending() {&[SemanticAction::Focus,SemanticAction::ClearFocus]} else {&[SemanticAction::Increment,SemanticAction::Decrement]});
    }
    fn active_preview(&self) -> bool {
        self.app.preview.as_ref().zip(self.app.editor.as_ref()).is_some_and(|(p, e)| p.target == e.target && p.playing)
    }
    fn selection_times(&mut self, r: Rect) {
        if let Some(e) = self.app.editor.as_ref() {
            let times = [range_time(e.selection.start), range_time(e.selection.end)];
            for (i, time) in times.into_iter().enumerate() {
                let side = self.logical(r, r.width() * i as f32 * 0.5, r.top, r.width() * 0.5, r.height());
                self.text_center(&time, side, 14., self.p.ink, if i == 0 { Align::Start } else { Align::End }, Weight::Medium);
            }
        }
    }
    fn selection_wave(&mut self, r: Rect, range: bool, p: f32) {
        let Some(e) = &self.app.editor else { return; };
        let wave = e.data.waveform.clone();
        let sel = e.selection;
        let total = e.data.duration;
        let frozen = if range { e.frozen_blob } else { None };
        let enabled = self.app.trim_save.is_none() && !self.app.wheel_pending();
        let start = unit((sel.start / total) as f32);
        let end = unit((sel.end / total) as f32);
        self.waveform(r, &wave, start, end, p, frozen);
        if p < 0.995 { return; }
        if self.interactive && enabled { self.app.timeline_rect = r; }
        let label = self.label("export_range_title", "Export range");
        self.node(Control::RangeSeek, r, Role::Slider, label, Some(duration(sel.end - sel.start)), enabled, false, None, SLIDER);
        for (edge, f) in [(Edge::Start, start), (Edge::End, end)] {
            let x = r.left + r.width() * f;
            let active = sel.edge == edge;
            let ink = if active { self.p.ink } else { self.p.tertiary };
            let marker = r.inset(0., r.height() * 0.015);
            self.line(Point::new(x, marker.top), Point::new(x, marker.bottom), ink, if active { 2. } else { 1. });
            self.fill(Rect::xywh(x - 4., r.center().y - 7., 8., 14.), 3., ink);
            let label = match (range, edge) {
                (true, Edge::Start) => self.label("range_start_accessibility", "Range start"),
                (true, Edge::End) => self.label("range_end_accessibility", "Range end"),
                (false, Edge::Start) => self.label("trim_start_accessibility", "Trim start"),
                (false, Edge::End) => self.label("trim_end_accessibility", "Trim end"),
            };
            let left = (x - 15.).max(r.left - 8.);
            self.node(Control::Marker(u8::from(edge == Edge::End)), Rect::xywh(left, r.top - 4., 30., r.height() + 8.),
                Role::Slider, label, Some(range_time(sel.start + (sel.end - sel.start) * f64::from(u8::from(edge == Edge::End)))),
                enabled, active, None, SLIDER);
        }
        if let Some(preview) = self.app.preview.as_ref().filter(|p| self.app.editor.as_ref().is_some_and(|e| e.target == p.target)) {
            let x = r.left + r.width() * unit((preview.position / total) as f32);
            self.line(Point::new(x, r.top), Point::new(x, r.bottom), alpha(self.p.ink, 0.68), 1.);
        }
    }

    pub(crate) fn settings(&mut self, r: Rect) {
        let top = self.top(r);
        let dirty = self.app.dirty() && self.app.settings_ready();
        let title = self.label("settings_title", "Settings");
        let nav = if dirty { self.label("undo", "Undo") } else { self.label("back", "Back") };
        self.icon_button(Control::Back,self.logical(top,4.,top.top+5.,48.,48.),if dirty {Icon::Undo} else {Icon::Back},&nav,!self.app.wheel_pending(),self.p.ink);
        self.text_center(&title,top.inset(58.,0.),22.,self.p.ink,Align::Center,Weight::Medium);
        if dirty || self.app.saving_settings() {
            let label = self.label("done", "Done");
            self.icon_button(Control::Done, self.end_slot(top, 0), Icon::Check, &label, dirty && self.app.settings_commit_ready(), self.p.primary);
        }
        let viewport = Rect::xywh(r.left, top.bottom, r.width(), r.bottom - top.bottom);
        let Some(draft) = self.app.saved.settings.clone() else {
            let status = self.app.settings_failure().map(str::to_owned)
                .unwrap_or_else(|| self.label("updating_buffer_retention", "Updating buffer retention…"));
            self.loading(viewport, &status);
            return;
        };
        let config = self.app.settings.clone().unwrap_or_default();
        let ready = self.app.settings_ready();
        let permissions = self.app.permissions;
        let scroll = self.app.saved.settings_scroll;
        self.scroll_view(viewport, scroll, |s, start| {
            let x = viewport.left + 18.;
            let w = (viewport.width() - 36.).max(0.);
            let mut y = start + 13.;
            let v = &draft.value;
            if permissions.battery == Access::Needed || v.auto_start && (permissions.overlay == Access::Needed || permissions.notifications == Access::Needed) {
                for (permission, show, key, fallback) in [
                    (Permission::Battery, permissions.battery == Access::Needed, "background_use_restricted", "Background use restricted"),
                    (Permission::Notifications, v.auto_start && permissions.notifications == Access::Needed, "settings_resume_notification_blocked", "Review restart notifications"),
                    (Permission::Overlay, v.auto_start && permissions.overlay == Access::Needed, "settings_restart_access_missing", "Review restart access"),
                ] {
                    if !show { continue; }
                    let row = Rect::xywh(x, y, w, 50.);
                    let label = s.label(key, fallback);
                    s.card(row, 22.);
                    s.icon(Icon::Warning, s.logical(row, 12., y + 13., 24., 24.), s.p.error);
                    s.text_center(&label, s.logical(row, 46., y, w - 58., 50.), 14., s.p.ink, Align::Start, Weight::Medium);
                    s.indication(&Control::Permission(permission), row, 22.);
                    s.action(Control::Permission(permission), row, &label, ready);
                    y += 59.;
                }
            }
            let theme = s.label("native_theme_title", "Theme");
            y += s.paragraph(&theme, x + 4., y, w - 8., 16., s.p.ink, Role::Heading) + 8.;
            let themes = [s.label("native_theme_system", "System"), s.label("native_theme_light", "Light"), s.label("native_theme_dark", "Dark")];
            s.segment(Choice::Theme, Rect::xywh(x, y, w, 46.), &themes,
                match v.theme { Theme::System => 0, Theme::Light => 1, Theme::Dark => 2 }, ready);
            y += 63.;

            let title = s.label("retention_mode_title", "Retention");
            y += s.paragraph(&title, x + 4., y, w - 8., 16., s.p.ink, Role::Heading) + 8.;
            let modes = [s.label("retention_time_label", "Time"), s.label("retention_size_mode_label", "Size")];
            s.segment(Choice::Retention, Rect::xywh(x, y, w, 46.), &modes, (v.retention == Retention::Size) as usize, ready);
            y += 52.;
            let bytes_per_second = u64::from(v.input.hz) * v.input.sample_format.bytes() *
                if v.input.channels == Channels::Stereo { 2 } else { 1 };
            for b in Buffer::ALL {
                let i = b.index();
                let slot = if b == Buffer::Looping { s.label("retention_loop_label", "Loop") } else { s.slot(b) };
                let (field, text, estimate) = if v.retention == Retention::Time {
                    let mib = ((bytes_per_second as f64 * f64::from(v.seconds[i]) / 1_048_576.).round() as i64).to_string();
                    let estimate = s.c.string_args("retention_size_estimate", &[ResourceArg::Text(&mib)])
                        .unwrap_or_else(|| format!("≈ {mib} MiB"));
                    (TextField::RetentionTime(b), &draft.time_text[i], estimate)
                } else {
                    let seconds = v.bytes[i] / bytes_per_second.max(1);
                    let minutes = if seconds % 60 == 0 { (seconds / 60).to_string() } else {
                        let tenths = seconds / 6 + u64::from(seconds % 6 >= 3);
                        format!("{}.{}", tenths / 10, tenths % 10)
                    };
                    let estimate = s.c.string_args("retention_time_estimate", &[ResourceArg::Text(&minutes)])
                        .unwrap_or_else(|| format!("≈ {minutes} min"));
                    (TextField::RetentionSize(b), &draft.size_text[i], estimate)
                };
                let row = Rect::xywh(x, y, w, 62.);
                s.card(row, 21.);
                s.icon(if b == Buffer::OneShot { Icon::OneShot } else { Icon::Looping }, s.logical(row, 12., y + 19., 24., 24.), s.p.primary);
                s.text(&slot, s.logical(row, 45., y + 10., w - 160., 24.), 14., s.p.ink, Align::Start, Weight::Medium, 1);
                s.text(&estimate, s.logical(row, 45., y + 32., w - 143., 23.), 12., s.p.muted, Align::Start, Weight::Regular, 1);
                let field_rect = s.logical(row, (w - 100.).max(0.), y + 8., 90_f32.min(w), 46.);
                s.edit_field(field, field_rect, &slot, text, ready);
                if ready && s.interactive && s.app.pending_retention_focus == Some(b) {
                    s.app.pending_retention_focus = None;
                    s.app.focus = Some(s.app.semantic_id(&Control::Edit(field)));
                    if !viewport.contains(field_rect.center()) {
                        s.app.saved.settings_scroll = (y - start - 24.).max(0.);
                        s.app.focus_scroll_redraw = true;
                    }
                }
                y += 68.;
            }
            y += 14.;
            let audio = s.label("recording_settings_title", "Audio");
            y += s.paragraph(&audio, x + 4., y, w - 8., 16., s.p.ink, Role::Heading) + 8.;
            for choice in [Choice::Channels, Choice::Format, Choice::Rate, Choice::Source, Choice::Route] {
                let title = s.choice_name(choice);
                let choices = s.choices(choice, &config);
                let current = current_choice(choice, &config, v);
                let shown = choices.get(current).cloned().unwrap_or_else(|| "—".into());
                let row = Rect::xywh(x, y, w, 48.);
                s.card(row, 20.);
                s.text_center(&title, s.logical(row, 12., y, w * 0.46, 48.), 14., s.p.ink, Align::Start, Weight::Medium);
                s.text_center(&shown, s.logical(row, w * 0.46 + 4., y, w * 0.54 - 18., 48.), 14., s.p.primary, Align::End, Weight::Medium);
                s.indication(&Control::Choice(choice), row, 20.);
                s.node(Control::Choice(choice), row, Role::Button, title, Some(shown), ready && !choices.is_empty(), false, None, ACTIVATE);
                y += 51.;
            }
            y += 6.;
            y = s.audio_options(x, y, w, &v.audio, ready, config.can_compress);
            let notification = s.label("feature_notification_save", "Save from notification");
            let row = Rect::xywh(x, y, w, 54.);
            s.card(row, 20.);
            s.toggle(Control::Notification, row, &notification, v.quick_save, ready);
            y += 57.;
            if s.app.notification_wheel_present() {
                let fraction = s.app.notification_wheel_fraction();
                let height = (176.*fraction).round();
                let wheel = Rect::xywh(x+14.,y+8.,(w-28.).max(0.),160.);
                let interactive = s.interactive;
                s.interactive &= v.quick_save;
                s.c.save_layer_alpha(wheel,(fraction*255.).round() as u8);
                s.clipped(Rect::xywh(x,y,w,height),|s| s.duration_wheel(crate::state::WheelKind::Notification,wheel,notification,ready));
                s.c.restore(); s.interactive = interactive;
                y += height;
            }
            let auto = s.label("auto_start_title", "Auto-start after restart");
            let row = Rect::xywh(x, y, w, 54.);
            s.card(row, 20.);
            s.toggle(Control::AutoStart, row, &auto, v.auto_start, ready);
            y += 72.;
            let tiles = s.label("tiles_ui_title", "Quick Settings tiles");
            y += s.paragraph(&tiles, x + 4., y, w - 8., 16., s.p.ink, Role::Heading) + 8.;
            for tile in &config.tiles {
                let row = Rect::xywh(x, y, w, 58.);
                s.card(row, 20.);
                s.text_center(&tile.label, s.logical(row, 12., y, w - 113., 58.), 14., s.p.ink, Align::Start, Weight::Medium);
                let add = s.label("tiles_ui_add", "Add to Quick Settings");
                s.icon_button(Control::TileAdd(tile.id.clone()), s.end_slot(row, 1), Icon::Plus, &add,
                    ready && config.tile_error.is_none() && tile.added != Some(true), s.p.primary);
                let del = s.label("tiles_ui_delete", "Delete tile");
                s.icon_button(Control::TileDelete(tile.id.clone()), s.end_slot(row, 0), Icon::Clear, &del,
                    ready && config.tile_error.is_none(), s.p.error);
                y += 62.;
            }
            if let Some(error) = &config.tile_error {
                y += s.paragraph(error, x + 4., y, w - 8., 13., s.p.error, Role::Text) + 4.;
                let retry = s.label("tiles_ui_retry", "Retry");
                s.button(Control::RetryTiles, Rect::xywh(x, y, w, 42.), &retry, ready, false);
                y += 46.;
            }
            let new_tile = s.label("tiles_ui_create", "New quick-save tile");
            s.button(Control::TileNew, Rect::xywh(x, y, w, 46.), &new_tile, ready && config.tile_capacity && config.tile_error.is_none(), false);
            y += 62.;
            let storage = s.label("storage_settings_title", "Storage");
            y += s.paragraph(&storage, x + 4., y, w - 8., 16., s.p.ink, Role::Heading) + 8.;
            let caption = if !config.directory_label.is_empty() { config.directory_label.clone() }
                else if v.directory.is_none() { "Music/Reverb".into() }
                else { v.directory.as_deref().unwrap_or("").into() };
            y += s.paragraph(&caption, x + 4., y + 3., w - 8., 14., s.p.muted, Role::Text) + 12.;
            let choose = s.label("choose_folder", "Choose");
            let default = s.label("default_folder", "Default");
            let half = (w - 8.).max(0.) * 0.5;
            let row = Rect::xywh(x, y, w, 44.);
            s.button(Control::ChooseDirectory, s.logical(row, 0., y, half, 44.), &choose, ready, false);
            s.button(Control::DefaultDirectory, s.logical(row, half + 8., y, half, 44.), &default, ready && v.directory.is_some(), false);
            y += 48.;
            let label = s.label("move_recordings", "Move existing");
            s.button(Control::MoveExisting, Rect::xywh(x, y, w, 46.), &label, s.app.settings_commit_ready() && config.can_move, false);
            y += 56.;
            for permission in [Permission::AllFiles, Permission::Recovery] {
                if permissions.access(permission) != Access::Needed { continue; }
                let label = if permission == Permission::AllFiles {
                    s.label("all_files_access_settings", "Manage all files access")
                } else { s.label("audio_read_access_settings", "Review audio access") };
                s.button(Control::Permission(permission), Rect::xywh(x, y, w, 44.), &label, ready, false);
                y += 48.;
            }
            y + 12.
        });
        if let Some(status) = self.app.settings_failure().map(str::to_owned) {
            self.notice(r, &status, true);
        } else if self.app.saving_settings() {
            self.progress(Rect::xywh(top.left + 18., top.bottom - 3., top.width() - 36., 3.), None);
        }
    }

    fn loading(&mut self, r: Rect, label: &str) {
        let center = r.center();
        self.progress(Rect::xywh(center.x - 34., center.y - 20., 68., 4.), None);
        let text = Rect::xywh(r.left + 18., center.y, r.width() - 36., 62.);
        self.text(label, text, 15., self.p.muted, Align::Center, Weight::Regular, 2);
        self.static_node(label, text, Role::Progress);
    }
    fn segment(&mut self, choice: Choice, r: Rect, labels: &[String], chosen: usize, enabled: bool) {
        self.card(r, r.height() * 0.5);
        let per = r.width() / labels.len().max(1) as f32;
        for (i, label) in labels.iter().enumerate() {
            let slot = self.logical(r, i as f32 * per, r.top, per, r.height());
            if chosen == i { self.fill(slot.inset(2., 2.), r.height() * 0.5, self.p.primary); }
            self.text_center(label, slot.inset(5., 0.), 14., if chosen == i { self.p.on_primary } else { self.p.ink }, Align::Center, Weight::Medium);
            let Some(value) = self.app.pick_value(choice, i) else { continue; };
            let control = Control::Pick(value);
            self.indication(&control, slot, r.height() * 0.5);
            self.node(control, slot, Role::Tab, label.clone(), None, enabled, chosen == i, None, ACTIVATE);
        }
    }
    fn edit_field(&mut self, field: TextField, r: Rect, label: &str, value: &str, enabled: bool) {
        let control = Control::Edit(field);
        self.fill(r, 14., self.p.popup);
        self.stroke(r, 14., if self.app.text_editor().is_some_and(|e| e.field == field) { self.p.primary } else { self.p.border }, 1.);
        self.indication(&control, r, 14.);
        self.text_center(value, r.inset(8., 0.), 15., self.p.ink, if field == TextField::Rename { Align::Start } else { Align::Center }, Weight::Medium);
        self.node(control, r, Role::TextField, label.into(), Some(value.into()), enabled, false, None, &[SemanticAction::Activate, SemanticAction::SetText]);
    }
    fn choice_name(&mut self, choice: Choice) -> String {
        match choice {
            Choice::Theme => self.label("native_theme_title", "Theme"), Choice::Retention => self.label("retention_mode_title", "Retention"),
            Choice::Channels => self.label("channel_mode_label", "Channels"), Choice::Format => self.label("sample_format_label", "Bit depth"),
            Choice::Rate => self.label("sample_rate_label", "Rate"), Choice::Source => self.label("audio_source_label", "Source"),
            Choice::Route => self.label("input_route_label", "Route"),
        }
    }
    fn choices(&mut self, choice: Choice, data: &SettingsData) -> Vec<String> {
        match choice {
            Choice::Channels => data.channels.iter().map(|v| match v {
                Channels::Mono => self.label("channel_mode_mono", "Mono"), Channels::Stereo => self.label("channel_mode_stereo", "Stereo"),
            }).collect(),
            Choice::Format => data.formats.iter().map(|v| match v {
                SampleFormat::U8 => self.label("sample_format_pcm_8", "8-bit integer"),
                SampleFormat::I16 => self.label("sample_format_pcm_16", "16-bit integer"),
                SampleFormat::F32 => self.label("sample_format_float_32", "32-bit float"),
            }).collect(),
            Choice::Rate => data.rates.iter().map(|rate| format!("{rate} Hz")).collect(),
            Choice::Source => data.sources.iter().map(|v| {
                let (key, fallback) = match v {
                    Source::VoiceRecognition => ("audio_source_voice_recognition", "Voice"),
                    Source::VoiceCommunication => ("audio_source_voice_communication", "Voice comm"),
                    Source::VoicePerformance => ("audio_source_voice_performance", "Voice perf"),
                    Source::Camcorder => ("audio_source_camcorder", "Camcorder"),
                    Source::Default => ("audio_source_default", "Default"),
                    Source::Mic => ("audio_source_mic", "Mic"),
                    Source::Unprocessed => ("audio_source_unprocessed", "Unprocessed"),
                    Source::VoiceCall => ("audio_source_voice_call", "Voice call"),
                    Source::VoiceUplink => ("audio_source_voice_uplink", "Voice uplink"),
                    Source::VoiceDownlink => ("audio_source_voice_downlink", "Voice downlink"),
                    Source::RemoteSubmix => ("audio_source_remote_submix", "Remote submix"),
                };
                self.label(key, fallback)
            }).collect(),
            Choice::Route => data.routes.iter().map(|v| match v {
                Route::System => self.label("input_route_auto", "System"), Route::BuiltinMic => self.label("input_route_builtin_mic", "Prefer mic"),
            }).collect(),
            _ => Vec::new(),
        }
    }
    fn audio_options(&mut self, x: f32, mut y: f32, w: f32, audio: &AudioEdits, ready: bool, can_compress: bool) -> f32 {
        let compressed = audio.output == Output::Flac;
        let row = Rect::xywh(x, y, w, 54.);
        self.card(row, 20.);
        let label = self.label("output_compression", "Output compression");
        self.toggle(Control::Compression, row, &label, compressed, ready && (can_compress || compressed));
        y += 57.;
        if compressed {
            let label = self.label("compression_level", "Compression level");
            let slider = Rect::xywh(x, y, w, 48.);
            let value = audio.compression.min(8);
            self.card(slider, 20.);
            self.text_center(&format!("{label} · {value}"), slider, 14., self.p.ink, Align::Center, Weight::Medium);
            self.progress(Rect::xywh(x + 12., y + 38., w - 24., 3.), Some(value as f32 / 8.));
            self.node(Control::CompressionLevel, slider, Role::Slider, label, Some(value.to_string()), ready, false, None, SLIDER);
            y += 51.;
        }
        if !can_compress {
            let note = self.label("flac_pcm_required", "Choose 16-bit capture for FLAC export. WAV preserves the other capture formats.");
            y += self.paragraph(&note, x + 8., y + 3., w - 16., 12., self.p.muted, Role::Text) + 11.;
        }
        let row = Rect::xywh(x, y, w, 54.);
        self.card(row, 20.);
        let label = self.label("silence_title", "Skip silence");
        self.toggle(Control::Silence, row, &label, audio.skip_silence, ready);
        y += 57.;
        if audio.skip_silence {
            let height = 125.;
            let r = Rect::xywh(x, y, w, height + 100.);
            self.card(r, 22.);
            let curve = Rect::xywh(x + 16., y + 12., w - 32., height);
            if self.interactive { self.app.timeline_rect = curve; }
            for i in 0..=4 {
                let y = curve.top + curve.height() * i as f32 / 4.;
                self.line(Point::new(curve.left, y), Point::new(curve.right, y), self.p.border, 1.);
            }
            let input = if self.app.screen() == Screen::Onboarding {
                self.app.onboarding.as_ref().map(|d| d.input)
            } else { self.app.saved.settings.as_ref().map(|d| d.value.input) };
            let histogram = audio.histogram.as_ref().filter(|h| Some(h.input) == input);
            let progress = self.app.calibration_progress.clone();
            let peaks = progress.as_ref().map(|p| &p.peaks).or_else(|| histogram.map(|h| &h.peaks));
            if let Some(peaks) = peaks {
                let mut path = Vec::with_capacity(99);
                path.push(PathVerb::Move(Point::new(curve.left, curve.bottom)));
                for (i, band) in peaks.iter().enumerate() {
                    path.push(PathVerb::Line(Point::new(curve.left + curve.width() * i as f32 / 95.,
                        curve.top + curve.height() * unit(-*band / 96.))));
                }
                path.push(PathVerb::Line(Point::new(curve.right, curve.bottom)));
                path.push(PathVerb::Close);
                self.c.path(&path, Paint::Fill(alpha(self.p.muted, 66. / 255.)));
            }
            let mut cutoff = Vec::with_capacity(audio.curve.len() + 3);
            for (i, pt) in audio.curve.iter().enumerate() {
                let p = Point::new(curve.left + curve.width() * unit((pt.hz.max(20) as f32 / 20.).ln() / 1000_f32.ln()),
                    curve.top + curve.height() * unit(-(pt.dbfs as f32) / 96.));
                cutoff.push(if i == 0 { PathVerb::Move(p) } else { PathVerb::Line(p) });
            }
            if !cutoff.is_empty() {
                cutoff.extend([PathVerb::Line(Point::new(curve.right, curve.bottom)),
                    PathVerb::Line(Point::new(curve.left, curve.bottom)), PathVerb::Close]);
                self.c.path(&cutoff, Paint::Fill(alpha(self.p.primary, 24. / 255.)));
            }
            let rate = if self.app.screen() == Screen::Onboarding { input.map(|i| i.hz) }
                else { histogram.map(|h| h.measured_hz).or_else(|| input.map(|i| i.hz)) };
            if let Some(maximum) = rate.map(|r| (r / 2).min(20_000)).filter(|r| *r < 20_000) {
                let x = curve.left + curve.width() * unit((maximum.max(20) as f32 / 20.).ln() / 1000_f32.ln());
                self.fill(Rect::xywh(x, curve.top, curve.right - x, curve.height()), 0., alpha(self.p.muted, 35. / 255.));
                self.line(Point::new(x, curve.top), Point::new(x, curve.bottom), alpha(self.p.muted, 100. / 255.), 1.);
            }
            let mut prior = None;
            for (i, pt) in audio.curve.iter().enumerate() {
                let point = Point::new(curve.left + curve.width() * unit((pt.hz.max(20) as f32 / 20.).ln() / 1000_f32.ln()),
                    curve.top + curve.height() * unit(-(pt.dbfs as f32) / 96.));
                if let Some(a) = prior { self.line(a, point, self.p.primary, 2.); }
                prior = Some(point);
                self.c.oval(Rect::xywh(point.x - 4., point.y - 4., 8., 8.), Paint::Fill(self.p.primary));
                self.node(Control::Curve(i), Rect::xywh(point.x - 16., point.y - 15., 32., 30.), Role::Slider,
                    format!("{} Hz", pt.hz), Some(format!("{} dBFS", pt.dbfs)), ready && !self.app.calibrating(), false, None, SLIDER);
            }
            let running = self.app.calibrating();
            let held = self.app.holding_calibration();
            let label = if held { self.label("silence_release_to_finish", "Release to finish") }
                else if running { self.label("cancel", "Cancel") } else { self.label("silence_calibrate", "Calibrate") };
            let button = Rect::xywh(curve.left, curve.bottom + 10., curve.width() * 0.61, 46.);
            self.card(button, 23.);
            self.text_center(&label, button, 14., self.p.ink, Align::Center, Weight::Medium);
            self.indication(&Control::Calibrate, button, 23.);
            self.node(Control::Calibrate, button, Role::Button, label, None,
                ready && self.app.calibration_ready() && (!running || !held), false, None, ACTIVATE);
            if let Some(progress) = &progress {
                self.progress(Rect::xywh(button.left + 12., button.bottom - 5., button.width() - 24., 3.),
                    (!progress.held).then_some(unit(progress.fraction)));
            }
            let fit = Rect::xywh(button.right + 6., button.top, curve.right - button.right - 6., button.height());
            self.card(fit, 23.);
            let value = format!("{:+.0} dB", audio.clearance_db);
            self.text_center(&value, fit, 14., self.p.ink, Align::Center, Weight::Medium);
            self.node(Control::Fit, fit, Role::Slider, "Curve fit".into(), Some(value), ready && !self.app.calibrating(), false, None, SLIDER);
            let hint = self.label("silence_calibration_hint", "Hold while quiet · tap for 4 seconds");
            self.text(&hint, Rect::xywh(curve.left, button.bottom + 6., curve.width(), 36.), 12., self.p.muted, Align::Start, Weight::Regular, 2);
            y = r.bottom + 8.;
        }
        y
    }

    pub(crate) fn incidents(&mut self, r: Rect) {
        let top = self.top(r);
        let selecting = self.app.incident_selecting;
        let count = self.app.incident_selection.len();
        let title = if selecting {
            i32::try_from(count).ok().and_then(|n|
                self.c.quantity_string("incidents_selected", n, &[ResourceArg::I32(n)]))
                .unwrap_or_else(|| format!("{count} selected"))
        } else { self.label("incidents_title", "Incidents") };
        let back = if selecting { self.label("clear_selection", "Clear selection") } else { self.label("back", "Back") };
        self.heading(Control::Back, top, &title, if selecting { Icon::Close } else { Icon::Back }, &back);
        let data = self.app.incidents.clone();
        let rows = &data.rows;
        let all = if !selecting { self.label("multi_select", "Multi-select") }
            else if count == rows.len() { self.label("incidents_deselect_all", "Deselect all incidents") }
            else { self.label("incidents_select_all", "Select all incidents") };
        self.icon_button(Control::SelectAll, self.end_slot(top, 1), Icon::SelectAll, &all, self.app.incidents_ready() && !rows.is_empty(), self.p.ink);
        if selecting {
            let delete = self.label("incidents_delete_selected", "Delete selected incidents");
            self.icon_button(Control::DeleteSelected, self.end_slot(top, 0), Icon::Clear, &delete, self.app.incidents_ready() && count > 0, self.p.error);
        } else {
            let label = self.label("incidents_clear_all", "Clear all incidents");
            self.icon_button(Control::ClearIncidents, self.end_slot(top, 0), Icon::Clear, &label, self.app.incidents_ready() && !rows.is_empty(), self.p.error);
        }
        let list = Rect::xywh(r.left, top.bottom, r.width(), r.bottom - top.bottom);
        if rows.is_empty() {
            if data.loaded && !data.retrying {
                let title = self.label("incidents_empty", "No incidents");
                let message = self.label("incidents_empty_detail", "Recording incidents and unexpected app errors will appear here.");
                let c = list.center();
                self.icon(Icon::Warning, Rect::xywh(c.x - 20., c.y - 86., 40., 40.), self.p.muted);
                let t = Rect::xywh(list.left + 18., c.y - 37., list.width() - 36., 36.);
                self.text_center(&title, t, 22., self.p.ink, Align::Center, Weight::Medium);
                self.static_node(&title, t, Role::Heading);
                self.text(&message, t.offset(0., 38.), 14., self.p.muted, Align::Center, Weight::Regular, 3);
                self.static_node(&message, t.offset(0., 38.), Role::Text);
            } else {
                let label = if data.retrying { self.label("incidents_unavailable", "Couldn’t load incidents. Retrying…") }
                    else { self.label("incidents_loading", "Loading incidents…") };
                self.loading(list, &label);
            }
            return;
        }
        let groups = incident_groups(rows);
        let scroll = self.app.saved.incidents_scroll;
        self.scroll_view(list, scroll, |s, start| {
            let x = list.left + 18.;
            let w = (list.width() - 36.).max(0.);
            let mut y = start + 14.;
            if data.retrying {
                let warning = s.label("incidents_stale", "Showing previous incidents. Retrying…");
                y += s.paragraph(&warning, x, y, w, 13., s.p.error, Role::Text) + 10.;
            }
            for (day, topics) in &groups {
                y += s.paragraph_key(Control::IncidentDay(topics[0].1[0].day_epoch), day, x + 3., y, w - 6., 14., s.p.muted, Role::Heading) + 8.;
                for (topic_index, (topic, items)) in topics.iter().enumerate() {
                    if topic_index > 0 { y += 8.; }
                    let radius = 23.;
                    let heading_corners = if topic_index == 0 { [radius, radius, 0., 0.] } else { [0.; 4] };
                    let main = (*topic).to_string();
                    let style = s.style(15., s.p.ink, Align::Start, 0, Weight::Medium);
                    let h = s.c.measure_text(&main, (w - 28.).max(0.), style).height.max(28.) + 22.;
                    let header = Rect::xywh(x, y, w, h);
                    s.corners(header, heading_corners);
                    s.text(&main, header.inset(14., 11.), 15., s.p.ink, Align::Start, Weight::Medium, 0);
                    let control = Control::Topic(items[0].day_epoch, items[0].topic_key.clone());
                    s.indication(&control, header, if topic_index == 0 { radius } else { 0. });
                    s.node(control, header, Role::Heading, main, None, s.app.incidents_ready(), false, None, &[SemanticAction::LongPress]);
                    y += h;
                    for (index, row) in items.iter().enumerate() {
                        let content = row.detail.join("\n");
                        let style = s.style(13., s.p.muted, Align::Start, 0, Weight::Regular);
                        let height = s.c.measure_text(&content, (w - 62.).max(0.), style).height.max(30.) + 16.;
                        let rect = Rect::xywh(x, y, w, height);
                        if s.clip.intersect(rect).is_some() {
                            let corners = if index + 1 == items.len() && topic_index + 1 == topics.len() {
                                [0., 0., radius, radius]
                            } else { [0.; 4] };
                            s.corners(rect, corners);
                            let selected = s.app.incident_selection.contains(&row.id);
                            if selected { s.c.round_rect(rect, corners, Paint::Fill(alpha(s.p.primary, 0.14))); }
                            let field = s.logical(rect, 12., rect.top + 8., w - 62., height - 16.);
                            s.text(&content, field, 13., if row.checked { s.p.muted } else { s.p.ink }, Align::Start, Weight::Regular, 0);
                            let check = s.logical(rect, (w - 40.).max(0.), rect.center().y - 10., 20., 20.);
                            let marked = if selecting { selected } else { row.checked };
                            s.stroke(check, if selecting { 4. } else { 10. }, s.p.muted, 1.);
                            if marked { s.icon(Icon::Check, check.inset(2., 2.), s.p.primary); }
                            let control = Control::Incident(row.id.clone());
                            s.indication(&control, rect, if corners[2] > 0. { radius } else { 0. });
                            s.node(control, rect, Role::Row, content, Some((*topic).into()),
                                !selecting || s.app.incidents_ready(), selected, Some(marked), if selecting { ACTIVATE } else { LONG });
                        }
                        y += height;
                    }
                }
                y += 19.;
            }
            y
        });
    }

    pub(crate) fn onboarding(&mut self, r: Rect) {
        let page = self.app.saved.onboarding_page;
        let brand_y = r.top + 13.;
        let cx = r.center().x;
        let mark = Rect::xywh(cx - 22., brand_y, 44., 44.);
        self.c.brand_mark(mark, false);
        let pager = Rect::xywh(r.left, r.top + 68., r.width(), r.height() - 145.);
        let footer = Rect::xywh(r.left, (r.bottom - 67.).max(pager.top), r.width(), 67.);
        match self.app.active_transition() {
            Some((Transition::Page(dir), progress, _)) if (0..=2).contains(&(page as i8 + dir)) => {
                let old = self.interactive;
                self.interactive = false;
                let offset = r.width() * f32::from(dir) * self.app.rtl_sign();
                self.clipped(pager, |s| {
                    s.onboarding_page(pager.offset(-offset * progress, 0.), page);
                    s.onboarding_page(pager.offset(offset * (1. - progress), 0.), (page as i8 + dir) as u8);
                });
                self.interactive = old;
            }
            _ => self.onboarding_page(pager, page),
        }
        let dots = Rect::xywh(cx - 42., footer.top - 12., 84., 22.);
        for i in 0..3u8 {
            let dot = self.logical(dots, (i as f32) * 28., dots.top, 28., 22.);
            let center = dot.center();
            let active = i == page;
            let rect = Rect::xywh(center.x - if active { 8. } else { 3. }, center.y - 3., if active { 16. } else { 6. }, 6.);
            self.fill(rect, 3., if active { self.p.primary } else { alpha(self.p.muted, 0.38) });
            self.node(Control::Page(i), dot, Role::Tab, format!("{} / 3", i + 1), None,
                i.abs_diff(page) == 1 && !self.app.finishing_onboarding() &&
                    (i < page || self.app.onboarding_ready()),
                active, None, ACTIVATE);
        }
        let next = match page {
            2 if self.app.finishing_onboarding() => self.label("saving", "Saving…"),
            2 => self.label("onboarding_get_started", "Get started"),
            _ => self.label("onboarding_continue", "Continue"),
        };
        let can_proceed = self.app.onboarding_ready() &&
            (page != 1 || self.app.saved.onboarding.as_ref().is_some_and(|d| d.enabled.iter().any(|e| *e)));
        let w = if page == 0 { footer.width() - 36. } else { (footer.width() - 44.) * 0.5 };
        if page > 0 {
            let back = self.label("onboarding_back", "Back");
            self.button(Control::Prev, self.logical(footer, 18., footer.top + 13., w, 44.),
                &back, !self.app.finishing_onboarding(), false);
        }
        self.button(Control::Next, self.logical(footer, if page == 0 { 18. } else { 26. + w }, footer.top + 13., w, 44.),
            &next, can_proceed, true);
        if self.app.finishing_onboarding() {
            self.progress(Rect::xywh(footer.left + 18., footer.bottom - 5., footer.width() - 36., 3.), None);
        }
    }
    fn onboarding_page(&mut self, r: Rect, page: u8) {
        let scroll = self.app.saved.onboarding_scroll[page as usize];
        let data = self.app.saved.onboarding.clone();
        let config = self.app.onboarding.clone();
        let ready = self.app.onboarding_ready();
        let permissions = self.app.permissions;
        self.scroll_view(r, scroll, |s, start| {
            let x = r.left + 26.;
            let w = (r.width() - 52.).max(0.);
            let mut y = start + 13.;
            let (icon, name) = match page {
                0 => (Icon::BackgroundWarning, s.label("onboarding_permissions_title", "Permissions")),
                1 => (Icon::OneShot, s.label("onboarding_title", "Buffers")),
                _ => (Icon::Capture, s.label("recording_settings_title", "Audio")),
            };
            s.icon(icon, s.logical(r, 26., y, 40., 40.), s.p.primary);
            y += 56.;
            y += s.paragraph(&name, x, y, w, 28., s.p.ink, Role::Heading) + 24.;
            if page == 0 {
                let prompt = s.label("onboarding_permissions_body", "Reverb needs these for background recording.");
                y += s.paragraph(&prompt, x, y, w, 14., s.p.muted, Role::Text) + 16.;
                for permission in [Permission::Microphone, Permission::LegacyStorage, Permission::Recovery,
                    Permission::Notifications, Permission::Battery, Permission::AllFiles, Permission::Overlay] {
                    let access = permissions.access(permission);
                    if access == Access::NotApplicable && permission != Permission::Microphone { continue; }
                    let (icon, title, detail) = s.permission_labels(permission);
                    y = s.permission_row(x, y, w, permission, icon, &title, &detail, access);
                }
            } else if let Some(draft) = &data {
                if page == 1 {
                    for b in Buffer::ALL {
                        let i = b.index();
                        let checked = draft.enabled[i];
                        let row = Rect::xywh(x, y, w, 104.);
                        let title = s.slot(b);
                        let detail = if b == Buffer::OneShot {
                            s.label("onboarding_one_shot_body", "Fills once. It keeps that audio until you clear it.")
                        } else { s.label("onboarding_looping_body", "Keeps the newest audio. Old audio is overwritten.") };
                        s.card(row, 22.);
                        s.toggle(Control::OnboardBuffer(b), Rect::xywh(x, y, w, 50.), &title, checked,
                            ready && (!checked || draft.enabled[b.other().index()]));
                        s.text(&detail, row.inset(14., 0.).offset(0., 50.), 14., s.p.muted, Align::Start, Weight::Regular, 3);
                        s.static_node(&detail, Rect::xywh(x + 14., y + 50., w - 28., 54.), Role::Text);
                        y += 108.;
                    }
                    let note = s.label("onboarding_order", "When One-shot fills, recording continues in Looping if it is enabled.");
                    y += s.paragraph(&note, x, y + 16., w, 14., s.p.muted, Role::Text) + 16.;
                } else {
                    y = s.audio_options(x, y, w, &draft.audio, ready, config.as_ref().is_some_and(|c| c.can_compress));
                }
            } else {
                let text = s.app.onboarding_failure().map(str::to_owned).unwrap_or_else(|| s.label("updating_buffer_retention", "Updating buffer retention…"));
                s.loading(Rect::xywh(x, y, w, 108.), &text);
                y += 115.;
            }
            y + 8.
        });
    }
    fn permission_labels(&mut self, p: Permission) -> (Icon, String, String) {
        let (icon, title, fallback, detail, body) = match p {
            Permission::Microphone => (Icon::Mic, "onboarding_microphone_title", "Microphone", "onboarding_microphone_body", "Required to capture audio."),
            Permission::LegacyStorage => (Icon::Folder, "onboarding_storage_title", "Storage", "onboarding_storage_body", "Saves recordings in Music/Reverb."),
            Permission::Recovery => (Icon::Folder, "recording_recovery_title", "Recording recovery", "onboarding_recovery_body", "Finds recordings from earlier installations."),
            Permission::Notifications => (Icon::Notifications, "onboarding_notifications_title", "Notifications", "onboarding_notifications_body", "Shows recording status."),
            Permission::Battery => (Icon::Battery, "onboarding_background_title", "Background recording", "onboarding_background_body", "Helps recording continue with the screen off."),
            Permission::AllFiles => (Icon::Folder, "all_files_access_title", "All files access", "all_files_access_body", "Optional access to recordings in shared storage."),
            Permission::Overlay => (Icon::Warning, "onboarding_restart_resume_title", "Restart access", "onboarding_restart_resume_body", "Allow Reverb to restart capture."),
        };
        (icon, self.label(title, fallback), self.label(detail, body))
    }
    fn permission_row(&mut self, x: f32, y: f32, w: f32, permission: Permission, icon: Icon,
        title: &str, detail: &str, access: Access) -> f32
    {
        let style = self.style(13., self.p.muted, Align::Start, 0, Weight::Regular);
        let width = (w - 116.).max(0.);
        let height = (self.c.measure_text(detail, width, style).height + 36.).max(72.);
        let r = Rect::xywh(x, y, w, height);
        self.card(r, 22.);
        self.icon(icon, self.logical(r, 13., y + 17., 22., 22.), self.p.primary);
        self.text(title, self.logical(r, 43., y + 10., width, 26.), 15., self.p.ink, Align::Start, Weight::Medium, 1);
        self.text(detail, self.logical(r, 43., y + 32., width, height - 32.), 13., self.p.muted, Align::Start, Weight::Regular, 0);
        let label = if access == Access::Allowed { self.label("onboarding_allowed", "Allowed") } else { self.label("allow", "Allow") };
        let button = self.logical(r, (w - 74.).max(0.), r.center().y - 20., 66., 40.);
        self.button(Control::Permission(permission), button, &label, access != Access::Allowed, access != Access::Allowed);
        self.static_node(&format!("{title}. {detail}"), self.logical(r, 12., y, width + 29., height), Role::Text);
        y + height + 4.
    }

    pub(crate) fn notice(&mut self, r: Rect, text: &str, error: bool) {
        let offset = match self.app.screen() { Screen::Home => 140., Screen::Onboarding => 85., _ => 20. };
        let w = (r.width() - 36.).clamp(0., 480.);
        let x = r.center().x - w / 2.;
        let style = self.style(14., self.p.ink, Align::Start, 3, Weight::Medium);
        let height = self.c.measure_text(text, (w - 54.).max(0.), style).height.max(24.) + 24.;
        let bounds = Rect::xywh(x, (r.bottom - offset - height).max(r.top), w, height);
        self.card(bounds, 19.);
        self.icon(if error { Icon::Warning } else { Icon::Info }, self.logical(bounds, 12., bounds.top + 13., 20., 20.),
            if error { self.p.error } else { self.p.primary });
        self.text(text, self.logical(bounds, 40., bounds.top + 12., bounds.width() - 54., height - 24.),
            14., self.p.ink, Align::Start, Weight::Medium, 3);
    }
    pub(crate) fn about(&mut self, all: Rect, progress: f32) {
        let outer = self.app.viewport.about_outer;
        let status = self.app.viewport.about_status;
        let surface_width = (all.width() - outer.left - outer.right).max(0.);
        const PATH: &str = "SmallThingz/reverb";
        let name = self.label("app_name", "Reverb");
        let version = self.app.version.clone();
        let version = self.c.string_args("about_version", &[ResourceArg::Text(&version)])
            .unwrap_or_else(|| format!("Version {version}"));
        let github = self.label("github_repo", "GitHub repository");
        let error = self.app.about_link_failed.then(|| self.label("no_app_available", "No compatible app available."));
        let close = self.label("close_sheet", "Close sheet");
        let style = |s: &Self, size, height, ink, align, weight| {
            let mut t = s.style(size, ink, align, 0, weight); t.line_height = height; t
        };
        let width = (surface_width - status.left - status.right - 48.).max(0.);
        let row_text_width = (width - 74.).max(0.);
        let heading_style = style(self, 24., 32., self.p.ink, Align::Center, Weight::Regular);
        let version_style = style(self, 14., 20., self.p.muted, Align::Center, Weight::Regular);
        let title_style = style(self, 14., 20., self.p.ink, Align::Start, Weight::Medium);
        let path_style = style(self, 12., 16., self.p.muted, Align::Start, Weight::Regular);
        let error_style = style(self, 14., 20., self.p.on_error_container, Align::Start, Weight::Regular);
        let name_h = self.c.measure_text(&name, width, heading_style).height.max(32.);
        let version_h = self.c.measure_text(&version, width, version_style).height;
        let title_h = self.c.measure_text(&github, row_text_width, title_style).height.max(20.);
        let path_h = self.c.measure_text(PATH, row_text_width, path_style).height;
        let link_h = (title_h + path_h).max(24.) + 30.;
        let error_h = error.as_deref().map_or(0., |msg|
            self.c.measure_text(msg, (width - 24.).max(0.), error_style).height + 16.);
        let body_h = 12. + 104. + 14. + name_h + 2. + version_h + 18. + link_h
            + if error_h > 0. { 12. + error_h + 41. } else { 41. };
        let h = (body_h + status.top + status.bottom).min((all.height() - outer.top - outer.bottom).max(0.));
        let layout_h = h + outer.top + outer.bottom;
        let layout = Rect::xywh(all.left, all.top - layout_h * (1. - progress), all.width(), layout_h);
        self.fill(all, 0., alpha(0x8000_0000, progress));
        let panel = Rect::xywh(layout.left + outer.left, layout.top + outer.top + self.app.about_drag_translation(), surface_width, h);
        let corners = [0., 0., 32., 32.];
        self.c.round_rect(panel, corners, Paint::Fill(self.p.background));
        self.c.grain(panel, corners, self.p.background_grain);
        if self.interactive { self.app.about_bounds = panel; self.app.about_layout = Rect::xywh(all.left, all.top, all.width(), layout_h); }
        let view = Rect::xywh(panel.left + status.left, panel.top + status.top,
            (panel.width() - status.left - status.right).max(0.), (h - status.top - status.bottom).max(0.));
        let scroll = self.app.saved.about_scroll.clamp(0., (body_h - view.height()).max(0.));
        if self.interactive { self.app.saved.about_scroll = scroll; }
        let x = view.left + (view.width() - width) * 0.5;
        self.c.save(); self.c.clip_round_rect(panel, corners);
        self.scroll_view(view, scroll, |s, y| {
            let center = view.center().x;
            let mark = 104_f32.min(width);
            let badge = Rect::xywh(center - mark / 2., y + 12., mark, 104.);
            if s.clip.intersect(badge).is_some() { s.c.brand_mark(badge, false); }
            let head = Rect::xywh(x, y + 130., width, name_h);
            s.c.text(&name, head, heading_style); s.static_node(&name, head, Role::Heading);
            let ver = Rect::xywh(x, head.bottom + 2., width, version_h);
            s.c.text(&version, ver, version_style); s.static_node(&version, ver, Role::Text);
            let link = Rect::xywh(x, ver.bottom + 18., width, link_h);
            if s.clip.intersect(link).is_some() {
                s.fill(link, 20., s.p.field); s.c.grain(link, [20.; 4], s.p.field_grain);
                s.indication(&Control::Repository, link, 20.);
                s.icon(Icon::GitHub, s.logical(link, 18., link.center().y - 12., 24., 24.), s.p.ink);
                let title_y = link.center().y - (title_h + path_h) / 2.;
                let title = s.logical(link, 56., title_y, row_text_width, title_h);
                let detail = s.logical(link, 56., title.bottom, row_text_width, path_h);
                s.c.text(&github, title, title_style); s.c.text(PATH, detail, path_style);
                s.action(Control::Repository, link, &format!("{github}, {PATH}"), true);
            }
            let mut end = link.bottom;
            if let Some(message) = &error {
                let card = Rect::xywh(x, end + 12., width, error_h);
                s.fill(card, 18., s.p.error_container);
                let text = s.logical(card, 16., card.top + 8., (width - 24.).max(0.), (error_h - 16.).max(0.));
                s.c.text(message, text, error_style); s.static_node(message, text, Role::Text);
                end = card.bottom;
            }
            let handle = Rect::xywh(center - 24., end - 7., 48., 48.);
            s.fill(Rect::xywh(center - 16., end + 16., 32., 2.), 1., s.p.muted);
            s.indication(&Control::Back, handle, 24.); s.action(Control::Back, handle, &close, true);
            end + 41.
        });
        self.c.restore();
    }
    pub(crate) fn modal(&mut self, mut r: Rect, mut modal: Modal, close_progress: f32) {
        if close_progress > 0. {
            let dx = 48. * close_progress * self.app.rtl_sign();
            match &mut modal {
                Modal::RecordingMenu(_, anchor) | Modal::IncidentMenu { anchor, .. } => anchor.x += dx,
                Modal::Choices(_, anchor) => *anchor = anchor.offset(dx, 0.),
                _ => r = r.offset(0., r.height().min(418.) * close_progress),
            }
        }
        let frame = self.app.clip;
        let backdrop = !matches!(modal, Modal::RecordingMenu(..) | Modal::IncidentMenu { .. } | Modal::Choices(..));
        if backdrop { self.fill(frame, 0., alpha(0x8000_0000, 1. - close_progress)); }
        let close = self.label("close", "Close");
        self.action(Control::Dismiss, frame, &close, true);
        match modal {
            Modal::Clear(slot) => {
                let title = if slot == Buffer::OneShot { self.label("clear_one_shot_title", "Discard one-shot?") }
                    else { self.label("clear_loop_title", "Discard loop?") };
                let body = self.label("clear_buffer_confirmation", "This permanently removes the buffered audio.");
                let action = self.label("clear_buffer", "Clear");
                self.message_sheet(r, &title, &body, &action, Icon::Clear, self.app.capture_ready() && self.app.capture.recording != Some(slot));
            }
            Modal::ExportLimit { selection, limit } => {
                let title = self.label("export_limit_dialog_title", "Export limit");
                let time = duration(limit.min(selection.end - selection.start));
                let body = self.c.string_args("export_limit_dialog_message", &[ResourceArg::Text(&time)])
                    .unwrap_or_else(|| format!("Current length is too large. Only exporting last {time}."));
                let action = self.label("export", "Export");
                self.message_sheet(r, &title, &body, &action, Icon::Warning, true);
            }
            Modal::DeleteIncidents { targets, .. } => {
                let title = self.label("incidents_clear_all", "Clear all incidents");
                let body = self.label("incidents_clear_all_detail", "Delete the incidents currently in your history?");
                let action = self.label("delete_recording", "Delete");
                self.message_sheet(r, &title, &body, &action, Icon::Clear, self.app.incidents_ready() && !targets.is_empty());
            }
            Modal::TileDelete(_) => {
                let title = self.label("tiles_ui_delete", "Delete tile");
                let body = self.label("tiles_ui_delete_confirmation", "Delete this shortcut and disable its Quick Settings tile?");
                let action = self.label("delete_recording", "Delete");
                self.message_sheet(r, &title, &body, &action, Icon::Clear, !self.app.tile_saving());
            }
            Modal::RecordingMenu(id, anchor) => {
                let mut items = Vec::new();
                for (action, icon, key, fallback) in [
                    (PopupAction::Select, Icon::SelectAll, "multi_select", "Multi-select"),
                    (PopupAction::Rename, Icon::Edit, "rename_recording", "Rename"),
                    (PopupAction::Trim, Icon::Trim, "trim_recording", "Trim"),
                    (PopupAction::Share, Icon::Share, "share_recording", "Share"),
                    (PopupAction::Info, Icon::Info, "recording_info", "Info"),
                    (PopupAction::Delete, Icon::Clear, "delete_recording", "Delete"),
                ] {
                    let enabled = action != PopupAction::Trim || self.app.library.rows.iter().any(|row| row.id == id && row.can_trim);
                    items.push((Control::Popup(action), icon, self.label(key, fallback), enabled, action == PopupAction::Delete));
                }
                self.popup_items(r, anchor, &items);
            }
            Modal::IncidentMenu { id, target, anchor, .. } => {
                let copy = self.label("incident_copy", "Copy");
                let mut items = vec![(Control::Popup(PopupAction::Copy), Icon::Copy, copy, true, false)];
                if self.app.incidents_ready() && self.app.incidents.rows.iter().any(|r| r.id == id && r.target.reference_matches(target.as_ref())) {
                    items.push((Control::Popup(PopupAction::Delete), Icon::Clear, self.label("delete_recording", "Delete"), true, true));
                }
                self.popup_items(r, anchor, &items);
            }
            Modal::Choices(choice, anchor) => {
                let cfg = self.app.settings.clone().unwrap_or_default();
                let entries = self.choices(choice, &cfg);
                if entries.is_empty() { return; }
                let width = anchor.width().min(340.).min(r.width() - 12.).max(0.);
                let height = (entries.len() as f32 * 46. + 12.).min((r.height() - 12.).max(0.));
                let x = anchor.left.clamp(r.left + 6., (r.right - width - 6.).max(r.left + 6.));
                let y = anchor.bottom.min((r.bottom - height - 6.).max(r.top + 6.)).max(r.top + 6.);
                let menu = Rect::xywh(x, y, width, height);
                self.fill(menu, 18., self.p.popup);
                self.stroke(menu, 18., self.p.border, 1.);
                let chosen = self.app.saved.settings.as_ref().map_or(usize::MAX, |d| current_choice(choice, &cfg, &d.value));
                self.scroll_view(menu.inset(4., 4.), self.app.modal_scroll, |s, start| {
                    for (i, label) in entries.iter().enumerate() {
                        let r = Rect::xywh(menu.left + 5., start + i as f32 * 46., menu.width() - 10., 45.);
                        let Some(value) = s.app.pick_value(choice, i) else { continue; };
                        let co = Control::Pick(value);
                        if i == chosen { s.fill(r, 15., s.p.secondary); }
                        s.indication(&co, r, 15.);
                        s.text_center(label, r.inset(13., 0.), 14., s.p.ink, Align::Start, Weight::Medium);
                        s.node(co, r, Role::Row, label.clone(), None, true, i == chosen, None, ACTIVATE);
                    }
                    start + 46. * entries.len() as f32
                });
            }
            Modal::Rename(id, name) => {
                let title = self.label("rename_recording", "Rename");
                let panel = self.sheet(r, 218., &title, Icon::Edit);
                let extension = self.app.library.rows.iter().find(|row| row.id == id).map(|r| r.extension.clone()).unwrap_or_default();
                let enabled = self.app.rename_save.is_none();
                let space = if extension.is_empty() { 0. } else { 52. };
                self.edit_field(TextField::Rename, Rect::xywh(panel.left + 18., panel.top + 107., panel.width() - 36. - space, 46.),
                    &title, &name, enabled);
                if space > 0. {
                    self.text_center(&extension, Rect::xywh(panel.right - 66., panel.top + 107., 48., 46.),
                        14., self.p.muted, Align::Center, Weight::Regular);
                }
                let label = self.label("done", "Done");
                self.sheet_buttons(panel, &label, enabled);
            }
            Modal::Info(id) => {
                if let Some(row) = self.app.library.rows.iter().find(|row| row.id == id).cloned() {
                    let h = (142. + row.details.len() as f32 * 48.).min(r.height());
                    let panel = self.sheet(r, h, &row.name, Icon::Info);
                    let list = Rect::xywh(panel.left + 18., panel.top + 91., panel.width() - 36., panel.height() - 149.);
                    self.scroll_view(list, self.app.modal_scroll, |s, mut y| {
                        for (title, value) in &row.details {
                            let ih = s.paragraph(title, list.left, y, list.width(), 13., s.p.primary, Role::Text);
                            y += ih + s.paragraph(value, list.left, y + ih, list.width(), 14., s.p.ink, Role::Text) + 9.;
                        }
                        y
                    });
                    let close = self.label("close", "Close");
                    self.button(Control::CloseSheet, Rect::xywh(panel.left + 18., panel.bottom - 52., panel.width() - 36., 42.), &close, true, true);
                }
            }
            Modal::Tile(_, draft) => {
                let title = self.label("tiles_ui_create", "New quick-save tile");
                let panel = self.sheet(r, 289., &title, Icon::Plus);
                let enabled = self.app.settings_ready() && !self.app.tile_saving() && !self.app.wheel_pending();
                let w = (panel.width() - 36.).max(0.);
                let x = panel.left + 18.;
                let seg = Rect::xywh(x, panel.top + 96., w, 44.);
                let options = Buffer::ALL.map(|b| (Control::TileBuffer(b), self.slot(b), draft.buffer == b));
                self.custom_segments(seg, &options, enabled);
                let label = self.label("range_export_duration", "Duration");
                self.edit_field(TextField::TileAmount, Rect::xywh(x, panel.top + 149., w, 42.), &label, &draft.amount, enabled);
                let units = [
                    self.label("tile_seconds", "seconds"), self.label("tile_minutes", "minutes"), self.label("tile_hours", "hours")
                ];
                let selected = match draft.unit { TileUnit::Seconds => 0, TileUnit::Minutes => 1, TileUnit::Hours => 2 };
                let options = units.into_iter().enumerate().map(|(i, label)| (Control::TileUnit(i as u8), label, i == selected)).collect::<Vec<_>>();
                self.custom_segments(Rect::xywh(x, panel.top + 197., w, 36.), &options, enabled);
                let label = self.label("tiles_ui_save", "Save tile");
                self.sheet_buttons(panel, &label, enabled);
            }
        }
    }
    fn sheet(&mut self, r: Rect, height: f32, title: &str, icon: Icon) -> Rect {
        let w = (r.width() - 16.).clamp(0., 540.);
        let b = Rect::xywh(r.center().x - w / 2., (r.bottom - height).max(r.top), w, height.min(r.height()));
        let c = b.center();
        self.card(b, 28.);
        self.icon(icon, Rect::xywh(c.x - 13., b.top + 16., 26., 26.), self.p.primary);
        let label = Rect::xywh(b.left + 18., b.top + 48., b.width() - 36., 36.);
        self.text_center(title, label, 22., self.p.ink, Align::Center, Weight::Medium);
        self.static_node(title, label, Role::Heading);
        // The interior consumes taps that did not hit a button, without exposing a second dismiss node.
        self.action(Control::SheetBody, b, "", true);
        b
    }
    fn sheet_buttons(&mut self, r: Rect, label: &str, enabled: bool) {
        let w = ((r.width() - 44.) / 2.).max(0.);
        let cancel = self.label("cancel", "Cancel");
        self.button(Control::CloseSheet, self.logical(r, 18., r.bottom - 54., w, 44.), &cancel, enabled || matches!(self.app.modal, Some(Modal::DeleteIncidents { .. } | Modal::Clear(_))), false);
        self.button(Control::Confirm, self.logical(r, w + 26., r.bottom - 54., w, 44.), label, enabled, true);
    }
    fn message_sheet(&mut self, r: Rect, title: &str, body: &str, label: &str, icon: Icon, enabled: bool) {
        let style = self.style(14., self.p.muted, Align::Center, 0, Weight::Regular);
        let width = r.width().min(540.) - 62.;
        let h = self.c.measure_text(body, width.max(0.), style).height.max(32.);
        let panel = self.sheet(r, 162. + h, title, icon);
        let text = Rect::xywh(panel.left + 23., panel.top + 87., panel.width() - 46., h);
        self.text(body, text, 14., self.p.muted, Align::Center, Weight::Regular, 0);
        self.static_node(body, text, Role::Text);
        self.sheet_buttons(panel, label, enabled);
    }
    fn popup_items(&mut self, r: Rect, anchor: Point, items: &[(Control, Icon, String, bool, bool)]) {
        let width = 220_f32.min((r.width() - 12.).max(0.));
        let height = (items.len() as f32 * 46. + 10.).min(r.height());
        let x = anchor.x.clamp(r.left + 6., (r.right - width - 6.).max(r.left + 6.));
        let y = anchor.y.clamp(r.top, (r.bottom - height).max(r.top));
        let popup = Rect::xywh(x, y, width, height);
        self.fill(popup, 17., self.p.popup);
        self.stroke(popup, 17., self.p.border, 1.);
        self.scroll_view(popup.inset(4., 4.), self.app.modal_scroll, |s, start| {
            for (i, (control, icon, label, enabled, danger)) in items.iter().enumerate() {
                let row = Rect::xywh(x + 4., start + i as f32 * 46., width - 8., 46.);
                if s.clip.intersect(row).is_none() { continue; }
                let color = if !enabled { alpha(s.p.muted, 0.38) } else if *danger { s.p.error } else { s.p.ink };
                s.icon(*icon, s.logical(row, 13., row.top + 13., 20., 20.), color);
                s.text_center(label, s.logical(row, 46., row.top, row.width() - 56., row.height()), 14., color, Align::Start, Weight::Medium);
                s.indication(control, row, 14.);
                s.action(control.clone(), row, label, *enabled);
            }
            start + items.len() as f32 * 46.
        });
    }
    fn custom_segments(&mut self, r: Rect, options: &[(Control, String, bool)], enabled: bool) {
        self.card(r, 22.);
        let w = r.width() / options.len().max(1) as f32;
        for (i, (control, label, selected)) in options.iter().enumerate() {
            let r = self.logical(r, w * i as f32, r.top, w, r.height());
            if *selected { self.fill(r.inset(2., 2.), 20., self.p.primary); }
            self.text_center(label, r.inset(4., 0.), 12., if *selected { self.p.on_primary } else { self.p.ink }, Align::Center, Weight::Medium);
            self.indication(control, r, 20.);
            self.node(control.clone(), r, Role::Tab, label.clone(), None, enabled, *selected, None, ACTIVATE);
        }
    }
    pub(crate) fn restart_offer(&mut self, r: Rect) {
        self.fill(self.app.clip, 0., 0x8000_0000);
        let title = self.label("onboarding_restart_resume_title", "Restart access");
        let text = self.label("onboarding_restart_resume_body", "Reverb can resume capture after a restart. Review the required Android access.");
        let panel = self.sheet(r, 233., &title, Icon::Warning);
        self.paragraph(&text, panel.left + 22., panel.top + 91., panel.width() - 44., 14., self.p.muted, Role::Text);
        let later = self.label("restart_access_not_now", "Not now");
        let review = self.label("background_review", "Review");
        let w = ((panel.width() - 44.) * 0.5).max(0.);
        self.button(Control::Restart(false), self.logical(panel, 18., panel.bottom - 55., w, 45.), &later, true, false);
        self.button(Control::Restart(true), self.logical(panel, w + 26., panel.bottom - 55., w, 45.), &review, true, true);
    }
}

fn current_choice(choice: Choice, cfg: &SettingsData, value: &Settings) -> usize {
    match choice {
        Choice::Channels => cfg.channels.iter().position(|v| *v == value.input.channels),
        Choice::Format => cfg.formats.iter().position(|v| *v == value.input.sample_format),
        Choice::Rate => cfg.rates.iter().position(|v| *v == value.input.hz),
        Choice::Source => cfg.sources.iter().position(|v| *v == value.input.source),
        Choice::Route => cfg.routes.iter().position(|v| *v == value.input.route),
        Choice::Theme | Choice::Retention => None,
    }.unwrap_or(usize::MAX)
}

type TopicRows<'a> = (&'a str, Vec<&'a Incident>);
fn incident_groups(rows: &[Incident]) -> Vec<(&str, Vec<TopicRows<'_>>)> {
    rows.chunk_by(|a,b| a.day_epoch == b.day_epoch).map(|day| {
        (day[0].day.as_str(), day.chunk_by(|a,b| a.topic_key == b.topic_key)
            .map(|topic| (topic[0].topic.as_str(), topic.iter().collect())).collect())
    }).collect()
}

fn capture_control_outline(r: Rect) -> [PathVerb; 14] {
    let w = r.width(); let h = r.height();
    let top_h = h * 54. / 112.; let bottom_top = h * 42. / 112.;
    let top_w = w * 242. / 256.; let left = (w - top_w) / 2.; let right = w - left;
    let tr = top_h * 0.40; let br = (h - bottom_top) * 0.40;
    let start = top_h * 0.52; let end = bottom_top + br * 0.62;
    let handle = (end - start).max(1.) * 0.46; let k = 0.44;
    let p = |x, y| Point::new(r.left + x, r.top + y);
    use PathVerb::*;
    [Move(p(left + tr, 0.)), Line(p(right - tr, 0.)),
        Cubic(p(right - tr * k, 0.), p(right, tr * k), p(right, tr)), Line(p(right, start)),
        Cubic(p(right, start + handle), p(w, end - handle), p(w, end)), Line(p(w, h - br)),
        Cubic(p(w, h - br * k), p(w - br * k, h), p(w - br, h)), Line(p(br, h)),
        Cubic(p(br * k, h), p(0., h - br * k), p(0., h - br)), Line(p(0., end)),
        Cubic(p(0., end - handle), p(left, start + handle), p(left, start)), Line(p(left, tr)),
        Cubic(p(left, tr * k), p(left + tr * k, 0.), p(left + tr, 0.)), Close]
}

fn smooth_outline(c: &mut dyn Canvas, pts: &[Point], color: Color) {
    c.path(&outline(pts), Paint::Fill(color));
}
fn outline(pts: &[Point]) -> Vec<PathVerb> {
    let Some(first) = pts.first() else { return Vec::new(); };
    let last = &pts[pts.len() - 1];
    let midpoint = |a: Point, b: Point| Point::new((a.x + b.x) * 0.5, (a.y + b.y) * 0.5);
    let mut path = Vec::with_capacity(pts.len() + 2);
    path.push(PathVerb::Move(midpoint(*first, *last)));
    for i in 0..pts.len() { path.push(PathVerb::Quad(pts[i], midpoint(pts[i], pts[(i + 1) % pts.len()]))); }
    path.push(PathVerb::Close);
    path
}

