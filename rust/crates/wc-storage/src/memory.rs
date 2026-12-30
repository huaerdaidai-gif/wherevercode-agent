use std::collections::HashMap;
use std::sync::Mutex;

use crate::name::validate_name;
use crate::{StorageError, Store};

/// 内存实现：`HashMap` + `Mutex`。
#[derive(Default)]
pub struct MemoryStore {
    map: Mutex<HashMap<String, HashMap<String, Vec<u8>>>>,
}

impl MemoryStore {
    pub fn new() -> Self {
        Self::default()
    }
}

impl std::fmt::Debug for MemoryStore {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // Never dump stored values into logs: namespace count only.
        let namespaces = self.map.lock().map(|m| m.len()).unwrap_or(0);
        f.debug_struct("MemoryStore")
            .field("namespaces", &namespaces)
            .finish()
    }
}

impl Store for MemoryStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        validate_name(namespace)?;
        validate_name(key)?;
        let map = self.map.lock().unwrap();
        Ok(map.get(namespace).and_then(|ns| ns.get(key)).cloned())
    }

    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        validate_name(namespace)?;
        validate_name(key)?;
        let mut map = self.map.lock().unwrap();
        map.entry(namespace.to_string())
            .or_default()
            .insert(key.to_string(), value);
        Ok(())
    }

    fn delete(&self, namespace: &str, key: &str) -> Result<(), StorageError> {
        validate_name(namespace)?;
        validate_name(key)?;
        let mut map = self.map.lock().unwrap();
        if let Some(ns) = map.get_mut(namespace) {
            ns.remove(key);
        }
        Ok(())
    }

    fn list_keys(&self, namespace: &str) -> Result<Vec<String>, StorageError> {
        validate_name(namespace)?;
        let map = self.map.lock().unwrap();
        let mut keys: Vec<String> = map
            .get(namespace)
            .map(|ns| ns.keys().cloned().collect())
            .unwrap_or_default();
        keys.sort();
        Ok(keys)
    }
}
