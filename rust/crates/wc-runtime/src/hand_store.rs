//! [`PersistentHand`]: the hand decision engine with its audit
//! log, tail anchor and emergency-stop latch persisted as one
//! record, so a restart cannot forget a stop, an executed
//! command, or the audit tail.

use wc_audit::AuditLog;
use wc_hand::{Command, Executor, HandEngine, HandError, Outcome};
use wc_storage::Store;

use crate::RuntimeError;

const NAMESPACE: &str = "runtime-hand";
const PRIMARY_KEY: &str = "primary";
const BACKUP_KEY: &str = "backup";
const RECORD_MAGIC: &[u8; 4] = b"WCH1";
/// magic + generation + stopped + anchor_len + anchor_head +
/// audit_len, then the audit bytes, then the checksum.
const HEADER_LEN: usize = 4 + 8 + 1 + 8 + 8 + 4;
const CHECKSUM_LEN: usize = 8;

fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

struct HandRecord {
    generation: u64,
    stopped: bool,
    audit: AuditLog,
}

fn encode_record(generation: u64, stopped: bool, audit: &AuditLog) -> Vec<u8> {
    let audit_bytes = audit.to_bytes();
    let mut out = Vec::with_capacity(HEADER_LEN + audit_bytes.len() + CHECKSUM_LEN);
    out.extend_from_slice(RECORD_MAGIC);
    out.extend_from_slice(&generation.to_le_bytes());
    out.push(u8::from(stopped));
    out.extend_from_slice(&(audit.len() as u64).to_le_bytes());
    out.extend_from_slice(&audit.head_hash().to_le_bytes());
    out.extend_from_slice(&(audit_bytes.len() as u32).to_le_bytes());
    out.extend_from_slice(&audit_bytes);
    let checksum = fnv1a(&out);
    out.extend_from_slice(&checksum.to_le_bytes());
    out
}

/// Strict decode: bad magic, truncation, trailing bytes, checksum
/// mismatch, a stopped byte other than 0/1, generation zero, an
/// audit log that does not parse or verify, and an anchor that
/// does not match the audit tail are all corruption, never a
/// partial state. The FNV-1a checksum detects corruption, not
/// tampering (same stance as `WCD2` / `WCT1`); the anchor inside
/// the same checksummed record still catches tail deletion that
/// rewrites only the audit bytes.
fn decode_record(bytes: &[u8]) -> Result<HandRecord, RuntimeError> {
    if bytes.len() < HEADER_LEN + CHECKSUM_LEN {
        return Err(RuntimeError::CorruptHand("hand record too short"));
    }
    let (body, checksum) = bytes.split_at(bytes.len() - CHECKSUM_LEN);
    if u64::from_le_bytes(checksum.try_into().expect("8 bytes")) != fnv1a(body) {
        return Err(RuntimeError::CorruptHand("hand record checksum mismatch"));
    }
    if &body[0..4] != RECORD_MAGIC {
        return Err(RuntimeError::CorruptHand("bad hand record magic"));
    }
    let generation = u64::from_le_bytes(body[4..12].try_into().expect("8 bytes"));
    if generation == 0 {
        return Err(RuntimeError::CorruptHand("hand record generation is zero"));
    }
    let stopped = match body[12] {
        0 => false,
        1 => true,
        _ => {
            return Err(RuntimeError::CorruptHand(
                "hand record stopped byte invalid",
            ))
        }
    };
    let anchor_len = u64::from_le_bytes(body[13..21].try_into().expect("8 bytes"));
    let anchor_head = u64::from_le_bytes(body[21..29].try_into().expect("8 bytes"));
    let audit_len = u32::from_le_bytes(body[29..33].try_into().expect("4 bytes")) as usize;
    let audit_bytes = body
        .get(HEADER_LEN..HEADER_LEN + audit_len)
        .ok_or(RuntimeError::CorruptHand("hand record audit truncated"))?;
    if HEADER_LEN + audit_len != body.len() {
        return Err(RuntimeError::CorruptHand(
            "trailing bytes after hand record audit",
        ));
    }
    let audit = AuditLog::from_bytes(audit_bytes)
        .map_err(|_| RuntimeError::CorruptHand("hand record audit does not parse"))?;
    audit
        .verify()
        .map_err(|_| RuntimeError::CorruptHand("hand record audit chain broken"))?;
    if audit.len() as u64 != anchor_len || audit.head_hash() != anchor_head {
        return Err(RuntimeError::CorruptHand(
            "hand record anchor does not match audit tail",
        ));
    }
    Ok(HandRecord {
        generation,
        stopped,
        audit,
    })
}

