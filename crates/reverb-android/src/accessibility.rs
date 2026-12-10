//! One generation-bound Android provider over the last laid-out Rust scene.
//! Virtual accessibility focus, Rust keyboard focus, and pointer hover are independent.
use crate::{bridge::{self, Error, Result}, dispatch, input, platform::Platform, window::{self, Window}};
use jni::{JNIEnv, objects::{GlobalRef, JObject}, sys::{jboolean, jint, jobject, jvalue}};
use reverb_ui::{Input, Point, PointerPhase, Rect, Role, SemanticAction, SemanticNode, TextEditing};
use std::{collections::{BTreeMap, HashMap, HashSet}, ptr, sync::{Mutex, MutexGuard, OnceLock}};

const HOST: i32 = -1;
const VIEW: &str = "android/view/View";
const INFO: &str = "android/view/accessibility/AccessibilityNodeInfo";
const EVENT: &str = "android/view/accessibility/AccessibilityEvent";
const FOCUS: i32 = 1;
const CLEAR_FOCUS: i32 = 2;
const CLICK: i32 = 16;
const LONG_CLICK: i32 = 32;
const A11Y_FOCUS: i32 = 64;
const CLEAR_A11Y_FOCUS: i32 = 128;
const SCROLL_FORWARD: i32 = 4096;
const SCROLL_BACKWARD: i32 = 8192;
const COPY: i32 = 16384;
const PASTE: i32 = 32768;
const CUT: i32 = 65536;
const SET_SELECTION: i32 = 131072;
const SET_TEXT: i32 = 2097152;
const SET_PROGRESS: i32 = 16908349;
const IME_ENTER: i32 = 16908372;
const CLICKED: i32 = 1;
const LONG_CLICKED: i32 = 2;
const FOCUSED: i32 = 8;
const TEXT_CHANGED: i32 = 16;
const HOVER_ENTER: i32 = 128;
const HOVER_EXIT: i32 = 256;
const CONTENT_CHANGED: i32 = 2048;
const SCROLLED: i32 = 4096;
const SELECTION_CHANGED: i32 = 8192;
const A11Y_FOCUSED: i32 = 32768;
const A11Y_FOCUS_CLEARED: i32 = 65536;

#[derive(Default)]
struct Nodes {
    next: i32,
    // IDs are never reassigned in a provider generation, even after list virtualization.
    ids: HashMap<(u8, u64), i32>,
    scope: u8,
    entries: Vec<(i32, SemanticNode)>,
    a11y_focus: Option<i32>,
    virtual_hover: Option<i32>,
    ordinary_hover: Option<i32>,
    virtual_point: Option<Point>,
    ordinary_point: Option<Point>,
    editor: Option<(i32, u64, TextEditing)>,
    scroll: Vec<(i32, f32, f32)>,
    host_geometry: Option<([i32; 2], Rect)>,
    geometry_refresh: Option<i64>,
    blocked: bool,
    dirty: bool,
    provider: Option<GlobalRef>,
}

static NODES: OnceLock<Mutex<BTreeMap<i64, Nodes>>> = OnceLock::new();
fn nodes() -> MutexGuard<'static, BTreeMap<i64, Nodes>> {
    NODES.get_or_init(Mutex::default).lock().unwrap_or_else(|e| e.into_inner())
}

pub fn detach(token: i64) {
    // Drop the provider reference outside the registry lock.
    let owner = nodes().remove(&token);
    if let Some(job) = owner.as_ref().and_then(|s| s.geometry_refresh) { dispatch::cancel(job); }
    drop(owner);
}

pub fn scene_invalidated(token: i64) {
    if let Some(state) = nodes().get_mut(&token) { state.dirty = true; }
}

pub fn ordinary_hover_lost(env: &mut JNIEnv<'_>, window: &Window) -> Result<()> {
    let old = nodes().get_mut(&window.token).and_then(|s| {
        s.ordinary_point = None;
        s.ordinary_hover.take()
    });
    if old.is_some() {
        window.input(env, Input::Pointer { id: 0, phase: PointerPhase::HoverExit, point: Point::default() })?;
    }
    Ok(())
}

/// Call before withdrawing the host where possible, so clear/exit can reach its old parent.
pub fn host_changed(env: &mut JNIEnv<'_>, window: &Window, available: bool) -> Result<()> {
    let (focus, hover, refresh) = {
        let mut all = nodes();
        if window::get(window.token).is_none() { return Ok(()); }
        let state = all.entry(window.token).or_default();
        if available {
            if state.blocked {
                state.blocked = false;
                state.dirty = true;
            }
            return Ok(());
        }
        state.blocked = true;
        state.dirty = true;
        state.entries.clear();
        state.editor = None;
        state.scroll.clear();
        state.host_geometry = None;
        state.virtual_point = None;
        (state.a11y_focus.take(), state.virtual_hover.take(), state.geometry_refresh.take())
    };
    if let Some(job) = refresh { dispatch::cancel(job); }
    // Admission is already revoked. All terminal notifications are independent;
    // a failing Java parent must not strand the other focus/hover owners.
    let result = ordinary_hover_lost(env, window);
    report_event(env, result);
    if let Some(id) = hover {
        let result = event(env, window, id, HOVER_EXIT, None);
        report_event(env, result);
    }
    if let Some(id) = focus {
        let result = event(env, window, id, A11Y_FOCUS_CLEARED, None);
        report_event(env, result);
    }
    Ok(())
}

fn clipped_out(env: &mut JNIEnv<'_>, window: &Window) {
    let Some((focus, hover, refresh, was_visible)) = nodes().get_mut(&window.token).map(|s| {
        s.dirty = true;
        s.virtual_point = None;
        (s.a11y_focus.take(), s.virtual_hover.take(), s.geometry_refresh.take(), s.host_geometry.take().is_some())
    }) else { return; };
    // Clipping is reversible without an attach/visibility callback. Keep IDs and
    // lifecycle admission, but do not let old focus or hover revive on unclip.
    if let Some(job) = refresh { dispatch::cancel(job); }
    let result = ordinary_hover_lost(env, window);
    report_event(env, result);
    if let Some(id) = hover {
        let result = event(env, window, id, HOVER_EXIT, None);
        report_event(env, result);
    }
    if let Some(id) = focus {
        let result = event(env, window, id, A11Y_FOCUS_CLEARED, None);
        report_event(env, result);
    }
    if was_visible {
        let result = event(env, window, HOST, CONTENT_CHANGED, None);
        report_event(env, result);
    }
}

fn spoken_changed(old: &SemanticNode, new: &SemanticNode) -> bool {
    old.role != new.role || old.label != new.label || old.value != new.value ||
        old.enabled != new.enabled || old.selected != new.selected ||
        old.checked != new.checked || old.focused != new.focused || old.actions != new.actions
}

