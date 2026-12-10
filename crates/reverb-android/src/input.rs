//! Window-owned UTF-16 editor. A replacement InputConnection never inherits the
//! callback authority of its predecessor, even when the focused field is unchanged.
use crate::{bridge::{self, Error, Result}, dispatch, platform::Platform, window::{self, Window}};
use jni::{JNIEnv, objects::{JObject, JString}, sys::{jboolean, jint, jobject}};
use reverb_ui::{Input, Key, TextEdit, TextEditing, TextKind, TextRange};
use std::{collections::BTreeMap, ptr, sync::{Mutex, MutexGuard, OnceLock}};

#[derive(Clone, PartialEq, Eq)]
struct Buffer {
    text: Vec<u16>,
    selection: TextRange,
    composing: Option<TextRange>,
}
impl Buffer {
    fn new(text: &str, selection: TextRange, composing: Option<TextRange>) -> Self {
        let mut b = Self { text: text.encode_utf16().collect(), selection, composing };
        b.normalize();
        b
    }
    fn normalize(&mut self) {
        self.select(self.selection.start as i32, self.selection.end as i32);
        self.composing = self.composing.and_then(|r| self.region(r.start as i32, r.end as i32));
    }
    fn state(&self) -> TextEditing {
        TextEditing { text: String::from_utf16_lossy(&self.text), selection: self.selection, composing: self.composing }
    }
    fn left(&self) -> usize { self.selection.start.min(self.selection.end) as usize }
    fn right(&self) -> usize { self.selection.start.max(self.selection.end) as usize }
    fn select(&mut self, start: i32, end: i32) {
        let a = (start.max(0) as usize).min(self.text.len());
        let b = (end.max(0) as usize).min(self.text.len());
        self.selection = range(a, b);
    }
    fn region(&self, start: i32, end: i32) -> Option<TextRange> {
        let left = start.min(end).max(0) as usize;
        let right = start.max(end).max(0) as usize;
        if left == right { return None; }
        let a = left.min(self.text.len());
        let b = right.min(self.text.len());
        (a < b).then_some(range(a, b))
    }
    fn replace(&mut self, value: &[u16], cursor: i32, composing: bool) {
        let r = self.composing.unwrap_or(self.selection);
        let a = r.start.min(r.end) as usize;
        let b = r.start.max(r.end) as usize;
        let n = value.len();
        self.text.splice(a..b, value.iter().copied());
        self.composing = (composing && n != 0).then_some(range(a, a + n));
        let pos = if cursor > 0 { a as i64 + n as i64 + i64::from(cursor) - 1 }
            else { a as i64 + i64::from(cursor) };
        let at = pos.clamp(0, self.text.len() as i64) as usize;
        self.selection = range(at, at);
    }
    fn delete(&mut self, a: usize, b: usize) {
        if a == b { return; }
        self.text.drain(a..b);
        let translate = |p: u32| p - p.saturating_sub(a as u32).min((b - a) as u32);
        self.selection = TextRange { start: translate(self.selection.start), end: translate(self.selection.end) };
        self.composing = self.composing.map(|r| TextRange { start: translate(r.start), end: translate(r.end) })
            .filter(|r| r.start < r.end);
    }
    fn delete_surrounding(&mut self, before: usize, after: usize, points: bool) -> bool {
        let (left, right) = (self.left(), self.right());
        let (mut a, mut b) = (left, right);
        if points {
            for _ in 0..before {
                if a == 0 { break; }
                a -= 1;
                if low(self.text[a]) {
                    if a == 0 || !high(self.text[a - 1]) { return false; }
                    a -= 1;
                } else if high(self.text[a]) { return false; }
            }
            for _ in 0..after {
                if b == self.text.len() { break; }
                let first = self.text[b];
                b += 1;
                if high(first) {
                    if b == self.text.len() || !low(self.text[b]) { return false; }
                    b += 1;
                } else if low(first) { return false; }
            }
        } else {
            a = a.saturating_sub(before);
            b = b.saturating_add(after).min(self.text.len());
        }
        self.delete(right, b);
        self.delete(a, left);
        true
    }
}

fn range(start: usize, end: usize) -> TextRange { TextRange { start: start as u32, end: end as u32 } }
fn high(unit: u16) -> bool { (0xd800..=0xdbff).contains(&unit) }
fn low(unit: u16) -> bool { (0xdc00..=0xdfff).contains(&unit) }
fn floor_boundary(text: &[u16], at: usize) -> usize {
    let at = at.min(text.len());
    at - (at > 0 && at < text.len() && high(text[at - 1]) && low(text[at])) as usize
}
fn ceil_boundary(text: &[u16], at: usize) -> usize {
    let at = at.min(text.len());
    at + (floor_boundary(text, at) != at) as usize
}

