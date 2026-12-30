//! PersistentHand: hand audit + anchor + emergency-stop latch
//! survive restart as one two-slot `WCH1` record; nothing
//! executes before its `hand_allowed` record is durable.

use std::cell::{Cell, RefCell};
use std::collections::HashSet;
use std::rc::Rc;

use wc_audit::AuditLog;
use wc_hand::{Action, Command, DenyReason, Executor, HandError, Outcome, Risk, Target};
use wc_runtime::{PersistentHand, RuntimeError};
use wc_storage::{MemoryStore, StorageError, Store};

const NS: &str = "runtime-hand";

fn cmd(id: &str) -> Command {
    Command {
        id: id.to_string(),
        actor: "muse".to_string(),
        action: Action::Tap { x: 10, y: 20 },
        target: Target::own_app(),
        risk: Risk::Normal,
        timeout_ms: 1_000,
        user_confirmed: false,
    }
}

#[derive(Clone, Default)]
struct CountingExecutor {
    calls: Rc<Cell<usize>>,
}

impl Executor for CountingExecutor {
    fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
        self.calls.set(self.calls.get() + 1);
        Ok("tapped".to_string())
    }
}

/// Store wrapper with per-key put failures. `fail` keys error
/// without landing; `land_then_fail` keys land and still error
/// (ambiguous acknowledgement).
#[derive(Clone)]
struct TestStore {
    inner: Rc<MemoryStore>,
    fail: Rc<RefCell<HashSet<String>>>,
    land_then_fail: Rc<RefCell<HashSet<String>>>,
}

impl TestStore {
    fn new() -> Self {
        Self {
            inner: Rc::new(MemoryStore::new()),
            fail: Rc::new(RefCell::new(HashSet::new())),
            land_then_fail: Rc::new(RefCell::new(HashSet::new())),
        }
    }

    fn slot(&self, key: &str) -> Option<Vec<u8>> {
        self.inner.get(NS, key).unwrap()
    }

    fn put_raw(&self, key: &str, value: Vec<u8>) {
        self.inner.put(NS, key, value).unwrap();
    }
}

impl Store for TestStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        self.inner.get(namespace, key)
    }

    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        if self.land_then_fail.borrow().contains(key) {
            self.inner.put(namespace, key, value)?;
            return Err(StorageError::Io(std::io::Error::other(
                "landed then failed",
            )));
        }
        if self.fail.borrow().contains(key) {
            return Err(StorageError::Io(std::io::Error::other("put failed")));
        }
        self.inner.put(namespace, key, value)
    }

    fn delete(&self, namespace: &str, key: &str) -> Result<(), StorageError> {
        self.inner.delete(namespace, key)
    }

    fn list_keys(&self, namespace: &str) -> Result<Vec<String>, StorageError> {
        self.inner.list_keys(namespace)
    }
}

/// Independent `WCH1` encoder: the tests pin the format instead
/// of trusting the implementation's own encoder.
fn encode_record(generation: u64, stopped: bool, audit: &AuditLog) -> Vec<u8> {
    let audit_bytes = audit.to_bytes();
    let mut out = Vec::new();
    out.extend_from_slice(b"WCH1");
    out.extend_from_slice(&generation.to_le_bytes());
    out.push(u8::from(stopped));
    out.extend_from_slice(&(audit.len() as u64).to_le_bytes());
    out.extend_from_slice(&audit.head_hash().to_le_bytes());
    out.extend_from_slice(&(audit_bytes.len() as u32).to_le_bytes());
    out.extend_from_slice(&audit_bytes);
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in &out {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    out.extend_from_slice(&hash.to_le_bytes());
    out
}

#[test]
fn executed_command_stays_denied_after_reopen() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    assert_eq!(hand.generation(), 0);
    let mut exec = CountingExecutor::default();
    assert_eq!(
        hand.submit(100, &cmd("c1"), &mut exec).unwrap(),
        Outcome::Executed("tapped".to_string())
    );
    assert_eq!(exec.calls.get(), 1);
    // hand_allowed + hand_executed, one generation each.
    assert_eq!(hand.generation(), 2);
    assert!(hand.engine().verify_audit());
    drop(hand);

    let mut hand = PersistentHand::open(store).unwrap();
    assert!(!hand.recovered_from_backup());
    assert_eq!(hand.generation(), 2);
    assert_eq!(
        hand.submit(200, &cmd("c1"), &mut exec).unwrap(),
        Outcome::Denied(DenyReason::DuplicateCommand)
    );
    assert_eq!(exec.calls.get(), 1, "replay must not re-execute");
}

