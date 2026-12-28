use wc_protocol::{crc32, Error, Frame, MessageType, MAX_PAYLOAD};

#[test]
fn crc32_known_vector() {
    assert_eq!(crc32(b"123456789"), 0xCBF4_3926);
    assert_eq!(crc32(b""), 0);
}

#[test]
fn round_trip_all_types() {
    for t in [
        MessageType::Hello,
        MessageType::Task,
        MessageType::Progress,
        MessageType::Result,
        MessageType::Heartbeat,
        MessageType::Error,
    ] {
        let frame = Frame::new(t, b"hello".to_vec()).unwrap();
        let bytes = frame.encode();
        let (decoded, consumed) = Frame::decode(&bytes).unwrap();
        assert_eq!(decoded, frame);
        assert_eq!(consumed, bytes.len());
    }
}

#[test]
fn empty_payload_round_trip() {
    let frame = Frame::new(MessageType::Heartbeat, vec![]).unwrap();
    let (decoded, _) = Frame::decode(&frame.encode()).unwrap();
    assert_eq!(decoded, frame);
}

#[test]
fn concatenated_frames_decode_sequentially() {
    let a = Frame::new(MessageType::Task, vec![1, 2, 3]).unwrap();
    let b = Frame::new(MessageType::Result, vec![4, 5]).unwrap();
    let mut buf = a.encode();
    buf.extend_from_slice(&b.encode());
    let (first, n) = Frame::decode(&buf).unwrap();
    assert_eq!(first, a);
    let (second, m) = Frame::decode(&buf[n..]).unwrap();
    assert_eq!(second, b);
    assert_eq!(n + m, buf.len());
}

#[test]
fn truncated_frame_is_incomplete() {
    let bytes = Frame::new(MessageType::Task, vec![9; 10]).unwrap().encode();
    assert!(matches!(Frame::decode(&bytes[..4]), Err(Error::Incomplete { .. })));
    assert!(matches!(
        Frame::decode(&bytes[..bytes.len() - 1]),
        Err(Error::Incomplete { .. })
    ));
}

#[test]
fn corrupted_payload_fails_crc() {
    let mut bytes = Frame::new(MessageType::Task, vec![1, 2, 3]).unwrap().encode();
    bytes[9] ^= 0xFF;
    assert!(matches!(Frame::decode(&bytes), Err(Error::CrcMismatch { .. })));
}

#[test]
fn bad_magic_version_and_type_rejected() {
    let mut bytes = Frame::new(MessageType::Task, vec![]).unwrap().encode();
    bytes[0] = b'X';
    assert!(matches!(Frame::decode(&bytes), Err(Error::BadMagic(_))));

    let mut bytes = Frame::new(MessageType::Task, vec![]).unwrap().encode();
    bytes[2] = 99;
    assert_eq!(Frame::decode(&bytes), Err(Error::UnsupportedVersion(99)));

    let mut bytes = Frame::new(MessageType::Task, vec![]).unwrap().encode();
    bytes[3] = 42;
    assert_eq!(Frame::decode(&bytes), Err(Error::UnknownMessageType(42)));
}

#[test]
fn oversized_payload_rejected() {
    assert_eq!(
        Frame::new(MessageType::Task, vec![0; MAX_PAYLOAD + 1]),
        Err(Error::PayloadTooLarge(MAX_PAYLOAD + 1))
    );
    // Header claiming an oversized payload is rejected before reading it.
    let mut header = b"WC".to_vec();
    header.push(1);
    header.push(2);
    header.extend_from_slice(&((MAX_PAYLOAD as u32 + 1).to_be_bytes()));
    assert_eq!(
        Frame::decode(&header),
        Err(Error::PayloadTooLarge(MAX_PAYLOAD + 1))
    );
}

#[test]
fn accessors_expose_type_and_payload_read_only() {
    let frame = Frame::new(MessageType::Progress, b"ping".to_vec()).unwrap();
    assert_eq!(frame.message_type(), MessageType::Progress);
    assert_eq!(frame.payload(), b"ping");
}

#[test]
fn max_payload_boundary_accepted_and_oversized_unconstructible() {
    // Exactly at the limit is accepted and encodes.
    let frame = Frame::new(MessageType::Task, vec![0; MAX_PAYLOAD]).unwrap();
    assert_eq!(frame.payload().len(), MAX_PAYLOAD);
    assert_eq!(frame.encode().len(), 8 + MAX_PAYLOAD + 4);
    // One byte over is rejected by the only public constructor; fields are
    // private, so no struct-literal path can bypass this check.
    assert_eq!(
        Frame::new(MessageType::Task, vec![0; MAX_PAYLOAD + 1]),
        Err(Error::PayloadTooLarge(MAX_PAYLOAD + 1))
    );
}
