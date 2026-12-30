use crate::error::Error;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MessageType {
    Hello = 1,
    Task = 2,
    Progress = 3,
    Result = 4,
    Heartbeat = 5,
    Error = 6,
    /// Channel signaling (mention/wake). Append-only: existing
    /// values never move, so old peers reject this type explicitly
    /// as unknown instead of misreading it as another message.
    Signal = 7,
}

impl MessageType {
    /// Wire byte for this type (inverse of `from_byte`).
    pub fn to_byte(self) -> u8 {
        self as u8
    }

    /// Every known message type, in wire-byte order.
    pub fn all() -> [MessageType; 7] {
        [
            Self::Hello,
            Self::Task,
            Self::Progress,
            Self::Result,
            Self::Heartbeat,
            Self::Error,
            Self::Signal,
        ]
    }

    pub fn from_byte(b: u8) -> Result<Self, Error> {
        Ok(match b {
            1 => Self::Hello,
            2 => Self::Task,
            3 => Self::Progress,
            4 => Self::Result,
            5 => Self::Heartbeat,
            6 => Self::Error,
            7 => Self::Signal,
            other => return Err(Error::UnknownMessageType(other)),
        })
    }
}
