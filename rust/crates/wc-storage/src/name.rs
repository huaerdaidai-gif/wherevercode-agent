use crate::StorageError;

/// 单段名称（命名空间或键）最大字节数。
///
/// 名称以 hex 编码落盘，编码后长度为原字节数的 2 倍。为保证编码后
/// 组件不超过常见文件系统 `NAME_MAX = 255` 并留余量，原名称上限
/// 取 125 字节（125 * 2 = 250 <= 255）。命名空间与键统一此上限，
/// 保证 `MemoryStore` 与 `FileStore` 接受的名称集合一致。
pub(crate) const MAX_NAME_LEN: usize = 125;

/// 校验并编码命名空间/键名：hex 编码，防止路径穿越等安全问题。
pub(crate) fn encode_name(name: &str) -> Result<String, StorageError> {
    validate_name(name)?;
    Ok(name.bytes().map(|b| format!("{:02x}", b)).collect())
}

/// 校验单段名称：非空、长度受限、无控制字符、无路径分隔符与点号特例。
pub(crate) fn validate_name(name: &str) -> Result<(), StorageError> {
    if name.is_empty() {
        return Err(StorageError::KeyInvalid(name.to_string()));
    }
    if name.len() > MAX_NAME_LEN {
        return Err(StorageError::KeyInvalid(name.to_string()));
    }
    if name.chars().any(|c| c.is_control()) {
        return Err(StorageError::KeyInvalid(name.to_string()));
    }
    // 显式拒绝路径相关字符，双保险（hex 编码本身已消除穿越风险）。
    if name.contains('/') || name.contains('\\') || name == "." || name == ".." {
        return Err(StorageError::KeyInvalid(name.to_string()));
    }
    Ok(())
}

/// hex 解码（内部使用，输入来自我们自己编码的文件名）。
pub(crate) fn decode_name(encoded: &str) -> Option<String> {
    if !encoded.len().is_multiple_of(2) {
        return None;
    }
    let bytes = encoded.as_bytes();
    let mut out = Vec::with_capacity(encoded.len() / 2);
    for i in (0..bytes.len()).step_by(2) {
        let hi = (bytes[i] as char).to_digit(16)?;
        let lo = (bytes[i + 1] as char).to_digit(16)?;
        out.push((hi * 16 + lo) as u8);
    }
    String::from_utf8(out).ok()
}
