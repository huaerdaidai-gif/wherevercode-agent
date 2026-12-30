use wc_storage::Store;
use wc_task_server::{SnapshotError, TaskService};

use crate::RuntimeError;

const NAMESPACE: &str = "runtime-task-ledger";
const PRIMARY_KEY: &str = "primary";
const BACKUP_KEY: &str = "backup";

/// A [`TaskService`] ledger persisted through a [`Store`] in two
/// slots, mirroring [`crate::PersistentAudit`]'s crash model.
///
/// Every mutation runs against a clone, is serialized as a `WCT1`
/// snapshot stamped with `generation + 1`, written to the backup
/// slot first and the primary slot second, and only then swapped
/// into memory. A failed write therefore never leaves memory
/// ahead of disk; if the backup write landed but the primary
/// write failed, the mutation is still recovered by the next
/// [`Self::open`] (the error is ambiguous, like a lost
/// acknowledgement — the instance is then poisoned
/// ([`Self::needs_reopen`]) and refuses further mutations until
/// reopened, so a stale baseline can never overwrite the
/// recovered state; rely on the ledger's own dispatch/action
/// idempotency keys to dedupe the retry after reopen).
///
/// [`Self::open`] arbitrates the slots by the generation inside
/// each checksummed snapshot: the higher generation wins and the
/// stale or corrupt slot is repaired from it. Equal generations
/// with different bytes mean two writers diverged from the same
/// base (for example two processes mutating concurrently); that
/// fails closed with [`RuntimeError::CorruptTaskLedger`] and
/// overwrites nothing, rather than silently picking a winner.
/// That detection covers crash-interleaved slot writes; it is
/// not a cross-process lock — a host must still run a single
/// writer (within one process, share the store as
/// `Arc<Mutex<PersistentTaskService<_>>>` so mutations
/// serialize), because a second writer that completes both slot
/// writes overwrites the first, exactly like
/// [`crate::PersistentAudit`].
///
/// No clock is read here: mutations receive the caller's `now`
/// through the closure, exactly like the in-memory service.
pub struct PersistentTaskService<S: Store> {
    store: S,
    service: TaskService,
    generation: u64,
    recovered_from_backup: bool,
    poisoned: bool,
}

fn parse(bytes: &[u8]) -> Result<(TaskService, u64), SnapshotError> {
    TaskService::from_snapshot_bytes(bytes)
}

impl<S: Store> PersistentTaskService<S> {
    /// Open (or start) the persisted ledger, arbitrating slots:
    ///
    /// - Neither slot present: empty ledger at generation 0,
    ///   nothing written yet.
    /// - One slot valid, the other missing/corrupt: the valid
    ///   ledger is used and the other slot repaired from it.
    /// - Both valid: the higher generation wins and the stale
    ///   slot is repaired; equal generations must be byte-equal.
    /// - Both corrupt, or equal-generation divergence: fails
    ///   closed, overwriting nothing.
    pub fn open(store: S) -> Result<Self, RuntimeError> {
        let primary = store.get(NAMESPACE, PRIMARY_KEY)?;
        let backup = store.get(NAMESPACE, BACKUP_KEY)?;
        let primary_parsed = primary.as_deref().map(parse);
        let backup_parsed = backup.as_deref().map(parse);
        match (primary_parsed, backup_parsed) {
            (None, None) => Ok(Self {
                store,
                service: TaskService::new(),
                generation: 0,
                recovered_from_backup: false,
                poisoned: false,
            }),
            (Some(Ok((service, generation))), None) => {
                store.put(NAMESPACE, BACKUP_KEY, service.to_snapshot_bytes(generation))?;
                Ok(Self {
                    store,
                    service,
                    generation,
                    recovered_from_backup: false,
                    poisoned: false,
                })
            }
            (None, Some(Ok((service, generation)))) => {
                store.put(
                    NAMESPACE,
                    PRIMARY_KEY,
                    service.to_snapshot_bytes(generation),
                )?;
                Ok(Self {
                    store,
                    service,
                    generation,
                    recovered_from_backup: true,
                    poisoned: false,
                })
            }
            (Some(Ok((primary_service, primary_gen))), Some(Ok((backup_service, backup_gen)))) => {
                if primary_gen == backup_gen {
                    if primary.as_deref() == backup.as_deref() {
                        Ok(Self {
                            store,
                            service: primary_service,
                            generation: primary_gen,
                            recovered_from_backup: false,
                            poisoned: false,
                        })
                    } else {
                        Err(RuntimeError::CorruptTaskLedger {
                            primary: format!("diverged ledger at generation {primary_gen}"),
                            backup: format!("diverged ledger at generation {backup_gen}"),
                        })
                    }
                } else if backup_gen > primary_gen {
                    store.put(
                        NAMESPACE,
                        PRIMARY_KEY,
                        backup_service.to_snapshot_bytes(backup_gen),
                    )?;
                    Ok(Self {
                        store,
                        service: backup_service,
                        generation: backup_gen,
                        recovered_from_backup: true,
                        poisoned: false,
                    })
                } else {
                    store.put(
                        NAMESPACE,
                        BACKUP_KEY,
                        primary_service.to_snapshot_bytes(primary_gen),
                    )?;
                    Ok(Self {
                        store,
                        service: primary_service,
                        generation: primary_gen,
                        recovered_from_backup: false,
                        poisoned: false,
                    })
                }
            }
            (Some(Ok((service, generation))), Some(Err(_))) => {
                store.put(NAMESPACE, BACKUP_KEY, service.to_snapshot_bytes(generation))?;
                Ok(Self {
                    store,
                    service,
                    generation,
                    recovered_from_backup: false,
                    poisoned: false,
                })
            }
            (Some(Err(_)), Some(Ok((service, generation)))) => {
                store.put(
                    NAMESPACE,
                    PRIMARY_KEY,
                    service.to_snapshot_bytes(generation),
                )?;
                Ok(Self {
                    store,
                    service,
                    generation,
                    recovered_from_backup: true,
                    poisoned: false,
                })
            }
            (Some(Err(e)), None) | (None, Some(Err(e))) => Err(RuntimeError::TaskSnapshot(e)),
            (Some(Err(primary_err)), Some(Err(backup_err))) => {
                Err(RuntimeError::CorruptTaskLedger {
                    primary: primary_err.to_string(),
                    backup: backup_err.to_string(),
                })
            }
        }
    }

