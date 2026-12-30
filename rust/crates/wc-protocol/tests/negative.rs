//! Negative and boundary tests: frame boundaries, version negotiation,
//! and exhaustive error-type coverage.

use wc_protocol::{
    crc32, Error, Frame, MessageType, CRC_LEN, HEADER_LEN, MAGIC, MAX_FRAME_LEN, MAX_PAYLOAD,
    VERSION,
};

fn valid_frame(payload: &[u8]) -> Vec<u8> {
    Frame::new(MessageType::Task, payload.to_vec())
        .unwrap()
        .encode()
}

// ---------- Frame boundaries ----------

#[test]
fn every_prefix_shorter_than_full_frame_is_incomplete() {
    let bytes = valid_frame(b"abcdef");
    for cut in 0..bytes.len() {
        match Frame::decode(&bytes[..cut]) {
            Err(Error::Incomplete { needed, have }) => {
                assert_eq!(have, cut);
                if cut < HEADER_LEN {
                    assert_eq!(needed, HEADER_LEN);
                } else {
                    let declared =
                        u32::from_be_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]) as usize;
                    assert_eq!(needed, HEADER_LEN + declared + CRC_LEN);
                }
            }
            other => panic!("cut {cut}: expected Incomplete, got {other:?}"),
        }
    }
}

#[test]
fn incomplete_needed_grows_with_declared_length() {
    let short = valid_frame(&[]);
    let long = valid_frame(&[0u8; 100]);
    match Frame::decode(&short[..HEADER_LEN]) {
        Err(Error::Incomplete { needed, .. }) => assert_eq!(needed, HEADER_LEN + CRC_LEN),
        other => panic!("expected Incomplete, got {other:?}"),
    }
    match Frame::decode(&long[..HEADER_LEN]) {
        Err(Error::Incomplete { needed, .. }) => assert_eq!(needed, HEADER_LEN + 100 + CRC_LEN),
        other => panic!("expected Incomplete, got {other:?}"),
    }
}

#[test]
fn byte_at_a_time_stream_decode() {
    let a = Frame::new(MessageType::Hello, b"hi".to_vec()).unwrap();
    let b = Frame::new(MessageType::Result, vec![7; 5]).unwrap();
    let mut buf = a.encode();
    buf.extend_from_slice(&b.encode());

    let mut got_a = None;
    let mut got_b = None;
    let mut pending: Vec<u8> = Vec::new();
    for &byte in &buf {
        pending.push(byte);
        if let Ok((frame, consumed)) = Frame::decode(&pending) {
            pending.drain(..consumed);
            if got_a.is_none() {
                got_a = Some(frame);
            } else {
                got_b = Some(frame);
            }
        }
    }
    assert_eq!(got_a, Some(a));
    assert_eq!(got_b, Some(b));
    assert!(pending.is_empty());
}

#[test]
fn empty_input_is_incomplete_needing_header() {
    assert_eq!(
        Frame::decode(&[]),
        Err(Error::Incomplete {
            needed: HEADER_LEN,
            have: 0
        })
    );
}

#[test]
fn trailing_garbage_after_frame_is_left_for_caller() {
    let mut bytes = valid_frame(b"ok");
    let n = bytes.len();
    bytes.extend_from_slice(b"JUNKJUNK");
    let (frame, consumed) = Frame::decode(&bytes).unwrap();
    assert_eq!(consumed, n);
    assert_eq!(frame.payload(), b"ok");
    // Remaining bytes are not a valid frame.
    assert!(matches!(
        Frame::decode(&bytes[n..]),
        Err(Error::BadMagic(_))
    ));
}

#[test]
fn length_field_covers_all_boundary_edges() {
    // zero-length payload is valid
    let z = valid_frame(&[]);
    assert_eq!(z.len(), HEADER_LEN + CRC_LEN);
    assert!(Frame::decode(&z).is_ok());

    // Declared length minus one (low byte of the big-endian u32 at
    // offset 7): the frame is long enough for the shorter declared
    // length, so decode reaches the CRC check and reports CrcMismatch.
    let mut tampered = valid_frame(b"12345");
    let declared =
        u32::from_be_bytes([tampered[4], tampered[5], tampered[6], tampered[7]]) as usize;
    tampered[7] = (declared - 1) as u8;
    assert!(matches!(
        Frame::decode(&tampered),
        Err(Error::CrcMismatch { .. })
    ));
}

// ---------- Version negotiation ----------

#[test]
fn version_zero_rejected() {
    let mut bytes = valid_frame(b"x");
    bytes[2] = 0;
    // fix crc so the version check is the only failure path
    let n = bytes.len();
    let crc = crc32(&bytes[..n - CRC_LEN]);
    bytes[n - CRC_LEN..].copy_from_slice(&crc.to_be_bytes());
    assert_eq!(Frame::decode(&bytes), Err(Error::UnsupportedVersion(0)));
}

#[test]
fn version_two_and_higher_rejected() {
    for v in [2u8, 3, 127, 200, 255] {
        let mut bytes = valid_frame(b"x");
        bytes[2] = v;
        let n = bytes.len();
        let crc = crc32(&bytes[..n - CRC_LEN]);
        bytes[n - CRC_LEN..].copy_from_slice(&crc.to_be_bytes());
        assert_eq!(
            Frame::decode(&bytes),
            Err(Error::UnsupportedVersion(v)),
            "version {v}"
        );
    }
}

#[test]
fn version_checked_before_payload_length_and_type() {
    // Even with an oversized declared payload and unknown type, an
    // unsupported version wins because it is checked first.
    let mut bytes = valid_frame(b"x");
    bytes[2] = 9;
    bytes[3] = 0; // unknown type
    bytes[4..8].copy_from_slice(&((MAX_PAYLOAD as u32 + 1).to_be_bytes()));
    assert_eq!(Frame::decode(&bytes), Err(Error::UnsupportedVersion(9)));
}

