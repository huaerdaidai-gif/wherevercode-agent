#!/usr/bin/env python3
"""Repackage the WhereverCode Hand install bundle deterministically.

Packs the current loose files from android/app/src/main/assets/install/
(hand_server.py, acp_client.py, relay_tcp_client.py, install-hand.sh,
install-hand.ps1, uninstall-hand.sh, uninstall-hand.ps1) into
wherevercode-hand-<version>.tar.gz and wherevercode-hand-<version>.zip,
then refreshes the matching entries in CHECKSUMS.sha256 (other entries
are preserved verbatim, existing order and "<sha256>  <name>" format).

Version: by default parsed from install-hand.sh's VERSION="..." line,
so the archive name always matches the install script's default release
name (single source of truth). Pass --version to override; if you bump
the version, bump install-hand.sh's VERSION too. Nothing in the apps
references the archive filename (Android reads the loose asset files,
iOS downloads loose files); install-hand.ps1 takes a mandatory
-Version with no default. CHECKSUMS.sha256 is verified by
server/test_hand_server.py::test_install_checksums_match_files (loose
files only), so this script also refreshes the loose-file entries --
otherwise a hand_server.py change would leave that test red.

Determinism: entries sorted by name, fixed mtime (tar: 0, gzip header
mtime 0 and no stored filename; zip: 1980-01-01), fixed permissions
(.sh = 0755, others = 0644), uid/gid 0, empty uname/gname, fixed
compression level. Same inputs -> byte-identical archives.

Usage:
  python3 scripts/package_hand.py              # rebuild in install dir
  python3 scripts/package_hand.py --check      # verify only, no writes
  python3 scripts/package_hand.py --out-dir /tmp/hand-pkg   # elsewhere
  python3 scripts/package_hand.py --version 1.5.7

--check verifies: both archives exist, contain exactly the seven files
byte-identical to the sources, are byte-identical to a fresh rebuild
(determinism / staleness), and every CHECKSUMS.sha256 entry for the seven
files and both archives matches. Exit 0 = all good, 1 = mismatch.
"""

import argparse
import gzip
import hashlib
import io
import os
import re
import sys
import tarfile
import zipfile

FILES = (
    "hand_server.py",
    "acp_client.py",
    "relay_tcp_client.py",
    "install-hand.sh",
    "install-hand.ps1",
    "uninstall-hand.sh",
    "uninstall-hand.ps1",
)
ARCHIVE_RE = re.compile(r"^wherevercode-hand-.+\.(tar\.gz|zip)$")
VERSION_RE = re.compile(r'^VERSION="([A-Za-z0-9._-]+)"', re.MULTILINE)
ZIP_DATE_TIME = (1980, 1, 1, 0, 0, 0)


def sha256_hex(data):
    return hashlib.sha256(data).hexdigest()


def mode_for(name):
    return 0o755 if name.endswith(".sh") else 0o644


def read_sources(install_dir):
    sources = {}
    for name in FILES:
        path = os.path.join(install_dir, name)
        if not os.path.isfile(path):
            raise SystemExit("missing source file: %s" % path)
        with open(path, "rb") as f:
            data = f.read()
        if not data:
            raise SystemExit("empty source file: %s" % path)
        sources[name] = data
    return sources


def default_version(install_dir):
    path = os.path.join(install_dir, "install-hand.sh")
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        match = VERSION_RE.search(f.read())
    if not match:
        raise SystemExit(
            'cannot parse VERSION="..." from %s; pass --version' % path)
    return match.group(1)


def build_tar_gz(sources):
    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode="w",
                      format=tarfile.USTAR_FORMAT) as tar:
        for name in sorted(sources):
            data = sources[name]
            info = tarfile.TarInfo(name)
            info.size = len(data)
            info.mtime = 0
            info.mode = mode_for(name)
            info.uid = 0
            info.gid = 0
            info.uname = ""
            info.gname = ""
            tar.addfile(info, io.BytesIO(data))
    out = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=out,
                       compresslevel=9, mtime=0) as gz:
        gz.write(raw.getvalue())
    return out.getvalue()


def build_zip(sources):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED,
                         compresslevel=9) as zf:
        for name in sorted(sources):
            info = zipfile.ZipInfo(name, date_time=ZIP_DATE_TIME)
            info.create_system = 3
            info.external_attr = mode_for(name) << 16
            info.compress_type = zipfile.ZIP_DEFLATED
            zf.writestr(info, sources[name])
    return out.getvalue()


def archive_names(version):
    return ("wherevercode-hand-%s.tar.gz" % version,
            "wherevercode-hand-%s.zip" % version)


def update_checksums(checksums_path, digests):
    """Refresh entries in digests; preserve other lines and order.

    An existing wherevercode-hand-*.tar.gz/.zip entry is replaced in
    place by the current archive entry (version bump keeps position).
    Known entries not present yet are appended in digests order.
    """
    lines = []
    if os.path.isfile(checksums_path):
        with open(checksums_path, "r", encoding="utf-8") as f:
            lines = [line.rstrip("\n") for line in f if line.strip()]
    tar_name = next(n for n in digests if n.endswith(".tar.gz"))
    zip_name = next(n for n in digests if n.endswith(".zip"))
    seen = set()
    out_lines = []
    for line in lines:
        parts = line.split()
        name = parts[1].lstrip("*") if len(parts) == 2 else None
        if name in digests:
            if name not in seen:
                out_lines.append("%s  %s" % (digests[name], name))
                seen.add(name)
        elif name and ARCHIVE_RE.match(name):
            replacement = tar_name if name.endswith(".tar.gz") else zip_name
            if replacement not in seen:
                out_lines.append(
                    "%s  %s" % (digests[replacement], replacement))
                seen.add(replacement)
        else:
            out_lines.append(line)
    for name, digest in digests.items():
        if name not in seen:
            out_lines.append("%s  %s" % (digest, name))
    with open(checksums_path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(out_lines) + "\n")