#[derive(Clone, Copy)]
struct Target {
    window: i64, request: u64, owner: u64, connection: Option<i64>,
    committed_only: bool, expected_revision: Option<u64>,
}
impl Target {
    fn host(window: &Window, request: u64) -> Self {
        let owner = inputs().editors.get(&window.token).filter(|e| e.request == request).map_or(0, |e| e.owner);
        Self { window: window.token, request, owner, connection: None, committed_only: false, expected_revision: None }
    }
    fn matches(self, editor: &Editor) -> bool {
        self.owner == editor.owner && self.request == editor.request
            && self.connection.is_none_or(|id| editor.connection == Some(id))
    }
    fn admits(self, editor: &Editor) -> bool {
        self.matches(editor) && !editor.ending
            && self.expected_revision.is_none_or(|revision| revision == editor.revision)
            && (!self.committed_only || editor.batch == 0 && editor.draft.is_none() && !editor.publishing)
    }
    fn accessibility(window: &Window, request: u64) -> Self {
        Self { committed_only: true, ..Self::host(window, request) }
    }
}
struct Editor {
    request: u64,
    owner: u64,
    kind: TextKind,
    current: Buffer,
    draft: Option<Buffer>,
    notify_composition: bool,
    revision: u64,
    handshake: u64,
    show: u64,
    ending: bool,
    publishing: bool,
    connection: Option<i64>,
    batch: u32,
    monitor: Option<i32>,
    accent: Option<i32>,
}
impl Editor {
    fn latest(&self) -> &Buffer { self.draft.as_ref().unwrap_or(&self.current) }
}
#[derive(Default)]
struct Registry {
    next: i64,
    next_owner: u64,
    editors: BTreeMap<i64, Editor>,
    connections: BTreeMap<i64, Target>,
}
impl Registry {
    fn retire_connection(&mut self, target: Target) {
        if let Some(e) = self.editors.get_mut(&target.window).filter(|e| target.matches(e)) {
            if let Some(id) = e.connection.take() {
                self.connections.remove(&id);
            }
            e.batch = 0;
            e.monitor = None;
        }
    }
}
static INPUTS: OnceLock<Mutex<Registry>> = OnceLock::new();
fn inputs() -> MutexGuard<'static, Registry> {
    INPUTS.get_or_init(|| Mutex::new(Registry::default())).lock().unwrap_or_else(|e| e.into_inner())
}
fn connection(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<Option<Target>> {
    let token = env.get_field(object, "token", "J")?.j()?;
    Ok(inputs().connections.get(&token).copied())
}
fn editor<R>(target: Target, read: impl FnOnce(&Editor) -> R) -> Option<R> {
    inputs().editors.get(&target.window).filter(|e| target.admits(e)).map(read)
}
fn active(window: &Window) -> Option<Target> {
    let request = inputs().editors.get(&window.token)?.request;
    let target = Target::host(window, request);
    (target.owner != 0).then_some(target)
}
fn attached(window: &Window, env: &mut JNIEnv<'_>) -> Result<bool> {
    let view = window.view.as_obj();
    for method in ["isAttachedToWindow", "isShown", "isFocused"] {
        if !env.call_method(view, method, "()Z", &[])?.z()? { return Ok(false); }
    }
    Ok(true)
}
fn hide(window: &Window, env: &mut JNIEnv<'_>, still_hiding: impl FnOnce() -> bool) -> Result<()> {
    let token = env.call_method(window.view.as_obj(), "getWindowToken", "()Landroid/os/IBinder;", &[])?.l()?;
    if !token.is_null() {
        let manager = Platform::get()?.service(env, "input_method")?;
        if still_hiding() {
            env.call_method(manager, "hideSoftInputFromWindow", "(Landroid/os/IBinder;I)Z", &[(&token).into(), 0.into()])?;
        }
    }
    Ok(())
}
fn scene_editor(window: &Window, request: u64) -> Result<Option<TextEdit>> {
    let ui = window.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?;
    Ok(ui.text_editor().filter(|edit| edit.id == request).cloned())
}

pub fn begin(window: &Window, env: &mut JNIEnv<'_>, edit: TextEdit) -> Result<()> {
    let mut target = Target::host(window, edit.id);
    let restart = editor(target, |e| e.kind).is_none_or(|kind| kind != edit.kind);
    if restart {
        flush(window, env)?;
        let Some(edit) = scene_editor(window, edit.id)? else { return Ok(()); };
        let mut r = inputs();
        // A nested action may already have established this exact field while
        // the previous owner's flush delivered effects. Never replace its owner.
        if r.editors.get(&window.token).is_some_and(|e| e.request == edit.id
            && e.kind == edit.kind && !e.ending && e.owner != target.owner) {
            return Ok(());
        }
        if let Some(id) = r.editors.get(&window.token).and_then(|e| e.connection) {
            r.connections.remove(&id);
        }
        r.next_owner = r.next_owner.checked_add(1).ok_or_else(|| Error::Unavailable("editor generations exhausted".into()))?;
        target.owner = r.next_owner;
        r.editors.insert(window.token, Editor {
            request: edit.id, owner: target.owner, kind: edit.kind, current: Buffer::new(&edit.text, edit.selection, edit.composing),
            draft: None, notify_composition: false, revision: 0, handshake: 0, show: 0, ending: false, publishing: false,
            connection: None, batch: 0, monitor: None, accent: None,
        });
    }
    let show = {
        let mut r = inputs();
        let Some(e) = r.editors.get_mut(&window.token).filter(|e| target.admits(e)) else { return Ok(()); };
        e.show = e.show.wrapping_add(1);
        e.show
    };
    let platform = Platform::get()?;
    env.call_method(window.view.as_obj(), "requestFocus", "()Z", &[])?;
    if restart {
        let manager = platform.service(env, "input_method")?;
        if editor(target, |_| ()).is_none() { return Ok(()); }
        env.call_method(manager, "restartInput", "(Landroid/view/View;)V", &[window.view.as_obj().into()])?;
    }
    dispatch::post(&platform, env, 0, move |env| {
        let Some(w) = window::get(target.window) else { return Ok(()); };
        if !w.accepts_input() || !attached(&w, env)? || !env.call_method(w.view.as_obj(), "hasWindowFocus", "()Z", &[])?.z()?
            || scene_editor(&w, target.request)?.is_none() { return Ok(()); }
        let manager = Platform::get()?.service(env, "input_method")?;
        if !w.accepts_input() || editor(target, |e| e.show) != Some(show) { return Ok(()); }
        env.call_method(manager, "showSoftInput", "(Landroid/view/View;I)Z", &[w.view.as_obj().into(), 1.into()])?;
        Ok(())
    })?;
    Ok(())
}

pub fn end(window: &Window, env: &mut JNIEnv<'_>, request: u64) -> Result<()> {
    let target = Target::host(window, request);
    {
        let mut r = inputs();
        let Some(e) = r.editors.get_mut(&window.token).filter(|e| target.admits(e)) else { return Ok(()); };
        e.ending = true;
        r.retire_connection(target);
    }
    let flushed = publish(env, target, true);
    {
        let mut r = inputs();
        if !r.editors.get(&window.token).is_some_and(|e| target.matches(e)) { return flushed.map(|_| ()); }
        r.editors.remove(&window.token);
    }
    let flushed = flushed.map_err(|error| Error::Unavailable(bridge::describe_failure(env, "flush ending editor", &error)));
    let hidden = hide(window, env, || active(window).is_none())
        .map_err(|error| Error::Unavailable(bridge::describe_failure(env, "hide ending editor", &error)));
    match (flushed, hidden) {
        (Err(primary), Err(secondary)) => Err(Error::Unavailable(format!("{primary}; additionally: {secondary}"))),
        (Err(error), _) | (_, Err(error)) => Err(error),
        _ => Ok(()),
    }
}

/// Revoke without calling Java. The window must flush before invalidating scene focus/state.
pub fn detach(window: i64) {
    let mut r = inputs();
    if let Some(id) = r.editors.remove(&window).and_then(|e| e.connection) {
        r.connections.remove(&id);
    }
}

/// Publish admitted edits before saving scene state or withdrawing host/editor authority.
pub fn flush(window: &Window, env: &mut JNIEnv<'_>) -> Result<()> {
    if let Some(target) = active(window) {
        if editor(target, |e| e.draft.is_some()) == Some(true) && !publish(env, target, true)?
            && editor(target, |e| e.draft.is_some()) == Some(true) {
            return Err(Error::Unavailable("scene withdrew editor before admitted text receipt".into()));
        }
    }
    Ok(())
}

pub fn state(window: &Window, request: u64) -> Option<TextEditing> {
    editor(Target::host(window, request), |e| e.current.state())
}
pub fn accessibility_ready(window: &Window, request: u64) -> bool {
    window.accepts_input() && window::get(window.token).is_some_and(|w| ptr::eq(w.as_ref(), window))
        && scene_editor(window, request).is_ok_and(|edit| edit.is_some())
        && editor(Target::accessibility(window, request), |_| ()).is_some()
}
fn accessibility_target(window: &Window, request: u64, expected: &TextEditing) -> Option<Target> {
    if !accessibility_ready(window, request) { return None; }
    let mut target = Target::accessibility(window, request);
    let r = inputs();
    let e = r.editors.get(&window.token).filter(|e| target.admits(e) && e.current.state() == *expected)?;
    target.expected_revision = Some(e.revision);
    Some(target)
}
pub fn selection(window: &Window, env: &mut JNIEnv<'_>, request: u64, expected: &TextEditing, start: i32, end: i32) -> Result<bool> {
    let Some(target) = accessibility_target(window, request, expected) else { return Ok(false); };
    mutate(env, target, |b| b.select(start, end))
}
pub fn set_text(window: &Window, env: &mut JNIEnv<'_>, request: u64, expected: &TextEditing, value: &str) -> Result<bool> {
    let Some(target) = accessibility_target(window, request, expected) else { return Ok(false); };
    let value: Vec<u16> = value.encode_utf16().collect();
    mutate(env, target, |b| {
        b.composing = None;
        b.selection = range(0, b.text.len());
        b.replace(&value, 1, false);
    })
}
pub fn context_action(window: &Window, env: &mut JNIEnv<'_>, request: u64, expected: &TextEditing, action: i32) -> Result<bool> {
    let Some(target) = accessibility_target(window, request, expected) else { return Ok(false); };
    clipboard(env, target, action)
}
pub fn editor_done(window: &Window, env: &mut JNIEnv<'_>, request: u64, expected: &TextEditing) -> Result<bool> {
    let Some(target) = accessibility_target(window, request, expected) else { return Ok(false); };
    editor_action(env, target, 6)
}
fn mutate(env: &mut JNIEnv<'_>, target: Target, change: impl FnOnce(&mut Buffer)) -> Result<bool> {
    mutate_if(env, target, |b, _| { change(b); true })
}
fn mutate_if(env: &mut JNIEnv<'_>, target: Target, change: impl FnOnce(&mut Buffer, u64) -> bool) -> Result<bool> {
    mutate_with_notice(env, target, true, change)
}
fn mutate_with_notice(env: &mut JNIEnv<'_>, target: Target, notify_composition: bool,
    change: impl FnOnce(&mut Buffer, u64) -> bool) -> Result<bool> {
    {
        let mut r = inputs();
        let Some(e) = r.editors.get_mut(&target.window).filter(|e| target.admits(e) && !e.publishing) else { return Ok(false); };
        let dirty = e.draft.is_some();
        if !change(e.draft.get_or_insert_with(|| e.current.clone()), e.revision) {
            if !dirty { e.draft = None; }
            return Ok(false);
        }
        e.notify_composition |= notify_composition;
    }
    publish(env, Target { committed_only: false, ..target }, false)
}

fn publish(env: &mut JNIEnv<'_>, target: Target, force: bool) -> Result<bool> {
    let Some(w) = window::get(target.window) else { return Ok(false); };
    // Accepted edits belong to the immutable editor owner, not its revocable transport.
    let owner = Target { connection: None, committed_only: false, expected_revision: None, ..target };
    // JNI precedes the receipt critical section. No JNI/callback can run between
    // the pure reducer's receipt and installing its canonical state in the registry.
    let now = Platform::uptime(env)?;
    if !window::get(owner.window).is_some_and(|current| std::sync::Arc::ptr_eq(&current, &w)) { return Ok(false); }
    let mut ui = w.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?;
    let (proposed, notify_composition, handshake) = {
        let mut r = inputs(); // Established lock order: UI -> editor registry.
        let Some(e) = r.editors.get_mut(&owner.window).filter(|e| owner.matches(e)) else { return Ok(false); };
        if e.publishing { return Err(Error::Unavailable("nested editor receipt without callback boundary".into())); }
        if e.batch != 0 && !force { return Ok(true); }
        let Some(b) = e.draft.as_ref() else { return Ok(true); };
        if *b == e.current { e.draft = None; e.notify_composition = false; return Ok(true); }
        if ui.text_editor().is_none_or(|edit| edit.id != owner.request) {
            return if force {
                Err(Error::Unavailable("scene withdrew editor before admitted text receipt".into()))
            } else { Ok(false) };
        }
        e.publishing = true;
        (b.clone(), e.notify_composition, e.handshake)
    };
    let result = ui.input(Input::TextEditing { id: owner.request, state: proposed.state() }, now);
    let consumed = result.consumed;
    let canonical = ui.text_editor().filter(|edit| edit.id == owner.request).cloned();
    drop(ui);
    let notice = {
        let mut r = inputs();
        let Some(e) = r.editors.get_mut(&owner.window).filter(|e| owner.matches(e) && e.handshake == handshake) else {
            // Main-looper dispatch has no callbacks in this gap; this is only a
            // concurrent terminal revocation, never permission to touch its successor.
            drop(r);
            notify(env, "deliver retired editor receipt", |env| w.deliver(env, result));
            return Ok(consumed);
        };
        e.publishing = false;
        if consumed { e.draft = None; e.notify_composition = false; }
        let next = if let Some(edit) = canonical {
            let mut next = if consumed && proposed.state().text == edit.text { proposed }
                else if e.current.state().text == edit.text { e.current.clone() }
                else { Buffer::new(&edit.text, edit.selection, edit.composing) };
            // The String scene is a projection only. Accepted lone Java surrogates
            // stay raw in this owner through selection changes and IC replacement.
            next.selection = edit.selection;
            next.composing = edit.composing;
            next.normalize();
            if !consumed {
                // An explicit live-owner rejection restores the authoritative value;
                // only pre-submit errors retain the unreceived draft for a retry.
                e.draft = None;
                e.notify_composition = false;
            }
            next
        } else if consumed { proposed } else {
            e.current.clone()
        };
        let selection_changed = e.current.text != next.text || e.current.selection != next.selection;
        let update_selection = selection_changed || notify_composition && e.current.composing != next.composing;
        e.current = next;
        e.revision = e.revision.wrapping_add(1);
        e.connection.map(|id| (id, e.revision, update_selection,
            e.monitor.filter(|_| selection_changed), e.current.clone()))
    };
    // Canonical current is visible before effects or accessibility callbacks. Those
    // callbacks can now admit a new edit against B', never against unreceived B.
    notify(env, "deliver editor receipt", |env| w.deliver(env, result));
    if let Some((id, revision, selection_changed, monitor, buffer)) = notice {
        let connection = Target { connection: Some(id), ..owner };
        if selection_changed {
            notify(env, "update IME selection", |env| {
                let manager = Platform::get()?.service(env, "input_method")?;
                if editor(connection, |e| e.revision) != Some(revision) { return Ok(()); }
                env.call_method(manager, "updateSelection", "(Landroid/view/View;IIII)V", &[
                    w.view.as_obj().into(), (buffer.selection.start as i32).into(), (buffer.selection.end as i32).into(),
                    buffer.composing.map_or(-1, |c| c.start as i32).into(), buffer.composing.map_or(-1, |c| c.end as i32).into(),
                ])?;
                Ok(())
            });
        }
        if let Some(token) = monitor {
            notify(env, "update IME extracted text", |env| {
                let manager = Platform::get()?.service(env, "input_method")?;
                let value = extracted(env, &buffer)?;
                if editor(connection, |e| (e.revision, e.monitor)) != Some((revision, Some(token))) { return Ok(()); }
                env.call_method(manager, "updateExtractedText", "(Landroid/view/View;ILandroid/view/inputmethod/ExtractedText;)V",
                    &[w.view.as_obj().into(), token.into(), (&value).into()])?;
                Ok(())
            });
        }
    }
    Ok(consumed)
}

fn notify(env: &mut JNIEnv<'_>, operation: &str, run: impl FnOnce(&mut JNIEnv<'_>) -> Result<()>) {
    if let Err(error) = run(env) {
        let message = bridge::describe_failure(env, operation, &error);
        bridge::log(env, 6, &message);
        crate::report_unexpected(&message);
    }
}

