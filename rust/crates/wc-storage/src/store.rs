use crate::StorageError;

/// 存储抽象：命名空间隔离的键值存储。
pub trait Store {
    /// 读取键对应的值，不存在时返回 `Ok(None)`。
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError>;
    /// 写入键值（覆盖旧值），写入原子可见。
    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError>;
    /// 删除键，键不存在时静默成功。
    fn delete(&self, namespace: &str, key: &str) -> Result<(), StorageError>;
    /// 列出命名空间下的所有键（排序返回）。
    fn list_keys(&self, namespace: &str) -> Result<Vec<String>, StorageError>;
}