fn pointer_target(node: &SemanticNode) -> bool {
    node.enabled && (node.actions.contains(&SemanticAction::Activate) ||
        node.actions.contains(&SemanticAction::LongPress))
}

/// Publish only actual rendered semantics, outside the renderer/Java dispatch locks.
/// Bounds-only animation does not flood the accessibility cache invalidation stream.
pub fn scene_changed(env: &mut JNIEnv<'_>, window: &Window) -> Result<()> {
    let host_geometry = env.with_local_frame(8, |env| -> Result<Option<([i32; 2], Rect)>> {
        if window::from_view(env, window.view.as_obj())?.is_none() { return Ok(None); }
        let Some(clip) = visible_rect(env, window)? else { return Ok(None); };
        let location = env.new_int_array(2)?;
        env.call_method(window.view.as_obj(), "getLocationOnScreen", "([I)V", &[(&location).into()])?;
        let mut origin = [0; 2];
        env.get_int_array_region(&location, 0, &mut origin)?;
        Ok(Some((origin, clip)))
    })?;
    let Some((_, clip)) = host_geometry else { clipped_out(env, window); return Ok(()); };
    let (changed, geometry, focus, hover, pointer_lost, input_focus, editor_change, scroll_changes) = {
        let ui = window.ui.lock().unwrap_or_else(|e| e.into_inner());
        // JNI between painting and publication may have delivered a new owner.
        // Never clear invalidation or publish the old hit map over that owner.
        if !ui.semantics_current() { scene_invalidated(window.token); return Ok(()); }
        let source = ui.semantics();
        let scope = ui.screen() as u8;
        let editor = source.iter().filter(|n| n.role == Role::TextField).find_map(|n| {
            let request = ui.semantic_text_editor(n.id)?.id;
            Some((n.id, request, input::state(window, request)?))
        });
        let scroll: Vec<_> = source.iter().filter(|n| n.role == Role::List).filter_map(|n| {
            let (y, max) = ui.semantic_scroll(n.id)?;
            (y.is_finite() && max.is_finite() && max >= 0. && y >= 0. && y <= max).then_some((n.id, y, max))
        }).collect();
        let mut all = nodes();
        if window::get(window.token).is_none() { return Ok(()); }
        let state = all.entry(window.token).or_default();
        if state.blocked { return Ok(()); }
        let unchanged = scope == state.scope && source.len() == state.entries.len() &&
            source.iter().zip(&state.entries).all(|(a, (_, b))| a == b);
        let previous_editor = state.editor.as_ref().map(|(id, request, edit)| (*id, *request, edit));
        let same_editor = editor.as_ref().and_then(|(id, request, edit)| {
            state.ids.get(&(scope, *id)).copied().map(|id| (id, *request, edit))
        }) == previous_editor;
        let same_scroll = scroll.len() == state.scroll.len() && scroll.iter().zip(&state.scroll)
            .all(|((id, y, max), (old_id, old_y, old_max))| state.ids.get(&(scope, *id)) == Some(old_id) && y == old_y && max == old_max);
        let same_geometry = state.host_geometry == host_geometry;
        if unchanged && same_editor && same_scroll && same_geometry {
            state.dirty = false;
            return Ok(());
        }
        state.dirty = true;

        let mut seen = HashSet::with_capacity(source.len());
        let mut entries = Vec::with_capacity(source.len());
        for node in source {
            if !seen.insert(node.id) { continue; } // same first match as the UI action dispatcher
            let id = if let Some(&id) = state.ids.get(&(scope, node.id)) { id } else {
                let id = state.next.checked_add(1).filter(|id| *id != i32::MAX)
                    .ok_or_else(|| Error::Unavailable("accessibility node IDs exhausted".into()))?;
                state.ids.insert((scope, node.id), id);
                state.next = id;
                id
            };
            entries.push((id, node.clone()));
        }
        let focused = |entries: &[(i32, SemanticNode)]| entries.iter()
            .find(|(_, n)| n.focused && n.enabled).map(|(id, _)| *id);
        let changed = !same_scroll || state.entries.len() != entries.len() ||
            state.entries.iter().zip(&entries).any(|((a, old), (b, new))| a != b || spoken_changed(old, new));
        let geometry = !changed && (!same_geometry || state.entries.iter().zip(&entries).any(|((_, a), (_, b))| a.bounds != b.bounds));
        let new_input = focused(&entries).filter(|id| Some(*id) != focused(&state.entries));
        let absent = |id| !entries.iter().any(|(other, node)| *other == id && node.bounds.intersect(clip).is_some());
        let focus = state.a11y_focus.filter(|id| absent(*id));
        let hover = state.virtual_hover.filter(|id| !entries.iter().any(|(other, node)|
            *other == *id && state.virtual_point.is_some_and(|p| clip.contains(p) && node.bounds.contains(p))));
        if focus.is_some() { state.a11y_focus = None; }
        if hover.is_some() { state.virtual_hover = None; state.virtual_point = None; }
        let pointer_lost = state.ordinary_hover.is_some_and(|id| !entries.iter()
            .any(|(other, node)| *other == id && pointer_target(node) &&
                state.ordinary_point.is_some_and(|p| clip.contains(p) && node.bounds.contains(p))));
        state.scope = scope;
        state.entries = entries;
        // The first publication of an editor seeds a baseline, not a synthetic edit.
        let current_editor = editor.and_then(|(id, request, edit)| Some((*state.ids.get(&(scope, id))?, request, edit)));
        let before = std::mem::replace(&mut state.editor, current_editor);
        let editor_change = before.zip(state.editor.as_ref()).and_then(|((old_id, old_request, old), (id, request, new))| {
            (old_id == *id && old_request == *request && old != *new).then(|| (*id, old, new.clone()))
        });
        let scroll: Vec<_> = scroll.into_iter().filter_map(|(id, y, max)| Some((*state.ids.get(&(scope, id))?, y, max))).collect();
        // Seed new scroll owners without an artificial initial scroll event.
        let scroll_changes = scroll.iter().filter(|(id, y, _)| state.scroll.iter()
            .any(|(old_id, old_y, _)| id == old_id && y != old_y)).copied().collect::<Vec<_>>();
        state.scroll = scroll;
        state.host_geometry = host_geometry;
        state.dirty = false;
        (changed, geometry, focus, hover, pointer_lost, new_input, editor_change, scroll_changes)
    };
    if pointer_lost {
        let result = ordinary_hover_lost(env, window);
        report_event(env, result);
    }
    if let Some(id) = hover {
        let result = event(env, window, id, HOVER_EXIT, None);
        report_event(env, result);
    }
    if let Some(id) = focus {
        let result = event(env, window, id, A11Y_FOCUS_CLEARED, None);
        report_event(env, result);
    }
    if let Some((id, before, after)) = editor_change {
        let node = entry(window, id, false);
        if before.text != after.text {
            let result = detailed_event(env, window, id, TEXT_CHANGED, node.as_ref(), Some((&before, &after)), None);
            report_event(env, result);
        }
        if before.text != after.text || before.selection != after.selection {
            let result = detailed_event(env, window, id, SELECTION_CHANGED, node.as_ref(), Some((&before, &after)), None);
            report_event(env, result);
        }
    }
    for (id, y, max) in scroll_changes {
        let node = entry(window, id, false);
        let result = detailed_event(env, window, id, SCROLLED, node.as_ref(), None, Some((y, max)));
        report_event(env, result);
    }
    if changed {
        cancel_geometry(window.token);
        let result = event(env, window, HOST, CONTENT_CHANGED, None);
        report_event(env, result);
    } else if geometry {
        let result = geometry_changed(env, window);
        report_event(env, result);
    }
    if let Some(id) = input_focus {
        let result = (|| {
            if host_focused(env, window)? {
                if let Some(node) = entry(window, id, false) { event(env, window, id, FOCUSED, Some(&node))?; }
            }
            Ok(())
        })();
        report_event(env, result);
    }
    Ok(())
}

