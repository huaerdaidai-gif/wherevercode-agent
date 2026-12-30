use std::collections::HashSet;
use std::panic::{catch_unwind, AssertUnwindSafe};

use crate::runners::run_once;
use crate::seeds::seeds;
use crate::types::{Crash, FuzzConfig, FuzzReport, Target, MAX_POOL};

/// Deterministic PRNG (xorshift64*), same family as the seeded
/// property suites: a seed fully determines a run.
#[derive(Debug, Clone)]

struct Rng(u64);

impl Rng {
    fn new(seed: u64) -> Self {
        // Zero is a fixed point for xorshift; remap it.
        Self(if seed == 0 {
            0x9e37_79b9_7f4a_7c15
        } else {
            seed
        })
    }

    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }

    fn below(&mut self, bound: usize) -> usize {
        if bound == 0 {
            0
        } else {
            (self.next() % bound as u64) as usize
        }
    }

    fn byte(&mut self) -> u8 {
        self.next() as u8
    }
}

/// Dictionary tokens spliced into mutants: the magics and length
/// shapes every target parser keys on.
const DICTIONARY: &[&[u8]] = &[
    b"WC",
    b"WCA1",
    b"WCM1",
    b"WCS1",
    b"WCS9",
    b"WCT1",
    b"WCT9",
    b"WCH1",
    b"WCH9",
    b"WCG1",
    b"WCG9",
    &[0, 0, 0, 0],
    &[0xff, 0xff, 0xff, 0xff],
    &[1, 0, 0, 0, 0, 0, 0, 0],
    b"chan-1",
    b"chatgpt",
];

fn mutate(rng: &mut Rng, base: &[u8], donor: &[u8], max_len: usize) -> Vec<u8> {
    let mut out = base.to_vec();
    let ops = 1 + rng.below(8);
    for _ in 0..ops {
        match rng.below(10) {
            0 if !out.is_empty() => {
                let at = rng.below(out.len());
                out[at] ^= 1 << rng.below(8);
            }
            1 if !out.is_empty() => {
                let at = rng.below(out.len());
                out[at] = rng.byte();
            }
            2 if !out.is_empty() => {
                let at = rng.below(out.len());
                out[at] = out[at].wrapping_add(1 + rng.byte() % 32);
            }
            3 if out.len() > 1 => {
                let keep = rng.below(out.len());
                out.truncate(keep);
            }
            4 => {
                let extra = 1 + rng.below(32);
                for _ in 0..extra {
                    out.push(rng.byte());
                }
            }
            5 if out.len() > 1 => {
                let at = rng.below(out.len());
                let span = 1 + rng.below(out.len() - at);
                out.drain(at..at + span);
            }
            6 if !out.is_empty() => {
                let at = rng.below(out.len());
                let span = 1 + rng.below(out.len() - at);
                let slice: Vec<u8> = out[at..at + span].to_vec();
                let insert_at = rng.below(out.len() + 1);
                for (offset, byte) in slice.into_iter().enumerate() {
                    out.insert(insert_at + offset, byte);
                }
            }
            7 if !donor.is_empty() => {
                let at = rng.below(donor.len());
                let span = 1 + rng.below(donor.len() - at);
                let insert_at = rng.below(out.len() + 1);
                for (offset, byte) in donor[at..at + span].iter().enumerate() {
                    out.insert(insert_at + offset, *byte);
                }
            }
            8 => {
                let token = DICTIONARY[rng.below(DICTIONARY.len())];
                let insert_at = rng.below(out.len() + 1);
                for (offset, byte) in token.iter().enumerate() {
                    out.insert(insert_at + offset, *byte);
                }
            }
            _ if out.len() >= 4 => {
                // Stomp a 4-byte field with an extreme length shape.
                let at = rng.below(out.len() - 3);
                let value = [0u32, 1, 64, u32::MAX][rng.below(4)];
                let bytes = if rng.below(2) == 0 {
                    value.to_be_bytes()
                } else {
                    value.to_le_bytes()
                };
                out[at..at + 4].copy_from_slice(&bytes);
            }
            _ => {}
        }
        if out.len() > max_len {
            out.truncate(max_len);
        }
    }
    out
}

fn run_guarded(target: Target, input: &[u8]) -> Result<u64, Crash> {
    match catch_unwind(AssertUnwindSafe(|| run_once(target, input))) {
        Ok(Ok(class)) => Ok(class),
        Ok(Err(reason)) => Err(Crash {
            target,
            input: input.to_vec(),
            reason,
        }),
        Err(payload) => {
            let reason = if let Some(text) = payload.downcast_ref::<&str>() {
                format!("parser panicked: {text}")
            } else if let Some(text) = payload.downcast_ref::<String>() {
                format!("parser panicked: {text}")
            } else {
                "parser panicked (non-string payload)".to_owned()
            };
            Err(Crash {
                target,
                input: input.to_vec(),
                reason,
            })
        }
    }
}

/// Replay `extra_corpus` (regression artifacts), then fuzz one
/// target for `config.iterations` mutants. Deterministic for a
/// given seed and corpus.
pub fn fuzz(
    target: Target,
    config: FuzzConfig,
    extra_corpus: &[Vec<u8>],
) -> Result<FuzzReport, Crash> {
    let max_len = config.max_len.max(1);
    let mut pool: Vec<Vec<u8>> = Vec::new();
    let mut seen: HashSet<u64> = HashSet::new();
    for seed_input in seeds(target)
        .into_iter()
        .chain(extra_corpus.iter().cloned())
    {
        let mut input = seed_input;
        input.truncate(max_len);
        let class = run_guarded(target, &input)?;
        seen.insert(class);
        if !pool.contains(&input) {
            pool.push(input);
        }
    }
    let mut rng = Rng::new(config.seed ^ (target.name().len() as u64));
    for _ in 0..config.iterations {
        let base = pool[rng.below(pool.len())].clone();
        let donor = pool[rng.below(pool.len())].clone();
        let mutant = mutate(&mut rng, &base, &donor, max_len);
        let class = run_guarded(target, &mutant)?;
        if seen.insert(class) && pool.len() < MAX_POOL && !pool.contains(&mutant) {
            pool.push(mutant);
        }
    }
    Ok(FuzzReport {
        target,
        seed: config.seed,
        iterations: config.iterations,
        distinct_classes: seen.len(),
        pool_len: pool.len(),
    })
}

/// Decode a `.hex` corpus file (whitespace ignored). Corpus
/// seeds are committed as hex text so they survive text-only
/// review and transport; crash artifacts are raw `.bin`.
pub fn decode_hex(text: &str) -> Result<Vec<u8>, String> {
    let digits: Vec<u8> = text.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
    if !digits.len().is_multiple_of(2) {
        return Err("hex corpus has an odd number of digits".into());
    }
    let mut out = Vec::with_capacity(digits.len() / 2);
    for pair in digits.chunks_exact(2) {
        let hi = hex_value(pair[0])?;
        let lo = hex_value(pair[1])?;
        out.push((hi << 4) | lo);
    }
    Ok(out)
}

fn hex_value(byte: u8) -> Result<u8, String> {
    match byte {
        b'0'..=b'9' => Ok(byte - b'0'),
        b'a'..=b'f' => Ok(byte - b'a' + 10),
        b'A'..=b'F' => Ok(byte - b'A' + 10),
        _ => Err(format!("invalid hex digit: {}", byte as char)),
    }
}
