//! History plans operate on opaque row numbers. Neither descriptions, paths nor
//! replay handles cross this boundary. Ages and observation ids remain i64.
//! The on-disk codecs are independent: none of these flags are persisted.
use super::{matches, IncidentIdentity};
use crate::jni::{Env, Object};
use core::ptr::null_mut;

const CAP: usize = 388;
const WORDS: usize = 9;
const APPEND: i32 = 0;
const UPSERT: i32 = 1;
const EXISTING_ONLY: i32 = 2;
const MERGE: i32 = 3;
const RETAIN: i32 = 4;
const MUTATE: i32 = 5;
const RESUME: i32 = 6;
const OPEN: i32 = 7;
const DUPLICATE: i32 = 8;
const OBSERVATION: i32 = 9;
const ALL_RECOVERIES: i32 = 10;
const LEGACY_BOUNDS: i32 = 11;
const MAX_CAPTURES: usize = 128;

const SESSION: i64 = 8;
const PENDING_APP: i64 = 16;
const CURRENT_APP: i64 = 17;
const KNOWN: i64 = 1;
const EVIDENCE: i64 = 2;
const UNCAUGHT: i64 = 4;
const HAS_TEXT: i64 = 8;

// Low 16 bits are a source index; len denotes the incoming row.
const COMBINE: i32 = 1 << 16;
const NEW_BASE: i32 = 2 << 16;
const KEEP_TIME: i32 = 4 << 16;
const KEEP_RESUME: i32 = 8 << 16;
const KEEP_ACK: i32 = 16 << 16;
const NEW_TEXT: i32 = 32 << 16;

#[repr(C)]
#[derive(Copy, Clone, Default)]
struct Fact {
    kind: i64,
    pid: i64,
    started: i64,
    armed: i64,
    occurred: i64,
    observation: i64,
    ack: i64,
    resumed: i64,
    flags: i64,
}
const _: () = assert!(size_of::<Fact>() == WORDS * size_of::<i64>());

impl Fact {
    fn id(&self) -> IncidentIdentity {
        IncidentIdentity {
            kind: (self.kind & 7) as i32,
            pid: self.pid as i32,
            started: self.started,
            armed: self.armed,
            occurred: self.occurred,
            observation: self.observation,
        }
    }
    fn deleted(&self) -> bool {
        self.ack == i64::MIN
    }
    fn recovering(&self) -> bool {
        self.kind == 1 && self.resumed == 0
    }
    fn uncertain_owner(&self, owner: &Fact) -> bool {
        let pid = self.pid <= 0 || self.pid == owner.pid;
        let start = self.started <= 0 || self.started == owner.started;
        match owner.kind {
            PENDING_APP => self.kind == 2 && pid && start,
            CURRENT_APP if self.kind == 2 && owner.pid > 0 && pid => {
                if self.pid <= 0 {
                    self.occurred >= owner.started
                } else if self.flags & KNOWN != 0 {
                    start || owner.started <= 0
                } else {
                    self.flags & UNCAUGHT != 0 && self.occurred >= owner.started.saturating_sub(10_000).max(0)
                }
            }
            CURRENT_APP => false,
            9..=11 if self.kind == 1 => {
                // Pre-identity capture history can still acquire evidence by occurrence.
                if self.id().has_capture_session() {
                    matches(&self.id(), &owner.id()) & 1 != 0
                } else {
                    self.occurred >= owner.armed
                }
            }
            1..=3 => matches(&self.id(), &owner.id()) & 2 != 0,
            _ => false,
        }
    }
}

// Unique reference wins. When a legacy reference makes the set ambiguous,
// only a single exact match can save the mutation. No first-match fallback.
fn mutation(rows: &[Fact], target: &Fact) -> Option<usize> {
    let mut any = None;
    let mut exact = None;
    let mut ambiguous = false;
    for (index, row) in rows.iter().enumerate() {
        let matched = matches(&row.id(), &target.id());
        if matched & 2 == 0 {
            continue;
        }
        ambiguous |= any.replace(index).is_some();
        if matched & 4 != 0 && exact.replace(index).is_some() {
            return None;
        }
    }
    if ambiguous {
        exact
    } else {
        any
    }
}