/// Whether `short` is an exact entry-by-entry prefix of `long`.
fn is_prefix(short: &AuditLog, long: &AuditLog) -> bool {
    short.len() <= long.len() && short.entries() == &long.entries()[..short.len()]
}

/// A [`HandEngine`] whose audit log, tail anchor and
/// emergency-stop latch persist through a [`Store`] in two
/// generation-arbitrated slots as one `WCH1` record, closing
/// the restart gaps of the in-memory engine: a stop latched
/// before a restart is still latched after it, a command that
/// executed (or whose `hand_allowed` intent record landed
/// before a crash mid-execution) is still denied as a
/// duplicate, and the audit tail cannot be silently truncated.
///
/// Every audit append is persisted backup-then-primary at the
/// next generation before the operation proceeds — in
/// particular `hand_allowed` is durable before the executor
/// runs, and an outcome record is durable before success is
/// reported. A slot-write failure is an ambiguous commit (the
/// write may have landed despite the error): the instance is
/// poisoned, further `submit` / `reset_stop` are refused with
/// [`RuntimeError::HandPoisoned`] until reopened, and reopening
/// arbitrates by generation. `emergency_stop` is the one
/// exception: it always latches in memory and retries the
/// persist even while poisoned, because refusing a stop is
/// never the safe failure; its error return means the stop is
/// not known durable and this instance must be kept (or the
/// stop retried) rather than reopened-and-trusted.
///
/// [`Self::open`] arbitrates like [`crate::ChannelInbox`]: the
/// higher generation wins and the stale/corrupt/missing slot
/// is repaired from it, but only when the older slot's audit
/// is an exact prefix of the winner's (the log only ever
/// grows); equal generations with different bytes, a higher
/// generation whose audit does not extend the older slot's
/// (forked or rolled-back slots), a single corrupt slot with
/// no valid partner, and both slots corrupt all fail closed
/// overwriting nothing — starting fresh over a corrupt record
/// could resurrect a stopped hand as running.
///
/// This is not a cross-process lock: a host must still run a
/// single writer (share as `Arc<Mutex<PersistentHand<_>>>`
/// within one process). The whole audit log is rewritten per
/// append (no incremental journal), and no real executor or
/// device is involved here: shells inject [`Executor`] exactly
/// as with [`HandEngine`], and real-device behaviour is
/// NOT_RUN.
pub struct PersistentHand<S: Store> {
    store: S,
    engine: HandEngine,
    generation: u64,
    recovered_from_backup: bool,
    poisoned: bool,
}

