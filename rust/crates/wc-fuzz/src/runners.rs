use std::io::Cursor;

use wc_audit::{AuditLog, DecodeError};
use wc_protocol::Frame;
use wc_runtime::{
    decode_mention, decode_mention_frame_bytes, encode_mention, encode_mention_frame, FrameReader,
    PersistentGateway, PersistentHand, RuntimeError,
};
use wc_storage::{decode_envelope, encode_envelope, EnvelopeError, MemoryStore, Store};
use wc_task_server::{SnapshotError, TaskService};

use crate::types::Target;

/// Run one input against one target and return its outcome class.
///
/// `Err` means an invariant broke (accepted bytes did not
/// round-trip, accounting did not add up, ...). A parser panic
/// propagates; [`crate::fuzz`] catches it and reports a [`crate::Crash`].
pub fn run_once(target: Target, input: &[u8]) -> Result<u64, String> {
    match target {
        Target::ProtocolFrame => run_protocol_frame(input),
        Target::AuditLog => run_audit_log(input),
        Target::StorageEnvelope => run_storage_envelope(input),
        Target::Mention => run_mention(input),
        Target::FrameStream => run_frame_stream(input),
        Target::TaskSnapshot => run_task_snapshot(input),
        Target::SignalFrame => run_signal_frame(input),
        Target::HandRecord => run_hand_record(input),
        Target::GatewayRecord => run_gateway_record(input),
    }
}

fn class(parts: &[u64]) -> u64 {
    // FNV-1a over the class parts; only equality matters.
    let mut hash = 0xcbf2_9ce4_8422_2325u64;
    for part in parts {
        for byte in part.to_le_bytes() {
            hash ^= u64::from(byte);
            hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
        }
    }
    hash
}

fn len_bucket(len: usize) -> u64 {
    match len {
        0 => 0,
        1..=8 => 1,
        9..=64 => 2,
        65..=512 => 3,
        _ => 4,
    }
}

fn run_protocol_frame(input: &[u8]) -> Result<u64, String> {
    let exact = Frame::decode_exact(input);
    match Frame::decode(input) {
        Ok((frame, consumed)) => {
            if consumed == 0 || consumed > input.len() {
                return Err(format!("decode consumed {consumed} of {}", input.len()));
            }
            if frame.encode() != input[..consumed] {
                return Err("decoded frame does not re-encode to the consumed bytes".into());
            }
            if consumed == input.len() {
                if exact.as_ref() != Ok(&frame) {
                    return Err("decode_exact disagrees with decode on an exact frame".into());
                }
            } else if exact.is_ok() {
                return Err("decode_exact accepted trailing bytes".into());
            }
            Ok(class(&[
                1,
                u64::from(frame.message_type().to_byte()),
                len_bucket(frame.payload_len()),
                u64::from(consumed == input.len()),
            ]))
        }
        Err(error) => {
            if !(1..=7).contains(&error.code()) {
                return Err(format!("protocol error code out of range: {error:?}"));
            }
            if exact.is_ok() {
                return Err("decode_exact accepted what decode rejected".into());
            }
            Ok(class(&[
                2,
                u64::from(error.code()),
                len_bucket(input.len()),
            ]))
        }
    }
}

