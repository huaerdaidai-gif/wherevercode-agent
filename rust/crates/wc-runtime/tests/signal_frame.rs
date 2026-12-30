//! Channel↔protocol wiring: mention + sequence position in one
//! `Signal` frame, ordered by `SequenceTracker` and deduped by
//! the persistent `ChannelInbox`. Replay, reordering, wrong-type
//! and corrupt payloads all fail closed without poisoning the
//! state a later valid frame relies on.

use std::io::Cursor;

use wc_channel::{DedupVerdict, MentionSignal, SequenceTracker, SignalError};
use wc_protocol::{Frame, MessageType};
use wc_runtime::{
    decode_mention_frame, decode_mention_frame_bytes, encode_mention, encode_mention_frame,
    ChannelInbox, FrameReader, RuntimeError,
};
use wc_storage::MemoryStore;

fn mention(message: &str) -> MentionSignal {
    MentionSignal::new(
        "chan-1",
        message,
        "muse",
        vec!["chatgpt".to_owned(), "doubao".to_owned()],
        1_700_000_000_000,
    )
    .unwrap()
}

#[test]
fn signal_frame_round_trip_carries_mention_and_position() {
    let frame = encode_mention_frame(&mention("msg-1"), 7).unwrap();
    assert_eq!(frame.message_type(), MessageType::Signal);
    let decoded = decode_mention_frame(&frame).unwrap();
    assert_eq!(decoded.mention(), &mention("msg-1"));
    assert_eq!(decoded.position().channel_id(), "chan-1");
    assert_eq!(decoded.position().seq(), 7);
    // Exact-bytes entry point agrees, and re-encoding is stable.
    let bytes = frame.encode();
    assert_eq!(decode_mention_frame_bytes(&bytes).unwrap(), decoded);
    let (m, position) = decoded.into_parts();
    assert_eq!(
        encode_mention_frame(&m, position.seq()).unwrap().encode(),
        bytes
    );
}

#[test]
fn stream_replay_and_reorder_fail_closed_dedup_survives_restart() {
    // Two signal frames on one stream, then a byte-identical
    // replay of the first (same seq, same mention).
    let first = encode_mention_frame(&mention("msg-1"), 1).unwrap();
    let second = encode_mention_frame(&mention("msg-2"), 2).unwrap();
    let mut wire = first.encode();
    wire.extend(second.encode());
    wire.extend(first.encode());

    let mut reader = FrameReader::new(Cursor::new(wire));
    let mut tracker = SequenceTracker::new();
    let mut inbox = ChannelInbox::open(MemoryStore::new()).unwrap();

    for expected in ["msg-1", "msg-2"] {
        let frame = reader.next_frame().unwrap().unwrap();
        let decoded = decode_mention_frame(&frame).unwrap();
        assert_eq!(decoded.mention().message_id(), expected);
        tracker.observe(decoded.position()).unwrap();
        assert_eq!(
            inbox.offer_mention(decoded.mention(), "chatgpt").unwrap(),
            DedupVerdict::Fresh
        );
    }

    // Replay: sequence layer rejects it as a duplicate position
    // and the inbox independently says the mention is a duplicate.
    let replay = decode_mention_frame(&reader.next_frame().unwrap().unwrap()).unwrap();
    assert_eq!(
        tracker.observe(replay.position()),
        Err(SignalError::DuplicateSequence {
            channel_id: "chan-1".to_owned(),
            seq: 1,
        })
    );
    assert_eq!(
        inbox.offer_mention(replay.mention(), "chatgpt").unwrap(),
        DedupVerdict::Duplicate
    );
    assert_eq!(reader.next_frame().unwrap(), None);

    // Neither rejection poisoned the tracker: the next in-order
    // frame is accepted, and dedup still holds after a restart.
    let third = decode_mention_frame(&encode_mention_frame(&mention("msg-3"), 3).unwrap()).unwrap();
    tracker.observe(third.position()).unwrap();
    let mut reopened = ChannelInbox::open(inbox.into_store()).unwrap();
    assert_eq!(
        reopened
            .offer_mention(&mention("msg-1"), "chatgpt")
            .unwrap(),
        DedupVerdict::Duplicate
    );
    // The other named target is a distinct delivery.
    assert_eq!(
        reopened.offer_mention(&mention("msg-1"), "doubao").unwrap(),
        DedupVerdict::Fresh
    );
}

#[test]
fn wrong_type_and_corrupt_payloads_are_typed_errors() {
    // A Task frame carrying a perfectly good signal payload is
    // still not a signal frame: never reinterpreted.
    let signal = encode_mention_frame(&mention("msg-1"), 1).unwrap();
    let task = Frame::new(MessageType::Task, signal.payload().to_vec()).unwrap();
    match decode_mention_frame(&task) {
        Err(RuntimeError::UnexpectedMessageType { got }) => {
            assert_eq!(got, MessageType::Task);
        }
        other => panic!("expected UnexpectedMessageType, got {other:?}"),
    }

    // Shorter than the sequence prefix.
    let short = Frame::new(MessageType::Signal, vec![1, 2, 3]).unwrap();
    assert!(matches!(
        decode_mention_frame(&short),
        Err(RuntimeError::CorruptSignal(_))
    ));

    // Sequence prefix present, record is garbage / truncated /
    // has trailing bytes.
    let mut payload = 1u64.to_le_bytes().to_vec();
    payload.extend_from_slice(b"not-a-mention");
    let garbage = Frame::new(MessageType::Signal, payload).unwrap();
    assert!(matches!(
        decode_mention_frame(&garbage),
        Err(RuntimeError::CorruptSignal(_))
    ));
    let mut payload = 1u64.to_le_bytes().to_vec();
    payload.extend_from_slice(&encode_mention(&mention("msg-1")));
    payload.push(0);
    let trailing = Frame::new(MessageType::Signal, payload).unwrap();
    assert!(matches!(
        decode_mention_frame(&trailing),
        Err(RuntimeError::CorruptSignal(_))
    ));

    // Zero sequence is rejected on both encode and decode.
    assert!(matches!(
        encode_mention_frame(&mention("msg-1"), 0),
        Err(RuntimeError::Signal(SignalError::ZeroSequence))
    ));
    let mut payload = 0u64.to_le_bytes().to_vec();
    payload.extend_from_slice(&encode_mention(&mention("msg-1")));
    let zero = Frame::new(MessageType::Signal, payload).unwrap();
    assert!(matches!(
        decode_mention_frame(&zero),
        Err(RuntimeError::Signal(SignalError::ZeroSequence))
    ));

    // Exact-bytes entry: trailing byte and CRC damage are
    // protocol errors, not signal payloads.
    let mut bytes = signal.encode();
    bytes.push(0);
    assert!(matches!(
        decode_mention_frame_bytes(&bytes),
        Err(RuntimeError::Protocol(_))
    ));
    let mut bytes = signal.encode();
    let last = bytes.len() - 1;
    bytes[last] ^= 0xff;
    assert!(matches!(
        decode_mention_frame_bytes(&bytes),
        Err(RuntimeError::Protocol(_))
    ));
}
