//! Pin publication owns authority transitions, never raw descriptors or locks.
//! An unsuccessful publication leaves durable pending evidence for recovery.
use crate::jni::{Env, Object, Value};

#[repr(i32)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Effect {
    CheckOldObjects, Claim, WriteOwned, Unregister, CheckNewObjects, LastAuthority, ForceRefs, ForceStore, ForceChunks,
    BatchAuthority, InvalidateMembership, EnsureRefs, MarkerAbsent, PendingUnowned, CreatePending, IdentifyPending,
    OpenPending, BindPendingFd, EmptyPending, InstallOwner, CloseFailedClaim,
    WriteBytes, ForceFile, ProveWritten, Commit,
    Rename, ProvePublished,
    InSealedLease, QueuedDurable, PublishJob, AdmissionOwnership, AbandonReserved, ReportOwned,
    ResolveRequest, Reserve, Link, PinsDurable, WriteQueue,
    RootMissing, CreateRoot, RootIdentity, ForceParent, CheckCapacity, ResolveDirectory, ExclusiveMkdir, ReturnReservation, ForceRoot,
    CheckReservationPath, CheckReservationRoot, CheckReservationDirectory, CheckEmpty,
    RepeatDirectoryIdentity, RepeatRootIdentity, RemoveDirectory,
}

fn run(kind: i32, mut call: impl FnMut(Effect) -> Option<i32>) -> Option<bool> {
    use Effect::*;
    // None is a pending JVM exception, not a negative observation. It is
    // forbidden to call back into Java while that exception remains pending.
    fn all(call: &mut impl FnMut(Effect) -> Option<i32>, order: &[Effect]) -> Option<bool> {
        for &op in order {
            if call(op)? < 0 { return Some(false); }
        }
        Some(true)
    }
    match kind {
        0 => {
            if !all(&mut call, &[CheckOldObjects, Claim])? { return Some(false); }
            let written = all(&mut call, &[WriteOwned])?;
            let unregistered = all(&mut call, &[Unregister])?;
            if !written || !unregistered { return Some(false); }
            all(&mut call, &[CheckNewObjects, LastAuthority, ForceRefs, ForceStore, ForceChunks])
        }
        1 => {
            if !all(&mut call, &[BatchAuthority, InvalidateMembership, EnsureRefs, MarkerAbsent, PendingUnowned,
                CreatePending, IdentifyPending, OpenPending])? { return Some(false); }
            if all(&mut call, &[BindPendingFd, EmptyPending, InstallOwner])? { return Some(true); }
            // Close only the newly-open descriptor; never delete or adopt an
            // existing/pending filesystem entry as cleanup authority.
            call(CloseFailedClaim)?;
            Some(false)
        }
        2 => all(&mut call, &[WriteBytes, ForceFile, ProveWritten, Commit]),
        3 => all(&mut call, &[MarkerAbsent, Rename, ProvePublished, BatchAuthority]),
        4 => {
            if all(&mut call, &[InSealedLease, QueuedDurable, PublishJob])? { return Some(true); }
            // A durable PINNING/QUEUED record is recovery authority, never an
            // empty reservation. Cleanup dispatch uses the latest exact owner.
            match call(AdmissionOwnership)? {
                1 => { call(AbandonReserved)?; }
                2 => { call(ReportOwned)?; }
                0 => (),
                _ => return None,
            }
            Some(false)
        }
        5 => all(&mut call, &[ResolveRequest, Reserve, Link, PinsDurable, WriteQueue]),
        6 => {
            let missing = call(RootMissing)?;
            if missing < 0 { return Some(false); }
            if missing != 0 && !all(&mut call, &[CreateRoot, ForceParent])? { return Some(false); }
            all(&mut call, &[RootIdentity, ForceParent, CheckCapacity, ResolveDirectory, ExclusiveMkdir,
                ReturnReservation, ForceRoot])
        }
        7 => all(&mut call, &[CheckReservationPath, CheckReservationRoot, CheckReservationDirectory, CheckEmpty,
            RepeatDirectoryIdentity, RepeatRootIdentity, RemoveDirectory, ForceRoot]),
        _ => None,
    }
}

#[export_name = "Java_app_smallthingz_reverb_DurablePinProgram_runProgram"]
unsafe extern "system" fn run_program(env: Env, _: Object, kind: i32, callback: Object) -> u8 {
    if callback.is_null() { return 0; }
    let j = &**env;
    let class = (j.get_object_class)(env, callback);
    if class.is_null() { return 0; }
    let method = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(I)I".as_ptr());
    (j.delete_local_ref)(env, class);
    if method.is_null() { return 0; }
    u8::from(run(kind, |op| {
        let out = (j.call_int_a)(env, callback, method, &Value { int: op as i32 });
        ((j.exception_check)(env) == 0).then_some(out)
    }) == Some(true))
}

#[cfg(test)]
mod tests {
    use super::*;
    use Effect::*;

