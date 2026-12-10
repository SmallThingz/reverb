mod support;
use support::*;

use reverb_core::preferences::{
    BufferSlot::{Looping, OneShot}, CaptureIntent, CaptureIntentChange as Change, PrefKey,
    PrefKey::{AUDIO_MEMORY_ENABLED, CAPTURE_BUFFER_SLOT, THEME_MODE}, PrefValue,
    PreferenceChanges, PreferenceMap,
};
use std::{cell::Cell, io, sync::Barrier};

fn raw_intent(enabled: bool, slot: PrefValue) -> PreferenceMap {
    [(AUDIO_MEMORY_ENABLED, PrefValue::Boolean(enabled)), (CAPTURE_BUFFER_SLOT, slot),
        (THEME_MODE, PrefValue::Int(2))].into()
}

fn intent(enabled: bool, slot: reverb_core::preferences::BufferSlot) -> CaptureIntent {
    CaptureIntent { enabled, slot: Some(slot) }
}

fn pair(raw: &PreferenceMap) -> PreferenceChanges {
    [AUDIO_MEMORY_ENABLED, CAPTURE_BUFFER_SLOT].into_iter()
        .map(|key| (key, raw.get(&key).cloned())).collect()
}

#[test]
fn stale_and_missing_fences_reject_before_read_write_or_reservation() {
    let (_dir, backend, recorder) = prefs(raw_intent(false, PrefValue::Int(Looping.code())));
    let old = recorder.capture_fence().unwrap().0;
    let winner = recorder.change_capture_intent(Some(old), Change::Start(OneShot))
        .unwrap().unwrap();
    assert!(winner.0 > old);
    assert!(!recorder.capture_intent_is_current(old).unwrap());
    let raw = backend.raw();
    let writes = backend.commits();
    backend.fail_snapshot_once();
    for change in [Change::Start(Looping), Change::Select(Looping), Change::FatalStop(Looping)] {
        assert_eq!(recorder.change_capture_intent(Some(old), change).unwrap(), None);
        assert!(recorder.change_capture_intent(None, change).is_err());
    }
    assert!(recorder.reserve_capture_stop::<()>(Some(old), OneShot,
        |_| panic!("stale Stop reserved evidence")).unwrap().is_none());
    assert!(recorder.reserve_capture_stop::<()>(None, OneShot,
        |_| panic!("unfenced Stop reserved evidence")).is_err());
    assert_eq!(backend.commits(), writes);
    assert_eq!(backend.raw(), raw);
    // The queued read failure survives every rejected operation above.
    assert!(recorder.change_capture_intent(Some(winner.0), Change::Select(Looping)).is_err());
    assert_eq!(recorder.capture_intent().unwrap(), winner);
    assert_eq!(backend.commits(), writes);
    assert!(backend.applies().is_empty());
}

#[test]
fn concurrent_commands_with_one_fence_have_one_winner() {
    let (_dir, backend, recorder) = prefs(PreferenceMap::new());
    let old = recorder.capture_fence().unwrap().0;
    let barrier = Barrier::new(2);
    let results = std::thread::scope(|scope| {
        let first = scope.spawn(|| {
            barrier.wait();
            recorder.change_capture_intent(Some(old), Change::Start(OneShot))
        });
        let second = scope.spawn(|| {
            barrier.wait();
            recorder.change_capture_intent(Some(old), Change::Start(Looping))
        });
        [first.join().unwrap().unwrap(), second.join().unwrap().unwrap()]
    });
    assert_eq!(results.iter().filter(|result| result.is_some()).count(), 1);
    let winner = results.into_iter().flatten().next().unwrap();
    assert_eq!(recorder.capture_intent().unwrap(), winner);
    assert_eq!(CaptureIntent::decode(&backend.raw()).unwrap(), winner.1);
    assert_eq!(backend.commits().len(), 1);
    assert!(backend.applies().is_empty());
}

