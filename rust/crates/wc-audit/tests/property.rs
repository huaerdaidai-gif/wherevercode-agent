//! Deterministic property tests for wc-audit (seeded PRNG, no
//! external fuzz/property dependency): random chains verify and
//! round-trip through `to_bytes`/`from_bytes`, and any single-byte
//! tamper of the serialized form is detected by parse, verify, or
//! checkpoint — never silently accepted as the original log.

use wc_audit::AuditLog;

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
    fn text(&mut self) -> String {
        let len = self.below(24);
        (0..len)
            .map(|_| (b'a' + (self.next() % 26) as u8) as char)
            .collect()
    }
}

fn random_log(rng: &mut Rng, entries: usize) -> AuditLog {
    let mut log = AuditLog::new();
    for i in 0..entries {
        log.append(
            1_700_000_000_000 + i as u64 * 1000,
            rng.text(),
            rng.text(),
            rng.text(),
        );
    }
    log
}

#[test]
fn random_chains_verify_and_round_trip() {
    let mut rng = Rng(0x2468_ace0_1357_9bdf);
    for entries in [0usize, 1, 2, 7, 64] {
        let log = random_log(&mut rng, entries);
        assert_eq!(log.verify(), Ok(()));
        assert_eq!(log.verify_checkpoint(log.len(), log.head_hash()), Ok(()));
        let parsed = AuditLog::from_bytes(&log.to_bytes()).unwrap();
        assert_eq!(parsed, log);
        assert_eq!(parsed.verify(), Ok(()));
    }
}

#[test]
fn single_byte_tamper_is_always_detected() {
    let mut rng = Rng(0x1357_9bdf_2468_ace0);
    let log = random_log(&mut rng, 8);
    let bytes = log.to_bytes();
    for pos in 0..bytes.len() {
        let mut tampered = bytes.clone();
        tampered[pos] ^= 0xff;
        let accepted = AuditLog::from_bytes(&tampered)
            .map(|parsed| {
                parsed.verify().is_ok()
                    && parsed.verify_checkpoint(log.len(), log.head_hash()).is_ok()
            })
            .unwrap_or(false);
        assert!(!accepted, "tamper at byte {pos} accepted");
    }
}

#[test]
fn truncated_serialization_is_rejected() {
    let mut rng = Rng(0x7777_3333_cccc_5555);
    let log = random_log(&mut rng, 4);
    let bytes = log.to_bytes();
    for cut in 0..bytes.len() {
        assert!(AuditLog::from_bytes(&bytes[..cut]).is_err(), "cut {cut}");
    }
    let mut extended = bytes.clone();
    extended.push(0);
    assert!(AuditLog::from_bytes(&extended).is_err());
}
