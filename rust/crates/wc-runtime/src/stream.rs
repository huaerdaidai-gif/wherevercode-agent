use std::io::{self, Read, Write};

use wc_protocol::{Error as ProtocolError, Frame, MAGIC};

use crate::RuntimeError;

const READ_CHUNK: usize = 8192;

/// Reads `wc-protocol` frames from a byte stream, reassembling
/// partial reads and resynchronising past corrupt bytes.
pub struct FrameReader<R: Read> {
    inner: R,
    buf: Vec<u8>,
    eof: bool,
    skipped: u64,
}

impl<R: Read> FrameReader<R> {
    pub fn new(inner: R) -> Self {
        Self {
            inner,
            buf: Vec::new(),
            eof: false,
            skipped: 0,
        }
    }

    /// Total corrupt/garbage bytes skipped by resync so far.
    pub fn skipped_bytes(&self) -> u64 {
        self.skipped
    }

    /// Bytes currently buffered (a partial frame, or bytes kept
    /// after an IO error for a retry).
    pub fn buffered_bytes(&self) -> usize {
        self.buf.len()
    }

    pub fn into_inner(self) -> R {
        self.inner
    }

    /// Next valid frame, `Ok(None)` on clean EOF at a frame
    /// boundary. Corrupt bytes before the next valid frame are
    /// skipped and counted, not returned as an error. EOF in the
    /// middle of a frame is [`RuntimeError::TruncatedFrame`]; an IO
    /// error keeps the buffered bytes so the call can be retried.
    ///
    /// An incomplete header is ambiguous while the stream is open:
    /// it may be a genuine large frame whose payload happens to
    /// contain a complete frame, so the reader keeps waiting for
    /// the declared bytes instead of guessing. At EOF that
    /// ambiguity is gone — if the declared frame never completed
    /// but a later offset holds a complete valid frame, the
    /// incomplete prefix is treated as corrupt, skipped, and the
    /// valid frame is returned. Only when no later complete frame
    /// exists does EOF surface `TruncatedFrame`.
    pub fn next_frame(&mut self) -> Result<Option<Frame>, RuntimeError> {
        loop {
            if !self.buf.is_empty() {
                match Frame::decode(&self.buf) {
                    Ok((frame, consumed)) => {
                        self.buf.drain(..consumed);
                        return Ok(Some(frame));
                    }
                    Err(ProtocolError::Incomplete { needed, have }) => {
                        if self.eof {
                            // Deterministic EOF resync: a false
                            // header declaring more bytes than ever
                            // arrived must not swallow a complete
                            // valid frame buffered after it. Scan
                            // later magic offsets in order and take
                            // the first that decodes as a whole
                            // frame; incomplete or corrupt
                            // candidates are passed over.
                            if let Some(at) = find_complete_frame(&self.buf) {
                                self.skipped += at as u64;
                                self.buf.drain(..at);
                                continue;
                            }
                            // A lone trailing magic byte or other
                            // short garbage at EOF is corruption,
                            // not a truncated frame, when it cannot
                            // even be a frame header start.
                            if self.buf.starts_with(&MAGIC) || self.buf == [MAGIC[0]] {
                                return Err(RuntimeError::TruncatedFrame { needed, have });
                            }
                            self.skipped += self.buf.len() as u64;
                            self.buf.clear();
                            return Ok(None);
                        }
                    }
                    Err(_) => {
                        // Corrupt: resync on the next magic after
                        // offset 0. A false magic inside a corrupt
                        // payload simply fails decode again and the
                        // scan continues past it.
                        match find_magic(&self.buf[1..]) {
                            Some(at) => {
                                let drain = at + 1;
                                self.skipped += drain as u64;
                                self.buf.drain(..drain);
                                continue;
                            }
                            None => {
                                if self.eof {
                                    self.skipped += self.buf.len() as u64;
                                    self.buf.clear();
                                    return Ok(None);
                                }
                                // Keep a possible split magic: a
                                // trailing 'W' may pair with the
                                // next chunk's first byte.
                                let keep = usize::from(self.buf.last() == Some(&MAGIC[0]));
                                let drain = self.buf.len() - keep;
                                self.skipped += drain as u64;
                                self.buf.drain(..drain);
                            }
                        }
                    }
                }
            } else if self.eof {
                return Ok(None);
            }
            let mut chunk = [0u8; READ_CHUNK];
            match self.inner.read(&mut chunk) {
                Ok(0) => self.eof = true,
                Ok(n) => self.buf.extend_from_slice(&chunk[..n]),
                Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
                Err(e) => return Err(RuntimeError::Io(e)),
            }
        }
    }
}

fn find_magic(bytes: &[u8]) -> Option<usize> {
    bytes.windows(2).position(|w| w == MAGIC)
}

/// First offset after 0 where a complete valid frame starts.
fn find_complete_frame(bytes: &[u8]) -> Option<usize> {
    let mut from = 1;
    while let Some(rel) = find_magic(&bytes[from..]) {
        let at = from + rel;
        if Frame::decode(&bytes[at..]).is_ok() {
            return Some(at);
        }
        from = at + 1;
    }
    None
}

/// Writes `wc-protocol` frames to a byte stream, flushing each one
/// so a wake signal is never left sitting in a buffer.
pub struct FrameWriter<W: Write> {
    inner: W,
}

impl<W: Write> FrameWriter<W> {
    pub fn new(inner: W) -> Self {
        Self { inner }
    }

    pub fn write_frame(&mut self, frame: &Frame) -> Result<(), RuntimeError> {
        self.inner.write_all(&frame.encode())?;
        self.inner.flush()?;
        Ok(())
    }

    pub fn into_inner(self) -> W {
        self.inner
    }

    /// Borrow the underlying writer (e.g. to shut down a
    /// socket without consuming the frame writer).
    pub fn inner_ref(&self) -> &W {
        &self.inner
    }
}

impl<R: Read> std::fmt::Debug for FrameReader<R> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FrameReader")
            .field("buffered_bytes", &self.buf.len())
            .field("eof", &self.eof)
            .field("skipped_bytes", &self.skipped)
            .finish_non_exhaustive()
    }
}

impl<W: Write> std::fmt::Debug for FrameWriter<W> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("FrameWriter").finish_non_exhaustive()
    }
}
