use std::collections::BTreeSet;

use wc_channel::{DedupKey, DedupLedger, DedupVerdict, MentionSignal, SignalError};
use wc_storage::Store;

use crate::mention_codec::Cursor;
use crate::RuntimeError;

const NAMESPACE: &str = "runtime-inbox";
const PRIMARY_KEY: &str = "primary";
const BACKUP_KEY: &str = "backup";
/// Pre-two-slot record key. Read once for migration, then deleted;
/// never written by this version.
const LEGACY_KEY: &str = "dedup-ledger";
const LEGACY_MAGIC: &[u8; 4] = b"WCD1";
const LEDGER_MAGIC: &[u8; 4] = b"WCD2";
/// Refuse absurd stored ledgers before allocating: each key needs
/// at least 3 length prefixes (12 bytes) in the record.
const MAX_LEDGER_KEYS: usize = 1_000_000;

type KeySet = BTreeSet<(String, String, String)>;

/// A [`DedupLedger`] persisted through a [`Store`] in two slots,
/// so mention dedup survives process restart and a crash or
/// corruption in one slot does not silently reset dedup (which
/// would re-wake seats for already-delivered mentions).
///
/// The stored `WCD2` record is deterministic: magic, generation
/// (u64 LE), key count (u32 LE), keys sorted by (channel,
/// message, seat) with each field u32 LE length + UTF-8, and a
/// trailing FNV-1a checksum over every preceding byte (corruption
/// detection, not authentication — same stance as the `WCT1`
/// task snapshot). Every fresh key is written backup-then-primary
/// at `generation + 1` and only then becomes visible in memory.
///
/// [`Self::open`] arbitrates like
/// [`crate::PersistentTaskService`]: the higher generation wins
/// and the stale/corrupt/missing slot is repaired from it, but
/// only when the older slot's keys are a subset of the winner's
/// (a newer ledger only ever adds keys); equal generations with
/// different bytes, a higher generation missing older keys
/// (forked or rolled-back slots), and both slots corrupt all
/// fail closed overwriting nothing. A legacy single-slot `WCD1` record (key
/// `dedup-ledger`, the pre-two-slot layout pinned by the golden
/// vectors) is migrated on open: written as `WCD2` generation 1
/// to both slots, then the legacy key is deleted. If a crash
/// interrupted that migration, the next open finishes it only
/// when the surviving slot still holds every legacy key —
/// otherwise it fails closed rather than dropping dedup state.
///
/// This is not a cross-process lock: a host must still run a
/// single writer (share as `Arc<Mutex<ChannelInbox<_>>>` within
/// one process), because a second writer that completes both
/// slot writes overwrites the first.
pub struct ChannelInbox<S: Store> {
    store: S,
    ledger: DedupLedger,
    keys: KeySet,
    generation: u64,
    recovered_from_backup: bool,
    migrated_from_legacy: bool,
    poisoned: bool,
}

fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

fn encode_ledger(keys: &KeySet, generation: u64) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(LEDGER_MAGIC);
    out.extend_from_slice(&generation.to_le_bytes());
    out.extend_from_slice(&(keys.len() as u32).to_le_bytes());
    for (channel, message, seat) in keys {
        for field in [channel, message, seat] {
            out.extend_from_slice(&(field.len() as u32).to_le_bytes());
            out.extend_from_slice(field.as_bytes());
        }
    }
    let checksum = fnv1a(&out);
    out.extend_from_slice(&checksum.to_le_bytes());
    out
}

fn read_keys(cur: &mut Cursor<'_>, count: usize) -> Result<KeySet, RuntimeError> {
    let mut keys = BTreeSet::new();
    for _ in 0..count {
        let key = (cur.string()?, cur.string()?, cur.string()?);
        // Re-validate through the channel constructor: a stored
        // record must not smuggle in ids the live path rejects.
        DedupKey::new(key.0.clone(), key.1.clone(), key.2.clone())?;
        if !keys.insert(key) {
            return Err(RuntimeError::CorruptInbox("duplicate key in dedup ledger"));
        }
    }
    Ok(keys)
}

