#!/usr/bin/env python3
"""Clean-room install/backup/restore drill for the V5 self-host package.

The drill stays on localhost and uses only temporary directories. It runs
two closed loops: install -> smoke -> backup -> clear -> restore -> smoke,
plus an upgrade-script check between loops. Generated local agent tokens are
recorded only as SHA-256 fingerprints; plaintext tokens are never logged.

Usage:
    python3 server/v5/scripts/cleanroom_drill.py [--output LOG.md]
"""
import argparse
import hashlib
import json
import os
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

PACKAGE_DIR = Path(__file__).resolve().parent.parent


class DrillError(RuntimeError):
    pass


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fingerprint(secret: str) -> str:
    return hashlib.sha256(secret.encode("utf-8")).hexdigest()[:12]


def scrub_paths(text: str) -> str:
    return text.replace(os.fspath(PACKAGE_DIR), "<package>")


def sanitize(text: str, secrets) -> str:
    for secret in secrets:
        if secret:
            text = text.replace(secret, f"token:{fingerprint(secret)}")
    return scrub_paths(text)


def run(cmd, env, records, step, cwd=None, sensitive=()):
    proc = subprocess.run(
        cmd,
        cwd=cwd,
        env=env,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=120,
    )
    records.append({
        "step": step,
        "command": [scrub_paths(os.fspath(part)) for part in cmd],
        "returncode": proc.returncode,
        "stdout": sanitize(proc.stdout, sensitive),
        "stderr": sanitize(proc.stderr, sensitive),
    })
    if proc.returncode != 0:
        raise DrillError(f"{step} failed with exit code {proc.returncode}")
    return proc


def run_expected_failure(cmd, env, records, step, cwd=None):
    proc = subprocess.run(
        cmd,
        cwd=cwd,
        env=env,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=120,
    )
    records.append({
        "step": step,
        "command": [scrub_paths(os.fspath(part)) for part in cmd],
        "returncode": proc.returncode,
        "stdout": sanitize(proc.stdout, ()),
        "stderr": sanitize(proc.stderr, ()),
    })
    if proc.returncode == 0:
        raise DrillError(f"{step} unexpectedly succeeded")
    return proc


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class LocalServer:
    def __init__(self, install_dir: Path, data_dir: Path, port: int, env: dict):
        self.install_dir = install_dir
        self.data_dir = data_dir
        self.port = port
        self.env = env
        self.process = None

    def start(self, records):
        db_path = self.data_dir / "v5.db"
        cmd = [
            sys.executable,
            os.fspath(self.install_dir / "src" / "v5_platform.py"),
            "--host", "127.0.0.1",
            "--port", str(self.port),
            "--no-tls",
            "--db", os.fspath(db_path),
        ]
        self.process = subprocess.Popen(
            cmd,
            cwd=self.install_dir,
            env=self.env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        deadline = time.time() + 15
        last_error = None
        while time.time() < deadline:
            if self.process.poll() is not None:
                out, err = self.process.communicate()
                raise DrillError(f"server exited during startup: {err or out}")
            try:
                status, body = self._http_get("/api/open/v1/mcp/health")
                if status == 200 and body.get("ok"):
                    records.append({
                        "step": "health-after-start",
                        "command": ["GET", "/api/open/v1/mcp/health"],
                        "returncode": 0,
                        "stdout": json.dumps(body, ensure_ascii=False),
                        "stderr": "",
                    })
                    return
            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                last_error = exc
            time.sleep(0.2)
        raise DrillError(f"server did not become healthy: {last_error!r}")

    def stop(self, records, stage: str):
        if self.process is None:
            return
        self.process.terminate()
        try:
            out, err = self.process.communicate(timeout=5)
        except subprocess.TimeoutExpired:
            self.process.kill()
            out, err = self.process.communicate()
        records.append({
            "step": f"stop-{stage}",
            "command": ["terminate", "v5_platform.py"],
            "returncode": self.process.returncode,
            "stdout": out,
            "stderr": err,
        })
        self.process = None

    def _http_get(self, path: str):
        req = urllib.request.Request(f"http://127.0.0.1:{self.port}{path}", method="GET")
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                raw = resp.read().decode("utf-8")
                return resp.status, json.loads(raw) if raw.strip() else {}
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode("utf-8", errors="replace")
            return exc.code, json.loads(raw) if raw.strip() else {}

    def rpc(self, method: str, token=None, params=None, req_id=1):
        payload = {
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params or {},
        }
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}/api/open/v1/mcp",
            data=json.dumps(payload).encode("utf-8"),
            method="POST",
        )
        req.add_header("Content-Type", "application/json")
        if token:
            req.add_header("Authorization", "Bearer " + token)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode("utf-8", errors="replace")
            return exc.code, json.loads(raw) if raw.strip() else {}

    def tool(self, token: str, name: str, arguments: dict, req_id: int):
        status, body = self.rpc("tools/call", token, {"name": name, "arguments": arguments}, req_id)
        if status != 200:
            raise DrillError(f"tool {name} HTTP {status}: {body!r}")
        result = body.get("result") or {}
        if result.get("isError"):
            raise DrillError(f"tool {name} returned error: {result!r}")
        text = (result.get("content") or [{}])[0].get("text", "")
        return json.loads(text)