fn cancel_geometry(token: i64) {
    let job = nodes().get_mut(&token).and_then(|s| s.geometry_refresh.take());
    if let Some(job) = job { dispatch::cancel(job); }
}

fn geometry_changed(env: &mut JNIEnv<'_>, window: &Window) -> Result<()> {
    if nodes().get(&window.token).is_some_and(|s| s.geometry_refresh.is_some()) { return Ok(()); }
    let platform = Platform::get()?;
    let manager = platform.service(env, "accessibility")?;
    let manager = env.auto_local(manager);
    if !env.call_method(&*manager, "isEnabled", "()Z", &[])?.z()? { return Ok(()); }
    let token = window.token;
    let job = dispatch::post(&platform, env, 100, move |env| {
        let send = nodes().get_mut(&token).is_some_and(|s| s.geometry_refresh.take().is_some() && !s.blocked);
        if send {
            if let Some(window) = window::get(token) {
                if window::from_view(env, window.view.as_obj())?.is_some() {
                    event(env, &window, HOST, CONTENT_CHANGED, None)?;
                }
            }
        }
        Ok(())
    })?;
    if let Some(state) = nodes().get_mut(&token) { state.geometry_refresh = Some(job); }
    else { dispatch::cancel(job); }
    Ok(())
}

fn role_class(role: Role) -> &'static str {
    match role {
        Role::Button | Role::Tab => "android.widget.Button",
        Role::Toggle => "android.widget.Switch",
        Role::TextField => "android.widget.EditText",
        Role::Slider => "android.widget.SeekBar",
        Role::List => "android.widget.ListView",
        Role::Progress => "android.widget.ProgressBar",
        Role::Row => VIEW,
        _ => "android.widget.TextView",
    }
}
fn action_code(action: SemanticAction) -> i32 {
    match action {
        SemanticAction::Activate => CLICK,
        SemanticAction::LongPress => LONG_CLICK,
        SemanticAction::Focus => FOCUS,
        SemanticAction::ClearFocus => CLEAR_FOCUS,
        SemanticAction::ScrollForward | SemanticAction::Increment => SCROLL_FORWARD,
        SemanticAction::ScrollBackward | SemanticAction::Decrement => SCROLL_BACKWARD,
        SemanticAction::SetText => SET_TEXT,
        SemanticAction::SetProgress => SET_PROGRESS,
    }
}
fn editable_state(window: &Window, node: &SemanticNode) -> Option<(u64, TextEditing)> {
    if node.role != Role::TextField || !node.enabled { return None; }
    let request = {
        let ui = window.ui.lock().unwrap_or_else(|e| e.into_inner());
        if !ui.semantics_current() { return None; }
        ui.semantic_text_editor(node.id)?.id
    };
    input::state(window, request).map(|state| (request, state))
}

fn current_editor(window: &Window, id: i32, node: &SemanticNode) -> Option<(u64, TextEditing)> {
    let (request, edit) = editable_state(window, node)?;
    let published = nodes().get(&window.token).is_some_and(|s| !s.dirty && !s.blocked &&
        s.editor.as_ref().is_some_and(|(owner, shown_request, shown)| *owner == id && *shown_request == request && *shown == edit));
    (published && input::accessibility_ready(window, request)).then_some((request, edit))
}

