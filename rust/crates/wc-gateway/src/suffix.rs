//! 域名后缀规范化与边界匹配（匹配、去重、校验共用同一规范化）。

/// 规范化规则后缀：去掉前导点并小写。
/// 校验层接受 ".google.com" 形式，故匹配、去重、展示都必须先规范化，
/// 否则带前导点的后缀永远匹配不上 host。
pub(crate) fn normalize_suffix(suffix: &str) -> String {
    suffix.trim().trim_start_matches('.').to_lowercase()
}

/// 按后缀边界匹配域名：host == suffix 或 host 以 "." + suffix 结尾
pub(crate) fn suffix_matches(host: &str, suffix: &str) -> bool {
    let host = host.to_lowercase();
    let suffix = normalize_suffix(suffix);
    if suffix.is_empty() {
        return false;
    }
    if host == suffix {
        return true;
    }
    host.ends_with(&format!(".{}", suffix))
}
