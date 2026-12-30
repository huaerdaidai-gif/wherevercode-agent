//! Cross-crate concurrency, crash-recovery, lease/idempotency and
//! bounded-backpressure deepening.
//!
//! The pure-state crates (`wc-task-server`, `wc-channel`, `wc-hand`,
//! `wc-audit`) take `&mut self`; the caller-side sharing pattern is
//! `Arc<Mutex<_>>`, and these tests pin the single-winner /
//! exactly-once outcomes that pattern must yield. `wc-storage`
//! stores are internally synchronized and are shared directly,
//! including two `FileStore` instances over one directory (the
//! reopen / second-process shape). Crash recovery is simulated by
//! dropping and reopening stores, leaving torn temporary files and
//! truncated audit bytes behind, and restoring a hand engine from
//! a log whose last command has an allow record but no outcome.
//!
//! On-device verification remains NOT_RUN.

use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{mpsc, Arc, Barrier, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use wc_audit::{AuditLog, CheckpointError, DecodeError};
use wc_channel::{
    ChannelSequence, DedupKey, DedupLedger, DedupVerdict, SequenceTracker, SignalError,
    MAX_TRACKED_SEQUENCES_PER_CHANNEL,
};
use wc_hand::{
    Action, Command, DenyReason, Executor, HandEngine, HandError, Outcome, Risk, Target,
};
use wc_storage::{FileStore, MemoryStore, Store};
use wc_task_core::State;
use wc_task_server::{Evidence, Fence, StartTask, TaskService, LEASE_SECONDS};

fn temp_dir(tag: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let dir = std::env::temp_dir().join(format!(
        "wc-concurrency-{tag}-{}-{nanos}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    dir
}

fn task_service() -> TaskService {
    let mut svc = TaskService::new();
    for agent in ["dev1", "dev2", "rev1"] {
        svc.register_agent(agent).expect("register agent");
    }
    svc
}

fn start_reviewed(svc: &mut TaskService, now: u64) -> String {
    svc.start_task(
        StartTask::new("dev1", "concurrency delivery", "proj1")
            .expect("valid start")
            .reviewer("rev1")
            .expect("valid reviewer")
            .channel("chan-1")
            .expect("valid channel"),
        now,
    )
    .expect("dispatch")
}

/// Run `f` on `n` threads released together; collect every result.
fn race<T, F>(n: usize, f: F) -> Vec<T>
where
    T: Send + 'static,
    F: Fn(usize) -> T + Send + Sync + 'static,
{
    let barrier = Arc::new(Barrier::new(n + 1));
    let f = Arc::new(f);
    let mut handles = Vec::new();
    for i in 0..n {
        let barrier = barrier.clone();
        let f = f.clone();
        handles.push(std::thread::spawn(move || {
            barrier.wait();
            f(i)
        }));
    }
    barrier.wait();
    handles
        .into_iter()
        .map(|h| h.join().expect("worker thread"))
        .collect()
}

// ---------------------------------------------------------------------
// Task server: concurrent claim / dispatch / submit single winner
// ---------------------------------------------------------------------

#[test]
fn concurrent_claim_same_attempt_applies_exactly_once() {
    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);
    let svc = Arc::new(Mutex::new(svc));

    // Eight racing claims by the assignee under one attempt_id: all
    // observe success (one apply + seven idempotent replays), but
    // the task is claimed exactly once: one version bump past the
    // created version, one `claimed` event, one lease.
    let results = race(8, {
        let svc = svc.clone();
        let id = id.clone();
        move |_| {
            svc.lock()
                .expect("lock")
                .claim_task(&id, "dev1", Some("att-race"), 200)
                .map_err(|e| e.code().to_owned())
        }
    });
    assert!(results.iter().all(|r| r.as_deref() == Ok(id.as_str())));

    let svc = svc.lock().expect("lock");
    let task = svc.get(&id).expect("task");
    assert_eq!(task.state(), State::Claimed);
    assert_eq!(task.claimed_by_id(), Some("dev1"));
    assert_eq!(task.lease_until(), 200 + LEASE_SECONDS);
    assert_eq!(task.version(), 2, "exactly one claim applied");
    assert_eq!(svc.event_kinds(&id), vec!["created", "claimed"]);
}

#[test]
fn concurrent_foreign_claims_never_win_or_leak() {
    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);
    let svc = Arc::new(Mutex::new(svc));

    // The assignee races seven foreign claimants (distinct attempt
    // ids): the assignee wins, every foreign claim is an invisible
    // 404, and no foreign attempt records a replayable success.
    let results = race(8, {
        let svc = svc.clone();
        let id = id.clone();
        move |i| {
            let caller = if i == 0 { "dev1" } else { "dev2" };
            let attempt = format!("att-{i}");
            svc.lock()
                .expect("lock")
                .claim_task(&id, caller, Some(&attempt), 200)
                .map_err(|e| (e.status(), e.code().to_owned()))
        }
    });
    assert_eq!(results[0].as_deref(), Ok(id.as_str()));
    for foreign in &results[1..] {
        assert_eq!(
            foreign.as_ref().unwrap_err(),
            &(404, "task_not_found".to_owned())
        );
    }
    let svc = svc.lock().expect("lock");
    assert_eq!(svc.get(&id).expect("task").claimed_by_id(), Some("dev1"));
    assert_eq!(svc.event_kinds(&id), vec!["created", "claimed"]);
}

#[test]
fn concurrent_dispatch_same_idempotency_key_creates_one_task() {
    let svc = Arc::new(Mutex::new(task_service()));

    // Same channel + key + content from eight threads: one task.
    let results = race(8, {
        let svc = svc.clone();
        move |_| {
            let req = StartTask::new("dev1", "same goal", "proj1")
                .expect("valid start")
                .channel("chan-1")
                .expect("valid channel")
                .idempotency_key("dispatch-1")
                .expect("valid key");
            svc.lock()
                .expect("lock")
                .start_task(req, 100)
                .map_err(|e| e.code().to_owned())
        }
    });
    let winner = results[0].clone().expect("dispatch succeeds");
    assert!(results.iter().all(|r| r.as_deref() == Ok(winner.as_str())));
    assert_eq!(svc.lock().expect("lock").list_all().len(), 1);

    // Same key, different content racing afterwards: every one is an
    // idempotency conflict, never a second task or an overwrite.
    let conflicts = race(4, {
        let svc = svc.clone();
        move |i| {
            let req = StartTask::new("dev1", format!("other goal {i}"), "proj1")
                .expect("valid start")
                .channel("chan-1")
                .expect("valid channel")
                .idempotency_key("dispatch-1")
                .expect("valid key");
            svc.lock()
                .expect("lock")
                .start_task(req, 200)
                .map_err(|e| e.code().to_owned())
        }
    });
    assert!(conflicts
        .iter()
        .all(|r| r.as_ref().unwrap_err() == "idempotency_conflict"));
    assert_eq!(svc.lock().expect("lock").list_all().len(), 1);
}

#[test]
fn concurrent_submit_exactly_one_wins_one_review_subtask() {
    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);
    svc.claim_task(&id, "dev1", Some("att-1"), 200)
        .expect("claim");
    let svc = Arc::new(Mutex::new(svc));

    // Duplicate submits racing under the same fence: exactly one
    // applies; the rest fail on state, and exactly one review
    // subtask is opened (no double review, no double event).
    let results = race(8, {
        let svc = svc.clone();
        let id = id.clone();
        move |_| {
            let evidence = Evidence::new()
                .summary("done")
                .expect("summary")
                .branch("feat/x")
                .expect("branch");
            svc.lock()
                .expect("lock")
                .submit_work(&id, "dev1", evidence, Fence::new().attempt_id("att-1"), 300)
                .map_err(|e| e.code().to_owned())
        }
    });
    assert_eq!(results.iter().filter(|r| r.is_ok()).count(), 1);
    let svc = svc.lock().expect("lock");
    assert_eq!(svc.get(&id).expect("task").state(), State::Reviewing);
    assert_eq!(svc.list_all().len(), 2, "parent + one review subtask");
    assert_eq!(
        svc.event_kinds(&id),
        vec!["created", "claimed", "submitted", "review_opened"]
    );
}

