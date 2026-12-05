use native_ui::IRect;

#[derive(Debug, thiserror::Error)]
pub(crate) enum WindowError {
    #[error(transparent)] Jni(#[from] jni::errors::Error),
    #[cfg(target_os = "android")]
    #[error(transparent)] Mount(#[from] native_ui::android::MountError),
    #[error("{0}")] Invalid(&'static str),
}
pub(crate) type Result<T> = std::result::Result<T, WindowError>;

#[derive(Default)]
pub(crate) struct Page {
    pub route: String,
    pub title: String,
    pub items: Vec<Item>,
}

#[derive(Clone, Default)]
pub(crate) struct Item {
    pub id: String,
    pub label: String,
    pub value: String,
    pub kind: String,
    pub enabled: bool,
    pub checked: bool,
}

impl Item {
    pub(crate) fn rename_editor(&self) -> bool {
        self.kind == "edit" && self.id.ends_with(".name-edit")
    }

    pub(crate) fn rename_support(&self) -> bool {
        self.kind == "text" && self.id.ends_with(".name-error")
    }

    fn recording(&self) -> bool {
        matches!(self.kind.as_str(), "library-recording" | "library-recording-selected")
    }

    fn identity_kind(&self) -> &str {
        if self.recording() { "library-recording" } else { &self.kind }
    }

    fn click_value(&self) -> String {
        if self.recording() { String::new() }
        else if self.kind == "toggle" { (!self.checked).to_string() }
        else { self.value.clone() }
    }
}

struct Packet<'a>(&'a [u8]);
impl Packet<'_> {
    fn take(&mut self, n: usize) -> Result<&[u8]> {
        let (head, tail) = self.0.split_at_checked(n).ok_or(WindowError::Invalid("Truncated page"))?;
        self.0 = tail;
        Ok(head)
    }
    fn length(&mut self) -> Result<usize> {
        Ok(u32::from_be_bytes(self.take(4)?.try_into().unwrap()) as usize)
    }
    fn string(&mut self) -> Result<String> {
        let n = self.length()?;
        std::str::from_utf8(self.take(n)?).map(str::to_owned).map_err(|_| WindowError::Invalid("Invalid UTF-8"))
    }
}

impl Page {
    pub(crate) fn decode(bytes: &[u8]) -> Result<(Self, Option<crate::catalog::Update>)> {
        let mut input = Packet(bytes);
        let route = input.string()?;
        let title = input.string()?;
        let count = input.length()?;
        if count > input.0.len() / 18 { return Err(WindowError::Invalid("Invalid page length")); }
        let mut items = Vec::with_capacity(count);
        for _ in 0..count {
            items.push(Item { id: input.string()?, label: input.string()?, value: input.string()?, kind: input.string()?,
                enabled: input.take(1)?[0] != 0, checked: input.take(1)?[0] != 0 });
        }
        let catalog = if input.0.is_empty() { None } else {
            if route != "library" { return Err(WindowError::Invalid("Unexpected catalog")); }
            let kinds = match input.take(1)?[0] {
                1 => crate::catalog::Kinds::Retain,
                2 => { let n = input.length()?; crate::catalog::Kinds::Full(input.take(n)?.to_vec()) }
                3 => {
                    let previous = input.length()?;
                    let n = input.length()?;
                    crate::catalog::Kinds::ReplacePrefix { previous, kinds: input.take(n)?.to_vec() }
                }
                _ => return Err(WindowError::Invalid("Invalid catalog packet")),
            };
            let rows = (0..count).map(|_| input.length().map(|row| row.checked_sub(1))).collect::<Result<Vec<_>>>()?;
            Some(crate::catalog::Update { kinds, rows })
        };
        if !input.0.is_empty() { return Err(WindowError::Invalid("Trailing page data")); }
        Ok((Self { route, title, items }, catalog))
    }
}

pub(crate) struct Scene {
    pub width: i32,
    pub height: i32,
    pub density: f32,
    pub dark: bool,
    pub rtl: bool,
    pub font_scale: f32,
    title_bounds: Option<IRect>,
    pub(crate) placements: Vec<(usize, IRect)>,
}

impl Scene {
    pub fn dp(&self, value: f32) -> i32 { (value * self.density).round() as i32 }
    pub fn title(&mut self, left: i32, top: i32, right: i32, bottom: i32) {
        self.title_bounds = Some(IRect::new(left, top, right.max(left), bottom.max(top)));
    }
    pub fn item(&mut self, index: usize, left: i32, top: i32, right: i32, bottom: i32) {
        self.placements.push((index, IRect::new(left, top, right.max(left), bottom.max(top))));
    }
}

#[cfg(target_os = "android")]
pub(crate) use android::Window;

#[cfg(target_os = "android")]
mod android {
    use super::{Page, Scene, Result, WindowError, IRect};
    use std::{cell::RefCell, collections::{HashMap, HashSet}, rc::Rc};

    use jni::{Env, JValue, JavaVM, jni_sig, jni_str, objects::{JClassLoader, JIntArray, JObject, JString}, refs::Global};
    use native_ui::{
        android::{AndroidActionBridge, MountedAndroidActions, AndroidAppWindow, AndroidEditableBridge, AndroidEditableField, bind_child_bounds},
        app::AppHost, dsl::{ActionId, ButtonLabelLayout, Content, Node, RadioChoice, TextField, TextFieldDeclaration},
    };
    use crate::appearance::{Material, ReverbTheme};

