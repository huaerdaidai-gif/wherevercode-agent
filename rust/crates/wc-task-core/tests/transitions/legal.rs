//! Every declared row is legal; the whole combo space is pinned.

use wc_task_core::transition;

use super::rows::{all_actions, assert_row, expected_for, KINDS, ROWS, STATES};

#[test]
fn every_table_row_is_legal() {
    for row in ROWS {
        match row.kind {
            Some(k) => assert_row(row, k),
            None => {
                for k in KINDS {
                    assert_row(row, k);
                }
            }
        }
    }
}

#[test]
fn every_kind_from_action_combo_is_pinned() {
    // Exhaustively walk the whole product space and require that only the
    // table's declared rows yield Some; everything else must be None.
    for kind in KINDS {
        for from in STATES.iter().map(|s| Some(*s)).chain(std::iter::once(None)) {
            for action in all_actions() {
                let expected = expected_for(kind, from, action);
                let got = transition(kind, from, action);
                assert_eq!(
                    got, expected,
                    "mismatch for kind={kind:?} from={from:?} action={action:?}"
                );
            }
        }
    }
}
