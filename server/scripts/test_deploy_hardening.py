"""Fault-injection tests for deploy hardening (task 8c2e1a68).

A. restore.sh switch-stage failure rolls the data directory back to
   its exact pre-restore bytes, whether targets originally existed
   (with WAL/SHM) or were absent.
B. install.sh / upgrade.sh reject nested install directories given
   as relative paths or through symlinks.
Run: python3 test_deploy_hardening.py  (exit 0 = all pass)
"""
import hashlib
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent
NAMES = ("v5.db", "awm/arbiter.db", "awm/evidence.db", "awm/relay.db")
failures = []


def check(label, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + label + (f" :: {detail}" if detail and not ok else ""))
    if not ok:
        failures.append(label)


def make_db(path, marker):
    path.parent.mkdir(parents=True, exist_ok=True)
    with sqlite3.connect(path) as db:
        db.execute("CREATE TABLE t (v TEXT)")
        db.execute("INSERT INTO t VALUES (?)", (marker,))
        db.commit()


def manifest(root):
    out = {}
    for p in sorted(root.rglob("*")):
        if p.is_file():
            out[str(p.relative_to(root))] = hashlib.sha256(p.read_bytes()).hexdigest()
    return out


def run_script(script, args, env, cwd):
    return subprocess.run(["sh", str(SCRIPTS / script), *args],
                          env=env, cwd=cwd, capture_output=True, text=True)


def restore_case(root, label, preexisting):
    backup = root / "backup"
    data = root / "data"
    install = root / "install"
    for name in NAMES:
        make_db(backup / name, "backup-" + name)
    if preexisting:
        for name in NAMES:
            make_db(data / name, "live-" + name)
            (data / (name + "-wal")).write_bytes(b"wal-" + name.encode())
            (data / (name + "-shm")).write_bytes(b"shm-" + name.encode())
    else:
        (data / "awm").mkdir(parents=True)
    before = manifest(data)
    env = dict(os.environ, V5_DATA_DIR=str(data), V5_INSTALL_DIR=str(install),
               V5_CONFIG_FILE=str(install / "config" / "env"),
               V5_RESTORE_FAIL_AFTER="2")
    proc = run_script("restore.sh", [str(backup)], env, root)
    check(f"{label}: restore fails under injection", proc.returncode != 0,
          f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")
    after = manifest(data)
    check(f"{label}: data dir byte-identical after rollback", before == after,
          f"before={before} after={after}")


def restore_success_case(root):
    backup = root / "backup"
    data = root / "data"
    install = root / "install"
    for name in NAMES:
        make_db(backup / name, "backup-" + name)
        make_db(data / name, "live-" + name)
        (data / (name + "-wal")).write_bytes(b"stale-wal")
    env = dict(os.environ, V5_DATA_DIR=str(data), V5_INSTALL_DIR=str(install),
               V5_CONFIG_FILE=str(install / "config" / "env"))
    proc = run_script("restore.sh", [str(backup)], env, root)
    check("restore success: exit 0", proc.returncode == 0, proc.stderr)
    check("restore success: databases match backup",
          manifest(data) == manifest(backup),
          f"data={manifest(data)} backup={manifest(backup)}")


def nested_cases(root):
    package = root / "package"
    (package / "scripts").mkdir(parents=True)
    (package / "config").mkdir()
    (package / "config" / "env.example").write_text("V5_PORT=8765\n")
    for name in ("install.sh", "upgrade.sh"):
        shutil.copy(SCRIPTS / name, package / "scripts" / name)
    nested = package / "nested-install"
    nested.mkdir()
    (nested / "config").mkdir()
    (nested / "config" / "env").write_text("V5_PORT=8765\n")
    link = root / "package-link"
    link.symlink_to(package, target_is_directory=True)
    env = dict(os.environ, V5_DATA_DIR=str(root / "data"))

    cases = [
        ("install relative nested", "install.sh", "package/nested-install", root),
        ("install symlink nested", "install.sh", str(link / "nested-install"), root),
        ("install package itself via symlink", "install.sh", str(link), root),
        ("upgrade relative nested", "upgrade.sh", "package/nested-install", root),
        ("upgrade symlink nested", "upgrade.sh", str(link / "nested-install"), root),
    ]
    for label, script, arg, cwd in cases:
        proc = subprocess.run(["sh", str(package / "scripts" / script), arg],
                              env=env, cwd=cwd, capture_output=True, text=True)
        check(f"{label}: rejected", proc.returncode != 0,
              f"rc={proc.returncode} out={proc.stdout} err={proc.stderr}")

    ok_install = root / "elsewhere" / "install"
    proc = subprocess.run(["sh", str(package / "scripts" / "install.sh"), str(ok_install)],
                          env=env, cwd=root, capture_output=True, text=True)
    check("install normal absolute path: accepted", proc.returncode == 0, proc.stderr)


def main():
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        restore_case(root / "a1", "A1 existing targets", preexisting=True)
        restore_case(root / "a2", "A2 absent targets", preexisting=False)
        restore_success_case(root / "a3")
        nested_cases(root / "b")
    if failures:
        print(f"{len(failures)} FAILURE(S): {failures}")
        return 1
    print("ALL HARDENING TESTS PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
