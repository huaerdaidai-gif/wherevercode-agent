/// Largest input the harness will feed a parser by default.
/// Mutants are truncated to this bound so a run stays fast and a
/// crash artifact stays small enough to commit as a regression.
pub const DEFAULT_MAX_LEN: usize = 1024;
/// Corpus pool cap: novel-outcome mutants are retained up to this
/// many entries, after which the pool stops growing (existing
/// entries keep being mutated).
pub const MAX_POOL: usize = 512;

/// One fuzzable byte parser, with the invariants its accepted
/// inputs must satisfy.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Target {
    /// `wc-protocol` frame decode (`decode` + `decode_exact`).
    ProtocolFrame,
    /// `wc-audit` `WCA1` log decode.
    AuditLog,
    /// `wc-storage` `WCS1` envelope decode.
    StorageEnvelope,
    /// `wc-runtime` `WCM1` mention decode.
    Mention,
    /// `wc-runtime` frame-stream reader with corrupt-byte resync.
    FrameStream,
    /// `wc-task-server` `WCT1` whole-ledger snapshot decode.
    TaskSnapshot,
    /// `wc-runtime` signal frame decode (protocol frame +
    /// sequence prefix + `WCM1` mention record).
    SignalFrame,
    /// `wc-runtime` `WCH1` persistent-hand record decode, via
    /// `PersistentHand::open` slot arbitration.
    HandRecord,
    /// `wc-runtime` `WCG1` persistent-gateway record decode,
    /// via `PersistentGateway::open` slot arbitration.
    GatewayRecord,
}

impl Target {
    /// Every target, in stable order.
    pub fn all() -> [Target; 9] {
        [
            Target::ProtocolFrame,
            Target::AuditLog,
            Target::StorageEnvelope,
            Target::Mention,
            Target::FrameStream,
            Target::TaskSnapshot,
            Target::SignalFrame,
            Target::HandRecord,
            Target::GatewayRecord,
        ]
    }

    /// Stable command-line / corpus-file name.
    pub fn name(self) -> &'static str {
        match self {
            Target::ProtocolFrame => "protocol-frame",
            Target::AuditLog => "audit-log",
            Target::StorageEnvelope => "storage-envelope",
            Target::Mention => "mention",
            Target::FrameStream => "frame-stream",
            Target::TaskSnapshot => "task-snapshot",
            Target::SignalFrame => "signal-frame",
            Target::HandRecord => "hand-record",
            Target::GatewayRecord => "gateway-record",
        }
    }

    /// Parse a [`Target::name`]; `None` for anything else.
    pub fn from_name(name: &str) -> Option<Target> {
        Target::all().into_iter().find(|t| t.name() == name)
    }
}

/// How one fuzz run is bounded. The same config always replays
/// the same mutants.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FuzzConfig {
    /// PRNG seed; printed by the CLI so a crash reproduces.
    pub seed: u64,
    /// Mutants to generate and run (seed corpus replay is extra).
    pub iterations: usize,
    /// Mutants are truncated to this many bytes.
    pub max_len: usize,
}

impl Default for FuzzConfig {
    fn default() -> Self {
        Self {
            seed: 0x5eed_2026_1230,
            iterations: 20_000,
            max_len: DEFAULT_MAX_LEN,
        }
    }
}

/// What a clean run did. `distinct_classes` is the feedback
/// signal: how many outcome classes the mutants reached.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FuzzReport {
    /// Target that was fuzzed.
    pub target: Target,
    /// Seed the run used.
    pub seed: u64,
    /// Mutants generated and run.
    pub iterations: usize,
    /// Distinct outcome classes observed (seeds included).
    pub distinct_classes: usize,
    /// Corpus pool size at the end of the run.
    pub pool_len: usize,
}

/// A panic or broken invariant, with the exact input that caused
/// it. Write `input` to a file and replay it through the corpus
/// directory to reproduce.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Crash {
    /// Target that crashed.
    pub target: Target,
    /// Exact bytes fed to the parser.
    pub input: Vec<u8>,
    /// Panic payload or invariant description.
    pub reason: String,
}