def parse_admin_token(output: str) -> str:
    lines = output.splitlines()
    for index, line in enumerate(lines):
        if "令牌" in line and index + 1 < len(lines):
            return lines[index + 1].strip()
    raise DrillError("could not locate admin token in v5adm output")


def make_env(base: Path, install_dir: Path, data_dir: Path) -> dict:
    env = os.environ.copy()
    env.update({
        "V5_INSTALL_DIR": os.fspath(install_dir),
        "V5_DATA_DIR": os.fspath(data_dir),
        "V5_CONFIG_FILE": os.fspath(install_dir / "config" / "env"),
        "PYTHONDONTWRITEBYTECODE": "1",
        "HOME": os.fspath(base),
    })
    return env


def database_manifest(folder: Path):
    names = ["v5.db", "awm/arbiter.db", "awm/evidence.db", "awm/relay.db"]
    manifest = {}
    for name in names:
        path = folder / name
        manifest[name] = {
            "bytes": path.stat().st_size,
            "sha256": sha256_file(path),
        }
    return manifest


def restore_failure_preserves_targets(root: Path, records: list):
    names = ["v5.db", "awm/arbiter.db", "awm/evidence.db", "awm/relay.db"]
    data_dir = root / "data-restore-fail"
    backup_dir = root / "backup-restore-fail"
    data_dir.mkdir(parents=True, exist_ok=True)
    backup_dir.mkdir(parents=True, exist_ok=True)

    for name in names:
        target = data_dir / name
        target.parent.mkdir(parents=True, exist_ok=True)
        with sqlite3.connect(target) as db:
            db.execute("CREATE TABLE IF NOT EXISTS marker (id TEXT)")
            db.execute("INSERT INTO marker VALUES (?)", (name,))
        backup = backup_dir / name
        backup.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(target, backup)

    # The third backup database is corrupt. Restore must fail before any
    # live target database is deleted or replaced.
    (backup_dir / names[2]).write_bytes(b"not a sqlite database")
    before = database_manifest(data_dir)
    env = make_env(root, root / "placeholder-install", data_dir)
    run_expected_failure(
        ["sh", os.fspath(PACKAGE_DIR / "scripts" / "restore.sh"), os.fspath(backup_dir)],
        env, records, "restore-corrupt-third-preserves-targets", cwd=PACKAGE_DIR,
    )
    after = database_manifest(data_dir)
    if before != after:
        raise DrillError("restore failure modified the target databases")
    for name in names:
        with sqlite3.connect(data_dir / name) as db:
            row = db.execute("SELECT id FROM marker").fetchone()
            if row is None or row[0] != name:
                raise DrillError(f"target database marker was lost: {name}")


def nested_path_rejected(root: Path, records: list):
    install_dir = root / "nested-install"
    package_copy = install_dir / "package"
    scripts_copy = package_copy / "scripts"
    scripts_copy.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(PACKAGE_DIR / "scripts" / "install.sh", scripts_copy / "install.sh")
    shutil.copyfile(PACKAGE_DIR / "scripts" / "upgrade.sh", scripts_copy / "upgrade.sh")

    env = make_env(root, install_dir, root / "nested-data")
    run_expected_failure(
        ["sh", os.fspath(scripts_copy / "install.sh"), os.fspath(install_dir)],
        env, records, "install-nested-package-in-install-rejected", cwd=PACKAGE_DIR,
    )
    run_expected_failure(
        ["sh", os.fspath(scripts_copy / "upgrade.sh"), os.fspath(install_dir)],
        env, records, "upgrade-nested-package-in-install-rejected", cwd=PACKAGE_DIR,
    )