#[test]
fn successful_noops_keep_raw_legacy_values_and_revision() {
    let raw = raw_intent(true, PrefValue::String("LOOPING".into()));
    let (_dir, backend, recorder) = prefs(raw.clone());
    let before = recorder.capture_intent().unwrap();
    for change in [Change::Start(Looping), Change::Select(Looping)] {
        assert_eq!(recorder.change_capture_intent(Some(before.0), change).unwrap(), Some(before));
    }
    assert_eq!(backend.raw(), raw);
    assert!(backend.commits().is_empty());

    let raw = raw_intent(false, PrefValue::String("LOOPING".into()));
    let (_dir, backend, recorder) = prefs(raw.clone());
    let before = recorder.capture_intent().unwrap();
    let calls = Cell::new(0);
    let reserved = recorder.reserve_capture_stop(Some(before.0), OneShot, |stopped| {
        calls.set(calls.get() + 1);
        assert_eq!(stopped, before.1);
        assert_eq!(backend.raw(), raw);
        Ok(stopped)
    }).unwrap().unwrap();
    assert_eq!(reserved, (before.0, before.1, before.1));
    assert_eq!(calls.get(), 1);
    assert_eq!(recorder.capture_intent().unwrap(), before);
    assert!(backend.commits().is_empty());
}

#[test]
fn rejected_noop_stop_restores_pair_and_keeps_fence_when_rollback_is_proven() {
    let raw = raw_intent(false, PrefValue::String("LOOPING".into()));
    let (_dir, backend, recorder) = prefs(raw.clone());
    let before = recorder.capture_intent().unwrap();
    backend.commit_plan([WriteResult::Ok]);
    let error = recorder.reserve_capture_stop::<()>(Some(before.0), OneShot,
        |_| Err(io::Error::other("reservation rejected"))).unwrap_err();
    assert_eq!(error.primary.to_string(), "reservation rejected");
    assert!(error.rollback_errors.is_empty());
    assert_eq!(backend.commits(), vec![pair(&raw)]);
    assert_eq!(backend.raw(), raw);
    assert_eq!(recorder.capture_intent().unwrap(), before);
    assert!(recorder.capture_intent_is_current(before.0).unwrap());
}

#[test]
fn uncertain_noop_stop_rollback_revokes_the_pre_reservation_fence() {
    for failure in [WriteResult::False, WriteResult::Error] {
        let raw = raw_intent(false, PrefValue::String("LOOPING".into()));
        let (_dir, backend, recorder) = prefs(raw.clone());
        let before = recorder.capture_intent().unwrap();
        backend.commit_plan([failure]);
        let calls = Cell::new(0);
        let error = recorder.reserve_capture_stop::<()>(Some(before.0), OneShot, |stopped| {
            calls.set(calls.get() + 1);
            assert_eq!(stopped, before.1);
            Err(io::Error::other("reservation rejected"))
        }).unwrap_err();
        assert_eq!(calls.get(), 1);
        assert_eq!(error.primary.to_string(), "reservation rejected");
        assert_eq!(error.rollback_errors.len(), 1);
        assert_eq!(backend.commits(), vec![pair(&raw)]);
        // The local map can look restored even though durability was not proven.
        assert_eq!(backend.raw(), raw);
        let revoked = recorder.capture_fence().unwrap();
        assert!(revoked.0 > before.0);
        assert_eq!(revoked.1, None);
        assert!(recorder.capture_intent().is_err());
        assert_eq!(recorder.cached_capture_intent().unwrap(), None);
        assert!(!recorder.capture_intent_is_current(before.0).unwrap());
        assert_eq!(recorder.change_capture_intent(Some(before.0), Change::Start(OneShot)).unwrap(), None);
        assert!(recorder.change_capture_intent(Some(revoked.0), Change::Select(OneShot)).is_err());
        assert_eq!(backend.commits().len(), 1);
        let repaired = recorder.change_capture_intent(Some(revoked.0), Change::Start(OneShot))
            .unwrap().unwrap();
        assert!(repaired.0 > revoked.0);
        assert_eq!(repaired.1, intent(true, OneShot));
        assert_eq!(backend.raw().get(&CAPTURE_BUFFER_SLOT), Some(&PrefValue::Int(OneShot.code())));
        assert!(recorder.capture_intent_is_current(repaired.0).unwrap());
    }
}

#[test]
fn failed_stop_write_does_not_reserve_incident_evidence() {
    for failure in [WriteResult::False, WriteResult::Error] {
        let raw = raw_intent(true, PrefValue::String("LOOPING".into()));
        let (_dir, backend, recorder) = prefs(raw.clone());
        let before = recorder.capture_intent().unwrap();
        backend.commit_plan([failure, WriteResult::Ok]);
        let calls = Cell::new(0);
        let error = recorder.reserve_capture_stop(Some(before.0), OneShot, |_| {
            calls.set(calls.get() + 1);
            Ok(())
        }).unwrap_err();
        assert_eq!(calls.get(), 0);
        assert!(error.rollback_errors.is_empty());
        assert_eq!(backend.commits(), vec![
            [(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(false)))].into(), pair(&raw),
        ]);
        assert_eq!(backend.raw(), raw);
        assert_eq!(recorder.capture_intent().unwrap(), before);
    }
}

