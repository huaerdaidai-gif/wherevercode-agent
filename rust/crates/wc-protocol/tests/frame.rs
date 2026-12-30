use wc_protocol::{
    crc32, Error, Frame, MessageType, CRC_LEN, HEADER_LEN, MAX_FRAME_LEN, MAX_PAYLOAD,
    MIN_FRAME_LEN,
};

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
        MessageType::Signal,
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
    assert!(matches!(
        Frame::decode(&bytes[..4]),
        Err(Error::Incomplete { .. })
    ));
    assert!(matches!(
        Frame::decode(&bytes[..bytes.len() - 1]),
        Err(Error::Incomplete { .. })
    ));
}

#[test]
fn corrupted_payload_fails_crc() {
    let mut bytes = Frame::new(MessageType::Task, vec![1, 2, 3])
        .unwrap()
        .encode();
    bytes[9] ^= 0xFF;
    assert!(matches!(
        Frame::decode(&bytes),
        Err(Error::CrcMismatch { .. })
    ));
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

#[test]
fn frame_len_constants_and_accessors() {
    assert_eq!(MIN_FRAME_LEN, HEADER_LEN + CRC_LEN);
    assert_eq!(MAX_FRAME_LEN, HEADER_LEN + MAX_PAYLOAD + CRC_LEN);
    let f = Frame::new(MessageType::Task, vec![1, 2, 3]).unwrap();
    assert_eq!(f.payload_len(), 3);
    assert_eq!(f.encoded_len(), MIN_FRAME_LEN + 3);
    assert_eq!(f.encode().len(), f.encoded_len());
}

#[test]
fn message_type_byte_round_trip_all() {
    for t in MessageType::all() {
        assert_eq!(MessageType::from_byte(t.to_byte()), Ok(t));
    }
    assert_eq!(MessageType::all().len(), 7);
}

#[test]
fn error_codes_and_incomplete_flag() {
    assert_eq!(Error::Incomplete { needed: 8, have: 0 }.code(), 1);
    assert!(Error::Incomplete { needed: 8, have: 0 }.is_incomplete());
    assert_eq!(Error::BadMagic(*b"XX").code(), 2);
    assert_eq!(Error::UnsupportedVersion(9).code(), 3);
    assert_eq!(Error::UnknownMessageType(9).code(), 4);
    assert_eq!(Error::PayloadTooLarge(9).code(), 5);
    assert_eq!(
        Error::CrcMismatch {
            expected: 1,
            actual: 2
        }
        .code(),
        6
    );
    assert!(!Error::BadMagic(*b"XX").is_incomplete());
}

#[test]
fn decode_exact_rejects_trailing_bytes() {
    let f = Frame::new(MessageType::Hello, b"hi".to_vec()).unwrap();
    let mut bytes = f.encode();
    assert_eq!(Frame::decode_exact(&bytes), Ok(f.clone()));
    bytes.push(0);
    // Surplus is TrailingBytes, not BadMagic: the frame was well-formed.
    assert_eq!(
        Frame::decode_exact(&bytes),
        Err(Error::TrailingBytes { extra: 1 })
    );
    // Stream decode still tolerates trailing bytes.
    assert_eq!(Frame::decode(&bytes).unwrap().1, bytes.len() - 1);
}

#[test]
fn decode_exact_second_frame_is_trailing_not_bad_magic() {
    // Regression: surplus starting with a valid "WC" magic used to be
    // reported as BadMagic(*b"WC"), misclassifying a well-formed
    // second frame as corruption.
    let f = Frame::new(MessageType::Hello, b"hi".to_vec()).unwrap();
    let mut bytes = f.encode();
    let second = f.encode();
    bytes.extend_from_slice(&second);
    assert_eq!(
        Frame::decode_exact(&bytes),
        Err(Error::TrailingBytes {
            extra: second.len()
        })
    );
    assert_eq!(Error::TrailingBytes { extra: 3 }.code(), 7);
    assert!(!Error::TrailingBytes { extra: 3 }.is_incomplete());
    assert_eq!(
        Error::TrailingBytes { extra: 3 }.to_string(),
        "trailing bytes after frame: 3 extra"
    );
}
