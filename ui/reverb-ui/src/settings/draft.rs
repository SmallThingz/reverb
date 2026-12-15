//! Settings transaction owner, shared with non-Android UI. Opaque payloads
//! (immutable native view models, raw edit text and Android activation tokens)
//! stay where they can be reused verbatim. A receipt identifies a read or a
//! submitted value, not a mutable view. Never persist the transient frame.
use super::*;

pub type Frame = [i64; 7];

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct Draft {
    phase: i32,
    edit: i64,
    output: i64,
    calibration: i32,
    dirty: bool,
    activation: i64,
    pending: Pending,
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
#[repr(i32)]
pub enum Change {
    Ignore, Publish, Install, Restore, Retired, Superseded, Redraw,
    Undo, ClearPreview, UndoAndClear, Normalize, Merge, KeepChoice, ReleasePreview, RestoreEnabled,
}

/// A draft with no explicit restart edit must join the *new* durable
/// baseline. No version of the Android save payload resurrects an operation.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
#[repr(i64)]
enum Pending {
    #[default]
    Empty, Inherit, Disabled, Enabled,
}

impl Pending {
    fn from_code(code: i64) -> Self {
        match code { 1 => Self::Inherit, 2 => Self::Disabled, 3 => Self::Enabled, _ => Self::Empty }
    }

    fn take(&mut self, restart: bool) -> Change {
        match core::mem::take(self) {
            Self::Empty => Change::Install,
            Self::Inherit if restart => Change::RestoreEnabled,
            Self::Enabled => Change::RestoreEnabled,
            _ => Change::Restore,
        }
    }
}

impl Draft {
    pub fn frame(&self) -> Frame {
        [self.phase.into(), self.edit, self.output, self.calibration.into(), self.dirty.into(), self.activation, self.pending as i64]
    }

    fn step(&mut self, op: i32) {
        self.phase = transition(self.phase, op, self.dirty, false, false);
    }

    fn has(&self, mask: i32) -> bool { self.phase & mask != 0 }

    fn reconcile(&mut self, dirty: bool) {
        if self.dirty != dirty {
            self.dirty = dirty;
            if self.has(ACTIVE) && !self.has(SAVING) { self.step(EDIT); }
        }
    }

    fn replace_baseline(&mut self, restored: bool) {
        self.calibration = self.calibration.wrapping_add(1);
        self.output = self.output.wrapping_add(if restored { 2 } else { 1 });
    }

    fn undo(&mut self, clear: bool) -> Change {
        if !self.dirty {
            return if clear { Change::ClearPreview } else { Change::Ignore };
        }
        self.pending = Pending::Empty;
        self.replace_baseline(false);
        self.edit = self.edit.wrapping_add(1);
        self.reconcile(false);
        if clear { Change::UndoAndClear } else { Change::Undo }
    }

    fn settle(&mut self) -> Change {
        if self.has(DISPOSED) { Change::Ignore }
        else if self.has(RESET) { self.undo(true) }
        else { Change::Publish }
    }

    pub fn activate(&mut self, open: bool) -> Change {
        if self.has(DISPOSED) || self.has(ACTIVE) == open { return Change::Ignore; }
        self.activation = self.activation.wrapping_add(1);
        if !open { self.pending = Pending::Empty; }
        self.step(if open { OPEN } else { CLOSE });
        self.settle()
    }

    pub fn begin_read(&mut self) -> Change {
        if !self.has(READ) { return Change::Ignore; }
        self.step(READING);
        Change::Publish
    }

    // Separate resolution and install: the platform must resolve available
    // audio sources against the *new* baseline before installing a restore.
    pub fn resolve(&mut self, activation: i64, expected: i64, restart: bool) -> Change {
        if self.has(DISPOSED) || !self.has(ACTIVE) || activation != self.activation {
            return Change::Retired;
        }
        if expected != self.edit {
            self.step(SUPERSEDED);
            return if self.has(REPUBLISH) { Change::Redraw } else { Change::Superseded };
        }
        let binding = self.pending.take(restart);
        self.replace_baseline(binding != Change::Install);
        binding
    }

    pub fn loaded(&mut self, dirty: bool) -> Change {
        self.dirty = dirty;
        self.step(LOADED);
        Change::Publish
    }

    pub fn edit(&mut self, dirty: bool, explicit_output: bool) -> Change {
        if self.has(DISPOSED) { return Change::Ignore; }
        self.edit = self.edit.wrapping_add(1);
        if explicit_output { self.output = self.output.wrapping_add(1); }
        self.reconcile(dirty);
        Change::Publish
    }

    pub fn begin_save(&mut self) -> Change {
        if self.has(SAVING | DISPOSED) { return Change::Ignore; }
        self.step(BEGIN_SAVE);
        Change::Publish
    }

    // The accepted durable tail owns the restart choice. A later output
    // selection defeats format convergence only if it was explicit.
    pub fn merge(&self, edit: i64, output: i64) -> Change {
        if !self.has(SAVING) { return Change::Ignore; }
        let plan = transition(self.phase, COMMITTED, self.dirty, self.edit != edit, self.output != output);
        if plan & KEEP_EDITS == 0 { Change::Normalize }
        else if plan & KEEP_OUTPUT != 0 { Change::KeepChoice }
        else { Change::Merge }
    }

    pub fn preview(&self, visible_owner: bool, same_theme: bool) -> Change {
        if self.has(DISPOSED) { Change::Ignore }
        else if self.has(ACTIVE) && visible_owner && same_theme { Change::ReleasePreview }
        else { Change::Publish }
    }

    pub fn finish(&mut self) -> Change {
        if !self.has(SAVING) { return Change::Ignore; }
        self.step(FINISHED);
        self.settle()
    }

    fn snapshot(&self, active: bool, hydrated: bool, changes: i64) -> Pending {
        if !active { return Pending::Empty; }
        if !hydrated { return self.pending; }
        // Include an in-progress reversal even for a now clean-looking draft.
        if changes & 7 == 0 { return Pending::Empty; }
        if changes & 8 == 0 { Pending::Inherit }
        else if changes & 16 != 0 { Pending::Enabled }
        else { Pending::Disabled }
    }

    pub fn retire(&mut self) -> Change {
        if self.has(DISPOSED) { return Change::Ignore; }
        self.activation = self.activation.wrapping_add(1);
        self.step(DISPOSE);
        Change::Retired
    }
}

// The Android adapter lends seven words for the lifetime of this panel. No
// native allocation, registry, pin across callbacks or manual free on dispose.
pub fn dispatch(frame: &mut Frame, op: i32, value: bool, extra: bool, a: i64, b: i64) -> i32 {
    let [phase, edit, output, calibration, dirty, activation, pending] = *frame;
    let mut owner = Draft { phase: phase as i32, edit, output, calibration: calibration as i32,
        dirty: dirty != 0, activation, pending: Pending::from_code(pending) };
    let effect = match op {
        0 => { owner.pending = Pending::from_code(a); Change::Ignore }
        1 => owner.activate(value),
        2 => owner.begin_read(),
        3 => owner.resolve(a, b, value),
        4 => owner.loaded(value),
        5 => owner.edit(value, extra),
        6 if !owner.has(DISPOSED) => owner.undo(false),
        7 => owner.begin_save(),
        8 if owner.has(SAVING) => { owner.reconcile(value); Change::Install }
        9 => owner.merge(a, b),
        10 => owner.preview(value, extra),
        11 => owner.finish(),
        12 => owner.retire(),
        13 => return owner.snapshot(value, extra, a) as i32,
        14 => owner.pending.take(value), // frozen renderer, after a successful read
        15 => { owner.pending = Pending::Empty; Change::Ignore }
        16 => return i32::from(a == b),
        _ => Change::Ignore,
    };
    *frame = owner.frame();
    effect as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pending_is_one_shot_and_only_follows_restart_when_untouched() {
        for saved in 0..4 {
            for restart in [false, true] {
                let mut f = Frame::default();
                dispatch(&mut f, 0, false, false, saved, 0);
                dispatch(&mut f, 1, true, false, 0, 0);
                dispatch(&mut f, 2, false, false, 0, 0);
                assert_eq!(dispatch(&mut f, 13, true, false, 0, 0), saved as i32);
                assert_eq!(dispatch(&mut f, 3, restart, false, 0, 0), 4);
                assert_eq!(dispatch(&mut f, 3, restart, false, 1, 1), 5);
                let expected = match saved {
                    0 => 2,
                    1 if restart => 14,
                    3 => 14,
                    _ => 3,
                };
                assert_eq!(dispatch(&mut f, 3, restart, false, 1, 0), expected);
                assert_eq!(f[2], if saved == 0 { 1 } else { 2 });
                assert_eq!(f[3], 1);
                assert_eq!(f[6], 0);
                assert_eq!(dispatch(&mut f, 3, restart, false, 1, 0), 2);
            }
        }
    }

    #[test]
    fn accepted_save_settles_after_reopen_but_never_owns_a_newer_edit() {
        for close in 0..4 {
            for edit in 0..3 {
                let mut d = Draft::default();
                d.activate(true);
                d.loaded(false);
                d.edit(true, false);
                let receipt = d;
                assert_eq!(d.begin_save(), Change::Publish);
                assert_eq!(d.begin_save(), Change::Ignore);
                if edit > 0 { d.edit(true, edit == 2); }
                if close > 0 { d.activate(false); }
                if close == 2 { d.activate(true); }
                if close == 3 { d.retire(); }
                assert_eq!(d.merge(receipt.edit, receipt.output),
                    [Change::Normalize, Change::Merge, Change::KeepChoice][edit]);
                d.reconcile(edit != 0);
                assert_eq!(d.preview(d.activation == receipt.activation, true) == Change::ReleasePreview, close == 0);
                let final_change = d.finish();
                assert_eq!(d.has(INPUT), (close == 0 || close == 2) && edit != 0);
                assert_eq!(d.has(READ), (close == 0 || close == 2) && edit == 0);
                assert_eq!(d.dirty, edit != 0 && close != 1);
                if close == 1 && edit != 0 { assert_eq!(final_change, Change::UndoAndClear); }
                if close == 3 { assert_eq!(final_change, Change::Ignore); }
            }
        }
    }

    #[test]
    fn clean_reversal_during_save_and_inactive_text_survive_recreation() {
        let d = Draft::default();
        for facts in 0..32 {
            assert_eq!(d.snapshot(false, true, facts), Pending::Empty);
            assert_eq!(d.snapshot(true, true, facts) != Pending::Empty, facts & 7 != 0);
        }
        assert_eq!(d.snapshot(true, true, 1), Pending::Inherit);
        assert_eq!(d.snapshot(true, true, 4), Pending::Inherit);
    }
}
