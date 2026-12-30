use std::error::Error;
use std::fmt;
use std::io;

/// 存储层错误类型。
#[derive(Debug)]
#[non_exhaustive]
pub enum StorageError {
    /// 键或命名空间不合法（空、含控制字符、含路径分隔符或过长）。
    KeyInvalid(String),
    /// 底层 IO 错误。
    Io(io::Error),
}

impl fmt::Display for StorageError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            StorageError::KeyInvalid(k) => write!(f, "invalid key: {:?}", k),
            StorageError::Io(e) => write!(f, "io error: {}", e),
        }
    }
}

impl Error for StorageError {
    fn source(&self) -> Option<&(dyn Error + 'static)> {
        match self {
            StorageError::Io(e) => Some(e),
            _ => None,
        }
    }
}

impl From<io::Error> for StorageError {
    fn from(e: io::Error) -> Self {
        StorageError::Io(e)
    }
}