#[test]
fn emergency_stop_survives_reopen_until_reset_persists() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    hand.emergency_stop(100, "funk").unwrap();
    assert!(hand.is_stopped());
    drop(hand);

    let mut hand = PersistentHand::open(store.clone()).unwrap();
    assert!(hand.is_stopped(), "stop must survive restart");
    let mut exec = CountingExecutor::default();
    assert_eq!(
        hand.submit(200, &cmd("c1"), &mut exec).unwrap(),
        Outcome::Denied(DenyReason::EmergencyStop)
    );
    assert_eq!(exec.calls.get(), 0);
    hand.reset_stop(300, "funk").unwrap();
    assert!(!hand.is_stopped());
    drop(hand);

    let mut hand = PersistentHand::open(store).unwrap();
    assert!(!hand.is_stopped());
    assert_eq!(
        hand.submit(400, &cmd("c1"), &mut exec).unwrap(),
        Outcome::Executed("tapped".to_string())
    );
    assert_eq!(exec.calls.get(), 1);
}

#[test]
fn allowed_persist_failure_never_reaches_executor() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    store.fail.borrow_mut().insert("backup".to_string());
    let mut exec = CountingExecutor::default();
    let err = hand.submit(100, &cmd("c1"), &mut exec).unwrap_err();
    assert!(matches!(err, RuntimeError::Storage(_)), "got {err:?}");
    assert_eq!(exec.calls.get(), 0, "nothing runs before intent is durable");
    assert!(hand.needs_reopen());
    // Poisoned: further submits refused before the executor.
    let err = hand.submit(200, &cmd("c2"), &mut exec).unwrap_err();
    assert!(matches!(err, RuntimeError::HandPoisoned), "got {err:?}");
    assert_eq!(exec.calls.get(), 0);
    drop(hand);

    // Nothing landed, so after reopen the command may run.
    store.fail.borrow_mut().clear();
    let mut hand = PersistentHand::open(store).unwrap();
    assert_eq!(
        hand.submit(300, &cmd("c1"), &mut exec).unwrap(),
        Outcome::Executed("tapped".to_string())
    );
    assert_eq!(exec.calls.get(), 1);
}

#[test]
fn ambiguous_allowed_write_denies_replay_after_reopen() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    // Backup lands, primary fails: hand_allowed is durable in
    // one slot but the submit reports failure and never runs.
    store.fail.borrow_mut().insert("primary".to_string());
    let mut exec = CountingExecutor::default();
    assert!(hand.submit(100, &cmd("c1"), &mut exec).is_err());
    assert_eq!(exec.calls.get(), 0);
    assert!(hand.needs_reopen());
    drop(hand);

    store.fail.borrow_mut().clear();
    let mut hand = PersistentHand::open(store).unwrap();
    assert!(hand.recovered_from_backup());
    // Dangling hand_allowed = possibly executed: deny replay.
    assert_eq!(
        hand.submit(200, &cmd("c1"), &mut exec).unwrap(),
        Outcome::Denied(DenyReason::DuplicateCommand)
    );
    assert_eq!(exec.calls.get(), 0);
}

#[test]
fn outcome_persist_failure_is_not_success_and_stays_denied() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    // Fail only the hand_executed persist: arm the failure from
    // inside the executor, after hand_allowed already landed.
    struct ArmFailure {
        store: TestStore,
        calls: Rc<Cell<usize>>,
    }
    impl Executor for ArmFailure {
        fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
            self.calls.set(self.calls.get() + 1);
            self.store.fail.borrow_mut().insert("primary".to_string());
            Ok("tapped".to_string())
        }
    }
    let calls = Rc::new(Cell::new(0));
    let mut exec = ArmFailure {
        store: store.clone(),
        calls: calls.clone(),
    };
    let err = hand.submit(100, &cmd("c1"), &mut exec).unwrap_err();
    assert!(matches!(err, RuntimeError::Storage(_)), "got {err:?}");
    assert_eq!(calls.get(), 1, "it did execute");
    assert!(hand.needs_reopen());
    drop(hand);

    store.fail.borrow_mut().clear();
    let mut hand = PersistentHand::open(store).unwrap();
    assert!(hand.recovered_from_backup());
    let mut exec = CountingExecutor::default();
    assert_eq!(
        hand.submit(200, &cmd("c1"), &mut exec).unwrap(),
        Outcome::Denied(DenyReason::DuplicateCommand)
    );
    assert_eq!(exec.calls.get(), 0);
}