impl<S: Store> PersistentHand<S> {
    /// Open the persisted hand, arbitrating the two slots.
    /// Neither slot present starts a fresh, running engine with
    /// nothing written yet. Corrupt or diverged state fails
    /// closed and is left untouched for inspection/repair.
    pub fn open(store: S) -> Result<Self, RuntimeError> {
        let primary = store.get(NAMESPACE, PRIMARY_KEY)?;
        let backup = store.get(NAMESPACE, BACKUP_KEY)?;
        let primary_parsed = primary.as_deref().map(decode_record);
        let backup_parsed = backup.as_deref().map(decode_record);

        let winner: Option<(HandRecord, bool)> = match (primary_parsed, backup_parsed) {
            (None, None) => None,
            (Some(Ok(record)), None) | (Some(Ok(record)), Some(Err(_))) => Some((record, false)),
            (None, Some(Ok(record))) | (Some(Err(_)), Some(Ok(record))) => Some((record, true)),
            (Some(Ok(primary_record)), Some(Ok(backup_record))) => {
                if primary_record.generation == backup_record.generation {
                    if primary.as_deref() == backup.as_deref() {
                        Some((primary_record, false))
                    } else {
                        return Err(RuntimeError::CorruptHandSlots {
                            primary: format!(
                                "diverged hand record at generation {}",
                                primary_record.generation
                            ),
                            backup: format!(
                                "diverged hand record at generation {}",
                                backup_record.generation
                            ),
                        });
                    }
                } else if backup_record.generation > primary_record.generation {
                    // Monotonicity: the audit only ever grows, so
                    // the older slot must be an exact prefix of
                    // the winner. Otherwise the slots forked (or
                    // one was rolled back) and picking the higher
                    // generation would silently drop audit
                    // history, executed ids, or a stop.
                    if is_prefix(&primary_record.audit, &backup_record.audit) {
                        Some((backup_record, true))
                    } else {
                        return Err(RuntimeError::CorruptHandSlots {
                            primary: format!(
                                "generation {} audit is not a prefix of backup",
                                primary_record.generation
                            ),
                            backup: format!(
                                "diverged hand record at generation {}",
                                backup_record.generation
                            ),
                        });
                    }
                } else if is_prefix(&backup_record.audit, &primary_record.audit) {
                    Some((primary_record, false))
                } else {
                    return Err(RuntimeError::CorruptHandSlots {
                        primary: format!(
                            "diverged hand record at generation {}",
                            primary_record.generation
                        ),
                        backup: format!(
                            "generation {} audit is not a prefix of primary",
                            backup_record.generation
                        ),
                    });
                }
            }
            (Some(Err(primary_err)), Some(Err(backup_err))) => {
                return Err(RuntimeError::CorruptHandSlots {
                    primary: primary_err.to_string(),
                    backup: backup_err.to_string(),
                });
            }
            (Some(Err(e)), None) | (None, Some(Err(e))) => return Err(e),
        };

        match winner {
            None => Ok(Self {
                store,
                engine: HandEngine::new(),
                generation: 0,
                recovered_from_backup: false,
                poisoned: false,
            }),
            Some((record, recovered_from_backup)) => {
                let bytes = encode_record(record.generation, record.stopped, &record.audit);
                if primary.as_deref() != Some(bytes.as_slice()) {
                    store.put(NAMESPACE, PRIMARY_KEY, bytes.clone())?;
                }
                if backup.as_deref() != Some(bytes.as_slice()) {
                    store.put(NAMESPACE, BACKUP_KEY, bytes)?;
                }
                let anchor = (record.audit.len(), record.audit.head_hash());
                let engine = HandEngine::restore(record.audit, anchor.0, anchor.1, record.stopped);
                Ok(Self {
                    store,
                    engine,
                    generation: record.generation,
                    recovered_from_backup,
                    poisoned: false,
                })
            }
        }
    }

    pub fn engine(&self) -> &HandEngine {
        &self.engine
    }

    pub fn is_stopped(&self) -> bool {
        self.engine.is_stopped()
    }

    /// Persistence generation of the current record. It advances
    /// by one per persisted audit append (a failed attempt also
    /// consumes its generation, so an `emergency_stop` retry can
    /// never recreate an equal-generation divergence) and is
    /// the slot-arbitration order on the next open.
    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// Whether this open took the record from the backup slot
    /// (primary missing, corrupt, or stale behind backup).
    pub fn recovered_from_backup(&self) -> bool {
        self.recovered_from_backup
    }

    /// Whether a partial write poisoned this instance: disk may
    /// hold a record this instance did not confirm, `submit` /
    /// `reset_stop` are refused, and the hand must be reopened
    /// before further commands. `emergency_stop` still latches
    /// and retries the persist while poisoned.
    pub fn needs_reopen(&self) -> bool {
        self.poisoned
    }

    pub fn into_store(self) -> S {
        self.store
    }

    /// Run one command with every audit append persisted before
    /// the operation proceeds (see the type docs). Refused with
    /// [`RuntimeError::HandPoisoned`] while poisoned, before the
    /// executor is touched.
    pub fn submit<E: Executor>(
        &mut self,
        at_ms: i64,
        cmd: &Command,
        executor: &mut E,
    ) -> Result<Outcome, RuntimeError> {
        if self.poisoned {
            return Err(RuntimeError::HandPoisoned);
        }
        let (result, persist_error) = self
            .with_sink(|engine, sink| engine.submit_with_audit_sink(at_ms, cmd, executor, sink));
        finish(result, persist_error)
    }