fn java_string<'a>(env: &mut JNIEnv<'a>, text: &[u16]) -> Result<JString<'a>> {
    // Java cursor queries count UTF-16 code units; even a one-unit query may
    // legally return half a surrogate pair. Do not go through lossy UTF-8.
    let length = i32::try_from(text.len()).map_err(|_| Error::Invalid("IME text too long".into()))?;
    let jni = env.get_raw();
    let new_string = unsafe { (**jni).NewString }.ok_or_else(|| Error::Unavailable("JNI NewString unavailable".into()))?;
    let value = unsafe { new_string(jni, text.as_ptr(), length) };
    if value.is_null() { return Err(Error::Unavailable("allocating Java IME text failed".into())); }
    Ok(unsafe { JString::from_raw(value) })
}
fn read_sequence(env: &mut JNIEnv<'_>, sequence: JObject<'_>) -> Result<Vec<u16>> {
    if sequence.is_null() { return Ok(Vec::new()); }
    let value = env.call_method(sequence, "toString", "()Ljava/lang/String;", &[])?.l()?;
    read_java_string(env, value)
}
fn read_java_string(env: &mut JNIEnv<'_>, value: JObject<'_>) -> Result<Vec<u16>> {
    let value = env.auto_local(JString::from(value));
    if value.is_null() { return Ok(Vec::new()); }
    let jni = env.get_raw();
    let length = unsafe { (**jni).GetStringLength }
        .ok_or_else(|| Error::Unavailable("JNI GetStringLength unavailable".into()))?;
    let region = unsafe { (**jni).GetStringRegion }
        .ok_or_else(|| Error::Unavailable("JNI GetStringRegion unavailable".into()))?;
    let len = unsafe { length(jni, value.as_raw()) };
    let mut text = vec![0; len as usize];
    if len != 0 { unsafe { region(jni, value.as_raw(), 0, len, text.as_mut_ptr()); } }
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    Ok(text)
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onCheckIsTextEditor(
    mut env: JNIEnv<'_>, view: JObject<'_>,
) -> jboolean {
    crate::entry(&mut env, "text editor", |env| {
        Ok(window::from_view(env, &view)?.is_some_and(|w| active(&w).is_some()))
    }).unwrap_or(false).into()
}
fn initial_text(env: &mut JNIEnv<'_>, info: &JObject<'_>, b: &Buffer, sdk: i32) -> Result<()> {
    let text = java_string(env, &b.text)?;
    if sdk >= 30 {
        env.call_method(info, "setInitialSurroundingText", "(Ljava/lang/CharSequence;)V", &[(&text).into()])?;
    } else {
        // EditorInfoCompat's pre-R Bundle protocol. Cap context before putting it in IPC.
        let left = b.left();
        let right = b.right();
        let omit_selection = right - left > 1024;
        let selected = if omit_selection { 0 } else { right - left };
        let budget = 2048 - selected;
        let after = (b.text.len() - right).min(budget - left.min(budget * 4 / 5));
        let from = ceil_boundary(&b.text, left.saturating_sub(budget - after));
        let to = floor_boundary(&b.text, right + after);
        let (value, head, tail) = if b.text.len() <= 2048 {
            (text, left, right)
        } else if omit_selection {
            let mut trimmed = b.text[from..left].to_vec();
            trimmed.extend_from_slice(&b.text[right..to]);
            (java_string(env, &trimmed)?, left - from, left - from)
        } else {
            (java_string(env, &b.text[from..to])?, left - from, right - from)
        };
        let extras = env.get_field(info, "extras", "Landroid/os/Bundle;")?.l()?;
        let extras = if extras.is_null() { env.new_object("android/os/Bundle", "()V", &[])? } else { extras };
        let prefix = "androidx.core.view.inputmethod.EditorInfoCompat.";
        let key = env.new_string(format!("{prefix}CONTENT_SURROUNDING_TEXT"))?;
        env.call_method(&extras, "putCharSequence", "(Ljava/lang/String;Ljava/lang/CharSequence;)V",
            &[(&key).into(), (&value).into()])?;
        for (field, offset) in [("CONTENT_SELECTION_HEAD", head), ("CONTENT_SELECTION_END", tail)] {
            let key = env.new_string(format!("{prefix}{field}"))?;
            env.call_method(&extras, "putInt", "(Ljava/lang/String;I)V", &[(&key).into(), (offset as i32).into()])?;
        }
        env.set_field(info, "extras", "Landroid/os/Bundle;", (&extras).into())?;
    }
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onCreateInputConnection(
    mut env: JNIEnv<'_>, view: JObject<'_>, info: JObject<'_>,
) -> jobject {
    crate::entry(&mut env, "input connection", |env| {
        let Some(w) = window::from_view(env, &view)? else { return Ok(ptr::null_mut()); };
        let Some(target) = active(&w) else { return Ok(ptr::null_mut()); };
        // ViewRoot may ask before delivering focus gain. Attachment, shown and view focus
        // are required here, but Activity focus is only required for explicitly showing IME.
        let ticket = {
            let mut r = inputs();
            let Some(e) = r.editors.get_mut(&target.window).filter(|e| target.admits(e)) else { return Ok(ptr::null_mut()); };
            e.handshake = e.handshake.checked_add(1).ok_or_else(|| Error::Unavailable("IME handshake exhausted".into()))?;
            let ticket = e.handshake;
            r.retire_connection(target);
            ticket
        };
        publish(env, target, true)?;
        if !attached(&w, env)? { return Ok(ptr::null_mut()); }
        let Some((kind, b, revision)) = editor(target, |e| {
            (e.handshake == ticket && !e.publishing && e.draft.is_none())
                .then(|| (e.kind, e.current.clone(), e.revision))
        }).flatten() else { return Ok(ptr::null_mut()); };
        let (input_type, flags) = match kind {
            TextKind::Text | TextKind::Time => (1 | 0x8000, i32::MIN),
            TextKind::Decimal => (2 | 0x2000, 0),
            TextKind::Integer => (2, 0),
        };
        env.set_field(&info, "inputType", "I", input_type.into())?;
        env.set_field(&info, "imeOptions", "I", (6 | 0x02000000 | flags).into())?;
        env.set_field(&info, "initialSelStart", "I", (b.selection.start as i32).into())?;
        env.set_field(&info, "initialSelEnd", "I", (b.selection.end as i32).into())?;
        let platform = Platform::get()?;
        initial_text(env, &info, &b, platform.sdk)?;
        let class = platform.class(env, "app.smallthingz.reverb.NativeInputConnection")?;
        let object = env.new_object(class, "(Landroid/view/View;Z)V", &[(&view).into(), true.into()])?;
        let id = {
            let mut r = inputs();
            let id = r.next.checked_add(1).ok_or_else(|| Error::Unavailable("input generations exhausted".into()))?;
            r.next = id;
            id
        };
        env.set_field(&object, "token", "J", id.into())?;
        if !attached(&w, env)? || scene_editor(&w, target.request)?.is_none_or(|edit|
            edit.text != b.state().text || edit.selection != b.selection || edit.composing != b.composing) {
            return Ok(ptr::null_mut());
        }
        let mut r = inputs();
        let Some(e) = r.editors.get_mut(&target.window).filter(|e| target.admits(e)
            && e.connection.is_none() && e.handshake == ticket && e.revision == revision
            && !e.publishing && e.draft.is_none()) else {
            return Ok(ptr::null_mut());
        };
        e.connection = Some(id);
        r.connections.insert(id, Target { connection: Some(id), ..target });
        Ok(object.into_raw())
    }).unwrap_or(ptr::null_mut())
}

macro_rules! edit_callback {
    ($name:ident, $operation:literal, ($($param:ident:$ty:ty),*), |$env:ident, $target:ident| $body:block) => {
        #[no_mangle]
        pub extern "system" fn $name(mut env: JNIEnv<'_>, object: JObject<'_>, $($param:$ty),*) -> jboolean {
            crate::entry(&mut env, $operation, |$env| {
                let Some($target) = connection($env, &object)? else { return Ok(false); };
                $body
            }).unwrap_or(false).into()
        }
    };
}
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_commitText, "commit text",
    (value:JObject<'_>, cursor:jint), |env, target| {
        let value = read_sequence(env, value)?;
        mutate(env, target, |b| b.replace(&value, cursor, false))
    });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_setComposingText, "composing text",
    (value:JObject<'_>, cursor:jint), |env, target| {
        let value = read_sequence(env, value)?;
        mutate(env, target, |b| b.replace(&value, cursor, true))
    });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_replaceText, "replace text",
    (start:jint, end:jint, value:JObject<'_>, cursor:jint, _attribute:JObject<'_>), |env, target| {
        if start < 0 || end < 0 { return Ok(false); }
        let value = read_sequence(env, value)?;
        mutate(env, target, |b| {
            b.composing = None;
            b.select(start, end);
            b.replace(&value, cursor, false);
        })
    });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_setSelection, "input selection",
    (start:jint, end:jint), |env, target| { mutate(env, target, |b| b.select(start, end)) });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_setComposingRegion, "composition region",
    (start:jint, end:jint), |env, target| {
        mutate_with_notice(env, target, false, |b, _| { b.composing = b.region(start, end); true })
    });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_finishComposingText, "finish composition",
    (), |env, target| { mutate(env, target, |b| b.composing = None) });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_deleteSurroundingText, "delete surrounding text",
    (before:jint, after:jint), |env, target| {
        if before < 0 || after < 0 { return Ok(false); }
        mutate_if(env, target, |b, _| b.delete_surrounding(before as usize, after as usize, false))
    });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_deleteSurroundingTextInCodePoints, "delete surrounding code points",
    (before:jint, after:jint), |env, target| {
        if before < 0 || after < 0 { return Ok(false); }
        mutate_if(env, target, |b, _| b.delete_surrounding(before as usize, after as usize, true))
    });