fn event(env: &mut JNIEnv<'_>, window: &Window, id: i32, kind: i32, node: Option<&SemanticNode>) -> Result<()> {
    detailed_event(env, window, id, kind, node, None, None)
}
fn report_event(env: &mut JNIEnv<'_>, result: Result<()>) {
    if let Err(error) = result {
        let message = bridge::describe_failure(env, "virtual accessibility event", &error);
        bridge::log(env, 6, &message);
        crate::report_unexpected(&message);
    }
}
fn detailed_event(env: &mut JNIEnv<'_>, window: &Window, id: i32, kind: i32, node: Option<&SemanticNode>,
    editing: Option<(&TextEditing, &TextEditing)>, scroll: Option<(f32, f32)>) -> Result<()> {
    env.with_local_frame(24, |env| {
        let manager = Platform::get()?.service(env, "accessibility")?;
        if !env.call_method(manager, "isEnabled", "()Z", &[])?.z()? { return Ok(()); }
        let view = window.view.as_obj();
        let parent = env.call_method(view, "getParent", "()Landroid/view/ViewParent;", &[])?.l()?;
        if parent.is_null() { return Ok(()); }
        let event = env.call_static_method(EVENT, "obtain", "(I)Landroid/view/accessibility/AccessibilityEvent;", &[kind.into()])?.l()?;
        let package = env.new_string(&Platform::get()?.package)?;
        let class = env.new_string(node.map_or(VIEW, |n| role_class(n.role)))?;
        char_sequence(env, &event, "setPackageName", &package)?;
        char_sequence(env, &event, "setClassName", &class)?;
        env.call_method(&event, "setEnabled", "(Z)V", &[node.is_none_or(|n| n.enabled).into()])?;
        env.call_method(&event, "setSource", "(Landroid/view/View;I)V", &[view.into(), id.into()])?;
        if let Some(node) = node.filter(|n| !n.label.is_empty()) {
            let label = env.new_string(&node.label)?;
            char_sequence(env, &event, "setContentDescription", &label)?;
        }
        if kind == CONTENT_CHANGED {
            // CONTENT_CHANGE_TYPE_SUBTREE invalidates removed nodes and child order.
            env.call_method(&event, "setContentChangeTypes", "(I)V", &[1.into()])?;
        }
        if let Some((y, max)) = scroll {
            env.call_method(&event, "setScrollable", "(Z)V", &[true.into()])?;
            for (name, value) in [("setScrollX", 0), ("setMaxScrollX", 0),
                ("setScrollY", (y * window.density).round() as i32), ("setMaxScrollY", (max * window.density).round() as i32)] {
                env.call_method(&event, name, "(I)V", &[value.into()])?;
            }
        }
        if let Some((old, new)) = editing {
            let text = env.new_string(&new.text)?;
            let list = env.call_method(&event, "getText", "()Ljava/util/List;", &[])?.l()?;
            env.call_method(list, "add", "(Ljava/lang/Object;)Z", &[(&text).into()])?;
            let len = new.text.encode_utf16().count() as i32;
            if kind == SELECTION_CHANGED {
                for (name, value) in [("setItemCount", len), ("setFromIndex", new.selection.start as i32), ("setToIndex", new.selection.end as i32)] {
                    env.call_method(&event, name, "(I)V", &[value.into()])?;
                }
            } else {
                let old_text = env.new_string(&old.text)?;
                char_sequence(env, &event, "setBeforeText", &old_text)?;
                let prefix: usize = old.text.chars().zip(new.text.chars()).take_while(|(a, b)| a == b)
                    .map(|(c, _)| c.len_utf8()).sum();
                let tail: i32 = old.text[prefix..].chars().rev().zip(new.text[prefix..].chars().rev())
                    .take_while(|(a, b)| a == b).map(|(c, _)| c.len_utf16() as i32).sum();
                let head = old.text[..prefix].encode_utf16().count() as i32;
                for (name, value) in [("setFromIndex", head), ("setRemovedCount", old.text.encode_utf16().count() as i32 - head - tail),
                    ("setAddedCount", len - head - tail)] {
                    env.call_method(&event, name, "(I)V", &[value.into()])?;
                }
            }
        }
        env.call_method(parent, "requestSendAccessibilityEvent", "(Landroid/view/View;Landroid/view/accessibility/AccessibilityEvent;)Z",
            &[view.into(), (&event).into()])?;
        Ok(())
    })
}

fn char_sequence(env: &mut JNIEnv<'_>, object: &JObject<'_>, method: &str, value: &JObject<'_>) -> Result<()> {
    env.call_method(object, method, "(Ljava/lang/CharSequence;)V", &[value.into()])?;
    Ok(())
}
fn host_focused(env: &mut JNIEnv<'_>, window: &Window) -> Result<bool> {
    Ok(env.call_method(window.view.as_obj(), "isFocused", "()Z", &[])?.z()?)
}
fn visible_rect(env: &mut JNIEnv<'_>, window: &Window) -> Result<Option<Rect>> {
    env.with_local_frame(8, |env| {
        let view = window.view.as_obj();
        if !env.call_method(view, "isAttachedToWindow", "()Z", &[])?.z()? ||
            !env.call_method(view, "isShown", "()Z", &[])?.z()? ||
            env.call_method(view, "getWindowVisibility", "()I", &[])?.i()? != 0 { return Ok(None); }
        let r = env.new_object("android/graphics/Rect", "()V", &[])?;
        if !env.call_method(view, "getLocalVisibleRect", "(Landroid/graphics/Rect;)Z", &[(&r).into()])?.z()? {
            return Ok(None);
        }
        let mut get = |name: &str| -> Result<f32> { Ok(env.get_field(&r, name, "I")?.i()? as f32 / window.density) };
        Ok(Some(Rect { left: get("left")?, top: get("top")?, right: get("right")?, bottom: get("bottom")? }))
    })
}
fn rect<'a>(env: &mut JNIEnv<'a>, r: Rect, d: f32) -> Result<JObject<'a>> {
    Ok(env.new_object("android/graphics/Rect", "(IIII)V", &[
        ((r.left*d).floor() as i32).into(), ((r.top*d).floor() as i32).into(),
        ((r.right*d).ceil() as i32).into(), ((r.bottom*d).ceil() as i32).into(),
    ])?)
}
fn add_action(env: &mut JNIEnv<'_>, info: &JObject<'_>, action: i32) -> Result<()> {
    env.call_method(info, "addAction", "(I)V", &[action.into()])?;
    Ok(())
}
fn add_framework_action(env: &mut JNIEnv<'_>, info: &JObject<'_>, field: &str) -> Result<()> {
    const CLASS: &str = "android/view/accessibility/AccessibilityNodeInfo$AccessibilityAction";
    const TYPE: &str = "Landroid/view/accessibility/AccessibilityNodeInfo$AccessibilityAction;";
    let action = env.get_static_field(CLASS, field, TYPE)?.l()?;
    env.call_method(info, "addAction", "(Landroid/view/accessibility/AccessibilityNodeInfo$AccessibilityAction;)V", &[(&action).into()])?;
    Ok(())
}
fn endpoint_actions(env: &mut JNIEnv<'_>) -> Result<(i32, i32)> {
    let platform = Platform::get()?;
    Ok((platform.resource(env, "id", "accessibility_custom_action_0")?,
        platform.resource(env, "id", "accessibility_custom_action_1")?))
}
fn add_endpoint_actions(env: &mut JNIEnv<'_>, info: &JObject<'_>) -> Result<()> {
    let (earlier, later) = endpoint_actions(env)?;
    for (id, key) in [(earlier, "range_endpoint_earlier"), (later, "range_endpoint_later")] {
        env.with_local_frame(12, |env| -> Result<()> {
            let text = Platform::get()?.text(env, key)?;
            let label = env.new_string(text)?;
            let action = env.new_object("android/view/accessibility/AccessibilityNodeInfo$AccessibilityAction",
                "(ILjava/lang/CharSequence;)V", &[id.into(), (&label).into()])?;
            env.call_method(info, "addAction", "(Landroid/view/accessibility/AccessibilityNodeInfo$AccessibilityAction;)V", &[(&action).into()])?;
            Ok(())
        })?;
    }
    Ok(())
}
fn semantic_range(window: &Window, node: &SemanticNode) -> Option<reverb_ui::SemanticRange> {
    if !node.actions.contains(&SemanticAction::SetProgress) { return None; }
    window.ui.lock().unwrap_or_else(|e| e.into_inner()).semantic_range(node.id)
        .filter(|r| r.min.is_finite() && r.max.is_finite() && r.current.is_finite() &&
            r.min <= r.current && r.current <= r.max)
}
fn entry(window: &Window, id: i32, for_action: bool) -> Option<SemanticNode> {
    if for_action && !window.ui.lock().unwrap_or_else(|e| e.into_inner()).semantics_current() { return None; }
    let all = nodes();
    let state = all.get(&window.token)?;
    if state.blocked || for_action && state.dirty { return None; }
    state.entries.iter().find(|(key, _)| *key == id).map(|(_, n)| n.clone())
}
fn admitted(window: &Window, id: i32, node: &SemanticNode) -> bool {
    entry(window, id, true).is_some_and(|current| current == *node)
}

