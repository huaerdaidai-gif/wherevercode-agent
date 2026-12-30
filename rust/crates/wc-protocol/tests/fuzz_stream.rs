//! Fuzz-style stream/header tests for wc-protocol (seeded PRNG, no
//! external fuzz dependency). Complements `property.rs` (single-frame
//! round-trip / bit-flip / truncation) with the surfaces a stream
//! caller actually exercises: concatenated frames, structured header
//! fields, and `decode_exact` trailing-byte rejection.

use wc_protocol::{Error, Frame, MessageType, HEADER_LEN, MAGIC, MAX_PAYLOAD, VERSION};

struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }
    fn below(&mut self, bound: usize) -> usize {
        (self.next() % bound as u64) as usize
    }
    fn bytes(&mut self, len: usize) -> Vec<u8> {
        (0..len).map(|_| self.next() as u8).collect()
    }
}

#[test]
fn concatenated_stream_decodes_frame_by_frame() {
    let mut rng = Rng(0x5eed_0001_2026_1229);
    let types = MessageType::all();
    for _ in 0..128 {
        let count = 1 + rng.below(8);
        let mut frames = Vec::new();
        let mut stream = Vec::new();
        for _ in 0..count {
            let payload_len = rng.below(300);
            let frame = Frame::new(types[rng.below(types.len())], rng.bytes(payload_len)).unwrap();
            stream.extend_from_slice(&frame.encode());
            frames.push(frame);
        }
        // A partial next frame must remain unconsumed, not error the
        // frames before it nor be swallowed into the last one.
        let tail_len = rng.below(HEADER_LEN);
        let tail = rng.bytes(tail_len);
        let mut with_tail = stream.clone();
        with_tail.extend_from_slice(&tail);

        let mut offset = 0;
        for expected in &frames {
            let (decoded, consumed) = Frame::decode(&with_tail[offset..]).unwrap();
            assert_eq!(&decoded, expected);
            assert_eq!(consumed, expected.encoded_len());
            offset += consumed;
        }
        assert_eq!(offset, stream.len());
        assert_eq!(&with_tail[offset..], tail.as_slice());
        if tail_len > 0 {
            // The leftover alone is never a complete frame.
            assert!(Frame::decode(&with_tail[offset..]).is_err());
        }
    }
}

#[test]
fn structured_header_fields_are_classified_exactly() {
    let mut rng = Rng(0x5eed_0002_2026_1229);
    for _ in 0..1024 {
        // Valid magic, random version / type / declared length.
        let version = rng.next() as u8;
        let type_byte = rng.next() as u8;
        let declared = rng.next() as u32;
        let mut buf = Vec::new();
        buf.extend_from_slice(&MAGIC);
        buf.push(version);
        buf.push(type_byte);
        buf.extend_from_slice(&declared.to_be_bytes());
        // A short body: classification must come from the header
        // alone, before any CRC check.
        let body_len = rng.below(32);
        buf.extend_from_slice(&rng.bytes(body_len));

        let result = Frame::decode(&buf);
        if version != VERSION {
            assert_eq!(result, Err(Error::UnsupportedVersion(version)));
        } else if MessageType::from_byte(type_byte).is_err() {
            assert_eq!(result, Err(Error::UnknownMessageType(type_byte)));
        } else if declared as usize > MAX_PAYLOAD {
            assert_eq!(result, Err(Error::PayloadTooLarge(declared as usize)));
        } else {
            // Declared length fits the cap but the body is far too
            // short unless the declared payload is tiny; either way
            // the outcome is Incomplete with exact accounting, or a
            // CRC mismatch on a complete-enough buffer. Never a
            // panic, never a frame whose re-encode differs.
            match result {
                Err(Error::Incomplete { needed, have }) => {
                    assert_eq!(needed, HEADER_LEN + declared as usize + 4);
                    assert_eq!(have, buf.len());
                    assert!(needed > have);
                }
                Err(Error::CrcMismatch { .. }) => {
                    assert!(buf.len() >= HEADER_LEN + declared as usize + 4);
                }
                Ok((frame, consumed)) => {
                    assert_eq!(frame.encode(), buf[..consumed]);
                    assert_eq!(frame.payload_len(), declared as usize);
                }
                other => panic!("unexpected classification: {other:?}"),
            }
        }
    }
}

#[test]
fn bad_magic_is_reported_before_any_other_field() {
    let mut rng = Rng(0x5eed_0003_2026_1229);
    for _ in 0..512 {
        let mut buf = rng.bytes(HEADER_LEN + 16);
        // Force a wrong magic while every other field is arbitrary.
        buf[0] = MAGIC[0] ^ 0xff;
        buf[1] = MAGIC[1];
        assert_eq!(Frame::decode(&buf), Err(Error::BadMagic([buf[0], buf[1]])));
    }
}

#[test]
fn decode_exact_accepts_only_the_exact_frame() {
    let mut rng = Rng(0x5eed_0004_2026_1229);
    let types = MessageType::all();
    for _ in 0..256 {
        let payload_len = rng.below(200);
        let frame = Frame::new(types[rng.below(types.len())], rng.bytes(payload_len)).unwrap();
        let encoded = frame.encode();
        assert_eq!(Frame::decode_exact(&encoded).unwrap(), frame);
        // Any trailing bytes, however few, reject the whole buffer.
        for extra in 1..=4usize {
            let mut extended = encoded.clone();
            extended.extend_from_slice(&rng.bytes(extra));
            assert!(Frame::decode_exact(&extended).is_err());
        }
        // And any truncation rejects too.
        assert!(Frame::decode_exact(&encoded[..encoded.len() - 1]).is_err());
    }
}

#[test]
fn error_codes_and_incomplete_flag_stay_consistent_under_fuzz() {
    let mut rng = Rng(0x5eed_0005_2026_1229);
    for _ in 0..1024 {
        let len = rng.below(64);
        let mut buf = rng.bytes(len);
        // Bias half the inputs toward a plausible header so the
        // deeper classifications are reached, not only BadMagic.
        if len >= HEADER_LEN && rng.below(2) == 0 {
            buf[0] = MAGIC[0];
            buf[1] = MAGIC[1];
            buf[2] = VERSION;
            buf[3] = 1 + rng.below(6) as u8;
        }
        if let Err(error) = Frame::decode(&buf) {
            assert!((1..=6).contains(&error.code()), "{error:?}");
            assert_eq!(
                error.is_incomplete(),
                matches!(error, Error::Incomplete { .. })
            );
            // Display must never panic on fuzzed field values.
            assert!(!error.to_string().is_empty());
        }
    }
}
