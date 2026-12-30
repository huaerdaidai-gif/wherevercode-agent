//! Chain 5: `wc-gateway` pure decisions -> `wc-runtime`
//! `PersistentGateway` over a real `wc-storage` `FileStore` ->
//! restart, where user rules, node health and the round-robin
//! cursor continue instead of resetting. Illegal input is a
//! typed error and leaves the persisted state intact.
//! On-device verification remains NOT_RUN.

use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use wc_gateway::subscription::{SelectorStrategy, SubNode, SubscriptionGroup};
use wc_gateway::{decide, GatewayConfig, Rule, RuleAction, RuleSource};
use wc_runtime::{PersistentGateway, RuntimeError};
use wc_storage::FileStore;

struct TempDir(PathBuf);

impl TempDir {
    fn new(tag: &str) -> Self {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .expect("clock after epoch")
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "wc-integration-{tag}-{}-{nanos}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        TempDir(dir)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

#[test]
fn gateway_decisions_persist_across_file_store_restart() {
    let dir = TempDir::new("gateway");
    let rules = vec![Rule::new(
        "google.com",
        RuleAction::Reject,
        RuleSource::User,
    )];
    // Pure layer first: the same inputs decide the same way.
    assert_eq!(
        decide("mail.google.com", &GatewayConfig::default(), &rules).action(),
        RuleAction::Reject
    );

    {
        let store = FileStore::new(&dir.0).expect("open store");
        let mut gw = PersistentGateway::open(store).expect("fresh gateway");
        gw.set_user_rules(rules).expect("rules persist");
        gw.set_subscription(Some(SubscriptionGroup::new(
            "subs",
            vec![
                SubNode::new("jp-01", Some(80)),
                SubNode::new("us-01", Some(150)),
            ],
            SelectorStrategy::RoundRobin,
            500,
        )))
        .expect("group persists");
        assert_eq!(gw.select().expect("select"), Some(0));
        for _ in 0..3 {
            gw.mark_failure(1).expect("failure persists");
        }
    }

    // Restart from disk: rule, circuit breaker and cursor hold.
    let store = FileStore::new(&dir.0).expect("reopen store");
    let mut gw = PersistentGateway::open(store).expect("reopen gateway");
    assert_eq!(
        gw.decide("mail.google.com").expect("decide").action(),
        RuleAction::Reject
    );
    assert!(!gw.subscription().expect("group").health()[1].is_healthy());
    // Cursor pointed at node 1, but it is circuit-broken.
    assert_eq!(gw.select().expect("select after restart"), Some(0));

    // Illegal replacement is refused and the old state stands.
    let duplicate = vec![
        Rule::new("a.com", RuleAction::Direct, RuleSource::User),
        Rule::new(".a.com", RuleAction::Reject, RuleSource::User),
    ];
    assert!(matches!(
        gw.set_user_rules(duplicate),
        Err(RuntimeError::Gateway(_))
    ));
    assert_eq!(
        gw.decide("mail.google.com").expect("decide").action(),
        RuleAction::Reject
    );
}