fn init_host(env: &mut JNIEnv<'_>, view: &JObject<'_>, node: &JObject<'_>, window: Option<&Window>) -> Result<()> {
    unsafe { bridge::super_void(env, view, VIEW, "onInitializeAccessibilityNodeInfo",
        "(Landroid/view/accessibility/AccessibilityNodeInfo;)V", &[jvalue { l: node.as_raw() }])?; }
    if let Some(window) = window {
        let Some(visible) = visible_rect(env, window)? else { return Ok(()); };
        let (children, focused) = nodes().get(&window.token).filter(|s| !s.blocked).map_or_else(
            || (Vec::new(), false), |s| {
                let visible = |n: &SemanticNode| n.bounds.intersect(visible).is_some();
                (s.entries.iter().filter(|(_, n)| visible(n)).map(|(id, _)| *id).collect(),
                    s.entries.iter().any(|(_, n)| n.focused && visible(n)))
            });
        if focused { env.call_method(node, "setFocused", "(Z)V", &[false.into()])?; }
        for id in children { env.call_method(node, "addChild", "(Landroid/view/View;I)V", &[view.into(), id.into()])?; }
    }
    Ok(())
}

fn host_info<'a>(env: &mut JNIEnv<'a>, window: &Window) -> Result<JObject<'a>> {
    env.with_local_frame_returning_local(16, |env| {
        let view = window.view.as_obj();
        let root = env.call_static_method(INFO, "obtain", "(Landroid/view/View;)Landroid/view/accessibility/AccessibilityNodeInfo;", &[view.into()])?.l()?;
        init_host(env, view, &root, Some(window))?;
        Ok(root)
    })
}

fn virtual_info<'a>(env: &mut JNIEnv<'a>, window: &Window, id: i32, node: &SemanticNode, clipped: Rect) -> Result<JObject<'a>> {
    env.with_local_frame_returning_local(40, |env| {
        let view = window.view.as_obj();
        let platform = Platform::get()?;
        let info = env.call_static_method(INFO, "obtain", "()Landroid/view/accessibility/AccessibilityNodeInfo;", &[])?.l()?;
        env.call_method(&info, "setSource", "(Landroid/view/View;I)V", &[view.into(), id.into()])?;
        env.call_method(&info, "setParent", "(Landroid/view/View;)V", &[view.into()])?;
        let package = env.new_string(&platform.package)?;
        let class = env.new_string(role_class(node.role))?;
        char_sequence(env, &info, "setPackageName", &package)?;
        char_sequence(env, &info, "setClassName", &class)?;

        let editor = editable_state(window, node);
        let label = env.new_string(&node.label)?;
        if node.role == Role::TextField {
            let text = editor.as_ref().map(|(_, e)| e.text.as_str()).or(node.value.as_deref()).unwrap_or("");
            let value = env.new_string(text)?;
            char_sequence(env, &info, "setText", &value)?;
            char_sequence(env, &info, "setHintText", &label)?;
            env.call_method(&info, "setShowingHintText", "(Z)V", &[text.is_empty().into()])?;
        } else {
            char_sequence(env, &info, match node.role {
                Role::Text | Role::Heading => "setText", _ => "setContentDescription",
            }, &label)?;
            if let Some(value) = &node.value {
                let value = env.new_string(value)?;
                if platform.sdk >= 30 {
                    char_sequence(env, &info, "setStateDescription", &value)?;
                } else {
                    let extras = env.call_method(&info, "getExtras", "()Landroid/os/Bundle;", &[])?.l()?;
                    let key = env.new_string("androidx.view.accessibility.AccessibilityNodeInfoCompat.STATE_DESCRIPTION_KEY")?;
                    env.call_method(extras, "putCharSequence", "(Ljava/lang/String;Ljava/lang/CharSequence;)V", &[(&key).into(), (&value).into()])?;
                }
            }
        }
        let focused = node.focused && host_focused(env, window)?;
        let a11y_focus = nodes().get(&window.token).and_then(|s| s.a11y_focus) == Some(id);
        for (method, value) in [
            ("setEnabled", node.enabled), ("setSelected", node.selected), ("setFocusable", node.actions.contains(&SemanticAction::Focus)),
            ("setFocused", focused), ("setAccessibilityFocused", a11y_focus), ("setVisibleToUser", true),
            ("setCheckable", node.checked.is_some()), ("setChecked", node.checked.unwrap_or(false)),
            ("setClickable", node.actions.contains(&SemanticAction::Activate)), ("setLongClickable", node.actions.contains(&SemanticAction::LongPress)),
            ("setHeading", node.role == Role::Heading), ("setEditable", node.role == Role::TextField && node.enabled),
            ("setScrollable", node.role == Role::List), ("setScreenReaderFocusable", node.role != Role::List),
        ] {
            env.call_method(&info, method, "(Z)V", &[value.into()])?;
        }

        let bounds = rect(env, clipped, window.density)?;
        env.call_method(&info, "setBoundsInParent", "(Landroid/graphics/Rect;)V", &[(&bounds).into()])?;
        let location = env.new_int_array(2)?;
        env.call_method(view, "getLocationOnScreen", "([I)V", &[(&location).into()])?;
        let mut offset = [0; 2];
        env.get_int_array_region(&location, 0, &mut offset)?;
        env.call_method(&bounds, "offset", "(II)V", &[offset[0].into(), offset[1].into()])?;
        env.call_method(&info, "setBoundsInScreen", "(Landroid/graphics/Rect;)V", &[(&bounds).into()])?;

        let mut actions = HashSet::new();
        let range = semantic_range(window, node);
        let endpoint = range.is_some() && window.ui.lock().unwrap_or_else(|e| e.into_inner()).semantic_endpoint(node.id);
        if let Some(range) = range {
            let info_range = env.call_static_method("android/view/accessibility/AccessibilityNodeInfo$RangeInfo", "obtain",
                "(IFFF)Landroid/view/accessibility/AccessibilityNodeInfo$RangeInfo;",
                &[1.into(), range.min.into(), range.max.into(), range.current.into()])?.l()?;
            env.call_method(&info, "setRangeInfo", "(Landroid/view/accessibility/AccessibilityNodeInfo$RangeInfo;)V",
                &[(&info_range).into()])?;
        }
        for action in &node.actions {
            let code = action_code(*action);
            if code == SET_PROGRESS {
                if range.is_some() { add_framework_action(env, &info, "ACTION_SET_PROGRESS")?; }
            } else if endpoint && ((code == SCROLL_FORWARD && range.is_some_and(|r| r.current >= r.max)) ||
                (code == SCROLL_BACKWARD && range.is_some_and(|r| r.current <= r.min))) {
                continue;
            } else if (code != FOCUS || !focused) && (code != CLEAR_FOCUS || focused) && actions.insert(code) {
                add_action(env, &info, code)?;
            }
        }
        if endpoint { add_endpoint_actions(env, &info)?; }
        if let Some((_, edit)) = editor {
            env.call_method(&info, "setTextSelection", "(II)V", &[
                (edit.selection.start as i32).into(), (edit.selection.end as i32).into(),
            ])?;
            add_action(env, &info, SET_SELECTION)?;
            if edit.selection.start != edit.selection.end {
                add_action(env, &info, COPY)?;
                add_action(env, &info, CUT)?;
            }
            let clipboard = Platform::get()?.service(env, "clipboard")?;
            if env.call_method(clipboard, "hasPrimaryClip", "()Z", &[])?.z()? { add_action(env, &info, PASTE)?; }
            if platform.sdk >= 30 { add_framework_action(env, &info, "ACTION_IME_ENTER")?; }
        }
        add_action(env, &info, if a11y_focus { CLEAR_A11Y_FOCUS } else { A11Y_FOCUS })?;
        Ok(info)
    })
}

