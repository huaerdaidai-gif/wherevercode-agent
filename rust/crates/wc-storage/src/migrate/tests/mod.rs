//! Unit tests for the migration surface, split by concern:
//! envelope codec, namespace migration/rollback, and fault
//! injection (interruption resume / read-back verification).

use std::fs;
use std::path::PathBuf;

mod envelope;
mod fault;
mod namespace;

pub(super) fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub(super) fn temp_dir(tag: u32) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("wc-storage-migrate-{}-{tag}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    dir
}
