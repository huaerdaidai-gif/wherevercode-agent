//! PersistentGateway: gateway config, user rules and the
//! subscription group (health / cursor / last-selected) survive
//! restart as one two-slot `WCG1` record; a mutation is durable
//! before it is visible and corrupt/diverged slots fail closed.

use std::cell::RefCell;
use std::collections::HashSet;
use std::rc::Rc;

use wc_gateway::subscription::{SelectorStrategy, SubNode, SubscriptionGroup};
use wc_gateway::{GatewayConfig, Rule, RuleAction, RuleSource};
use wc_runtime::{PersistentGateway, RuntimeError};
use wc_storage::{MemoryStore, StorageError, Store};

const NS: &str = "runtime-gateway";

/// Store wrapper with per-key put failures, mirroring the hand
/// persistence tests: `fail` errors without landing,
/// `land_then_fail` lands and still errors (ambiguous ack).
#[derive(Clone)]
struct TestStore {
    inner: Rc<MemoryStore>,
    fail: Rc<RefCell<HashSet<String>>>,
    land_then_fail: Rc<RefCell<HashSet<String>>>,
}

impl TestStore {
    fn new() -> Self {
        Self {
            inner: Rc::new(MemoryStore::new()),
            fail: Rc::new(RefCell::new(HashSet::new())),
            land_then_fail: Rc::new(RefCell::new(HashSet::new())),
        }
    }

    fn slot(&self, key: &str) -> Option<Vec<u8>> {
        self.inner.get(NS, key).unwrap()
    }

    fn put_raw(&self, key: &str, value: Vec<u8>) {
        self.inner.put(NS, key, value).unwrap();
    }
}

impl Store for TestStore {
    fn get(&self, namespace: &str, key: &str) -> Result<Option<Vec<u8>>, StorageError> {
        self.inner.get(namespace, key)
    }

    fn put(&self, namespace: &str, key: &str, value: Vec<u8>) -> Result<(), StorageError> {
        if self.land_then_fail.borrow().contains(key) {
            self.inner.put(namespace, key, value)?;
            return Err(StorageError::Io(std::io::Error::other(
                "landed then failed",
            )));
        }
        if self.fail.borrow().contains(key) {
            return Err(StorageError::Io(std::io::Error::other("put failed")));
        }
        self.inner.put(namespace, key, value)
    }

    fn delete(&self, namespace: &str, key: &str) -> Result<(), StorageError> {
        self.inner.delete(namespace, key)
    }

    fn list_keys(&self, namespace: &str) -> Result<Vec<String>, StorageError> {
        self.inner.list_keys(namespace)
    }
}

fn rule(suffix: &str, action: RuleAction) -> Rule {
    Rule::new(suffix, action, RuleSource::User)
}

fn group() -> SubscriptionGroup {
    SubscriptionGroup::new(
        "subs",
        vec![
            SubNode::new("jp-01", Some(80)),
            SubNode::new("us-01", Some(150)),
            SubNode::new("sg-01", Some(50)),
        ],
        SelectorStrategy::RoundRobin,
        500,
    )
}

/// Independent `WCG1` encoder: the tests pin the format instead
/// of trusting the implementation's own encoder. Rules are
/// `(suffix, action_byte, source_byte)`; the group is
/// `(name, strategy_byte, max_latency, nodes, cursor, last)`
/// with nodes `(name, latency, failures, threshold)`.
type RawNode<'a> = (&'a str, Option<u32>, u32, u32);
type RawGroup<'a> = (&'a str, u8, u32, Vec<RawNode<'a>>, u64, Option<u64>);

