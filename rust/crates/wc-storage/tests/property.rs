//! Deterministic property tests for wc-storage (seeded PRNG, no
//! external fuzz/property dependency): both `Store` implementations
//! are driven by random operation sequences and checked against a
//! `HashMap` model after every step, and fuzzed names are accepted
//! or rejected identically by the memory and file stores.

use std::collections::HashMap;
use std::path::PathBuf;

use wc_storage::{FileStore, MemoryStore, StorageError, Store};

struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }
    fn below(&mut self, bound: usize) -> usize {
        (self.next() % bound as u64) as usize
    }
    fn bytes(&mut self, len: usize) -> Vec<u8> {
        (0..len).map(|_| self.next() as u8).collect()
    }
}

type Model = HashMap<(String, String), Vec<u8>>;

/// Drive `store` with random put/get/delete/list operations over a
/// small namespace/key space (so collisions and overwrites are
/// frequent) and assert the model agrees after every operation.
/// Names include dots, dashes, underscores and multi-byte UTF-8,
/// all of which are valid single-segment names.
fn drive_model<S: Store>(store: &S, rng: &mut Rng, ops: usize) {
    let namespaces = ["ns-a", "ns.b", "命名空间", "x"];
    let keys = ["k1", "k2", "a.b.c", "键", "with-dash_and_underscore", "Z"];
    let mut model: Model = HashMap::new();
    for step in 0..ops {
        let namespace = namespaces[rng.below(namespaces.len())];
        let key = keys[rng.below(keys.len())];
        match rng.below(4) {
            0 => {
                let value_len = rng.below(129);
                let value = rng.bytes(value_len);
                store.put(namespace, key, value.clone()).unwrap();
                model.insert((namespace.to_string(), key.to_string()), value);
            }
            1 => {
                let expected = model.get(&(namespace.to_string(), key.to_string()));
                assert_eq!(
                    store.get(namespace, key).unwrap().as_ref(),
                    expected,
                    "step {step} get {namespace}/{key}"
                );
            }
            2 => {
                store.delete(namespace, key).unwrap();
                model.remove(&(namespace.to_string(), key.to_string()));
                assert_eq!(store.get(namespace, key).unwrap(), None);
            }
            _ => {
                let mut expected: Vec<String> = model
                    .keys()
                    .filter(|(ns, _)| ns == namespace)
                    .map(|(_, k)| k.clone())
                    .collect();
                expected.sort();
                assert_eq!(
                    store.list_keys(namespace).unwrap(),
                    expected,
                    "step {step} list {namespace}"
                );
            }
        }
    }
    // Final full sweep: every modelled entry reads back byte-exact,
    // and namespaces stay isolated from each other.
    for ((namespace, key), value) in &model {
        assert_eq!(store.get(namespace, key).unwrap().as_ref(), Some(value));
    }
}

#[test]
fn memory_store_matches_model_under_random_ops() {
    let mut rng = Rng(0x5702_a6e0_2026_1229);
    drive_model(&MemoryStore::new(), &mut rng, 2048);
}

fn temp_base(tag: &str) -> PathBuf {
    let base =
        std::env::temp_dir().join(format!("wc-storage-property-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&base);
    base
}

#[test]
fn file_store_matches_model_and_survives_reopen() {
    let base = temp_base("model");
    let mut rng = Rng(0x5702_a6e1_2026_1229);
    {
        let store = FileStore::new(&base).unwrap();
        drive_model(&store, &mut rng, 512);
        // A known sentinel written before "restart".
        store
            .put("persist", "sentinel", vec![0, 1, 2, 255])
            .unwrap();
    }
    let reopened = FileStore::new(&base).unwrap();
    assert_eq!(
        reopened.get("persist", "sentinel").unwrap(),
        Some(vec![0, 1, 2, 255])
    );
    assert_eq!(
        reopened.list_keys("persist").unwrap(),
        vec!["sentinel".to_string()]
    );
    // Deleting a missing key and listing a missing namespace are
    // silent successes, matching MemoryStore.
    reopened.delete("persist", "never-existed").unwrap();
    assert_eq!(
        reopened.list_keys("never-existed").unwrap(),
        Vec::<String>::new()
    );
    let _ = std::fs::remove_dir_all(&base);
}

/// A name is valid iff it is non-empty, at most 125 bytes, free of
/// control characters and path separators, and not "." or "..".
/// This mirrors the documented contract both stores must share.
fn expected_valid(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= 125
        && !name.chars().any(|c| c.is_control())
        && !name.contains('/')
        && !name.contains('\\')
        && name != "."
        && name != ".."
}

#[test]
fn fuzzed_names_are_accepted_identically_by_both_stores() {
    let base = temp_base("names");
    let memory = MemoryStore::new();
    let file = FileStore::new(&base).unwrap();
    let mut rng = Rng(0x5702_a6e2_2026_1229);
    // Alphabet deliberately mixes valid characters with every
    // rejected class: separators, dots, controls, multi-byte UTF-8.
    let alphabet: Vec<char> = vec![
        'a', 'Z', '0', '.', '-', '_', '/', '\\', '\0', '\n', '\t', '键', 'é', ' ',
    ];
    for _ in 0..1024 {
        let len = rng.below(20);
        let name: String = (0..len)
            .map(|_| alphabet[rng.below(alphabet.len())])
            .collect();
        let valid = expected_valid(&name);
        for (label, result) in [
            ("memory", memory.put("ns", &name, vec![7])),
            ("file", file.put("ns", &name, vec![7])),
        ] {
            match result {
                Ok(()) => assert!(valid, "{label} accepted invalid name {name:?}"),
                Err(StorageError::KeyInvalid(_)) => {
                    assert!(!valid, "{label} rejected valid name {name:?}")
                }
                Err(other) => panic!("{label} put {name:?}: unexpected error {other:?}"),
            }
        }
        if valid {
            assert_eq!(memory.get("ns", &name).unwrap(), Some(vec![7]));
            assert_eq!(file.get("ns", &name).unwrap(), Some(vec![7]));
        }
    }
    // Boundary lengths around the 125-byte cap, ASCII and multi-byte.
    for name in [
        "a".repeat(124),
        "a".repeat(125),
        "a".repeat(126),
        "键".repeat(41), // 123 bytes
        "键".repeat(42), // 126 bytes: over the cap
    ] {
        let valid = expected_valid(&name);
        assert_eq!(memory.put("ns", &name, vec![1]).is_ok(), valid);
        assert_eq!(file.put("ns", &name, vec![1]).is_ok(), valid);
        if valid {
            assert_eq!(file.get("ns", &name).unwrap(), Some(vec![1]));
            assert!(file.list_keys("ns").unwrap().contains(&name));
        }
    }
    let _ = std::fs::remove_dir_all(&base);
}
