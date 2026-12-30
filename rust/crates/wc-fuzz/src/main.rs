//! wc-fuzz CLI: replay a corpus directory, then run bounded,
//! deterministic mutational fuzzing per target.
//!
//! Usage:
//!   wc-fuzz [--target NAME|all] [--iterations N] [--seed N]
//!           [--max-len N] [--corpus DIR] [--artifact-dir DIR]
//!
//! Corpus files are named `<target>--<label>.hex` (hex text) or
//! `<target>--<label>.bin` (raw crash artifact). Files for other
//! targets are skipped, so one directory serves every target and
//! a crash artifact can be committed as-is as a regression seed.
//! Exit codes: 0 clean, 1 crash/invariant, 2 usage or IO error.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use wc_fuzz::{decode_hex, fuzz, Crash, FuzzConfig, Target};

struct Args {
    targets: Vec<Target>,
    config: FuzzConfig,
    corpus: Option<PathBuf>,
    artifact_dir: Option<PathBuf>,
}

fn parse_args() -> Result<Args, String> {
    let mut targets: Option<Vec<Target>> = None;
    let mut config = FuzzConfig::default();
    let mut corpus = None;
    let mut artifact_dir = None;
    let mut argv = std::env::args().skip(1);
    while let Some(arg) = argv.next() {
        let mut value = |name: &str| argv.next().ok_or_else(|| format!("{name} needs a value"));
        match arg.as_str() {
            "--target" => {
                let name = value("--target")?;
                targets = Some(if name == "all" {
                    Target::all().to_vec()
                } else {
                    vec![Target::from_name(&name)
                        .ok_or_else(|| format!("unknown target: {name}"))?]
                });
            }
            "--iterations" => {
                config.iterations = value("--iterations")?
                    .parse()
                    .map_err(|_| "--iterations must be a non-negative integer".to_owned())?;
            }
            "--seed" => {
                let raw = value("--seed")?;
                config.seed = raw
                    .strip_prefix("0x")
                    .map(|hex| u64::from_str_radix(hex, 16))
                    .unwrap_or_else(|| raw.parse())
                    .map_err(|_| "--seed must be an integer".to_owned())?;
            }
            "--max-len" => {
                config.max_len = value("--max-len")?
                    .parse()
                    .map_err(|_| "--max-len must be a positive integer".to_owned())?;
                if config.max_len == 0 {
                    return Err("--max-len must be at least 1".into());
                }
            }
            "--corpus" => corpus = Some(PathBuf::from(value("--corpus")?)),
            "--artifact-dir" => artifact_dir = Some(PathBuf::from(value("--artifact-dir")?)),
            "--help" | "-h" => {
                println!(
                    "usage: wc-fuzz [--target NAME|all] [--iterations N] [--seed N] \
                     [--max-len N] [--corpus DIR] [--artifact-dir DIR]\ntargets: {}",
                    Target::all()
                        .iter()
                        .map(|t| t.name())
                        .collect::<Vec<_>>()
                        .join(", ")
                );
                std::process::exit(0);
            }
            other => return Err(format!("unknown argument: {other}")),
        }
    }
    Ok(Args {
        targets: targets.unwrap_or_else(|| Target::all().to_vec()),
        config,
        corpus,
        artifact_dir,
    })
}

