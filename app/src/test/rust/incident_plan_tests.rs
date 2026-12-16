use super::*;

fn row(at: i64) -> Fact {
    Fact {
        kind: 1,
        pid: 41,
        started: 71,
        armed: 73,
        occurred: at,
        ..Fact::default()
    }
}

fn selected(rows: &[Fact], op: i32, arg: i64, targets: &[Fact]) -> Vec<i32> {
    let mut order = [0; CAP + 1];
    let count = plan(
        rows,
        op,
        arg,
        targets.len(),
        |start, dest| {
            dest.copy_from_slice(&targets[start..start + dest.len()]);
            Some(())
        },
        &mut order,
    )
    .unwrap();
    order[..count].to_vec()
}

#[test]
fn full_history_is_stable_across_sort_prune_and_inward_merge() {
    let mut cards = [row(0); CAP];
    for (index, card) in cards.iter_mut().enumerate() {
        card.occurred = 80 + index as i64;
        card.armed = 50 + index as i64;
        if index < 260 {
            card.ack = i64::MIN;
        }
    }
    let new = Fact {
        armed: 1000,
        ..row(341)
    };
    let order = selected(&cards, APPEND, 128, &[new]);
    assert_eq!(order.len(), CAP);
    assert_eq!(&order[259..264], &[259, 261, 388, 262, 263]);
    assert_eq!(selected(&cards, EXISTING_ONLY, 128, &[new]), vec![]);
    let updated = Fact {
        armed: 350,
        flags: KNOWN | EVIDENCE,
        ..row(83)
    };
    let order = selected(&cards, UPSERT, 128, &[updated]);
    assert_eq!(order.len(), CAP);
    assert_eq!(order[3], 3);
    assert_eq!(order[4] & 0xffff, 300);
    assert_eq!(order[4] & (NEW_BASE | NEW_TEXT | KEEP_TIME), NEW_BASE | NEW_TEXT);
    assert_eq!(order[5], 4);
}

#[test]
fn admitted_evidence_never_resurrects_a_deletion_or_an_obsolete_description() {
    for old in [0, HAS_TEXT, EVIDENCE, EVIDENCE | HAS_TEXT, EVIDENCE | KNOWN] {
        for fresh in [0, HAS_TEXT, EVIDENCE, EVIDENCE | HAS_TEXT, EVIDENCE | KNOWN] {
            for ack in [0, 91, i64::MIN] {
                for resumed in [0, -1, 92] {
                    let a = Fact {
                        flags: old,
                        ack,
                        resumed,
                        ..row(77)
                    };
                    let b = Fact {
                        flags: fresh,
                        ..row(78)
                    };
                    let code = selected(&[a], MERGE, 128, &[b])[0];
                    let use_new = old & KNOWN == 0 && fresh & KNOWN != 0
                        || old & EVIDENCE == 0 && fresh & EVIDENCE != 0;
                    assert_ne!(code & COMBINE, 0);
                    assert_ne!(code & KEEP_TIME, 0);
                    assert_eq!(code & KEEP_ACK != 0, ack != 0);
                    assert_eq!(code & KEEP_RESUME != 0, resumed > 0);
                    assert_eq!(code & NEW_BASE != 0, use_new);
                    assert_eq!(code & NEW_TEXT != 0, use_new || old == 0);
                }
            }
        }
    }
}

#[test]
fn ambiguity_is_not_authority_but_exact_identity_survives_legacy_aliases() {
    let legacy = Fact {
        pid: 0,
        started: -1,
        armed: -1,
        ..row(91)
    };
    let owner = row(91);
    let other = Fact { pid: 42, ..owner };
    assert_eq!(selected(&[owner, other], MUTATE, 0, &[legacy]), vec![]);
    assert_eq!(selected(&[owner, owner], MUTATE, 0, &[owner]), vec![]);
    assert_eq!(selected(&[legacy, owner, other], MUTATE, 0, &[owner]), vec![1]);
    let mut targets = [Fact { kind: 2, ..legacy }; 80];
    targets[16] = other;
    targets[63] = owner;
    assert_eq!(selected(&[legacy, owner, other], MUTATE, 0, &targets), vec![1, 2]);
    let out = selected(&[legacy, owner, row(92)], UPSERT, 128, &[row(91)]);
    assert_eq!(out[0], 0);
    assert_ne!(out[1] & COMBINE, 0);
}

