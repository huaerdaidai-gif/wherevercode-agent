//! Compatibility golden vectors for the `WCM1` mention layout,
//! the legacy `WCD1` dedup ledger record, and its `WCD2`
//! two-slot successor. These bytes are the frozen migration
//! contract: changing them silently would strand stored inboxes,
//! so a layout change needs a new magic instead. Values were
//! computed independently of this crate and pinned here.

use wc_channel::{DedupVerdict, MentionSignal};
use wc_runtime::{
    decode_mention, decode_mention_frame_bytes, encode_mention, encode_mention_frame, ChannelInbox,
};
use wc_storage::MemoryStore;

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn unhex(text: &str) -> Vec<u8> {
    (0..text.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&text[i..i + 2], 16).unwrap())
        .collect()
}

fn golden_mention() -> MentionSignal {
    MentionSignal::new(
        "chan-1",
        "msg-1",
        "muse",
        vec!["chatgpt".to_owned(), "doubao".to_owned()],
        1_700_000_000_000,
    )
    .unwrap()
}

#[test]
fn golden_mention_bytes() {
    let bytes = encode_mention(&golden_mention());
    assert_eq!(bytes.len(), 64);
    assert_eq!(
        hex(&bytes),
        "57434d310068e5cf8b010000060000006368616e2d31050000006d73672d31040000006d75736502000000070000006368617467707406000000646f7562616f"
    );
    assert_eq!(decode_mention(&bytes).unwrap(), golden_mention());
}

#[test]
fn golden_legacy_dedup_ledger_migrates_to_wcd2_slots() {
    use wc_storage::Store;
    // The pinned legacy record: WCD1 + count + fields, as written
    // by the pre-two-slot inbox for (chan-1, msg-1, chatgpt).
    let store = MemoryStore::new();
    store
        .put(
            "runtime-inbox",
            "dedup-ledger",
            unhex("5743443101000000060000006368616e2d31050000006d73672d310700000063686174677074"),
        )
        .unwrap();
    let mut inbox = ChannelInbox::open(store).unwrap();
    assert!(inbox.migrated_from_legacy());
    assert!(!inbox.recovered_from_backup());
    assert_eq!(inbox.generation(), 1);
    assert_eq!(inbox.len(), 1);
    // The migrated key is a duplicate, not a fresh wake.
    assert_eq!(
        inbox.offer_mention(&golden_mention(), "chatgpt").unwrap(),
        DedupVerdict::Duplicate
    );
    let store = inbox.into_store();
    // Legacy key deleted; both slots hold the pinned WCD2 record:
    // magic + generation 1 + count + fields + FNV-1a checksum.
    assert_eq!(store.get("runtime-inbox", "dedup-ledger").unwrap(), None);
    let pinned = "57434432010000000000000001000000060000006368616e2d31050000006d73672d3107000000636861746770740bb6523646f4c8d8";
    for slot in ["primary", "backup"] {
        let stored = store.get("runtime-inbox", slot).unwrap().unwrap();
        assert_eq!(stored.len(), 54, "{slot}");
        assert_eq!(hex(&stored), pinned, "{slot}");
    }
    // Reopen is a plain two-slot open now, still duplicate.
    let mut reopened = ChannelInbox::open(store).unwrap();
    assert!(!reopened.migrated_from_legacy());
    assert_eq!(
        reopened
            .offer_mention(&golden_mention(), "chatgpt")
            .unwrap(),
        DedupVerdict::Duplicate
    );
}

#[test]
fn golden_signal_frame_bytes() {
    // Signal frame (type 7) carrying seq 7 + the golden WCM1
    // mention above: header, u64 LE sequence, WCM1 record, CRC32.
    // Frozen wire contract for channel signaling; a layout change
    // needs a new message type or record magic, not an edit here.
    let frame = encode_mention_frame(&golden_mention(), 7).unwrap();
    let bytes = frame.encode();
    assert_eq!(bytes.len(), 84);
    assert_eq!(
        hex(&bytes),
        "5743010700000048070000000000000057434d310068e5cf8b010000060000006368616e2d31050000006d73672d31040000006d75736502000000070000006368617467707406000000646f7562616f59afc72e"
    );
    let decoded = decode_mention_frame_bytes(&bytes).unwrap();
    assert_eq!(decoded.mention(), &golden_mention());
    assert_eq!(decoded.position().channel_id(), "chan-1");
    assert_eq!(decoded.position().seq(), 7);
}