def install_and_smoke(loop: int, root: Path, records: list, baseline_env: dict):
    install_dir = root / f"install-loop-{loop}"
    data_dir = root / f"data-loop-{loop}"
    backup_dir = root / f"backup-loop-{loop}"
    env = make_env(root, install_dir, data_dir)

    run([
        "sh", os.fspath(PACKAGE_DIR / "scripts" / "install.sh"), os.fspath(install_dir),
    ], env, records, f"loop-{loop}-install", cwd=PACKAGE_DIR)

    admin_db = data_dir / "v5.db"
    admin_cmd = [
        sys.executable,
        os.fspath(install_dir / "src" / "v5adm.py"),
        "--db", os.fspath(admin_db),
        "issue-token",
        "--agent", "cleanroom-owner",
        "--name", "Cleanroom Owner",
        "--scope", "owner",
    ]
    admin = run(admin_cmd, env, records, f"loop-{loop}-owner-token", cwd=install_dir)
    owner_token = parse_admin_token(admin.stdout)
    records[-1]["stdout"] = sanitize(records[-1]["stdout"], (owner_token,))

    dev_cmd = [
        sys.executable,
        os.fspath(install_dir / "src" / "v5adm.py"),
        "--db", os.fspath(admin_db),
        "issue-token",
        "--agent", "cleanroom-dev",
        "--name", "Cleanroom Dev",
    ]
    dev_admin = run(dev_cmd, env, records, f"loop-{loop}-dev-token", cwd=install_dir)
    dev_token = parse_admin_token(dev_admin.stdout)
    records[-1]["stdout"] = sanitize(records[-1]["stdout"], (dev_token,))
    records.append({
        "step": f"loop-{loop}-token-fingerprints",
        "command": ["sha256", "owner", "dev"],
        "returncode": 0,
        "stdout": f"owner={fingerprint(owner_token)} dev={fingerprint(dev_token)}",
        "stderr": "",
    })

    server = LocalServer(install_dir, data_dir, free_port(), env)
    server.start(records)
    try:
        status, init = server.rpc("initialize", params={"protocolVersion": "2024-11-05"})
        if status != 200 or not init.get("result", {}).get("protocolVersion"):
            raise DrillError(f"initialize failed: {init!r}")
        records.append({
            "step": f"loop-{loop}-mcp-initialize",
            "command": ["JSON-RPC", "initialize"],
            "returncode": 0,
            "stdout": json.dumps(init, ensure_ascii=False),
            "stderr": "",
        })

        channels = server.tool(owner_token, "agent_channel_create", {"name": f"cleanroom-loop-{loop}"}, 2)
        channel_id = channels["id"]
        task = server.tool(owner_token, "start_task", {
            "project_id": "cleanroom",
            "channel_id": channel_id,
            "agent": "cleanroom-dev",
            "goal": "Clean-room smoke task for deployment hardening",
        }, 3)
        task_id = task["task"]["task_id"]
        records.append({
            "step": f"loop-{loop}-smoke-round-trip",
            "command": ["tools/call", "agent_channel_create", "start_task"],
            "returncode": 0,
            "stdout": json.dumps({"channel_id": channel_id, "task_id": task_id}, ensure_ascii=False),
            "stderr": "",
        })
    finally:
        server.stop(records, "before-backup")

    run(["sh", os.fspath(PACKAGE_DIR / "scripts" / "backup.sh"), os.fspath(backup_dir)],
        env, records, f"loop-{loop}-backup", cwd=PACKAGE_DIR)
    backup_manifest = database_manifest(backup_dir)
    backup_env_hash = sha256_file(backup_dir / "env")

    for child in data_dir.iterdir():
        if child.is_dir():
            shutil.rmtree(child)
        else:
            child.unlink()
    data_dir.mkdir(parents=True, exist_ok=True)
    (data_dir / "awm").mkdir(exist_ok=True)

    run(["sh", os.fspath(PACKAGE_DIR / "scripts" / "restore.sh"), os.fspath(backup_dir)],
        env, records, f"loop-{loop}-restore", cwd=PACKAGE_DIR)
    restored_manifest = database_manifest(data_dir)
    restored_env_hash = sha256_file(install_dir / "config" / "env")

    if backup_manifest != restored_manifest:
        raise DrillError(f"loop {loop}: restored database manifest differs from backup")
    if backup_env_hash != restored_env_hash:
        raise DrillError(f"loop {loop}: restored environment hash differs from backup")

    restart = LocalServer(install_dir, data_dir, free_port(), env)
    restart.start(records)
    try:
        status, init = restart.rpc("initialize", params={"protocolVersion": "2024-11-05"})
        if status != 200:
            raise DrillError(f"post-restore initialize failed: {init!r}")
        tasks = restart.tool(owner_token, "list_tasks", {"project_id": "cleanroom"}, 4)
        task_ids = [item["task_id"] for item in tasks.get("tasks", [])]
        if task_id not in task_ids:
            raise DrillError(f"post-restore task {task_id} was not listed")
        records.append({
            "step": f"loop-{loop}-post-restore-smoke",
            "command": ["tools/call", "list_tasks"],
            "returncode": 0,
            "stdout": json.dumps({"task_id": task_id, "task_ids": task_ids}, ensure_ascii=False),
            "stderr": "",
        })
    finally:
        restart.stop(records, "after-restore-smoke")

    return {
        "install_dir": os.fspath(install_dir),
        "data_dir": os.fspath(data_dir),
        "backup_dir": os.fspath(backup_dir),
        "backup_manifest": backup_manifest,
        "restored_manifest": restored_manifest,
        "task_id": task_id,
        "channel_id": channel_id,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", default=os.fspath(PACKAGE_DIR / "docs" / "deploy-cleanroom-drill-20261203.md"))
    args = parser.parse_args()

    root = Path(tempfile.mkdtemp(prefix="v5-cleanroom-"))
    records = []
    results = []
    try:
        baseline_env = make_env(root, root / "placeholder-install", root / "placeholder-data")
        restore_failure_preserves_targets(root, records)
        nested_path_rejected(root, records)
        first = install_and_smoke(1, root, records, baseline_env)

        upgrade_cmd = ["sh", os.fspath(PACKAGE_DIR / "scripts" / "upgrade.sh"), first["install_dir"]]
        upgrade_env = make_env(root, Path(first["install_dir"]), Path(first["data_dir"]))
        run(upgrade_cmd, upgrade_env, records, "upgrade-check", cwd=PACKAGE_DIR)

        second = install_and_smoke(2, root, records, baseline_env)
        results = [first, second]

    except Exception:
        write_report(args.output, root, records, results, failed=True)
        raise

    write_report(args.output, root, records, results, failed=False)


def write_report(output: str, root: Path, records: list, results: list, failed: bool):
    lines = [
        "# V5 self-host clean-room drill report",
        "",
        f"- Temporary root: `{root}`",
        f"- Result: {'FAILED' if failed else 'PASSED'}",
        "- Network boundary: localhost only; no production host, production data, or real operator credential is touched.",
        "- Generated agent tokens are represented by SHA-256 fingerprints only; plaintext tokens are not recorded.",
        "",
        "## Per-step records",
        "",
        "| Step | Return code | Command | Output summary |",
        "| --- | ---: | --- | --- |",
    ]
    for record in records:
        output_summary = record["stdout"].strip().replace("\n", " ")[:240]
        stderr_summary = record["stderr"].strip().replace("\n", " ")[:160]
        command = " ".join(record["command"])
        lines.append(
            f"| {record['step']} | {record['returncode']} | `{command}` | "
            f"{(output_summary + ('; stderr: ' + stderr_summary if stderr_summary else ''))} |"
        )

    if results:
        lines.extend(["", "## Database manifests", ""])
        for index, result in enumerate(results, 1):
            lines.append(f"### Loop {index}")
            lines.append("")
            lines.append("| Database | Bytes | SHA-256 |")
            lines.append("| --- | ---: | --- |")
            for name, entry in result["backup_manifest"].items():
                lines.append(f"| `{name}` | {entry['bytes']} | `{entry['sha256']}` |")
            lines.append("")

    Path(output).parent.mkdir(parents=True, exist_ok=True)
    Path(output).write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