#[test]
fn rejected_mutating_stop_reserves_after_commit_then_restores_the_exact_pair() {
    let raw = raw_intent(true, PrefValue::String("LOOPING".into()));
    let (_dir, backend, recorder) = prefs(raw.clone());
    let before = recorder.capture_intent().unwrap();
    backend.commit_plan([WriteResult::Ok, WriteResult::Ok]);
    let error = recorder.reserve_capture_stop::<()>(Some(before.0), OneShot, |stopped| {
        assert_eq!(stopped, intent(false, Looping));
        assert_eq!(backend.raw().get(&AUDIO_MEMORY_ENABLED), Some(&PrefValue::Boolean(false)));
        assert_eq!(backend.raw().get(&CAPTURE_BUFFER_SLOT), raw.get(&CAPTURE_BUFFER_SLOT));
        Err(io::Error::other("evidence unavailable"))
    }).unwrap_err();
    assert_eq!(error.primary.to_string(), "evidence unavailable");
    assert!(error.rollback_errors.is_empty());
    assert_eq!(backend.commits(), vec![
        [(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(false)))].into(), pair(&raw),
    ]);
    assert_eq!(backend.raw(), raw);
    assert_eq!(recorder.capture_intent().unwrap(), before);
}

#[test]
fn malformed_authority_requires_explicit_canonical_start_or_reserved_stop() {
    for start in [true, false] {
        let raw = raw_intent(true, PrefValue::Long(1));
        let (_dir, backend, recorder) = prefs(raw);
        let (revision, authority) = recorder.capture_fence().unwrap();
        assert_eq!(authority, None);
        assert!(recorder.capture_intent().is_err());
        for change in [Change::Select(OneShot), Change::FatalStop(OneShot)] {
            assert!(recorder.change_capture_intent(Some(revision), change).is_err());
        }
        assert!(backend.commits().is_empty());
        let expected = intent(start, OneShot);
        let repaired = if start {
            recorder.change_capture_intent(Some(revision), Change::Start(OneShot)).unwrap().unwrap()
        } else {
            let (next, stopped, token) = recorder.reserve_capture_stop(Some(revision), OneShot, |stopped| {
                assert_eq!(stopped, expected);
                assert_eq!(CaptureIntent::decode(&backend.raw()).unwrap(), expected);
                Ok(stopped)
            }).unwrap().unwrap();
            assert_eq!(token, expected);
            (next, stopped)
        };
        assert!(repaired.0 > revision);
        assert_eq!(repaired.1, expected);
        assert_eq!(recorder.capture_fence().unwrap(), (repaired.0, Some(expected)));
        let expected_write: PreferenceChanges = [
            (AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(start))),
            (CAPTURE_BUFFER_SLOT, Some(PrefValue::Int(OneShot.code()))),
        ].into();
        assert_eq!(backend.commits(), vec![expected_write]);
        assert_eq!(backend.raw().get(&THEME_MODE), Some(&PrefValue::Int(2)));
    }
}

#[test]
fn failed_repairs_preserve_representable_corruption_and_missing_keys() {
    let cases: [(Option<PrefValue>, Option<PrefValue>); 3] = [
        (Some(PrefValue::Int(1)), Some(PrefValue::String("LOOPING".into()))),
        (None, Some(PrefValue::Utf16String(vec![0xd800]))),
        (Some(PrefValue::Float(f32::from_bits(0x7fc0_0042))), None),
    ];
    for (enabled, slot) in cases {
        let raw: PreferenceMap = [(AUDIO_MEMORY_ENABLED, enabled), (CAPTURE_BUFFER_SLOT, slot)]
            .into_iter().filter_map(|(key, value)| value.map(|value| (key, value))).collect();
        for failure in [WriteResult::False, WriteResult::Error] {
            let (_dir, backend, recorder) = prefs(raw.clone());
            let before = recorder.capture_fence().unwrap();
            assert_eq!(before.1, None);
            backend.commit_plan([failure, WriteResult::Ok]);
            let error = recorder.change_capture_intent(Some(before.0), Change::Start(OneShot)).unwrap_err();
            assert!(error.rollback_errors.is_empty());
            assert_eq!(backend.commits().len(), 2);
            assert_eq!(backend.commits()[1], pair(&raw));
            assert_eq!(backend.raw(), raw);
            assert_eq!(recorder.capture_fence().unwrap(), before);
        }
    }
}