/// Load corpus inputs grouped by target. Unknown prefixes and
/// extensions are an error, never silently skipped: a regression
/// seed that does not replay is worse than none.
fn load_corpus(dir: &Path) -> Result<BTreeMap<&'static str, Vec<Vec<u8>>>, String> {
    let mut grouped: BTreeMap<&'static str, Vec<Vec<u8>>> = BTreeMap::new();
    let mut paths: Vec<PathBuf> = std::fs::read_dir(dir)
        .map_err(|e| format!("cannot read corpus dir {}: {e}", dir.display()))?
        .map(|entry| entry.map(|e| e.path()))
        .collect::<Result<_, _>>()
        .map_err(|e| format!("cannot list corpus dir {}: {e}", dir.display()))?;
    paths.sort();
    for path in paths {
        if !path.is_file() {
            continue;
        }
        let file_name = path
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| format!("corpus file name is not UTF-8: {}", path.display()))?;
        let (target_name, _label) = file_name
            .split_once("--")
            .ok_or_else(|| format!("corpus file must be <target>--<label>: {file_name}"))?;
        let target = Target::from_name(target_name)
            .ok_or_else(|| format!("corpus file names an unknown target: {file_name}"))?;
        let input = if file_name.ends_with(".hex") {
            let text = std::fs::read_to_string(&path)
                .map_err(|e| format!("cannot read {}: {e}", path.display()))?;
            decode_hex(&text).map_err(|e| format!("{}: {e}", path.display()))?
        } else if file_name.ends_with(".bin") {
            std::fs::read(&path).map_err(|e| format!("cannot read {}: {e}", path.display()))?
        } else {
            return Err(format!("corpus file must end in .hex or .bin: {file_name}"));
        };
        grouped.entry(target.name()).or_default().push(input);
    }
    Ok(grouped)
}

fn write_artifact(dir: &Path, crash: &Crash, seed: u64) -> Result<PathBuf, String> {
    std::fs::create_dir_all(dir)
        .map_err(|e| format!("cannot create artifact dir {}: {e}", dir.display()))?;
    let stem = format!("{}--crash-seed-{seed:#x}", crash.target.name());
    let bin = dir.join(format!("{stem}.bin"));
    std::fs::write(&bin, &crash.input)
        .map_err(|e| format!("cannot write {}: {e}", bin.display()))?;
    let note = dir.join(format!("{stem}.txt"));
    std::fs::write(
        &note,
        format!(
            "target: {}\nseed: {seed:#x}\nreason: {}\nreplay: wc-fuzz --target {} --corpus <dir holding the .bin>\n",
            crash.target.name(),
            crash.reason,
            crash.target.name()
        ),
    )
    .map_err(|e| format!("cannot write {}: {e}", note.display()))?;
    Ok(bin)
}

fn main() -> ExitCode {
    // Panics inside a target are caught and reported as crashes;
    // the default hook would only add noise to CI logs.
    std::panic::set_hook(Box::new(|_| {}));
    let args = match parse_args() {
        Ok(args) => args,
        Err(error) => {
            eprintln!("wc-fuzz: {error}");
            return ExitCode::from(2);
        }
    };
    let corpus = match &args.corpus {
        Some(dir) => match load_corpus(dir) {
            Ok(grouped) => grouped,
            Err(error) => {
                eprintln!("wc-fuzz: {error}");
                return ExitCode::from(2);
            }
        },
        None => BTreeMap::new(),
    };
    for target in &args.targets {
        let extra = corpus.get(target.name()).cloned().unwrap_or_default();
        match fuzz(*target, args.config, &extra) {
            Ok(report) => println!(
                "wc-fuzz {} seed={:#x} iterations={} corpus={} classes={} pool={} ok",
                report.target.name(),
                report.seed,
                report.iterations,
                extra.len(),
                report.distinct_classes,
                report.pool_len
            ),
            Err(crash) => {
                eprintln!(
                    "wc-fuzz {} CRASH seed={:#x} input_len={} reason={}",
                    crash.target.name(),
                    args.config.seed,
                    crash.input.len(),
                    crash.reason
                );
                if let Some(dir) = &args.artifact_dir {
                    match write_artifact(dir, &crash, args.config.seed) {
                        Ok(path) => eprintln!("wc-fuzz artifact: {}", path.display()),
                        Err(error) => eprintln!("wc-fuzz: {error}"),
                    }
                }
                return ExitCode::from(1);
            }
        }
    }
    ExitCode::SUCCESS
}