    /// Latch the emergency stop and persist it. Always latches
    /// in memory and attempts the persist, even while poisoned;
    /// an error means the stop is not known durable.
    pub fn emergency_stop(&mut self, at_ms: i64, actor: &str) -> Result<(), RuntimeError> {
        let (result, persist_error) = self
            .with_sink(|engine, sink| engine.emergency_stop_with_audit_sink(at_ms, actor, sink));
        finish(result, persist_error)
    }

    /// Clear the emergency stop, audited and persisted before
    /// the latch releases in memory. Refused while poisoned:
    /// a stop is never released on unarbitrated state.
    pub fn reset_stop(&mut self, at_ms: i64, actor: &str) -> Result<(), RuntimeError> {
        if self.poisoned {
            return Err(RuntimeError::HandPoisoned);
        }
        let (result, persist_error) =
            self.with_sink(|engine, sink| engine.reset_stop_with_audit_sink(at_ms, actor, sink));
        finish(result, persist_error)
    }

    /// Run one engine operation with the persistence sink wired
    /// to this instance's store/generation/poison flag. The sink
    /// captures the precise [`RuntimeError`] (storage failure or
    /// generation exhaustion) for the caller, while the engine
    /// only sees a [`HandError::AuditFailed`].
    fn with_sink<T>(
        &mut self,
        op: impl FnOnce(&mut HandEngine, wc_hand::AuditSink<'_>) -> Result<T, HandError>,
    ) -> (Result<T, HandError>, Option<RuntimeError>) {
        let Self {
            store,
            engine,
            generation,
            poisoned,
            ..
        } = self;
        let mut persist_error: Option<RuntimeError> = None;
        let result = {
            let mut sink =
                |audit: &AuditLog, _anchor: (usize, u64), stopped: bool| -> Result<(), HandError> {
                    let next = match generation.checked_add(1) {
                        Some(next) => next,
                        None => {
                            *poisoned = true;
                            persist_error = Some(RuntimeError::HandGenerationExhausted);
                            return Err(HandError::AuditFailed(
                                "hand generation exhausted".to_string(),
                            ));
                        }
                    };
                    // Consume the generation even if a slot write
                    // fails ambiguously (see `generation()`).
                    *generation = next;
                    let bytes = encode_record(next, stopped, audit);
                    // Either slot write failing is an ambiguous
                    // commit: poison so no later operation overwrites
                    // a possibly-landed newer record from a stale
                    // baseline; reopen arbitrates by generation.
                    if let Err(error) = store.put(NAMESPACE, BACKUP_KEY, bytes.clone()) {
                        *poisoned = true;
                        persist_error = Some(error.into());
                        return Err(HandError::AuditFailed(
                            "hand record persist failed".to_string(),
                        ));
                    }
                    if let Err(error) = store.put(NAMESPACE, PRIMARY_KEY, bytes) {
                        *poisoned = true;
                        persist_error = Some(error.into());
                        return Err(HandError::AuditFailed(
                            "hand record persist failed".to_string(),
                        ));
                    }
                    Ok(())
                };
            op(engine, &mut sink)
        };
        (result, persist_error)
    }
}

/// Map an engine result plus any captured persist failure to
/// the public error. A persist failure that aborted the
/// operation (engine `AuditFailed`) surfaces as the precise
/// [`RuntimeError`]; a persist failure on a best-effort record
/// behind an executor/timeout error keeps that primary error
/// (the poison flag still records the durability failure).
fn finish<T>(
    result: Result<T, HandError>,
    persist_error: Option<RuntimeError>,
) -> Result<T, RuntimeError> {
    match (result, persist_error) {
        (Err(HandError::AuditFailed(_)), Some(error)) => Err(error),
        (result, _) => result.map_err(RuntimeError::Hand),
    }
}

impl<S: Store> std::fmt::Debug for PersistentHand<S> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PersistentHand")
            .field("generation", &self.generation)
            .field("stopped", &self.engine.is_stopped())
            .field("audit_entries", &self.engine.audit().len())
            .field("recovered_from_backup", &self.recovered_from_backup)
            .field("poisoned", &self.poisoned)
            .finish_non_exhaustive()
    }
}
