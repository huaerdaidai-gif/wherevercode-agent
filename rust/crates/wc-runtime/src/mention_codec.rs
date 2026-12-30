use wc_channel::{MentionSignal, MAX_ID_LEN, MAX_MENTION_TARGETS};

use crate::RuntimeError;

/// Magic of the frozen mention byte layout, version 1.
pub const MENTION_MAGIC: &[u8; 4] = b"WCM1";

/// Encode a mention in the frozen `WCM1` layout:
/// magic, `sent_at_ms` (u64 LE), then `channel_id`, `message_id`,
/// `from_seat` as u32 LE length + UTF-8, then target count
/// (u32 LE) and each target the same way. Golden vectors in
/// `tests/golden.rs` pin this layout for migration.
pub fn encode_mention(mention: &MentionSignal) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(MENTION_MAGIC);
    out.extend_from_slice(&mention.sent_at_ms().to_le_bytes());
    for field in [
        mention.channel_id(),
        mention.message_id(),
        mention.from_seat(),
    ] {
        put_str(&mut out, field);
    }
    out.extend_from_slice(&(mention.targets().len() as u32).to_le_bytes());
    for target in mention.targets() {
        put_str(&mut out, target);
    }
    out
}

fn put_str(out: &mut Vec<u8>, value: &str) {
    out.extend_from_slice(&(value.len() as u32).to_le_bytes());
    out.extend_from_slice(value.as_bytes());
}

/// Strict inverse of [`encode_mention`]: bad magic, truncation,
/// trailing bytes, invalid UTF-8, oversized fields and any value
/// [`MentionSignal::new`] rejects are all errors, never a
/// partially-built signal.
pub fn decode_mention(bytes: &[u8]) -> Result<MentionSignal, RuntimeError> {
    let mut cur = Cursor { bytes, pos: 0 };
    if cur.take(4)? != MENTION_MAGIC {
        return Err(RuntimeError::CorruptInbox("bad mention magic"));
    }
    let sent_at_ms = cur.u64()?;
    let channel_id = cur.string()?;
    let message_id = cur.string()?;
    let from_seat = cur.string()?;
    let count = cur.u32()? as usize;
    if count > MAX_MENTION_TARGETS {
        return Err(RuntimeError::CorruptInbox("too many mention targets"));
    }
    let mut targets = Vec::with_capacity(count);
    for _ in 0..count {
        targets.push(cur.string()?);
    }
    if cur.pos != bytes.len() {
        return Err(RuntimeError::CorruptInbox("trailing bytes after mention"));
    }
    Ok(MentionSignal::new(
        channel_id, message_id, from_seat, targets, sent_at_ms,
    )?)
}

pub(crate) struct Cursor<'a> {
    pub(crate) bytes: &'a [u8],
    pub(crate) pos: usize,
}

impl Cursor<'_> {
    pub(crate) fn take(&mut self, n: usize) -> Result<&[u8], RuntimeError> {
        let end = self
            .pos
            .checked_add(n)
            .ok_or(RuntimeError::CorruptInbox("length overflow"))?;
        let slice = self
            .bytes
            .get(self.pos..end)
            .ok_or(RuntimeError::CorruptInbox("truncated record"))?;
        self.pos = end;
        Ok(slice)
    }
    pub(crate) fn u32(&mut self) -> Result<u32, RuntimeError> {
        let b = self.take(4)?;
        Ok(u32::from_le_bytes(b.try_into().expect("4 bytes")))
    }
    pub(crate) fn u64(&mut self) -> Result<u64, RuntimeError> {
        let b = self.take(8)?;
        Ok(u64::from_le_bytes(b.try_into().expect("8 bytes")))
    }
    /// One u32-LE-length-prefixed UTF-8 identifier, capped at
    /// [`MAX_ID_LEN`] before allocating.
    pub(crate) fn string(&mut self) -> Result<String, RuntimeError> {
        let len = self.u32()? as usize;
        if len > MAX_ID_LEN {
            return Err(RuntimeError::CorruptInbox("identifier too long"));
        }
        let b = self.take(len)?;
        String::from_utf8(b.to_vec())
            .map_err(|_| RuntimeError::CorruptInbox("invalid UTF-8 in record"))
    }
}