#[test]
fn snapshot_failure_is_not_malformed_authority_or_global_fatal_revocation() {
    let (_dir, backend, recorder) = prefs(raw_intent(true, PrefValue::Int(Looping.code())));
    backend.fail_snapshot_once();
    assert!(recorder.capture_fence().is_err());
    assert_eq!(recorder.cached_capture_intent().unwrap(), None);
    let before = recorder.capture_intent().unwrap();
    backend.fail_snapshot_once();
    assert_eq!(recorder.capture_fence().unwrap(), (before.0, Some(before.1)));
    assert!(recorder.change_capture_intent(Some(before.0), Change::FatalStop(OneShot)).is_err());
    // Fatal failure revokes the Service-local actor, not this proven process-wide cache.
    assert_eq!(recorder.capture_intent().unwrap(), before);
    assert!(backend.commits().is_empty());
}

#[test]
fn fatal_commit_failure_with_proven_rollback_preserves_shared_authority() {
    for failure in [WriteResult::False, WriteResult::Error] {
        let raw = raw_intent(true, PrefValue::String("LOOPING".into()));
        let (_dir, backend, recorder) = prefs(raw.clone());
        let before = recorder.capture_intent().unwrap();
        backend.commit_plan([failure, WriteResult::Ok]);
        let error = recorder.change_capture_intent(Some(before.0), Change::FatalStop(OneShot)).unwrap_err();
        assert!(error.rollback_errors.is_empty());
        assert_eq!(backend.commits(), vec![
            [(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(false)))].into(), pair(&raw),
        ]);
        assert_eq!(backend.raw(), raw);
        assert_eq!(recorder.capture_fence().unwrap(), (before.0, Some(before.1)));
        assert!(recorder.capture_intent_is_current(before.0).unwrap());
    }
}

#[test]
fn fatal_uncertain_rollback_requires_a_new_explicit_repair_fence() {
    for failure in [WriteResult::False, WriteResult::Error] {
        let raw = raw_intent(true, PrefValue::String("LOOPING".into()));
        let (_dir, backend, recorder) = prefs(raw.clone());
        let before = recorder.capture_intent().unwrap();
        backend.commit_plan([WriteResult::False, failure]);
        let error = recorder.change_capture_intent(Some(before.0), Change::FatalStop(OneShot)).unwrap_err();
        assert_eq!(error.rollback_errors.len(), 1);
        assert_eq!(backend.raw(), raw);
        let revoked = recorder.capture_fence().unwrap();
        assert!(revoked.0 > before.0);
        assert_eq!(revoked.1, None);
        assert_eq!(recorder.cached_capture_intent().unwrap(), None);
        for change in [Change::Select(OneShot), Change::FatalStop(OneShot)] {
            assert!(recorder.change_capture_intent(Some(revoked.0), change).is_err());
        }
        assert_eq!(recorder.change_capture_intent(Some(before.0), Change::Start(OneShot)).unwrap(), None);
        assert_eq!(backend.commits().len(), 2);
        let repaired = recorder.reserve_capture_stop(Some(revoked.0), OneShot, |stopped| {
            assert_eq!(stopped, intent(false, OneShot));
            Ok(())
        }).unwrap().unwrap();
        assert!(repaired.0 > revoked.0);
        assert_eq!(recorder.capture_intent().unwrap(), (repaired.0, intent(false, OneShot)));
        assert_eq!(backend.raw().get(&CAPTURE_BUFFER_SLOT), Some(&PrefValue::Int(OneShot.code())));
    }
}

#[test]
fn successful_fatal_stop_writes_only_false_without_repairing_the_slot() {
    let raw = raw_intent(true, PrefValue::String("LOOPING".into()));
    let (_dir, backend, recorder) = prefs(raw.clone());
    let before = recorder.capture_intent().unwrap();
    let stopped = recorder.change_capture_intent(Some(before.0), Change::FatalStop(OneShot))
        .unwrap().unwrap();
    assert!(stopped.0 > before.0);
    assert_eq!(stopped.1, intent(false, Looping));
    let expected_write: PreferenceChanges = [(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(false)))].into();
    assert_eq!(backend.commits(), vec![expected_write]);
    for key in [PrefKey::CAPTURE_BUFFER_SLOT, THEME_MODE] {
        assert_eq!(backend.raw().get(&key), raw.get(&key));
    }
    assert_eq!(recorder.capture_intent().unwrap(), stopped);
    assert!(backend.applies().is_empty());
}