fn merge(old: &Fact, new: &Fact) -> i32 {
    let replace = new.flags & KNOWN != 0 && old.flags & KNOWN == 0
        || new.flags & EVIDENCE != 0 && old.flags & EVIDENCE == 0;
    let mut policy = COMBINE;
    if replace {
        policy |= NEW_BASE;
    }
    if old.occurred <= new.occurred {
        policy |= KEEP_TIME;
    }
    if old.resumed > 0 {
        policy |= KEEP_RESUME;
    }
    if old.deleted() || old.ack > 0 {
        policy |= KEEP_ACK;
    }
    // A null description on an observed exit is conclusive, not a request
    // to resurrect the provisional detector's message.
    if replace || old.flags & (EVIDENCE | HAS_TEXT) == 0 {
        policy |= NEW_TEXT;
    }
    policy
}

fn admit(rows: &[Fact], new: &Fact, op: i32, limit: i64, order: &mut [i32]) -> Option<usize> {
    if limit <= 0 {
        return None;
    }
    let mut chosen = None;
    match op {
        APPEND => (),
        MERGE if rows.len() == 1 => chosen = Some(0),
        UPSERT | EXISTING_ONLY => {
            for (index, row) in rows.iter().enumerate() {
                if row.kind != new.kind {
                    continue;
                }
                let relation = matches(&row.id(), &new.id());
                if relation & 1 != 0 {
                    chosen = Some(index);
                    break;
                }
                if relation & 2 != 0 && chosen.is_none() {
                    chosen = Some(index);
                }
            }
            if chosen.is_none() && op == EXISTING_ONLY {
                return Some(0);
            }
        }
        _ => return None,
    }
    let n = rows.len() + usize::from(chosen.is_none());
    let order = order.get_mut(..n)?;
    let mut visible = 0;
    for (i, out) in order.iter_mut().enumerate() {
        *out = i as i32;
        if Some(i) == chosen {
            *out |= merge(&rows[i], new);
        }
        if !rows.get(i).unwrap_or(new).deleted() {
            visible += 1;
        }
    }
    // The usual input is already ordered except for one append or an
    // enriched timestamp. Stable insertion also repairs a legacy permutation.
    let time = |code: i32| {
        let i = (code & 0xffff) as usize;
        if code & COMBINE != 0 && code & KEEP_TIME == 0 {
            new.occurred
        } else {
            rows.get(i).unwrap_or(new).occurred
        }
    };
    for i in 1..n {
        let item = order[i];
        let at = time(item);
        if time(order[i - 1]) > at {
            let start = order[..i].partition_point(|&prior| time(prior) <= at);
            order.copy_within(start..i, start + 1);
            order[start] = item;
        }
    }
    // An enrichment is not a new admission; keep every existing owner.
    if chosen.is_some() || visible <= limit {
        return Some(n);
    }
    let mut keep = 0;
    for i in 0..n {
        let index = order[i] as usize;
        if visible > limit && !rows.get(index).unwrap_or(new).deleted() {
            visible -= 1;
        } else {
            order[keep] = order[i];
            keep += 1;
        }
    }
    Some(keep)
}

// Only the original v1 pending queue predates enqueue-before-detector. Its
// first rows are pending owners (kind = armed); the tail is the entire
// history (last four words = importance, PSS, RSS, detector/evidence bits).
// Return owner:card index pairs. Identity collisions are checked *before*
// filtering malformed evidence; a second match invalidates the first.
fn legacy_bounds(
    owners: &[Fact],
    count: usize,
    mut load: impl FnMut(usize, &mut [Fact]) -> Option<()>,
    order: &mut [i32; CAP + 1],
) -> Option<usize> {
    if owners.len() > MAX_CAPTURES || count > CAP {
        return None;
    }
    const UNSEEN: i32 = -1;
    const REJECT: i32 = -2;
    for (slot, owner) in order.iter_mut().zip(owners) {
        let duplicate = owners.iter().filter(|x| x.pid == owner.pid && x.armed == owner.armed).nth(1);
        *slot = if owner.kind == 1 && owner.started > 0 && duplicate.is_none() { UNSEEN } else { REJECT };
    }
    let mut packet = [Fact::default(); 16];
    for start in (0..count).step_by(packet.len()) {
        let n = (count - start).min(packet.len());
        load(start, &mut packet[..n])?;
        for (j, card) in packet[..n].iter().enumerate() {
            if card.kind != 1 {
                continue;
            }
            for (slot, owner) in order.iter_mut().zip(owners) {
                if card.pid != owner.pid || card.armed != owner.armed {
                    continue;
                }
                // The released detector clamped backwards clock samples to
                // arm time; equality cannot establish a last-known-dead bound.
                *slot = if *slot == UNSEEN && card.started == owner.started && card.occurred > owner.armed
                    && card.flags == 1 && card.observation == i64::from(i32::MIN)
                    && card.ack == -1 && card.resumed == -1
                {
                    (start + j) as i32
                } else {
                    REJECT
                };
            }
        }
    }
    let mut n = 0;
    for i in 0..owners.len() {
        if order[i] >= 0 {
            order[n] = ((i as i32) << 16) | order[i];
            n += 1;
        }
    }
    Some(n)
}

