//! wc-protocol: WhereverCode agent wire protocol.
//!
//! Frame layout (all integers big-endian):
//! ```text
//! offset  size  field
//! 0       2     magic "WC"
//! 2       1     version (currently 1)
//! 3       1     message type
//! 4       4     payload length (u32)
//! 8       N     payload
//! 8+N     4     CRC32 (IEEE) of bytes [0, 8+N)
//! ```

mod constants;
mod crc32;
mod decode;
mod encode;
mod error;
mod frame;
mod header;
mod message_type;

pub use constants::{
    CRC_LEN, HEADER_LEN, MAGIC, MAX_FRAME_LEN, MAX_PAYLOAD, MIN_FRAME_LEN, VERSION,
};
pub use crc32::crc32;
pub use error::Error;
pub use frame::Frame;
pub use message_type::MessageType;
