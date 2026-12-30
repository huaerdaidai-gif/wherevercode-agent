use wc_audit::AuditLog;

use crate::*;

struct MockExecutor {
    calls: usize,
    fail: bool,
}

impl Executor for MockExecutor {
    fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
        self.calls += 1;
        if self.fail {
            Err(HandError::ExecutorFailed("device offline".to_string()))
        } else {
            Ok("done".to_string())
        }
    }
}

fn cmd(target: Target, risk: Risk, confirmed: bool) -> Command {
    Command {
        id: "cmd-1".to_string(),
        actor: "muse4".to_string(),
        action: Action::Tap { x: 500, y: 500 },
        target,
        risk,
        timeout_ms: 5_000,
        user_confirmed: confirmed,
    }
}

fn other_app() -> Target {
    Target {
        package: "com.example.other".to_string(),
        password_field: false,
    }
}

#[test]
fn own_app_dangerous_runs_directly() {
    let c = cmd(Target::own_app(), Risk::Dangerous, false);
    assert_eq!(decide(&c, false), Decision::Allow);
}

#[test]
fn other_app_dangerous_needs_confirmation_until_confirmed() {
    let unconfirmed = cmd(other_app(), Risk::Dangerous, false);
    assert_eq!(decide(&unconfirmed, false), Decision::NeedsConfirmation);
    let confirmed = cmd(other_app(), Risk::Dangerous, true);
    assert_eq!(decide(&confirmed, false), Decision::Allow);
    let normal = cmd(other_app(), Risk::Normal, false);
    assert_eq!(decide(&normal, false), Decision::Allow);
}

#[test]
fn password_field_always_denied() {
    let mut target = Target::own_app();
    target.password_field = true;
    let c = cmd(target, Risk::Normal, true);
    assert_eq!(
        decide(&c, false),
        Decision::Denied(DenyReason::PasswordField)
    );
}