// Owner/target packets are streamed in small regions, never pinned across
// sorting, many-to-many identity matching or a Java re-entry.
fn plan(
    rows: &[Fact],
    op: i32,
    arg: i64,
    owners: usize,
    mut load: impl FnMut(usize, &mut [Fact]) -> Option<()>,
    order: &mut [i32; CAP + 1],
) -> Option<usize> {
    if op == LEGACY_BOUNDS {
        return legacy_bounds(rows, owners, load, order);
    }
    if rows.len() > CAP || rows.iter().any(|row| !(1..=3).contains(&row.kind)) {
        return None;
    }
    if (APPEND..=MERGE).contains(&op) {
        if owners != 1 {
            return None;
        }
        let mut input = [Fact::default()];
        load(0, &mut input)?;
        if !(1..=3).contains(&input[0].kind) {
            return None;
        }
        return admit(rows, &input[0], op, arg, order);
    }
    if !(RETAIN..=ALL_RECOVERIES).contains(&op) {
        return None;
    }
    let mut selected = [false; CAP];
    for (i, row) in rows.iter().enumerate() {
        selected[i] = match op {
            RETAIN => !row.deleted(),
            OPEN | ALL_RECOVERIES => row.recovering(),
            _ => false,
        };
    }
    let mut packet = [Fact::default(); 16];
    for offset in (0..owners).step_by(packet.len()) {
        let count = (owners - offset).min(packet.len());
        load(offset, &mut packet[..count])?;
        for owner in &packet[..count] {
            if !matches!(owner.kind, 1..=3 | 9..=11 | PENDING_APP | CURRENT_APP) {
                return None;
            }
            if op == MUTATE || op == RESUME && owner.kind & SESSION == 0 {
                if let Some(index) = mutation(rows, owner) {
                    selected[index] = true;
                }
                continue;
            }
            for (i, row) in rows.iter().enumerate() {
                match op {
                    RETAIN if !selected[i] => selected[i] = row.uncertain_owner(owner),
                    OPEN if selected[i] => selected[i] = matches(&row.id(), &owner.id()) & 1 == 0,
                    RESUME if !selected[i] => selected[i] = matches(&row.id(), &owner.id()) & 1 != 0,
                    DUPLICATE
                        if row.kind == 2
                            && row.pid == owner.pid
                            && row.flags & UNCAUGHT != 0
                            && (owner.started <= 0 || row.started <= 0 || owner.started == row.started) =>
                    {
                        let width = arg.max(0);
                        selected[i] = row.occurred >= owner.occurred.saturating_sub(width).max(0)
                            && row.occurred <= owner.occurred.saturating_add(width);
                    }
                    OBSERVATION if !row.deleted() && matches(&row.id(), &owner.id()) & 2 != 0 => {
                        if row.resumed == arg || row.resumed == 0 {
                            order[0] = i as i32;
                            return Some(1);
                        }
                        return Some(0);
                    }
                    _ => (),
                }
            }
        }
    }
    let mut count = 0;
    for (i, row) in rows.iter().enumerate() {
        if !selected[i] {
            continue;
        }
        if matches!(op, RESUME | ALL_RECOVERIES) && (!row.recovering() || row.occurred > arg) {
            continue;
        }
        order[count] = i as i32;
        count += 1;
    }
    Some(count)
}

