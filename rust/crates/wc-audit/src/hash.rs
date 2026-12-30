/// FNV-1a 64-bit offset basis; also the starting value of every entry hash.
pub const FNV1A64_OFFSET_BASIS: u64 = 0xcbf2_9ce4_8422_2325;

/// FNV-1a 64-bit prime.
pub const FNV1A64_PRIME: u64 = 0x0000_0100_0000_01b3;

/// `prev_hash` of the first entry (`seq == 0`).
pub const GENESIS_PREV_HASH: u64 = 0;

/// Compute an entry hash from its parts, using the canonical layout
/// described in the crate docs. Exposed so stored entries can be checked
/// without building an [`crate::AuditLog`].
pub fn compute_entry_hash(
    seq: u64,
    at: u64,
    actor: &str,
    action: &str,
    detail: &str,
    prev_hash: u64,
) -> u64 {
    let mut hash = FNV1A64_OFFSET_BASIS;
    hash = fnv1a64_update(hash, &seq.to_le_bytes());
    hash = fnv1a64_update(hash, &at.to_le_bytes());
    hash = fnv1a64_update(hash, &prev_hash.to_le_bytes());
    for field in [actor, action, detail] {
        hash = fnv1a64_update(hash, &(field.len() as u64).to_le_bytes());
        hash = fnv1a64_update(hash, field.as_bytes());
    }
    hash
}

fn fnv1a64_update(mut hash: u64, bytes: &[u8]) -> u64 {
    for &byte in bytes {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(FNV1A64_PRIME);
    }
    hash
}