    type ActionSink = Box<dyn Fn(ActionId)>;
    fn child_at<'a>(env: &mut Env<'a>, frame: &JObject, index: usize) -> jni::errors::Result<JObject<'a>> {
        env.call_method(frame, jni_str!("getChildAt"), jni_sig!("(I)Landroid/view/View;"), &[(index as i32).into()])?.l()
    }

    struct Callbacks {
        owner: Global<JObject<'static>>,
        vm: JavaVM,
        actions: RefCell<HashMap<u32, (String, String)>>,
    }

    impl Callbacks {
        fn send(&self, token: ActionId, change: Option<String>) {
            let Some((id, value)) = self.actions.borrow().get(&token.0).cloned() else { return };
            // Android invokes both listener types on the UI thread inside a JNI frame.
            let _ = self.vm.with_local_frame(4, |env| -> jni::errors::Result<()> {
                let id = JString::from_str(env, id)?;
                let value = JString::from_str(env, change.unwrap_or(value))?;
                env.call_method(self.owner.as_obj(), jni_str!("dispatch"),
                    jni_sig!("(Ljava/lang/String;Ljava/lang/String;)V"), &[JValue::Object(&id), JValue::Object(&value)])?;
                Ok(())
            });
        }
    }

    pub(crate) struct Window {
        host: AndroidAppWindow<ActionSink>,
        backdrop: Global<JObject<'static>>,
        fields_host: Global<JObject<'static>>,
        bridge: AndroidEditableBridge,
        callbacks: Rc<Callbacks>,
        fields: HashMap<u32, AndroidEditableField>,
        row_bridge: AndroidActionBridge,
        recordings: HashMap<u32, MountedAndroidActions>,
        page: Page,
        tokens: Vec<u32>,
        next_token: u32,
        catalog: Option<crate::catalog::Catalog>,
    }

    impl Window {
        pub fn new(env: &mut Env<'_>, owner: &JObject<'_>, host: &JObject<'_>, backdrop: &JObject<'_>, fields: &JObject<'_>, loader: &JClassLoader<'_>) -> Result<Self> {
            let callbacks = Rc::new(Callbacks { owner: env.new_global_ref(owner)?, vm: env.get_java_vm()?, actions: RefCell::default() });
            let target = Rc::clone(&callbacks);
            let sink: ActionSink = Box::new(move |id| target.send(id, None));
            Ok(Self { host: AndroidAppWindow::new(env, host, loader, sink)?, backdrop: env.new_global_ref(backdrop)?, fields_host: env.new_global_ref(fields)?,
                row_bridge: AndroidActionBridge::new(env, loader)?, recordings: HashMap::new(),
                bridge: AndroidEditableBridge::new(env, loader)?, callbacks, fields: HashMap::new(), page: Page::default(),
                tokens: Vec::new(), next_token: 1, catalog: None })
        }

        pub fn bind(&mut self, page: Page, update: Option<crate::catalog::Update>) -> Result<()> {
            if let Some(update) = update { self.catalog.get_or_insert_with(Default::default).bind(update)?; }
            else { self.catalog = None; }
            let mut old = HashMap::new();
            if page.route == self.page.route {
                for (item, &token) in self.page.items.iter().zip(&self.tokens) {
                    old.insert((&item.id, item.identity_kind()), token);
                }
            }
            let mut tokens = Vec::with_capacity(page.items.len());
            let mut actions = HashMap::new();
            for item in &page.items {
                let token = if let Some(token) = old.remove(&(&item.id, item.identity_kind())) { token } else {
                    let token = self.next_token;
                    self.next_token = token.checked_add(1).ok_or(WindowError::Invalid("Action IDs exhausted"))?;
                    token
                };
                if item.enabled {
                    let value = item.click_value();
                    actions.insert(token, (item.id.clone(), value));
                }
                tokens.push(token);
            }
            self.page = page;
            self.tokens = tokens;
            self.callbacks.actions.replace(actions);
            Ok(())
        }

        pub fn present<'local>(&mut self, env: &mut Env<'local>, width: i32, height: i32, density: f32, dark: bool, rtl: bool, font_scale: f32, settings_geometry: crate::settings::Geometry) -> Result<JIntArray<'local>> {
            if width < 1 || height < 1 || !density.is_finite() || density <= 0. || !font_scale.is_finite() || font_scale <= 0. { return Err(WindowError::Invalid("Invalid window metrics")); }
            let mut scene = Scene { width, height, density, dark, rtl, font_scale, title_bounds: None, placements: Vec::new() };
            // Only the stationary capture scene negotiates child measure specs with Android.
            let capture = if self.page.route == "home" &&
                self.page.items.iter().any(|i| i.id.starts_with("home.capture.")) {
                let inputs = env.call_method(self.callbacks.owner.as_obj(), jni_str!("captureControlInputs"),
                    jni_sig!("()[I"), &[])?.l()?;
                let inputs = env.cast_local::<jni::objects::JIntArray>(inputs)?;
                let mut values = [0; 11];
                env.get_int_array_region(&inputs, 0, &mut values)?;
                let [w, h, sw, sh, spacing, segment, ah, gap, size, one, two] = values;
                let style = native_ui::layout::CaptureControlRowStyle {
                    preferred: native_ui::ISize::new(w, h), selector: native_ui::ISize::new(sw, sh),
                    selector_spacing: spacing, segment_width: segment, action_height: ah,
                    action_spacing: gap, action_size: size,
                };
                crate::home::CaptureRows::measure(width, height, density, rtl, style,
                    (one >= 0 && two >= 0).then_some([one, two]))
            } else { None };
            let mut intrinsic_bottom = if let Some(catalog) = &mut self.catalog {
                let trim = if self.page.items.iter().any(|item| item.id.ends_with(".trim-heading")) {
                    let array = env.call_method(self.callbacks.owner.as_obj(), jni_str!("libraryTrimMetrics"),
                        jni_sig!("()[I"), &[])?.l()?;
                    let array = env.cast_local::<jni::objects::JIntArray>(array)?;
                    let mut values = [0; 5];
                    env.get_int_array_region(&array, 0, &mut values)?;
                    let [inset, wave_height, control_gap, heading_height, heading_gap] = values;
                    Some(crate::library::TrimGeometry { inset, wave_height, control_gap, heading_height, heading_gap })
                } else { None };
                catalog.layout(&self.page, &mut scene, trim, |kind, width| {
                    let class = match kind {
                        crate::catalog::MeasuredParts::Rename => jni_str!("app/smallthingz/reverb/NativeLibraryRenameField"),
                        crate::catalog::MeasuredParts::TrimFooter => jni_str!("app/smallthingz/reverb/nativeui/NativeLibraryTrimButtons"),
                    };
                    let parts = env.call_static_method(class,
                        jni_str!("measureParts"), jni_sig!("(Landroid/widget/FrameLayout;I)J"),
                        &[JValue::Object(self.fields_host.as_obj()), width.into()])?.j()?;
                    Ok(((parts >> 32) as i32, parts as i32))
                })?;
                None
            } else { crate::scenes::layout_with_capture(&self.page, &mut scene, settings_geometry, capture.as_ref()) };
            crate::clearance_dial::reserve_face(&self.page, &mut scene, &mut intrinsic_bottom, |fit_width| -> Result<i32> {
                Ok(env.call_static_method(jni_str!("app/smallthingz/reverb/NativeSettingsClearanceDial"),
                    jni_str!("maximumLabelHeight"), jni_sig!("(Landroid/widget/FrameLayout;IZ)I"),
                    &[self.fields_host.as_obj().into(), fit_width.into(), rtl.into()])?.i()?)
            })?;
            let selectors = if let Some(bottom) = &mut intrinsic_bottom {
                crate::settings_selectors::fit(&self.page, &mut scene, bottom, |id, width| {
                    let id = env.new_string(id)?;
                    let result = env.call_static_method(jni_str!("app/smallthingz/reverb/NativeSettingsSelectorSlots"),
                        jni_str!("measure"), jni_sig!("(Landroid/widget/FrameLayout;Ljava/lang/String;IZ)[I"),
                        &[self.fields_host.as_obj().into(), (&id).into(), width.into(), rtl.into()])?.l()?;
                    let array = env.cast_local::<jni::objects::JIntArray>(result)?;
                    let mut sizes = vec![0; array.len(env)?];
                    if !sizes.is_empty() { env.get_int_array_region(&array, 0, &mut sizes)?; }
                    Ok(sizes)
                })?
            } else { Default::default() };
            let storage = if let Some(bottom) = &mut intrinsic_bottom {
                crate::settings::fit_storage(&self.page, &mut scene, bottom, |path, width, label, inner| {
                    let path = env.new_string(path)?;
                    let label = env.new_string(label)?;
                    let array = env.call_static_method(jni_str!("app/smallthingz/reverb/nativeui/NativeSettingsStorage"),
                        jni_str!("measure"), jni_sig!("(Landroid/widget/FrameLayout;Ljava/lang/String;ILjava/lang/String;IZ)[I"),
                        &[JValue::Object(self.fields_host.as_obj()), JValue::Object(path.as_ref()), width.into(), JValue::Object(label.as_ref()),
                          inner.into(), rtl.into()])?.l()?;
                    let array = env.cast_local::<jni::objects::JIntArray>(array)?;
                    let mut sizes = [0; 3];
                    env.get_int_array_region(&array, 0, &mut sizes)?;
                    Ok(sizes)
                })?
            } else { None };
            if self.page.route == "incidents" && self.page.items.iter().any(crate::incidents::detail_text) {
                let inputs = env.call_method(self.callbacks.owner.as_obj(), jni_str!("incidentDetailHeights"),
                    jni_sig!("()[I"), &[])?.l()?;
                let inputs = env.cast_local::<jni::objects::JIntArray>(inputs)?;
                let mut heights = vec![0; inputs.len(env)?];
                if !heights.is_empty() {
                    inputs.get_region(env, 0, &mut heights)?;
                    crate::incidents::fit_detail_heights(&self.page, &mut scene, &heights)?;
                }
            }
            // Decorative frames precede controls in native-ui's declared child order.
            // A heading opens a new group of rows. Home's stationary controls float on its page.
            let mut groups: Vec<IRect> = Vec::new();
            if !self.page.items.iter().any(|item| item.kind == "blob") {
                for &(index, bounds) in &scene.placements {
                    let item = &self.page.items[index];
                    if self.page.route == "onboarding" && item.kind == "onboarding-progress" { continue; }
                    if item.kind == "library-header-slot" { continue; }
                    if selectors.owns(index) {
                        if let Some((first, editor)) = selectors.tile_editor {
                            if index == first { groups.push(editor); }
                        }
                        continue;
                    }
                    if let Some((range, body)) = &selectors.body {
                        if range.contains(&index) {
                            if range.start == index { groups.push(*body); }
                            continue;
                        }
                    }
                    if let Some(body) = storage {
                        if item.id == "storage.title" { continue; }
                        if item.id == "directory" { groups.push(body); continue; }
                    }
                    let starts_tile_editor = self.page.route == "settings" && item.id.starts_with("tile.buffer.")
                        && (index == 0 || !self.page.items[index - 1].id.starts_with("tile.buffer."));
                    if starts_tile_editor {
                        let mut editor = bounds;
                        editor.top -= scene.dp(8.);
                        groups.push(editor);
                    } else if groups.is_empty() || item.kind == "heading" ||
                        (self.page.route == "settings" && index > 0 && self.page.items[index - 1].id == "tile.cancel") ||
                        (self.catalog.is_some() &&
                        groups.last().is_some_and(|g| bounds.top.saturating_sub(g.bottom) > scene.dp(16. * font_scale.max(1.)))) {
                        groups.push(bounds);
                    } else if let Some(group) = groups.last_mut() {
                        group.left = group.left.min(bounds.left);
                        group.top = group.top.min(bounds.top);
                        group.right = group.right.max(bounds.right);
                        group.bottom = group.bottom.max(bounds.bottom);
                        if self.page.route == "settings" && item.id == "tile.cancel" {
                            group.bottom += scene.dp(6.);
                        }
                    }
                }
            }
            let decorations: Vec<_> = groups.into_iter().map(|bounds| Node {
                bounds, background: None, content: Content::Frame { children: &[] },
            }).collect();
            let mut children = Vec::new();
            let mut styles = Vec::new();
            if let Some(bounds) = scene.title_bounds {
                children.push(Node { bounds, background: None, content: Content::Text { text: &self.page.title } });
                styles.push(("title", false, true, self.page.route == "settings", None));
            }
            let mut content_height = height.max(scene.title_bounds.map_or(0, |rect| rect.bottom))
                .max(storage.map_or(0, |body| body.bottom));
            let captions: Vec<_> = self.page.items.iter().map(|item| {
                if item.value.is_empty() || matches!(item.kind.as_str(), "edit" | "blob" | "library-range") {
                    item.label.clone()
                } else { format!("{}\n{}", item.label, item.value) }
            }).collect();
            let choices: Vec<_> = self.page.items.iter().enumerate().map(|(index, item)| {
                RadioChoice { selected: item.checked, enabled: item.enabled, ..RadioChoice::new(&item.id, &captions[index], ActionId(self.tokens[index])) }
            }).collect();
            let mut editors = Vec::new();
            if let Some(catalog) = &self.catalog {
                content_height = content_height.max(catalog.starts.last().copied().unwrap_or(0));
            }
            let mut geometry = vec![height];
            let mut ranges = Vec::new();
            let mut rows = Vec::new();
            for &(index, bounds) in &scene.placements {
                let item = self.page.items.get(index).ok_or(WindowError::Invalid("Invalid screen item index"))?;
                content_height = content_height.max(bounds.bottom);
                if matches!(self.page.route.as_str(), "settings" | "incidents" | "onboarding" | "library") {
                    geometry.extend([index as i32, bounds.left, bounds.top, bounds.right, bounds.bottom]);
                }
                if selectors.owns(index) { continue; }
                if item.kind == "library-header-slot" { continue; }
                if item.recording() { rows.push((index, bounds)); continue; }
                if self.catalog.is_some() && (item.rename_editor() || item.rename_support()) { continue; }
                let content = match item.kind.as_str() {
                    "onboarding-progress" | "library-trim-button" | "compression-slider" | "settings-duration" | "settings-curve" | "settings-calibration" | "settings-clearance" | "settings-dropdown" |
                    "settings-tile-label" | "settings-tile-action" => continue,
                    "library-range" | "home-duration" | "fine-seek" if self.page.route == "home" => {
                        // Home owns these controls per draft. Preview uses their geometry
                        // without mounting a second timeline or duration wheel.
                        geometry.extend([index as i32, bounds.left, bounds.top, bounds.right, bounds.bottom]);
                        continue;
                    }
                    "library-range" => { ranges.push((index, bounds)); continue; }
                    "fine-seek" => continue, // Library placements are already in the viewport packet.
                    "edit" => { editors.push((index, bounds)); continue; }
                    "blob" => {
                        if self.page.route == "home" {
                            let swipe = capture.map_or_else(|| crate::home::swipe_bounds(width, height, density), |rows| rows.swipe);
                            geometry.extend([-3, swipe.left, swipe.top, swipe.right, swipe.bottom]);
                        }
                        geometry.extend([index as i32, bounds.left, bounds.top, bounds.right, bounds.bottom]);
                        continue;
                    }
                    "text" | "heading" => Content::Text { text: &captions[index] },
                    "choice" | "toggle" => Content::Radio { choice: &choices[index] },
                    _ => Content::Button { label: &captions[index], label_layout: ButtonLabelLayout::PlatformDefault,
                        action: ActionId(self.tokens[index]), enabled: item.enabled },
                };
                styles.push((item.kind.as_str(), item.checked, item.enabled, matches!(item.id.as_str(), "home.primary" | "home.secondary"), Some(item)));
                children.push(Node { bounds, background: None, content });
            }
            let theme = ReverbTheme::resolve(env, self.backdrop.as_obj(), scene.dark)?;
            let dialog = self.page.route == "about";
            let bounds = IRect::from_xywh(0, 0, width, content_height);
            let planes = [
                Node { bounds, background: None, content: Content::Frame { children: &decorations } },
                Node { bounds, background: None, content: Content::Frame { children: &children } },
            ];
            let root = Node { bounds, background: None, content: Content::Frame { children: &planes } };
            self.host.present(&root)?;
            crate::appearance::background(env, self.backdrop.as_obj(), theme, if dialog { Material::Dialog } else { Material::Page }, density)?;
            let root = self.host.view().ok_or(WindowError::Invalid("Missing presented root"))?;
            let groups = child_at(env, root, 0)?;
            let controls = child_at(env, root, 1)?;
            for slot in 0..decorations.len() {
                env.with_local_frame(4, |env| -> jni::errors::Result<()> {
                    let group = child_at(env, &groups, slot)?;
                    crate::appearance::background(env, &group, theme, Material::Group, density)
                })?;
            }
            for (slot, (kind, checked, enabled, readout, item)) in styles.into_iter().enumerate() {
                env.with_local_frame(4, |env| -> jni::errors::Result<()> {
                    let child = child_at(env, &controls, slot)?;
                    // native-ui owns a radio's unkeyed ChoiceId tag and validates it on every rebind.
                    if matches!(children[slot].content, Content::Button { .. } | Content::Text { .. })
                        && matches!(self.page.route.as_str(), "library" | "home" | "settings" | "incidents") {
                        let tagged = match self.page.route.as_str() {
                            "settings" => item.filter(|i| matches!(i.id.as_str(), "nav:back" | "undo" | "save")),
                            "incidents" => item.filter(|i| matches!(i.id.as_str(), "back" | "selection.start" | "selection.all")),
                            _ => item,
                        };
                        let tag = match tagged {
                            Some(item) => JObject::from(env.new_string(&item.id)?),
                            None => JObject::null(),
                        };
                        env.call_method(&child, jni_str!("setTag"), jni_sig!("(Ljava/lang/Object;)V"), &[(&tag).into()])?;
                    }
                    let storage_id = item.filter(|_| storage.is_some()).map(|i| i.id.as_str());
                    let path = storage_id == Some("directory");
                    let storage_button = matches!(storage_id, Some("directory.choose" | "directory.default" | "directory.move"));
                    let style = if path {
                        "storage-path"
                    } else if self.page.route == "library" && kind == "heading" && item.is_some_and(|i| i.id.ends_with(".trim-heading")) {
                        "library-trim-heading"
                    } else if self.page.route == "library" && kind == "text" && item.is_some_and(|i| i.id.ends_with(".trim-heading.interval")) {
                        "library-trim-interval"
                    } else {
                        kind
                    };
                    crate::appearance::style_control(env, &child, theme, style,
                        checked, enabled, density, dialog)?;
                    if matches!(kind, "title" | "heading" | "text") {
                        env.call_method(&child, jni_str!("setPaddingRelative"), jni_sig!("(IIII)V"),
                            &[0.into(), 0.into(), 0.into(), 0.into()])?;
                    }
                    if path || storage_button {
                        let ink = match storage_id {
                            Some("directory.move") if enabled => theme.accent,
                            Some("directory.move") => (theme.ink & 0x00ffffff) | 0x61000000,
                            _ if !enabled => (theme.muted & 0x00ffffff) | 0x61000000,
                            _ => theme.muted,
                        };
                        env.call_method(&child, jni_str!("setTextColor"), jni_sig!("(I)V"), &[(ink as i32).into()])?;
                    }
                    if let Some(item) = item {
                        crate::toolbar_icons::apply(env, &child, &self.page.route, &item.id, item.checked, theme.edge)?;
                        if storage_button {
                            env.call_static_method(jni_str!("app/smallthingz/reverb/nativeui/NativeSettingsStorage"),
                                jni_str!("surface"), jni_sig!("(Landroid/widget/FrameLayout;Landroid/widget/Button;ZII)V"),
                                &[self.fields_host.as_obj().into(), (&child).into(), (item.id == "directory.move").into(), (theme.group as i32).into(),
                                  theme.button_ripple_color().into()])?;
                        }
                        if !matches!(kind, "text" | "heading") {
                            let key = env.new_string(&item.id)?;
                            env.call_method(self.callbacks.owner.as_obj(), jni_str!("bindActionKeys"),
                                jni_sig!("(Landroid/view/View;Ljava/lang/String;)V"),
                                &[JValue::Object(&child), JValue::Object(key.as_ref())])?;
                        }
                    }
                    if readout {
                        env.call_method(&child, jni_str!("setGravity"), jni_sig!("(I)V"), &[17.into()])?;
                    }
                    Ok(())
                })?;
            }
            // A recording's gesture and focus belong to its identity, even as its position
            // shifts. Never rebind a pressed Android Button to another recording.
            let live_rows: HashSet<_> = rows.iter().map(|&(index, _)| self.tokens[index]).collect();
            let retired: Vec<_> = self.recordings.keys().filter(|key| !live_rows.contains(key)).copied().collect();
            for key in retired {
                self.recordings.get_mut(&key).unwrap().unmount(env)?;
                self.recordings.remove(&key);
            }
            for (index, bounds) in rows {
                let item = &self.page.items[index];
                let token = self.tokens[index];
                let node = Node { bounds, background: None, content: Content::Button {
                    label: &captions[index], label_layout: ButtonLabelLayout::PlatformDefault,
                    action: ActionId(token), enabled: item.enabled,
                }};
                let row = match self.recordings.entry(token) {
                    std::collections::hash_map::Entry::Occupied(entry) => {
                        let row = entry.into_mut();
                        if !row.bind(env, &node)? { return Err(WindowError::Invalid("Recording button changed type")); }
                        row
                    }
                    std::collections::hash_map::Entry::Vacant(entry) => {
                        let target = Rc::clone(&self.callbacks);
                        entry.insert(self.row_bridge.mount_retained(env, self.fields_host.as_obj(), &node,
                            move |action| target.send(action, None))?)
                    }
                };
                env.with_local_frame(4, |env| -> jni::errors::Result<()> {
                    crate::appearance::style_control(env, row.view(), theme, "library-recording", item.checked, item.enabled, density, dialog)?;
                    let key = env.new_string(&item.id)?;
                    env.call_method(self.callbacks.owner.as_obj(), jni_str!("bindRecordingRow"),
                        jni_sig!("(Landroid/widget/Button;Ljava/lang/String;ZI)V"),
                        &[JValue::Object(row.view()), JValue::Object(key.as_ref()), (item.kind == "library-recording-selected").into(),
                          theme.button_ripple_color().into()])?;
                    Ok(())
                })?;
            }
            for (index, bounds) in ranges {
                crate::library::mount_range(env, self.fields_host.as_obj(), &self.page.items[index].id, bounds)?;
            }
            let mut live = HashSet::new();
            for (index, bounds) in editors {
                let item = &self.page.items[index];
                let token = self.tokens[index];
                live.insert(token);
                let declaration = TextFieldDeclaration { action: ActionId(token),
                    field: TextField { enabled: item.enabled, ..TextField::new(&item.value, &item.label) } };
                if let Some(field) = self.fields.get(&token) {
                    field.update(env, &declaration)?;
                    bind_child_bounds(env, self.fields_host.as_obj(), field.view(), bounds)?;
                } else {
                    let target = Rc::clone(&self.callbacks);
                    let node = Node { bounds, background: None, content: Content::TextField { field: &declaration } };
                    let field = self.bridge.mount(env, self.fields_host.as_obj(), &node, move |edit| {
                        target.send(edit.action, Some(String::from_utf16_lossy(&edit.state.text)));
                    })?;
                    env.with_local_frame(3, |env| -> jni::errors::Result<()> {
                        let tag = env.new_string(&item.id)?;
                        env.call_method(field.view(), jni_str!("setTag"), jni_sig!("(Ljava/lang/Object;)V"), &[JValue::Object(&tag)])?;
                        Ok(())
                    })?;
                    self.fields.insert(token, field);
                }
                if self.page.route == "settings" {
                    env.call_static_method(jni_str!("app/smallthingz/reverb/nativeui/ReverbSettingsAppearance"),
                        jni_str!("bindEditor"), jni_sig!("(Landroid/widget/EditText;I)V"),
                        &[JValue::Object(self.fields[&token].view()), (theme.accent as i32).into()])?;
                }
                crate::appearance::style_control(env, self.fields[&token].view(), theme, "edit", false, item.enabled, density, dialog)?;
            }
            let retired: Vec<_> = self.fields.keys().filter(|id| !live.contains(id)).copied().collect();
            for id in retired {
                self.fields[&id].unmount(env)?;
                self.fields.remove(&id);
            }
            let report = self.catalog.as_mut().filter(|catalog| catalog.report);
            if report.is_some() { geometry.push(-1); }
            let split = geometry.len();
            if let Some(bottom) = intrinsic_bottom {
                geometry.extend([-2, bottom]);
                content_height = content_height.max(bottom);
            }
            if let Some(rows) = capture {
                let r = rows.surface;
                let [one, two, cap] = rows.selector_measure;
                geometry.extend([-4, r.left, r.top, r.right, r.bottom, -5, one, two, cap, 0]);
            }
            geometry[0] = content_height;
            let starts = report.as_ref().map_or(&[][..], |catalog| catalog.starts.as_slice());
            let len = geometry.len().checked_add(starts.len()).filter(|&n| n <= i32::MAX as usize)
                .ok_or(WindowError::Invalid("Geometry exceeds JNI array length"))?;
            let output = env.new_int_array(len)?;
            if starts.is_empty() {
                output.set_region(env, 0, &geometry)?;
            } else {
                let (prefix, suffix) = geometry.split_at(split);
                output.set_region(env, 0, prefix)?;
                output.set_region(env, split as i32, starts)?;
                if !suffix.is_empty() { output.set_region(env, (split + starts.len()) as i32, suffix)?; }
            }
            // A failed allocation or region write must not consume the pending catalog report.
            if let Some(catalog) = report { catalog.report = false; }
            Ok(output)
        }

        pub fn close(&mut self, env: &mut Env<'_>) -> Result<()> {
            self.callbacks.actions.borrow_mut().clear();
            for row in self.recordings.values_mut() { row.unmount(env)?; }
            self.recordings.clear();
            for field in self.fields.values() { field.unmount(env)?; }
            self.fields.clear();
            self.host.unmount(env)?;
            crate::appearance::release_background(env, self.backdrop.as_obj())?;
            Ok(())
        }
    }
}