#[test]
fn emergency_stop_latches_and_retries_while_poisoned() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    store.fail.borrow_mut().insert("backup".to_string());
    let err = hand.emergency_stop(100, "funk").unwrap_err();
    assert!(matches!(err, RuntimeError::Storage(_)), "got {err:?}");
    assert!(hand.is_stopped(), "latch holds in this instance");
    assert!(hand.needs_reopen());
    // Reset is refused on unarbitrated state.
    assert!(matches!(
        hand.reset_stop(200, "funk").unwrap_err(),
        RuntimeError::HandPoisoned
    ));
    assert!(hand.is_stopped());
    // Stop retry is allowed while poisoned and makes it durable.
    store.fail.borrow_mut().clear();
    hand.emergency_stop(300, "funk").unwrap();
    drop(hand);

    let hand = PersistentHand::open(store).unwrap();
    assert!(hand.is_stopped());
}

#[test]
fn reset_persist_failure_keeps_latch_and_reopen_arbitrates() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    hand.emergency_stop(100, "funk").unwrap();
    // Backup lands the reset, primary fails: ambiguous ack.
    store.fail.borrow_mut().insert("primary".to_string());
    assert!(hand.reset_stop(200, "funk").is_err());
    assert!(hand.is_stopped(), "latch restored in this instance");
    assert!(hand.needs_reopen());
    drop(hand);

    store.fail.borrow_mut().clear();
    let hand = PersistentHand::open(store).unwrap();
    assert!(hand.recovered_from_backup());
    assert!(!hand.is_stopped(), "landed reset wins on reopen");
}

#[test]
fn corrupt_slot_repaired_both_corrupt_fail_closed_unchanged() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    hand.emergency_stop(100, "funk").unwrap();
    drop(hand);
    let good = store.slot("primary").unwrap();

    // One corrupt slot: repaired from the valid partner.
    let mut corrupt = good.clone();
    corrupt[20] ^= 0xff;
    store.put_raw("primary", corrupt);
    let hand = PersistentHand::open(store.clone()).unwrap();
    assert!(hand.is_stopped());
    assert!(hand.recovered_from_backup());
    assert_eq!(store.slot("primary").unwrap(), good);
    drop(hand);

    // Both corrupt: fail closed, bytes untouched.
    store.put_raw("primary", b"junk-primary".to_vec());
    store.put_raw("backup", b"junk-backup".to_vec());
    let err = PersistentHand::open(store.clone()).unwrap_err();
    assert!(
        matches!(err, RuntimeError::CorruptHandSlots { .. }),
        "got {err:?}"
    );
    assert_eq!(store.slot("primary").unwrap(), b"junk-primary");
    assert_eq!(store.slot("backup").unwrap(), b"junk-backup");

    // Single corrupt slot with no partner: also fail closed,
    // never start fresh over it.
    let store = TestStore::new();
    store.put_raw("backup", b"junk".to_vec());
    let err = PersistentHand::open(store.clone()).unwrap_err();
    assert!(matches!(err, RuntimeError::CorruptHand(_)), "got {err:?}");
    assert_eq!(store.slot("backup").unwrap(), b"junk");
    assert_eq!(store.slot("primary"), None);
}

#[test]
fn diverged_slots_fail_closed_unchanged() {
    let mut audit_a = AuditLog::new();
    audit_a.append(100, "funk", "emergency_stop", "hand: latch set");
    let mut audit_b = AuditLog::new();
    audit_b.append(100, "muse", "hand_allowed", "c1: gate allow");

    // Equal generation, different bytes.
    let store = TestStore::new();
    let primary = encode_record(3, true, &audit_a);
    let backup = encode_record(3, false, &audit_a);
    store.put_raw("primary", primary.clone());
    store.put_raw("backup", backup.clone());
    let err = PersistentHand::open(store.clone()).unwrap_err();
    assert!(
        matches!(err, RuntimeError::CorruptHandSlots { .. }),
        "got {err:?}"
    );
    assert_eq!(store.slot("primary").unwrap(), primary);
    assert_eq!(store.slot("backup").unwrap(), backup);

    // Higher generation whose audit does not extend the older
    // slot's audit (forked / rolled back).
    let store = TestStore::new();
    let primary = encode_record(3, true, &audit_a);
    let backup = encode_record(4, false, &audit_b);
    store.put_raw("primary", primary.clone());
    store.put_raw("backup", backup.clone());
    let err = PersistentHand::open(store.clone()).unwrap_err();
    assert!(
        matches!(err, RuntimeError::CorruptHandSlots { .. }),
        "got {err:?}"
    );
    assert_eq!(store.slot("primary").unwrap(), primary);
    assert_eq!(store.slot("backup").unwrap(), backup);

    // Higher generation extending the older audit wins and
    // repairs the stale slot, stop state included.
    let mut extended = audit_a.clone();
    extended.append(200, "funk", "emergency_stop_reset", "hand: latch cleared");
    let store = TestStore::new();
    store.put_raw("primary", encode_record(3, true, &audit_a));
    let winner = encode_record(4, false, &extended);
    store.put_raw("backup", winner.clone());
    let hand = PersistentHand::open(store.clone()).unwrap();
    assert!(!hand.is_stopped());
    assert!(hand.recovered_from_backup());
    assert_eq!(hand.generation(), 4);
    assert_eq!(store.slot("primary").unwrap(), winner);
}