fn check_count(count: usize, record_len: usize) -> Result<(), RuntimeError> {
    if count > MAX_LEDGER_KEYS || count > record_len / 12 + 1 {
        return Err(RuntimeError::CorruptInbox(
            "dedup ledger count out of range",
        ));
    }
    Ok(())
}

/// Decode one `WCD2` slot record strictly: bad magic, truncation,
/// trailing bytes, checksum mismatch, non-canonical key order,
/// duplicate or invalid keys are all errors, never a partial set.
fn decode_ledger(bytes: &[u8]) -> Result<(KeySet, u64), RuntimeError> {
    if bytes.len() < 4 + 8 + 4 + 8 {
        return Err(RuntimeError::CorruptInbox("dedup ledger too short"));
    }
    let (body, checksum) = bytes.split_at(bytes.len() - 8);
    if u64::from_le_bytes(checksum.try_into().expect("8 bytes")) != fnv1a(body) {
        return Err(RuntimeError::CorruptInbox("dedup ledger checksum mismatch"));
    }
    let mut cur = Cursor {
        bytes: body,
        pos: 0,
    };
    if cur.take(4)? != LEDGER_MAGIC {
        return Err(RuntimeError::CorruptInbox("bad dedup ledger magic"));
    }
    let generation = cur.u64()?;
    let count = cur.u32()? as usize;
    check_count(count, body.len())?;
    let mut keys = BTreeSet::new();
    let mut previous: Option<(String, String, String)> = None;
    for _ in 0..count {
        let key = (cur.string()?, cur.string()?, cur.string()?);
        DedupKey::new(key.0.clone(), key.1.clone(), key.2.clone())?;
        // Canonical order is part of the format: equal-generation
        // arbitration compares bytes, so one key set must have
        // exactly one encoding.
        if let Some(prev) = &previous {
            if *prev >= key {
                return Err(RuntimeError::CorruptInbox(
                    "dedup ledger keys not in canonical order",
                ));
            }
        }
        previous = Some(key.clone());
        keys.insert(key);
    }
    if cur.pos != body.len() {
        return Err(RuntimeError::CorruptInbox(
            "trailing bytes after dedup ledger",
        ));
    }
    Ok((keys, generation))
}

/// Decode the legacy `WCD1` single-slot record. The old encoder
/// wrote sorted keys, but the old decoder accepted any order, so
/// migration does too and canonicalises on the `WCD2` write;
/// duplicates and invalid ids were and are rejected.
fn decode_legacy(bytes: &[u8]) -> Result<KeySet, RuntimeError> {
    let mut cur = Cursor { bytes, pos: 0 };
    if cur.take(4)? != LEGACY_MAGIC {
        return Err(RuntimeError::CorruptInbox("bad dedup ledger magic"));
    }
    let count = cur.u32()? as usize;
    check_count(count, bytes.len())?;
    let keys = read_keys(&mut cur, count)?;
    if cur.pos != bytes.len() {
        return Err(RuntimeError::CorruptInbox(
            "trailing bytes after dedup ledger",
        ));
    }
    Ok(keys)
}