fn bundle_int(env: &mut JNIEnv<'_>, args: &JObject<'_>, key: &str) -> Result<Option<i32>> {
    if args.is_null() { return Ok(None); }
    let key = env.new_string(key)?;
    let value = env.call_method(args, "getInt", "(Ljava/lang/String;I)I", &[(&key).into(), (-1).into()])?.i()?;
    Ok((value >= 0).then_some(value))
}
fn bundle_text(env: &mut JNIEnv<'_>, args: &JObject<'_>) -> Result<Option<String>> {
    if args.is_null() { return Ok(None); }
    let key = env.new_string("ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE")?;
    let value = env.call_method(args, "getCharSequence", "(Ljava/lang/String;)Ljava/lang/CharSequence;", &[(&key).into()])?.l()?;
    if value.is_null() { return Ok(None); }
    let value = env.call_method(value, "toString", "()Ljava/lang/String;", &[])?.l()?;
    Ok(Some(bridge::string(env, value)?))
}
fn bundle_progress(env: &mut JNIEnv<'_>, args: &JObject<'_>) -> Result<Option<f32>> {
    if args.is_null() { return Ok(None); }
    let key = env.get_static_field(INFO, "ACTION_ARGUMENT_PROGRESS_VALUE", "Ljava/lang/String;")?.l()?;
    let value = env.call_method(args, "getFloat", "(Ljava/lang/String;F)F", &[(&key).into(), f32::NAN.into()])?.f()?;
    Ok(value.is_finite().then_some(value))
}

fn perform(env: &mut JNIEnv<'_>, window: &Window, id: i32, action: i32, args: &JObject<'_>) -> Result<bool> {
    // Clear is allowed during a pending redraw, but never targets a different focus owner.
    if action == CLEAR_A11Y_FOCUS {
        let removed = {
            let mut all = nodes();
            all.get_mut(&window.token).filter(|s| s.a11y_focus == Some(id))
                .and_then(|s| s.a11y_focus.take()).is_some()
        };
        if removed {
            let result = event(env, window, id, A11Y_FOCUS_CLEARED, None);
            report_event(env, result);
        }
        return Ok(removed);
    }
    let Some(node) = entry(window, id, true) else { return Ok(false); };
    if visible_rect(env, window)?.and_then(|r| r.intersect(node.bounds)).is_none() { return Ok(false); }
    if action == A11Y_FOCUS {
        let manager = Platform::get()?.service(env, "accessibility")?;
        if !env.call_method(manager, "isEnabled", "()Z", &[])?.z()? { return Ok(false); }
        let old = {
            let mut all = nodes();
            let Some(s) = all.get_mut(&window.token).filter(|s| !s.blocked && !s.dirty && s.a11y_focus != Some(id))
                else { return Ok(false); };
            s.a11y_focus.replace(id)
        };
        if let Some(old) = old {
            let result = event(env, window, old, A11Y_FOCUS_CLEARED, None);
            report_event(env, result);
        }
        let result = event(env, window, id, A11Y_FOCUSED, Some(&node));
        report_event(env, result);
        return Ok(true);
    }
    if !node.enabled { return Ok(false); }
    if action == SET_PROGRESS {
        if semantic_range(window, &node).is_none() { return Ok(false); }
        let Some(value) = bundle_progress(env, args)? else { return Ok(false); };
        if !admitted(window, id, &node) { return Ok(false); }
        return window.input(env, Input::SetProgress { id: node.id, value });
    }
    let endpoint = window.ui.lock().unwrap_or_else(|e| e.into_inner()).semantic_endpoint(node.id);
    if endpoint {
        if let Some(range) = semantic_range(window, &node) {
            let (earlier, later) = endpoint_actions(env)?;
            let delta = match action {
                SCROLL_FORWARD if range.current < range.max && node.actions.contains(&SemanticAction::Increment) =>
                    Some((range.max - range.min) / 20.),
                SCROLL_BACKWARD if range.current > range.min && node.actions.contains(&SemanticAction::Decrement) =>
                    Some(-(range.max - range.min) / 20.),
                id if id == earlier => Some(-1.),
                id if id == later => Some(1.),
                _ => None,
            };
            if let Some(delta) = delta {
                if !admitted(window, id, &node) { return Ok(false); }
                return window.input(env, Input::SetProgress { id: node.id, value: (range.current + delta).clamp(range.min, range.max) });
            }
            if matches!(action, SCROLL_FORWARD | SCROLL_BACKWARD) { return Ok(false); }
        }
    }

    let edit = current_editor(window, id, &node);
    if matches!(action, SET_SELECTION | COPY | CUT | PASTE | IME_ENTER) {
        let Some((request, edit)) = edit else { return Ok(false); };
        return match action {
            SET_SELECTION => {
                let Some(start) = bundle_int(env, args, "ACTION_ARGUMENT_SELECTION_START_INT")? else { return Ok(false); };
                let Some(end) = bundle_int(env, args, "ACTION_ARGUMENT_SELECTION_END_INT")? else { return Ok(false); };
                if start.max(end) as usize > edit.text.encode_utf16().count() { return Ok(false); }
                input::selection(window, env, request, &edit, start, end)
            }
            COPY | CUT | PASTE => input::context_action(window, env, request, &edit, match action {
                CUT => 0x0102_0020, COPY => 0x0102_0021, _ => 0x0102_0022,
            }),
            _ if Platform::get()?.sdk >= 30 => input::editor_done(window, env, request, &edit),
            _ => Ok(false),
        };
    }
    let Some(semantic) = node.actions.iter().find(|a| action_code(**a) == action).copied() else { return Ok(false); };
    let text = if action == SET_TEXT {
        let Some(value) = bundle_text(env, args)? else { return Ok(false); };
        if let Some((request, edit)) = edit { return input::set_text(window, env, request, &edit, &value); }
        // An already active editor that could not be admitted may own an IME batch.
        // Do not bypass it through the inactive-field reducer path.
        if window.ui.lock().unwrap_or_else(|e| e.into_inner()).semantic_text_editor(node.id).is_some() { return Ok(false); }
        Some(value)
    } else { None };
    if action == FOCUS {
        if host_focused(env, window)? {
            if node.focused { return Ok(false); }
        } else {
            if !env.call_method(window.view.as_obj(), "requestFocus", "()Z", &[])?.z()? { return Ok(false); }
            if entry(window, id, true).is_none() { return Ok(false); }
        }
    } else if action == CLEAR_FOCUS && (!node.focused || !host_focused(env, window)?) { return Ok(false); }

    if !admitted(window, id, &node) { return Ok(false); }
    let consumed = window.input(env, Input::Semantic { id: node.id, action: semantic, text })?;
    let kind = match semantic {
        SemanticAction::Activate => Some(CLICKED), SemanticAction::LongPress => Some(LONG_CLICKED),
        _ => None,
    };
    if let Some(kind) = kind.filter(|_| consumed) {
        let result = event(env, window, id, kind, Some(&node));
        report_event(env, result);
    }
    Ok(consumed)
}

