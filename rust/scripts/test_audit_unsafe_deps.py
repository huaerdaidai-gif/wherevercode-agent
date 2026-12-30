#!/usr/bin/env python3
"""Fixture tests for scripts/audit-unsafe-deps.py (stdlib unittest).

Each case builds a minimal synthetic workspace in a temp directory and runs
the audit against it: the clean baseline must pass, and every known bypass
(target-specific dependency tables, forged wc-* names, wrong internal paths,
git dependencies, patch/replace, non-optional camino, missing bindgen gate,
hand-written unsafe, `package` renames hiding behind an allowlisted key,
explicit registry sources, workspace members escaping `crates/` (relative,
in-repo-but-outside-crates, absolute, glob, or symlinked members hiding
unsafe sources), escaping symlinked sources, manifest target paths leaving
`crates/`, `include!`/`#[path]` redirections, and external dependency
versions outside the audited boundary) must fail. A clean member
nested deeper under `crates/` must still pass, and unsafe in its nested
module tree must still be found.
"""

import importlib.util
import os
import tempfile
import unittest
from pathlib import Path

SPEC = importlib.util.spec_from_file_location(
    "audit_unsafe_deps", Path(__file__).with_name("audit-unsafe-deps.py")
)
AUDIT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(AUDIT)

ROOT_MANIFEST = """\
[workspace]
members = ["crates/wc-a", "crates/wc-bindings"]

[workspace.lints.rust]
unsafe_code = "forbid"

[workspace.dependencies]
wc-a = { path = "crates/wc-a" }
wc-bindings = { path = "crates/wc-bindings" }
camino = "1"
uniffi = "0.28"
"""

WC_A_MANIFEST = """\
[package]
name = "wc-a"

[lints]
workspace = true
"""

BINDINGS_MANIFEST = """\
[package]
name = "wc-bindings"

[features]
bindgen = ["uniffi/bindgen", "dep:camino"]

[dependencies]
uniffi.workspace = true
wc-a.workspace = true
camino = { workspace = true, optional = true }

[lints]
workspace = true
"""


