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

pub(crate) struct Item {
    pub id: String,
    pub label: String,
    pub value: String,
    pub kind: String,
    pub enabled: bool,
    pub checked: bool,
}

impl Item {
    fn recording(&self) -> bool {
        matches!(self.kind.as_str(), "library-recording" | "library-recording-selected")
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
    pub(crate) fn decode(bytes: &[u8]) -> Result<Self> {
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
        if !input.0.is_empty() { return Err(WindowError::Invalid("Trailing page data")); }
        Ok(Self { route, title, items })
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
    placements: Vec<(usize, IRect)>,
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
    use super::{Item, Page, Scene, Result, WindowError, IRect};
    use std::{cell::RefCell, collections::{HashMap, HashSet}, rc::Rc};

    use jni::{Env, JValue, JavaVM, jni_sig, jni_str, objects::{JClassLoader, JObject, JString}, refs::Global};
    use native_ui::{
        android::{AndroidAppWindow, AndroidEditableBridge, AndroidEditableField, bind_child_bounds},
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
        page: Page,
        tokens: Vec<u32>,
        next_token: u32,
    }

    impl Window {
        pub fn new(env: &mut Env<'_>, owner: &JObject<'_>, host: &JObject<'_>, backdrop: &JObject<'_>, fields: &JObject<'_>, loader: &JClassLoader<'_>) -> Result<Self> {
            let callbacks = Rc::new(Callbacks { owner: env.new_global_ref(owner)?, vm: env.get_java_vm()?, actions: RefCell::default() });
            let target = Rc::clone(&callbacks);
            let sink: ActionSink = Box::new(move |id| target.send(id, None));
            Ok(Self { host: AndroidAppWindow::new(env, host, loader, sink)?, backdrop: env.new_global_ref(backdrop)?, fields_host: env.new_global_ref(fields)?,
                bridge: AndroidEditableBridge::new(env, loader)?, callbacks, fields: HashMap::new(), page: Page::default(),
                tokens: Vec::new(), next_token: 1 })
        }

        pub fn bind(&mut self, page: Page) -> Result<()> {
            let mut old = HashMap::new();
            if page.route == self.page.route {
                for (item, &token) in self.page.items.iter().zip(&self.tokens) {
                    old.insert((&item.id, &item.kind), token);
                }
            }
            let mut tokens = Vec::with_capacity(page.items.len());
            let mut actions = HashMap::new();
            for item in &page.items {
                let token = if let Some(token) = old.remove(&(&item.id, &item.kind)) { token } else {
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

        pub fn present(&mut self, env: &mut Env<'_>, width: i32, height: i32, density: f32, dark: bool, rtl: bool, font_scale: f32) -> Result<Vec<i32>> {
            if width < 1 || height < 1 || !density.is_finite() || density <= 0. || !font_scale.is_finite() || font_scale <= 0. { return Err(WindowError::Invalid("Invalid window metrics")); }
            let mut scene = Scene { width, height, density, dark, rtl, font_scale, title_bounds: None, placements: Vec::new() };
            crate::scenes::layout(&self.page, &mut scene);
            // Decorative frames precede controls in native-ui's declared child order.
            // A heading opens a new group of rows. Home's stationary controls float on its page.
            let mut groups: Vec<IRect> = Vec::new();
            if !self.page.items.iter().any(|item| item.kind == "blob") {
                for &(index, bounds) in &scene.placements {
                    let item = &self.page.items[index];
                    if groups.is_empty() || item.kind == "heading" {
                        groups.push(bounds);
                    } else if let Some(group) = groups.last_mut() {
                        group.left = group.left.min(bounds.left);
                        group.top = group.top.min(bounds.top);
                        group.right = group.right.max(bounds.right);
                        group.bottom = group.bottom.max(bounds.bottom);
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
            let mut content_height = height.max(scene.title_bounds.map_or(0, |rect| rect.bottom));
            let captions: Vec<_> = self.page.items.iter().map(|item| {
                if item.value.is_empty() || matches!(item.kind.as_str(), "edit" | "blob" | "library-range") {
                    item.label.clone()
                } else { format!("{}\n{}", item.label, item.value) }
            }).collect();
            let choices: Vec<_> = self.page.items.iter().enumerate().map(|(index, item)| {
                RadioChoice { selected: item.checked, enabled: item.enabled, ..RadioChoice::new(&item.id, &captions[index], ActionId(self.tokens[index])) }
            }).collect();
            let mut editors = Vec::new();
            let mut geometry = vec![height];
            let mut ranges = Vec::new();
            for &(index, bounds) in &scene.placements {
                let item = self.page.items.get(index).ok_or(WindowError::Invalid("Invalid screen item index"))?;
                content_height = content_height.max(bounds.bottom);
                if matches!(self.page.route.as_str(), "settings" | "incidents" | "onboarding") {
                    geometry.extend([index as i32, bounds.left, bounds.top, bounds.right, bounds.bottom]);
                }
                let content = match item.kind.as_str() {
                    "library-range" => { ranges.push((index, bounds)); continue; }
                    "edit" => { editors.push((index, bounds)); continue; }
                    "blob" => {
                        geometry.extend([index as i32, bounds.left, bounds.top, bounds.right, bounds.bottom]);
                        continue;
                    }
                    "text" | "heading" => Content::Text { text: &captions[index] },
                    "choice" | "toggle" => Content::Radio { choice: &choices[index] },
                    _ => Content::Button { label: &captions[index], label_layout: ButtonLabelLayout::Wrap,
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
                    crate::appearance::style_control(env, &child, theme, if item.is_some_and(Item::recording) { "button" } else { kind }, checked, enabled, density, dialog)?;
                    if let Some(item) = item {
                        crate::toolbar_icons::apply(env, &child, &self.page.route, &item.id)?;
                    }
                    if let Some(row) = item.filter(|row| row.recording()) {
                        let key = env.new_string(&row.id)?;
                        env.call_method(self.callbacks.owner.as_obj(), jni_str!("bindRecordingRow"),
                            jni_sig!("(Landroid/widget/Button;Ljava/lang/String;Z)V"),
                            &[(&child).into(), JValue::Object(key.as_ref()), (kind == "library-recording-selected").into()])?;
                    }
                    if readout {
                        env.call_method(&child, jni_str!("setGravity"), jni_sig!("(I)V"), &[17.into()])?;
                    }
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
                crate::appearance::style_control(env, self.fields[&token].view(), theme, "edit", false, item.enabled, density, dialog)?;
            }
            let retired: Vec<_> = self.fields.keys().filter(|id| !live.contains(id)).copied().collect();
            for id in retired {
                self.fields[&id].unmount(env)?;
                self.fields.remove(&id);
            }
            geometry[0] = content_height;
            Ok(geometry)
        }

        pub fn close(&mut self, env: &mut Env<'_>) -> Result<()> {
            self.callbacks.actions.borrow_mut().clear();
            for field in self.fields.values() { field.unmount(env)?; }
            self.fields.clear();
            self.host.unmount(env)?;
            crate::appearance::release_background(env, self.backdrop.as_obj())?;
            Ok(())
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
            assert_eq!(item.value, "1:24");
        }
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
