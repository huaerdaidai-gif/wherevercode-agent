# wc-protocol

WhereverCode agent wire protocol crate: framed messages
(magic + version + type + length + payload + CRC32) with
stream-friendly decoding that reports bytes consumed and
distinguishes incomplete input from corruption.

No external dependencies. Run tests with `cargo test`.