#[test]
fn encode_always_emits_current_version() {
    let bytes = Frame::new(MessageType::Hello, vec![]).unwrap().encode();
    assert_eq!(&bytes[0..2], &MAGIC[..]);
    assert_eq!(bytes[2], VERSION);
}

// ---------- Error type coverage ----------

#[test]
fn unknown_message_types_rejected_exhaustively() {
    for b in 0u8..=255 {
        let ok = MessageType::from_byte(b);
        match b {
            1..=7 => assert!(ok.is_ok(), "type {b} should be valid"),
            _ => assert_eq!(ok, Err(Error::UnknownMessageType(b)), "type {b}"),
        }
    }
}

#[test]
fn decode_type_check_precedes_length_and_crc() {
    let mut bytes = valid_frame(b"x");
    bytes[3] = 250;
    assert_eq!(Frame::decode(&bytes), Err(Error::UnknownMessageType(250)));
}

#[test]
fn crc_mismatch_reports_expected_and_actual() {
    let mut bytes = valid_frame(b"payload");
    let n = bytes.len();
    bytes[n - 1] ^= 0x01;
    // lib.rs semantics: `expected` is the CRC stored in the frame tail,
    // `actual` is crc32 recomputed over header+payload. Flipping a stored
    // byte changes `expected` only; `actual` still equals crc32(body).
    let computed = crc32(&bytes[..n - CRC_LEN]);
    let stored = u32::from_be_bytes([bytes[n - 4], bytes[n - 3], bytes[n - 2], bytes[n - 1]]);
    match Frame::decode(&bytes) {
        Err(Error::CrcMismatch { expected, actual }) => {
            assert_eq!(expected, stored);
            assert_eq!(actual, computed);
            assert_ne!(expected, actual);
        }
        other => panic!("expected CrcMismatch, got {other:?}"),
    }
}

#[test]
fn crc_covers_header_and_payload_not_crc_itself() {
    let bytes = valid_frame(b"abc");
    let n = bytes.len();
    let stored = u32::from_be_bytes([bytes[n - 4], bytes[n - 3], bytes[n - 2], bytes[n - 1]]);
    assert_eq!(crc32(&bytes[..n - CRC_LEN]), stored);
    // Flipping a header byte must invalidate the CRC too.
    let mut bad = bytes.clone();
    bad[3] ^= 0x01;
    assert!(matches!(
        Frame::decode(&bad),
        Err(Error::CrcMismatch { .. })
    ));
}

#[test]
fn error_display_and_clone_are_sane() {
    let cases = [
        Error::Incomplete { needed: 8, have: 3 },
        Error::BadMagic([0xAB, 0xCD]),
        Error::UnsupportedVersion(7),
        Error::UnknownMessageType(9),
        Error::PayloadTooLarge(1),
        Error::CrcMismatch {
            expected: 1,
            actual: 2,
        },
    ];
    for e in cases {
        let cloned = e.clone();
        assert_eq!(cloned, e);
        assert!(!e.to_string().is_empty());
    }
    assert_eq!(
        Error::Incomplete { needed: 8, have: 3 }.to_string(),
        "incomplete frame: need 8 bytes, have 3"
    );
    assert_eq!(
        Error::CrcMismatch {
            expected: 0x1,
            actual: 0x2
        }
        .to_string(),
        "crc mismatch: expected 0x00000001, got 0x00000002"
    );
}

#[test]
fn oversized_declared_length_checked_before_full_body_needed() {
    // Header alone claims MAX_PAYLOAD + 1: rejected without needing body.
    let mut header = Vec::new();
    header.extend_from_slice(&MAGIC);
    header.push(VERSION);
    header.push(MessageType::Task as u8);
    header.extend_from_slice(&((MAX_PAYLOAD as u32 + 1).to_be_bytes()));
    assert_eq!(
        Frame::decode(&header),
        Err(Error::PayloadTooLarge(MAX_PAYLOAD + 1))
    );
}

fn header_only(declared: u32) -> Vec<u8> {
    let mut header = Vec::with_capacity(HEADER_LEN);
    header.extend_from_slice(&MAGIC);
    header.push(VERSION);
    header.push(MessageType::Task.to_byte());
    header.extend_from_slice(&declared.to_be_bytes());
    header
}

#[test]
fn extreme_declared_length_rejected_from_header_alone() {
    // Any declared length above the limit — including the largest
    // value the u32 field can hold — is PayloadTooLarge from the
    // 8-byte header alone: never Incomplete (which would make a
    // streaming caller wait for, or allocate for, a body that can
    // never be accepted), and the same for decode_exact.
    for declared in [MAX_PAYLOAD as u32 + 1, u32::MAX - 1, u32::MAX] {
        let header = header_only(declared);
        assert_eq!(header.len(), HEADER_LEN);
        assert_eq!(
            Frame::decode(&header),
            Err(Error::PayloadTooLarge(declared as usize)),
            "declared {declared}"
        );
        assert_eq!(
            Frame::decode_exact(&header),
            Err(Error::PayloadTooLarge(declared as usize)),
            "declared {declared}"
        );
    }
}

#[test]
fn declared_length_at_max_is_incomplete_not_too_large() {
    // The boundary itself is legal: a header declaring exactly
    // MAX_PAYLOAD waits for the body instead of being rejected.
    let header = header_only(MAX_PAYLOAD as u32);
    assert_eq!(
        Frame::decode(&header),
        Err(Error::Incomplete {
            needed: MAX_FRAME_LEN,
            have: HEADER_LEN,
        })
    );
}