#[cfg(test)]
mod clearance_geometry_tests {
    use super::{Item, Page, Scene};
    use crate::{clearance_dial, scenes, settings};

    #[test]
    fn measured_maximum_grows_the_pair_and_advances_following_content_once() {
        for route in ["settings", "onboarding"] {
            for rtl in [false, true] {
                let page = Page { route: route.into(), title: String::new(),
                    items: [("calibration.press", "settings-calibration"), ("clearance.fit", "settings-clearance"),
                            ("following", "text")].map(|(id, kind)| Item {
                                id: id.into(), kind: kind.into(), ..Default::default()
                            }).into() };
                let mut scene = Scene { width: 183, height: 100, density: 1.25, dark: false,
                    rtl, font_scale: 1.8, title_bounds: None, placements: Vec::new() };
                let mut bottom = scenes::layout_with_geometry(&page, &mut scene, settings::Geometry {
                    clearance_width_dp: 17, ..Default::default()
                });
                let original = scene.placements.clone();
                let intrinsic = bottom;
                for (label, extra) in [(12, 0), (213, 213 + 30 - original[1].1.height())] {
                    clearance_dial::reserve_face(&page, &mut scene, &mut bottom, |w| {
                        assert_eq!(w, 21);
                        Ok::<i32, ()>(label)
                    }).unwrap();
                    for i in 0..3 {
                        let rect = scene.placements[i].1;
                        let old = original[i].1;
                        assert_eq!((rect.left, rect.right), (old.left, old.right));
                        assert_eq!(rect.top, old.top + if i == 2 { extra } else { 0 });
                        assert_eq!(rect.bottom, old.bottom + extra);
                    }
                    assert_eq!(bottom, intrinsic.map(|height| height + extra));
                }
                let settled = scene.placements.clone();
                clearance_dial::reserve_face(&page, &mut scene, &mut bottom, |_| Ok::<i32, ()>(213)).unwrap();
                assert_eq!(scene.placements, settled);
            }
        }
    }
}

