//! `WCT1` whole-ledger snapshot tests: golden bytes for the empty
//! ledger, a rich round-trip (dispatch + action idempotency, pack
//! delivery, rework reservation, events), lease/fencing survival
//! across a restart, and strict rejection of corrupt or
//! invariant-violating bytes.

use wc_task_core::{Kind, State};
use wc_task_server::{
    AttachPage, Evidence, Fence, SnapshotError, StartTask, TaskService, Verdict, LEASE_SECONDS,
};

fn svc() -> TaskService {
    let mut s = TaskService::new();
    s.register_agent("dev1").unwrap();
    s.register_agent("rev1").unwrap();
    s.register_agent("dev2").unwrap();
    s
}

fn start_req() -> StartTask {
    StartTask::new("dev1", "完整交付流程", "proj1")
        .unwrap()
        .reviewer("rev1")
        .unwrap()
        .channel("ch1")
        .unwrap()
        .idempotency_key("key1")
        .unwrap()
}

fn subtask(s: &TaskService, kind: Kind) -> String {
    s.list_all()
        .into_iter()
        .rfind(|t| t.kind() == kind)
        .unwrap()
        .task_id()
        .to_string()
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

#[test]
fn empty_ledger_golden_bytes() {
    // Computed independently from the documented WCT1 layout:
    // magic, generation 0, next_seq 1, has_pack_agent 0, five
    // zero section counts, FNV-1a checksum.
    let bytes = TaskService::new().to_snapshot_bytes(0);
    assert_eq!(bytes.len(), 69);
    assert_eq!(
        hex(&bytes),
        "574354310000000000000000010000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000004316c6568ea5d4fd"
    );
    let (restored, generation) = TaskService::from_snapshot_bytes(&bytes).unwrap();
    assert_eq!(generation, 0);
    assert!(restored.list_all().is_empty());
    assert_eq!(restored.to_snapshot_bytes(0), bytes);
}

#[test]
fn rich_ledger_round_trip_and_continues() {
    let mut s = svc();
    s.set_has_pack_agent(true);
    let id = s.start_task(start_req(), 100).unwrap();
    // Dispatch replay: same scope + same content, same task.
    assert_eq!(s.start_task(start_req(), 110).unwrap(), id);
    s.claim_task(&id, "dev1", Some("att-1"), 200).unwrap();
    s.report_progress(&id, "dev1", "开发中", 300).unwrap();
    let ev = Evidence::new()
        .summary("登录页完成")
        .unwrap()
        .branch("feat/login")
        .unwrap()
        .commit_sha("deadbeef")
        .unwrap();
    s.submit_work(&id, "dev1", ev, Fence::new().attempt_id("att-1"), 400)
        .unwrap();
    let pack_id = subtask(&s, Kind::Pack);
    s.claim_task(&pack_id, "dev1", None, 500).unwrap();
    s.attach_delivery_page(
        &pack_id,
        "dev1",
        AttachPage::new(1, 2, "第一页").unwrap(),
        600,
    )
    .unwrap();

    let bytes = s.to_snapshot_bytes(7);
    let (mut restored, generation) = TaskService::from_snapshot_bytes(&bytes).unwrap();
    assert_eq!(generation, 7);
    // Canonical encoding: accepted bytes re-encode byte-for-byte.
    assert_eq!(restored.to_snapshot_bytes(7), bytes);
    assert!(restored.has_pack_agent());
    assert_eq!(restored.get(&id).unwrap().state(), State::Reviewing);
    assert_eq!(restored.get(&pack_id).unwrap().delivery_pages(), 1);
    assert_eq!(
        restored.event_kinds(&id),
        vec!["created", "claimed", "progress", "submitted"]
    );
    // Dispatch idempotency survived: replay dedupes, a different
    // payload under the same key still conflicts.
    assert_eq!(restored.start_task(start_req(), 650).unwrap(), id);
    let conflict = StartTask::new("dev1", "另一个目标", "proj1")
        .unwrap()
        .reviewer("rev1")
        .unwrap()
        .channel("ch1")
        .unwrap()
        .idempotency_key("key1")
        .unwrap();
    assert_eq!(
        restored.start_task(conflict, 660).unwrap_err().code(),
        "idempotency_conflict"
    );

    // The restored ledger continues the flow: finish the pack,
    // review asks for rework, reservation and round survive a
    // second snapshot, then approve.
    restored
        .attach_delivery_page(
            &pack_id,
            "dev1",
            AttachPage::new(2, 2, "第二页").unwrap(),
            700,
        )
        .unwrap();
    let review_id = subtask(&restored, Kind::Review);
    restored.claim_task(&review_id, "rev1", None, 800).unwrap();
    restored
        .submit_verdict(
            &review_id,
            "rev1",
            Verdict::ChangesRequested,
            Some("补错误态"),
            Fence::new(),
            900,
        )
        .unwrap();
    let parent = restored.get(&id).unwrap();
    assert_eq!(parent.state(), State::Queued);
    assert_eq!(parent.round(), 2);
    assert_eq!(parent.reserved_for_id(), Some("dev1"));

    let bytes = restored.to_snapshot_bytes(8);
    let (mut restored, _) = TaskService::from_snapshot_bytes(&bytes).unwrap();
    assert_eq!(restored.to_snapshot_bytes(8), bytes);
    restored
        .claim_task(&id, "dev1", Some("att-2"), 1000)
        .unwrap();
    let ev = Evidence::new()
        .summary("v2")
        .unwrap()
        .pr_url("https://example.com/pr/2")
        .unwrap();
    restored
        .submit_work(&id, "dev1", ev, Fence::new().attempt_id("att-2"), 1100)
        .unwrap();
    let review2 = subtask(&restored, Kind::Review);
    assert_ne!(review2, review_id);
    restored.claim_task(&review2, "rev1", None, 1200).unwrap();
    restored
        .submit_verdict(&review2, "rev1", Verdict::Approve, None, Fence::new(), 1300)
        .unwrap();
    assert_eq!(restored.get(&id).unwrap().state(), State::Approved);
}

#[test]
fn lease_fencing_and_claim_replay_survive_restart() {
    let mut s = svc();
    let id = s.start_task(start_req(), 100).unwrap();
    s.claim_task(&id, "dev1", Some("att-1"), 200).unwrap();
    let version = s.get(&id).unwrap().version();

    let bytes = s.to_snapshot_bytes(3);
    let (mut restored, _) = TaskService::from_snapshot_bytes(&bytes).unwrap();
    // Action idempotency survived: same attempt replays without a
    // version bump or lease renewal.
    restored
        .claim_task(&id, "dev1", Some("att-1"), 300)
        .unwrap();
    assert_eq!(restored.get(&id).unwrap().version(), version);
    assert_eq!(
        restored.get(&id).unwrap().lease_until(),
        200 + LEASE_SECONDS
    );
    // Holder heartbeat still works; a foreign claim stays invisible.
    assert_eq!(
        restored.heartbeat(&id, "dev1", 400).unwrap(),
        400 + LEASE_SECONDS
    );
    assert_eq!(
        restored
            .claim_task(&id, "dev2", None, 500)
            .unwrap_err()
            .code(),
        "task_not_found"
    );
    // Lease sweep after expiry returns the task to the queue.
    restored.expire_leases(400 + LEASE_SECONDS + 1);
    assert_eq!(restored.get(&id).unwrap().state(), State::Queued);
    assert_eq!(restored.get(&id).unwrap().claimed_by_id(), None);
}

#[test]
fn reopen_epoch_survives_restart() {
    let mut s = svc();
    let id = s.start_task(start_req(), 100).unwrap();
    s.claim_task(&id, "dev1", Some("att-1"), 200).unwrap();
    s.withdraw_task(&id, Some("先停"), 300).unwrap();
    s.reopen_task(&id, 400).unwrap();
    assert_eq!(s.get(&id).unwrap().epoch(), 2);

    let bytes = s.to_snapshot_bytes(1);
    let (mut restored, _) = TaskService::from_snapshot_bytes(&bytes).unwrap();
    assert_eq!(restored.get(&id).unwrap().epoch(), 2);
    assert_eq!(restored.get(&id).unwrap().state(), State::Queued);
    // The pre-reopen attempt id is a fresh key in the new epoch.
    restored
        .claim_task(&id, "dev1", Some("att-1"), 500)
        .unwrap();
    assert_eq!(restored.get(&id).unwrap().state(), State::Claimed);
}

/// Recompute the trailing checksum after a deliberate mutation,
/// so the decoder reaches the invariant checks instead of
/// stopping at the checksum.
fn fix_checksum(bytes: &mut [u8]) {
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for byte in &bytes[..bytes.len() - 8] {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    let tail = bytes.len() - 8;
    bytes[tail..].copy_from_slice(&hash.to_le_bytes());
}

fn find_nth(bytes: &[u8], needle: &[u8], n: usize) -> usize {
    bytes
        .windows(needle.len())
        .enumerate()
        .filter(|(_, w)| *w == needle)
        .nth(n)
        .map(|(i, _)| i)
        .expect("needle occurrence")
}

#[test]
fn corrupt_bytes_fail_closed() {
    let mut s = svc();
    let id = s.start_task(start_req(), 100).unwrap();
    s.claim_task(&id, "dev1", Some("att-1"), 200).unwrap();
    let good = s.to_snapshot_bytes(5);
    assert!(TaskService::from_snapshot_bytes(&good).is_ok());

    assert_eq!(
        TaskService::from_snapshot_bytes(&[]).unwrap_err(),
        SnapshotError::Truncated
    );
    let mut bad_magic = good.clone();
    bad_magic[0] = b'X';
    assert_eq!(
        TaskService::from_snapshot_bytes(&bad_magic).unwrap_err(),
        SnapshotError::BadMagic
    );
    let mut future = good.clone();
    future[3] = b'9';
    assert_eq!(
        TaskService::from_snapshot_bytes(&future).unwrap_err(),
        SnapshotError::UnsupportedVersion(b'9')
    );
    assert_eq!(
        TaskService::from_snapshot_bytes(&good[..good.len() - 1]).unwrap_err(),
        SnapshotError::Truncated
    );
    let mut trailing = good.clone();
    trailing.push(0);
    assert_eq!(
        TaskService::from_snapshot_bytes(&trailing).unwrap_err(),
        SnapshotError::TrailingBytes
    );
    // A flipped payload byte is caught by the checksum.
    let mut flipped = good.clone();
    let at = find_nth(&flipped, "完整交付流程".as_bytes(), 0);
    flipped[at] ^= 0x01;
    assert_eq!(
        TaskService::from_snapshot_bytes(&flipped).unwrap_err(),
        SnapshotError::ChecksumMismatch
    );
    // Invalid UTF-8 in a string field.
    let mut utf8 = good.clone();
    let at = find_nth(&utf8, b"dev1", 0);
    utf8[at] = 0xff;
    assert_eq!(
        TaskService::from_snapshot_bytes(&utf8).unwrap_err(),
        SnapshotError::InvalidUtf8
    );
    // Absurd section count cannot fit the remaining bytes.
    let mut huge = good.clone();
    huge[21..29].copy_from_slice(&u64::MAX.to_le_bytes());
    assert_eq!(
        TaskService::from_snapshot_bytes(&huge).unwrap_err(),
        SnapshotError::Truncated
    );
}

#[test]
fn invariant_violations_fail_closed_even_with_valid_checksum() {
    let mut s = svc();
    let id = s.start_task(start_req(), 100).unwrap();
    s.claim_task(&id, "dev1", Some("att-1"), 200).unwrap();
    let good = s.to_snapshot_bytes(5);

    // next_seq skipping past the last task.
    let mut bad = good.clone();
    bad[12..20].copy_from_slice(&99u64.to_le_bytes());
    fix_checksum(&mut bad);
    assert!(matches!(
        TaskService::from_snapshot_bytes(&bad).unwrap_err(),
        SnapshotError::InvalidValue(_)
    ));

    // Unknown event kind (same length as "created").
    let mut bad = good.clone();
    let at = find_nth(&bad, b"created", 0);
    bad[at..at + 7].copy_from_slice(b"unknown");
    fix_checksum(&mut bad);
    assert!(matches!(
        TaskService::from_snapshot_bytes(&bad).unwrap_err(),
        SnapshotError::InvalidValue(_)
    ));

    // Assignee rewritten to an unregistered agent. The first
    // "dev1" is the known-agent entry, the second is the record's
    // assignee.
    let mut bad = good.clone();
    let at = find_nth(&bad, b"dev1", 1);
    bad[at..at + 4].copy_from_slice(b"dev9");
    fix_checksum(&mut bad);
    assert!(matches!(
        TaskService::from_snapshot_bytes(&bad).unwrap_err(),
        SnapshotError::InvalidValue(_)
    ));

    // Generation is checksum-covered: rewriting it without fixing
    // the checksum is corruption, not a newer snapshot.
    let mut bad = good;
    bad[4..12].copy_from_slice(&999u64.to_le_bytes());
    assert_eq!(
        TaskService::from_snapshot_bytes(&bad).unwrap_err(),
        SnapshotError::ChecksumMismatch
    );
}

#[test]
fn known_agent_registration_order_does_not_change_bytes() {
    // Canonical encoding: the same logical ledger encodes to the
    // same bytes regardless of registration order, and decode
    // rejects a non-canonical (unsorted) agent section.
    let mut a = TaskService::new();
    a.register_agent("rev1").unwrap();
    a.register_agent("dev1").unwrap();
    let mut b = TaskService::new();
    b.register_agent("dev1").unwrap();
    b.register_agent("rev1").unwrap();
    assert_eq!(a.to_snapshot_bytes(2), b.to_snapshot_bytes(2));

    let mut unsorted = b.to_snapshot_bytes(2);
    let first = find_nth(&unsorted, b"dev1", 0);
    let second = find_nth(&unsorted, b"rev1", 0);
    unsorted[first..first + 4].copy_from_slice(b"rev1");
    unsorted[second..second + 4].copy_from_slice(b"dev1");
    fix_checksum(&mut unsorted);
    assert!(matches!(
        TaskService::from_snapshot_bytes(&unsorted).unwrap_err(),
        SnapshotError::InvalidValue(_)
    ));
}

#[test]
fn historical_action_caller_survives_assignee_change() {
    // Claim, release, then reassign: the historical action
    // record's caller is the old assignee. Snapshot/restore must
    // accept it, and replay authorization is re-checked against
    // the current record (old caller stays invisible).
    let mut s = svc();
    let id = s.start_task(start_req(), 100).unwrap();
    s.claim_task(&id, "dev1", Some("att-1"), 200).unwrap();
    s.release_task(&id, "dev1", None, Fence::new(), 300)
        .unwrap();

    // Rewrite the recorded action caller to another known agent,
    // modelling a history whose caller is no longer the assignee.
    let mut bytes = s.to_snapshot_bytes(4);
    let occurrences = bytes.windows(4).filter(|w| *w == b"dev1").count();
    let at = find_nth(&bytes, b"dev1", occurrences - 1);
    bytes[at..at + 4].copy_from_slice(b"dev2");
    fix_checksum(&mut bytes);
    let (mut restored, _) = TaskService::from_snapshot_bytes(&bytes).unwrap();
    assert_eq!(restored.get(&id).unwrap().assignee_id(), "dev1");
    // The historical caller cannot replay into visibility.
    assert_eq!(
        restored
            .claim_task(&id, "dev2", Some("att-1"), 400)
            .unwrap_err()
            .code(),
        "task_not_found"
    );
}
