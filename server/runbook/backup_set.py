#!/usr/bin/env python3
"""Coordinated backup of the WhereverCode platform database set (see RUNBOOK.md).

Usage: backup_set.py <db_dir> <out_dir> <source_commit>
Reads each database read-only, writes a WAL-consistent copy via
Connection.backup(), verifies integrity_check on the copy, and emits
manifest.json pairing every database with the source commit:
per-db normalized sqlite_master schema SHA-256 + file SHA-256.
Never writes to the source databases.
"""
import hashlib, json, os, sqlite3, sys, time

DBS = ["v5.db", "awm/arbiter.db", "awm/relay.db", "awm/evidence.db"]

def schema_sha256(con):
    rows = con.execute(
        "SELECT type, name, tbl_name, COALESCE(sql,'') FROM sqlite_master "
        "WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name").fetchall()
    norm = "\n".join("%s|%s|%s|%s" % (t, n, tb, " ".join(s.split()))
                     for t, n, tb, s in rows)
    return hashlib.sha256(norm.encode()).hexdigest()

def file_sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()

def main():
    db_dir, out_dir, commit = sys.argv[1], sys.argv[2], sys.argv[3]
    os.makedirs(out_dir, exist_ok=True)
    manifest = {"source_commit": commit, "created_at": int(time.time()),
                "databases": []}
    for rel in DBS:
        src = os.path.join(db_dir, rel)
        dst = os.path.join(out_dir, rel)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        s = sqlite3.connect("file:%s?mode=ro" % src, uri=True)
        d = sqlite3.connect(dst)
        s.backup(d)
        integrity = d.execute("PRAGMA integrity_check").fetchone()[0]
        entry = {"db": rel, "schema_sha256": schema_sha256(d),
                 "file_sha256": file_sha256(dst), "integrity": integrity,
                 "bytes": os.path.getsize(dst)}
        d.close(); s.close()
        manifest["databases"].append(entry)
        print(rel, integrity, entry["file_sha256"][:12])
    with open(os.path.join(out_dir, "manifest.json"), "w") as f:
        json.dump(manifest, f, indent=1)
    print("manifest written")

if __name__ == "__main__":
    main()