unsafe fn history(env: Env, input: Object, size: i32, op: i32, arg: i64) -> Option<Object> {
    let jni = &**env;
    let n = usize::try_from(size).ok()?;
    if n > CAP || input.is_null() {
        return None;
    }
    let len = usize::try_from((jni.get_array_length)(env, input)).ok()?;
    if len % WORDS != 0 || len / WORDS < n {
        return None;
    }
    let load = |start: usize, dest: &mut [Fact]| {
        if !dest.is_empty() {
            (jni.get_long_region)(
                env,
                input,
                (start * WORDS) as i32,
                (dest.len() * WORDS) as i32,
                dest.as_mut_ptr().cast(),
            );
            if (jni.exception_check)(env) != 0 {
                return None;
            }
        }
        Some(())
    };
    let mut rows = [Fact::default(); CAP];
    load(0, &mut rows[..n])?;
    let mut order = [0; CAP + 1];
    let count = plan(
        &rows[..n],
        op,
        arg,
        len / WORDS - n,
        |i, b| load(n + i, b),
        &mut order,
    )?;
    let result = (jni.new_int_array)(env, count as i32);
    if result.is_null() {
        return None;
    }
    if count > 0 {
        (jni.set_int_region)(env, result, 0, count as i32, order.as_ptr());
    }
    Some(result)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_history(
    env: Env,
    _: Object,
    input: Object,
    size: i32,
    op: i32,
    arg: i64,
) -> Object {
    history(env, input, size, op, arg).unwrap_or(null_mut())
}

// Live failures and replay share one command. Unknown backing state never
// grants absence. A service teardown may publish but never disarm capture.
const INTERRUPT: i32 = 1;
const REPLAY: i32 = 2;
const SAVED: i32 = 4;
const PRESENT: i32 = 8;
const ARMED: i32 = 16;
const CURRENT: i32 = 32;
const ABSENT: i32 = 64;

const BUILD: i32 = 1;
const PUBLISH: i32 = 2;
const DISARM: i32 = 4;
const PROVE_ABSENCE: i32 = 8;
const UNAVAILABLE: i32 = 16;

fn outage(mode: i32, pid: i32, start: i64, arm: i64, expected: i32, birth: i64, stopped: i64) -> i32 {
    let interrupt = mode & INTERRUPT != 0;
    let saved = mode & SAVED != 0;
    if !interrupt && saved {
        return PUBLISH;
    }
    if mode & PRESENT == 0 {
        if mode & REPLAY == 0 {
            return 0;
        }
        if mode & ABSENT == 0 {
            return UNAVAILABLE;
        }
        return if interrupt { PROVE_ABSENCE } else { 0 };
    }
    let matches = mode & (CURRENT | ARMED) == CURRENT | ARMED
        && pid == expected
        && start == birth
        && arm >= start
        && arm <= stopped;
    if !matches {
        return if saved { PUBLISH } else { 0 };
    }
    PUBLISH | if saved { 0 } else { BUILD } | if interrupt { DISARM } else { 0 }
}

#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_outage(
    _: Env,
    _: Object,
    mode: i32,
    pid: i32,
    start: i64,
    arm: i64,
    expected: i32,
    birth: i64,
    stopped: i64,
) -> i32 {
    outage(mode, pid, start, arm, expected, birth, stopped)
}

// One publication episode per absolute history path. Failed writes always
// need one authoritative read; only a started publication may be replayed.
// Lower bits are live obligations; the high bit requests one external wake.
const REPLAY_TARGET: i32 = 1;
const NEED_READ: i32 = 2;
const WAKE: i32 = 4;
const WRITE_FAILED: i32 = 1;
const PUBLISHED: i32 = 2;
const READ: i32 = 3;
const PROCESS_READ: i32 = 4;
const KNOWN_STOP: i32 = 5;
const PRIOR_CAPTURE: i32 = 6;
const START_CAPTURE: i32 = 7;

fn barrier(event: i32, state: i32, proof: i32) -> i32 {
    match event {
        WRITE_FAILED => NEED_READ | (proof & REPLAY_TARGET) | if state & NEED_READ == 0 { WAKE } else { 0 },
        PUBLISHED => state & NEED_READ,
        READ => state & REPLAY_TARGET | if state & NEED_READ != 0 { WAKE } else { 0 },
        PROCESS_READ => {
            if proof & 3 != 0 {
                REPLAY_TARGET
            } else {
                0
            }
        }
        // Prior: same process stays armed; otherwise publish, first
        // preserving an enrichment owner on systems supporting ExitInfo.
        PRIOR_CAPTURE => match (proof, state) {
            (1, _) => 0,
            (0, 0) => 1,
            (0, 1) => 2,
            _ => -1,
        },
        // CaptureSessionStartDisposition: new, transparent, interrupted.
        START_CAPTURE => match (proof, state) {
            (0, _) => 0,
            (1, 1) => 1,
            (1, 0) => 2,
            _ => -1,
        },
        // Return steps from low nibble to high. Stop on the first success.
        // 1 = confirm absence, 2 = confirm disarmed, 3 = disarm,
        // 4 = restore or retain evidence. Only an owned current arm gets
        // disarm -> remove -> restore. A stale arm cannot enter this chain.
        KNOWN_STOP => match proof {
            0 => 1,
            1 => 2,
            3 => 0x413,
            _ => 0,
        },
        _ => 0,
    }
}

#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_barrier(
    _: Env,
    _: Object,
    event: i32,
    state: i32,
    proof: i32,
) -> i32 {
    barrier(event, state, proof)
}