fn text_query(env: &mut JNIEnv<'_>, object: JObject<'_>, count: i32, side: i8) -> Result<jobject> {
    if count < 0 { return Ok(ptr::null_mut()); }
    let Some(target) = connection(env, &object)? else { return Ok(ptr::null_mut()); };
    let result = editor(target, |e| {
        let b = &e.current;
        let (l, r) = (b.left(), b.right());
        match side {
            -1 => Some(b.text[l.saturating_sub(count as usize)..l].to_vec()),
            1 => Some(b.text[r..r.saturating_add(count as usize).min(b.text.len())].to_vec()),
            _ => (l != r).then(|| b.text[l..r].to_vec()),
        }
    }).flatten();
    match result { Some(value) => Ok(java_string(env, &value)?.into_raw()), None => Ok(ptr::null_mut()) }
}
macro_rules! read {
    ($name:ident, $side:expr) => {
        #[no_mangle]
        pub extern "system" fn $name(mut env: JNIEnv<'_>, object: JObject<'_>, count: jint, _flags: jint) -> jobject {
            crate::entry(&mut env, "read IME text", |env| text_query(env, object, count, $side)).unwrap_or(ptr::null_mut())
        }
    };
}
read!(Java_app_smallthingz_reverb_NativeInputConnection_getTextBeforeCursor, -1);
read!(Java_app_smallthingz_reverb_NativeInputConnection_getTextAfterCursor, 1);
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInputConnection_getSelectedText(
    mut env: JNIEnv<'_>, object: JObject<'_>, _flags: jint,
) -> jobject {
    crate::entry(&mut env, "read IME selection", |env| text_query(env, object, 0, 0)).unwrap_or(ptr::null_mut())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInputConnection_getSurroundingText(
    mut env: JNIEnv<'_>, object: JObject<'_>, before: jint, after: jint, _flags: jint,
) -> jobject {
    crate::entry(&mut env, "read IME surrounding text", |env| {
        if before < 0 || after < 0 { return Ok(ptr::null_mut()); }
        let Some(target) = connection(env, &object)? else { return Ok(ptr::null_mut()); };
        let Some(b) = editor(target, |e| e.current.clone()) else { return Ok(ptr::null_mut()); };
        Ok(surrounding_text(env, &b, before as usize, after as usize)?.into_raw())
    }).unwrap_or(ptr::null_mut())
}
fn surrounding_text<'a>(env: &mut JNIEnv<'a>, b: &Buffer, before: usize, after: usize) -> Result<JObject<'a>> {
    let offset = b.left().saturating_sub(before);
    let limit = b.right().saturating_add(after).min(b.text.len());
    let value = java_string(env, &b.text[offset..limit])?;
    let start = (b.selection.start as usize - offset) as i32;
    let end = (b.selection.end as usize - offset) as i32;
    Ok(env.new_object("android/view/inputmethod/SurroundingText", "(Ljava/lang/CharSequence;III)V",
        &[(&value).into(), start.into(), end.into(), (offset as i32).into()])?)
}
fn caps_mode(env: &mut JNIEnv<'_>, b: &Buffer, modes: i32) -> Result<i32> {
    let text = java_string(env, &b.text)?;
    Ok(env.call_static_method("android/text/TextUtils", "getCapsMode", "(Ljava/lang/CharSequence;II)I",
        &[(&text).into(), (b.left() as i32).into(), modes.into()])?.i()?)
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInputConnection_getCursorCapsMode(
    mut env: JNIEnv<'_>, object: JObject<'_>, modes: jint,
) -> jint {
    crate::entry(&mut env, "IME capitalization", |env| {
        let Some(target) = connection(env, &object)? else { return Ok(0); };
        let Some(b) = editor(target, |e| e.current.clone()) else { return Ok(0); };
        caps_mode(env, &b, modes)
    }).unwrap_or(0)
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInputConnection_takeSnapshot(
    mut env: JNIEnv<'_>, object: JObject<'_>,
) -> jobject {
    crate::entry(&mut env, "IME text snapshot", |env| {
        let Some(target) = connection(env, &object)? else { return Ok(ptr::null_mut()); };
        let Some(b) = editor(target, |e| e.current.clone()) else { return Ok(ptr::null_mut()); };
        let text = surrounding_text(env, &b, 1024, 1024)?;
        let caps = caps_mode(env, &b, 0x7000)?;
        let start = b.composing.map_or(-1, |r| r.start as i32);
        let end = b.composing.map_or(-1, |r| r.end as i32);
        Ok(env.new_object("android/view/inputmethod/TextSnapshot", "(Landroid/view/inputmethod/SurroundingText;III)V",
            &[(&text).into(), start.into(), end.into(), caps.into()])?.into_raw())
    }).unwrap_or(ptr::null_mut())
}

edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_beginBatchEdit, "begin IME batch",
    (), |env, target| {
        let mut r = inputs();
        let Some(e) = r.editors.get_mut(&target.window).filter(|e| target.matches(e)) else { return Ok(false); };
        let Some(batch) = e.batch.checked_add(1) else { return Ok(false); };
        e.batch = batch;
        Ok(true)
    });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_endBatchEdit, "end IME batch",
    (), |env, target| {
        let nested = {
            let mut r = inputs();
            let Some(e) = r.editors.get_mut(&target.window).filter(|e| target.matches(e)) else { return Ok(false); };
            if e.batch == 0 { return Ok(false); }
            e.batch -= 1;
            e.batch != 0
        };
        if !nested { publish(env, target, false)?; }
        Ok(nested)
    });
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInputConnection_closeConnection(
    mut env: JNIEnv<'_>, object: JObject<'_>,
) {
    crate::entry(&mut env, "close input connection", |env| {
        let target = connection(env, &object)?;
        let flushed = if let Some(target) = target {
            // Revoke before crossing any callbacks. The field owns already-admitted
            // text, and super's finishComposingText cannot reach a retired connection.
            inputs().retire_connection(target);
            publish(env, Target { connection: None, ..target }, true)
                .map(|_| ())
                .map_err(|error| Error::Unavailable(bridge::describe_failure(env, "flush closing IME connection", &error)))
        } else { Ok(()) };
        let closed = unsafe {
            bridge::super_void(env, &object, "android/view/inputmethod/BaseInputConnection", "closeConnection", "()V", &[])
        };
        if let Err(primary) = flushed {
            if let Err(error) = closed {
                let secondary = bridge::describe_failure(env, "close BaseInputConnection", &error);
                return Err(Error::Unavailable(format!("{primary}; additionally: {secondary}")));
            }
            return Err(primary);
        }
        closed
    });
}