#[cfg(test)]
mod compression_geometry_tests {
    use super::{Item, Page, Scene};
    use crate::{scenes::layout_with_geometry, settings};

    #[test]
    fn compression_band_uses_the_android_measurement_in_both_scrolling_forms() {
        for route in ["settings", "onboarding"] {
            for rtl in [false, true] {
                for font_scale in [1., 1.8] {
                    let page = Page { route: route.into(), title: String::new(),
                        items: [("flac", "toggle"), ("owner-specific-id", "compression-slider"), ("following", "button")]
                            .map(|(id, kind)| Item { id: id.into(), kind: kind.into(), ..Default::default() }).into() };
                    for height in [93, 146] {
                        let mut scene = Scene { width: 245, height: 120, density: 1.25, dark: false, rtl,
                            font_scale, title_bounds: None, placements: Vec::new() };
                        let bottom = layout_with_geometry(&page, &mut scene, settings::Geometry {
                            compression_height_px: height, ..Default::default()
                        });
                        let rows = &scene.placements;
                        assert_eq!(rows.len(), 3);
                        let band = rows[1].1;
                        assert_eq!((band.left, band.right, band.top, band.bottom),
                            (20, 225, rows[0].1.bottom, rows[0].1.bottom + height));
                        assert!(rows[2].1.top >= band.bottom);
                        if route == "settings" { assert!(bottom.unwrap() >= rows[2].1.bottom); }
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod settings_duration_geometry_tests {
    use super::{Item, Page, Scene};

    #[test]
    fn settings_wheels_keep_their_measured_bands_and_section_insets() {
        let page = Page { route: "settings".into(), title: String::new(),
            items: [("quick.save", "toggle"), ("quick.duration", "settings-duration"),
                ("restart.auto", "toggle"), ("tile.buffer.ONE_SHOT", "toggle"),
                ("tile.buffer.LOOPING", "toggle"), ("tile.seconds", "settings-duration"),
                ("tile.save", "button"), ("tile.cancel", "button")].map(|(id, kind)|
                Item { id: id.into(), kind: kind.into(), ..Item::default() }).into() };
        for density in [1.0, 1.25] {
            for font_scale in [1.0, 1.8] {
                for rtl in [false, true] {
                    let mut scene = Scene { width: 450, height: 400, density, dark: false, rtl,
                        font_scale, title_bounds: None, placements: Vec::new() };
                    let bottom = crate::scenes::layout_with_geometry(&page, &mut scene,
                        crate::settings::Geometry { tile_gutter_dp: 24, ..Default::default() }).unwrap();
                    assert_eq!(scene.placements.len(), page.items.len());
                    let rows = &scene.placements;
                    for (index, side, gap) in [(1, scene.dp(16.) + scene.dp(14.), scene.dp(8.)),
                        (5, scene.dp(24.) + scene.dp(8.), scene.dp(4.))] {
                        let row = rows[index].1;
                        assert_eq!((row.left, row.right), (side, scene.width - side));
                        assert_eq!(row.bottom - row.top, scene.dp(160.));
                        assert_eq!(row.top - rows[index - 1].1.bottom, gap);
                        assert_eq!(rows[index + 1].1.top - row.bottom, gap);
                    }
                    assert_eq!(rows[6].1.bottom + scene.dp(6.), bottom);
                }
            }
        }
    }
}

#[cfg(test)]
mod home_range_geometry_tests {
    use super::{Item, Page, Scene};

    #[test]
    fn measured_body_reserves_the_same_wave_slot_while_preparing() {
        let ready = [("range.heading", "heading"), ("range.duration", "home-duration"),
            ("opaque-draft", "library-range"), ("range.start", "edit"), ("range.end", "edit"),
            ("opaque-draft.fine-seek", "fine-seek"), ("range.preview", "button"),
            ("range.buffer", "text"), ("draft.cancel", "button"), ("range.submit", "button")];
        let loading = [("range.heading", "heading"), ("range.preparing", "text"),
            ("range.buffer", "text"), ("draft.cancel", "button"), ("range.submit", "button")];
        for (body, expected_wheel, timeline_top, timeline_height, puck_top, puck_height) in [
            (102, false, 0, 102, 102, 0), (200, false, 0, 200, 200, 0),
            (300, false, 0, 232, 234, 66), (389, false, 18, 232, 252, 120),
            (390, true, 164, 226, 390, 0), (465, true, 164, 250, 422, 43),
            (800, true, 287, 250, 545, 132),
        ] {
            let layout = |items: &[(&str, &str)]| {
                let page = Page { route: "home".into(), title: "Export".into(),
                    items: items.iter().map(|&(id, kind)| Item {
                        id: id.into(), kind: kind.into(), ..Item::default()
                    }).collect() };
                let mut scene = Scene { width: 411, height: body, rtl: false, density: 1.,
                    font_scale: 1., dark: false, title_bounds: None, placements: Vec::new() };
                crate::scenes::layout(&page, &mut scene);
                scene.placements.into_iter().collect::<std::collections::HashMap<_, _>>()
            };
            let pending = layout(&loading);
            let mounted = layout(&ready);
            assert_eq!(pending.len(), 1);
            assert_eq!(mounted[&2], native_ui::IRect::new(0, timeline_top, 411, timeline_top + timeline_height));
            let wave_top = timeline_top + 42;
            assert_eq!(pending[&1], native_ui::IRect::new(12, wave_top, 399, wave_top + timeline_height.min(146)));
            assert_eq!(mounted.contains_key(&1), expected_wheel);
            assert_eq!(mounted[&5], native_ui::IRect::new(0, puck_top, 411, puck_top + puck_height));
            assert!(mounted.keys().all(|&i| (1..=6).contains(&i)));
            assert_eq!(mounted.contains_key(&6), puck_height == 0);
        }
    }
}

#[cfg(test)]
mod recording_tests {
    use super::Item;

    #[test]
    fn library_action_pair_mirrors_without_reordering_callbacks() {
        let page = super::Page {
            route: "library".into(), title: String::new(),
            items: ["row.share", "row.delete"].map(|id| Item {
                id: id.into(), label: id.into(), value: String::new(),
                kind: "button".into(), enabled: true, checked: false,
            }).into(),
        };
        let layout = |rtl| {
            let mut scene = super::Scene { width: 411, height: 600, density: 1.0,
                dark: false, rtl, font_scale: 1.0, title_bounds: None, placements: Vec::new() };
            crate::scenes::layout(&page, &mut scene);
            scene.placements
        };
        let ltr = layout(false);
        let rtl = layout(true);
        assert_eq!(ltr.len(), 2);
        assert_eq!(ltr[0].1.top, ltr[1].1.top);
        assert!(ltr[0].1.right < ltr[1].1.left);
        for ((index, left), (mirrored_index, right)) in ltr.iter().zip(&rtl) {
            assert_eq!(index, mirrored_index);
            assert_eq!((411 - left.right, 411 - left.left), (right.left, right.right));
        }
    }

    #[test]
    fn recording_click_keeps_metadata_out_of_action_payload() {
        for kind in ["library-recording", "library-recording-selected"] {
            let item = Item { id: "row.open".into(), label: "تسجيل".into(), value: "1:24".into(),
                kind: kind.into(), enabled: true, checked: false };
            assert_eq!(item.click_value(), "");
            assert_eq!(item.identity_kind(), "library-recording");
            assert_eq!(item.value, "1:24");
        }
    }
}

#[cfg(test)]
mod catalog_tests {
    use super::{Item, Page, Scene};
    use crate::catalog::{Catalog, Update};

    fn present(catalog: &mut Catalog, kinds: Option<Vec<u8>>, first: usize, rtl: bool, scale: f32) -> Scene {
        let mut page = Page { route: "library".into(), title: "Library".into(), items: Vec::new() };
        let mut rows = Vec::new();
        let mut add = |id: String, kind: &str, slot| {
            page.items.push(Item { id, kind: kind.into(), ..Item::default() });
            rows.push(slot);
        };
        add("nav:about".into(), "button", None);
        for (id, kind) in [("expanded", "library-recording"), ("expanded.edit", "edit"),
            ("expanded.play", "button"), ("expanded.trim", "button")] {
            add(id.into(), kind, Some(3));
        }
        for slot in first..first + 20 { add(format!("row.{slot}"), "library-recording", Some(slot)); }
        let mut scene = Scene { width: 420, height: 640, density: 1., dark: false,
            rtl, font_scale: scale, title_bounds: None, placements: Vec::new() };
        catalog.bind(Update { kinds: kinds.map_or(crate::catalog::Kinds::Retain, crate::catalog::Kinds::Full), rows }).unwrap();
        catalog.layout(&page, &mut scene, None, |_, _| unreachable!("fixture has no measured fields")).unwrap();
        scene
    }

    #[test]
    fn shifted_window_keeps_logical_heights_and_distant_expanded_row() {
        let mut catalog = Catalog::default();
        let mut slots = vec![0; 10_000];
        slots[0] = 1; // section heading
        let first = present(&mut catalog, Some(slots), 400, false, 1.);
        assert!(catalog.report);
        assert_eq!(catalog.starts.len(), 10_001);
        let origin = catalog.starts[0];
        assert_eq!(catalog.starts[3], origin + 50 + 2 * 62);
        assert_eq!(catalog.starts[4] - catalog.starts[3], 62 + 70 + 62);
        assert_eq!(catalog.starts[10_000] - origin, 50 + 9_999 * 62 + 70 + 62);
        assert_eq!(first.placements.len(), 25);
        assert_eq!(first.placements[1].1.top, catalog.starts[3]);
        assert_eq!(first.placements[5].1.top, catalog.starts[400]);
        catalog.report = false;
        let shifted = present(&mut catalog, None, 409, false, 1.);
        assert!(!catalog.report);
        assert_eq!(shifted.placements[5].1, first.placements[14].1);
        assert_eq!(shifted.placements[1].1, first.placements[1].1);
    }

    #[test]
    fn pinned_pair_mirrors_and_large_fonts_remeasure_full_catalog() {
        let mut catalog = Catalog::default();
        let left = present(&mut catalog, Some(vec![0; 600]), 100, false, 1.);
        let right = present(&mut catalog, None, 100, true, 2.);
        for index in [3, 4] {
            let a = left.placements[index].1;
            let b = right.placements[index].1;
            assert_eq!((420 - a.right, 420 - a.left), (b.left, b.right));
            assert_eq!(b.bottom - b.top, 2 * (a.bottom - a.top));
        }
        assert_eq!(catalog.starts[4] - catalog.starts[3], 2 * (62 + 70 + 62));
        assert_eq!(catalog.starts[600] - catalog.starts[599], 124);
    }
}

#[cfg(test)]
mod incident_scene_tests {
    use super::{Item, Page, Scene};

    #[test]
    fn title_and_rows_preserve_incident_gesture_indices_in_both_directions() {
        let page = Page {
            route: "incidents".into(),
            title: "Incidents".into(),
            items: [("back", "button"), ("selection.start", "button"), ("clear.all", "button"),
                    ("day.1", "heading"), ("group.1.message:detail", "heading"), ("row.a", "toggle")]
                .into_iter()
                .map(|(id, kind)| Item {
                    id: id.into(), kind: kind.into(), label: id.into(),
                    value: String::new(), enabled: true, checked: false,
                })
                .collect(),
        };
        for rtl in [false, true] {
            let mut scene = Scene {
                width: 400, height: 600, density: 1., dark: false, rtl, font_scale: 1.5,
                title_bounds: None, placements: Vec::new(),
            };
            crate::scenes::layout(&page, &mut scene);
            assert!(scene.placements.iter().map(|(index, _)| *index).eq(0..page.items.len()));
            let title = scene.title_bounds.unwrap();
            let back = scene.placements[0].1;
            assert!(if rtl { title.right <= back.left } else { back.right <= title.left });
        }
    }
}

#[cfg(test)]
mod library_toolbar_tests {
    use super::{Item, Page, Scene};
    use native_ui::IRect;

    #[test]
    fn catalog_toolbar_mirrors_fixed_cells_above_scaled_rows() {
        let page = Page {
            route: "library".into(), title: "Library".into(),
            items: ["nav:back", "nav:about", "nav:settings", "row.open"].map(|id| Item {
                id: id.into(), label: id.into(), value: String::new(), kind: "button".into(),
                enabled: true, checked: false,
            }).into(),
        };
        for rtl in [false, true] {
            for font_scale in [1., 2.] {
                let mut scene = Scene {
                    width: 400, height: 600, density: 1., dark: false, rtl, font_scale,
                    title_bounds: None, placements: Vec::new(),
                };
                crate::scenes::layout(&page, &mut scene);
                let (start, end) = if rtl { (340, 14) } else { (14, 340) };
                assert_eq!(scene.title_bounds, None);
                assert_eq!(scene.placements, vec![
                    (0, IRect::from_xywh(start, 6, 46, 46)),
                    (1, IRect::from_xywh(177, 6, 46, 46)),
                    (2, IRect::from_xywh(end, 6, 46, 46)),
                    (3, IRect::from_xywh(16, 66, 368, (56. * font_scale) as i32)),
                ]);
            }
        }
    }
}