// ---------------------------------------------------------------------
// Lease / fence / idempotency semantics
// ---------------------------------------------------------------------

#[test]
fn claim_replay_does_not_renew_lease_or_bump_version() {
    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);
    svc.claim_task(&id, "dev1", Some("att-1"), 200)
        .expect("claim");
    let (lease, version) = {
        let t = svc.get(&id).expect("task");
        (t.lease_until(), t.version())
    };

    // Fence replay of the recorded attempt at a later `now` returns
    // the recorded success without renewing the lease: a replayed
    // claim must not keep a dead holder's lease alive.
    svc.claim_task(&id, "dev1", Some("att-1"), 900)
        .expect("replay");
    let t = svc.get(&id).expect("task");
    assert_eq!(t.lease_until(), lease, "replay must not renew");
    assert_eq!(t.version(), version, "replay must not bump");

    // A fresh heartbeat (not a replay) does renew.
    assert_eq!(
        svc.heartbeat(&id, "dev1", 900).expect("heartbeat"),
        900 + LEASE_SECONDS
    );

    // After expiry a heartbeat is stale, and the same attempt_id
    // re-claims for real (restoring a lease) instead of replaying
    // the recorded success into a queued, leaseless task.
    let after = 900 + LEASE_SECONDS + 1;
    assert_eq!(
        svc.heartbeat(&id, "dev1", after).unwrap_err().code(),
        "stale_attempt"
    );
    svc.claim_task(&id, "dev1", Some("att-1"), after + 10)
        .expect("re-claim after expiry");
    let t = svc.get(&id).expect("task");
    assert_eq!(t.state(), State::Claimed);
    assert_eq!(t.lease_until(), after + 10 + LEASE_SECONDS);
}

