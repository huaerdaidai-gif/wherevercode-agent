//! Minimal UniFFI binding generator for the mobile shells.
//!
//! Usage:
//!   uniffi-bindgen <library-path> <kotlin|swift> <out-dir> [uniffi.toml]
//!
//! The library must be a built wc-bindings cdylib/staticlib (proc-macro
//! scaffolding embeds the component metadata the generator reads). When a
//! config path is given it overrides the per-crate `uniffi.toml` lookup, so
//! generation works from any working directory.
//!
//! SPDX-License-Identifier: Apache-2.0

use std::process::ExitCode;

use camino::Utf8Path;
use uniffi::{CargoMetadataConfigSupplier, KotlinBindingGenerator, SwiftBindingGenerator};

fn run() -> Result<(), String> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let (library, language, out_dir, config) = match args.as_slice() {
        [library, language, out_dir] => (library, language, out_dir, None),
        [library, language, out_dir, config] => (library, language, out_dir, Some(config)),
        _ => {
            return Err(
                "usage: uniffi-bindgen <library-path> <kotlin|swift> <out-dir> [uniffi.toml]"
                    .to_string(),
            )
        }
    };

    let library_path = Utf8Path::new(library);
    let out_path = Utf8Path::new(out_dir);
    let config_path = config.map(Utf8Path::new);
    // Empty supplier: no cargo-metadata lookup. The explicit config file
    // override carries package/module names from crates/wc-bindings/uniffi.toml.
    let config_supplier = CargoMetadataConfigSupplier::default();
    let crate_name = Some("wc_bindings".to_string());

    // Each generator has its own Config type, so map both branches to the
    // generated component namespaces before handling them uniformly.
    let namespaces: Vec<String> = match language.as_str() {
        "kotlin" => uniffi::generate_bindings_library_mode(
            library_path,
            crate_name,
            &KotlinBindingGenerator,
            &config_supplier,
            config_path,
            out_path,
            false,
        )
        .map(|components| {
            components
                .iter()
                .map(|component| component.ci.namespace().to_string())
                .collect()
        }),
        "swift" => uniffi::generate_bindings_library_mode(
            library_path,
            crate_name,
            &SwiftBindingGenerator,
            &config_supplier,
            config_path,
            out_path,
            false,
        )
        .map(|components| {
            components
                .iter()
                .map(|component| component.ci.namespace().to_string())
                .collect()
        }),
        other => {
            return Err(format!(
                "unsupported language '{other}': expected kotlin or swift"
            ))
        }
    }
    .map_err(|error| format!("binding generation failed: {error}"))?;

    if namespaces.is_empty() {
        return Err(format!(
            "no UniFFI components found in '{library}': build wc-bindings first"
        ));
    }
    for namespace in &namespaces {
        println!("generated {language} bindings for {namespace}");
    }
    Ok(())
}

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(message) => {
            eprintln!("uniffi-bindgen: {message}");
            ExitCode::FAILURE
        }
    }
}