def read_checksums(checksums_path):
    sums = {}
    if not os.path.isfile(checksums_path):
        return sums
    with open(checksums_path, "r", encoding="utf-8") as f:
        for line in f:
            parts = line.split()
            if len(parts) == 2:
                sums[parts[1].lstrip("*")] = parts[0]
    return sums


def write_atomic(path, data):
    tmp = path + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)


def package(install_dir, out_dir, version):
    sources = read_sources(install_dir)
    tar_name, zip_name = archive_names(version)
    tar_bytes = build_tar_gz(sources)
    zip_bytes = build_zip(sources)
    os.makedirs(out_dir, exist_ok=True)
    write_atomic(os.path.join(out_dir, tar_name), tar_bytes)
    write_atomic(os.path.join(out_dir, zip_name), zip_bytes)
    digests = {name: sha256_hex(sources[name]) for name in FILES}
    digests[tar_name] = sha256_hex(tar_bytes)
    digests[zip_name] = sha256_hex(zip_bytes)
    checksums_path = os.path.join(out_dir, "CHECKSUMS.sha256")
    update_checksums(checksums_path, digests)
    for name in (tar_name, zip_name):
        size = len(tar_bytes) if name == tar_name else len(zip_bytes)
        print("%s  %s (%d bytes)" % (digests[name], name, size))
    print("updated %s" % checksums_path)
    stale = sorted(
        n for n in os.listdir(out_dir)
        if ARCHIVE_RE.match(n) and n not in (tar_name, zip_name))
    for name in stale:
        print("WARNING: stale archive left in place: %s "
              "(delete manually if the version bump is intended)"
              % os.path.join(out_dir, name))
    return 0


def check_archive_contents(kind, blob, sources, problems):
    try:
        if kind == "tar.gz":
            with tarfile.open(fileobj=io.BytesIO(blob),
                              mode="r:gz") as tar:
                members = {m.name: tar.extractfile(m).read()
                           for m in tar.getmembers() if m.isfile()}
        else:
            with zipfile.ZipFile(io.BytesIO(blob)) as zf:
                members = {n: zf.read(n) for n in zf.namelist()}
    except Exception as exc:
        problems.append("%s: unreadable archive: %s" % (kind, exc))
        return
    if sorted(members) != sorted(FILES):
        problems.append("%s: contents %s != expected %s"
                        % (kind, sorted(members), sorted(FILES)))
        return
    for name in FILES:
        if members[name] != sources[name]:
            problems.append(
                "%s: %s differs from source file" % (kind, name))


def check(install_dir, out_dir, version):
    sources = read_sources(install_dir)
    tar_name, zip_name = archive_names(version)
    rebuilt = {tar_name: build_tar_gz(sources),
               zip_name: build_zip(sources)}
    problems = []
    actual = {}
    for name in (tar_name, zip_name):
        path = os.path.join(out_dir, name)
        if not os.path.isfile(path):
            problems.append("missing archive: %s" % path)
            continue
        with open(path, "rb") as f:
            actual[name] = f.read()
        kind = "tar.gz" if name.endswith(".tar.gz") else "zip"
        check_archive_contents(kind, actual[name], sources, problems)
        if actual[name] != rebuilt[name]:
            problems.append(
                "%s: not byte-identical to a fresh deterministic "
                "rebuild (stale or non-deterministic)" % name)
    checksums_path = os.path.join(out_dir, "CHECKSUMS.sha256")
    sums = read_checksums(checksums_path)
    if not sums:
        problems.append("missing or empty %s" % checksums_path)
    expected = {name: sha256_hex(sources[name]) for name in FILES}
    for name, blob in actual.items():
        expected[name] = sha256_hex(blob)
    for name, digest in expected.items():
        if name not in sums:
            problems.append("CHECKSUMS.sha256: no entry for %s" % name)
        elif sums[name] != digest:
            problems.append(
                "CHECKSUMS.sha256: %s entry %s != actual %s"
                % (name, sums[name], digest))
    if problems:
        for problem in problems:
            print("FAIL: %s" % problem)
        return 1
    print("OK: %s and %s contain the seven current files byte-for-byte, "
          "match a deterministic rebuild, and CHECKSUMS.sha256 agrees."
          % (tar_name, zip_name))
    return 0


def main(argv=None):
    repo_root = os.path.dirname(os.path.dirname(
        os.path.abspath(__file__)))
    default_install = os.path.join(
        repo_root, "android", "app", "src", "main", "assets", "install")
    parser = argparse.ArgumentParser(
        description="Deterministically repackage the Hand install "
                    "bundle and refresh CHECKSUMS.sha256.")
    parser.add_argument("--install-dir", default=default_install,
                        help="dir holding the seven loose files "
                             "(default: %(default)s)")
    parser.add_argument("--out-dir", default=None,
                        help="where archives + CHECKSUMS.sha256 go "
                             "(default: the install dir)")
    parser.add_argument("--version", default=None,
                        help='archive version (default: VERSION="..." '
                             "from install-hand.sh)")
    parser.add_argument("--check", action="store_true",
                        help="verify only; write nothing")
    args = parser.parse_args(argv)
    install_dir = os.path.abspath(args.install_dir)
    out_dir = os.path.abspath(args.out_dir) if args.out_dir else install_dir
    version = args.version or default_version(install_dir)
    if not re.fullmatch(r"[A-Za-z0-9._-]{1,80}", version):
        parser.error("bad --version: %r" % version)
    if args.check:
        return check(install_dir, out_dir, version)
    return package(install_dir, out_dir, version)


if __name__ == "__main__":
    sys.exit(main())