#[test]
fn emergency_stop_denies_everything_until_reset() {
    let mut engine = HandEngine::new();
    let mut exec = MockExecutor {
        calls: 0,
        fail: false,
    };
    engine.emergency_stop(1000, "feng").expect("stop");
    let c = cmd(Target::own_app(), Risk::Normal, true);
    assert_eq!(
        engine.submit(1001, &c, &mut exec),
        Ok(Outcome::Denied(DenyReason::EmergencyStop))
    );
    assert_eq!(exec.calls, 0);
    engine.reset_stop(1002, "feng").expect("reset");
    assert_eq!(
        engine.submit(1003, &c, &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec.calls, 1);
    assert!(engine.verify_audit());
}

#[test]
fn invalid_commands_denied_and_never_executed() {
    let mut engine = HandEngine::new();
    let mut exec = MockExecutor {
        calls: 0,
        fail: false,
    };
    let mut c = cmd(Target::own_app(), Risk::Normal, true);
    c.action = Action::Tap {
        x: MAX_COORD + 1,
        y: 0,
    };
    assert_eq!(
        engine.submit(1000, &c, &mut exec),
        Ok(Outcome::Denied(DenyReason::InvalidCommand))
    );
    c.action = Action::InputText {
        text: "bad\ntext".to_string(),
    };
    assert_eq!(validate(&c), Err(HandError::ControlCharInText));
    c.action = Action::Screenshot;
    c.timeout_ms = 0;
    assert_eq!(validate(&c), Err(HandError::TimeoutOutOfRange));
    assert_eq!(exec.calls, 0);
}

#[test]
fn executor_failure_surfaces_and_is_audited() {
    let mut engine = HandEngine::new();
    let mut exec = MockExecutor {
        calls: 0,
        fail: true,
    };
    let c = cmd(Target::own_app(), Risk::Normal, true);
    assert_eq!(
        engine.submit(1000, &c, &mut exec),
        Err(HandError::ExecutorFailed("device offline".to_string()))
    );
    assert_eq!(
        engine
            .audit()
            .entries()
            .iter()
            .filter(|e| e.action() == "hand_failed")
            .count(),
        1
    );
    assert!(engine.verify_audit());
}

#[test]
fn reset_stop_audit_failure_keeps_stop_latched() {
    let mut engine = HandEngine::new();
    engine.emergency_stop(1000, "feng").expect("stop");
    // Empty actor fails audit validation: reset must be refused.
    assert!(matches!(
        engine.reset_stop(1001, " "),
        Err(HandError::AuditFailed(_))
    ));
    assert!(engine.is_stopped());
    let mut exec = MockExecutor {
        calls: 0,
        fail: false,
    };
    let c = cmd(Target::own_app(), Risk::Normal, true);
    assert_eq!(
        engine.submit(1002, &c, &mut exec),
        Ok(Outcome::Denied(DenyReason::EmergencyStop))
    );
    assert_eq!(exec.calls, 0);
}

#[test]
fn open_other_app_needs_confirmation() {
    let mut c = cmd(other_app(), Risk::Normal, false);
    c.action = Action::OpenApp {
        package: "com.example.other".to_string(),
    };
    assert_eq!(decide(&c, false), Decision::NeedsConfirmation);
    c.user_confirmed = true;
    assert_eq!(decide(&c, false), Decision::Allow);
    // Opening our own app stays direct.
    let mut own = cmd(Target::own_app(), Risk::Normal, false);
    own.action = Action::OpenApp {
        package: OWN_PACKAGE.to_string(),
    };
    assert_eq!(decide(&own, false), Decision::Allow);
    // Unconfirmed cross-app launch never reaches the executor.
    let mut engine = HandEngine::new();
    let mut exec = MockExecutor {
        calls: 0,
        fail: false,
    };
    let mut unconfirmed = cmd(other_app(), Risk::Normal, false);
    unconfirmed.action = Action::OpenApp {
        package: "com.example.other".to_string(),
    };
    assert_eq!(
        engine.submit(1000, &unconfirmed, &mut exec),
        Ok(Outcome::NeedsConfirmation)
    );
    assert_eq!(exec.calls, 0);
}

#[test]
fn open_other_app_from_own_target_cannot_bypass_confirmation() {
    // Regression: target claims to be our own app, but the
    // package actually launched is another app. The own-app
    // fast path must not skip the OpenApp confirmation gate.
    let mut c = cmd(Target::own_app(), Risk::Normal, false);
    c.action = Action::OpenApp {
        package: "com.example.other".to_string(),
    };
    assert_eq!(decide(&c, false), Decision::NeedsConfirmation);
    // Unconfirmed cross-app launch never reaches the executor.
    let mut engine = HandEngine::new();
    let mut exec = MockExecutor {
        calls: 0,
        fail: false,
    };
    assert_eq!(
        engine.submit(1000, &c, &mut exec),
        Ok(Outcome::NeedsConfirmation)
    );
    assert_eq!(exec.calls, 0);
    // The same launch, explicitly confirmed, is allowed.
    c.user_confirmed = true;
    assert_eq!(decide(&c, false), Decision::Allow);
    assert_eq!(
        engine.submit(1001, &c, &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec.calls, 1);
    // Launching our own package stays direct, unconfirmed.
    let mut own = cmd(Target::own_app(), Risk::Normal, false);
    own.action = Action::OpenApp {
        package: OWN_PACKAGE.to_string(),
    };
    assert_eq!(decide(&own, false), Decision::Allow);
    // Mismatched target must not decide OpenApp either way:
    // foreign target + launching our own package is direct,
    // unconfirmed, and reaches the executor.
    let mut mismatched = cmd(other_app(), Risk::Normal, false);
    mismatched.action = Action::OpenApp {
        package: OWN_PACKAGE.to_string(),
    };
    assert_eq!(decide(&mismatched, false), Decision::Allow);
    let mut engine2 = HandEngine::new();
    let mut exec2 = MockExecutor {
        calls: 0,
        fail: false,
    };
    assert_eq!(
        engine2.submit(1002, &mismatched, &mut exec2),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec2.calls, 1);
}

#[test]
fn caller_claimed_is_own_app_true_cannot_bypass_open_app_gate() {
    // Contract regression: Command/Target carry no
    // caller-supplied is_own_app boolean; the closest a caller
    // can get to claiming "own app" is target.package ==
    // OWN_PACKAGE, i.e. target.is_own_app() == true. That claim
    // must not authorize launching another app unconfirmed.
    // (a) is_own_app() == true + OpenApp{other} + unconfirmed
    //     => NeedsConfirmation, executor never called.
    let target = Target::own_app();
    assert!(target.is_own_app());
    let mut claimed = cmd(target, Risk::Normal, false);
    claimed.action = Action::OpenApp {
        package: "com.example.other".to_string(),
    };
    assert_eq!(decide(&claimed, false), Decision::NeedsConfirmation);
    let mut engine = HandEngine::new();
    let mut exec = MockExecutor {
        calls: 0,
        fail: false,
    };
    assert_eq!(
        engine.submit(1000, &claimed, &mut exec),
        Ok(Outcome::NeedsConfirmation)
    );
    assert_eq!(exec.calls, 0);
    // (b) OpenApp{OWN_PACKAGE} unconfirmed => Allow.
    let mut own = cmd(Target::own_app(), Risk::Normal, false);
    assert!(own.target.is_own_app());
    own.action = Action::OpenApp {
        package: OWN_PACKAGE.to_string(),
    };
    assert_eq!(decide(&own, false), Decision::Allow);
    // (c) OpenApp{other} with explicit confirmation => Allow.
    let mut confirmed = cmd(Target::own_app(), Risk::Normal, true);
    assert!(confirmed.target.is_own_app());
    confirmed.action = Action::OpenApp {
        package: "com.example.other".to_string(),
    };
    assert_eq!(decide(&confirmed, false), Decision::Allow);
}

#[test]
fn open_own_app_from_foreign_target_dangerous_unconfirmed_allows() {
    // Regression (round4 rework): OpenApp is decided solely by
    // action.package. A foreign target.package must not push
    // launching our own package into the Dangerous risk gate:
    // target=other + action.package=OWN_PACKAGE +
    // Risk::Dangerous + unconfirmed => Allow, and the engine
    // executes it exactly once.
    let mut c = cmd(other_app(), Risk::Dangerous, false);
    assert!(!c.target.is_own_app());
    c.action = Action::OpenApp {
        package: OWN_PACKAGE.to_string(),
    };
    assert_eq!(decide(&c, false), Decision::Allow);
    let mut engine = HandEngine::new();
    let mut exec = MockExecutor {
        calls: 0,
        fail: false,
    };
    assert_eq!(
        engine.submit(1000, &c, &mut exec),
        Ok(Outcome::Executed("done".to_string()))
    );
    assert_eq!(exec.calls, 1);
    // Reverse mismatch stays gated even at Dangerous risk:
    // target=own + action.package=other + unconfirmed =>
    // NeedsConfirmation and the executor is never called.
    let mut reverse = cmd(Target::own_app(), Risk::Dangerous, false);
    reverse.action = Action::OpenApp {
        package: "com.example.other".to_string(),
    };
    assert_eq!(decide(&reverse, false), Decision::NeedsConfirmation);
    let mut engine2 = HandEngine::new();
    let mut exec2 = MockExecutor {
        calls: 0,
        fail: false,
    };
    assert_eq!(
        engine2.submit(1001, &reverse, &mut exec2),
        Ok(Outcome::NeedsConfirmation)
    );
    assert_eq!(exec2.calls, 0);
}

#[test]
fn tail_deletion_detected_by_anchor() {
    let mut engine = HandEngine::new();
    engine.emergency_stop(1000, "feng").expect("stop");
    engine.reset_stop(1001, "feng").expect("reset");
    assert!(engine.verify_audit());
    let (anchor_len, anchor_head) = engine.audit_anchor();
    let entries = engine.audit().entries().to_vec();
    // Intact restore verifies.
    let intact = HandEngine::restore(
        AuditLog::from_entries(entries.clone()),
        anchor_len,
        anchor_head,
        false,
    );
    assert!(intact.verify_audit());
    // Tail-truncated log still chains, but anchor catches it.
    let truncated = HandEngine::restore(
        AuditLog::from_entries(entries[..entries.len() - 1].to_vec()),
        anchor_len,
        anchor_head,
        false,
    );
    assert!(truncated.audit().verify().is_ok());
    assert!(!truncated.verify_audit());
}

struct BadReportExecutor;
impl Executor for BadReportExecutor {
    fn execute(&mut self, _cmd: &Command) -> Result<String, HandError> {
        Ok("bad\nreport".to_string())
    }
}

#[test]
fn executed_but_audit_failed_is_error_not_success() {
    let mut engine = HandEngine::new();
    let mut exec = BadReportExecutor;
    let c = cmd(Target::own_app(), Risk::Normal, true);
    assert!(matches!(
        engine.submit(1000, &c, &mut exec),
        Err(HandError::AuditFailed(_))
    ));
    assert!(engine.audit_degraded());
}