#[test]
fn scoped_resume_finds_enrichment_but_not_a_reused_pid_or_a_future_row() {
    let session = Fact { kind: 9, ..row(81) };
    let cards = [
        row(82),
        row(100),
        Fact {
            started: 72,
            ..row(83)
        },
        Fact {
            resumed: 84,
            ..row(83)
        },
        Fact { kind: 3, ..row(83) },
    ];
    assert_eq!(selected(&cards, RESUME, 99, &[session]), vec![0]);
    assert_eq!(selected(&cards, OPEN, 0, &[row(81)]), vec![2]);
    assert_eq!(selected(&cards, ALL_RECOVERIES, 99, &[]), vec![0, 2]);
    let observation = Fact {
        kind: 3,
        observation: 1,
        ..row(81)
    };
    assert_eq!(
        selected(&[observation], OBSERVATION, 100, &[observation]),
        vec![0]
    );
    assert_eq!(
        selected(
            &[Fact {
                ack: i64::MIN,
                ..observation
            }],
            OBSERVATION,
            100,
            &[observation]
        ),
        vec![]
    );
    assert_eq!(
        selected(
            &[Fact {
                resumed: 99,
                ..observation
            }],
            OBSERVATION,
            100,
            &[observation]
        ),
        vec![]
    );
}

#[test]
fn only_exact_or_still_replayable_tombstones_survive_owner_compaction() {
    let deleted = Fact {
        ack: i64::MIN,
        ..row(100)
    };
    let legacy = Fact {
        armed: -1,
        pid: 0,
        ..deleted
    };
    let error = Fact {
        kind: 2,
        flags: UNCAUGHT,
        ..deleted
    };
    let observation = Fact {
        kind: 3,
        observation: 1,
        ..deleted
    };
    let known = Fact {
        flags: EVIDENCE | KNOWN,
        ..error
    };
    let cards = [deleted, legacy, error, observation, known];
    let live = Fact {
        kind: CURRENT_APP,
        started: 10_100,
        ..error
    };
    let waiting = Fact {
        kind: PENDING_APP,
        ..error
    };
    assert_eq!(selected(&cards, RETAIN, 0, &[live]), vec![2]);
    assert_eq!(selected(&cards, RETAIN, 0, &[waiting]), vec![2, 4]);
    assert_eq!(
        selected(&cards, RETAIN, 0, &[Fact { kind: 9, ..row(90) }]),
        vec![0, 1]
    );
    assert_eq!(
        selected(
            &cards,
            RETAIN,
            0,
            &[Fact {
                kind: 9,
                started: 72,
                ..row(90)
            }]
        ),
        vec![1]
    );
    assert_eq!(selected(&cards, RETAIN, 0, &[observation]), vec![3]);
    assert_eq!(selected(&cards, RETAIN, 0, &[]), vec![]);
}

#[test]
fn duplicate_bounds_do_not_wrap_and_drop_an_uncaught_exit() {
    let record = Fact {
        kind: 2,
        flags: UNCAUGHT,
        ..row(i64::MAX)
    };
    let prior = Fact {
        occurred: i64::MAX - 10_000,
        ..record
    };
    assert_eq!(selected(&[record], DUPLICATE, 10_000, &[prior]), vec![0]);
    assert!(selected(&[record], DUPLICATE, 9_999, &[prior]).is_empty());
    assert!(selected(&[record], DUPLICATE, 10_000, &[Fact { started: 72, ..prior }]).is_empty());
}

#[test]
fn live_and_retry_outage_matrix_does_not_grant_newer_arms() {
    let marker = PRESENT | ARMED | CURRENT;
    let grant = |mode, arm| outage(mode, 41, 60, arm, 41, 60, 80);
    assert_eq!(grant(marker, 80), BUILD | PUBLISH);
    assert_eq!(grant(marker | INTERRUPT, 80), BUILD | PUBLISH | DISARM);
    assert_eq!(grant(REPLAY | SAVED, 80), PUBLISH);
    assert_eq!(grant(REPLAY | INTERRUPT, 80), UNAVAILABLE);
    assert_eq!(grant(REPLAY | INTERRUPT | ABSENT, 80), PROVE_ABSENCE);
    assert_eq!(grant(REPLAY | ABSENT, 80), 0);
    assert_eq!(grant(marker | REPLAY | INTERRUPT | SAVED, 80), PUBLISH | DISARM);
    for stale in [marker ^ CURRENT, marker ^ ARMED] {
        assert_eq!(grant(stale | REPLAY | INTERRUPT, 80), 0);
        assert_eq!(grant(stale | REPLAY | INTERRUPT | SAVED, 80), PUBLISH);
    }
    for arm in [59, 81] {
        assert_eq!(grant(marker | REPLAY | INTERRUPT, arm), 0);
        assert_eq!(grant(marker | REPLAY | INTERRUPT | SAVED, arm), PUBLISH);
    }
    assert_eq!(outage(marker, 41, 60, 72, 42, 60, 80), 0);
    assert_eq!(outage(marker, 41, 60, 72, 41, 61, 80), 0);
}