fn extracted<'a>(env: &mut JNIEnv<'a>, b: &Buffer) -> Result<JObject<'a>> {
    let result = env.new_object("android/view/inputmethod/ExtractedText", "()V", &[])?;
    let value = java_string(env, &b.text)?;
    env.set_field(&result, "text", "Ljava/lang/CharSequence;", (&value).into())?;
    for (field, number) in [
        ("startOffset", 0), ("partialStartOffset", -1), ("partialEndOffset", -1),
        ("selectionStart", b.selection.start as i32), ("selectionEnd", b.selection.end as i32), ("flags", 1),
    ] {
        env.set_field(&result, field, "I", number.into())?;
    }
    Ok(result)
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInputConnection_getExtractedText(
    mut env: JNIEnv<'_>, object: JObject<'_>, request: JObject<'_>, flags: jint,
) -> jobject {
    crate::entry(&mut env, "IME extracted text", |env| {
        let Some(target) = connection(env, &object)? else { return Ok(ptr::null_mut()); };
        let token = if flags & 1 != 0 && !request.is_null() { Some(env.get_field(request, "token", "I")?.i()?) } else { None };
        let b = {
            let mut r = inputs();
            let Some(e) = r.editors.get_mut(&target.window).filter(|e| target.matches(e)) else { return Ok(ptr::null_mut()); };
            if token.is_some() { e.monitor = token; }
            e.current.clone()
        };
        Ok(extracted(env, &b)?.into_raw())
    }).unwrap_or(ptr::null_mut())
}