    #[test]
    fn batch_force_order_and_unregistration_are_exact_at_every_failure() {
        const ORDER: &[Effect] = &[CheckOldObjects, Claim, WriteOwned, Unregister, CheckNewObjects,
            LastAuthority, ForceRefs, ForceStore, ForceChunks];
        for i in 0..=ORDER.len() {
            let mut trace = Vec::new();
            let result = run(0, |effect| {
                trace.push(effect);
                Some(if ORDER.get(i) == Some(&effect) { -1 } else { 1 })
            });
            assert_eq!(result, Some(i == ORDER.len()));
            let expected = match ORDER.get(i) {
                Some(WriteOwned) => &ORDER[..4], // close/use ended before this unregister
                Some(_) => &ORDER[..=i],
                None => ORDER,
            };
            assert_eq!(trace, expected);
        }
    }

    #[test]
    fn claim_cleanup_is_not_armed_by_a_conflicting_or_unopened_path() {
        const ORDER: &[Effect] = &[BatchAuthority, InvalidateMembership, EnsureRefs, MarkerAbsent, PendingUnowned,
            CreatePending, IdentifyPending, OpenPending, BindPendingFd, EmptyPending, InstallOwner];
        for i in 0..=ORDER.len() {
            let mut trace = Vec::new();
            let result = run(1, |effect| {
                trace.push(effect);
                Some(if ORDER.get(i) == Some(&effect) { -1 } else { 1 })
            });
            assert_eq!(result, Some(i == ORDER.len()));
            let mut expected = ORDER[..(i + 1).min(ORDER.len())].to_vec();
            if (8..ORDER.len()).contains(&i) { expected.push(CloseFailedClaim); }
            assert_eq!(trace, expected);
        }
    }

    #[test]
    fn failed_admission_keeps_the_exact_ownership_and_does_not_touch_pending_exception() {
        let mut trace = Vec::new();
        for failure in [InSealedLease, QueuedDurable, PublishJob] {
            for (ownership, cleanup) in [(0, None), (1, Some(AbandonReserved)), (2, Some(ReportOwned))] {
                trace.clear();
                assert_eq!(run(4, |effect| {
                    trace.push(effect);
                    Some(if effect == failure { -1 } else if effect == AdmissionOwnership { ownership } else { 1 })
                }), Some(false));
                let order = [InSealedLease, QueuedDurable, PublishJob];
                let inclusive = order.iter().position(|&it| it == failure).unwrap();
                let mut expected = order[..=inclusive].to_vec();
                expected.push(AdmissionOwnership);
                expected.extend(cleanup);
                assert_eq!(trace, expected);
            }
            trace.clear();
            assert_eq!(run(4, |effect| {
                trace.push(effect);
                (effect != failure).then_some(1)
            }), None);
            assert_eq!(trace.last(), Some(&failure));
        }
    }

    #[test]
    fn reservation_publishes_exclusive_proof_before_force_and_rechecks_before_delete() {
        for missing in [false, true] {
            let mut trace = Vec::new();
            assert_eq!(run(6, |op| { trace.push(op); Some(if op == RootMissing { i32::from(missing) } else { 0 }) }), Some(true));
            let mut expected = vec![RootMissing];
            if missing { expected.extend([CreateRoot, ForceParent]); }
            expected.extend([RootIdentity, ForceParent, CheckCapacity, ResolveDirectory, ExclusiveMkdir,
                ReturnReservation, ForceRoot]);
            assert_eq!(trace, expected);
        }
        let order = [CheckReservationPath, CheckReservationRoot, CheckReservationDirectory, CheckEmpty,
            RepeatDirectoryIdentity, RepeatRootIdentity, RemoveDirectory, ForceRoot];
        for i in 0..=order.len() {
            let mut trace = Vec::new();
            assert_eq!(run(7, |op| { trace.push(op); Some(if order.get(i) == Some(&op) { -1 } else { 1 }) }),
                Some(i == order.len()));
            assert_eq!(trace, &order[..(i + 1).min(order.len())]);
        }
    }

    #[test]
    fn sealed_write_and_rename_have_no_fallthrough_after_each_fault() {
        let paths: &[(i32, &[Effect])] = &[
            (2, &[WriteBytes, ForceFile, ProveWritten, Commit]),
            (3, &[MarkerAbsent, Rename, ProvePublished, BatchAuthority]),
            (5, &[ResolveRequest, Reserve, Link, PinsDurable, WriteQueue]),
        ];
        for &(kind, order) in paths {
            for i in 0..=order.len() {
                let mut trace = Vec::new();
                assert_eq!(run(kind, |op| { trace.push(op); Some(if order.get(i) == Some(&op) { -1 } else { 1 }) }),
                    Some(i == order.len()));
                assert_eq!(trace, &order[..(i + 1).min(order.len())]);
            }
        }
    }
}
