//! 内置域名表：广告拦截 / 国外节点 / 国内直连。

pub(crate) static BUILTIN_AD: &[&str] =
    &["doubleclick.net", "ad.google.com", "baidu.hm", "cnzz.com"];
pub(crate) static BUILTIN_FOREIGN: &[&str] =
    &["google.com", "youtube.com", "github.com", "facebook.com"];
pub(crate) static BUILTIN_CN: &[&str] = &["baidu.com", "cn", "taobao.com", "qq.com"];