const SELECT_ALL: i32 = 16908319;
const CUT: i32 = 16908320;
const COPY: i32 = 16908321;
const PASTE: i32 = 16908322;
const PASTE_PLAIN: i32 = 16908337;

fn clipboard(env: &mut JNIEnv<'_>, target: Target, action: i32) -> Result<bool> {
    if action == SELECT_ALL {
        return mutate(env, target, |b| b.selection = range(0, b.text.len()));
    }
    if !matches!(action, CUT | COPY | PASTE | PASTE_PLAIN) { return Ok(false); }
    let Some((revision, old)) = editor(target, |e| (e.revision, e.latest().clone())) else { return Ok(false); };
    let platform = Platform::get()?;
    let manager = platform.service(env, "clipboard")?;
    let l = old.left();
    let r = old.right();
    let unchanged = || editor(target, |e| e.revision == revision && e.latest() == &old) == Some(true);
    if matches!(action, CUT | COPY) {
        if l == r { return Ok(false); }
        let selected = java_string(env, &old.text[l..r])?;
        let label = env.new_string("Reverb")?;
        let clip = env.call_static_method("android/content/ClipData", "newPlainText",
            "(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Landroid/content/ClipData;",
            &[(&label).into(), (&selected).into()])?.l()?;
        if !unchanged() { return Ok(false); }
        env.call_method(&manager, "setPrimaryClip", "(Landroid/content/ClipData;)V", &[(&clip).into()])?;
        if action == COPY { return Ok(true); }
        // Clipboard actions act on the visible selection, not a disjoint IME composition.
        mutate_if(env, target, |b, current_revision| {
            if current_revision != revision || *b != old { return false; }
            b.composing = None;
            b.delete(l, r);
            true
        })
    } else {
        let clip = env.call_method(&manager, "getPrimaryClip", "()Landroid/content/ClipData;", &[])?.l()?;
        if clip.is_null() { return Ok(false); }
        let n = env.call_method(&clip, "getItemCount", "()I", &[])?.i()?;
        let mut joined = Vec::new();
        let mut any = false;
        for index in 0..n {
            let value = env.with_local_frame(12, |env| -> Result<Option<Vec<u16>>> {
                let item = env.call_method(&clip, "getItemAt", "(I)Landroid/content/ClipData$Item;", &[index.into()])?.l()?;
                let text = env.call_method(item, "coerceToText", "(Landroid/content/Context;)Ljava/lang/CharSequence;",
                    &[platform.context.as_obj().into()])?.l()?;
                if text.is_null() { Ok(None) } else { read_sequence(env, text).map(Some) }
            })?;
            if let Some(text) = value {
                if any { joined.push(u16::from(b'\n')); }
                joined.extend(text);
                any = true;
            }
        }
        if !any { return Ok(false); }
        mutate_if(env, target, |b, current_revision| {
            if current_revision != revision || *b != old { return false; }
            b.composing = None;
            b.replace(&joined, 1, false);
            true
        })
    }
}