#[test]
fn stale_fence_submit_is_rejected_without_state_change() {
    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);
    svc.claim_task(&id, "dev1", Some("att-1"), 200)
        .expect("claim");
    let version = svc.get(&id).expect("task").version();

    let evidence = || {
        Evidence::new()
            .summary("done")
            .expect("summary")
            .branch("feat/x")
            .expect("branch")
    };
    // Wrong attempt and wrong expected version both fence out.
    assert_eq!(
        svc.submit_work(
            &id,
            "dev1",
            evidence(),
            Fence::new().attempt_id("att-old"),
            300
        )
        .unwrap_err()
        .code(),
        "stale_attempt"
    );
    assert_eq!(
        svc.submit_work(
            &id,
            "dev1",
            evidence(),
            Fence::new().expected_version(version + 9),
            300,
        )
        .unwrap_err()
        .code(),
        "stale_version"
    );
    let t = svc.get(&id).expect("task");
    assert_eq!(t.state(), State::Claimed);
    assert_eq!(t.version(), version, "fenced submits change nothing");
    assert_eq!(svc.list_all().len(), 1, "no subtask opened");

    // The correct fence still submits exactly once; a repeat submit
    // afterwards is a state error, not a second delivery.
    svc.submit_work(
        &id,
        "dev1",
        evidence(),
        Fence::new().attempt_id("att-1"),
        400,
    )
    .expect("submit");
    assert!(svc
        .submit_work(
            &id,
            "dev1",
            evidence(),
            Fence::new().attempt_id("att-1"),
            500
        )
        .is_err());
    assert_eq!(svc.list_all().len(), 2);
}

#[test]
fn lease_arithmetic_saturates_instead_of_overflowing() {
    // A caller clock near u64::MAX must not panic (debug) or wrap
    // the lease into the past (release): the lease saturates and
    // the holder stays holder.
    let mut svc = task_service();
    let id = start_reviewed(&mut svc, 100);
    svc.claim_task(&id, "dev1", None, u64::MAX - 10)
        .expect("claim near clock end");
    assert_eq!(svc.get(&id).expect("task").lease_until(), u64::MAX);
    assert_eq!(
        svc.heartbeat(&id, "dev1", u64::MAX).expect("heartbeat"),
        u64::MAX
    );
    assert_eq!(
        svc.report_progress(&id, "dev1", "still here", u64::MAX)
            .expect("progress"),
        u64::MAX
    );
    svc.expire_leases(u64::MAX);
    assert_eq!(svc.get(&id).expect("task").state(), State::Claimed);
}

// ---------------------------------------------------------------------
// Channel: concurrent dedup / sequence, bounded window, backpressure
// ---------------------------------------------------------------------

