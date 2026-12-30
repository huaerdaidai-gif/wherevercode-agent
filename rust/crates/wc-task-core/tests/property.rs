//! Deterministic property tests for wc-task-core (seeded PRNG, no
//! external fuzz/property dependency): random action sequences —
//! contract actions mixed with mutated/garbage strings — are driven
//! through `Task::try_transition` and checked against the pure
//! `transition` table after every step.

use wc_task_core::{is_terminal, transition, Kind, State, Task};

struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }
    fn below(&mut self, bound: usize) -> usize {
        (self.next() % bound as u64) as usize
    }
}

/// Every action string the contract table knows. Kept in the test so
/// a table row added without updating this list still gets fuzzed
/// via the mutation path below, and a row removed shows up as an
/// action that never succeeds.
const ACTIONS: &[&str] = &[
    "start_task",
    "claim_task",
    "claim_task (re-claim by holder)",
    "report_progress",
    "heartbeat",
    "release_task",
    "submit_result (work, pack agent exists and branch given)",
    "submit_result (work, reviewer set)",
    "submit_result (work, no reviewer)",
    "attach_delivery_diff (final page)",
    "submit_result verdict=approve",
    "submit_result verdict=changes_requested (round < max_rounds)",
    "submit_result verdict=changes_requested (round == max_rounds)",
    "decide_task done",
    "decide_task cancel",
    "update_task (content)",
    "update_task (reassign)",
    "withdraw_task",
    "reopen_task",
    "ui_delete_task (soft delete)",
    "system: lease sweep",
    "system: pack timeout (30 min unclaimed)",
];

const KINDS: [Kind; 3] = [Kind::Work, Kind::Review, Kind::Pack];
const STATES: [State; 7] = [
    State::Queued,
    State::Claimed,
    State::Reviewing,
    State::Approved,
    State::NeedsDecision,
    State::Done,
    State::Cancelled,
];

/// A contract action, sometimes mutated (case flip, truncation,
/// padding, suffix) so near-miss strings are fuzzed too. Mutations
/// must never accidentally become a different legal action: the
/// oracle comparison below would catch that as a mismatch only if
/// the table disagreed with itself, so mutated strings are also
/// asserted illegal unless they still equal a known action.
fn fuzzed_action(rng: &mut Rng) -> String {
    let base = ACTIONS[rng.below(ACTIONS.len())];
    match rng.below(4) {
        0 => base.to_string(),
        1 => base.to_uppercase(),
        2 => format!("{base} "),
        _ => {
            let cut = rng.below(base.len());
            // Actions are ASCII, so any byte cut is a char boundary.
            base[..cut].to_string()
        }
    }
}

#[test]
fn random_action_sequences_match_transition_table() {
    let mut rng = Rng(0x7a5c_0001_2026_1229);
    for kind in KINDS {
        for _ in 0..256 {
            let mut task = Task::queued(kind);
            assert_eq!(task.kind(), kind);
            for _ in 0..64 {
                let action = fuzzed_action(&mut rng);
                let before = task.state();
                let expected = transition(kind, Some(before), &action);
                match (task.try_transition(&action), expected) {
                    (Ok(next), Some(want)) => {
                        assert_eq!(next, want, "{kind:?} {before:?} {action:?}");
                        assert_eq!(task.state(), want);
                        // Only exact contract strings may succeed.
                        assert!(ACTIONS.contains(&action.as_str()), "{action:?}");
                    }
                    (Err(error), None) => {
                        // A rejected transition changes nothing and
                        // reports exactly what was attempted.
                        assert_eq!(task.state(), before);
                        assert_eq!(error.kind(), kind);
                        assert_eq!(error.from(), before);
                        assert_eq!(error.action(), action);
                    }
                    (got, want) => {
                        panic!("{kind:?} {before:?} {action:?}: task {got:?} vs table {want:?}")
                    }
                }
                // Approved has no inbound row in the contract table,
                // so no walk from Queued may ever reach it.
                assert_ne!(task.state(), State::Approved);
                // Review/Pack tasks never enter work-only states.
                if kind != Kind::Work {
                    assert!(!matches!(
                        task.state(),
                        State::Reviewing | State::NeedsDecision
                    ));
                }
            }
        }
    }
}

#[test]
fn creation_is_only_work_start_task() {
    let mut rng = Rng(0x7a5c_0002_2026_1229);
    for kind in KINDS {
        for _ in 0..512 {
            let action = fuzzed_action(&mut rng);
            let created = transition(kind, None, &action);
            if kind == Kind::Work && action == "start_task" {
                assert_eq!(created, Some(State::Queued));
            } else {
                assert_eq!(created, None, "{kind:?} create via {action:?}");
            }
        }
    }
}

#[test]
fn terminal_states_only_leave_via_reopen_or_soft_delete() {
    // Exhaustive over the table rather than sampled: from a terminal
    // state, the only actions that may move a task are the two
    // contract rows that name terminal sources, and only for Work.
    for kind in KINDS {
        for from in STATES {
            if !is_terminal(from) {
                continue;
            }
            for action in ACTIONS {
                let next = transition(kind, Some(from), action);
                let allowed = kind == Kind::Work
                    && matches!(*action, "reopen_task" | "ui_delete_task (soft delete)");
                if allowed {
                    assert!(next.is_some(), "{kind:?} {from:?} {action:?}");
                } else {
                    assert_eq!(next, None, "{kind:?} {from:?} {action:?}");
                }
            }
        }
    }
    // The terminal set itself is pinned.
    let terminal: Vec<State> = STATES.into_iter().filter(|s| is_terminal(*s)).collect();
    assert_eq!(
        terminal,
        vec![State::Approved, State::Done, State::Cancelled]
    );
}

#[test]
fn state_wire_names_round_trip_and_mutations_are_rejected() {
    let mut rng = Rng(0x7a5c_0003_2026_1229);
    for state in STATES {
        assert_eq!(State::parse(state.as_str()), Ok(state));
        assert_eq!(state.as_str().parse::<State>(), Ok(state));
    }
    let canonical: Vec<&str> = STATES.iter().map(|s| s.as_str()).collect();
    let alphabet: Vec<char> = "abcdefghijklmnopqrstuvwxyz_ \t\0".chars().collect();
    for _ in 0..4096 {
        // Half mutations of a canonical name, half random strings.
        let candidate = if rng.below(2) == 0 {
            let base = canonical[rng.below(canonical.len())];
            match rng.below(3) {
                0 => base.to_uppercase(),
                1 => format!(" {base}"),
                _ => format!("{base}x"),
            }
        } else {
            let len = rng.below(16);
            (0..len)
                .map(|_| alphabet[rng.below(alphabet.len())])
                .collect()
        };
        match State::parse(&candidate) {
            Ok(state) => assert_eq!(state.as_str(), candidate),
            Err(error) => {
                assert!(!canonical.contains(&candidate.as_str()));
                // The error carries the offending input verbatim.
                assert_eq!(error.input(), candidate);
            }
        }
    }
}
