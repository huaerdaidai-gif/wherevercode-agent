use super::*;
use std::fs;
use std::path::PathBuf;

fn temp_dir(tag: u32) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("wc-storage-test-{}-{}", std::process::id(), tag));
    let _ = fs::remove_dir_all(&dir);
    dir
}

fn check_basic<S: Store>(store: &S) {
    assert_eq!(store.get("ns1", "a").unwrap(), None);
    assert!(store.list_keys("ns1").unwrap().is_empty());

    store.put("ns1", "a", b"hello".to_vec()).unwrap();
    assert_eq!(store.get("ns1", "a").unwrap(), Some(b"hello".to_vec()));
    store.put("ns1", "b", b"world".to_vec()).unwrap();
    assert_eq!(
        store.list_keys("ns1").unwrap(),
        vec!["a".to_string(), "b".to_string()]
    );

    store.put("ns1", "a", b"updated".to_vec()).unwrap();
    assert_eq!(store.get("ns1", "a").unwrap(), Some(b"updated".to_vec()));

    store.delete("ns1", "a").unwrap();
    assert_eq!(store.get("ns1", "a").unwrap(), None);
    store.delete("ns1", "nope").unwrap();
    assert_eq!(store.list_keys("ns1").unwrap(), vec!["b".to_string()]);
}

#[test]
fn memory_store_basic() {
    check_basic(&MemoryStore::new());
}