fn editor_action(env: &mut JNIEnv<'_>, target: Target, action: i32) -> Result<bool> {
    let Some(kind) = editor(target, |e| e.kind) else { return Ok(false); };
    let Some(w) = window::get(target.window) else { return Ok(false); };
    match action {
        6 => {
            publish(env, target, true)?;
            if editor(target, |_| ()).is_none() { return Ok(false); }
            match kind {
                TextKind::Text | TextKind::Integer => w.input(env, Input::TextDone(target.request)),
                TextKind::Time | TextKind::Decimal => {
                    let ticket = {
                        let mut r = inputs();
                        let Some(e) = r.editors.get_mut(&target.window).filter(|e| target.admits(e)) else { return Ok(false); };
                        e.show = e.show.wrapping_add(1);
                        e.show
                    };
                    notify(env, "hide retention keyboard", |env| hide(&w, env, || editor(target, |e| e.show) == Some(ticket)));
                    Ok(true)
                }
            }
        }
        5 | 7 => {
            publish(env, target, true)?;
            if editor(target, |_| ()).is_none() { return Ok(false); }
            w.input(env, Input::Key { key: Key::Tab, shift: action == 7 })?;
            Ok(true)
        }
        // The source acknowledges other IME actions without invoking Done.
        _ => Ok(true),
    }
}
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_performEditorAction, "IME action",
    (action:jint), |env, target| { editor_action(env, target, action) });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_performContextMenuAction, "IME context action",
    (action:jint), |env, target| { clipboard(env, target, action)?; Ok(false) });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_commitCorrection, "IME correction",
    (_correction:JObject<'_>), |_env, _target| { Ok(true) });
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_performPrivateCommand, "IME private command",
    (_action:JObject<'_>, _data:JObject<'_>), |_env, _target| { Ok(true) });
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeInputConnection_reportFullscreenMode(
    _env: JNIEnv<'_>, _object: JObject<'_>, _enabled: jboolean,
) -> jboolean { 0 }

fn break_offset(env: &mut JNIEnv<'_>, b: &Buffer, at: usize, back: bool, word: bool) -> Result<usize> {
    let text = java_string(env, &b.text)?;
    let method = if word { "getWordInstance" } else { "getCharacterInstance" };
    let iterator = env.call_static_method("android/icu/text/BreakIterator", method,
        "()Landroid/icu/text/BreakIterator;", &[])?.l()?;
    env.call_method(&iterator, "setText", "(Ljava/lang/String;)V", &[(&text).into()])?;
    let method = if back { "preceding" } else { "following" };
    let edge = if back { 0 } else { b.text.len() };
    let mut from = at;
    loop {
        let to = env.call_method(&iterator, method, "(I)I", &[(from as i32).into()])?.i()?;
        if to < 0 { return Ok(edge); }
        let to = to as usize;
        if !word || to == edge || char::decode_utf16(b.text[from.min(to)..from.max(to)].iter().copied())
            .any(|c| c.is_ok_and(|c| c.is_alphanumeric() || c == '_')) {
            return Ok(to);
        }
        from = to;
    }
}

