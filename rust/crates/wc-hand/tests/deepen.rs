//! Deepen negatives for wc-hand: timeout, cancel, error mapping
//! and concurrency. Public API only; deterministic sync (Barrier /
//! channels), no sleep-based timing.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Barrier, Mutex};
use std::time::Duration;
use wc_hand::{
    decide, ensure_within_timeout, ensure_within_timeout_duration, validate, Action, Command,
    Decision, DenyReason, Executor, HandEngine, HandError, Outcome, Risk, Target,
    MAX_AUDIT_DETAIL_BYTES, MAX_TIMEOUT_MS,
};

fn cmd(id: &str) -> Command {
    Command {
        id: id.to_string(),
        actor: "muse3".to_string(),
        action: Action::Tap { x: 1, y: 1 },
        target: Target::own_app(),
        risk: Risk::Normal,
        timeout_ms: 5_000,
        user_confirmed: true,
    }
}

fn other(id: &str, risk: Risk, confirmed: bool) -> Command {
    let mut c = cmd(id);
    c.target = Target {
        package: "com.example.other".to_string(),
        password_field: false,
    };
    c.risk = risk;
    c.user_confirmed = confirmed;
    c
}

#[derive(Default)]
struct Counting {
    calls: usize,
    seen_timeout_ms: u64,
}

impl Executor for Counting {
    fn execute(&mut self, cmd: &Command) -> Result<String, HandError> {
        self.calls += 1;
        self.seen_timeout_ms = cmd.timeout_ms;
        Ok("done".to_string())
    }
}

struct Fixed(Result<String, HandError>, usize);

impl Executor for Fixed {
    fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
        self.1 += 1;
        self.0.clone()
    }
}

fn audit_count(engine: &HandEngine, action: &str) -> usize {
    engine
        .audit()
        .entries()
        .iter()
        .filter(|e| e.action() == action)
        .count()
}

// ---------- timeout ----------

#[test]
fn timeout_zero_and_over_max_rejected_never_executed() {
    for bad in [0, MAX_TIMEOUT_MS + 1, u64::MAX] {
        let mut c = cmd("t-bad");
        c.timeout_ms = bad;
        assert_eq!(validate(&c), Err(HandError::TimeoutOutOfRange));
        assert_eq!(
            decide(&c, false),
            Decision::Denied(DenyReason::InvalidCommand)
        );
        let mut engine = HandEngine::new();
        let mut exec = Counting::default();
        assert_eq!(
            engine.submit(1000, &c, &mut exec),
            Ok(Outcome::Denied(DenyReason::InvalidCommand))
        );
        assert_eq!(exec.calls, 0);
        assert_eq!(audit_count(&engine, "hand_denied"), 1);
        assert!(engine.verify_audit());
    }
}

