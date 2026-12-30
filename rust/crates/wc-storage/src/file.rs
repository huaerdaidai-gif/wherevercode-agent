use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

/// 临时文件名序号：同一进程内每次原子写取唯一值，避免两个
/// `FileStore` 实例（或两个进程）同键并发写时共用同一临时文件
/// 互相截断、或一方 rename 后另一方 rename 找不到临时文件。
static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

use crate::name::{decode_name, encode_name, validate_name};
use crate::{StorageError, Store};

/// 文件实现：每个键对应一个文件，键 hex 编码作为文件名。
pub struct FileStore {
    base: PathBuf,
    lock: Mutex<()>,
}

impl std::fmt::Debug for FileStore {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FileStore")
            .field("base", &self.base)
            .finish()
    }
}

impl FileStore {
    pub fn new<P: AsRef<Path>>(base: P) -> Result<Self, StorageError> {
        let base = base.as_ref().to_path_buf();
        fs::create_dir_all(&base)?;
        Ok(FileStore {
            base,
            lock: Mutex::new(()),
        })
    }

    fn ns_dir(&self, namespace: &str) -> Result<PathBuf, StorageError> {
        let encoded = encode_name(namespace)?;
        let dir = self.base.join(encoded);
        fs::create_dir_all(&dir)?;
        Ok(dir)
    }

    fn key_path(&self, namespace: &str, key: &str) -> Result<PathBuf, StorageError> {
        let encoded = encode_name(key)?;
        Ok(self.ns_dir(namespace)?.join(encoded))
    }

    /// 原子写：写临时文件 -> fsync -> rename 覆盖目标 -> fsync 目录。
    ///
    /// 临时文件名带进程号与进程内序号且不以键名开头：两个实例
    /// （或进程）同键并发写各用各的临时文件，rename 串行落盘，
    /// 读到的永远是某个完整写入值；崩溃残留的临时文件名字含
    /// `.`、hex 解码必失败，`list_keys` 跳过、`get` 不读。
    /// rename 后 fsync 父目录，崩溃后目录项本身不丢（Unix；
    /// Windows 无目录 fsync 语义，跳过）。
    fn atomic_write(&self, path: &Path, value: &[u8]) -> Result<(), StorageError> {
        let parent = path.parent().unwrap_or(&self.base);
        let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
        let tmp = parent.join(format!(".tmp-{}-{seq}", std::process::id()));
        let write = (|| -> io::Result<()> {
            let mut f = fs::File::create(&tmp)?;
            f.write_all(value)?;
            f.sync_all()
        })();
        if let Err(e) = write {
            let _ = fs::remove_file(&tmp);
            return Err(e.into());
        }
        if let Err(e) = fs::rename(&tmp, path) {
            let _ = fs::remove_file(&tmp);
            return Err(e.into());
        }
        sync_dir(parent);
        Ok(())
    }
}

impl Store for FileStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        let path = self.key_path(namespace, key)?;
        match fs::read(&path) {
            Ok(data) => Ok(Some(data)),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e.into()),
        }
    }

    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        let path = self.key_path(namespace, key)?;
        let _guard = self.lock.lock().unwrap();
        self.atomic_write(&path, &value)
    }

    fn delete(&self, namespace: &str, key: &str) -> Result<(), StorageError> {
        let path = self.key_path(namespace, key)?;
        // 与 put 同锁：同实例内 delete 不与进行中的原子写交错，
        // 不会出现 delete 已返回、put 的 rename 又把键复活的次序。
        let _guard = self.lock.lock().unwrap();
        match fs::remove_file(&path) {
            Ok(()) => {
                if let Some(parent) = path.parent() {
                    sync_dir(parent);
                }
                Ok(())
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(e.into()),
        }
    }

    fn list_keys(&self, namespace: &str) -> Result<Vec<String>, StorageError> {
        let encoded_ns = encode_name(namespace)?;
        let dir = self.base.join(encoded_ns);
        let mut keys = Vec::new();
        match fs::read_dir(&dir) {
            Ok(entries) => {
                for entry in entries {
                    let entry = entry?;
                    let name = entry.file_name();
                    let name = name.to_string_lossy();
                    // 只把成功解码且合法的名字当作键；跳过残留 .tmp 文件。
                    if let Some(key) = decode_name(&name) {
                        if validate_name(&key).is_ok() {
                            keys.push(key);
                        }
                    }
                }
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.into()),
        }
        // 与 MemoryStore 一致排序返回，不依赖 read_dir 遍历顺序。
        keys.sort();
        Ok(keys)
    }
}

/// fsync 目录使 rename/delete 的目录项落盘；失败不回滚已完成的
/// 操作（值已可见），故只尽力而为。Windows 跳过。
fn sync_dir(dir: &Path) {
    #[cfg(unix)]
    {
        if let Ok(f) = fs::File::open(dir) {
            let _ = f.sync_all();
        }
    }
    #[cfg(not(unix))]
    {
        let _ = dir;
    }
}
