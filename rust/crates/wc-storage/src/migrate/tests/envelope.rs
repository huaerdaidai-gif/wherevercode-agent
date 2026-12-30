use super::super::*;
use super::hex;

#[test]
fn golden_envelope_bytes() {
    // Pinned format contract, computed independently of this
    // crate (FNV-1a 64 reference over magic + length + payload).
    assert_eq!(
        hex(&encode_envelope(b"")),
        "5743533100000000000000003f35d14ba97b7ff8"
    );
    assert_eq!(
        hex(&encode_envelope(b"hello")),
        "574353310500000000000000b25a0541ed29f29668656c6c6f"
    );
    assert_eq!(
        hex(&encode_envelope(b"\x00\xffWCS1")),
        "574353310600000000000000da9e006e482d996e00ff57435331"
    );
    for payload in [&b""[..], b"hello", b"\x00\xffWCS1"] {
        assert_eq!(decode_envelope(&encode_envelope(payload)).unwrap(), payload);
    }
}

#[test]
fn decode_rejects_every_corruption_shape() {
    assert_eq!(decode_envelope(b""), Err(EnvelopeError::BadMagic));
    assert_eq!(decode_envelope(b"WCS"), Err(EnvelopeError::BadMagic));
    assert_eq!(decode_envelope(b"WCSx...."), Err(EnvelopeError::BadMagic));
    assert_eq!(decode_envelope(b"XXXX"), Err(EnvelopeError::BadMagic));
    // A future version is named, not misread as legacy or v1.
    let mut future = encode_envelope(b"hello");
    future[3] = b'2';
    assert_eq!(
        decode_envelope(&future),
        Err(EnvelopeError::UnsupportedVersion(2))
    );
    let good = encode_envelope(b"hello");
    assert_eq!(
        decode_envelope(&good[..good.len() - 1]),
        Err(EnvelopeError::Truncated)
    );
    assert_eq!(decode_envelope(b"WCS1"), Err(EnvelopeError::Truncated));
    let mut trailing = good.clone();
    trailing.push(0);
    assert_eq!(
        decode_envelope(&trailing),
        Err(EnvelopeError::TrailingBytes)
    );
    let mut flipped = good.clone();
    let last = flipped.len() - 1;
    flipped[last] ^= 0xff;
    assert_eq!(
        decode_envelope(&flipped),
        Err(EnvelopeError::ChecksumMismatch)
    );
    // A tampered length field is caught by the checksum even
    // when it still fits the buffer.
    let mut shrunk = good;
    shrunk[4] = 4;
    assert_eq!(
        decode_envelope(&shrunk[..shrunk.len() - 1]),
        Err(EnvelopeError::ChecksumMismatch)
    );
}

#[test]
fn migration_error_is_std_error_with_display() {
    let err: Box<dyn std::error::Error> = Box::new(MigrationError::Envelope {
        key: "k".to_string(),
        error: EnvelopeError::ChecksumMismatch,
    });
    assert_eq!(
        err.to_string(),
        "invalid envelope at key \"k\": storage envelope checksum mismatch"
    );
    assert!(err.source().is_some());
    assert_eq!(
        EnvelopeError::UnsupportedVersion(2).to_string(),
        "unsupported storage envelope version: 2"
    );
}