#[test]
fn timeout_boundaries_one_and_max_execute_with_exact_limit() {
    for ok in [1, MAX_TIMEOUT_MS] {
        let mut c = cmd("t-ok");
        c.timeout_ms = ok;
        assert_eq!(validate(&c), Ok(()));
    }
    // Executing against a 1ms deadline would be a scheduling race;
    // the exact-limit semantics are pinned deterministically in
    // deadline_check_* below. MAX is far above real elapsed.
    let mut c = cmd("t-ok");
    c.timeout_ms = MAX_TIMEOUT_MS;
    let mut engine = HandEngine::new();
    let mut exec = Counting::default();
    assert_eq!(
        engine.submit(1000, &c, &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec.seen_timeout_ms, MAX_TIMEOUT_MS);
    assert_eq!(exec.calls, 1);
}

#[test]
fn deadline_check_exact_limit_in_time_one_over_times_out() {
    let mut c = cmd("t-deadline");
    c.timeout_ms = 100;
    assert_eq!(ensure_within_timeout(&c, 0), Ok(()));
    assert_eq!(ensure_within_timeout(&c, 99), Ok(()));
    assert_eq!(ensure_within_timeout(&c, 100), Ok(()));
    assert_eq!(
        ensure_within_timeout(&c, 101),
        Err(HandError::Timeout {
            timeout_ms: 100,
            elapsed_ms: 101
        })
    );
    assert_eq!(
        ensure_within_timeout(&c, u64::MAX),
        Err(HandError::Timeout {
            timeout_ms: 100,
            elapsed_ms: u64::MAX
        })
    );
}

#[test]
fn deadline_check_sub_millisecond_over_limit_times_out() {
    let mut c = cmd("t-subms");
    c.timeout_ms = 100;
    assert_eq!(
        ensure_within_timeout_duration(&c, Duration::from_millis(100)),
        Ok(())
    );
    // 100.9ms truncates to 100 whole ms but is over the deadline.
    assert_eq!(
        ensure_within_timeout_duration(&c, Duration::from_micros(100_900)),
        Err(HandError::Timeout {
            timeout_ms: 100,
            elapsed_ms: 101
        })
    );
    assert_eq!(
        ensure_within_timeout_duration(&c, Duration::from_nanos(100_000_001)),
        Err(HandError::Timeout {
            timeout_ms: 100,
            elapsed_ms: 101
        })
    );
}

#[test]
fn executor_timeout_error_is_failure_not_success_and_audited() {
    let mut engine = HandEngine::new();
    let mut exec = Fixed(
        Err(HandError::Timeout {
            timeout_ms: 5_000,
            elapsed_ms: 5_001,
        }),
        0,
    );
    assert_eq!(
        engine.submit(1000, &cmd("t-exec"), &mut exec),
        Err(HandError::Timeout {
            timeout_ms: 5_000,
            elapsed_ms: 5_001
        })
    );
    assert_eq!(exec.1, 1);
    assert_eq!(audit_count(&engine, "hand_failed"), 1);
    assert_eq!(audit_count(&engine, "hand_executed"), 0);
    assert!(!engine.audit_degraded());
    assert!(engine.verify_audit());
    // A timeout does not prove the side effect never happened:
    // the same id is deduped fail-closed, never re-executed.
    let mut retry = Counting::default();
    assert_eq!(
        engine.submit(1001, &cmd("t-exec"), &mut retry),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(retry.calls, 0);
}

struct BadReport;
impl Executor for BadReport {
    fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
        Ok("bad\nreport".to_string())
    }
}

fn restore_of(engine: &HandEngine) -> HandEngine {
    let (anchor_len, anchor_head) = engine.audit_anchor();
    HandEngine::restore(engine.audit().clone(), anchor_len, anchor_head, false)
}

#[test]
fn restore_rebuilds_executed_ids_no_replay() {
    // Success, then restore: same id denied, executor untouched.
    let mut engine = HandEngine::new();
    let mut exec = Counting::default();
    assert_eq!(
        engine.submit(1000, &cmd("r-ok"), &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    let mut restored = restore_of(&engine);
    assert!(restored.verify_audit());
    let mut exec2 = Counting::default();
    assert_eq!(
        restored.submit(1001, &cmd("r-ok"), &mut exec2),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(exec2.calls, 0);
    // A fresh id still runs after restore.
    assert_eq!(
        restored.submit(1002, &cmd("r-fresh"), &mut exec2),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec2.calls, 1);
}

#[test]
fn restore_dedupes_timeout_and_unrecorded_execution() {
    // Executor-reported timeout: uncertain side effect, deduped
    // across restore.
    let mut engine = HandEngine::new();
    let mut exec = Fixed(
        Err(HandError::Timeout {
            timeout_ms: 5_000,
            elapsed_ms: 5_001,
        }),
        0,
    );
    assert!(matches!(
        engine.submit(1000, &cmd("r-timeout"), &mut exec),
        Err(HandError::Timeout { .. })
    ));
    let mut restored = restore_of(&engine);
    let mut exec2 = Counting::default();
    assert_eq!(
        restored.submit(1001, &cmd("r-timeout"), &mut exec2),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(exec2.calls, 0);

    // Executed but the outcome audit record failed (dangling
    // hand_allowed): deduped across restore.
    let mut engine = HandEngine::new();
    let mut bad = BadReport;
    assert!(matches!(
        engine.submit(1000, &cmd("r-unrecorded"), &mut bad),
        Err(HandError::AuditFailed(_))
    ));
    let mut restored = restore_of(&engine);
    let mut exec3 = Counting::default();
    assert_eq!(
        restored.submit(1001, &cmd("r-unrecorded"), &mut exec3),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(exec3.calls, 0);

    // Plain executor failure stays retryable across restore.
    let mut engine = HandEngine::new();
    let mut fail = Fixed(Err(HandError::ExecutorFailed("offline".to_string())), 0);
    assert!(engine.submit(1000, &cmd("r-failed"), &mut fail).is_err());
    let mut restored = restore_of(&engine);
    let mut exec4 = Counting::default();
    assert_eq!(
        restored.submit(1001, &cmd("r-failed"), &mut exec4),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec4.calls, 1);
}

#[test]
fn restore_untrusted_audit_fails_closed() {
    let mut engine = HandEngine::new();
    let mut exec = Counting::default();
    assert_eq!(
        engine.submit(1000, &cmd("r-trust"), &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    let (anchor_len, anchor_head) = engine.audit_anchor();
    let entries = engine.audit().entries().to_vec();
    // Tail-truncated log against the real anchor: untrusted.
    let mut truncated = HandEngine::restore(
        wc_audit::AuditLog::from_entries(entries[..entries.len() - 1].to_vec()),
        anchor_len,
        anchor_head,
        false,
    );
    assert!(!truncated.verify_audit());
    assert!(truncated.audit_degraded());
    let mut exec2 = Counting::default();
    assert!(matches!(
        truncated.submit(1001, &cmd("r-new"), &mut exec2),
        Err(HandError::AuditFailed(_))
    ));
    assert_eq!(exec2.calls, 0);
    assert!(matches!(
        truncated.reset_stop(1002, "feng"),
        Err(HandError::AuditFailed(_))
    ));
}

#[test]
fn command_id_with_audit_separator_rejected() {
    for bad in ["a: b", "a\nb", "a\tb"] {
        let c = cmd(bad);
        assert_eq!(validate(&c), Err(HandError::InvalidField("id")));
        assert_eq!(
            decide(&c, false),
            Decision::Denied(DenyReason::InvalidCommand)
        );
    }
}

// ---------- cancel / emergency stop ----------

#[test]
fn repeated_stop_and_reset_are_idempotent() {
    let mut engine = HandEngine::new();
    // Reset while not stopped: ok, stays runnable.
    engine.reset_stop(1000, "feng").expect("reset idle");
    assert!(!engine.is_stopped());
    engine.emergency_stop(1001, "feng").expect("stop");
    engine.emergency_stop(1002, "feng").expect("stop again");
    assert!(engine.is_stopped());
    let mut exec = Counting::default();
    assert_eq!(
        engine.submit(1003, &cmd("c-1"), &mut exec),
        Ok(Outcome::Denied(DenyReason::EmergencyStop))
    );
    assert_eq!(exec.calls, 0);
    engine.reset_stop(1004, "feng").expect("reset");
    engine.reset_stop(1005, "feng").expect("reset again");
    assert!(!engine.is_stopped());
    assert_eq!(
        engine.submit(1006, &cmd("c-1"), &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec.calls, 1);
    assert!(engine.verify_audit());
}

#[test]
fn stop_with_bad_actor_still_latches_and_marks_degraded() {
    let mut engine = HandEngine::new();
    assert!(matches!(
        engine.emergency_stop(1000, "bad\nactor"),
        Err(HandError::AuditFailed(_))
    ));
    assert!(engine.is_stopped());
    assert!(engine.audit_degraded());
    let mut exec = Counting::default();
    assert_eq!(
        engine.submit(1001, &cmd("c-2"), &mut exec),
        Ok(Outcome::Denied(DenyReason::EmergencyStop))
    );
    assert_eq!(exec.calls, 0);
}

#[test]
fn stop_denies_even_confirmed_dangerous_and_open_app() {
    let mut engine = HandEngine::new();
    engine.emergency_stop(1000, "feng").expect("stop");
    let mut exec = Counting::default();
    let dangerous = other("c-3", Risk::Dangerous, true);
    assert_eq!(
        engine.submit(1001, &dangerous, &mut exec),
        Ok(Outcome::Denied(DenyReason::EmergencyStop))
    );
    let mut open = cmd("c-4");
    open.action = Action::OpenApp {
        package: "com.example.other".to_string(),
    };
    assert_eq!(
        engine.submit(1002, &open, &mut exec),
        Ok(Outcome::Denied(DenyReason::EmergencyStop))
    );
    assert_eq!(exec.calls, 0);
    assert!(engine.verify_audit());
}

#[test]
fn executed_then_stop_then_same_id_never_reexecutes() {
    let mut engine = HandEngine::new();
    let mut exec = Counting::default();
    assert_eq!(
        engine.submit(1000, &cmd("c-5"), &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    engine.emergency_stop(1001, "feng").expect("stop");
    assert_eq!(
        engine.submit(1002, &cmd("c-5"), &mut exec),
        Ok(Outcome::Denied(DenyReason::EmergencyStop))
    );
    engine.reset_stop(1003, "feng").expect("reset");
    assert_eq!(
        engine.submit(1004, &cmd("c-5"), &mut exec),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(exec.calls, 1);
    assert!(engine.verify_audit());
}

// ---------- error mapping ----------

#[test]
fn needs_confirmation_is_not_executed_and_confirmed_retry_runs_once() {
    let mut engine = HandEngine::new();
    let mut exec = Counting::default();
    let unconfirmed = other("e-1", Risk::Dangerous, false);
    assert_eq!(
        engine.submit(1000, &unconfirmed, &mut exec),
        Ok(Outcome::NeedsConfirmation)
    );
    assert_eq!(exec.calls, 0);
    assert_eq!(audit_count(&engine, "hand_needs_confirmation"), 1);
    let confirmed = other("e-1", Risk::Dangerous, true);
    assert_eq!(
        engine.submit(1001, &confirmed, &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec.calls, 1);
    assert!(engine.verify_audit());
}

#[test]
fn abnormal_success_reports_fail_closed() {
    for report in [
        String::new(),
        "   ".to_string(),
        "bad\nreport".to_string(),
        "x".repeat(MAX_AUDIT_DETAIL_BYTES + 1),
    ] {
        let mut engine = HandEngine::new();
        let mut exec = Fixed(Ok(report), 0);
        assert!(matches!(
            engine.submit(1000, &cmd("e-2"), &mut exec),
            Err(HandError::AuditFailed(_))
        ));
        assert_eq!(exec.1, 1);
        assert!(engine.audit_degraded());
        assert_eq!(audit_count(&engine, "hand_executed"), 0);
        // It did run: a retry must not execute a second time.
        let mut retry = Counting::default();
        assert_eq!(
            engine.submit(1001, &cmd("e-2"), &mut retry),
            Ok(Outcome::Denied(DenyReason::DuplicateCommand))
        );
        assert_eq!(retry.calls, 0);
    }
}

#[test]
fn abnormal_executor_errors_preserved_and_degrade_audit() {
    for msg in [
        "bad\nerror".to_string(),
        "x".repeat(MAX_AUDIT_DETAIL_BYTES + 1),
    ] {
        let mut engine = HandEngine::new();
        let err = HandError::ExecutorFailed(msg);
        let mut exec = Fixed(Err(err.clone()), 0);
        assert_eq!(engine.submit(1000, &cmd("e-3"), &mut exec), Err(err));
        assert!(engine.audit_degraded());
        assert_eq!(audit_count(&engine, "hand_executed"), 0);
    }
    // Empty executor error message: original error still surfaces.
    let mut engine = HandEngine::new();
    let mut exec = Fixed(Err(HandError::ExecutorFailed(String::new())), 0);
    assert_eq!(
        engine.submit(1000, &cmd("e-4"), &mut exec),
        Err(HandError::ExecutorFailed(String::new()))
    );
    assert_eq!(audit_count(&engine, "hand_failed"), 1);
    assert!(engine.verify_audit());
}

#[test]
fn audit_failure_before_execution_blocks_executor() {
    // Negative timestamp, control char in actor, over-long id:
    // the hand_allowed record fails, so nothing may execute.
    let mut cases: Vec<(i64, Command)> = vec![(-1, cmd("e-5"))];
    let mut bad_actor = cmd("e-6");
    bad_actor.actor = "bad\nactor".to_string();
    cases.push((1000, bad_actor));
    cases.push((1000, cmd(&"i".repeat(600))));
    for (at_ms, c) in cases {
        let mut engine = HandEngine::new();
        let mut exec = Counting::default();
        assert!(matches!(
            engine.submit(at_ms, &c, &mut exec),
            Err(HandError::AuditFailed(_))
        ));
        assert_eq!(exec.calls, 0);
    }
}

#[test]
fn validation_and_password_denials_never_reach_executor() {
    let mut engine = HandEngine::new();
    let mut exec = Counting::default();
    let mut invalid = cmd("e-7");
    invalid.action = Action::InputText {
        text: "bad\ntext".to_string(),
    };
    assert_eq!(
        engine.submit(1000, &invalid, &mut exec),
        Ok(Outcome::Denied(DenyReason::InvalidCommand))
    );
    let mut password = cmd("e-8");
    password.target.password_field = true;
    assert_eq!(
        engine.submit(1001, &password, &mut exec),
        Ok(Outcome::Denied(DenyReason::PasswordField))
    );
    assert_eq!(exec.calls, 0);
    assert_eq!(audit_count(&engine, "hand_denied"), 2);
    assert!(engine.verify_audit());
}

#[test]
fn executor_failed_retry_same_id_can_succeed_then_dedupes() {
    let mut engine = HandEngine::new();
    let mut failing = Fixed(Err(HandError::ExecutorFailed("offline".to_string())), 0);
    assert!(engine.submit(1000, &cmd("e-9"), &mut failing).is_err());
    let mut exec = Counting::default();
    assert_eq!(
        engine.submit(1001, &cmd("e-9"), &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(
        engine.submit(1002, &cmd("e-9"), &mut exec),
        Ok(Outcome::Denied(DenyReason::DuplicateCommand))
    );
    assert_eq!(exec.calls, 1);
    assert!(engine.verify_audit());
}

// ---------- concurrency ----------

struct SharedExec(Arc<AtomicUsize>);

impl Executor for SharedExec {
    fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
        self.0.fetch_add(1, Ordering::SeqCst);
        Ok("done".to_string())
    }
}

#[test]
fn concurrent_distinct_commands_each_execute_once_audit_intact() {
    let engine = Arc::new(Mutex::new(HandEngine::new()));
    let calls = Arc::new(AtomicUsize::new(0));
    let barrier = Arc::new(Barrier::new(9));
    let mut handles = Vec::new();
    for i in 0..8 {
        let engine = Arc::clone(&engine);
        let calls = Arc::clone(&calls);
        let barrier = Arc::clone(&barrier);
        handles.push(std::thread::spawn(move || {
            barrier.wait();
            let mut exec = SharedExec(calls);
            engine.lock().expect("engine lock").submit(
                1000 + i,
                &cmd(&format!("cc-{i}")),
                &mut exec,
            )
        }));
    }
    barrier.wait();
    for h in handles {
        assert_eq!(
            h.join().expect("thread"),
            Ok(Outcome::Executed("done".to_string()))
        );
    }
    assert_eq!(calls.load(Ordering::SeqCst), 8);
    let engine = engine.lock().expect("engine lock");
    assert_eq!(audit_count(&engine, "hand_executed"), 8);
    assert!(engine.verify_audit());
}

#[test]
fn concurrent_same_command_executes_exactly_once() {
    let engine = Arc::new(Mutex::new(HandEngine::new()));
    let calls = Arc::new(AtomicUsize::new(0));
    let barrier = Arc::new(Barrier::new(9));
    let mut handles = Vec::new();
    for _ in 0..8 {
        let engine = Arc::clone(&engine);
        let calls = Arc::clone(&calls);
        let barrier = Arc::clone(&barrier);
        handles.push(std::thread::spawn(move || {
            barrier.wait();
            let mut exec = SharedExec(calls);
            engine
                .lock()
                .expect("engine lock")
                .submit(1000, &cmd("cc-same"), &mut exec)
        }));
    }
    barrier.wait();
    let mut executed = 0;
    let mut duplicates = 0;
    for h in handles {
        match h.join().expect("thread") {
            Ok(Outcome::Executed(_)) => executed += 1,
            Ok(Outcome::Denied(DenyReason::DuplicateCommand)) => duplicates += 1,
            other => panic!("unexpected outcome {other:?}"),
        }
    }
    assert_eq!(executed, 1);
    assert_eq!(duplicates, 7);
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    let engine = engine.lock().expect("engine lock");
    assert!(engine.verify_audit());
}

#[test]
fn concurrent_stop_race_never_executes_after_latch() {
    let engine = Arc::new(Mutex::new(HandEngine::new()));
    let calls = Arc::new(AtomicUsize::new(0));
    let barrier = Arc::new(Barrier::new(9));
    let mut handles = Vec::new();
    for i in 0..8 {
        let engine = Arc::clone(&engine);
        let calls = Arc::clone(&calls);
        let barrier = Arc::clone(&barrier);
        handles.push(std::thread::spawn(move || {
            barrier.wait();
            let mut exec = SharedExec(calls);
            engine.lock().expect("engine lock").submit(
                1000 + i,
                &cmd(&format!("cs-{i}")),
                &mut exec,
            )
        }));
    }
    barrier.wait();
    engine
        .lock()
        .expect("engine lock")
        .emergency_stop(2000, "feng")
        .expect("stop");
    let mut executed = 0;
    for h in handles {
        match h.join().expect("thread") {
            Ok(Outcome::Executed(_)) => executed += 1,
            Ok(Outcome::Denied(DenyReason::EmergencyStop)) => {}
            other => panic!("unexpected outcome {other:?}"),
        }
    }
    // Every execution happened before the latch; none after.
    assert_eq!(calls.load(Ordering::SeqCst), executed);
    let mut engine = engine.lock().expect("engine lock");
    assert!(engine.is_stopped());
    let mut exec = Counting::default();
    assert_eq!(
        engine.submit(2001, &cmd("cs-after"), &mut exec),
        Ok(Outcome::Denied(DenyReason::EmergencyStop))
    );
    assert_eq!(exec.calls, 0);
    assert!(engine.verify_audit());
    // Reset restores execution deterministically.
    engine.reset_stop(2002, "feng").expect("reset");
    assert_eq!(
        engine.submit(2003, &cmd("cs-after"), &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert!(engine.verify_audit());
}

#[test]
fn concurrent_stop_reset_storm_ends_consistent() {
    let engine = Arc::new(Mutex::new(HandEngine::new()));
    let barrier = Arc::new(Barrier::new(9));
    let mut handles = Vec::new();
    for i in 0..8 {
        let engine = Arc::clone(&engine);
        let barrier = Arc::clone(&barrier);
        handles.push(std::thread::spawn(move || {
            barrier.wait();
            let mut engine = engine.lock().expect("engine lock");
            if i % 2 == 0 {
                engine.emergency_stop(1000 + i, "feng")
            } else {
                engine.reset_stop(1000 + i, "feng")
            }
        }));
    }
    barrier.wait();
    for h in handles {
        h.join().expect("thread").expect("stop/reset");
    }
    let mut engine = engine.lock().expect("engine lock");
    assert!(engine.verify_audit());
    // Whatever the serialized order was, a final stop latches and
    // a final reset releases, with no panic or audit damage.
    engine.emergency_stop(2000, "feng").expect("final stop");
    assert!(engine.is_stopped());
    engine.reset_stop(2001, "feng").expect("final reset");
    assert!(!engine.is_stopped());
    assert!(engine.verify_audit());
}