#[test]
fn file_store_basic() {
    let dir = temp_dir(1);
    let store = FileStore::new(&dir).unwrap();
    check_basic(&store);
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn namespace_isolation_memory() {
    let store = MemoryStore::new();
    store.put("ns1", "k", b"v1".to_vec()).unwrap();
    assert_eq!(store.get("ns2", "k").unwrap(), None);
    store.put("ns2", "k", b"v2".to_vec()).unwrap();
    assert_eq!(store.get("ns1", "k").unwrap(), Some(b"v1".to_vec()));
    assert_eq!(store.get("ns2", "k").unwrap(), Some(b"v2".to_vec()));
    store.delete("ns1", "k").unwrap();
    assert_eq!(store.get("ns2", "k").unwrap(), Some(b"v2".to_vec()));
    assert_eq!(store.list_keys("ns2").unwrap(), vec!["k".to_string()]);
}

#[test]
fn namespace_isolation_file() {
    let dir = temp_dir(2);
    let store = FileStore::new(&dir).unwrap();
    store.put("ns1", "k", b"v1".to_vec()).unwrap();
    store.put("ns2", "k", b"v2".to_vec()).unwrap();
    assert_eq!(store.get("ns1", "k").unwrap(), Some(b"v1".to_vec()));
    assert_eq!(store.get("ns2", "k").unwrap(), Some(b"v2".to_vec()));
    assert_eq!(store.list_keys("ns1").unwrap(), vec!["k".to_string()]);
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn file_store_persistence() {
    let dir = temp_dir(3);
    {
        let store = FileStore::new(&dir).unwrap();
        store.put("ns1", "persist", b"data-42".to_vec()).unwrap();
    }
    {
        let store = FileStore::new(&dir).unwrap();
        assert_eq!(
            store.get("ns1", "persist").unwrap(),
            Some(b"data-42".to_vec())
        );
        assert_eq!(store.list_keys("ns1").unwrap(), vec!["persist".to_string()]);
    }
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn invalid_name_rejected() {
    let mem = MemoryStore::new();
    // 空键/空命名空间
    assert!(mem.put("ns", "", b"x".to_vec()).is_err());
    assert!(mem.put("", "k", b"x".to_vec()).is_err());
    assert!(mem.get("", "k").is_err());
    assert!(mem.list_keys("").is_err());

    let dir = temp_dir(4);
    let file = FileStore::new(&dir).unwrap();
    assert!(file.put("ns", "", b"x".to_vec()).is_err());
    assert!(file.get("ns", "").is_err());
    assert!(file.delete("ns", "").is_err());
    assert!(file.put("", "k", b"x".to_vec()).is_err());
    assert!(file.list_keys("").is_err());
    // 过长
    let long = "k".repeat(256);
    assert!(file.put("ns", &long, b"x".to_vec()).is_err());
    assert!(file.put(&long, "k", b"x".to_vec()).is_err());
    // 控制字符
    assert!(file.put("ns", "bad\u{0}key", b"x".to_vec()).is_err());
    // 路径分隔符/点号特例
    assert!(file.put("ns", "a/b", b"x".to_vec()).is_err());
    assert!(file.put("ns", "a\\b", b"x".to_vec()).is_err());
    assert!(file.put("ns", ".", b"x".to_vec()).is_err());
    assert!(file.put("ns", "..", b"x".to_vec()).is_err());
    let _ = fs::remove_dir_all(&dir);
}

// ===== 深化：负例测试（非法键拒绝） =====

/// MemoryStore 与 FileStore 对非法名称的接受集合必须一致。
fn assert_invalid_names_rejected<S: Store>(store: &S) {
    let bad = [
        "",
        ".",
        "..",
        "a/b",
        "a\\b",
        "../escape",
        "bad\u{0}key",
        "bad\nkey",
        "bad\rkey",
        "\u{7f}del",
        "k\u{1}",
    ];
    for k in bad {
        let key_err = store.put("ns", k, b"x".to_vec()).unwrap_err();
        assert!(
            matches!(key_err, StorageError::KeyInvalid(_)),
            "key {:?} should be KeyInvalid, got {:?}",
            k,
            key_err
        );
        assert!(store.get("ns", k).is_err(), "get should reject {:?}", k);
        assert!(
            store.delete("ns", k).is_err(),
            "delete should reject {:?}",
            k
        );
        let ns_err = store.put(k, "key", b"x".to_vec()).unwrap_err();
        assert!(
            matches!(ns_err, StorageError::KeyInvalid(_)),
            "namespace {:?} should be KeyInvalid",
            k
        );
        assert!(
            store.list_keys(k).is_err(),
            "list_keys should reject {:?}",
            k
        );
    }
    // 超长键（> MAX_NAME_LEN = 125）
    let too_long = "k".repeat(126);
    assert!(matches!(
        store.put("ns", &too_long, b"x".to_vec()).unwrap_err(),
        StorageError::KeyInvalid(_)
    ));
    assert!(matches!(
        store.put(&too_long, "key", b"x".to_vec()).unwrap_err(),
        StorageError::KeyInvalid(_)
    ));
    // 边界：恰好 125 字节应合法
    store.put("ns", &"k".repeat(125), b"ok".to_vec()).unwrap();
    assert_eq!(
        store.get("ns", &"k".repeat(125)).unwrap(),
        Some(b"ok".to_vec())
    );
}

#[test]
fn invalid_names_rejected_consistently_memory() {
    assert_invalid_names_rejected(&MemoryStore::new());
}

#[test]
fn invalid_names_rejected_consistently_file() {
    let dir = temp_dir(5);
    let store = FileStore::new(&dir).unwrap();
    assert_invalid_names_rejected(&store);
    // 非法键被拒绝后不得留下任何文件/目录。
    let base_entries = fs::read_dir(&dir).unwrap().count();
    assert_eq!(base_entries, 1, "only the hex-encoded ns dir should exist");
    let _ = fs::remove_dir_all(&dir);
}

// ===== 深化：原子写 =====

#[test]
fn atomic_write_leaves_no_tmp_file() {
    let dir = temp_dir(6);
    let store = FileStore::new(&dir).unwrap();
    store.put("ns", "k", b"v1".to_vec()).unwrap();
    // 写入后目标文件存在，且不留 .tmp 残留。
    let ns_dir = dir.join("6e73"); // hex("ns")
    assert!(ns_dir.join("6b").is_file(), "hex(\"k\") file must exist");
    assert!(!ns_dir.join("6b.tmp").exists(), "no .tmp residue");
    // 覆盖写同样不留 .tmp。
    store.put("ns", "k", b"v2-longer-value".to_vec()).unwrap();
    assert_eq!(
        store.get("ns", "k").unwrap(),
        Some(b"v2-longer-value".to_vec())
    );
    assert!(!ns_dir.join("6b.tmp").exists());
    // list_keys 不把 .tmp 当键。
    assert_eq!(store.list_keys("ns").unwrap(), vec!["k".to_string()]);
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn atomic_write_empty_and_binary_values() {
    let dir = temp_dir(7);
    let store = FileStore::new(&dir).unwrap();
    // 空值
    store.put("ns", "empty", Vec::new()).unwrap();
    assert_eq!(store.get("ns", "empty").unwrap(), Some(Vec::new()));
    // 含 0 字节与非法 UTF-8 序列的二进制值
    let bin = vec![0u8, 1, 0xff, 0xfe, b'x'];
    store.put("ns", "bin", bin.clone()).unwrap();
    assert_eq!(store.get("ns", "bin").unwrap(), Some(bin));
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn atomic_write_overwrite_is_visible_immediately() {
    let dir = temp_dir(8);
    let store = FileStore::new(&dir).unwrap();
    for i in 0..50u32 {
        let v = i.to_be_bytes().to_vec();
        store.put("ns", "counter", v.clone()).unwrap();
        // rename 原子替换后读到的必须是最新完整值。
        assert_eq!(store.get("ns", "counter").unwrap(), Some(v));
    }
    let _ = fs::remove_dir_all(&dir);
}

// ===== 深化：删除语义 =====

#[test]
fn delete_semantics_idempotent_and_scoped_memory() {
    let store = MemoryStore::new();
    // 删除不存在的键：静默成功。
    store.delete("ns", "ghost").unwrap();
    // 删除不存在的命名空间：静默成功。
    store.delete("ghost-ns", "k").unwrap();
    store.put("ns1", "k", b"v".to_vec()).unwrap();
    // 重复删除同一键：第二次仍是成功。
    store.delete("ns1", "k").unwrap();
    store.delete("ns1", "k").unwrap();
    assert_eq!(store.get("ns1", "k").unwrap(), None);
    assert!(store.list_keys("ns1").unwrap().is_empty());
    // 删除不影响其他命名空间。
    store.put("ns1", "k", b"v1".to_vec()).unwrap();
    store.put("ns2", "k", b"v2".to_vec()).unwrap();
    store.delete("ns1", "k").unwrap();
    assert_eq!(store.get("ns2", "k").unwrap(), Some(b"v2".to_vec()));
}

#[test]
fn delete_semantics_idempotent_and_scoped_file() {
    let dir = temp_dir(9);
    let store = FileStore::new(&dir).unwrap();
    // 删除不存在的键/命名空间：静默成功。
    store.delete("ns", "ghost").unwrap();
    store.delete("ghost-ns", "k").unwrap();
    store.put("ns1", "k", b"v".to_vec()).unwrap();
    store.put("ns2", "k", b"v2".to_vec()).unwrap();
    store.delete("ns1", "k").unwrap();
    // 文件确实被移除。
    assert!(
        !dir.join("6e7331").join("6b").exists(),
        "hex(\"ns1\"); hex(\"k\")"
    );
    store.delete("ns1", "k").unwrap(); // 幂等
    assert_eq!(store.get("ns1", "k").unwrap(), None);
    assert!(store.list_keys("ns1").unwrap().is_empty());
    // 其他命名空间不受影响。
    assert_eq!(store.get("ns2", "k").unwrap(), Some(b"v2".to_vec()));
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn delete_then_recreate_file() {
    let dir = temp_dir(10);
    let store = FileStore::new(&dir).unwrap();
    store.put("ns", "k", b"v1".to_vec()).unwrap();
    store.delete("ns", "k").unwrap();
    store.put("ns", "k", b"v2".to_vec()).unwrap();
    assert_eq!(store.get("ns", "k").unwrap(), Some(b"v2".to_vec()));
    assert_eq!(store.list_keys("ns").unwrap(), vec!["k".to_string()]);
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn list_keys_ignores_tmp_and_invalid_entries() {
    let dir = temp_dir(11);
    let store = FileStore::new(&dir).unwrap();
    store.put("ns", "real", b"v".to_vec()).unwrap();
    // 手工放一个残留 .tmp 与一个无法解码的垃圾文件名。
    let ns_dir = dir.join("6e73");
    fs::write(ns_dir.join("7265616c.tmp"), b"partial").unwrap();
    fs::write(ns_dir.join("zz!"), b"junk").unwrap();
    assert_eq!(store.list_keys("ns").unwrap(), vec!["real".to_string()]);
    // get 指向 .tmp 文件名不可能由合法键构造，不受影响。
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn multi_byte_utf8_names_roundtrip() {
    let dir = temp_dir(12);
    let store = FileStore::new(&dir).unwrap();
    let key = "键名-キー-🔑";
    let ns = "命名空间";
    store.put(ns, key, b"utf8".to_vec()).unwrap();
    assert_eq!(store.get(ns, key).unwrap(), Some(b"utf8".to_vec()));
    assert_eq!(store.list_keys(ns).unwrap(), vec![key.to_string()]);
    store.delete(ns, key).unwrap();
    assert_eq!(store.get(ns, key).unwrap(), None);
    let _ = fs::remove_dir_all(&dir);
}

// ===== 覆盖补齐：125 字节命名空间成功用例 =====

/// 恰好 125 字节的命名空间与键同时使用必须成功（此前只有 125 字节
/// 键的成功用例，命名空间只有 126 字节拒绝用例）。上限按字节计，
/// 不是按字符计：多字节字符拼到恰好 125 字节同样合法，126 字节拒绝。
fn check_max_length_namespace_and_key<S: Store>(store: &S) {
    let ns = "n".repeat(125);
    let key = "k".repeat(125);
    assert_eq!(ns.len(), 125);
    assert_eq!(key.len(), 125);
    store.put(&ns, &key, b"max".to_vec()).unwrap();
    assert_eq!(store.get(&ns, &key).unwrap(), Some(b"max".to_vec()));
    assert_eq!(store.list_keys(&ns).unwrap(), vec![key.clone()]);

    // 仅末字节不同的另一个 125 字节命名空间与之隔离。
    let other_ns = format!("{}m", "n".repeat(124));
    assert_eq!(other_ns.len(), 125);
    assert_eq!(store.get(&other_ns, &key).unwrap(), None);
    store.put(&other_ns, &key, b"other".to_vec()).unwrap();
    assert_eq!(store.get(&ns, &key).unwrap(), Some(b"max".to_vec()));
    assert_eq!(store.get(&other_ns, &key).unwrap(), Some(b"other".to_vec()));

    // 多字节边界：62 个 2 字节字符 + 1 个 ASCII = 125 字节，合法。
    let ns_mb = format!("{}a", "\u{e9}".repeat(62));
    let key_mb = format!("{}b", "\u{e9}".repeat(62));
    assert_eq!(ns_mb.len(), 125);
    assert_eq!(key_mb.len(), 125);
    store.put(&ns_mb, &key_mb, b"mb".to_vec()).unwrap();
    assert_eq!(store.get(&ns_mb, &key_mb).unwrap(), Some(b"mb".to_vec()));
    assert_eq!(store.list_keys(&ns_mb).unwrap(), vec![key_mb.clone()]);

    // 63 个 2 字节字符 = 126 字节，命名空间与键都必须拒绝。
    let too_long_mb = "\u{e9}".repeat(63);
    assert_eq!(too_long_mb.len(), 126);
    assert!(matches!(
        store.put(&too_long_mb, "key", b"x".to_vec()).unwrap_err(),
        StorageError::KeyInvalid(_)
    ));
    assert!(matches!(
        store.put("ns", &too_long_mb, b"x".to_vec()).unwrap_err(),
        StorageError::KeyInvalid(_)
    ));

    // 最大长度命名空间下的删除同样可用且不影响隔离的命名空间。
    store.delete(&ns, &key).unwrap();
    assert_eq!(store.get(&ns, &key).unwrap(), None);
    assert!(store.list_keys(&ns).unwrap().is_empty());
    assert_eq!(store.get(&other_ns, &key).unwrap(), Some(b"other".to_vec()));
}

#[test]
fn max_length_namespace_and_key_memory() {
    check_max_length_namespace_and_key(&MemoryStore::new());
}

#[test]
fn max_length_namespace_and_key_file() {
    let dir = temp_dir(13);
    let store = FileStore::new(&dir).unwrap();
    check_max_length_namespace_and_key(&store);
    let _ = fs::remove_dir_all(&dir);
}

// ===== 覆盖补齐：多键排序专测 =====

/// 多键以乱序插入，list_keys 必须按 String 字典序（字节序）返回，
/// 与插入顺序 / read_dir 遍历顺序无关；覆盖大小写、数字后缀
/// （a10 < a2，非自然排序）、标点与多字节键。
fn multi_key_sorted_expected() -> Vec<String> {
    [
        "A", "Z", "a", "a10", "a2", "alpha", "bravo", "charlie", "delta", "key-1", "key_1", "z",
        "\u{952e}",
    ]
    .iter()
    .map(|k| k.to_string())
    .collect()
}

fn check_list_keys_multi_key_sorted<S: Store>(store: &S) {
    let expected = multi_key_sorted_expected();
    // 逆序插入，保证与期望顺序完全相反。
    for key in expected.iter().rev() {
        store.put("ns", key, key.as_bytes().to_vec()).unwrap();
    }
    // 其他命名空间的键不得串入。
    store.put("other", "aaa", b"x".to_vec()).unwrap();
    assert_eq!(store.list_keys("ns").unwrap(), expected);
    assert_eq!(store.list_keys("other").unwrap(), vec!["aaa".to_string()]);

    // 删除中间键后其余顺序不变；重插后恢复完整顺序。
    store.delete("ns", "alpha").unwrap();
    let without_alpha: Vec<String> = expected
        .iter()
        .filter(|k| k.as_str() != "alpha")
        .cloned()
        .collect();
    assert_eq!(store.list_keys("ns").unwrap(), without_alpha);
    store.put("ns", "alpha", b"alpha".to_vec()).unwrap();
    assert_eq!(store.list_keys("ns").unwrap(), expected);
}

#[test]
fn list_keys_multi_key_sorted_memory() {
    check_list_keys_multi_key_sorted(&MemoryStore::new());
}

#[test]
fn list_keys_multi_key_sorted_file() {
    let dir = temp_dir(14);
    {
        let store = FileStore::new(&dir).unwrap();
        check_list_keys_multi_key_sorted(&store);
    }
    // 重开后（read_dir 顺序任意）内容与顺序都必须与硬编码期望全等，
    // 不只自排序比对（丢键/换键但仍有序时自排序断言会漏检）。
    let store = FileStore::new(&dir).unwrap();
    assert_eq!(store.list_keys("ns").unwrap(), multi_key_sorted_expected());
    let _ = fs::remove_dir_all(&dir);
}
