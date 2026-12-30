use std::hint::black_box;

use wc_audit::AuditLog;
use wc_channel::{DedupKey, DedupLedger, DedupVerdict};
use wc_gateway::{decide, GatewayConfig, Rule, RuleAction, RuleSource};
use wc_protocol::{crc32, Frame, MessageType};
use wc_storage::{MemoryStore, Store};
use wc_task_core::{transition, Kind, State};

use crate::harness::Bench;

fn bench_crc32_1kib(iters: u64) -> u64 {
    let data = vec![0xA5u8; 1024];
    let mut acc = 0u64;
    for _ in 0..iters {
        acc = acc.wrapping_add(u64::from(crc32(black_box(&data))));
    }
    acc
}

fn bench_frame_encode_256b(iters: u64) -> u64 {
    let frame = Frame::new(MessageType::Task, vec![0x5Au8; 256]).expect("valid frame");
    let mut acc = 0u64;
    for _ in 0..iters {
        let bytes = black_box(&frame).encode();
        acc = acc.wrapping_add(bytes.len() as u64 ^ u64::from(bytes[8]));
    }
    acc
}

fn bench_frame_decode_256b(iters: u64) -> u64 {
    let bytes = Frame::new(MessageType::Task, vec![0x5Au8; 256])
        .expect("valid frame")
        .encode();
    let mut acc = 0u64;
    for _ in 0..iters {
        let (frame, consumed) = Frame::decode(black_box(&bytes)).expect("valid bytes");
        acc = acc.wrapping_add(consumed as u64 ^ frame.payload_len() as u64);
    }
    acc
}

fn bench_audit_append(iters: u64) -> u64 {
    // One growing log: per-op cost includes hash-chain computation and
    // the Vec push, which is how append is used in production.
    let mut log = AuditLog::new();
    for i in 0..iters {
        log.append(i, "seat-a", "report_progress", "bench detail payload");
    }
    black_box(log.len() as u64) ^ log.head_hash()
}

fn bench_audit_verify_1000(iters: u64) -> u64 {
    // One op = verify a whole 1000-entry chain (the restart/audit path).
    let mut log = AuditLog::new();
    for i in 0..1000u64 {
        log.append(i, "seat-a", "report_progress", "bench detail payload");
    }
    let mut acc = 0u64;
    for _ in 0..iters {
        black_box(&log).verify().expect("chain built by append");
        acc = acc.wrapping_add(log.head_hash());
    }
    acc
}

fn bench_task_transition(iters: u64) -> u64 {
    // Cycle legal rows across kinds so the match cannot collapse to one
    // arm: creation, claim, progress, release (kind-split), verdict.
    let rows: [(Kind, Option<State>, &str); 6] = [
        (Kind::Work, None, "start_task"),
        (Kind::Work, Some(State::Queued), "claim_task"),
        (Kind::Work, Some(State::Claimed), "report_progress"),
        (Kind::Pack, Some(State::Claimed), "release_task"),
        (
            Kind::Review,
            Some(State::Claimed),
            "submit_result verdict=approve",
        ),
        (Kind::Work, Some(State::Claimed), "heartbeat"),
    ];
    let mut acc = 0u64;
    for i in 0..iters {
        let (kind, from, action) = rows[(i % rows.len() as u64) as usize];
        let next =
            transition(black_box(kind), black_box(from), black_box(action)).expect("row is legal");
        acc = acc.wrapping_add(next.as_str().len() as u64);
    }
    acc
}

fn bench_storage_memory_put_get(iters: u64) -> u64 {
    // One op = put + get of a 256-byte value, rotating over 1024 keys so
    // the map is realistically sized instead of a single hot slot.
    let store = MemoryStore::new();
    let keys: Vec<String> = (0..1024).map(|i| format!("key-{i}")).collect();
    let value = vec![0x3Cu8; 256];
    let mut acc = 0u64;
    for i in 0..iters {
        let key = &keys[(i % keys.len() as u64) as usize];
        store
            .put("bench", key, value.clone())
            .expect("valid namespace/key");
        let got = store.get("bench", key).expect("valid namespace/key");
        acc = acc.wrapping_add(got.map_or(0, |v| v.len() as u64));
    }
    acc
}

fn bench_channel_dedup_fresh(iters: u64) -> u64 {
    // Keys are pre-generated (formatting is not what is measured); the
    // clone per offer mirrors a caller handing the key to the ledger.
    // The ledger is reset every 8192 offers so it does not grow without
    // bound across a long run.
    let keys: Vec<DedupKey> = (0..8192)
        .map(|i| DedupKey::new("chan-1", format!("msg-{i}"), "seat-a").expect("valid ids"))
        .collect();
    let mut ledger = DedupLedger::new();
    let mut acc = 0u64;
    for i in 0..iters {
        if i > 0 && i % 8192 == 0 {
            ledger = DedupLedger::new();
        }
        let key = keys[(i % keys.len() as u64) as usize].clone();
        if ledger.offer(key) == DedupVerdict::Fresh {
            acc = acc.wrapping_add(1);
        }
    }
    acc.wrapping_add((ledger.len() as u64) << 32)
}

