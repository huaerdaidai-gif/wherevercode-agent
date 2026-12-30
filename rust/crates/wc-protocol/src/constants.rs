pub const MAGIC: [u8; 2] = *b"WC";
pub const VERSION: u8 = 1;
pub const HEADER_LEN: usize = 8;
pub const CRC_LEN: usize = 4;
/// Reject payloads larger than 16 MiB before allocating.
pub const MAX_PAYLOAD: usize = 16 * 1024 * 1024;
/// Smallest legal frame: header + empty payload + CRC.
pub const MIN_FRAME_LEN: usize = HEADER_LEN + CRC_LEN;
/// Largest legal frame: header + `MAX_PAYLOAD` + CRC.
pub const MAX_FRAME_LEN: usize = HEADER_LEN + MAX_PAYLOAD + CRC_LEN;