// Valid on-disk arm clocks are strictly positive. A wall clock change
// alone is never reboot evidence, even when boot metadata is unavailable.
#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_restartedAt(
    _: Env, _: Object, armed: u8, boot: i32, now_boot: i32,
    arm_wall: i64, arm_elapsed: i64, wall: i64, elapsed: i64,
) -> i64 {
    let rebooted = if boot >= 0 && now_boot >= 0 { boot != now_boot } else { arm_elapsed > elapsed };
    if armed != 0 && rebooted { wall.wrapping_sub(elapsed).max(arm_wall) } else { 0 }
}

// Bounded Android IPC reply, normally one packet. Never retain or pin
// ApplicationExitInfo objects; first in binder order wins timestamp ties.
#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_exitSlot(
    env: Env, _: Object, pid: i32, from: i64, through: i64, capture: u8, input: Object,
) -> i32 {
    if input.is_null() || (capture != 0 && through <= 0) {
        return -1;
    }
    let jni = &**env;
    let len = (jni.get_array_length)(env, input);
    if len <= 0 || len % 2 != 0 {
        return -1;
    }
    let mut packet = [0_i64; 64];
    let mut best = -1;
    let mut earliest = through;
    for offset in (0..len as usize).step_by(packet.len()) {
        let n = (len as usize - offset).min(packet.len());
        (jni.get_long_region)(env, input, offset as i32, n as i32, packet.as_mut_ptr());
        if (jni.exception_check)(env) != 0 {
            return -1;
        }
        for (i, pair) in packet[..n].chunks_exact(2).enumerate() {
            let at = pair[1];
            if pair[0] == i64::from(pid) && (from..=earliest).contains(&at) && (best < 0 || at < earliest) {
                best = (offset / 2 + i) as i32;
                earliest = at;
            }
        }
    }
    best
}

// Shared offer for three ownership queues. Capture is fail-closed; process
// exit evidence alone may evict an older owner. For a live retry the third
// field is the exact JVM root/epoch/stop-marker equality witness, not a hash.
const PROCESS_QUEUE: i32 = 0;
const CAPTURE_QUEUE: i32 = 1;
const RETRY_QUEUE: i32 = 2;

fn offer(
    mode: i32,
    count: usize,
    owner: super::Owner,
    boundary: i64,
    mut load: impl FnMut(usize, &mut [super::Owner]) -> Option<()>,
) -> Option<i32> {
    if !(PROCESS_QUEUE..=RETRY_QUEUE).contains(&mode) || mode == PROCESS_QUEUE && count > super::KEEP_OWNERS {
        return None;
    }
    let mut oldest = (0, owner);
    let mut packet = [[0_i64; 3]; 16];
    for offset in (0..count).step_by(packet.len()) {
        let n = (count - offset).min(packet.len());
        load(offset, &mut packet[..n])?;
        for (j, row) in packet[..n].iter().enumerate() {
            // An exact duplicate must not rewrite the first deadline, even
            // an unknown legacy deadline or one in an already full queue.
            if *row == owner {
                return Some(0);
            }
            if mode == PROCESS_QUEUE && (offset + j == 0 || super::key(row) < super::key(&oldest.1)) {
                oldest = (offset + j, *row);
            }
        }
    }
    if mode == CAPTURE_QUEUE {
        if count >= MAX_CAPTURES {
            return Some(-1);
        }
        if boundary <= 0 {
            return Some(-2);
        }
    }
    if mode == PROCESS_QUEUE && count == super::KEEP_OWNERS {
        return Some(if super::key(&owner) > super::key(&oldest.1) {
            oldest.0 as i32 + 2
        } else {
            0
        });
    }
    Some(1)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_offer(
    env: Env,
    _: Object,
    mode: i32,
    existing: Object,
    pid: i32,
    started: i64,
    proof: i64,
    boundary: i64,
) -> i32 {
    let jni = &**env;
    if existing.is_null() {
        return -3;
    }
    let len = (jni.get_array_length)(env, existing);
    if len < 0 || len % 3 != 0 {
        return -3;
    }
    offer(
        mode,
        len as usize / 3,
        [i64::from(pid), started, proof],
        boundary,
        |start, rows| {
            (jni.get_long_region)(
                env,
                existing,
                (start * 3) as i32,
                (rows.len() * 3) as i32,
                rows.as_mut_ptr().cast(),
            );
            ((jni.exception_check)(env) == 0).then_some(())
        },
    )
    .unwrap_or(-3)
}

#[cfg(test)]
#[path = "../../test/rust/incident_plan_tests.rs"]
mod tests;