fn run_audit_log(input: &[u8]) -> Result<u64, String> {
    match AuditLog::from_bytes(input) {
        Ok(log) => {
            if log.to_bytes() != input {
                return Err("decoded audit log does not re-encode byte-for-byte".into());
            }
            let verify = match log.verify() {
                Ok(()) => 0,
                Err(seq) => {
                    if seq >= log.len() as u64 {
                        return Err(format!("verify reported seq {seq} past the log end"));
                    }
                    1
                }
            };
            Ok(class(&[1, len_bucket(log.len()), verify]))
        }
        Err(error) => {
            let code = match error {
                DecodeError::BadMagic => 1,
                DecodeError::Truncated => 2,
                DecodeError::TrailingBytes => 3,
                DecodeError::InvalidUtf8 => 4,
                _ => 5,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_storage_envelope(input: &[u8]) -> Result<u64, String> {
    match decode_envelope(input) {
        Ok(payload) => {
            if encode_envelope(payload) != input {
                return Err("decoded envelope does not re-encode byte-for-byte".into());
            }
            Ok(class(&[1, len_bucket(payload.len())]))
        }
        Err(error) => {
            let code = match error {
                EnvelopeError::BadMagic => 1,
                EnvelopeError::UnsupportedVersion(_) => 2,
                EnvelopeError::Truncated => 3,
                EnvelopeError::TrailingBytes => 4,
                EnvelopeError::ChecksumMismatch => 5,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_mention(input: &[u8]) -> Result<u64, String> {
    match decode_mention(input) {
        Ok(signal) => {
            if encode_mention(&signal) != input {
                return Err("decoded mention does not re-encode byte-for-byte".into());
            }
            Ok(class(&[1, len_bucket(signal.targets().len())]))
        }
        Err(error) => {
            let code = match error {
                RuntimeError::CorruptInbox(_) => 1,
                RuntimeError::Signal(_) => 2,
                _ => 3,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_frame_stream(input: &[u8]) -> Result<u64, String> {
    let mut reader = FrameReader::new(Cursor::new(input.to_vec()));
    let mut frames = 0usize;
    let mut frame_bytes = 0usize;
    // Every iteration must consume input, skip bytes, or finish;
    // the bound turns a hypothetical resync livelock into a crash
    // report instead of a hung fuzz run.
    for _ in 0..=input.len() + 1 {
        match reader.next_frame() {
            Ok(Some(frame)) => {
                let encoded = frame.encode();
                if !input
                    .windows(encoded.len())
                    .any(|w| w == encoded.as_slice())
                {
                    return Err("stream returned a frame that is not in the input".into());
                }
                frames += 1;
                frame_bytes += encoded.len();
            }
            Ok(None) => {
                let accounted = frame_bytes as u64 + reader.skipped_bytes();
                if accounted != input.len() as u64 {
                    return Err(format!(
                        "clean EOF accounted {accounted} of {} input bytes",
                        input.len()
                    ));
                }
                return Ok(class(&[1, len_bucket(frames), len_bucket(input.len())]));
            }
            Err(error) => {
                let accounted =
                    frame_bytes as u64 + reader.skipped_bytes() + reader.buffered_bytes() as u64;
                if accounted != input.len() as u64 {
                    return Err(format!(
                        "error EOF accounted {accounted} of {} input bytes",
                        input.len()
                    ));
                }
                let code = match error {
                    RuntimeError::TruncatedFrame { .. } => 1,
                    RuntimeError::Io(_) => 2,
                    RuntimeError::Protocol(_) => 3,
                    _ => 4,
                };
                return Ok(class(&[2, code, len_bucket(frames)]));
            }
        }
    }
    Err("frame stream did not terminate within the input bound".into())
}

fn run_task_snapshot(input: &[u8]) -> Result<u64, String> {
    match TaskService::from_snapshot_bytes(input) {
        Ok((service, generation)) => {
            if service.to_snapshot_bytes(generation) != input {
                return Err("decoded task snapshot does not re-encode byte-for-byte".into());
            }
            Ok(class(&[
                1,
                len_bucket(service.list_all().len()),
                len_bucket(service.events().len()),
            ]))
        }
        Err(error) => {
            let code = match error {
                SnapshotError::BadMagic => 1,
                SnapshotError::UnsupportedVersion(_) => 2,
                SnapshotError::Truncated => 3,
                SnapshotError::TrailingBytes => 4,
                SnapshotError::InvalidUtf8 => 5,
                SnapshotError::ChecksumMismatch => 6,
                SnapshotError::InvalidValue(_) => 7,
                _ => 8,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_signal_frame(input: &[u8]) -> Result<u64, String> {
    match decode_mention_frame_bytes(input) {
        Ok(decoded) => {
            let reencoded = encode_mention_frame(decoded.mention(), decoded.position().seq())
                .map_err(|error| format!("decoded signal frame does not re-encode: {error}"))?
                .encode();
            if reencoded != input {
                return Err("decoded signal frame does not re-encode byte-for-byte".into());
            }
            if decoded.position().channel_id() != decoded.mention().channel_id() {
                return Err("signal position channel differs from mention channel".into());
            }
            Ok(class(&[1, len_bucket(decoded.mention().targets().len())]))
        }
        Err(error) => {
            let code = match error {
                RuntimeError::Protocol(_) => 1,
                RuntimeError::UnexpectedMessageType { .. } => 2,
                RuntimeError::CorruptSignal(_) => 3,
                RuntimeError::Signal(_) => 4,
                _ => 5,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_hand_record(input: &[u8]) -> Result<u64, String> {
    // Feed the mutant as both slots: a valid record opens with
    // no repair writes, a corrupt one fails closed with both
    // slots byte-identical afterwards.
    let store = MemoryStore::new();
    store
        .put("runtime-hand", "primary", input.to_vec())
        .map_err(|error| format!("seed primary: {error}"))?;
    store
        .put("runtime-hand", "backup", input.to_vec())
        .map_err(|error| format!("seed backup: {error}"))?;
    match PersistentHand::open(store) {
        Ok(hand) => {
            if !hand.engine().verify_audit() {
                return Err("opened hand audit does not verify".into());
            }
            if hand.generation() == 0 {
                return Err("opened hand record has generation zero".into());
            }
            let stopped = hand.is_stopped();
            let store = hand.into_store();
            for key in ["primary", "backup"] {
                let slot = store
                    .get("runtime-hand", key)
                    .map_err(|error| format!("read {key}: {error}"))?;
                if slot.as_deref() != Some(input) {
                    return Err(format!("valid hand record rewrote {key} slot"));
                }
            }
            Ok(class(&[1, u64::from(stopped)]))
        }
        Err(error) => {
            let code = match error {
                RuntimeError::CorruptHand(_) => 1,
                RuntimeError::CorruptHandSlots { .. } => 2,
                _ => 3,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

fn run_gateway_record(input: &[u8]) -> Result<u64, String> {
    // Feed the mutant as both slots: a valid record opens with
    // no repair writes and decides; a corrupt one fails closed
    // with both slots byte-identical afterwards.
    let store = MemoryStore::new();
    store
        .put("runtime-gateway", "primary", input.to_vec())
        .map_err(|error| format!("seed primary: {error}"))?;
    store
        .put("runtime-gateway", "backup", input.to_vec())
        .map_err(|error| format!("seed backup: {error}"))?;
    match PersistentGateway::open(store) {
        Ok(gateway) => {
            if gateway.generation() == 0 {
                return Err("opened gateway record has generation zero".into());
            }
            let rules = gateway.user_rules().len();
            let nodes = gateway.subscription().map(|g| g.nodes().len()).unwrap_or(0);
            gateway
                .decide("mail.google.com")
                .map_err(|error| format!("opened gateway cannot decide: {error}"))?;
            let store = gateway.into_store();
            for key in ["primary", "backup"] {
                let slot = store
                    .get("runtime-gateway", key)
                    .map_err(|error| format!("read {key}: {error}"))?;
                if slot.as_deref() != Some(input) {
                    return Err(format!("valid gateway record rewrote {key} slot"));
                }
            }
            Ok(class(&[1, len_bucket(rules), len_bucket(nodes)]))
        }
        Err(error) => {
            let code = match error {
                RuntimeError::CorruptGateway(_) => 1,
                RuntimeError::CorruptGatewaySlots { .. } => 2,
                _ => 3,
            };
            Ok(class(&[2, code, len_bucket(input.len())]))
        }
    }
}

/// Deterministic PRNG (xorshift64*), same family as the seeded
/// property suites: a seed fully determines a run.
#[derive(Debug, Clone)]
