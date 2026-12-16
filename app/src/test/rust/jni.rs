//! rustc --edition 2021 --test app/src/test/rust/jni.rs -o /tmp/jni-test && /tmp/jni-test
#[path = "../../main/rust/jni.rs"]
mod jni;
use jni::{critical, Env, Object, Table};
use std::ptr::null_mut;

// Exercise the two real JNIEnv slots without requiring a JVM to simulate allocation failure.
#[derive(Default)]
struct Mock {
    fail: bool,
    releases: Vec<i32>,
}

unsafe extern "system" fn get(_: Env, array: Object, _: *mut u8) -> Object {
    if (*array.cast::<Mock>()).fail {
        null_mut()
    } else {
        array
    }
}

unsafe extern "system" fn release(_: Env, array: Object, _: Object, mode: i32) {
    (*array.cast::<Mock>()).releases.push(mode);
}

#[test]
fn inner_failure_releases_outer_and_readers_never_commit() {
    let mut slots = [std::ptr::null::<()>(); std::mem::size_of::<Table>() / size_of::<usize>()];
    slots[222] = get as *const ();
    slots[223] = release as *const ();
    let mut table = slots.as_ptr().cast::<Table>();
    let env = &raw mut table;
    let mut outer = Mock::default();
    let mut inner = Mock::default();
    unsafe {
        for fail in [false, true] {
            inner.fail = fail;
            let result = critical(env, (&raw mut outer).cast(), true, |_| {
                critical(env, (&raw mut inner).cast(), false, |_| 7)
            });
            assert_eq!(result, Some((!fail).then_some(7)));
        }
    }
    assert_eq!(outer.releases, [0, 0]);
    assert_eq!(inner.releases, [2]);
}

#[path = "../../main/rust/utf16.rs"]
mod utf16;
#[path = "../../main/rust/waveform.rs"]
mod waveform;
#[path = "../../main/rust/journal_wire.rs"]
mod journal_wire;

#[test]
fn cleanup_and_staging_keep_distinct_versions_and_weak_hints() {
    let sha = "aB".repeat(32);
    let row = |raw: &str, staging, hint| {
        journal_wire::cleanup_row(&raw.encode_utf16().collect::<Vec<_>>(), staging, hint)
    };
    for (staging, version, kind, tail) in [
        (false, 1, "FILE", ""),
        (false, 2, "FILE", "|"),
        (false, 3, "1", "|"),
        (true, 1, "FILE", "|"),
        (true, 2, "1", "|"),
        (true, 3, "1", "||bmFtZQ"),
        (true, 4, "1", "||bmFtZQ|am9i"),
    ] {
        let raw = format!("v{version}|{kind}|L2E|+9223372036854775807|{sha}|aw{tail}");
        let full = row(&raw, staging, false).unwrap();
        assert_eq!(&full[9..], &[1, i32::MAX, -1]);
        let torn = format!("{raw}{}", "|".repeat(4096));
        assert!(row(&torn, staging, false).is_none());
        let hint = row(&torn, staging, true);
        assert_eq!(hint.is_some(), !staging || version == 4);
        if let Some(hint) = hint {
            assert_eq!(&hint[9..], &[0, 0, 0]); // never has storage authority
            let col = if staging { 8 } else { 2 };
            assert_eq!(hint[col], full[col]);
        }
    }
    assert!(row("v4|1|L2E", false, true).is_none());
    assert!(row("v3|1", false, true).is_none());
}

