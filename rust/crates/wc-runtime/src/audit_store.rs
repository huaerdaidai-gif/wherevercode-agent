use wc_audit::AuditLog;
use wc_storage::Store;

use crate::RuntimeError;

const NAMESPACE: &str = "runtime-audit";
const PRIMARY_KEY: &str = "primary";
const BACKUP_KEY: &str = "backup";

/// An [`AuditLog`] persisted through a [`Store`] in two slots.
///
/// Append order is backup-then-primary, memory last. A crash or
/// write failure between the two puts leaves backup holding the
/// newer log while primary still holds the older valid log, so
/// [`Self::open`] arbitrates instead of blindly preferring
/// primary: when both slots verify, the longer log wins only if
/// the shorter is an exact prefix of it; diverged chains fail
/// closed. Memory never claims an entry whose primary write did
/// not complete in this process, but such an entry may still be
/// recovered from backup on the next open (the append error is
/// ambiguous, like a lost acknowledgement).
pub struct PersistentAudit<S: Store> {
    store: S,
    log: AuditLog,
    recovered_from_backup: bool,
}

fn parse_and_verify(bytes: &[u8]) -> Result<AuditLog, RuntimeError> {
    let log = AuditLog::from_bytes(bytes).map_err(RuntimeError::AuditDecode)?;
    log.verify()
        .map_err(|seq| RuntimeError::AuditVerify { seq })?;
    Ok(log)
}

/// Whether `short` is an exact entry-by-entry prefix of `long`.
fn is_prefix(short: &AuditLog, long: &AuditLog) -> bool {
    short.len() <= long.len() && short.entries() == &long.entries()[..short.len()]
}

impl<S: Store> PersistentAudit<S> {
    /// Open (or start) the persisted log, arbitrating the slots:
    ///
    /// - Neither slot present: empty log, nothing written yet.
    /// - One slot verifies, the other missing/corrupt: the valid
    ///   log is used and the other slot repaired from it.
    /// - Both verify and one is an exact prefix of the other: the
    ///   longer (newer) log wins and the stale slot is repaired.
    ///   This covers backup-newer-than-primary after a crash
    ///   between the two append puts.
    /// - Both verify but diverge, or neither verifies: fails
    ///   closed with [`RuntimeError::CorruptAudit`], overwriting
    ///   nothing.
    pub fn open(store: S) -> Result<Self, RuntimeError> {
        let primary = store.get(NAMESPACE, PRIMARY_KEY)?;
        let backup = store.get(NAMESPACE, BACKUP_KEY)?;
        let primary_log = primary.as_deref().map(parse_and_verify);
        let backup_log = backup.as_deref().map(parse_and_verify);
        match (primary_log, backup_log) {
            (None, None) => Ok(Self {
                store,
                log: AuditLog::new(),
                recovered_from_backup: false,
            }),
            (Some(Ok(log)), None) => {
                store.put(NAMESPACE, BACKUP_KEY, log.to_bytes())?;
                Ok(Self {
                    store,
                    log,
                    recovered_from_backup: false,
                })
            }
            (None, Some(Ok(log))) => {
                store.put(NAMESPACE, PRIMARY_KEY, log.to_bytes())?;
                Ok(Self {
                    store,
                    log,
                    recovered_from_backup: true,
                })
            }
            (Some(Ok(primary)), Some(Ok(backup))) => {
                if primary == backup {
                    Ok(Self {
                        store,
                        log: primary,
                        recovered_from_backup: false,
                    })
                } else if is_prefix(&primary, &backup) {
                    store.put(NAMESPACE, PRIMARY_KEY, backup.to_bytes())?;
                    Ok(Self {
                        store,
                        log: backup,
                        recovered_from_backup: true,
                    })
                } else if is_prefix(&backup, &primary) {
                    store.put(NAMESPACE, BACKUP_KEY, primary.to_bytes())?;
                    Ok(Self {
                        store,
                        log: primary,
                        recovered_from_backup: false,
                    })
                } else {
                    Err(RuntimeError::CorruptAudit {
                        primary: format!(
                            "diverged chain: len {} head {:#018x}",
                            primary.len(),
                            primary.head_hash()
                        ),
                        backup: format!(
                            "diverged chain: len {} head {:#018x}",
                            backup.len(),
                            backup.head_hash()
                        ),
                    })
                }
            }
            (Some(Ok(log)), Some(Err(_))) => {
                store.put(NAMESPACE, BACKUP_KEY, log.to_bytes())?;
                Ok(Self {
                    store,
                    log,
                    recovered_from_backup: false,
                })
            }
            (Some(Err(_)), Some(Ok(log))) => {
                store.put(NAMESPACE, PRIMARY_KEY, log.to_bytes())?;
                Ok(Self {
                    store,
                    log,
                    recovered_from_backup: true,
                })
            }
            (Some(Err(e)), None) | (None, Some(Err(e))) => Err(e),
            (Some(Err(primary_err)), Some(Err(backup_err))) => Err(RuntimeError::CorruptAudit {
                primary: primary_err.to_string(),
                backup: backup_err.to_string(),
            }),
        }
    }

    pub fn log(&self) -> &AuditLog {
        &self.log
    }

    /// Whether this open took the log from the backup slot
    /// (primary missing, corrupt, or stale behind backup).
    pub fn recovered_from_backup(&self) -> bool {
        self.recovered_from_backup
    }

    pub fn into_store(self) -> S {
        self.store
    }

    /// Append one entry and persist it before returning its seq.
    /// On store failure the in-memory log is unchanged; if the
    /// backup write landed but the primary write failed, the
    /// entry is still recovered by the next [`Self::open`]
    /// arbitration, so callers must not blindly re-append the
    /// same entry after an error without reopening first.
    pub fn append(
        &mut self,
        at: u64,
        actor: impl Into<String>,
        action: impl Into<String>,
        detail: impl Into<String>,
    ) -> Result<u64, RuntimeError> {
        let mut next = self.log.clone();
        let seq = next.append(at, actor, action, detail).seq();
        let bytes = next.to_bytes();
        self.store.put(NAMESPACE, BACKUP_KEY, bytes.clone())?;
        self.store.put(NAMESPACE, PRIMARY_KEY, bytes)?;
        self.log = next;
        Ok(seq)
    }
}

impl<S: Store> std::fmt::Debug for PersistentAudit<S> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PersistentAudit")
            .field("entries", &self.log.len())
            .field("head_hash", &self.log.head_hash())
            .field("recovered_from_backup", &self.recovered_from_backup)
            .finish_non_exhaustive()
    }
}