fn bench_channel_dedup_duplicate(iters: u64) -> u64 {
    // The hot redelivery path: every offer is already in the ledger.
    let key = DedupKey::new("chan-1", "msg-1", "seat-a").expect("valid ids");
    let mut ledger = DedupLedger::new();
    assert_eq!(ledger.offer(key.clone()), DedupVerdict::Fresh);
    let mut acc = 0u64;
    for _ in 0..iters {
        if ledger.offer(black_box(&key).clone()) == DedupVerdict::Duplicate {
            acc = acc.wrapping_add(1);
        }
    }
    acc
}

fn bench_gateway_decide(iters: u64) -> u64 {
    // 100 user rules, host matching the last one (worst-case scan), plus
    // builtin-table hosts mixed in so both paths stay represented.
    let rules: Vec<Rule> = (0..100)
        .map(|i| {
            Rule::new(
                &format!("host{i}.example.com"),
                RuleAction::Node,
                RuleSource::User,
            )
        })
        .collect();
    let config = GatewayConfig::default();
    let hosts = [
        "www.host99.example.com",
        "docs.google.com",
        "www.baidu.com",
        "ads.doubleclick.net",
    ];
    let mut acc = 0u64;
    for i in 0..iters {
        let host = hosts[(i % hosts.len() as u64) as usize];
        let decision = decide(black_box(host), black_box(&config), black_box(&rules));
        acc = acc.wrapping_add(decision.matched_rule().map_or(0, |r| r.len() as u64));
    }
    acc
}

/// Every benchmark, in report order.
pub fn all_benches() -> Vec<Bench> {
    vec![
        Bench {
            name: "protocol_crc32_1kib",
            iters: 50_000,
            run: bench_crc32_1kib,
        },
        Bench {
            name: "protocol_frame_encode_256b",
            iters: 100_000,
            run: bench_frame_encode_256b,
        },
        Bench {
            name: "protocol_frame_decode_256b",
            iters: 100_000,
            run: bench_frame_decode_256b,
        },
        Bench {
            name: "audit_append",
            iters: 50_000,
            run: bench_audit_append,
        },
        Bench {
            name: "audit_verify_1000_entries",
            iters: 1_000,
            run: bench_audit_verify_1000,
        },
        Bench {
            name: "task_transition",
            iters: 1_000_000,
            run: bench_task_transition,
        },
        Bench {
            name: "storage_memory_put_get_256b",
            iters: 100_000,
            run: bench_storage_memory_put_get,
        },
        Bench {
            name: "channel_dedup_offer_fresh",
            iters: 100_000,
            run: bench_channel_dedup_fresh,
        },
        Bench {
            name: "channel_dedup_offer_duplicate",
            iters: 200_000,
            run: bench_channel_dedup_duplicate,
        },
        Bench {
            name: "gateway_decide_100_user_rules",
            iters: 50_000,
            run: bench_gateway_decide,
        },
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::harness::{run_bench, scaled_iters};

    #[test]
    fn scaled_iters_quick_divides_by_ten_with_floor() {
        assert_eq!(scaled_iters(200_000, false), 200_000);
        assert_eq!(scaled_iters(200_000, true), 20_000);
        assert_eq!(scaled_iters(5, true), 1);
        assert_eq!(scaled_iters(0, false), 1);
    }

    #[test]
    fn every_bench_runs_and_produces_a_checksum() {
        // Smoke: tiny iteration counts must complete without panicking
        // and fold real output into the checksum. This is what CI runs;
        // the timed numbers come from the binary, not from tests.
        for bench in all_benches() {
            let checksum = (bench.run)(16);
            assert_ne!(checksum, 0, "{} produced a zero checksum", bench.name);
        }
    }

    #[test]
    fn bench_names_are_unique() {
        let benches = all_benches();
        let mut names: Vec<&str> = benches.iter().map(|b| b.name).collect();
        names.sort_unstable();
        names.dedup();
        assert_eq!(names.len(), benches.len());
    }

    #[test]
    fn run_bench_reports_the_requested_iters() {
        let bench = Bench {
            name: "test_noop",
            iters: 100,
            run: |n| n,
        };
        let result = run_bench(&bench, 100);
        assert_eq!(result.iters, 100);
        assert_eq!(result.checksum, 100);
        assert!(result.ns_per_op() >= 0.0);
    }
}
