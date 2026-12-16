//! Recorder lifecycle. Android retains the input objects, atomics and locks. No JNI
//! references or time sources are retained here, so a stale callback cannot mutate
//! a replacement input. Generation comparisons always use the full 64 bits.
use crate::jni::{Env, Object};

// Ingress is published only at ownership changes. The audio reader consults the
// published result, not JNI, on every read. Generic destruction may complete an
// admitted read; explicit Stop, loss of authority and storage failure revoke it.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_ingress"]
pub extern "system" fn ingress(
    _: Env,
    _: Object,
    destroying: u8,
    listening: u8,
    authority: u8,
    enabled: u8,
    blocked: u8,
) -> i32 {
    if listening == 0 || authority == 0 || enabled == 0 || blocked != 0 {
        0 // revoked
    } else if destroying != 0 {
        1 // drain
    } else {
        2 // live
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_adoptReader"]
pub extern "system" fn adopt_reader(
    _: Env,
    _: Object,
    requested: i64,
    current: i64,
    listening: u8,
    running: u8,
) -> i32 {
    match (requested == current && listening != 0, running != 0) {
        (false, _) => 0,    // Ignore
        (true, true) => 1,  // Adopt
        (true, false) => 2, // Restart
    }
}

// A reservation follows a continuous outage across input and destination changes.
// No timestamp, release, or continuity value is reserved as a sentinel.
#[repr(C)]
#[derive(Default)]
struct Restart {
    attempts: i64,
    observed_at: i64,
    continuity: i64,
    release: i64,
    bound: i64,
}

const _: () = assert!(core::mem::size_of::<Restart>() == 5 * core::mem::size_of::<i64>());

// The service intent lock serializes the five VM-owned words with the exact
// queued Input reference. No pins, native allocations or retained JNI handles.
unsafe fn restart(env: Env, state: Object, apply: impl FnOnce(&mut Restart) -> i32) -> i32 {
    let jni = &**env;
    if state.is_null() || (jni.get_array_length)(env, state) != 5 {
        return 0;
    }
    let mut r = Restart::default();
    (jni.get_long_region)(env, state, 0, 5, core::ptr::addr_of_mut!(r).cast());
    if (jni.exception_check)(env) != 0
        || !(0..=3).contains(&r.attempts)
        || !(0..=1).contains(&r.bound)
    {
        return 0;
    }
    let result = apply(&mut r);
    (jni.set_long_region)(env, state, 0, 5, core::ptr::addr_of!(r).cast());
    result
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_reserveRestart"]
pub unsafe extern "system" fn reserve_restart(
    env: Env,
    _: Object,
    state: Object,
    continuity: i64,
    observed_at: i64,
) -> i32 {
    restart(env, state, |r| {
        if r.attempts == 0 || r.continuity != continuity {
            *r = Restart {
                continuity,
                observed_at,
                ..Restart::default()
            };
        }
        if r.attempts == 3 {
            return 0; // DEAD_OBJECT without progress after the third replacement.
        }
        r.attempts += 1;
        r.attempts as i32
    })
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_publishRestart"]
pub unsafe extern "system" fn publish_restart(
    env: Env,
    _: Object,
    state: Object,
    same_input: u8,
    installed: u8,
    input_continuity: i64,
    release: i64,
    continuity: i64,
    ingress: i32,
) -> i32 {
    restart(env, state, |r| {
        if r.attempts == 0 {
            return 0;
        }
        // Stop/forced release revoke future reads, not accepted PCM. Bind only
        // on a successful queue install, and preserve proof until actual detach.
        let attached = same_input != 0 && r.bound != 0 && r.release == release;
        if r.continuity == input_continuity && (installed != 0 || attached) {
            r.bound = 1;
            r.release = release;
            2 // BOUND
        } else if r.continuity == continuity && ingress == 2 {
            r.bound = 0;
            1 // DETACH; a continuous reconfiguration retains its outage.
        } else {
            *r = Restart::default();
            0 // RETIRE
        }
    })
}

// Called after successful consumption, not at read return, and only during
// recovery. Neither startup, old drained PCM nor a poisoned epoch is progress.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_consumeRestart"]
pub unsafe extern "system" fn consume_restart(
    env: Env,
    _: Object,
    state: Object,
    same_input: u8,
    bytes: i32,
    epoch: i64,
    packet: i64,
    interrupted: i64,
) -> u8 {
    restart(env, state, |r| {
        if r.attempts != 0
            && r.bound != 0
            && same_input != 0
            && bytes > 0
            && r.release == epoch
            && r.continuity == packet
            && packet > interrupted
        {
            r.attempts = 0;
            r.bound = 0;
            1 // Return the original observation time in word 1 exactly once.
        } else {
            0
        }
    }) as u8
}

// Handoff changes durable intent and therefore needs exact ownership. Overflow
// after Stop may still reach the looping store but may never update intent.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_drainCurrent"]
pub extern "system" fn drain_current(
    _: Env,
    _: Object,
    continuity: i64,
    current_continuity: i64,
    command: i64,
    current_command: i64,
    release: i64,
    current_release: i64,
    owned: u8,
    listening: u8,
    enabled: u8,
) -> u8 {
    (continuity == current_continuity
        && command == current_command
        && release == current_release
        && owned != 0
        && listening != 0
        && enabled != 0) as u8
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_drainOverflow"]
pub extern "system" fn drain_overflow(
    _: Env,
    _: Object,
    authority: u8,
    owned: u8,
    epoch: i64,
    interrupted: i64,
    command: i64,
    current_command: i64,
    release: i64,
    current_release: i64,
    enabled: u8,
) -> u8 {
    (authority != 0
        && owned != 0
        && epoch > interrupted
        && (command != current_command || release != current_release || enabled == 0)) as u8
}

const DURABILITY_INTERVAL_NANOS: i64 = 1_000_000_000;

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_durabilityInterval"]
pub extern "system" fn durability_interval(_: Env, _: Object) -> i64 {
    DURABILITY_INTERVAL_NANOS
}

// Never enqueue more than once per second. The host still owns the in-flight CAS,
// including rollback on dispatch rejection. nanoTime is signed and may wrap.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_syncDue"]
pub extern "system" fn sync_due(
    _: Env,
    _: Object,
    destroying: u8,
    listening: u8,
    attached: u8,
    previous: i64,
    now: i64,
) -> u8 {
    (destroying == 0
        && listening != 0
        && attached != 0
        && (previous == 0 || now.wrapping_sub(previous) >= DURABILITY_INTERVAL_NANOS)) as u8
}

// A timed-out export must drop its foreground claim. Clear has no such claim;
// settle through the idle arbiter unless microphone ownership can be restored.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_restoreForeground"]
pub extern "system" fn restore_foreground(
    _: Env,
    _: Object,
    export_ended: u8,
    timed_out: u8,
    listening: u8,
    enabled: u8,
    blocked: u8,
) -> i32 {
    restoration(
        export_ended != 0,
        timed_out != 0,
        listening != 0,
        enabled != 0,
        blocked != 0,
    )
}

pub(crate) fn restoration(
    export_ended: bool,
    timed_out: bool,
    listening: bool,
    enabled: bool,
    blocked: bool,
) -> i32 {
    if export_ended && timed_out {
        1
    } else if listening && enabled && !blocked {
        2
    } else {
        0
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_automaticStop"]
pub extern "system" fn automatic_stop(
    _: Env,
    _: Object,
    destroying: u8,
    requested: i64,
    current: i64,
    listening: u8,
) -> u8 {
    (destroying == 0 && requested == current && listening != 0) as u8
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_stopDisposition"]
pub extern "system" fn stop_disposition(_: Env, _: Object, intent: u8, incident: u8) -> i32 {
    match (intent != 0, incident != 0) {
        (false, _) => 1,    // Intent persistence failed; never report known Stop.
        (true, false) => 2, // Stop accepted, incident reservation failed.
        (true, true) => 0,
    }
}

// Android supplies capability lists in platform preference order. The configured
// choice is always first, even when no longer advertised (-1 / packed 0xff).
// Only the probe callback touches Android. No materialized cross product, array
// pins, or retained JVM references; an exception must end probing immediately.
fn choices(count: i32, preferred: i32) -> impl Iterator<Item = i32> {
    core::iter::once(preferred).chain((0..count).filter(move |&index| index != preferred))
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_probeInputs"]
pub unsafe extern "system" fn probe_inputs(
    env: Env,
    _: Object,
    routes: i32,
    route: i32,
    sources: i32,
    source: i32,
    channels: i32,
    channel: i32,
    formats: i32,
    format: i32,
    probe: Object,
) -> u8 {
    let valid = |n: i32, pref: i32| (0..=255).contains(&n) && (-1..n).contains(&pref);
    if probe.is_null()
        || !valid(routes, route)
        || !valid(sources, source)
        || !valid(channels, channel)
        || !valid(formats, format)
        || channel < 0
        || format < 0
    {
        return 0;
    }
    let Some(test) = predicate(env, probe) else {
        return 0;
    };
    for r in choices(routes, route) {
        for s in choices(sources, source) {
            for c in choices(channels, channel) {
                for f in choices(formats, format) {
                    let key = i32::from_le_bytes([r as u8, s as u8, c as u8, f as u8]);
                    match test(key) {
                        Some(false) => continue,
                        Some(true) => return 1,
                        None => return 0, // Java exception
                    }
                }
            }
        }
    }
    0
}

// One accepted exact Stop supersedes older blocked toggles, not later taps.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_routeTap"]
pub extern "system" fn route_tap(_: Env, _: Object, tap: i64, last_stop: i64, exact: u8) -> i32 {
    if tap < last_stop {
        0
    } else if exact != 0 {
        2
    } else {
        1
    }
}

// A queued exact Stop is never reinterpreted as a toggle after a restart,
// superseding destination choice or physical input replacement.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_exactStop"]
pub extern "system" fn exact_stop(
    _: Env,
    _: Object,
    ready: u8,
    input_owned: u8,
    record_owned: u8,
    release: i64,
    current_release: i64,
    continuity: i64,
    current_continuity: i64,
    same_slot: u8,
    listening: u8,
    enabled: u8,
) -> u8 {
    (ready != 0
        && input_owned != 0
        && record_owned != 0
        && release == current_release
        && continuity == current_continuity
        && same_slot != 0
        && listening != 0
        && enabled != 0) as u8
}

// Post-configuration resolution. A failed writable-target check must go through
// the generation-guarded automatic Stop even when a command overtook the probe.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_openInput"]
pub extern "system" fn open_input(
    _: Env,
    _: Object,
    writable: u8,
    requested: i64,
    current: i64,
    destroying: u8,
    listening: u8,
) -> i32 {
    if writable == 0 {
        3
    }
    // Automatic Stop (validates the exact generation itself)
    else if destroying != 0 {
        0
    } else if requested == current {
        1
    }
    // Open
    else if listening != 0 {
        2
    }
    // Retry only after fresh durable intent confirmation
    else {
        0
    }
}

// Recovery follows continuous capture across destination changes. A vacant
// input slot still has a release generation, so null alone is not proof.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_recoveryCurrent"]
pub extern "system" fn recovery_current(
    _: Env,
    _: Object,
    destroying: u8,
    same_input: u8,
    release: i64,
    current_release: i64,
    continuity: i64,
    current_continuity: i64,
    listening: u8,
    enabled: u8,
) -> u8 {
    (destroying == 0
        && same_input != 0
        && release == current_release
        && continuity == current_continuity
        && listening != 0
        && enabled != 0) as u8
}

// The callback and method ID are local to one synchronous JNI frame. Never
// execute another effect after a Java exception, including rollback: Android
// exception policy lives in the effect itself, exactly as on the managed path.
pub(crate) unsafe fn predicate(env: Env, target: Object) -> Option<impl Fn(i32) -> Option<bool>> {
    if target.is_null() {
        return None;
    }
    let jni = &**env;
    let class = (jni.get_object_class)(env, target);
    if class.is_null() {
        return None;
    }
    // java.util.function.IntPredicate has a stable platform ABI on API 24+.
    let test = (jni.get_method_id)(env, class, c"test".as_ptr(), c"(I)Z".as_ptr());
    if test.is_null() {
        return None;
    }
    Some(move |code| {
        let value = crate::jni::Value { int: code };
        let ok = (jni.call_boolean_a)(env, target, test, &value);
        ((jni.exception_check)(env) == 0).then_some(ok != 0)
    })
}

const SELECT: i32 = 0;
const START: i32 = 1;
const STOP: i32 = 2;
const HANDOFF: i32 = 3;
// Ordered Android effects. Failure restores the exact raw preference pair,
// not a re-encoding of the previously decoded values.
const WRITE_SLOT: i32 = 1;
const WRITE_ENABLED: i32 = 2;
const WRITE_BOTH: i32 = 3;
const RESERVE_STOP: i32 = 4;
const ROLLBACK: i32 = 5;
// Positive results authorize publication. Zero rejects the command after a
// successful rollback. Negative results additionally require fail-closed pause.
const ACCEPT: i32 = 1;
const PUBLISH: i32 = 2;
const VERSION: i32 = 4;
const REPAIR: i32 = 8;
const COMMIT_LOST: i32 = -1;
const RESERVATION_LOST: i32 = -2;

fn intent_write(valid: bool, previous: bool, start: bool, stored: bool) -> i32 {
    if !valid || (start && (!previous || !stored)) {
        WRITE_BOTH
    } else if previous && !start {
        WRITE_ENABLED
    } else {
        0
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_intentWrites"]
pub extern "system" fn intent_writes(
    _: Env,
    _: Object,
    valid: u8,
    previous: u8,
    start: u8,
    stored: u8,
) -> u8 {
    (intent_write(valid != 0, previous != 0, start != 0, stored != 0) != 0) as u8
}

fn transact(
    kind: i32,
    valid: bool,
    previous: bool,
    stored: bool,
    active: bool,
    effect: impl Fn(i32) -> Option<bool>,
) -> Option<i32> {
    let (write, result) = match kind {
        SELECT | HANDOFF if valid => {
            // Explicit selection repairs an unstored destination even when
            // already active. Internal handoff only changes a different target.
            if active && (stored || kind == HANDOFF) {
                return Some(ACCEPT);
            }
            (
                if stored { 0 } else { WRITE_SLOT },
                ACCEPT | PUBLISH | VERSION,
            )
        }
        START => {
            let write = intent_write(valid, previous, true, stored);
            let publish = if write != 0 { PUBLISH } else { 0 };
            let bump = if write != 0 || !active { VERSION } else { 0 };
            (write, ACCEPT | publish | bump)
        }
        STOP => {
            let bump = if previous { VERSION } else { 0 };
            let repair = if valid { 0 } else { REPAIR };
            (
                intent_write(valid, previous, false, stored),
                ACCEPT | PUBLISH | bump | repair,
            )
        }
        _ => return Some(0),
    };
    if write != 0 && !effect(write)? {
        return Some(if effect(ROLLBACK)? { 0 } else { COMMIT_LOST });
    }
    // Even an idempotent Stop must reserve the completed-prefix drain. A failed
    // reservation cannot retire input ownership or publish disabled intent.
    if kind == STOP && !effect(RESERVE_STOP)? {
        return Some(if effect(ROLLBACK)? {
            0
        } else {
            RESERVATION_LOST
        });
    }
    Some(result)
}

// Post-commit effects in execution order, least-significant nibble first.
// No additional JNI calls or live native state during Android publication.
// Only the repaired, previously-enabled Stop can use all eight slots; its
// last effect is QUEUE_DRAIN (1), keeping every accepted plan positive.
fn listening_publication(start: bool, receipt: i32) -> i32 {
    if receipt <= 0 {
        return receipt;
    }
    const QUEUE_DRAIN: i32 = 1;
    const OWN_DRAIN: i32 = 2;
    const DURABLE: i32 = 3;
    const ACTIVATE: i32 = 4;
    const CLEAR_FAILURE: i32 = 5;
    const DISCONTINUE: i32 = 6;
    const VERSION_COMMAND: i32 = 7;
    const READ_COMMAND: i32 = 8;
    const ACCEPT_CONTROL: i32 = 9;
    const INGRESS: i32 = 10;

    let mut plan = 0;
    let mut offset = 0;
    let mut push = |effect: i32| {
        plan |= effect << offset;
        offset += 4;
    };
    if !start {
        push(OWN_DRAIN);
    }
    if receipt & PUBLISH != 0 {
        push(DURABLE);
    }
    if start {
        push(ACTIVATE);
    }
    if start || receipt & REPAIR != 0 {
        push(CLEAR_FAILURE);
    }
    if !start {
        push(DISCONTINUE);
    }
    if receipt & VERSION != 0 {
        push(VERSION_COMMAND);
    } else if start {
        push(READ_COMMAND);
    } // An idempotent Stop keeps the generation sampled before reservation.
    push(ACCEPT_CONTROL);
    push(INGRESS);
    if !start {
        push(QUEUE_DRAIN);
    }
    plan
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_commitIntent"]
pub unsafe extern "system" fn commit_intent(
    env: Env,
    _: Object,
    kind: i32,
    valid: u8,
    previous: u8,
    stored: u8,
    active: u8,
    callback: Object,
) -> i32 {
    let Some(effect) = predicate(env, callback) else {
        return 0;
    };
    // A legacy library rejects the new modes before writing preferences.
    let command = match kind {
        5 => START,
        6 => STOP,
        _ => kind,
    };
    let result = transact(
        command,
        valid != 0,
        previous != 0,
        stored != 0,
        active != 0,
        effect,
    )
    .unwrap_or(0);
    if kind == command { result } else { listening_publication(command == START, result) }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_needsStopEvidence"]
pub extern "system" fn needs_stop_evidence(
    _: Env,
    _: Object,
    live: u8,
    packets: i32,
    blocked: u8,
    gate: u8,
    epoch: i64,
    interrupted: i64,
) -> u8 {
    (live != 0 || (packets > 0 && blocked == 0) || (gate != 0 && epoch > interrupted)) as u8
}

// Cold microphone acquisition only. Each effect runs synchronously on the
// writer, never on the hot reader. Java checks identity and performs an
// ownership-sensitive assignment in one critical section. Rust never holds
// a lock, VM pin, or reference across another invocation.
#[repr(i32)]
#[derive(Clone, Copy)]
pub(crate) enum InputEffect {
    Seal,
    Current,
    Release,
    Prepare,
    Create,
    Install,
    Discard,
    Initialized,
    Start,
    Recording,
    Arm,
    Ready,
    Queue,
    Activate,
    PendingStop,
    SealStop,
    RetireStop,
    Configure,
    SelectTarget,
    PublishReady,
    Writable,
    SampleGeneration,
    Pause,
    RetryAllowed,
    Retry,
    Trim,
}

const RETIRED: i32 = 0;
const STARTED: i32 = 1;
const INVALID_INPUT: i32 = 2;

fn launch(recovery: bool, effect: impl Fn(InputEffect) -> Option<bool>) -> Option<i32> {
    use InputEffect::*;
    if recovery {
        // A seal can commit a One-shot -> Looping handoff. Revalidate exact
        // continuity, not the destination command version, before and after release.
        effect(Seal)?;
        if !effect(Current)? || !effect(Release)? || !effect(Current)? {
            return Some(RETIRED);
        }
    }
    let created = effect(Create)?;
    if recovery && !created {
        return Some(INVALID_INPUT);
    }
    if !effect(Install)? {
        // Never clear a replacement by releasing an input we failed to install.
        effect(Discard)?;
        return Some(RETIRED);
    }
    // Initial acquisition also publishes a null result before checking whether
    // the command was superseded. Recovery checks initialization first.
    if !recovery && !effect(Current)? {
        effect(Release)?;
        return Some(RETIRED);
    }
    if !created || !effect(Initialized)? {
        return Some(INVALID_INPUT);
    }
    if recovery && !effect(Current)? {
        effect(Release)?;
        return Some(RETIRED);
    }
    // Up to 4.6 MB of PCM staging is unnecessary for a failed probe or a
    // superseded start. Allocate after the native input exists, before start,
    // and recheck the exact owner across this potentially lengthy allocation.
    if !effect(Prepare)? {
        return Some(RETIRED);
    }
    if !effect(Current)? {
        effect(Release)?;
        return Some(RETIRED);
    }
    if !effect(Start)? {
        return Some(RETIRED);
    }
    if !effect(Current)? {
        effect(Release)?;
        return Some(RETIRED);
    }
    if !effect(Recording)? {
        return Some(INVALID_INPUT);
    }
    if !effect(Arm)? || !effect(Ready)? {
        // On ordinary Start the owning Stop/persistence cleanup retires the slot.
        if recovery {
            effect(Release)?;
        }
        return Some(RETIRED);
    }
    if !effect(Queue)? {
        return Some(RETIRED);
    }
    effect(Activate)?;
    Some(STARTED)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_launchInput"]
pub unsafe extern "system" fn launch_input(
    env: Env,
    _: Object,
    recovery: u8,
    callback: Object,
) -> i32 {
    let Some(effect) = predicate(env, callback) else {
        return RETIRED;
    };
    launch(recovery != 0, |op| effect(op as i32)).unwrap_or(RETIRED)
}

// Shared cold path for public controls and automatic buffer handoffs. This is
// synchronous under the service intent monitor. The commit callback may reenter;
// sample recording state during publication, not at admission. Effects 1..5 are
// preference/Stop operations; 6..15 are the existing session receipt opcodes +5.
const SESSION_BASE: i32 = 5;
const VERSION_COMMAND: i32 = SESSION_BASE + 7;
const READ_COMMAND: i32 = SESSION_BASE + 8;
const INGRESS: i32 = SESSION_BASE + 10;
const SELECT_SLOT: i32 = 16;
const HANDOFF_SLOT: i32 = 17;
const MARK_HANDOFF: i32 = 18;
const ACCEPT_SELECTION: i32 = 19;
const REFRESH: i32 = 2;
const ADOPT: i32 = 3;
const BEGIN: i32 = 4;

pub(crate) fn transition(
    kind: i32,
    valid: bool,
    previous: bool,
    stored: bool,
    active: bool,
    effect: impl Fn(i32) -> Option<bool>,
) -> Option<i32> {
    if !matches!(kind, SELECT | START | STOP | HANDOFF) || (!valid && matches!(kind, SELECT | HANDOFF)) {
        return Some(0);
    }
    let receipt = transact(kind, valid, previous, stored, active, &effect)?;
    if receipt <= 0 {
        // A rejected handoff never republishes ingress. Explicit failures do,
        // including a rollback that just revoked durable intent authority.
        if kind != HANDOFF {
            effect(INGRESS)?;
        }
        return Some(receipt);
    }
    if kind == START || kind == STOP {
        let mut plan = listening_publication(kind == START, receipt);
        while plan != 0 {
            effect(SESSION_BASE + (plan & 15))?;
            plan >>= 4;
        }
        return Some(if kind == START { BEGIN } else { ACCEPT });
    }
    let changed = receipt & PUBLISH != 0;
    let live = if !changed {
        if kind == SELECT {
            effect(READ_COMMAND)?;
        }
        false
    } else if kind == SELECT {
        effect(SELECT_SLOT)?
    } else {
        effect(HANDOFF_SLOT)?
    };
    // Explicit selection versions even an idle repair; a fallback only
    // versions live capture. Publish the marker before unlocking in both cases.
    if changed && (kind == SELECT || live) {
        effect(VERSION_COMMAND)?;
    }
    if live {
        effect(MARK_HANDOFF)?;
    }
    if kind == SELECT {
        effect(ACCEPT_SELECTION)?;
    }
    if changed || kind == SELECT {
        effect(INGRESS)?;
    }
    Some(if live { ADOPT } else if changed { REFRESH } else { ACCEPT })
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_transition"]
pub unsafe extern "system" fn capture_transition(
    env: Env,
    _: Object,
    kind: i32,
    valid: u8,
    previous: u8,
    stored: u8,
    active: u8,
    callback: Object,
) -> i32 {
    let Some(effect) = predicate(env, callback) else { return 0 };
    transition(kind, valid != 0, previous != 0, stored != 0, active != 0, effect).unwrap_or(0)
}

// Automatic Stop and fatal input failure have intentionally different
// rollback semantics. A failed automatic Stop preserves intent but blocks
// persistence; a fatal Stop always disables this instance and revokes its
// authority even after successfully repairing the process-local preference map.
#[repr(i32)]
#[derive(Clone, Copy)]
pub(crate) enum Terminal {
    Commit,
    Rollback,
    BlockPersistence,
    RevokeAuthority,
    Reserve,
    OwnDrain,
    Disable,
    NoticeCleared,
    NoticeRetained,
    Dismiss,
    Publish,
    LostIntent,
    LostMarker,
}

pub(crate) fn terminate(full: bool, effect: impl Fn(Terminal) -> Option<bool>) -> Option<i32> {
    use Terminal::*;
    let committed = effect(Commit)?;
    if !committed {
        effect(Rollback)?;
        effect(if full { BlockPersistence } else { RevokeAuthority })?;
    }
    let reserved = full && committed && effect(Reserve)?;
    if reserved {
        effect(OwnDrain)?;
    }
    if committed || !full {
        effect(Disable)?;
    }
    // A failed commit still reports the reason, but never dismisses a notice.
    if !effect(if committed { NoticeCleared } else { NoticeRetained })? && committed {
        effect(Dismiss)?;
    }
    effect(Publish)?;
    if full && !reserved {
        effect(if committed { LostMarker } else { LostIntent })?;
    }
    Some(if !committed { 1 } else if full && !reserved { 2 } else { 0 })
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_terminalStop"]
pub unsafe extern "system" fn terminal_stop(env: Env, _: Object, full: u8, callback: Object) -> i32 {
    let Some(effect) = predicate(env, callback) else { return 1 };
    terminate(full != 0, |op| effect(op as i32)).unwrap_or(1)
}

// An ordinary Start must retire the exact old pending Stop *before* probing
// hardware or arming a new session. DEAD_OBJECT recovery instead retains the
// existing configuration and follows the continuity checks in launch().
pub(crate) fn start_input(recovery: bool, effect: impl Fn(InputEffect) -> Option<bool>) -> Option<i32> {
    use InputEffect::*;
    if !recovery {
        if (effect(PendingStop)? && !effect(SealStop)?) || !effect(RetireStop)? || !effect(Ready)? {
            return Some(RETIRED);
        }
        if !effect(Configure)? || !effect(Current)? || !effect(SelectTarget)? || !effect(PublishReady)? {
            return Some(RETIRED);
        }
        let writable = effect(Writable)?;
        // Selection may have advanced the generation. A full destination
        // still requires the generation-checked automatic Stop rather than retry.
        let current = effect(SampleGeneration)?;
        if !writable {
            effect(Pause)?;
            return Some(RETIRED);
        }
        if !current {
            if effect(RetryAllowed)? {
                effect(Retry)?;
            }
            return Some(RETIRED);
        }
        effect(Trim)?;
    }
    launch(recovery, effect)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_startInput"]
pub unsafe extern "system" fn start_input_jni(env: Env, _: Object, recovery: u8, callback: Object) -> i32 {
    let Some(effect) = predicate(env, callback) else { return RETIRED };
    start_input(recovery != 0, |op| effect(op as i32)).unwrap_or(RETIRED)
}

// UI commands own terminal feedback; an obsolete tile must refresh its
// projection instead. Both use the same ordering for blocked versus exact Stop.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_tapRoute"]
pub extern "system" fn tap_route(env: Env, obj: Object, tap: i64, last_stop: i64, exact: u8, tile: u8) -> i32 {
    route_tap(env, obj, tap, last_stop, exact) + if tile == 0 { 0 } else { 3 }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_configurationRetry"]
pub extern "system" fn configuration_retry(
    _: Env, _: Object, unavailable: u8, blocked: u8, admitted: u8,
    pending: u8, listening: u8, closing: u8, other: u8,
) -> u8 {
    (unavailable != 0 && blocked != 0 && admitted != 0 &&
        pending | listening | closing | other == 0) as u8
}

// Locked, cold lifecycle transitions. Compare both complete epochs: a
// redundant explicit Start may preserve the command but replace its admission.
// Successful submission and deferred admission never renew the retry budget.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_foregroundStep"]
pub extern "system" fn foreground_step(
    _: Env, _: Object, event: i32, phase: i32, closing: u8, enabled: u8, timeout: u8,
    storage_failed: u8, focused: u8, expected: i64, current: i64, ticket: i64, live_ticket: i64,
) -> i32 {
    if closing != 0 || expected != current || ticket != live_ticket || !(0..8).contains(&phase) {
        return -1;
    }
    let table = &crate::capture_policy::REVERB_CAPTURE_LIFETIME;
    let key = (enabled != 0) as usize | ((phase & 4) as usize >> 1)
        | (((timeout != 0) as usize) << 2) | (((storage_failed != 0) as usize) << 3)
        | (((focused != 0) as usize) << 5) | (((phase & 3 == 1) as usize) << 6);
    match event {
        0 if table[key] & 1 != 0 => phase, // submit or adopt
        1 if table[key] & 4 != 0 => table[160 + phase as usize] as i32, // focus retry
        2 => table[(if focused == 0 { 144 } else { 152 }) + phase as usize] as i32, // denied
        _ => -1,
    }
}

// Only failure to transfer permits synchronous close. No timeout, interruption
// or pending completion ever transfers ownership back from the writer.
pub(crate) fn shutdown(
    initialized: bool, writer: bool, ready: bool, listening: bool, attached: bool,
    effect: impl Fn(i32) -> Option<bool>,
) -> Option<i32> {
    if !initialized {
        return Some(0); // early shutdown
    }
    if !effect(0)? {
        return Some(2); // post refused
    }
    if !writer && ready && (listening || attached) && !effect(3)? {
        effect(-1)?; // unblock native read; keep in-flight PCM ownership
        if !effect(1)? {
            effect(-2)?; // diagnostics only
        }
    }
    Some(1)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_shutdown"]
pub unsafe extern "system" fn shutdown_jni(
    env: Env, _: Object, initialized: u8, writer: u8, ready: u8,
    listening: u8, attached: u8, callback: Object,
) -> i32 {
    let Some(effect) = predicate(env, callback) else { return 1 };
    shutdown(initialized != 0, writer != 0, ready != 0, listening != 0, attached != 0, effect).unwrap_or(1)
}

// A Stop episode owns evidence separately from its async drain ticket. A
// failed seal may retain evidence, while replacement work revokes only the
// matching ticket. References, lock ownership and finally stay in Android.
#[repr(i32)]
pub(crate) enum StopEffect {
    HasEpisode, Sample, Armed, MissingEvidence, PublishEvidence,
    Drained, CommitEvidence, DropEvidence, SyncFailed, Reading, Watchdog,
    ClaimDrain, DrainPosted, PostDrain, Destroying, OwnsDrain, SampleInput,
    Enabled, PublishStopped, DrainIo, DropDrain, RestartCurrent, SampleDrain,
    RequireNoEvidence, RetireDrain, SampleRecord, WatchdogStop, ClaimForcedRelease,
    RevokeForcedRelease, PublishVacancy,
}

pub(crate) fn stop_episode(episode: i32, effect: impl Fn(StopEffect) -> Option<bool>) -> Option<bool> {
    use StopEffect::*;
    match episode {
        0 => {
            if !effect(HasEpisode)? {
                effect(Sample)?;
                if !effect(Armed)? {
                    effect(MissingEvidence)?;
                    return Some(false);
                }
                effect(PublishEvidence)?;
            }
        }
        1 => {
            if effect(Drained)? {
                if !effect(CommitEvidence)? {
                    effect(SyncFailed)?;
                    return Some(false);
                }
                effect(DropEvidence)?;
            }
        }
        2 => {
            if effect(Reading)? {
                effect(Watchdog)?;
            }
            if effect(ClaimDrain)? && !effect(DrainPosted)? {
                effect(PostDrain)?;
            }
        }
        3 => {
            if !effect(Destroying)? && effect(OwnsDrain)? && effect(SampleInput)? {
                if !effect(Enabled)? {
                    effect(PublishStopped)?;
                }
                effect(DrainIo)?;
            }
        }
        4 => {
            if !effect(OwnsDrain)? {
                return Some(false);
            }
            effect(DropDrain)?;
        }
        5 => {
            if effect(Destroying)? || !effect(RestartCurrent)? {
                return Some(false);
            }
            if effect(SampleDrain)? {
                effect(RequireNoEvidence)?;
                effect(RetireDrain)?;
            }
        }
        6 => {
            effect(SampleRecord)?;
            if effect(WatchdogStop)? {
                if !effect(ClaimForcedRelease)? {
                    return Some(false);
                }
            } else {
                effect(RevokeForcedRelease)?;
            }
            effect(PublishVacancy)?;
        }
        _ => return None,
    }
    Some(true)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_stopEpisode"]
unsafe extern "system" fn stop_episode_jni(env: Env, _: Object, episode: i32, effects: Object) -> u8 {
    u8::from(
        predicate(env, effects)
            .and_then(|call| stop_episode(episode, |step| call(step as i32)))
            .unwrap_or(false),
    )
}
