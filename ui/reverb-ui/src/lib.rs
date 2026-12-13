//! Library interaction policy. No platform handles, capture, audio or persistence.
#![no_std]
#![forbid(unsafe_code)]

#[derive(Clone, Copy, Debug)]
pub enum Gesture {
    Tap,
    LeadingHold,
    Hold,
    SelectFromMenu,
}

/// Live controller facts for the target, after adapter-level admission checks.
#[derive(Default, Clone, Copy)]
pub struct Row {
    pub saving_trim: bool,
    pub renaming: bool,
    pub info_open: bool,
    pub pending_save: bool,
    pub locally_busy: bool,
    pub selecting: bool,
    pub expanded: bool,
}

/// Commands apply to the same recording that supplied the facts. Toggle is
/// distinct from Select: selecting from the menu must never deselect the row.
#[derive(Debug, PartialEq, Eq)]
pub enum Action {
    Ignore,
    DismissInfo,
    OpenMenu,
    CloseMenuExpand,
    CloseMenuCollapse,
    CloseMenuToggle,
    Toggle,
    CloseMenuCollapseToggle,
    CloseMenuCollapseSelect,
}

impl Row {
    pub fn route(self, gesture: Gesture) -> Action {
        use Action::*;
        use Gesture::*;
        match gesture {
            Tap if !self.saving_trim && !self.renaming && self.info_open => DismissInfo,
            _ if self.pending_save => Ignore,
            SelectFromMenu if !self.saving_trim => CloseMenuCollapseSelect,
            _ if self.renaming || self.info_open => Ignore,
            Hold if !self.locally_busy && !self.selecting => OpenMenu,
            _ if self.saving_trim => Ignore,
            Tap if self.selecting => CloseMenuToggle,
            Tap if self.expanded => CloseMenuCollapse,
            Tap => CloseMenuExpand,
            LeadingHold => CloseMenuCollapseToggle,
            Hold if !self.locally_busy => Toggle,
            _ => Ignore,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct Position {
    pub index: usize,
    pub offset: i32,
}

/// A keyed reveal is transient. Only an ordinary position can enter saved state.
#[derive(Debug, Default)]
pub enum Request<K> {
    #[default]
    Idle,
    Restore(Position),
    Reveal(K),
}

impl<K> Request<K> {
    /// Resolve against this layout's catalog, including pending rows and headers.
    /// No resolver means "not ready"; a resolver returning None means "removed".
    pub fn placement(
        &mut self,
        count: usize,
        lookup: Option<impl FnOnce(&K) -> Option<usize>>,
    ) -> Option<Position> {
        match self {
            Self::Idle => None,
            Self::Restore(p) if p.index < count => Some(*p),
            Self::Restore(_) => Some(Position { index: count.checked_sub(1)?, offset: 0 }),
            Self::Reveal(key) => match lookup?(key).filter(|&i| i < count) {
                Some(index) => Some(Position { index, offset: 0 }),
                None => {
                    *self = Self::Idle;
                    None
                }
            },
        }
    }

    pub fn placed(&mut self, actual: Option<Position>) {
        if actual.is_some() {
            *self = Self::Idle;
        }
    }

    pub fn cancel_reveal(&mut self) {
        if matches!(self, Self::Reveal(_)) {
            *self = Self::Idle;
        }
    }

    pub fn save(&self, actual: Option<Position>) -> Position {
        match self {
            Self::Restore(p) => *p,
            _ => actual.unwrap_or_default(),
        }
    }
}

/// Visual jump only. Suppression survives recreation, while generations are
/// local to the active owner. A stale completion must not retire its successor.
#[derive(Debug, PartialEq, Eq)]
pub enum RevealAction {
    Reuse,
    Start,
    StartSuppressed,
    Stale,
    Retire,
    Accept,
}

impl RevealAction {
    pub fn begin(same_token: bool, suppressed: bool) -> Self {
        match (same_token, suppressed) {
            (true, _) => Self::Reuse,
            (false, true) => Self::StartSuppressed,
            (false, false) => Self::Start,
        }
    }

    pub fn complete(owns_request: bool, still_current: bool, suppressed: bool) -> Self {
        match (owns_request, still_current, suppressed) {
            (false, _, _) => Self::Stale,
            (true, true, false) => Self::Accept,
            _ => Self::Retire,
        }
    }
}