fn super_boolean(env: &mut JNIEnv<'_>, view: &JObject<'_>, method: &str, sig: &str, args: &[jvalue]) -> Result<bool> {
    let class = env.find_class(VIEW)?;
    let class = env.auto_local(class);
    let method = env.get_method_id(&*class, method, sig)?;
    let raw = env.get_raw();
    let call = unsafe { (**raw).CallNonvirtualBooleanMethodA }
        .ok_or_else(|| Error::Unavailable("JNI nonvirtual Boolean call unavailable".into()))?;
    let result = unsafe { call(raw, view.as_raw(), class.as_raw(), method.into_raw(), args.as_ptr()) };
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    Ok(result != 0)
}

fn host_action(env: &mut JNIEnv<'_>, view: &JObject<'_>, action: i32, args: &JObject<'_>) -> Result<bool> {
    super_boolean(env, view, "performAccessibilityAction", "(ILandroid/os/Bundle;)Z",
        &[jvalue { i: action }, jvalue { l: args.as_raw() }])
}

fn provider_window(env: &mut JNIEnv<'_>, provider: &JObject<'_>) -> Result<Option<std::sync::Arc<Window>>> {
    let token = env.get_field(provider, "token", "J")?.j()?;
    let Some(window) = window::get(token) else { return Ok(None); };
    let cached = nodes().get(&token).and_then(|s| s.provider.clone());
    let Some(cached) = cached else { return Ok(None); };
    if !env.is_same_object(cached.as_obj(), provider)? { return Ok(None); }
    // The window stays in the registry while terminal dispatch runs. Registry
    // membership alone must not admit a provider callback during that interval.
    window::from_view(env, window.view.as_obj())
}
fn local_provider(env: &mut JNIEnv<'_>, provider: &GlobalRef) -> Result<jobject> {
    let local = env.new_local_ref(provider.as_obj())?;
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if local.is_null() { return Err(Error::Unavailable("cannot return accessibility provider".into())); }
    Ok(local.into_raw())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_getAccessibilityNodeProvider(mut env: JNIEnv<'_>, view: JObject<'_>) -> jobject {
    crate::entry(&mut env, "accessibility provider", |env| {
        let Some(window) = window::from_view(env, &view)? else { return Ok(ptr::null_mut()); };
        let cached = nodes().get(&window.token).and_then(|s| s.provider.clone());
        if let Some(provider) = cached { return local_provider(env, &provider); }
        let class = Platform::get()?.class(env, "app.smallthingz.reverb.NativeAccessibilityProvider")?;
        let provider = env.new_object(class, "(J)V", &[window.token.into()])?;
        let retained = bridge::global(env, &provider)?;
        if window::from_view(env, &view)?.is_none() { return Ok(ptr::null_mut()); }
        let raced = {
            let mut all = nodes();
            let state = all.entry(window.token).or_default();
            if let Some(cached) = &state.provider { Some(cached.clone()) }
            else { state.provider = Some(retained); None }
        };
        if let Some(cached) = raced { return local_provider(env, &cached); }
        Ok(provider.into_raw())
    }).unwrap_or(ptr::null_mut())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeAccessibilityProvider_createAccessibilityNodeInfo(
    mut env: JNIEnv<'_>, provider: JObject<'_>, id: jint,
) -> jobject {
    crate::entry(&mut env, "accessibility node", |env| {
        let Some(window) = provider_window(env, &provider)? else { return Ok(ptr::null_mut()); };
        if id == HOST {
            return Ok(host_info(env, &window)?.into_raw());
        }
        let Some(node) = entry(&window, id, false) else { return Ok(ptr::null_mut()); };
        let Some(clipped) = visible_rect(env, &window)?.and_then(|r| r.intersect(node.bounds)) else { return Ok(ptr::null_mut()); };
        Ok(virtual_info(env, &window, id, &node, clipped)?.into_raw())
    }).unwrap_or(ptr::null_mut())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeAccessibilityProvider_performAction(
    mut env: JNIEnv<'_>, provider: JObject<'_>, id: jint, action: jint, args: JObject<'_>,
) -> jboolean {
    crate::entry(&mut env, "accessibility action", |env| {
        let Some(window) = provider_window(env, &provider)? else { return Ok(false); };
        if id == HOST { host_action(env, window.view.as_obj(), action, &args) }
        else { perform(env, &window, id, action, &args) }
    }).unwrap_or(false).into()
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeAccessibilityProvider_findFocus(
    mut env: JNIEnv<'_>, provider: JObject<'_>, kind: jint,
) -> jobject {
    crate::entry(&mut env, "accessibility focus", |env| {
        let Some(window) = provider_window(env, &provider)? else { return Ok(ptr::null_mut()); };
        if !matches!(kind, 1 | 2) || kind == 1 && !host_focused(env, &window)? { return Ok(ptr::null_mut()); }
        let focused = nodes().get(&window.token).filter(|s| !s.blocked).and_then(|s| s.entries.iter()
            .find(|(id, n)| if kind == 2 { Some(*id) == s.a11y_focus } else { n.focused && n.enabled })
            .cloned());
        let visible = visible_rect(env, &window)?;
        if let Some((id, node)) = focused {
            if let Some(clipped) = visible.and_then(|r| r.intersect(node.bounds)) {
                return Ok(virtual_info(env, &window, id, &node, clipped)?.into_raw());
            }
        }
        let host_focus = if kind == 1 { "isFocused" } else { "isAccessibilityFocused" };
        if visible.is_some() && env.call_method(window.view.as_obj(), host_focus, "()Z", &[])?.z()? {
            return Ok(host_info(env, &window)?.into_raw());
        }
        Ok(ptr::null_mut())
    }).unwrap_or(ptr::null_mut())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeAccessibilityProvider_findAccessibilityNodeInfosByText(
    mut env: JNIEnv<'_>, provider: JObject<'_>, text: JObject<'_>, root: jint,
) -> jobject {
    crate::entry(&mut env, "accessibility text search", |env| {
        let list = env.new_object("java/util/ArrayList", "()V", &[])?;
        let Some(window) = provider_window(env, &provider)? else { return Ok(list.into_raw()); };
        if text.is_null() { return Ok(list.into_raw()); }
        let needle = bridge::string(env, text)?.to_lowercase();
        let Some(visible) = visible_rect(env, &window)? else { return Ok(list.into_raw()); };
        let found: Vec<_> = nodes().get(&window.token).filter(|s| !s.blocked).into_iter()
            .flat_map(|s| &s.entries).filter_map(|(id, n)| {
                if (root != HOST && root != *id) || !(n.label.to_lowercase().contains(&needle) ||
                    n.value.as_ref().is_some_and(|v| v.to_lowercase().contains(&needle))) { return None; }
                Some((*id, n.clone(), n.bounds.intersect(visible)?))
            }).collect();
        for (id, n, clipped) in found {
            env.with_local_frame(8, |env| -> Result<()> {
                let info = virtual_info(env, &window, id, &n, clipped)?;
                env.call_method(&list, "add", "(Ljava/lang/Object;)Z", &[(&info).into()])?;
                Ok(())
            })?;
        }
        Ok(list.into_raw())
    }).unwrap_or(ptr::null_mut())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onInitializeAccessibilityNodeInfo(
    mut env: JNIEnv<'_>, view: JObject<'_>, info: JObject<'_>,
) {
    crate::entry(&mut env, "accessibility root", |env| {
        let window = window::from_view(env, &view)?;
        init_host(env, &view, &info, window.as_deref())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_performAccessibilityAction(
    mut env: JNIEnv<'_>, view: JObject<'_>, action: jint, args: JObject<'_>,
) -> jboolean {
    crate::entry(&mut env, "root accessibility action", |env| {
        if window::from_view(env, &view)?.is_none() { return Ok(false); }
        host_action(env, &view, action, &args)
    }).unwrap_or(false).into()
}

fn virtual_hover(env: &mut JNIEnv<'_>, window: &Window, point: Option<Point>) -> Result<bool> {
    let (old, next) = {
        let mut all = nodes();
        let Some(s) = all.get_mut(&window.token) else { return Ok(false); };
        s.virtual_point = point;
        let next = point.filter(|_| !s.blocked && !s.dirty).and_then(|point| {
            s.entries.iter().rev().find(|(_, n)| n.role != Role::List && n.bounds.contains(point))
                .or_else(|| s.entries.iter().rev().find(|(_, n)| n.bounds.contains(point)))
                .map(|(id, _)| *id)
        });
        (std::mem::replace(&mut s.virtual_hover, next), next)
    };
    if old != next {
        if let Some(id) = next {
            let node = entry(window, id, false);
            let result = event(env, window, id, HOVER_ENTER, node.as_ref());
            report_event(env, result);
        }
        if let Some(id) = old {
            let node = entry(window, id, false);
            let result = event(env, window, id, HOVER_EXIT, node.as_ref());
            report_event(env, result);
        }
    }
    Ok(old.is_some() || next.is_some())
}

fn hover(env: &mut JNIEnv<'_>, window: &Window, motion: &JObject<'_>) -> Result<bool> {
    let action = env.call_method(motion, "getActionMasked", "()I", &[])?.i()?;
    if !matches!(action, 7 | 9 | 10) { return Ok(false); }
    let manager = Platform::get()?.service(env, "accessibility")?;
    let explore = env.call_method(manager, "isTouchExplorationEnabled", "()Z", &[])?.z()?;
    let point = if action == 10 { None } else {
        let x = env.call_method(motion, "getX", "()F", &[])?.f()? / window.density;
        let y = env.call_method(motion, "getY", "()F", &[])?.f()? / window.density;
        let p = Point::new(x, y);
        visible_rect(env, window)?.filter(|r| r.contains(p)).map(|_| p)
    };
    if explore {
        ordinary_hover_lost(env, window)?;
        return virtual_hover(env, window, point);
    }
    let cleared = virtual_hover(env, window, None)?;
    let (old, next) = {
        let mut all = nodes();
        let Some(state) = all.get_mut(&window.token) else { return Ok(cleared); };
        state.ordinary_point = point;
        let next = point.filter(|_| !state.blocked && !state.dirty).and_then(|point| state.entries.iter().rev()
            .find(|(_, n)| pointer_target(n) && n.bounds.contains(point)).map(|(id, _)| *id));
        (std::mem::replace(&mut state.ordinary_hover, next), next)
    };
    let handled = if let Some(point) = point.filter(|_| next.is_some()) {
        window.input(env, Input::Pointer { id: 0, phase: PointerPhase::Hover, point })?
    } else if old.is_some() {
        window.input(env, Input::Pointer { id: 0, phase: PointerPhase::HoverExit, point: Point::default() })?;
        true
    } else { false };
    Ok(handled || cleared)
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_dispatchHoverEvent(
    mut env: JNIEnv<'_>, view: JObject<'_>, motion: JObject<'_>,
) -> jboolean {
    crate::entry(&mut env, "hover", |env| {
        let Some(window) = window::from_view(env, &view)? else { return Ok(false); };
        if hover(env, &window, &motion)? { return Ok(true); }
        super_boolean(env, &view, "dispatchHoverEvent", "(Landroid/view/MotionEvent;)Z", &[jvalue { l: motion.as_raw() }])
    }).unwrap_or(false).into()
}