impl<S: Store> ChannelInbox<S> {
    /// Open the persisted inbox, arbitrating the two slots and
    /// migrating a legacy `WCD1` record if that is all there is.
    /// Corrupt or diverged state fails closed and is left
    /// untouched for inspection/repair.
    pub fn open(store: S) -> Result<Self, RuntimeError> {
        let primary = store.get(NAMESPACE, PRIMARY_KEY)?;
        let backup = store.get(NAMESPACE, BACKUP_KEY)?;
        let legacy = store.get(NAMESPACE, LEGACY_KEY)?;
        let primary_parsed = primary.as_deref().map(decode_ledger);
        let backup_parsed = backup.as_deref().map(decode_ledger);

        // Pick the winning slot, if any slot is usable.
        let winner: Option<(KeySet, u64, bool)> = match (primary_parsed, backup_parsed) {
            (None, None) => None,
            (Some(Ok((keys, generation))), None) | (Some(Ok((keys, generation))), Some(Err(_))) => {
                Some((keys, generation, false))
            }
            (None, Some(Ok((keys, generation)))) | (Some(Err(_)), Some(Ok((keys, generation)))) => {
                Some((keys, generation, true))
            }
            (Some(Ok((primary_keys, primary_gen))), Some(Ok((backup_keys, backup_gen)))) => {
                if primary_gen == backup_gen {
                    if primary.as_deref() == backup.as_deref() {
                        Some((primary_keys, primary_gen, false))
                    } else {
                        return Err(RuntimeError::CorruptInboxSlots {
                            primary: format!("diverged ledger at generation {primary_gen}"),
                            backup: format!("diverged ledger at generation {backup_gen}"),
                        });
                    }
                } else if backup_gen > primary_gen {
                    // Monotonicity: a newer ledger only ever
                    // adds keys, so the older slot's keys must
                    // be a subset of the winner's. Otherwise
                    // the slots forked (or one was rolled
                    // back) and picking the higher generation
                    // would silently drop dedup keys and
                    // re-wake their seats.
                    if primary_keys.is_subset(&backup_keys) {
                        Some((backup_keys, backup_gen, true))
                    } else {
                        return Err(RuntimeError::CorruptInboxSlots {
                            primary: format!(
                                "generation {primary_gen} holds keys missing from backup"
                            ),
                            backup: format!("diverged ledger at generation {backup_gen}"),
                        });
                    }
                } else if backup_keys.is_subset(&primary_keys) {
                    Some((primary_keys, primary_gen, false))
                } else {
                    return Err(RuntimeError::CorruptInboxSlots {
                        primary: format!("diverged ledger at generation {primary_gen}"),
                        backup: format!("generation {backup_gen} holds keys missing from primary"),
                    });
                }
            }
            (Some(Err(primary_err)), Some(Err(backup_err))) => {
                return Err(RuntimeError::CorruptInboxSlots {
                    primary: primary_err.to_string(),
                    backup: backup_err.to_string(),
                });
            }
            (Some(Err(e)), None) | (None, Some(Err(e))) => return Err(e),
        };

        let (keys, generation, recovered_from_backup, migrated_from_legacy) = match winner {
            Some((keys, generation, recovered)) => {
                // A legacy record beside live slots is an
                // interrupted migration (or a failed legacy
                // delete). Finish it only if dropping the legacy
                // record loses no dedup key.
                let mut migrated = false;
                if let Some(legacy_bytes) = &legacy {
                    let legacy_keys = decode_legacy(legacy_bytes)?;
                    if !legacy_keys.is_subset(&keys) {
                        return Err(RuntimeError::CorruptInbox(
                            "legacy dedup ledger holds keys missing from slots",
                        ));
                    }
                    migrated = true;
                }
                // Repair both slots to the winner before deleting
                // the legacy record, so a crash anywhere here
                // re-enters this same arbitration.
                let bytes = encode_ledger(&keys, generation);
                if primary.as_deref() != Some(bytes.as_slice()) {
                    store.put(NAMESPACE, PRIMARY_KEY, bytes.clone())?;
                }
                if backup.as_deref() != Some(bytes.as_slice()) {
                    store.put(NAMESPACE, BACKUP_KEY, bytes)?;
                }
                if legacy.is_some() {
                    store.delete(NAMESPACE, LEGACY_KEY)?;
                }
                (keys, generation, recovered, migrated)
            }
            None => match legacy {
                None => (BTreeSet::new(), 0, false, false),
                Some(legacy_bytes) => {
                    let keys = decode_legacy(&legacy_bytes)?;
                    let generation = 1;
                    let bytes = encode_ledger(&keys, generation);
                    store.put(NAMESPACE, BACKUP_KEY, bytes.clone())?;
                    store.put(NAMESPACE, PRIMARY_KEY, bytes)?;
                    store.delete(NAMESPACE, LEGACY_KEY)?;
                    (keys, generation, false, true)
                }
            },
        };

        let mut ledger = DedupLedger::new();
        for (channel, message, seat) in &keys {
            ledger.offer(DedupKey::new(
                channel.clone(),
                message.clone(),
                seat.clone(),
            )?);
        }
        Ok(Self {
            store,
            ledger,
            keys,
            generation,
            recovered_from_backup,
            migrated_from_legacy,
            poisoned: false,
        })
    }

