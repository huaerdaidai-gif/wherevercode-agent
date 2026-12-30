//! Compatibility golden vectors for the wc-audit hash chain and its
//! `WCA1` byte serialization.
//!
//! These values are the frozen storage contract: stored audit logs
//! must keep verifying after migration, so any change to the hash
//! layout or serialization that alters them is a breaking change and
//! needs a new magic/version instead of silently editing these
//! vectors. Hashes were computed independently of this crate
//! (FNV-1a 64 reference over the documented layout) and pinned here.

use wc_audit::{compute_entry_hash, AuditLog};

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn golden_log() -> AuditLog {
    let mut log = AuditLog::new();
    log.append(1_700_000_000_000, "muse", "claim", "task-1");
    log.append(1_700_000_001_000, "chatgpt", "verdict", "approve");
    log
}

#[test]
fn golden_entry_hashes() {
    assert_eq!(
        compute_entry_hash(0, 1_700_000_000_000, "muse", "claim", "task-1", 0),
        0x7782_753d_b9f5_534f
    );
    assert_eq!(
        compute_entry_hash(
            1,
            1_700_000_001_000,
            "chatgpt",
            "verdict",
            "approve",
            0x7782_753d_b9f5_534f
        ),
        0xaa73_f6f7_08d8_f0e6
    );
    let log = golden_log();
    assert_eq!(log.head_hash(), 0xaa73_f6f7_08d8_f0e6);
    assert_eq!(log.verify(), Ok(()));
    assert_eq!(log.verify_checkpoint(2, 0xaa73_f6f7_08d8_f0e6), Ok(()));
}

#[test]
fn golden_serialized_bytes() {
    assert_eq!(hex(&AuditLog::new().to_bytes()), "574341310000000000000000");
    let expected = concat!(
        "57434131020000000000000000000000000000000068e5cf8b0100000000000000",
        "0000004f53f5b93d75827704000000000000006d7573650500000000000000636c",
        "61696d06000000000000007461736b2d310100000000000000e86be5cf8b010000",
        "4f53f5b93d758277e6f0d808f7f673aa0700000000000000636861746770740700",
        "000000000000766572646963740700000000000000617070726f7665",
    );
    let bytes = golden_log().to_bytes();
    assert_eq!(bytes.len(), 160);
    assert_eq!(hex(&bytes), expected);
    // The pinned bytes must parse back to an identical, verifying log.
    let parsed = AuditLog::from_bytes(&bytes).unwrap();
    assert_eq!(parsed, golden_log());
    assert_eq!(parsed.verify(), Ok(()));
}
