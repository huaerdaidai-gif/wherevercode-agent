use wc_audit::AuditLog;
use wc_channel::MentionSignal;
use wc_gateway::subscription::{SelectorStrategy, SubNode, SubscriptionGroup};
use wc_gateway::{Rule, RuleAction, RuleSource};
use wc_protocol::{Frame, MessageType};
use wc_runtime::{encode_mention, encode_mention_frame, PersistentGateway, PersistentHand};
use wc_storage::{encode_envelope, MemoryStore, Store};
use wc_task_server::{StartTask, TaskService};

use crate::types::Target;

/// Built-in seed corpus for a target: valid encodings produced by
/// the real encoders, plus hand-shaped corrupt variants (bad
/// magic, truncation, trailing bytes, absurd lengths) so the
/// first mutations start near interesting parser states instead
/// of from noise.
pub fn seeds(target: Target) -> Vec<Vec<u8>> {
    match target {
        Target::ProtocolFrame => {
            let mut out = vec![Vec::new(), b"W".to_vec(), b"WC".to_vec(), vec![0u8; 16]];
            for kind in MessageType::all() {
                for payload in [&b""[..], b"hello", &[0u8, 0xff, b'W', b'C'][..]] {
                    let frame = Frame::new(kind, payload.to_vec()).expect("small payload");
                    out.push(frame.encode());
                }
            }
            let good = Frame::new(MessageType::Task, b"dispatch".to_vec())
                .expect("small payload")
                .encode();
            out.push(good[..good.len() - 1].to_vec());
            let mut trailing = good.clone();
            trailing.extend_from_slice(b"junk");
            out.push(trailing);
            let mut huge = good.clone();
            huge[4..8].copy_from_slice(&u32::MAX.to_be_bytes());
            out.push(huge);
            out
        }
        Target::AuditLog => {
            let mut log = AuditLog::new();
            let empty = log.to_bytes();
            log.append(1_700_000_000_000, "muse", "claim", "task-1");
            log.append(1_700_000_001_000, "chatgpt", "verdict", "approve");
            let full = log.to_bytes();
            let mut bad_magic = full.clone();
            bad_magic[0] = b'X';
            let mut huge_count = full.clone();
            huge_count[4..12].copy_from_slice(&u64::MAX.to_le_bytes());
            vec![
                Vec::new(),
                b"WCA1".to_vec(),
                empty,
                full.clone(),
                full[..full.len() - 3].to_vec(),
                bad_magic,
                huge_count,
            ]
        }
        Target::StorageEnvelope => {
            let mut future = encode_envelope(b"hello");
            future[3] = b'9';
            let mut corrupt = encode_envelope(b"payload");
            let last = corrupt.len() - 1;
            corrupt[last] ^= 0xff;
            vec![
                Vec::new(),
                b"WCS".to_vec(),
                b"WCS1".to_vec(),
                b"plain legacy value".to_vec(),
                encode_envelope(b""),
                encode_envelope(b"hello"),
                encode_envelope(&[0u8, 0xff, b'W', b'C', b'S', b'1']),
                future,
                corrupt,
            ]
        }
        Target::Mention => {
            let signal = MentionSignal::new(
                "chan-1",
                "msg-1",
                "muse",
                vec!["chatgpt".to_owned(), "doubao".to_owned()],
                1_700_000_000_000,
            )
            .expect("valid mention");
            let good = encode_mention(&signal);
            let mut bad_magic = good.clone();
            bad_magic[3] = b'9';
            vec![
                Vec::new(),
                b"WCM1".to_vec(),
                good.clone(),
                good[..good.len() - 2].to_vec(),
                bad_magic,
            ]
        }
        Target::FrameStream => {
            let a = Frame::new(MessageType::Hello, b"hi".to_vec())
                .expect("small payload")
                .encode();
            let b = Frame::new(MessageType::Result, b"done".to_vec())
                .expect("small payload")
                .encode();
            let mut clean = a.clone();
            clean.extend_from_slice(&b);
            let mut garbage_between = a.clone();
            garbage_between.extend_from_slice(b"\x00\xffgarbageWC\x09");
            garbage_between.extend_from_slice(&b);
            let mut truncated_tail = clean.clone();
            truncated_tail.extend_from_slice(&a[..5]);
            vec![
                Vec::new(),
                b"no frames here".to_vec(),
                a,
                clean,
                garbage_between,
                truncated_tail,
            ]
        }
        Target::TaskSnapshot => {
            let empty = TaskService::new().to_snapshot_bytes(0);
            let mut svc = TaskService::new();
            svc.register_agent("dev1").expect("agent");
            svc.register_agent("rev1").expect("agent");
            let id = svc
                .start_task(
                    StartTask::new("dev1", "fuzz ledger", "proj1")
                        .expect("request")
                        .reviewer("rev1")
                        .expect("reviewer")
                        .channel("ch1")
                        .expect("channel")
                        .idempotency_key("key1")
                        .expect("key"),
                    100,
                )
                .expect("dispatch");
            svc.claim_task(&id, "dev1", Some("att-1"), 200)
                .expect("claim");
            let full = svc.to_snapshot_bytes(3);
            let mut bad_magic = full.clone();
            bad_magic[0] = b'X';
            let mut future = full.clone();
            future[3] = b'9';
            let mut huge_count = full.clone();
            huge_count[21..29].copy_from_slice(&u64::MAX.to_le_bytes());
            let mut bad_checksum = full.clone();
            let last = bad_checksum.len() - 1;
            bad_checksum[last] ^= 0xff;
            vec![
                Vec::new(),
                b"WCT1".to_vec(),
                empty,
                full.clone(),
                full[..full.len() - 3].to_vec(),
                bad_magic,
                future,
                huge_count,
                bad_checksum,
            ]
        }
        Target::SignalFrame => {
            let signal = MentionSignal::new(
                "chan-1",
                "msg-1",
                "muse",
                vec!["chatgpt".to_owned(), "doubao".to_owned()],
                1_700_000_000_000,
            )
            .expect("valid mention");
            let good = encode_mention_frame(&signal, 7)
                .expect("valid signal frame")
                .encode();
            // Right payload, wrong message type: must stay rejected.
            let wrong_type = Frame::new(MessageType::Task, good[8..good.len() - 4].to_vec())
                .expect("small payload")
                .encode();
            let mut zero_payload = 0u64.to_le_bytes().to_vec();
            zero_payload.extend_from_slice(&encode_mention(&signal));
            let zero_seq = Frame::new(MessageType::Signal, zero_payload)
                .expect("small payload")
                .encode();
            vec![
                Vec::new(),
                good.clone(),
                good[..good.len() - 2].to_vec(),
                wrong_type,
                zero_seq,
            ]
        }
        Target::HandRecord => {
            // Valid records from the real writer: a stopped hand
            // (one audit entry) and a running hand after reset.
            let store = MemoryStore::new();
            let mut hand = PersistentHand::open(store).expect("fresh hand");
            hand.emergency_stop(1_700_000_000_000, "funk")
                .expect("stop persists");
            let stopped = hand
                .into_store()
                .get("runtime-hand", "primary")
                .expect("read slot")
                .expect("record written");
            let store = MemoryStore::new();
            store
                .put("runtime-hand", "primary", stopped.clone())
                .expect("seed slot");
            store
                .put("runtime-hand", "backup", stopped.clone())
                .expect("seed slot");
            let mut hand = PersistentHand::open(store).expect("reopen stopped");
            hand.reset_stop(1_700_000_001_000, "funk")
                .expect("reset persists");
            let running = hand
                .into_store()
                .get("runtime-hand", "primary")
                .expect("read slot")
                .expect("record written");
            let mut bad_magic = stopped.clone();
            bad_magic[3] = b'9';
            let mut bad_checksum = stopped.clone();
            let last = bad_checksum.len() - 1;
            bad_checksum[last] ^= 0xff;
            let mut bad_stopped = stopped.clone();
            bad_stopped[12] = 2;
            vec![
                Vec::new(),
                b"WCH1".to_vec(),
                stopped.clone(),
                running,
                stopped[..stopped.len() - 3].to_vec(),
                bad_magic,
                bad_checksum,
                bad_stopped,
            ]
        }
        Target::GatewayRecord => {
            // Valid record from the real writer: a user Reject
            // rule plus a subscription group whose first node is
            // circuit-broken and whose cursor has advanced.
            let store = MemoryStore::new();
            let mut gateway = PersistentGateway::open(store).expect("fresh gateway");
            gateway
                .set_user_rules(vec![Rule::new(
                    "google.com",
                    RuleAction::Reject,
                    RuleSource::User,
                )])
                .expect("rules persist");
            gateway
                .set_subscription(Some(SubscriptionGroup::new(
                    "subs",
                    vec![
                        SubNode::new("jp-01", Some(80)),
                        SubNode::new("us-01", Some(150)),
                    ],
                    SelectorStrategy::RoundRobin,
                    500,
                )))
                .expect("group persists");
            gateway.select().expect("select persists");
            for _ in 0..3 {
                gateway.mark_failure(0).expect("failure persists");
            }
            let good = gateway
                .into_store()
                .get("runtime-gateway", "primary")
                .expect("read slot")
                .expect("record written");
            let mut bad_magic = good.clone();
            bad_magic[3] = b'9';
            let mut bad_checksum = good.clone();
            let last = bad_checksum.len() - 1;
            bad_checksum[last] ^= 0xff;
            vec![
                Vec::new(),
                b"WCG1".to_vec(),
                good.clone(),
                good[..good.len() - 3].to_vec(),
                bad_magic,
                bad_checksum,
            ]
        }
    }
}