    pub fn len(&self) -> usize {
        self.keys.len()
    }

    pub fn is_empty(&self) -> bool {
        self.keys.is_empty()
    }

    /// Persistence generation of the current ledger. It advances
    /// by one per persisted fresh key and is the slot-arbitration
    /// order on the next open.
    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// Whether this open took the ledger from the backup slot
    /// (primary missing, corrupt, or stale behind backup).
    pub fn recovered_from_backup(&self) -> bool {
        self.recovered_from_backup
    }

    /// Whether this open migrated (or finished migrating) a
    /// legacy `WCD1` single-slot record.
    pub fn migrated_from_legacy(&self) -> bool {
        self.migrated_from_legacy
    }

    /// Whether a partial write poisoned this instance: disk may
    /// be ahead of memory, fresh offers are refused with
    /// [`RuntimeError::InboxPoisoned`], and the inbox must be
    /// reopened before further writes. `Duplicate` verdicts for
    /// keys already in memory stay available — they cannot be
    /// wrong.
    pub fn needs_reopen(&self) -> bool {
        self.poisoned
    }

    pub fn into_store(self) -> S {
        self.store
    }

    /// Offer one dedup key. `Fresh` is returned only after the
    /// new ledger is persisted to both slots; if persisting
    /// fails the in-memory insert is rolled back, the instance
    /// is poisoned (the write may have landed despite the error,
    /// so reopening arbitrates), and the error is returned.
    ///
    /// This is durable dedup, not end-to-end exactly-once
    /// delivery: the dedup record and the caller's actual signal
    /// dispatch are not one transaction. A crash after the record
    /// persists but before the caller dispatches leaves the key
    /// recorded, so after restart it reads `Duplicate` even
    /// though the signal may never have been dispatched. Callers
    /// needing exactly-once must layer a recoverable pending/ack
    /// state machine on top.
    ///
    /// A new key at the ledger capacity is refused with
    /// [`RuntimeError::InboxFull`] before anything is persisted
    /// (the write cap matches the read cap, so a stored ledger
    /// always reopens); an existing key still returns
    /// `Duplicate` at capacity.
    pub fn offer(&mut self, key: DedupKey) -> Result<DedupVerdict, RuntimeError> {
        self.offer_capped(key, MAX_LEDGER_KEYS)
    }

    fn offer_capped(&mut self, key: DedupKey, limit: usize) -> Result<DedupVerdict, RuntimeError> {
        if self.ledger.contains(&key) {
            return Ok(DedupVerdict::Duplicate);
        }
        if self.poisoned {
            return Err(RuntimeError::InboxPoisoned);
        }
        if self.keys.len() >= limit {
            return Err(RuntimeError::InboxFull { limit });
        }
        let generation = self
            .generation
            .checked_add(1)
            .ok_or(RuntimeError::InboxGenerationExhausted)?;
        let tuple = (
            key.channel_id().to_owned(),
            key.message_id().to_owned(),
            key.seat_id().to_owned(),
        );
        self.keys.insert(tuple.clone());
        let bytes = encode_ledger(&self.keys, generation);
        // Either slot write failing is an ambiguous commit: the
        // Store contract promises atomic visibility, not that an
        // Err means nothing landed. Poison the instance on any
        // slot failure so a later offer cannot overwrite a
        // possibly-landed newer ledger from the stale baseline;
        // reopen arbitrates by generation.
        if let Err(error) = self.store.put(NAMESPACE, BACKUP_KEY, bytes.clone()) {
            self.keys.remove(&tuple);
            self.poisoned = true;
            return Err(error.into());
        }
        if let Err(error) = self.store.put(NAMESPACE, PRIMARY_KEY, bytes) {
            self.keys.remove(&tuple);
            self.poisoned = true;
            return Err(error.into());
        }
        self.generation = generation;
        Ok(self.ledger.offer(key))
    }