fn raw_record(
    generation: u64,
    config: [u8; 3],
    rules: &[(&str, u8, u8)],
    group: Option<RawGroup<'_>>,
) -> Vec<u8> {
    fn put_str(out: &mut Vec<u8>, value: &str) {
        out.extend_from_slice(&(value.len() as u32).to_le_bytes());
        out.extend_from_slice(value.as_bytes());
    }
    let mut out = Vec::new();
    out.extend_from_slice(b"WCG1");
    out.extend_from_slice(&generation.to_le_bytes());
    out.extend_from_slice(&config);
    out.extend_from_slice(&(rules.len() as u32).to_le_bytes());
    for (suffix, action, source) in rules {
        put_str(&mut out, suffix);
        out.push(*action);
        out.push(*source);
    }
    match group {
        None => out.push(0),
        Some((name, strategy, max_latency, nodes, cursor, last)) => {
            out.push(1);
            put_str(&mut out, name);
            out.push(strategy);
            out.extend_from_slice(&max_latency.to_le_bytes());
            out.extend_from_slice(&(nodes.len() as u32).to_le_bytes());
            for (node_name, latency, failures, threshold) in nodes {
                put_str(&mut out, node_name);
                match latency {
                    None => out.push(0),
                    Some(latency) => {
                        out.push(1);
                        out.extend_from_slice(&latency.to_le_bytes());
                    }
                }
                out.extend_from_slice(&failures.to_le_bytes());
                out.extend_from_slice(&threshold.to_le_bytes());
            }
            out.extend_from_slice(&cursor.to_le_bytes());
            match last {
                None => out.push(0),
                Some(idx) => {
                    out.push(1);
                    out.extend_from_slice(&idx.to_le_bytes());
                }
            }
        }
    }
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in &out {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    out.extend_from_slice(&hash.to_le_bytes());
    out
}

fn valid_group<'a>() -> RawGroup<'a> {
    (
        "subs",
        2,
        500,
        vec![("jp-01", Some(80), 0, 3), ("us-01", None, 1, 3)],
        1,
        Some(0),
    )
}

#[test]
fn restart_keeps_rules_config_health_and_cursor() {
    let store = TestStore::new();
    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    assert_eq!(gw.generation(), 0);
    assert_eq!(store.slot("primary"), None, "fresh open writes nothing");
    gw.set_config(GatewayConfig {
        ad_block_enabled: false,
        ..GatewayConfig::default()
    })
    .unwrap();
    gw.set_user_rules(vec![rule("google.com", RuleAction::Reject)])
        .unwrap();
    gw.set_subscription(Some(group())).unwrap();
    assert_eq!(gw.select().unwrap(), Some(0));
    // Circuit-break node 1 (threshold 3) before the restart.
    for _ in 0..3 {
        assert!(gw.mark_failure(1).unwrap());
    }
    let generation = gw.generation();
    drop(gw);

    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    assert_eq!(gw.generation(), generation);
    assert!(!gw.config().ad_block_enabled);
    assert_eq!(
        gw.decide("mail.google.com").unwrap().action(),
        RuleAction::Reject,
        "user Reject rule survives restart"
    );
    let restored = gw.subscription().unwrap();
    assert_eq!(restored.health()[1].consecutive_failures(), 3);
    assert!(!restored.health()[1].is_healthy());
    assert_eq!(restored.last_selected(), Some(0));
    // Cursor was 1; node 1 is circuit-broken, so rotation
    // continues at node 2 instead of replaying node 0.
    assert_eq!(gw.select().unwrap(), Some(2));
    assert_eq!(gw.failover().unwrap(), Some(0));
}

#[test]
fn unchanged_mutations_write_nothing() {
    let store = TestStore::new();
    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    gw.set_config(GatewayConfig::default()).unwrap();
    assert_eq!(gw.generation(), 0);
    assert_eq!(store.slot("primary"), None);
    gw.set_subscription(Some(group())).unwrap();
    let generation = gw.generation();
    assert!(!gw.mark_success(0).unwrap(), "already healthy");
    assert_eq!(gw.generation(), generation);
    assert_eq!(gw.select().unwrap(), Some(0));
    assert_eq!(gw.generation(), generation + 1);
}

#[test]
fn invalid_state_rejected_before_any_write() {
    let store = TestStore::new();
    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    // Duplicate normalized suffixes.
    assert!(matches!(
        gw.set_user_rules(vec![
            rule("a.com", RuleAction::Direct),
            rule(".A.com", RuleAction::Reject),
        ]),
        Err(RuntimeError::Gateway(_))
    ));
    // Builtin source in the user table.
    assert!(matches!(
        gw.set_user_rules(vec![Rule::new(
            "a.com",
            RuleAction::Direct,
            RuleSource::Builtin
        )]),
        Err(RuntimeError::Gateway(_))
    ));
    // Empty group and zero latency threshold.
    assert!(matches!(
        gw.set_subscription(Some(SubscriptionGroup::new(
            "g",
            vec![],
            SelectorStrategy::Ordered,
            500
        ))),
        Err(RuntimeError::Gateway(_))
    ));
    assert!(matches!(
        gw.set_subscription(Some(SubscriptionGroup::new(
            "g",
            vec![SubNode::new("n", None)],
            SelectorStrategy::Ordered,
            0
        ))),
        Err(RuntimeError::Gateway(_))
    ));
    assert_eq!(gw.generation(), 0);
    assert_eq!(store.slot("primary"), None);
    assert_eq!(store.slot("backup"), None);
}

#[test]
fn no_group_and_unknown_index_are_noops() {
    let store = TestStore::new();
    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    assert_eq!(gw.select().unwrap(), None);
    assert_eq!(gw.failover().unwrap(), None);
    assert!(!gw.mark_failure(0).unwrap());
    assert!(matches!(
        gw.add_node(SubNode::new("jp-01", None)),
        Err(RuntimeError::Gateway(_))
    ));
    gw.set_subscription(Some(group())).unwrap();
    assert!(!gw.mark_failure(99).unwrap());
    gw.add_node(SubNode::new("hk-01", Some(30))).unwrap();
    drop(gw);
    let gw = PersistentGateway::open(store).unwrap();
    assert_eq!(gw.subscription().unwrap().nodes().len(), 4);
    assert_eq!(gw.subscription().unwrap().nodes()[3].name(), "hk-01");
}

#[test]
fn failed_write_poisons_and_reopen_restores_old_state() {
    let store = TestStore::new();
    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    gw.set_user_rules(vec![rule("a.com", RuleAction::Direct)])
        .unwrap();
    store.fail.borrow_mut().insert("backup".to_string());
    assert!(matches!(
        gw.set_user_rules(vec![rule("a.com", RuleAction::Reject)]),
        Err(RuntimeError::Storage(_))
    ));
    assert!(gw.needs_reopen());
    // Memory still holds the old, durable state; deciding from
    // it is refused because disk may hold the newer record.
    assert_eq!(gw.user_rules()[0].action(), RuleAction::Direct);
    assert!(matches!(
        gw.decide("a.com"),
        Err(RuntimeError::GatewayPoisoned)
    ));
    assert!(matches!(
        gw.set_config(GatewayConfig::default()),
        Err(RuntimeError::GatewayPoisoned)
    ));
    drop(gw);

    let gw = PersistentGateway::open(store).unwrap();
    assert_eq!(gw.user_rules()[0].action(), RuleAction::Direct);
    assert_eq!(gw.decide("a.com").unwrap().action(), RuleAction::Direct);
}

#[test]
fn landed_then_failed_write_is_arbitrated_on_reopen() {
    let store = TestStore::new();
    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    gw.set_user_rules(vec![rule("a.com", RuleAction::Direct)])
        .unwrap();
    // Backup lands, then errors: primary stays at the old
    // generation, backup holds the newer record.
    store
        .land_then_fail
        .borrow_mut()
        .insert("backup".to_string());
    assert!(gw
        .set_user_rules(vec![rule("a.com", RuleAction::Reject)])
        .is_err());
    assert!(gw.needs_reopen());
    drop(gw);
    store.land_then_fail.borrow_mut().clear();

    let gw = PersistentGateway::open(store.clone()).unwrap();
    assert!(gw.recovered_from_backup());
    assert_eq!(
        gw.decide("a.com").unwrap().action(),
        RuleAction::Reject,
        "the landed newer record wins arbitration"
    );
    assert_eq!(store.slot("primary"), store.slot("backup"), "repaired");
}

#[test]
fn corrupt_primary_recovers_from_backup_and_repairs() {
    let store = TestStore::new();
    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    gw.set_user_rules(vec![rule("a.com", RuleAction::Reject)])
        .unwrap();
    drop(gw);
    let good = store.slot("backup").unwrap();
    let mut corrupt = good.clone();
    corrupt[20] ^= 0xff;
    store.put_raw("primary", corrupt);

    let gw = PersistentGateway::open(store.clone()).unwrap();
    assert!(gw.recovered_from_backup());
    assert_eq!(store.slot("primary").unwrap(), good);
    assert_eq!(gw.decide("a.com").unwrap().action(), RuleAction::Reject);
}

#[test]
fn corrupt_or_diverged_slots_fail_closed_without_overwriting() {
    // Single corrupt slot, no partner: never fresh-start over it.
    let store = TestStore::new();
    store.put_raw("primary", b"WCG1garbage".to_vec());
    assert!(matches!(
        PersistentGateway::open(store.clone()),
        Err(RuntimeError::CorruptGateway(_))
    ));
    assert_eq!(store.slot("primary").unwrap(), b"WCG1garbage");
    assert_eq!(store.slot("backup"), None);

    // Both corrupt.
    store.put_raw("backup", b"junk".to_vec());
    assert!(matches!(
        PersistentGateway::open(store.clone()),
        Err(RuntimeError::CorruptGatewaySlots { .. })
    ));
    assert_eq!(store.slot("primary").unwrap(), b"WCG1garbage");
    assert_eq!(store.slot("backup").unwrap(), b"junk");

    // Equal generation, different bytes: diverged writers.
    let store = TestStore::new();
    let a = raw_record(7, [1, 1, 1], &[("a.com", 2, 1)], None);
    let b = raw_record(7, [0, 1, 1], &[("a.com", 2, 1)], None);
    store.put_raw("primary", a.clone());
    store.put_raw("backup", b.clone());
    assert!(matches!(
        PersistentGateway::open(store.clone()),
        Err(RuntimeError::CorruptGatewaySlots { .. })
    ));
    assert_eq!(store.slot("primary").unwrap(), a);
    assert_eq!(store.slot("backup").unwrap(), b);
}

#[test]
fn crafted_records_are_strictly_rejected() {
    let cases: Vec<Vec<u8>> = vec![
        raw_record(0, [1, 1, 1], &[], None), // generation zero
        raw_record(1, [2, 1, 1], &[], None), // boolean byte 2
        raw_record(1, [1, 1, 1], &[("a.com", 3, 1)], None), // action invalid
        raw_record(1, [1, 1, 1], &[("a.com", 2, 0)], None), // builtin source
        raw_record(1, [1, 1, 1], &[(".a.com", 2, 1)], None), // non-canonical suffix
        raw_record(1, [1, 1, 1], &[("a.com", 2, 1), ("a.com", 0, 1)], None), // duplicate
        raw_record(1, [1, 1, 1], &[("bad host.com", 2, 1)], None), // invalid suffix
        raw_record(
            1,
            [1, 1, 1],
            &[],
            Some((" subs", 2, 500, vec![("n", None, 0, 3)], 0, None)),
        ), // untrimmed group name
        raw_record(
            1,
            [1, 1, 1],
            &[],
            Some(("subs", 9, 500, vec![("n", None, 0, 3)], 0, None)),
        ), // strategy invalid
        raw_record(
            1,
            [1, 1, 1],
            &[],
            Some(("subs", 2, 0, vec![("n", None, 0, 3)], 0, None)),
        ), // zero max latency
        raw_record(1, [1, 1, 1], &[], Some(("subs", 2, 500, vec![], 0, None))), // no nodes
        raw_record(
            1,
            [1, 1, 1],
            &[],
            Some(("subs", 2, 500, vec![("n", None, 0, 0)], 0, None)),
        ), // threshold zero
        raw_record(
            1,
            [1, 1, 1],
            &[],
            Some(("subs", 2, 500, vec![("n", None, 0, 3)], 1, None)),
        ), // cursor out of range
        raw_record(
            1,
            [1, 1, 1],
            &[],
            Some(("subs", 2, 500, vec![("n", None, 0, 3)], 0, Some(1))),
        ), // last out of range
    ];
    for (i, bytes) in cases.into_iter().enumerate() {
        let store = TestStore::new();
        store.put_raw("primary", bytes.clone());
        assert!(
            matches!(
                PersistentGateway::open(store.clone()),
                Err(RuntimeError::CorruptGateway(_))
            ),
            "case {i} must be rejected"
        );
        assert_eq!(store.slot("primary").unwrap(), bytes, "case {i} untouched");
    }

    // Trailing bytes and a flipped checksum on a valid record.
    let mut trailing = raw_record(1, [1, 1, 1], &[], Some(valid_group()));
    trailing.push(0);
    let mut bad_checksum = raw_record(1, [1, 1, 1], &[], Some(valid_group()));
    let last = bad_checksum.len() - 1;
    bad_checksum[last] ^= 0xff;
    for bytes in [trailing, bad_checksum] {
        let store = TestStore::new();
        store.put_raw("primary", bytes);
        assert!(matches!(
            PersistentGateway::open(store),
            Err(RuntimeError::CorruptGateway(_))
        ));
    }
}

#[test]
fn crafted_valid_record_opens_and_reencodes_identically() {
    let bytes = raw_record(9, [0, 1, 0], &[("a.com", 2, 1)], Some(valid_group()));
    let store = TestStore::new();
    store.put_raw("primary", bytes.clone());
    store.put_raw("backup", bytes.clone());
    let gw = PersistentGateway::open(store.clone()).unwrap();
    assert_eq!(gw.generation(), 9);
    assert!(!gw.config().cn_direct_enabled);
    assert_eq!(gw.decide("a.com").unwrap().action(), RuleAction::Reject);
    assert_eq!(gw.subscription().unwrap().rr_cursor(), 1);
    assert_eq!(store.slot("primary").unwrap(), bytes, "no repair rewrite");
}

#[test]
fn generation_exhaustion_refuses_mutation() {
    let bytes = raw_record(u64::MAX, [1, 1, 1], &[], None);
    let store = TestStore::new();
    store.put_raw("primary", bytes.clone());
    store.put_raw("backup", bytes.clone());
    let mut gw = PersistentGateway::open(store.clone()).unwrap();
    assert!(matches!(
        gw.set_user_rules(vec![rule("a.com", RuleAction::Reject)]),
        Err(RuntimeError::GatewayGenerationExhausted)
    ));
    assert!(gw.needs_reopen());
    assert!(gw.user_rules().is_empty(), "memory unchanged");
    assert_eq!(store.slot("primary").unwrap(), bytes);
    assert_eq!(store.slot("backup").unwrap(), bytes);
}