    /// The current in-memory ledger. Read-only: mutations go
    /// through [`Self::mutate`] so they persist before they are
    /// visible.
    pub fn service(&self) -> &TaskService {
        &self.service
    }

    /// Persistence generation of the current ledger. It advances
    /// by one per persisted mutation and is the slot-arbitration
    /// order on the next open.
    pub fn generation(&self) -> u64 {
        self.generation
    }

    /// Whether this open took the ledger from the backup slot
    /// (primary missing, corrupt, or stale behind backup).
    pub fn recovered_from_backup(&self) -> bool {
        self.recovered_from_backup
    }

    /// Whether a partial write poisoned this instance: disk is
    /// ahead of memory, mutations are refused with
    /// [`RuntimeError::TaskLedgerPoisoned`], and the ledger must
    /// be reopened before further writes.
    pub fn needs_reopen(&self) -> bool {
        self.poisoned
    }

    pub fn into_store(self) -> S {
        self.store
    }

    /// Apply one mutation and persist it before returning.
    ///
    /// The closure runs against a clone; if the ledger bytes are
    /// unchanged afterwards (a read, a rejected operation, an
    /// idempotent replay) nothing is written and the generation
    /// does not advance. Otherwise the new snapshot is written
    /// backup-then-primary and only then swapped into memory, so
    /// a store failure leaves the in-memory ledger exactly as it
    /// was. The closure's return value is handed back untouched —
    /// including a service-layer `Err`, whose partial effects (a
    /// lease sweep that ran before the rejection, say) persist
    /// like any other state change.
    ///
    /// Cost is one whole-ledger snapshot per mutation (clone +
    /// encode + two slot writes): simple and crash-exact at this
    /// layer's scale, not an incremental journal.
    pub fn mutate<R>(
        &mut self,
        apply: impl FnOnce(&mut TaskService) -> R,
    ) -> Result<R, RuntimeError> {
        if self.poisoned {
            return Err(RuntimeError::TaskLedgerPoisoned);
        }
        let current = self.service.to_snapshot_bytes(self.generation);
        let mut next = self.service.clone();
        let result = apply(&mut next);
        if next.to_snapshot_bytes(self.generation) == current {
            return Ok(result);
        }
        let generation = self
            .generation
            .checked_add(1)
            .ok_or(RuntimeError::TaskLedgerGenerationExhausted)?;
        let bytes = next.to_snapshot_bytes(generation);
        // Either slot write failing is an ambiguous commit: the
        // Store contract promises atomic visibility, not that an
        // Err means nothing landed. Poison the instance on any
        // slot failure so a later mutation cannot overwrite a
        // possibly-landed newer snapshot from the stale
        // baseline; reopen arbitrates by generation.
        if let Err(error) = self.store.put(NAMESPACE, BACKUP_KEY, bytes.clone()) {
            self.poisoned = true;
            return Err(error.into());
        }
        if let Err(error) = self.store.put(NAMESPACE, PRIMARY_KEY, bytes) {
            self.poisoned = true;
            return Err(error.into());
        }
        self.service = next;
        self.generation = generation;
        Ok(result)
    }
}

impl<S: Store> std::fmt::Debug for PersistentTaskService<S> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PersistentTaskService")
            .field("tasks", &self.service.list_all().len())
            .field("generation", &self.generation)
            .field("recovered_from_backup", &self.recovered_from_backup)
            .finish_non_exhaustive()
    }
}
