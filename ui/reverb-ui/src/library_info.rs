//! Recording details. URI/provider work, localization and drawing belong to
//! Android. The lease state and the display-path rules do not.

const RESOLVED: i32 = 1;
const CLOSED: i32 = 2;
const PREFETCH: i32 = 4;
const ACTIVE: i32 = 8;
const MODE: i32 = PREFETCH | ACTIVE;
const STATE: i32 = RESOLVED | CLOSED | MODE;
const RESET_KEY: i32 = 16;
const CANCEL_JOB: i32 = 32;
const SHOW_LOADING: i32 = 64;
const START_JOB: i32 = 128;
const SHOW_RESULT: i32 = 256;
const RETIRE_INTENT: i32 = 512;

pub fn lease(event: i32, wire: i32) -> i32 {
    let state = wire & STATE;
    let facts = wire >> 4;
    let registered = facts & 8 != 0;
    let cancel = if registered { CANCEL_JOB } else { 0 };
    match event {
        0 if state & CLOSED != 0 => state,
        0 => {
            let expanded = facts & 1 != 0;
            let active = expanded && facts & 2 != 0;
            let mode = if active { ACTIVE } else if expanded { PREFETCH } else { 0 };
            let changed = expanded && facts & 4 == 0;
            let retire = if state & MODE != mode || changed { RETIRE_INTENT } else { 0 };
            let next = (state & !MODE) | mode;
            if changed {
                (next & !RESOLVED) | retire | RESET_KEY | cancel | SHOW_LOADING
                    | if active { START_JOB } else { 0 }
            } else if !active {
                next | retire | cancel
            } else if !registered && next & RESOLVED == 0 {
                next | retire | START_JOB
            } else {
                next | retire
            }
        }
        1 => (state & !MODE) | RETIRE_INTENT | cancel, // detach never promotes prefetched data
        2 if state & CLOSED == 0 => (state & !MODE) | CLOSED | RETIRE_INTENT | cancel,
        3 if state & (CLOSED | MODE) == ACTIVE && registered && facts & 4 != 0 => state | RESOLVED | SHOW_RESULT,
        _ => state,
    }
}

const SLASH: u16 = b'/' as u16;
const BACKSLASH: u16 = b'\\' as u16;
const COLON: u16 = b':' as u16;
pub const MISSING: i32 = 0;
pub const RAW_DOCUMENT: i32 = 1;
pub const RAW_FILE: i32 = 2;
pub const APP_FOLDER: i32 = 3;
pub const PRIMARY: i32 = 4;
pub const HOME: i32 = 5;
pub const VOLUME: i32 = 6;
pub const TREE_FALLBACK: i32 = 7;
pub const MEDIA_STORE: i32 = 8;

fn normalized(unit: u16) -> u16 {
    if unit == BACKSLASH { SLASH } else { unit }
}

fn slash_trim(path: &[u16], normalize: bool) -> (usize, &[u16]) {
    let slash = |u| u == SLASH || (normalize && u == BACKSLASH);
    let start = path.iter().position(|&u| !slash(u)).unwrap_or(path.len());
    let end = path.iter().rposition(|&u| !slash(u)).map_or(start, |i| i + 1);
    (start, &path[start..end])
}

fn app_relative(path: &[u16], root: &[u16]) -> bool {
    path.len() >= root.len()
        && path.iter().zip(root).all(|(&a, &b)| normalized(a) == normalized(b))
        && (path.len() == root.len() || normalized(path[root.len()]) == SLASH)
}

fn volume_is(volume: &[u16], expected: &[u8]) -> bool {
    volume.len() == expected.len() && volume.iter().zip(expected).all(|(&u, &lower)| {
        // The three names in play use ASCII; Kotlin's JVM ignoreCase also
        // equates dotted/dotless I with ASCII i. Keep other UTF-16 units raw.
        u == u16::from(lower) || u == u16::from(lower.to_ascii_uppercase())
            || (lower == b'i' && matches!(u, 0x0130 | 0x0131))
    })
}

fn field(kind: i32, start: usize) -> i64 {
    (i64::from(kind) << 32) | start as i64
}

/// Plan low word = intact UTF-16 start in the original input. For a generic
/// volume its localization argument is the prefix up to start minus the colon.
pub fn path_plan(file: bool, input: &[u16], root: &[u16], blank: bool) -> i64 {
    if file {
        let end = root.iter().rposition(|&u| normalized(u) != SLASH).map_or(0, |i| i + 1);
        let root = &root[..end];
        return if app_relative(input, root) { field(APP_FOLDER, root.len()) }
            else { field(RAW_FILE, 0) };
    }
    if blank { return field(MISSING, 0); }
    let Some(colon) = input.iter().position(|&u| u == COLON).filter(|&i| i != 0) else {
        return field(RAW_DOCUMENT, 0);
    };
    let from = colon + 1;
    let (skip, app_path) = slash_trim(&input[from..], true);
    if app_relative(app_path, root) {
        return field(APP_FOLDER, from + skip + root.len());
    }
    let volume = &input[..colon];
    let kind = if volume_is(volume, b"primary") { PRIMARY }
        else if volume_is(volume, b"home") { HOME } else { VOLUME };
    field(kind, from)
}

pub struct Text<'a> {
    base: &'a [u16],
    tail: &'a [u16],
    normalize: bool,
    separator: bool,
}

impl Text<'_> {
    pub fn unit_count(&self) -> Option<usize> {
        self.base.len().checked_add(self.tail.len())?.checked_add(self.separator as usize)
    }

    pub fn units(&self) -> impl Iterator<Item = u16> + '_ {
        self.base.iter().copied().chain(self.separator.then_some(SLASH))
            .chain(self.tail.iter().map(|&u| if self.normalize { normalized(u) } else { u }))
    }
}

fn join<'a>(base: &'a [u16], tail: &'a [u16], normalize: bool, always_separator: bool) -> Text<'a> {
    Text { base, tail, normalize, separator: !tail.is_empty() || always_separator }
}

/// UTF-16 output preserves invalid surrogate units exactly as a JVM String.
pub fn format_path<'a>(kind: i32, start: usize, input: &'a [u16], label: &'a [u16]) -> Option<Text<'a>> {
    Some(match kind {
        RAW_FILE => Text { base: &[], tail: input, normalize: true, separator: false },
        APP_FOLDER => join(label, slash_trim(input.get(start..)?, true).1, true, false),
        PRIMARY | HOME | VOLUME => join(label, slash_trim(input.get(start..)?, false).1, false, false),
        TREE_FALLBACK => {
            let end = input.iter().rposition(|&u| u != SLASH).map_or(0, |i| i + 1);
            let root = &input[..end];
            if root == label || (root.ends_with(label) && root.len() > label.len()
                && root[root.len() - label.len() - 1] == SLASH)
            {
                join(root, &[], false, false)
            } else {
                join(root, label, false, true)
            }
        }
        MEDIA_STORE => join(label, input, false, true),
        _ => return None,
    })
}