#[test]
fn concurrent_dedup_offer_yields_exactly_one_fresh() {
    let ledger = Arc::new(Mutex::new(DedupLedger::new()));
    let verdicts = race(16, {
        let ledger = ledger.clone();
        move |_| {
            let key = DedupKey::new("chan-1", "msg-1", "muse2").expect("key");
            ledger.lock().expect("lock").offer(key)
        }
    });
    assert_eq!(
        verdicts
            .iter()
            .filter(|v| **v == DedupVerdict::Fresh)
            .count(),
        1,
        "exactly one delivery may fire"
    );
    assert_eq!(ledger.lock().expect("lock").len(), 1);

    // Distinct seats for the same message are distinct deliveries.
    let verdicts = race(8, {
        let ledger = ledger.clone();
        move |i| {
            let key = DedupKey::new("chan-1", "msg-1", format!("seat-{i}")).expect("key");
            ledger.lock().expect("lock").offer(key)
        }
    });
    assert!(verdicts.iter().all(|v| *v == DedupVerdict::Fresh));
}

#[test]
fn concurrent_sequence_same_position_exactly_one_accepted() {
    let tracker = Arc::new(Mutex::new(SequenceTracker::new()));
    let results = race(16, {
        let tracker = tracker.clone();
        move |_| {
            let pos = ChannelSequence::new("chan-1", 42).expect("position");
            tracker.lock().expect("lock").observe(&pos)
        }
    });
    assert_eq!(results.iter().filter(|r| r.is_ok()).count(), 1);
    assert!(results.iter().filter(|r| r.is_err()).all(|r| {
        *r == Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: 42,
        })
    }));
    assert_eq!(tracker.lock().expect("lock").last_seq("chan-1"), Some(42));
}

#[test]
fn concurrent_sequence_distinct_positions_never_accept_a_replay() {
    // Positions 1..=64 arrive in arbitrary thread order. Accepted
    // positions must be a strictly increasing subsequence ending at
    // the maximum; every rejection is duplicate/out-of-order; and
    // afterwards no position in the range can ever be accepted
    // again (replay-proof under concurrency).
    let tracker = Arc::new(Mutex::new(SequenceTracker::new()));
    let accepted = Arc::new(Mutex::new(Vec::new()));
    race(64, {
        let tracker = tracker.clone();
        let accepted = accepted.clone();
        move |i| {
            let seq = i as u64 + 1;
            let pos = ChannelSequence::new("chan-1", seq).expect("position");
            // Record acceptance in lock order: hold the tracker lock
            // across observe+record so the recorded order is the
            // order the tracker accepted in.
            let mut tracker = tracker.lock().expect("lock");
            if tracker.observe(&pos).is_ok() {
                accepted.lock().expect("lock").push(seq);
            }
        }
    });
    let accepted = accepted.lock().expect("lock");
    assert!(
        accepted.windows(2).all(|w| w[0] < w[1]),
        "strictly increasing: {accepted:?}"
    );
    assert_eq!(accepted.last(), Some(&64), "maximum always lands");
    drop(accepted);

    let mut tracker = tracker.lock().expect("lock");
    for seq in 1..=64_u64 {
        let pos = ChannelSequence::new("chan-1", seq).expect("position");
        assert!(tracker.observe(&pos).is_err(), "replay of {seq} rejected");
    }
    tracker
        .observe(&ChannelSequence::new("chan-1", 65).expect("position"))
        .expect("channel not wedged");
}

#[test]
fn sequence_window_stays_bounded_and_evicted_replay_still_rejected() {
    let mut tracker = SequenceTracker::new();
    let total = MAX_TRACKED_SEQUENCES_PER_CHANNEL as u64 + 500;
    for seq in 1..=total {
        tracker
            .observe(&ChannelSequence::new("chan-1", seq).expect("position"))
            .expect("in order");
    }
    // Memory is bounded by the window, yet the evicted oldest
    // replay is still rejected (out of order), never re-accepted.
    assert_eq!(
        tracker.observe(&ChannelSequence::new("chan-1", 1).expect("position")),
        Err(SignalError::SequenceOutOfOrder {
            channel_id: "chan-1".to_owned(),
            last: total,
            got: 1,
        })
    );
    assert_eq!(
        tracker.observe(&ChannelSequence::new("chan-1", total).expect("position")),
        Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: total,
        })
    );
}