/// Android's BiDi layout supplies visual left/right movement rather than guessing from locale.
/// This layout is not drawn: width keeps the single-line editor from wrapping on navigation.
fn visual_offset(env: &mut JNIEnv<'_>, b: &Buffer, at: usize, left: bool, collapse: bool) -> Result<usize> {
    let text = java_string(env, &b.text)?;
    let paint = env.new_object("android/text/TextPaint", "()V", &[])?;
    let builder = env.call_static_method("android/text/StaticLayout$Builder", "obtain",
        "(Ljava/lang/CharSequence;IILandroid/text/TextPaint;I)Landroid/text/StaticLayout$Builder;",
        &[(&text).into(), 0.into(), (b.text.len() as i32).into(), (&paint).into(), 65536.into()])?.l()?;
    let layout = env.call_method(builder, "build", "()Landroid/text/StaticLayout;", &[])?.l()?;
    if collapse {
        let (a, z) = (b.left(), b.right());
        let x = |env: &mut JNIEnv<'_>, offset: usize| -> Result<f32> {
            Ok(env.call_method(&layout, "getPrimaryHorizontal", "(I)F", &[(offset as i32).into()])?.f()?)
        };
        return Ok(if (x(env, a)? <= x(env, z)?) == left { a } else { z });
    }
    let method = if left { "getOffsetToLeftOf" } else { "getOffsetToRightOf" };
    let next = env.call_method(layout, method, "(I)I", &[(at as i32).into()])?.i()?;
    Ok(floor_boundary(&b.text, next.max(0) as usize))
}

pub fn hardware(window: &Window, env: &mut JNIEnv<'_>, event: &JObject<'_>) -> Result<bool> {
    if !window.accepts_input() { return Ok(false); }
    if let Some(target) = active(window) { hardware_target(env, target, event) } else { Ok(false) }
}

fn hardware_target(env: &mut JNIEnv<'_>, target: Target, event: &JObject<'_>) -> Result<bool> {
    let action = env.call_method(event, "getAction", "()I", &[])?.i()?;
    let code = env.call_method(event, "getKeyCode", "()I", &[])?.i()?;
    if action == 2 {
        let chars = env.call_method(event, "getCharacters", "()Ljava/lang/String;", &[])?.l()?;
        if chars.is_null() { return Ok(false); }
        let text = read_java_string(env, chars)?;
        if text.is_empty() { return Ok(false); }
        return mutate(env, target, |b| { b.composing = None; b.replace(&text, 1, false); });
    }
    if action != 0 && action != 1 { return Ok(false); }
    let down = action == 0;
    let mods = env.call_method(event, "getModifiers", "()I", &[])?.i()?;
    let (shift, alt, ctrl, meta) = (mods & 1 != 0, mods & 2 != 0, mods & 0x1000 != 0, mods & 0x10000 != 0);
    let menu = match (code, ctrl, shift, alt, meta) {
        (277, ..) => Some(CUT),
        (278, ..) => Some(COPY),
        (279, ..) => Some(PASTE),
        (29, true, false, false, false) => Some(SELECT_ALL),
        (31 | 124, true, false, false, false) => Some(COPY),
        (50, true, false, false, false) | (124, false, true, false, false) => Some(PASTE),
        (50, true, true, false, false) => Some(PASTE_PLAIN),
        (52, true, false, false, false) | (112, false, true, false, false) => Some(CUT),
        _ => None,
    };
    if let Some(menu) = menu {
        if down { clipboard(env, target, menu)?; }
        return Ok(true);
    }
    if matches!(code, 66 | 160) {
        if alt || meta { return Ok(false); }
        if !down { return Ok(true); }
        let repeats = env.call_method(event, "getRepeatCount", "()I", &[])?.i()?;
        return if repeats == 0 { editor_action(env, target, 6) } else { Ok(true) };
    }
    if matches!(code, 21 | 22 | 67 | 112 | 122 | 123) && !meta {
        if !down { return Ok(true); }
        let Some(old) = editor(target, |e| e.latest().clone()) else { return Ok(false); };
        let at = old.selection.end as usize;
        let len = old.text.len();
        match code {
            67 | 112 => {
                let back = code == 67;
                let (l, r) = if old.left() != old.right() { (old.left(), old.right()) } else {
                    let next = if alt { if back { 0 } else { len } } else { break_offset(env, &old, at, back, ctrl)? };
                    (at.min(next), at.max(next))
                };
                return mutate(env, target, |b| {
                    if *b != old { return; }
                    b.delete(l, r);
                });
            }
            _ => {
                let collapse = !shift && old.left() != old.right();
                let next = match code {
                    122 => 0,
                    123 => len,
                    _ => {
                        let left = code == 21;
                        let visual = visual_offset(env, &old, at, left, collapse)?;
                        if collapse || visual == at { visual }
                        else if alt { if visual < at { 0 } else { len } }
                        else if ctrl { break_offset(env, &old, at, visual < at, true)? }
                        else { visual }
                    }
                };
                return mutate(env, target, |b| {
                    if *b != old { return; }
                    b.selection = range(if shift { b.selection.start as usize } else { next }, next);
                });
            }
        }
    }
    if (ctrl && !alt) || meta { return Ok(false); }
    let unicode = env.call_method(event, "getUnicodeChar", "()I", &[])?.i()? as u32;
    let dead = unicode & 0x8000_0000 != 0;
    let Some(character) = char::from_u32(unicode & 0x7fff_ffff).filter(|c| !c.is_control()) else { return Ok(false); };
    if !down { return Ok(true); }
    let accent = {
        let mut r = inputs();
        let Some(e) = r.editors.get_mut(&target.window).filter(|e| target.matches(e)) else { return Ok(false); };
        if dead {
            e.accent.replace(character as i32)
        } else { e.accent.take() }
    };
    let mut text = String::new();
    if let Some(accent) = accent {
        let composed = env.call_static_method("android/view/KeyEvent", "getDeadChar", "(II)I",
            &[accent.into(), (character as i32).into()])?.i()?;
        if let Some(c) = char::from_u32(composed as u32).filter(|c| *c != '\0') {
            text.push(c);
            if dead {
                if let Some(e) = inputs().editors.get_mut(&target.window).filter(|e| target.matches(e)) {
                    e.accent = None;
                }
            }
        } else {
            if let Some(c) = char::from_u32(accent as u32) { text.push(c); }
            if !dead { text.push(character); }
        }
    } else if !dead {
        text.push(character);
    }
    if text.is_empty() { return Ok(true); }
    let units: Vec<u16> = text.encode_utf16().collect();
    mutate(env, target, |b| {
        b.composing = None;
        b.replace(&units, 1, false);
    })
}
edit_callback!(Java_app_smallthingz_reverb_NativeInputConnection_sendKeyEvent, "IME key",
    (event:JObject<'_>), |env, target| {
        if !hardware_target(env, target, &event)? && editor(target, |_| ()).is_some() {
            let Some(w) = window::get(target.window) else { return Ok(false); };
            // Dispatch through the ordinary non-text key route on this same view.
            env.call_method(w.view.as_obj(), "dispatchKeyEvent", "(Landroid/view/KeyEvent;)Z", &[(&event).into()])?;
        }
        Ok(true)
    });