#[test]
fn publication_replay_requires_started_and_wakes_once_per_episode() {
    assert_eq!(barrier(WRITE_FAILED, 0, 0), NEED_READ | WAKE);
    assert_eq!(barrier(WRITE_FAILED, NEED_READ, 1), REPLAY_TARGET | NEED_READ);
    assert_eq!(barrier(PUBLISHED, REPLAY_TARGET | NEED_READ, 0), NEED_READ);
    assert_eq!(barrier(READ, NEED_READ, 0), WAKE);
    assert_eq!(barrier(READ, 0, 0), 0);
    assert_eq!(barrier(PROCESS_READ, 0, 0), 0);
    assert_eq!(barrier(PROCESS_READ, 0, 1), REPLAY_TARGET);
    assert_eq!(barrier(PROCESS_READ, 0, 2), REPLAY_TARGET);
    assert_eq!(barrier(KNOWN_STOP, 0, 2), 0);
    assert_eq!(barrier(KNOWN_STOP, 0, 3), 0x413);
}

#[test]
fn owner_offers_preserve_original_capture_bounds_and_evict_only_optional_process_evidence() {
    let apply = |queue, rows: &[[i64; 3]], next: [i64; 3], bound| {
        offer(queue, rows.len(), next, bound, |i, dest| {
            dest.copy_from_slice(&rows[i..i + dest.len()]);
            Some(())
        })
    };
    let owners = [[41, 60, 80]; 128];
    assert_eq!(apply(CAPTURE_QUEUE, &owners, owners[0], 0), Some(0));
    assert_eq!(apply(CAPTURE_QUEUE, &owners, [41, 60, 81], 0), Some(-1));
    assert_eq!(apply(CAPTURE_QUEUE, &owners[..127], [41, 60, 81], 0), Some(-2));
    assert_eq!(apply(CAPTURE_QUEUE, &owners[..127], [41, 60, 81], 90), Some(1));
    let mut exits = [[41, 60, 80]; 32];
    exits[17] = [40, 60, 79];
    assert_eq!(apply(PROCESS_QUEUE, &exits, [41, 60, 81], 0), Some(19));
    assert_eq!(apply(PROCESS_QUEUE, &exits, [41, 60, 78], 0), Some(0));
    assert_eq!(apply(RETRY_QUEUE, &[[41, 60, 0]], [41, 60, 1], 0), Some(1));
    assert_eq!(apply(RETRY_QUEUE, &[[41, 60, 1]], [41, 60, 1], 0), Some(0));
}

#[test]
fn prior_recovery_distinguishes_enrichment_from_transparent_restart() {
    for state in [0, 1] {
        assert_eq!(barrier(PRIOR_CAPTURE, state, 1), 0);
        assert_eq!(barrier(PRIOR_CAPTURE, state, 0), 1 + state);
        assert_eq!(barrier(START_CAPTURE, state, 0), 0);
        assert_eq!(barrier(START_CAPTURE, state, 1), 2 - state);
    }
}

#[test]
fn legacy_repair_never_filters_away_ambiguity_or_enrichment() {
    let owner = row(0);
    let detector = Fact {
        observation: i64::from(i32::MIN), ack: -1, resumed: -1, flags: 1, ..row(74)
    };
    let repair = |owners: &[Fact], cards: &[Fact]| selected(owners, LEGACY_BOUNDS, 0, cards);
    assert_eq!(repair(&[owner], &[detector]), vec![0]);
    let disarmed = Fact { kind: 0, started: 42, ..owner };
    assert!(repair(&[owner, disarmed], &[detector]).is_empty());
    assert!(repair(&[disarmed], &[Fact { started: 42, ..detector }]).is_empty());
    assert!(repair(&[Fact { started: 0, ..owner }], &[Fact { started: 0, ..detector }]).is_empty());
    for invalid in [
        Fact { occurred: owner.armed, ..detector },
        Fact { started: 72, ..detector },
        Fact { flags: 0, ..detector },
        Fact { flags: 3, ..detector },
        Fact { observation: 0, ..detector },
        Fact { ack: 0, ..detector },
        Fact { resumed: 0, ..detector },
    ] {
        assert!(repair(&[owner], &[invalid]).is_empty());
        assert!(repair(&[owner], &[invalid, detector]).is_empty());
        assert!(repair(&[owner], &[detector, invalid]).is_empty());
    }
    let mut cards = [Fact { kind: 2, ..detector }; CAP];
    cards[CAP - 1] = detector;
    let mut owners = [disarmed; MAX_CAPTURES];
    for (index, item) in owners.iter_mut().enumerate() {
        item.pid += index as i64 + 1;
    }
    owners[MAX_CAPTURES - 1] = owner;
    assert_eq!(repair(&owners, &cards), vec![127 << 16 | 387]);
    cards[0] = detector;
    assert!(repair(&owners, &cards).is_empty());
    let mut order = [0; CAP + 1];
    assert_eq!(legacy_bounds(&owners, CAP, |_, _| None, &mut order), None);
    assert_eq!(legacy_bounds(&owners, CAP + 1, |_, _| Some(()), &mut order), None);
}