class AuditFixtureTest(unittest.TestCase):
    def build(self, root_manifest=ROOT_MANIFEST, wc_a=WC_A_MANIFEST,
              bindings=BINDINGS_MANIFEST, lib_rs="pub fn f() {}\n"):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        (root / "Cargo.toml").write_text(root_manifest, encoding="utf-8")
        for crate, manifest in (("wc-a", wc_a), ("wc-bindings", bindings)):
            crate_dir = root / "crates" / crate / "src"
            crate_dir.mkdir(parents=True)
            (root / "crates" / crate / "Cargo.toml").write_text(
                manifest, encoding="utf-8"
            )
            (crate_dir / "lib.rs").write_text(lib_rs, encoding="utf-8")
        return root

    def failures(self, **kwargs):
        failures, _, _ = AUDIT.audit(self.build(**kwargs))
        return failures

    def test_clean_workspace_passes(self):
        self.assertEqual(self.failures(), [])

    def test_target_specific_external_dependency_fails(self):
        wc_a = WC_A_MANIFEST + """
[target.'cfg(unix)'.dependencies]
serde = "1"
"""
        self.assertTrue(any("serde" in f for f in self.failures(wc_a=wc_a)))

    def test_target_specific_dev_dependency_fails(self):
        wc_a = WC_A_MANIFEST + """
[target.'cfg(windows)'.dev-dependencies]
serde = "1"
"""
        self.assertTrue(any("serde" in f for f in self.failures(wc_a=wc_a)))

    def test_forged_wc_name_fails(self):
        wc_a = WC_A_MANIFEST + """
[dependencies]
wc-evil = "1"
"""
        self.assertTrue(any("wc-evil" in f for f in self.failures(wc_a=wc_a)))

    def test_internal_wrong_path_fails(self):
        bindings = BINDINGS_MANIFEST.replace(
            "wc-a.workspace = true", 'wc-a = { path = "../elsewhere" }'
        )
        self.assertTrue(any("wc-a" in f for f in self.failures(bindings=bindings)))

    def test_internal_registry_version_fails(self):
        bindings = BINDINGS_MANIFEST.replace(
            "wc-a.workspace = true", 'wc-a = "0.1"'
        )
        self.assertTrue(any("wc-a" in f for f in self.failures(bindings=bindings)))

    def test_git_dependency_fails(self):
        wc_a = WC_A_MANIFEST + """
[dependencies]
wc-a = { git = "https://example.invalid/wc-a" }
"""
        self.assertTrue(any("git" in f for f in self.failures(wc_a=wc_a)))

    def test_member_patch_fails(self):
        wc_a = WC_A_MANIFEST + """
[patch.crates-io]
serde = { path = "vendor/serde" }
"""
        self.assertTrue(any("patch" in f for f in self.failures(wc_a=wc_a)))

    def test_root_replace_fails(self):
        root = ROOT_MANIFEST + """
[replace]
"serde:1.0.0" = { path = "vendor/serde" }
"""
        self.assertTrue(
            any("replace" in f for f in self.failures(root_manifest=root))
        )

    def test_camino_non_optional_fails(self):
        bindings = BINDINGS_MANIFEST.replace(
            "camino = { workspace = true, optional = true }",
            "camino.workspace = true",
        )
        self.assertTrue(any("camino" in f for f in self.failures(bindings=bindings)))

    def test_missing_bindgen_gate_fails(self):
        bindings = BINDINGS_MANIFEST.replace(
            'bindgen = ["uniffi/bindgen", "dep:camino"]', "bindgen = []"
        )
        self.assertTrue(any("bindgen" in f for f in self.failures(bindings=bindings)))

    def test_unsafe_keyword_fails(self):
        self.assertTrue(
            any("unsafe" in f for f in self.failures(lib_rs="pub unsafe fn f() {}\n"))
        )

    def test_missing_lint_inheritance_fails(self):
        wc_a = WC_A_MANIFEST.replace("[lints]\nworkspace = true\n", "")
        self.assertTrue(any("lints" in f for f in self.failures(wc_a=wc_a)))

    def test_workspace_package_alias_fails(self):
        root = ROOT_MANIFEST.replace(
            'uniffi = "0.28"', 'uniffi = { package = "other-crate", version = "0.28" }'
        )
        self.assertTrue(any("package" in f for f in self.failures(root_manifest=root)))

    def test_member_package_alias_fails(self):
        bindings = BINDINGS_MANIFEST.replace(
            "camino = { workspace = true, optional = true }",
            'camino = { package = "other-crate", workspace = true, optional = true }',
        )
        self.assertTrue(any("package" in f for f in self.failures(bindings=bindings)))

    def test_target_specific_package_alias_fails(self):
        wc_a = WC_A_MANIFEST + """
[target.'cfg(unix)'.dependencies]
uniffi = { package = "other-crate", version = "0.28" }
"""
        self.assertTrue(any("package" in f for f in self.failures(wc_a=wc_a)))

    def test_internal_package_alias_fails(self):
        bindings = BINDINGS_MANIFEST.replace(
            "wc-a.workspace = true",
            'wc-a = { package = "other-crate", path = "../wc-a" }',
        )
        self.assertTrue(any("package" in f for f in self.failures(bindings=bindings)))

    def test_workspace_registry_source_fails(self):
        root = ROOT_MANIFEST.replace(
            'uniffi = "0.28"',
            'uniffi = { version = "0.28", registry = "my-registry" }',
        )
        self.assertTrue(any("registry" in f for f in self.failures(root_manifest=root)))

    def test_workspace_registry_index_source_fails(self):
        root = ROOT_MANIFEST.replace(
            'camino = "1"',
            'camino = { version = "1", registry-index = "sparse+https://example.invalid/index/" }',
        )
        self.assertTrue(any("registry" in f for f in self.failures(root_manifest=root)))

    def test_target_specific_registry_source_fails(self):
        wc_a = WC_A_MANIFEST + """
[target.'cfg(unix)'.dev-dependencies]
camino = { version = "1", registry = "my-registry" }
"""
        self.assertTrue(any("registry" in f for f in self.failures(wc_a=wc_a)))

    def test_uniffi_dev_dependency_fails(self):
        bindings = BINDINGS_MANIFEST + """
[dev-dependencies]
uniffi.workspace = true
"""
        self.assertTrue(any("uniffi" in f for f in self.failures(bindings=bindings)))

    def test_uniffi_build_dependency_fails(self):
        bindings = BINDINGS_MANIFEST + """
[build-dependencies]
uniffi.workspace = true
"""
        self.assertTrue(any("uniffi" in f for f in self.failures(bindings=bindings)))

    def test_uniffi_target_specific_dependency_fails(self):
        bindings = BINDINGS_MANIFEST + """
[target.'cfg(unix)'.dependencies]
uniffi.workspace = true
"""
        self.assertTrue(any("uniffi" in f for f in self.failures(bindings=bindings)))

    def test_camino_dev_dependency_fails(self):
        bindings = BINDINGS_MANIFEST + """
[dev-dependencies]
camino = { workspace = true, optional = true }
"""
        self.assertTrue(any("camino" in f for f in self.failures(bindings=bindings)))

    def test_camino_build_dependency_fails(self):
        bindings = BINDINGS_MANIFEST + """
[build-dependencies]
camino = { workspace = true, optional = true }
"""
        self.assertTrue(any("camino" in f for f in self.failures(bindings=bindings)))

    def test_camino_target_specific_dependency_fails(self):
        bindings = BINDINGS_MANIFEST + """
[target.'cfg(unix)'.dependencies]
camino = { workspace = true, optional = true }
"""
        self.assertTrue(any("camino" in f for f in self.failures(bindings=bindings)))

    def test_uniffi_optional_fails(self):
        bindings = BINDINGS_MANIFEST.replace(
            "uniffi.workspace = true",
            "uniffi = { workspace = true, optional = true }",
        )
        self.assertTrue(any("optional" in f for f in self.failures(bindings=bindings)))

    def test_workspace_root_dependency_tables_fail(self):
        # External allowlist declarations belong only in
        # [workspace.dependencies]. Moving either crate to a root package
        # table (plain, dev, build, or target-specific) must fail even
        # though the central declaration remains present.
        tables = (
            "dependencies",
            "dev-dependencies",
            "build-dependencies",
            "target.'cfg(unix)'.dependencies",
            "target.'cfg(unix)'.dev-dependencies",
            "target.'cfg(unix)'.build-dependencies",
        )
        for name, version in (("uniffi", "0.28"), ("camino", "1")):
            for table in tables:
                with self.subTest(name=name, table=table):
                    root = ROOT_MANIFEST + f'\n[{table}]\n{name} = "{version}"\n'
                    failures = self.failures(root_manifest=root)
                    self.assertTrue(
                        any(
                            name in f and "[workspace.dependencies]" in f
                            for f in failures
                        ),
                        failures,
                    )

    def test_other_crate_external_dependencies_fail(self):
        for name in ("uniffi", "camino"):
            with self.subTest(name=name):
                wc_a = WC_A_MANIFEST + f"""
[dependencies]
{name}.workspace = true
"""
                failures = self.failures(wc_a=wc_a)
                self.assertTrue(
                    any(name in f and "wc-bindings" in f for f in failures),
                    failures,
                )

    def test_uniffi_explicit_non_optional_passes(self):
        bindings = BINDINGS_MANIFEST.replace(
            "uniffi.workspace = true",
            "uniffi = { workspace = true, optional = false }",
        )
        self.assertEqual(self.failures(bindings=bindings), [])

    # -- member containment / source-scan coverage (review a5f0a91d P1) --

    def test_external_member_with_unsafe_fails(self):
        # workspace.members pointing outside the repo: the external member
        # contains hand-written unsafe and must fail closed on containment,
        # never pass because crates/ scanning never saw it.
        root = self.build(
            root_manifest=ROOT_MANIFEST.replace(
                'members = ["crates/wc-a", "crates/wc-bindings"]',
                'members = ["crates/wc-a", "crates/wc-bindings", '
                '"../external-member"]',
            )
        )
        external = root.parent / (root.name + "-external-member")
        (external / "src").mkdir(parents=True, exist_ok=True)
        self.addCleanup(lambda: __import__("shutil").rmtree(external, ignore_errors=True))
        (external / "Cargo.toml").write_text(
            '[package]\nname = "wc-external"\n\n[lints]\nworkspace = true\n',
            encoding="utf-8",
        )
        (external / "src" / "lib.rs").write_text(
            "pub unsafe fn f() {}\n", encoding="utf-8"
        )
        failures, _, _ = AUDIT.audit(root)
        self.assertTrue(
            any("external-member" in f and "crates/" in f for f in failures),
            failures,
        )

    def test_member_outside_crates_inside_repo_fails(self):
        root = self.build(
            root_manifest=ROOT_MANIFEST.replace(
                'members = ["crates/wc-a", "crates/wc-bindings"]',
                'members = ["crates/wc-a", "crates/wc-bindings", "tools/wc-x"]',
            )
        )
        member = root / "tools" / "wc-x"
        (member / "src").mkdir(parents=True)
        (member / "Cargo.toml").write_text(
            '[package]\nname = "wc-x"\n\n[lints]\nworkspace = true\n',
            encoding="utf-8",
        )
        (member / "src" / "lib.rs").write_text(
            "pub unsafe fn f() {}\n", encoding="utf-8"
        )
        failures, _, _ = AUDIT.audit(root)
        self.assertTrue(
            any("tools/wc-x" in f and "outside crates/" in f for f in failures),
            failures,
        )

    def test_absolute_and_glob_members_fail(self):
        for member in ("/tmp/external-member", "crates/*", "crates\\\\wc-a"):
            with self.subTest(member=member):
                root_manifest = ROOT_MANIFEST.replace(
                    '"crates/wc-a"', f'"{member}"'
                )
                failures = self.failures(root_manifest=root_manifest)
                self.assertTrue(
                    any("workspace member" in f for f in failures), failures
                )

    def test_symlinked_member_escaping_crates_fails(self):
        root = self.build(
            root_manifest=ROOT_MANIFEST.replace(
                'members = ["crates/wc-a", "crates/wc-bindings"]',
                'members = ["crates/wc-a", "crates/wc-bindings", '
                '"crates/wc-link"]',
            )
        )
        external = root.parent / (root.name + "-linked-member")
        (external / "src").mkdir(parents=True, exist_ok=True)
        self.addCleanup(lambda: __import__("shutil").rmtree(external, ignore_errors=True))
        (external / "Cargo.toml").write_text(
            '[package]\nname = "wc-link"\n\n[lints]\nworkspace = true\n',
            encoding="utf-8",
        )
        (external / "src" / "lib.rs").write_text(
            "pub unsafe fn f() {}\n", encoding="utf-8"
        )
        try:
            os.symlink(external, root / "crates" / "wc-link")
        except (OSError, NotImplementedError):
            self.skipTest("symlinks unavailable")
        failures, _, _ = AUDIT.audit(root)
        self.assertTrue(
            any("wc-link" in f and "crates/" in f for f in failures), failures
        )

    def test_symlinked_source_escaping_crates_fails(self):
        root = self.build()
        external = root.parent / (root.name + "-evil.rs")
        external.write_text("pub unsafe fn f() {}\n", encoding="utf-8")
        self.addCleanup(lambda: external.unlink(missing_ok=True))
        try:
            os.symlink(external, root / "crates" / "wc-a" / "src" / "evil.rs")
        except (OSError, NotImplementedError):
            self.skipTest("symlinks unavailable")
        failures, _, _ = AUDIT.audit(root)
        self.assertTrue(
            any("symlinked source escapes" in f for f in failures), failures
        )

    def test_nested_member_clean_passes_and_unsafe_found(self):
        # Normal-member regression: a member nested deeper under crates/
        # is fully scanned (clean passes; unsafe in a nested module fails).
        root_manifest = ROOT_MANIFEST.replace(
            'members = ["crates/wc-a", "crates/wc-bindings"]',
            'members = ["crates/group/wc-a", "crates/wc-bindings"]',
        ).replace('wc-a = { path = "crates/wc-a" }',
                  'wc-a = { path = "crates/group/wc-a" }')
        for lib_rs, expect_fail in (
            ("pub fn f() {}\n", False),
            ("pub unsafe fn f() {}\n", True),
        ):
            with self.subTest(expect_fail=expect_fail):
                root = self.build(root_manifest=root_manifest)
                # Move wc-a under crates/group/ and add a nested module.
                import shutil

                group = root / "crates" / "group"
                group.mkdir()
                shutil.move(str(root / "crates" / "wc-a"), str(group / "wc-a"))
                nested = group / "wc-a" / "src" / "sub"
                nested.mkdir()
                (nested / "mod.rs").write_text(lib_rs, encoding="utf-8")
                failures, _, _ = AUDIT.audit(root)
                if expect_fail:
                    self.assertTrue(
                        any("unsafe" in f and "group" in f for f in failures),
                        failures,
                    )
                else:
                    self.assertEqual(failures, [])

    def test_target_path_escaping_crates_fails(self):
        for manifest in (
            WC_A_MANIFEST + '\n[lib]\npath = "../../evil.rs"\n',
            WC_A_MANIFEST.replace(
                "[package]", '[package]\nbuild = "../../build.rs"'
            ),
            WC_A_MANIFEST + '\n[[bin]]\nname = "x"\npath = "../../main.rs"\n',
        ):
            with self.subTest(manifest=manifest):
                failures = self.failures(wc_a=manifest)
                self.assertTrue(
                    any("outside crates/" in f for f in failures), failures
                )

    def test_include_and_path_attr_fail(self):
        for lib_rs in (
            'include!("../../evil.rs");\n',
            '#[path = "../../evil.rs"]\nmod evil;\n',
        ):
            with self.subTest(lib_rs=lib_rs):
                failures = self.failures(lib_rs=lib_rs)
                self.assertTrue(
                    any("redirection" in f for f in failures), failures
                )

    def test_root_package_fails(self):
        root = ROOT_MANIFEST + '\n[package]\nname = "root-pkg"\n'
        failures = self.failures(root_manifest=root)
        self.assertTrue(any("root manifest" in f for f in failures), failures)


    # -- external version boundary (review 883bbfbb P1) --

    def test_external_wrong_and_wildcard_versions_fail(self):
        for name, good, bad_versions in (
            ("uniffi", 'uniffi = "0.28"', ("0.29", "*", ">=0.28", "0.28.0")),
            ("camino", 'camino = "1"', ("2", "*", ">=1", "1.0")),
        ):
            for bad in bad_versions:
                with self.subTest(name=name, bad=bad):
                    root = ROOT_MANIFEST.replace(good, f'{name} = "{bad}"')
                    failures = self.failures(root_manifest=root)
                    self.assertTrue(
                        any(name in f and "version" in f for f in failures),
                        failures,
                    )

    def test_external_missing_or_nonstring_version_fails(self):
        for name, good in (("uniffi", 'uniffi = "0.28"'), ("camino", 'camino = "1"')):
            for spec in ("{}", "{ version = 1 }", "{ optional = true }"):
                with self.subTest(name=name, spec=spec):
                    root = ROOT_MANIFEST.replace(good, f"{name} = {spec}")
                    failures = self.failures(root_manifest=root)
                    self.assertTrue(
                        any(name in f and "version" in f for f in failures),
                        failures,
                    )

    def test_external_inline_table_exact_version_passes(self):
        root = ROOT_MANIFEST.replace(
            'uniffi = "0.28"', 'uniffi = { version = "0.28" }'
        ).replace('camino = "1"', 'camino = { version = "1" }')
        self.assertEqual(self.failures(root_manifest=root), [])

    def test_external_central_extra_keys_fail(self):
        for spec in (
            'uniffi = { version = "0.28", features = ["x"] }',
            'uniffi = { version = "0.28", optional = true }',
            'camino = { version = "1", default-features = false }',
        ):
            with self.subTest(spec=spec):
                name = spec.split(" ")[0]
                good = 'uniffi = "0.28"' if name == "uniffi" else 'camino = "1"'
                root = ROOT_MANIFEST.replace(good, spec)
                failures = self.failures(root_manifest=root)
                self.assertTrue(
                    any(name in f and "extra keys" in f for f in failures),
                    failures,
                )

    def test_external_member_version_or_features_fail(self):
        for bindings in (
            BINDINGS_MANIFEST.replace(
                "uniffi.workspace = true",
                'uniffi = { workspace = true, version = "0.29" }',
            ),
            BINDINGS_MANIFEST.replace(
                "camino = { workspace = true, optional = true }",
                'camino = { workspace = true, optional = true, '
                'features = ["x"] }',
            ),
            BINDINGS_MANIFEST.replace("uniffi.workspace = true", 'uniffi = "0.28"'),
        ):
            with self.subTest(bindings=bindings):
                failures = self.failures(bindings=bindings)
                self.assertTrue(
                    any("uniffi" in f or "camino" in f for f in failures),
                    failures,
                )

    def test_bindgen_feature_widening_fails(self):
        for bindings in (
            BINDINGS_MANIFEST.replace(
                'bindgen = ["uniffi/bindgen", "dep:camino"]',
                'bindgen = ["uniffi/bindgen", "dep:camino", "uniffi/extra"]',
            ),
            BINDINGS_MANIFEST.replace(
                'bindgen = ["uniffi/bindgen", "dep:camino"]',
                'default = ["bindgen"]\nbindgen = ["uniffi/bindgen", "dep:camino"]',
            ),
        ):
            with self.subTest(bindings=bindings):
                failures = self.failures(bindings=bindings)
                self.assertTrue(
                    any("features must be exactly" in f for f in failures),
                    failures,
                )


    # -- cfg_attr path redirection (review c1e86787 P1) --

    def test_cfg_attr_path_outside_crates_fails(self):
        lib_rs = (
            '#[cfg_attr(feature = "x", path = "../../outside.rs")]\n'
            "mod escaped;\n"
        )
        failures = self.failures(lib_rs=lib_rs)
        self.assertTrue(any("cfg_attr" in f for f in failures), failures)

    def test_cfg_attr_path_inside_crates_fails(self):
        # Even pointing inside crates/, a conditional path redirection is
        # rejected: the target may not be a scanned member source.
        lib_rs = '#[cfg_attr(unix, path = "sub/evil.rs")]\nmod evil;\n'
        failures = self.failures(lib_rs=lib_rs)
        self.assertTrue(any("cfg_attr" in f for f in failures), failures)

    def test_cfg_attr_path_multiline_and_nested_fails(self):
        for lib_rs in (
            '#[cfg_attr(\n    feature = "x",\n    path = "../../o.rs"\n)]\nmod e;\n',
            '#[cfg_attr(all(unix, feature = "x"), path = "../../o.rs")]\nmod e;\n',
            # Doubly nested cfg predicate: a one-level-paren regex misses
            # the path behind all(any(...)).
            '#[cfg_attr(all(any(unix, windows)), path = "../../o.rs")]\nmod e;\n',
            # Nested cfg_attr attribute carrying the path.
            '#[cfg_attr(feature = "x", cfg_attr(feature = "y", path = "../../o.rs"))]\nmod e;\n',
        ):
            with self.subTest(lib_rs=lib_rs):
                failures = self.failures(lib_rs=lib_rs)
                self.assertTrue(any("cfg_attr" in f for f in failures), failures)

    def test_cfg_attr_without_path_passes(self):
        lib_rs = (
            '#[cfg_attr(feature = "x", derive(Debug))]\n'
            "pub struct S;\n"
            '#[cfg_attr(unix, allow(dead_code))]\n'
            "pub fn f() {}\n"
            # "path" only inside the cfg predicate: not an attribute.
            '#[cfg_attr(feature = "path = x", derive(Debug))]\n'
            "pub struct T;\n"
            '#[cfg_attr(path = "x", derive(Debug))]\n'
            "pub struct U;\n"
        )
        self.assertEqual(self.failures(lib_rs=lib_rs), [])

    def test_include_variants_fail(self):
        for lib_rs in (
            'include ! ("../../evil.rs");\n',
            'include!{ "../../evil.rs" }\n',
            'std::include!("../../evil.rs");\n',
            'include!\n("../../evil.rs");\n',
            '#[\n    path\n    = "../../evil.rs"\n]\nmod evil;\n',
        ):
            with self.subTest(lib_rs=lib_rs):
                failures = self.failures(lib_rs=lib_rs)
                self.assertTrue(
                    any("redirection" in f for f in failures), failures
                )

    def test_proc_macro_member_fails(self):
        wc_a = WC_A_MANIFEST.replace(
            "[package]", "[package]\nproc-macro = true"
        )
        failures = self.failures(wc_a=wc_a)
        self.assertTrue(any("proc-macro" in f for f in failures), failures)

    def test_cargo_config_fails(self):
        root = self.build()
        config_dir = root / ".cargo"
        config_dir.mkdir()
        (config_dir / "config.toml").write_text(
            '[build]\nrustflags = ["--cfg", "x"]\n', encoding="utf-8"
        )
        failures, _, _ = AUDIT.audit(root)
        self.assertTrue(any(".cargo/config" in f for f in failures), failures)



if __name__ == "__main__":
    unittest.main()
