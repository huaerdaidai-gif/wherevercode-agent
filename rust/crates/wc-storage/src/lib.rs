//! wc-storage: 本地存储抽象层。
//!
//! 提供 `Store` trait 及两个零依赖实现：`MemoryStore` 与 `FileStore`。
//! 键与命名空间均经过校验并 hex 编码以防止路径穿越；文件写入使用临时文件 + fsync + rename 原子替换。
//!
//! Raw values are unversioned legacy bytes. The `migrate` surface
//! ([`encode_envelope`], [`migrate_namespace`], [`rollback_namespace`],
//! [`get_versioned`], [`put_versioned`]) wraps them in a versioned,
//! checksummed envelope losslessly and idempotently, and unwraps them
//! byte-for-byte on rollback, so a format change never strands existing
//! data.

// unsafe-audit root fix: storage layer is pure safe std code; forbid
// unsafe so the audit lint stays green by construction.
#![forbid(unsafe_code)]

mod error;
mod file;
mod memory;
mod migrate;
mod name;
mod store;

pub use error::StorageError;
pub use file::FileStore;
pub use memory::MemoryStore;
pub use migrate::{
    decode_envelope, encode_envelope, get_versioned, migrate_namespace,
    migrate_namespace_marking_legacy, put_versioned, rollback_namespace,
    rollback_namespace_marking_legacy, EnvelopeError, MigrationError, MigrationReport, RollbackReport,
    ENVELOPE_HEADER_LEN, ENVELOPE_MAGIC,
};
pub use store::Store;

#[cfg(test)]
mod tests;
