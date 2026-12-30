//! Shell-example contract tests.
//!
//! The Kotlin/Swift examples under `examples/shell/` are the shell-side
//! call-sequence contract for the generated bindings. They are not
//! compiled by this crate (real shell compile/link is NOT_RUN), so
//! these tests pin the parts that must not drift silently: both
//! examples exist, construct `CoreHandle`, run the health check, and
//! close explicitly; both state the NOT_RUN boundary; and the README
//! points at the artifact-symbol check that CI runs on the built
//! cdylib/staticlib artifacts.
//!
//! SPDX-License-Identifier: Apache-2.0

const KOTLIN_EXAMPLE: &str = include_str!("../examples/shell/android/CoreHandleSmoke.kt");
const SWIFT_EXAMPLE: &str = include_str!("../examples/shell/ios/CoreHandleSmoke.swift");
const README: &str = include_str!("../README.md");
const SYMBOL_SCRIPT: &str = include_str!("../scripts/check-artifact-symbols.sh");

#[test]
fn shell_examples_cover_construct_use_close() {
    for (name, example) in [("kotlin", KOTLIN_EXAMPLE), ("swift", SWIFT_EXAMPLE)] {
        assert!(
            example.contains("CoreHandle"),
            "{name} example must construct CoreHandle"
        );
        assert!(
            example.contains("healthCheck"),
            "{name} example must run the health check"
        );
        assert!(
            example.contains("close()"),
            "{name} example must close explicitly"
        );
        assert!(
            example.contains("NOT_RUN"),
            "{name} example must state the NOT_RUN shell boundary"
        );
    }
    assert!(
        KOTLIN_EXAMPLE.contains("com.wherevercode.bindings"),
        "kotlin example must use the uniffi.toml package name"
    );
    assert!(
        SWIFT_EXAMPLE.contains("WhereverCodeBindings"),
        "swift example must use the uniffi.toml module name"
    );
}

#[test]
fn artifact_symbol_check_is_documented_and_fail_closed() {
    assert!(
        README.contains("check-artifact-symbols.sh"),
        "README must document the artifact symbol check"
    );
    for needle in [
        "ffi_wc_bindings_uniffi_contract_version",
        "ffi_wc_bindings_rustbuffer_alloc",
        "uniffi_wc_bindings_checksum_",
        "libwc_bindings.so",
        "libwc_bindings.a",
    ] {
        assert!(
            SYMBOL_SCRIPT.contains(needle),
            "symbol script must require {needle}"
        );
    }
}