#[test]
fn cleanup_size_has_no_platform_fallback_or_signed_narrowing() {
    let sha = "0".repeat(64);
    let parse = |storage: &str, size: &str, sha: &str, staging| {
        let v = if staging { 2 } else { 3 };
        let raw = format!("v{v}|{storage}|L2E|{size}|{sha}||");
        journal_wire::cleanup_row(&raw.encode_utf16().collect::<Vec<_>>(), staging, false)
    };
    for staging in [false, true] {
        assert_eq!(parse("1", "-0", &sha, staging).is_some(), !staging);
        assert_eq!(&parse("٣", "４２９４９６７２９６", &sha, staging).unwrap()[9..], &[3, 1, 0]);
        for invalid in ["-1", "9223372036854775808", "00x", "+", ""] {
            assert!(parse("1", invalid, &sha, staging).is_none());
        }
        assert!(parse("4294967297", "1", &sha, staging).is_none());
        assert!(parse("1", "1", &sha[1..], staging).is_none());
        assert!(parse("1", "1", &sha.replace('0', "g"), staging).is_none());
    }
}

#[path = "../../main/rust/pcm_reference.rs"]
mod pcm_reference;
#[path = "../../main/rust/save_manifest.rs"]
mod save_manifest;

#[test]
fn manifest_receipts_cannot_promote_unpublished_or_empty_output() {
    for stage in -1..=10 {
        for flags in 0u8..8 {
            let (target, staged, published) = (flags & 1, flags >> 1 & 1, flags >> 2);
            for bytes in [-2, -1, 0, 1, i64::MAX] {
                let result = save_manifest::output(null_mut(), null_mut(), stage, target, staged, published, bytes);
                let accepted = match stage {
                    1 | 2 | 9 => target == 0 && bytes == -1,
                    3 => target == 0 || staged != 0,
                    4 | 5 => target != 0 && staged != 0 && bytes > 0,
                    6 | 7 => target != 0 && staged == 0 && published != 0 && bytes > 0,
                    8 => true,
                    _ => false,
                };
                assert_eq!(result == 0, accepted && bytes >= -1, "{stage}/{flags}/{bytes}");
            }
        }
    }
}

#[test]
fn reading_an_interrupted_plan_and_retiring_it_are_different_grants() {
    for stage in -1..=10 {
        for flags in 0u8..8 {
            let (creation, target, proof) = (flags & 1, flags >> 1 & 1, flags >> 2);
            let allowed = |action| save_manifest::access(null_mut(), null_mut(), stage, action, creation, target, proof) != 0;
            assert_eq!(allowed(0), [1, 9].contains(&stage) && creation == 0);
            assert_eq!(allowed(1), stage == 3 && target != 0 && proof == 0);
            assert_eq!(allowed(2), [7, 9].contains(&stage));
            assert!(!allowed(-1) && !allowed(3));
        }
    }
}

#[path = "../../main/rust/cleanup_replay.rs"]
mod cleanup_replay;

#[test]
fn stage_plans_distinguish_eligibility_from_proof_and_marker_authority() {
    let invoke = |op, code, flag, tracked, format| {
        cleanup_replay::stage_recovery(null_mut(), null_mut(), op, code, flag, tracked, format)
    };
    for kind in 0..=4 {
        for current in [0, 1] {
            for marker in [0, 1] {
                let plan = |format| invoke(0, kind, current, marker, format);
                let eligible = current == 0 && (kind == 1 || kind == 2 && marker == 1);
                assert_eq!(plan(0), i32::from(eligible));
                let legacy = eligible && kind == 1 && marker == 0;
                let tracked = eligible && kind == 2;
                assert_eq!(plan(1), if legacy { 1 } else if tracked { 2 } else { 0 });
                assert_eq!(plan(2), if tracked { 3 } else { 0 });
                assert_eq!(plan(3), 0);
            }
        }
    }
    for prior in 0..=2 {
        let receipt = |published| invoke(1, prior, published, 0, 0);
        assert_eq!(receipt(1), 3); // exact proof may retire, relist
        assert_eq!(receipt(0), 1.max(prior)); // no retirement, keep earlier relist
    }
    for prior in [-1, 3] {
        assert_ne!(invoke(1, prior, 1, 0, 0), 3);
    }
    assert_eq!(invoke(1, 2, 1, 1, 0), 0);
    assert_eq!(invoke(1, 2, 1, 0, 1), 0);
    assert_eq!(invoke(2, 2, 1, 0, 0), 0);
}