#[test]
fn bounded_queue_backpressure_processes_each_signal_once() {
    // Caller-side bounded queue in front of the dedup ledger: a
    // full queue applies backpressure (try_send reports Full)
    // instead of growing without bound, and draining it processes
    // every distinct signal exactly once even with duplicates
    // mixed in.
    let (tx, rx) = mpsc::sync_channel::<DedupKey>(8);
    let mut sent = 0;
    for i in 0..8 {
        tx.try_send(DedupKey::new("chan-1", format!("msg-{i}"), "muse2").expect("key"))
            .expect("within capacity");
        sent += 1;
    }
    assert!(matches!(
        tx.try_send(DedupKey::new("chan-1", "msg-overflow", "muse2").expect("key")),
        Err(mpsc::TrySendError::Full(_))
    ));

    let consumer = std::thread::spawn(move || {
        let mut ledger = DedupLedger::new();
        let mut fresh = 0;
        while let Ok(key) = rx.recv() {
            if ledger.offer(key) == DedupVerdict::Fresh {
                fresh += 1;
            }
        }
        fresh
    });
    // The overflow key plus a duplicate of msg-0 go through the
    // blocking send once the consumer drains.
    tx.send(DedupKey::new("chan-1", "msg-overflow", "muse2").expect("key"))
        .expect("send after drain");
    tx.send(DedupKey::new("chan-1", "msg-0", "muse2").expect("key"))
        .expect("duplicate send");
    drop(tx);
    assert_eq!(consumer.join().expect("consumer"), sent + 1);
}

// ---------------------------------------------------------------------
// Storage: concurrent writes, two instances, crash recovery
// ---------------------------------------------------------------------

