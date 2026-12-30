//! Deterministic property tests for wc-protocol (seeded PRNG, no
//! external fuzz/property dependency): frame round-trips over random
//! payloads, and mutated/truncated frames never panic and never
//! decode to a different frame than the bytes encode.

use wc_protocol::{Frame, MessageType};

struct Rng(u64);

impl Rng {
    fn next(&mut self) -> u64 {
        // xorshift64*; fixed seed keeps failures reproducible.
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
fn random_frames_round_trip() {
    let mut rng = Rng(0x1234_5678_9abc_def1);
    let types = MessageType::all();
    for _ in 0..512 {
        let message_type = types[rng.below(types.len())];
        let payload_len = rng.below(1025);
        let payload = rng.bytes(payload_len);
        let frame = Frame::new(message_type, payload).unwrap();
        let encoded = frame.encode();
        assert_eq!(encoded.len(), frame.encoded_len());
        let (decoded, consumed) = Frame::decode(&encoded).unwrap();
        assert_eq!(decoded, frame);
        assert_eq!(consumed, encoded.len());
        // Trailing bytes belong to the next frame, never consumed.
        let mut with_trailing = encoded.clone();
        with_trailing.extend_from_slice(&rng.bytes(17));
        let (decoded, consumed) = Frame::decode(&with_trailing).unwrap();
        assert_eq!(decoded, frame);
        assert_eq!(consumed, encoded.len());
    }
}

#[test]
fn mutated_frames_never_panic_or_silently_change() {
    let mut rng = Rng(0x0fed_cba9_8765_4321);
    for _ in 0..512 {
        let payload_len = rng.below(129);
        let frame = Frame::new(MessageType::Task, rng.bytes(payload_len)).unwrap();
        let mut mutated = frame.encode();
        let pos = rng.below(mutated.len());
        mutated[pos] ^= 1 << rng.below(8);
        // Any single-bit flip must be caught (magic/version/type/
        // length/CRC), never decode as a different valid frame.
        assert!(Frame::decode(&mutated).is_err(), "flip at {pos} accepted");
    }
}

#[test]
fn truncated_frames_are_always_rejected() {
    let mut rng = Rng(0x5555_aaaa_3333_cccc);
    for _ in 0..128 {
        let payload_len = rng.below(65);
        let frame = Frame::new(MessageType::Progress, rng.bytes(payload_len)).unwrap();
        let encoded = frame.encode();
        for cut in 0..encoded.len() {
            assert!(Frame::decode(&encoded[..cut]).is_err(), "cut {cut}");
        }
    }
}

#[test]
fn random_garbage_never_panics() {
    let mut rng = Rng(0x9999_1111_7777_2222);
    for _ in 0..512 {
        let len = rng.below(256);
        let garbage = rng.bytes(len);
        if let Ok((frame, consumed)) = Frame::decode(&garbage) {
            // The only acceptable success is a byte-exact re-encode.
            assert_eq!(frame.encode(), garbage[..consumed]);
        }
    }
}