#[test]
fn strict_record_decode_rejects_crafted_records() {
    let audit = AuditLog::new();
    for (tag, mut bytes) in [
        ("generation zero", encode_record(0, false, &audit)),
        ("bad stopped byte", encode_record(1, false, &audit)),
        ("anchor mismatch", encode_record(1, false, &audit)),
        ("trailing byte", encode_record(1, false, &audit)),
    ] {
        match tag {
            "bad stopped byte" => {
                bytes[12] = 2;
                // Re-checksum so only the stopped byte is wrong.
                let (body, _) = bytes.split_at(bytes.len() - 8);
                let mut hash = 0xcbf2_9ce4_8422_2325u64;
                for byte in body {
                    hash ^= u64::from(*byte);
                    hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
                }
                let n = bytes.len();
                bytes[n - 8..].copy_from_slice(&hash.to_le_bytes());
            }
            "anchor mismatch" => {
                // Claim one entry the audit does not hold, with a
                // valid checksum over the lie.
                bytes[13] = 1;
                let (body, _) = bytes.split_at(bytes.len() - 8);
                let mut hash = 0xcbf2_9ce4_8422_2325u64;
                for byte in body {
                    hash ^= u64::from(*byte);
                    hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
                }
                let n = bytes.len();
                bytes[n - 8..].copy_from_slice(&hash.to_le_bytes());
            }
            "trailing byte" => bytes.push(0),
            _ => {}
        }
        let store = TestStore::new();
        store.put_raw("primary", bytes.clone());
        let err = PersistentHand::open(store.clone()).unwrap_err();
        assert!(
            matches!(err, RuntimeError::CorruptHand(_)),
            "{tag}: got {err:?}"
        );
        assert_eq!(store.slot("primary").unwrap(), bytes, "{tag} untouched");
    }
}

#[test]
fn generation_exhausted_refuses_before_executor_but_stop_latches() {
    let store = TestStore::new();
    let record = encode_record(u64::MAX, false, &AuditLog::new());
    store.put_raw("primary", record.clone());
    store.put_raw("backup", record);
    let mut hand = PersistentHand::open(store).unwrap();
    let mut exec = CountingExecutor::default();
    let err = hand.submit(100, &cmd("c1"), &mut exec).unwrap_err();
    assert!(
        matches!(err, RuntimeError::HandGenerationExhausted),
        "got {err:?}"
    );
    assert_eq!(exec.calls.get(), 0);
    assert!(hand.needs_reopen());
    // Emergency stop still latches in memory and reports that
    // it could not be made durable.
    let err = hand.emergency_stop(200, "funk").unwrap_err();
    assert!(
        matches!(err, RuntimeError::HandGenerationExhausted),
        "got {err:?}"
    );
    assert!(hand.is_stopped());
}

#[test]
fn land_then_fail_primary_is_arbitrated_on_reopen() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    store
        .land_then_fail
        .borrow_mut()
        .insert("primary".to_string());
    let mut exec = CountingExecutor::default();
    // hand_allowed lands in both slots but primary reports an
    // error: ambiguous, executor never called, instance poisoned.
    assert!(hand.submit(100, &cmd("c1"), &mut exec).is_err());
    assert_eq!(exec.calls.get(), 0);
    assert!(hand.needs_reopen());
    drop(hand);

    store.land_then_fail.borrow_mut().clear();
    let mut hand = PersistentHand::open(store).unwrap();
    assert_eq!(
        hand.submit(200, &cmd("c1"), &mut exec).unwrap(),
        Outcome::Denied(DenyReason::DuplicateCommand)
    );
    assert_eq!(exec.calls.get(), 0);
}

#[test]
fn emergency_stop_with_invalid_actor_still_persists_latch() {
    let store = TestStore::new();
    let mut hand = PersistentHand::open(store.clone()).unwrap();
    // Empty actor: the audit append is rejected, but the latch
    // itself is persisted and the error surfaces.
    assert!(hand.emergency_stop(100, "").is_err());
    assert!(hand.is_stopped());
    assert!(!hand.needs_reopen(), "persist succeeded");
    drop(hand);
    let hand = PersistentHand::open(store).unwrap();
    assert!(hand.is_stopped(), "latch durable despite audit rejection");
}