#[test]
fn concurrent_store_writes_are_never_torn() {
    // MemoryStore and a single shared FileStore: racing puts to one
    // key with distinct uniform values; every read, during and
    // after, is one whole written value, never a torn mix.
    fn hammer<S: Store + Send + Sync + 'static>(store: Arc<S>) {
        let results = race(8, {
            let store = store.clone();
            move |t| {
                let mut errors = 0;
                for i in 0..40 {
                    let value = vec![b'A' + t as u8; 1024 + (i % 5) * 512];
                    if store.put("ns", "key", value).is_err() {
                        errors += 1;
                    }
                    if let Ok(Some(got)) = store.get("ns", "key") {
                        assert!(
                            got.iter().all(|&b| b == got[0]),
                            "torn read: len {} first {}",
                            got.len(),
                            got[0]
                        );
                    }
                }
                errors
            }
        });
        assert_eq!(results.iter().sum::<usize>(), 0);
        let got = store.get("ns", "key").expect("get").expect("present");
        assert!(got.iter().all(|&b| b == got[0]));
    }

    hammer(Arc::new(MemoryStore::new()));
    let dir = temp_dir("torn");
    hammer(Arc::new(FileStore::new(&dir).expect("file store")));
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn two_file_store_instances_same_key_concurrent_puts_all_land() {
    // Two instances over one directory share no in-process lock
    // (the reopen / second-process shape). Their atomic writes must
    // not collide on a shared temporary file: every put succeeds
    // and the surviving value is one whole written value.
    let dir = temp_dir("two-instances");
    let a = Arc::new(FileStore::new(&dir).expect("store a"));
    let b = Arc::new(FileStore::new(&dir).expect("store b"));
    let results = race(8, move |t| {
        let store = if t % 2 == 0 { a.clone() } else { b.clone() };
        let mut errors = 0;
        for i in 0..40 {
            let value = vec![b'A' + t as u8; 2048 + (i % 7) * 1024];
            if store.put("ns", "key", value).is_err() {
                errors += 1;
            }
        }
        errors
    });
    assert_eq!(results.iter().sum::<usize>(), 0, "no put may fail");

    let reopened = FileStore::new(&dir).expect("reopen");
    let got = reopened.get("ns", "key").expect("get").expect("present");
    assert!(got.iter().all(|&byte| byte == got[0]), "whole value");
    assert_eq!(reopened.list_keys("ns").expect("list"), vec!["key"]);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn concurrent_distinct_keys_all_survive_reopen() {
    let dir = temp_dir("distinct");
    let store = Arc::new(FileStore::new(&dir).expect("store"));
    race(8, {
        let store = store.clone();
        move |t| {
            for i in 0..25 {
                store
                    .put("ns", &format!("key-{t}-{i}"), vec![t as u8; 64])
                    .expect("put");
            }
        }
    });
    drop(store);

    // Crash-recovery shape: a fresh instance over the same
    // directory sees every key, sorted, with intact values.
    let reopened = FileStore::new(&dir).expect("reopen");
    let keys = reopened.list_keys("ns").expect("list");
    assert_eq!(keys.len(), 200);
    let mut sorted = keys.clone();
    sorted.sort();
    assert_eq!(keys, sorted);
    for t in 0..8_u8 {
        for i in 0..25 {
            assert_eq!(
                reopened
                    .get("ns", &format!("key-{t}-{i}"))
                    .expect("get")
                    .expect("present"),
                vec![t; 64]
            );
        }
    }
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn crash_leftover_tmp_and_torn_value_do_not_poison_reopen() {
    let dir = temp_dir("crash");
    {
        let store = FileStore::new(&dir).expect("store");
        store.put("ns", "key", b"committed".to_vec()).expect("put");
    }
    // Simulate a crash mid-write: a torn temporary file beside the
    // committed value, plus a garbage file that is not a key.
    let ns_dir = std::fs::read_dir(&dir)
        .expect("read base")
        .next()
        .expect("ns dir")
        .expect("entry")
        .path();
    std::fs::write(ns_dir.join(".tmp-99999-0"), b"torn-partial").expect("leftover tmp");
    std::fs::write(ns_dir.join("not-a-key!!"), b"garbage").expect("garbage file");

    let reopened = FileStore::new(&dir).expect("reopen");
    assert_eq!(
        reopened.get("ns", "key").expect("get").as_deref(),
        Some(b"committed".as_slice()),
        "committed value survives; torn tmp is never read"
    );
    assert_eq!(reopened.list_keys("ns").expect("list"), vec!["key"]);

    // The store keeps working after recovery, and delete is final:
    // a deleted key does not resurrect on reopen.
    reopened
        .put("ns", "key", b"after-crash".to_vec())
        .expect("put");
    reopened.delete("ns", "key").expect("delete");
    drop(reopened);
    let reopened = FileStore::new(&dir).expect("reopen again");
    assert_eq!(reopened.get("ns", "key").expect("get"), None);
    assert!(reopened.list_keys("ns").expect("list").is_empty());
    let _ = std::fs::remove_dir_all(&dir);
}

// ---------------------------------------------------------------------
// Audit + hand: concurrent append, checkpoint, crash restore
// ---------------------------------------------------------------------

#[test]
fn concurrent_audit_append_keeps_one_verifiable_chain() {
    let log = Arc::new(Mutex::new(AuditLog::new()));
    race(8, {
        let log = log.clone();
        move |t| {
            for i in 0..50 {
                log.lock().expect("lock").append(
                    1_000 + i,
                    format!("seat-{t}"),
                    "act",
                    format!("entry {i}"),
                );
            }
        }
    });
    let log = log.lock().expect("lock");
    assert_eq!(log.len(), 400);
    assert_eq!(log.verify(), Ok(()));
    assert_eq!(log.verify_checkpoint(log.len(), log.head_hash()), Ok(()));
    let seqs: Vec<u64> = log.entries().iter().map(|e| e.seq()).collect();
    assert_eq!(seqs, (0..400).collect::<Vec<_>>(), "seqs dense, in order");
}

#[test]
fn torn_or_truncated_audit_bytes_fail_closed_at_checkpoint() {
    let mut log = AuditLog::new();
    for i in 0..5 {
        log.append(100 + i, "muse", "act", format!("entry {i}"));
    }
    let (len, head) = (log.len(), log.head_hash());
    let bytes = log.to_bytes();

    // Torn write: every strict prefix is rejected by the codec,
    // never parsed into a shorter-but-trusted log.
    for cut in [0, 3, 4, 11, bytes.len() / 2, bytes.len() - 1] {
        assert_eq!(
            AuditLog::from_bytes(&bytes[..cut]).unwrap_err(),
            DecodeError::Truncated,
            "prefix of {cut} bytes"
        );
    }
    // Trailing garbage is rejected too.
    let mut extended = bytes.clone();
    extended.push(0);
    assert_eq!(
        AuditLog::from_bytes(&extended).unwrap_err(),
        DecodeError::TrailingBytes
    );

    // A cleanly truncated tail (valid prefix chain) is caught only
    // by the checkpoint anchor: length/head mismatch, fail closed.
    let mut prefix = AuditLog::new();
    for i in 0..3 {
        prefix.append(100 + i, "muse", "act", format!("entry {i}"));
    }
    assert_eq!(prefix.verify(), Ok(()), "prefix chain alone verifies");
    assert_eq!(
        prefix.verify_checkpoint(len, head),
        Err(CheckpointError::LengthMismatch {
            expected: len,
            actual: 3,
        })
    );

    // The intact bytes round-trip and pass the checkpoint.
    let restored = AuditLog::from_bytes(&bytes).expect("round trip");
    assert_eq!(restored.verify_checkpoint(len, head), Ok(()));
}

struct CountingExecutor {
    calls: Arc<AtomicUsize>,
}

impl Executor for CountingExecutor {
    fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
        self.calls.fetch_add(1, Ordering::SeqCst);
        Ok("tapped".to_owned())
    }
}

fn tap_command(id: &str) -> Command {
    Command {
        id: id.to_owned(),
        actor: "muse".to_owned(),
        action: Action::Tap { x: 500, y: 500 },
        target: Target::own_app(),
        risk: Risk::Normal,
        timeout_ms: 5_000,
        user_confirmed: false,
    }
}

#[test]
fn concurrent_hand_submit_same_id_executes_exactly_once() {
    let engine = Arc::new(Mutex::new(HandEngine::new()));
    let calls = Arc::new(AtomicUsize::new(0));
    let outcomes = race(8, {
        let engine = engine.clone();
        let calls = calls.clone();
        move |_| {
            let mut exec = CountingExecutor {
                calls: calls.clone(),
            };
            engine
                .lock()
                .expect("lock")
                .submit(1_000, &tap_command("cmd-race"), &mut exec)
        }
    });
    assert_eq!(calls.load(Ordering::SeqCst), 1, "executor ran once");
    assert_eq!(
        outcomes
            .iter()
            .filter(|o| matches!(o, Ok(Outcome::Executed(_))))
            .count(),
        1
    );
    assert!(outcomes.iter().all(|o| matches!(
        o,
        Ok(Outcome::Executed(_)) | Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    )));
    assert!(engine.lock().expect("lock").verify_audit());
}

#[test]
fn hand_restore_after_crash_mid_execution_denies_replay() {
    // Crash shape: the allow record landed, the outcome record did
    // not (executed-but-unrecorded, or crash mid-execution). After
    // restore the id stays denied; a fresh id still runs, and the
    // chain continues from the restored anchor.
    let mut log = AuditLog::new();
    log.append(1_000, "muse", "hand_allowed", "cmd-crash: gate allow");
    let (anchor_len, anchor_head) = (log.len(), log.head_hash());

    let mut restored = HandEngine::restore(log, anchor_len, anchor_head, false);
    assert!(restored.verify_audit());
    let calls = Arc::new(AtomicUsize::new(0));
    let mut exec = CountingExecutor {
        calls: calls.clone(),
    };
    assert_eq!(
        restored.submit(1_100, &tap_command("cmd-crash"), &mut exec),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(calls.load(Ordering::SeqCst), 0, "never re-executed");
    assert_eq!(
        restored.submit(1_200, &tap_command("cmd-fresh"), &mut exec),
        Ok(Outcome::Executed("tapped".to_owned()))
    );
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    assert!(restored.verify_audit());
}

#[test]
fn audit_persisted_through_file_store_recovers_after_reopen() {
    // Cross-crate crash recovery: hand audit bytes committed to a
    // FileStore, process "dies" (drop everything), reopen +
    // restore: executed id still denied, checkpoint verifies.
    let dir = temp_dir("audit-store");
    let (anchor_len, anchor_head) = {
        let mut engine = HandEngine::new();
        let calls = Arc::new(AtomicUsize::new(0));
        let mut exec = CountingExecutor { calls };
        engine
            .submit(1_000, &tap_command("cmd-1"), &mut exec)
            .expect("submit");
        let store = FileStore::new(&dir).expect("store");
        store
            .put("audit", "log", engine.audit().to_bytes())
            .expect("persist audit");
        engine.audit_anchor()
    };

    let store = FileStore::new(&dir).expect("reopen store");
    let bytes = store.get("audit", "log").expect("get").expect("present");
    let log = AuditLog::from_bytes(&bytes).expect("decode");
    assert_eq!(log.verify_checkpoint(anchor_len, anchor_head), Ok(()));
    let mut restored = HandEngine::restore(log, anchor_len, anchor_head, false);
    let calls = Arc::new(AtomicUsize::new(0));
    let mut exec = CountingExecutor {
        calls: calls.clone(),
    };
    assert_eq!(
        restored.submit(1_100, &tap_command("cmd-1"), &mut exec),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    let _ = std::fs::remove_dir_all(&dir);
}
