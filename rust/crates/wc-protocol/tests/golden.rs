//! Compatibility golden vectors for the wc-protocol wire format.
//!
//! These byte strings are the frozen v1 contract: any change to the
//! frame layout, CRC coverage, or message-type numbering that alters
//! them is a breaking wire change and must bump `VERSION` instead of
//! silently editing these vectors. Values were computed independently
//! of this crate (CRC-32/IEEE reference) and pinned here.

use wc_protocol::{crc32, Frame, MessageType};

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

#[test]
fn crc32_reference_vectors() {
    assert_eq!(crc32(b""), 0x0000_0000);
    assert_eq!(crc32(b"123456789"), 0xcbf4_3926);
}

#[test]
fn golden_frame_encodings() {
    let cases: [(MessageType, &[u8], &str); 5] = [
        (MessageType::Hello, b"", "5743010100000000b91eb047"),
        (
            MessageType::Task,
            b"hello",
            "574301020000000568656c6c6f59f4dd7e",
        ),
        (
            MessageType::Heartbeat,
            b"\x00\xff",
            "574301050000000200ffef49de5f",
        ),
        (MessageType::Signal, b"", "5743010700000000365e45e7"),
        (
            MessageType::Error,
            "错误".as_bytes(),
            "5743010600000006e99499e8afaf9e78ac1a",
        ),
    ];
    for (message_type, payload, expected_hex) in cases {
        let frame = Frame::new(message_type, payload.to_vec()).unwrap();
        assert_eq!(hex(&frame.encode()), expected_hex, "{message_type:?}");
        // The pinned bytes must also decode back to the same frame.
        let (decoded, consumed) = Frame::decode(&frame.encode()).unwrap();
        assert_eq!(decoded, frame);
        assert_eq!(consumed, frame.encoded_len());
    }
}

#[test]
fn golden_message_type_wire_bytes() {
    let expected = [
        (MessageType::Hello, 1u8),
        (MessageType::Task, 2),
        (MessageType::Progress, 3),
        (MessageType::Result, 4),
        (MessageType::Heartbeat, 5),
        (MessageType::Error, 6),
        (MessageType::Signal, 7),
    ];
    for (message_type, byte) in expected {
        assert_eq!(message_type.to_byte(), byte);
        assert_eq!(MessageType::from_byte(byte).unwrap(), message_type);
    }
}