    /// Offer a mention for one target seat: builds the dedup key
    /// from the mention (rejecting seats it does not name) and
    /// applies [`Self::offer`].
    pub fn offer_mention(
        &mut self,
        mention: &MentionSignal,
        seat_id: &str,
    ) -> Result<DedupVerdict, RuntimeError> {
        if !mention.mentions(seat_id) {
            return Err(SignalError::NotMentionTarget.into());
        }
        self.offer(mention.dedup_key_for(seat_id)?)
    }
}

impl<S: Store> std::fmt::Debug for ChannelInbox<S> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ChannelInbox")
            .field("keys", &self.keys.len())
            .field("generation", &self.generation)
            .field("recovered_from_backup", &self.recovered_from_backup)
            .finish_non_exhaustive()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wc_storage::MemoryStore;

    fn key(message: &str) -> DedupKey {
        DedupKey::new("c", message, "s").unwrap()
    }

    #[test]
    fn capacity_boundary_last_fits_overflow_refused_reopens() {
        // Same code path as offer() with the production cap; a
        // small limit keeps the boundary test fast. decode_ledger
        // rejects count > MAX_LEDGER_KEYS and offer() caps at the
        // same constant, so write and read caps cannot diverge.
        let mut inbox = ChannelInbox::open(MemoryStore::new()).unwrap();
        assert_eq!(
            inbox.offer_capped(key("m0"), 2).unwrap(),
            DedupVerdict::Fresh
        );
        // Last key inside the cap fills the ledger and reopens.
        assert_eq!(
            inbox.offer_capped(key("m1"), 2).unwrap(),
            DedupVerdict::Fresh
        );
        assert_eq!(inbox.len(), 2);
        let mut inbox = ChannelInbox::open(inbox.into_store()).unwrap();
        assert_eq!(inbox.len(), 2);
        // At capacity: existing is Duplicate, new is refused
        // before persisting, ledger unchanged and still reopens.
        assert_eq!(
            inbox.offer_capped(key("m0"), 2).unwrap(),
            DedupVerdict::Duplicate
        );
        match inbox.offer_capped(key("overflow"), 2) {
            Err(RuntimeError::InboxFull { limit }) => assert_eq!(limit, 2),
            other => panic!("expected InboxFull, got {other:?}"),
        }
        assert_eq!(inbox.len(), 2);
        let inbox = ChannelInbox::open(inbox.into_store()).unwrap();
        assert_eq!(inbox.len(), 2);
    }

    #[test]
    fn wcd2_round_trip_and_strict_rejection() {
        let mut keys = BTreeSet::new();
        keys.insert(("c".into(), "m0".into(), "s".into()));
        keys.insert(("c".into(), "m1".into(), "s".into()));
        let bytes = encode_ledger(&keys, 7);
        assert_eq!(decode_ledger(&bytes).unwrap(), (keys, 7));
        // Any single-byte corruption is caught (checksum or parse).
        for i in 0..bytes.len() {
            let mut bad = bytes.clone();
            bad[i] ^= 0xff;
            assert!(decode_ledger(&bad).is_err(), "byte {i}");
        }
        // Truncation and trailing bytes are rejected.
        assert!(decode_ledger(&bytes[..bytes.len() - 1]).is_err());
        let mut trailing = bytes.clone();
        trailing.push(0);
        assert!(decode_ledger(&trailing).is_err());
        // Non-canonical key order with a recomputed checksum is
        // still rejected: one key set, one encoding.
        let mut swapped = Vec::new();
        swapped.extend_from_slice(LEDGER_MAGIC);
        swapped.extend_from_slice(&7u64.to_le_bytes());
        swapped.extend_from_slice(&2u32.to_le_bytes());
        for message in ["m1", "m0"] {
            for field in ["c", message, "s"] {
                swapped.extend_from_slice(&(field.len() as u32).to_le_bytes());
                swapped.extend_from_slice(field.as_bytes());
            }
        }
        let checksum = fnv1a(&swapped);
        swapped.extend_from_slice(&checksum.to_le_bytes());
        match decode_ledger(&swapped) {
            Err(RuntimeError::CorruptInbox(why)) => {
                assert!(why.contains("canonical"), "{why}")
            }
            other => panic!("expected canonical-order rejection, got {other:?}"),
        }
    }
}
